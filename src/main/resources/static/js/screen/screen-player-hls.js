/**
 * Progressive Hybrid HLS Player Extension for KiemLai Screen (MS-08 CP-02).
 *
 * Design:
 * - Queries `/api/screen/entries/{entryId}/hybrid-playback-config` on watch pages.
 * - Preserves progressive MP4 playback seamlessly whenever config returns 404, disabled,
 *   incompatible packages, missing MSE/hls.js support, or script loading failure (only when
 *   an actual MP4 fallback source exists; never fabricates MP4 fallback for HLS-only entries).
 * - Lazy-loads self-hosted pinned `hls.js@1.5.18` via a single shared load promise with
 *   Subresource Integrity and zero unpinned external CDN fallback.
 * - Performs bounded automatic recovery for transient HLS network and media errors, resets
 *   recovery budgets after successful buffered playback, and integrates manual Retry + teardown
 *   lifecycle (`destroy()`, `pagehide`, bfcache `pageshow`, `AbortController`, generation tokens).
 * - Tracks ABR auto/manual quality state accurately via `hls.autoLevelEnabled` and
 *   `LEVEL_SWITCHED`, deduplicating equivalent resolution labels while preserving level indices.
 * - Integrates private audio token expiry checks & bounded retry-on-401/403 directly into a
 *   custom `hls.js` loader so expired tokens never loop indefinitely.
 * - Keeps Safari/iOS native HLS usable and honest (subtitles, native audioTracks if exposed,
 *   no fake manual quality choices, private token renewal restricted conservatively).
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenPlayerHls = factory();
    }
}(typeof self !== 'undefined' ? self : this, function () {
    'use strict';

    var PINNED_HLS_JS_VERSION = '1.5.18';
    var PINNED_HLS_JS_URL = '/js/vendor/hls.js-1.5.18/hls.min.js';
    var PINNED_HLS_JS_INTEGRITY = 'sha384-R2JqybiEexSXz60H6Zz28MdsqWWnMQlP+NDb7nIhDHWxx6sM7Otw7OWCq9EBCPsz';
    var TOKEN_PATH_RE = /\/t\/([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)\/([a-zA-Z0-9_.-]+)$/;
    var TOKEN_EXPIRY_SAFETY_MARGIN_SECONDS = 30;
    var MAX_AUTH_RETRIES_PER_TRACK = 2;
    var MAX_NETWORK_RETRIES = 2;
    var MAX_MEDIA_RETRIES = 2;
    var NETWORK_RETRY_BACKOFF_MS = [350, 900];

    var sharedHlsLoadPromise = null;

    function _resetHlsLoaderState() {
        sharedHlsLoadPromise = null;
    }

    function appendExpectedSourceParam(manifestUrl, sourceIdentity) {
        if (!manifestUrl || typeof manifestUrl !== 'string') {
            return manifestUrl;
        }
        var normIdentity = normalizeSourceIdentity(sourceIdentity);
        if (!normIdentity || !/^hls:/i.test(normIdentity)) {
            return manifestUrl;
        }
        if (manifestUrl.indexOf('/playback-manifest.m3u8') === -1) {
            return manifestUrl;
        }
        if (/[?&]expectedSource=/i.test(manifestUrl)) {
            return manifestUrl;
        }
        var sep = manifestUrl.indexOf('?') === -1 ? '?' : '&';
        return manifestUrl + sep + 'expectedSource=' + encodeURIComponent(normIdentity);
    }

    function isSourceIdentityMismatchError(data) {
        if (!data || typeof data !== 'object') {
            return false;
        }
        var code = data.response && typeof data.response.code === 'number' ? data.response.code : 0;
        if (code !== 409) {
            return false;
        }
        var url = (data.context && typeof data.context.url === 'string')
            ? data.context.url
            : (data.url && typeof data.url === 'string' ? data.url : '');
        var details = typeof data.details === 'string' ? data.details : '';
        return url.indexOf('/playback-manifest.m3u8') !== -1
            || details.indexOf('manifest') !== -1
            || details === '';
    }

    function normalizeSourceIdentity(rawKey) {
        if (!rawKey || typeof rawKey !== 'string') {
            return '';
        }
        return rawKey.trim();
    }

    function parseSourceIdentity(rawKey) {
        var norm = normalizeSourceIdentity(rawKey);
        if (!norm) {
            return null;
        }
        var hlsVer = /^hls:([^:\s]+):v(\d+)$/i.exec(norm);
        if (hlsVer) {
            return { raw: norm, assetId: hlsVer[1].toLowerCase(), version: hlsVer[2] };
        }
        var hlsNoVer = /^hls:([^:\s]+)$/i.exec(norm);
        if (hlsNoVer) {
            return { raw: norm, assetId: hlsNoVer[1].toLowerCase(), version: null };
        }
        var assetKey = /^asset:([^:\s]+)$/i.exec(norm);
        if (assetKey) {
            return { raw: norm, assetId: assetKey[1].toLowerCase(), version: null };
        }
        var mediaUrl = /\/media\/assets\/([^/?#\s]+)\/content$/i.exec(norm);
        if (mediaUrl) {
            return { raw: norm, assetId: mediaUrl[1].toLowerCase(), version: null };
        }
        return { raw: norm, assetId: null, version: null };
    }

    function classifySourceIdentityTransition(prevKey, nextKey) {
        var prevNorm = normalizeSourceIdentity(prevKey);
        var nextNorm = normalizeSourceIdentity(nextKey);
        if (!nextNorm || prevNorm === nextNorm) {
            return 'UNCHANGED';
        }
        if (!prevNorm) {
            return 'INITIAL';
        }
        var prevParsed = parseSourceIdentity(prevNorm);
        var nextParsed = parseSourceIdentity(nextNorm);
        if (prevParsed && nextParsed && prevParsed.assetId && nextParsed.assetId) {
            if (prevParsed.assetId !== nextParsed.assetId) {
                return 'INCOMPATIBLE';
            }
            if (prevParsed.version !== null && nextParsed.version !== null) {
                return prevParsed.version === nextParsed.version ? 'UNCHANGED' : 'INCOMPATIBLE';
            }
            return 'COMPATIBLE_UPGRADE';
        }
        return 'INCOMPATIBLE';
    }

    function readCsrfHeaderAndToken(doc) {
        if (!doc || typeof doc.querySelector !== 'function') {
            return {};
        }
        var headers = {};
        var tokenMeta = doc.querySelector('meta[name="_csrf"]');
        var headerMeta = doc.querySelector('meta[name="_csrf_header"]');
        var token = tokenMeta && typeof tokenMeta.getAttribute === 'function' ? tokenMeta.getAttribute('content') : '';
        var headerName = headerMeta && typeof headerMeta.getAttribute === 'function' ? headerMeta.getAttribute('content') : 'X-CSRF-TOKEN';
        if (token && headerName) {
            headers[headerName] = token;
        }
        return headers;
    }

    function decodeTokenClaimsUnverified(compactToken) {
        try {
            var dotIdx = compactToken.indexOf('.');
            if (dotIdx <= 0) {
                return null;
            }
            var b64 = compactToken.slice(0, dotIdx).replace(/-/g, '+').replace(/_/g, '/');
            while (b64.length % 4 !== 0) {
                b64 += '=';
            }
            var jsonStr = (typeof atob === 'function')
                ? atob(b64)
                : Buffer.from(b64, 'base64').toString('utf8');
            return JSON.parse(jsonStr);
        } catch (_) {
            return null;
        }
    }

    function parseWorkerTokenUrl(rawUrl) {
        if (typeof rawUrl !== 'string') {
            return null;
        }
        var m = TOKEN_PATH_RE.exec(rawUrl);
        if (!m) {
            return null;
        }
        var compactToken = m[1];
        var relPath = m[2];
        var claims = decodeTokenClaimsUnverified(compactToken);
        return {
            compactToken: compactToken,
            relPath: relPath,
            trackId: claims && typeof claims.tid === 'string' ? claims.tid : null,
            exp: claims && typeof claims.exp === 'number' ? claims.exp : null,
            baseOriginAndT: rawUrl.slice(0, m.index)
        };
    }

    function rewriteUrlWithToken(parsedUrl, freshWorkerPlaylistUrl) {
        var freshParsed = parseWorkerTokenUrl(freshWorkerPlaylistUrl);
        if (!freshParsed) {
            return null;
        }
        return freshParsed.baseOriginAndT + '/t/' + freshParsed.compactToken + '/' + parsedUrl.relPath;
    }

    function setSectionHidden(el, hidden) {
        if (!el) {
            return;
        }
        el.hidden = Boolean(hidden);
        if (hidden && typeof el.setAttribute === 'function') {
            el.setAttribute('hidden', '');
        } else if (!hidden && typeof el.removeAttribute === 'function') {
            el.removeAttribute('hidden');
        }
    }

    function syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer) {
        if (!hybridPanel) {
            return;
        }
        var hasQuality = qualitySection
            ? !qualitySection.hidden
            : Boolean(qualityContainer && qualityContainer.children && qualityContainer.children.length > 0);
        var hasAudio = audioSection
            ? !audioSection.hidden
            : Boolean(audioContainer && audioContainer.children && audioContainer.children.length > 0);
        setSectionHidden(hybridPanel, !hasQuality && !hasAudio);
    }

    function attachWebVttSubtitles(doc, video, subtitles) {
        if (!doc || !video || !Array.isArray(subtitles) || subtitles.length === 0) {
            return [];
        }
        var existingSrcs = {};
        if (typeof video.querySelectorAll === 'function') {
            var existingTracks = video.querySelectorAll('track');
            for (var i = 0; i < existingTracks.length; i++) {
                var existingSrc = existingTracks[i] && typeof existingTracks[i].getAttribute === 'function'
                    ? existingTracks[i].getAttribute('src')
                    : null;
                if (existingSrc) {
                    existingSrcs[existingSrc] = true;
                }
            }
        } else if (Array.isArray(video.children)) {
            video.children.forEach(function (child) {
                if (child && child.tagName === 'TRACK' && typeof child.getAttribute === 'function') {
                    var s = child.getAttribute('src');
                    if (s) {
                        existingSrcs[s] = true;
                    }
                }
            });
        }
        var created = [];
        subtitles.forEach(function (sub) {
            if (!sub || !sub.url || existingSrcs[sub.url]) {
                return;
            }
            existingSrcs[sub.url] = true;
            var trackEl = doc.createElement('track');
            trackEl.setAttribute('kind', 'subtitles');
            trackEl.setAttribute('src', sub.url);
            trackEl.setAttribute('srclang', sub.languageCode || 'vi');
            trackEl.setAttribute('label', sub.displayLabel || sub.languageCode || 'Phụ đề');
            if (sub.isDefault) {
                trackEl.setAttribute('default', '');
            }
            video.appendChild(trackEl);
            created.push(trackEl);
        });
        return created;
    }

    function syncSettingsHubFromHls(doc, playerController, partial) {
        if (!partial || typeof partial !== 'object') {
            return;
        }
        var ctrl = playerController;
        if (!ctrl && doc && typeof doc.getElementById === 'function') {
            var vidEl = doc.getElementById('screenWatchVideo');
            if (vidEl && vidEl._screenPlayerController) {
                ctrl = vidEl._screenPlayerController;
            }
        }
        if (ctrl && typeof ctrl.syncSettingsCapabilities === 'function') {
            ctrl.syncSettingsCapabilities(partial);
            return;
        }
        if (!doc || typeof doc.getElementById !== 'function') {
            return;
        }
        if (partial.quality) {
            setSectionHidden(doc.getElementById('screenPlayerSettingsRowQuality'), !partial.quality.available);
            var qVal = doc.getElementById('screenPlayerSettingsValueQuality');
            if (qVal && typeof partial.quality.label === 'string' && partial.quality.label) {
                qVal.textContent = partial.quality.label;
            }
        }
        if (partial.audio) {
            setSectionHidden(doc.getElementById('screenPlayerSettingsRowAudio'), !partial.audio.available);
            var aVal = doc.getElementById('screenPlayerSettingsValueAudio');
            if (aVal && typeof partial.audio.label === 'string' && partial.audio.label) {
                aVal.textContent = partial.audio.label;
            }
        }
        if (partial.subtitles) {
            setSectionHidden(doc.getElementById('screenPlayerSettingsRowSubtitles'), !partial.subtitles.available);
            var sVal = doc.getElementById('screenPlayerSettingsValueSubtitles');
            if (sVal && typeof partial.subtitles.label === 'string' && partial.subtitles.label) {
                sVal.textContent = partial.subtitles.label;
            }
        }
    }

    function renderSubtitleOptions(doc, sectionEl, container, video, playerController) {
        if (!doc || !container || !video) {
            return;
        }
        var ctrl = playerController || (video && video._screenPlayerController) || null;
        var managedState = (ctrl && typeof ctrl.getSubtitleState === 'function' && typeof ctrl.selectSubtitleTrack === 'function')
            ? ctrl.getSubtitleState()
            : null;
        var useManagedSelection = Boolean(managedState && Array.isArray(managedState.tracks) && managedState.tracks.length > 0);

        var trackList = [];
        if (useManagedSelection) {
            for (var m = 0; m < managedState.tracks.length; m++) {
                var mt = managedState.tracks[m];
                trackList.push({
                    index: mt.index,
                    label: mt.label || mt.language || ('Phụ đề ' + (m + 1)),
                    isActive: managedState.selectedIndex === mt.index,
                    ref: null
                });
            }
        } else {
            var textTracks = video.textTracks;
            if (textTracks && typeof textTracks.length === 'number') {
                for (var i = 0; i < textTracks.length; i++) {
                    var tt = textTracks[i];
                    if (tt && (tt.kind === 'subtitles' || tt.kind === 'captions' || !tt.kind)) {
                        trackList.push({
                            index: i,
                            label: tt.label || tt.language || ('Phụ đề ' + (i + 1)),
                            isActive: tt.mode === 'showing',
                            ref: tt
                        });
                    }
                }
            }
        }

        container.replaceChildren();
        if (trackList.length === 0) {
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, ctrl, { subtitles: { available: false, label: 'Tắt' } });
            return;
        }
        setSectionHidden(sectionEl, false);

        var activeTrack = trackList.find(function (t) { return t.isActive; }) || null;
        var anyShowing = Boolean(activeTrack);
        syncSettingsHubFromHls(doc, ctrl, {
            subtitles: { available: true, label: activeTrack ? activeTrack.label : 'Tắt' }
        });

        var offBtn = doc.createElement('button');
        offBtn.type = 'button';
        offBtn.className = 'screen-player-speed-option' + (!anyShowing ? ' is-active' : '');
        offBtn.setAttribute('role', 'menuitemradio');
        offBtn.setAttribute('aria-checked', !anyShowing ? 'true' : 'false');
        offBtn.textContent = 'Tắt phụ đề';
        offBtn.addEventListener('click', function () {
            if (useManagedSelection) {
                ctrl.selectSubtitleTrack(-1);
            } else {
                trackList.forEach(function (t) { if (t.ref) t.ref.mode = 'disabled'; });
            }
            renderSubtitleOptions(doc, sectionEl, container, video, ctrl);
        });
        container.appendChild(offBtn);

        trackList.forEach(function (item) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            var isShowing = item.isActive;
            btn.className = 'screen-player-speed-option' + (isShowing ? ' is-active' : '');
            btn.setAttribute('role', 'menuitemradio');
            btn.setAttribute('aria-checked', isShowing ? 'true' : 'false');
            btn.textContent = item.label;
            btn.addEventListener('click', function () {
                if (useManagedSelection) {
                    ctrl.selectSubtitleTrack(item.index);
                } else {
                    trackList.forEach(function (t) {
                        if (t.ref) t.ref.mode = (t.index === item.index) ? 'showing' : 'disabled';
                    });
                }
                renderSubtitleOptions(doc, sectionEl, container, video, ctrl);
            });
            container.appendChild(btn);
        });
    }

    function renderAudioOptions(doc, container, hls, state, sectionEl) {
        if (!doc || !container) {
            return 0;
        }
        container.replaceChildren();
        var tracks = (hls && Array.isArray(hls.audioTracks)) ? hls.audioTracks : [];
        if (tracks.length === 0) {
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, null, { audio: { available: false, label: '' } });
            return 0;
        }
        setSectionHidden(sectionEl, false);
        var activeAudioLabel = '';
        tracks.forEach(function (track, idx) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            var trackDenied = state && track && track.url && isTrackDeniedInUrl(track.url, state);
            var isActive = hls.audioTrack === idx;
            btn.className = 'screen-player-speed-option'
                + (isActive ? ' is-active' : '')
                + (trackDenied ? ' is-locked' : '');
            btn.setAttribute('role', 'menuitemradio');
            btn.setAttribute('aria-checked', isActive ? 'true' : 'false');
            btn.setAttribute('data-audio-index', String(idx));
            if (trackDenied) {
                btn.setAttribute('aria-disabled', 'true');
                btn.disabled = true;
            }
            var labelText = (track.name || track.lang || ('Âm thanh ' + (idx + 1)));
            btn.textContent = labelText;
            if (isActive || (!activeAudioLabel && !trackDenied)) {
                activeAudioLabel = labelText;
            }
            btn.addEventListener('click', function () {
                if (trackDenied) {
                    return;
                }
                hls.audioTrack = idx;
                renderAudioOptions(doc, container, hls, state, sectionEl);
            });
            container.appendChild(btn);
        });
        syncSettingsHubFromHls(doc, null, { audio: { available: true, label: activeAudioLabel || 'Mặc định' } });
        return tracks.length;
    }

    function renderNativeAudioOptions(doc, container, video, sectionEl) {
        if (!doc || !container || !video) {
            setSectionHidden(sectionEl, true);
            return 0;
        }
        container.replaceChildren();
        var nativeTracks = video.audioTracks;
        if (!nativeTracks || typeof nativeTracks.length !== 'number' || nativeTracks.length === 0) {
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, video && video._screenPlayerController, { audio: { available: false, label: '' } });
            return 0;
        }
        var items = [];
        for (var i = 0; i < nativeTracks.length; i++) {
            var track = nativeTracks[i];
            if (track) {
                items.push({ index: i, label: track.label || track.language || ('Âm thanh ' + (i + 1)), enabled: Boolean(track.enabled), ref: track });
            }
        }
        if (items.length === 0) {
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, video && video._screenPlayerController, { audio: { available: false, label: '' } });
            return 0;
        }
        setSectionHidden(sectionEl, false);
        var activeNativeAudio = items.find(function (it) { return it.enabled; }) || items[0];
        syncSettingsHubFromHls(doc, video && video._screenPlayerController, {
            audio: { available: true, label: activeNativeAudio ? activeNativeAudio.label : 'Mặc định' }
        });
        items.forEach(function (item) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            btn.className = 'screen-player-speed-option' + (item.enabled ? ' is-active' : '');
            btn.setAttribute('role', 'menuitemradio');
            btn.setAttribute('aria-checked', item.enabled ? 'true' : 'false');
            btn.setAttribute('data-audio-index', String(item.index));
            btn.textContent = item.label;
            btn.addEventListener('click', function () {
                items.forEach(function (other) {
                    try {
                        other.ref.enabled = (other.index === item.index);
                    } catch (_) {}
                });
                renderNativeAudioOptions(doc, container, video, sectionEl);
            });
            container.appendChild(btn);
        });
        return items.length;
    }

    function isTrackDeniedInUrl(url, state) {
        var parsed = parseWorkerTokenUrl(url);
        return Boolean(parsed && parsed.trackId && state && state.exhaustedTracks[parsed.trackId]);
    }

    function formatQualityLabel(lvl, idx) {
        if (!lvl) {
            return 'Mức ' + ((idx || 0) + 1);
        }
        var width = typeof lvl.width === 'number' && isFinite(lvl.width) ? lvl.width : 0;
        var height = typeof lvl.height === 'number' && isFinite(lvl.height) ? lvl.height : 0;
        var longEdge = Math.max(width, height);
        if (longEdge >= 3840 || height >= 2160) {
            return '4K (2160p)';
        }
        if (longEdge >= 1920 || height >= 1080) {
            return '1080p';
        }
        if (longEdge >= 1280 || height >= 720) {
            return '720p';
        }
        if (height > 0) {
            return height + 'p';
        }
        return 'Mức ' + ((idx || 0) + 1);
    }

    function isAutoQualityEnabled(hls, qualityState) {
        if (qualityState && typeof qualityState.requestedManualLevel === 'number') {
            if (typeof hls.autoLevelEnabled === 'boolean') {
                return hls.autoLevelEnabled;
            }
            return qualityState.requestedManualLevel === -1;
        }
        if (!hls) {
            return true;
        }
        if (typeof hls.autoLevelEnabled === 'boolean') {
            return hls.autoLevelEnabled;
        }
        if (typeof hls.manualLevel === 'number') {
            return hls.manualLevel === -1;
        }
        return hls.currentLevel === -1;
    }

    function getDeliveredQualityLevelIndex(hls) {
        if (!hls || !Array.isArray(hls.levels) || hls.levels.length === 0) {
            return -1;
        }
        if (typeof hls.currentLevel === 'number' && hls.currentLevel >= 0 && hls.currentLevel < hls.levels.length) {
            return hls.currentLevel;
        }
        if (typeof hls.loadLevel === 'number' && hls.loadLevel >= 0 && hls.loadLevel < hls.levels.length) {
            return hls.loadLevel;
        }
        return -1;
    }

    function buildQualityChoices(levels) {
        if (!Array.isArray(levels) || levels.length === 0) {
            return [];
        }
        var byLabel = {};
        var order = [];
        for (var idx = 0; idx < levels.length; idx++) {
            var lvl = levels[idx];
            var label = formatQualityLabel(lvl, idx);
            var bitrate = (lvl && typeof lvl.bitrate === 'number' && isFinite(lvl.bitrate)) ? lvl.bitrate : 0;
            if (!Object.prototype.hasOwnProperty.call(byLabel, label)) {
                byLabel[label] = { index: idx, label: label, bitrate: bitrate, matchedIndices: [idx] };
                order.push(label);
            } else {
                byLabel[label].matchedIndices.push(idx);
                if (bitrate > byLabel[label].bitrate) {
                    byLabel[label].index = idx;
                    byLabel[label].bitrate = bitrate;
                }
            }
        }
        return order.map(function (label) { return byLabel[label]; });
    }

    function hasMp4Fallback(wrap) {
        if (!wrap || typeof wrap.getAttribute !== 'function') {
            return false;
        }
        var src = wrap.getAttribute('data-video-src');
        return typeof src === 'string' && src.trim().length > 0;
    }

    function showHlsUnavailableState(doc, wrap, hybridPanel, message, playerController) {
        if (hybridPanel) {
            setSectionHidden(hybridPanel, true);
        }
        syncSettingsHubFromHls(doc, playerController, {
            quality: { available: false, label: '' },
            audio: { available: false, label: '' }
        });
        if (wrap && typeof wrap.setAttribute === 'function') {
            wrap.setAttribute('data-playback-mode', 'HLS_UNAVAILABLE');
        }
        if (playerController && typeof playerController.setPlaybackMode === 'function') {
            playerController.setPlaybackMode('HLS_UNAVAILABLE');
        }
        var finalMsg = message || 'Không thể phát video lúc này. Vui lòng thử lại sau.';
        if (playerController && typeof playerController.showError === 'function') {
            playerController.showError(finalMsg);
            return 'HLS_UNAVAILABLE';
        }
        if (doc && typeof doc.getElementById === 'function') {
            var errorCard = doc.getElementById('screenPlayerError');
            var errorMsg = doc.getElementById('screenPlayerErrorMessage');
            if (errorMsg) {
                errorMsg.textContent = finalMsg;
            }
            if (errorCard) {
                setSectionHidden(errorCard, false);
            }
        }
        return 'HLS_UNAVAILABLE';
    }

    function renderQualityOptions(doc, container, hls, qualityState, sectionEl) {
        var singleNoteEl = (doc && typeof doc.getElementById === 'function')
            ? doc.getElementById('screenPlayerQualitySingleNote')
            : null;
        if (!doc || !container || !hls || !Array.isArray(hls.levels) || hls.levels.length === 0) {
            if (container && typeof container.replaceChildren === 'function') {
                container.replaceChildren();
            }
            setSectionHidden(singleNoteEl, true);
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, null, { quality: { available: false, label: '' } });
            return 0;
        }
        var choices = buildQualityChoices(hls.levels);
        container.replaceChildren();
        if (choices.length === 0) {
            setSectionHidden(singleNoteEl, true);
            setSectionHidden(sectionEl, true);
            syncSettingsHubFromHls(doc, null, { quality: { available: false, label: '' } });
            return 0;
        }
        setSectionHidden(sectionEl, false);

        if (choices.length === 1) {
            // Single-tier package (CP06-B2): display one truthful fixed quality option without a fake Auto switcher
            var singleChoice = choices[0];
            var singleBtn = doc.createElement('button');
            singleBtn.type = 'button';
            singleBtn.className = 'screen-player-speed-option is-active';
            singleBtn.setAttribute('role', 'menuitemradio');
            singleBtn.setAttribute('aria-checked', 'true');
            singleBtn.setAttribute('data-quality-level', String(singleChoice.index));
            singleBtn.setAttribute('data-quality-single', 'true');
            singleBtn.textContent = singleChoice.label;
            container.appendChild(singleBtn);
            setSectionHidden(singleNoteEl, false);
            syncSettingsHubFromHls(doc, null, { quality: { available: true, label: singleChoice.label } });
            return 1;
        }
        setSectionHidden(singleNoteEl, true);

        var autoActive = isAutoQualityEnabled(hls, qualityState);
        var deliveredIdx = getDeliveredQualityLevelIndex(hls);
        var deliveredLabel = (deliveredIdx >= 0 && hls.levels[deliveredIdx])
            ? formatQualityLabel(hls.levels[deliveredIdx], deliveredIdx)
            : '';

        var activeManualIdx = -1;
        if (!autoActive) {
            if (typeof hls.manualLevel === 'number' && hls.manualLevel >= 0) {
                activeManualIdx = hls.manualLevel;
            } else if (qualityState && typeof qualityState.requestedManualLevel === 'number' && qualityState.requestedManualLevel >= 0) {
                activeManualIdx = qualityState.requestedManualLevel;
            } else if (typeof hls.currentLevel === 'number' && hls.currentLevel >= 0) {
                activeManualIdx = hls.currentLevel;
            }
        }

        var autoBtn = doc.createElement('button');
        autoBtn.type = 'button';
        autoBtn.className = 'screen-player-speed-option' + (autoActive ? ' is-active' : '');
        autoBtn.setAttribute('role', 'menuitemradio');
        autoBtn.setAttribute('aria-checked', autoActive ? 'true' : 'false');
        autoBtn.setAttribute('data-quality-level', '-1');
        autoBtn.textContent = (autoActive && deliveredLabel)
            ? ('Tự động (' + deliveredLabel + ')')
            : 'Tự động';
        autoBtn.addEventListener('click', function () {
            if (qualityState) {
                qualityState.requestedManualLevel = -1;
            }
            hls.currentLevel = -1;
            renderQualityOptions(doc, container, hls, qualityState, sectionEl);
        });
        container.appendChild(autoBtn);

        var activeQualitySummary = (autoActive && deliveredLabel)
            ? ('Tự động (' + deliveredLabel + ')')
            : (autoActive ? 'Tự động' : '');
        choices.forEach(function (choice) {
            var isManualActive = !autoActive && choice.matchedIndices.indexOf(activeManualIdx) !== -1;
            if (isManualActive) {
                activeQualitySummary = choice.label;
            }
            var btn = doc.createElement('button');
            btn.type = 'button';
            btn.className = 'screen-player-speed-option' + (isManualActive ? ' is-active' : '');
            btn.setAttribute('role', 'menuitemradio');
            btn.setAttribute('aria-checked', isManualActive ? 'true' : 'false');
            btn.setAttribute('data-quality-level', String(choice.index));
            btn.textContent = choice.label;
            btn.addEventListener('click', function () {
                if (qualityState) {
                    qualityState.requestedManualLevel = choice.index;
                }
                hls.currentLevel = choice.index;
                renderQualityOptions(doc, container, hls, qualityState, sectionEl);
            });
            container.appendChild(btn);
        });

        syncSettingsHubFromHls(doc, null, {
            quality: { available: true, label: activeQualitySummary || 'Tự động' }
        });
        return choices.length;
    }

    async function renewPrivateAudioToken(fetchFn, doc, tokenRenewalUrl, trackId) {
        if (!tokenRenewalUrl) {
            throw new Error('Token renewal endpoint not permitted for this session.');
        }
        var headers = Object.assign({ 'Content-Type': 'application/json' }, readCsrfHeaderAndToken(doc));
        var resp = await fetchFn(tokenRenewalUrl, {
            method: 'POST',
            credentials: 'same-origin',
            headers: headers,
            body: JSON.stringify({ trackId: trackId })
        });
        if (!resp || !resp.ok) {
            var err = new Error('Token renewal denied with status ' + (resp ? resp.status : 'unknown'));
            err.status = resp ? resp.status : 0;
            throw err;
        }
        return resp.json();
    }

    function createTokenAwareLoaderClass(HlsCtor, state) {
        var BaseLoader = (HlsCtor && HlsCtor.DefaultConfig && HlsCtor.DefaultConfig.loader)
            ? HlsCtor.DefaultConfig.loader
            : null;
        if (!BaseLoader) {
            return null;
        }

        return function TokenAwareHlsLoader(config) {
            var inner = new BaseLoader(config);
            var destroyed = false;

            function load(context, loaderConfig, callbacks) {
                if (destroyed) {
                    return;
                }
                var parsed = parseWorkerTokenUrl(context && context.url);
                if (!parsed || !parsed.trackId) {
                    return inner.load(context, loaderConfig, callbacks);
                }

                var trackId = parsed.trackId;
                if (state.exhaustedTracks[trackId]) {
                    state.onTrackDenied(trackId);
                    if (callbacks && typeof callbacks.onError === 'function') {
                        callbacks.onError({ code: 403, text: 'Private audio track denied' }, context, null, null);
                    }
                    return;
                }

                var nowSec = state.nowSeconds();
                var latestEntry = state.trackCache[trackId];
                if (latestEntry && latestEntry.exp > (parsed.exp || 0)) {
                    var cachedRewritten = rewriteUrlWithToken(parsed, latestEntry.workerPlaylistUrl);
                    if (cachedRewritten) {
                        context.url = cachedRewritten;
                        parsed = parseWorkerTokenUrl(context.url);
                    }
                }

                var effectiveExp = latestEntry ? latestEntry.exp : (parsed.exp || 0);
                var needsProactiveRefresh = effectiveExp <= (nowSec + TOKEN_EXPIRY_SAFETY_MARGIN_SECONDS);

                var dispatchWithAuthRecovery = function (attempt) {
                    var wrappedCallbacks = Object.assign({}, callbacks, {
                        onError: function (response, errCtx, networkDetails, stats) {
                            var code = response && response.code ? response.code : 0;
                            if ((code === 401 || code === 403) && attempt < MAX_AUTH_RETRIES_PER_TRACK && !state.exhaustedTracks[trackId]) {
                                state.refreshTrackToken(trackId).then(function (refreshed) {
                                    if (destroyed) {
                                        return;
                                    }
                                    var updatedUrl = rewriteUrlWithToken(parsed, refreshed.workerPlaylistUrl);
                                    if (!updatedUrl) {
                                        throw new Error('Malformed refreshed Worker URL');
                                    }
                                    errCtx.url = updatedUrl;
                                    dispatchWithAuthRecovery(attempt + 1);
                                }).catch(function () {
                                    state.exhaustedTracks[trackId] = true;
                                    state.onTrackDenied(trackId);
                                    if (callbacks && typeof callbacks.onError === 'function') {
                                        callbacks.onError(response, errCtx, networkDetails, stats);
                                    }
                                });
                                return;
                            }
                            if (code === 401 || code === 403) {
                                state.exhaustedTracks[trackId] = true;
                                state.onTrackDenied(trackId);
                            }
                            if (callbacks && typeof callbacks.onError === 'function') {
                                callbacks.onError(response, errCtx, networkDetails, stats);
                            }
                        }
                    });
                    return inner.load(context, loaderConfig, wrappedCallbacks);
                };

                if (needsProactiveRefresh) {
                    state.refreshTrackToken(trackId).then(function (refreshed) {
                        if (destroyed) {
                            return;
                        }
                        var updatedUrl = rewriteUrlWithToken(parsed, refreshed.workerPlaylistUrl);
                        if (updatedUrl) {
                            context.url = updatedUrl;
                            parsed = parseWorkerTokenUrl(context.url);
                        }
                        dispatchWithAuthRecovery(1);
                    }).catch(function () {
                        state.exhaustedTracks[trackId] = true;
                        state.onTrackDenied(trackId);
                        if (callbacks && typeof callbacks.onError === 'function') {
                            callbacks.onError({ code: 403, text: 'Private token refresh failed' }, context, null, null);
                        }
                    });
                    return;
                }

                return dispatchWithAuthRecovery(0);
            }

            return {
                load: load,
                abort: function () {
                    if (typeof inner.abort === 'function') {
                        inner.abort();
                    }
                },
                destroy: function () {
                    destroyed = true;
                    if (typeof inner.destroy === 'function') {
                        inner.destroy();
                    }
                },
                get stats() { return inner.stats; },
                get context() { return inner.context; }
            };
        };
    }

    function loadPinnedHlsLibraryIfNeeded(doc, deps) {
        if (deps && 'Hls' in deps) {
            return Promise.resolve(deps.Hls);
        }
        if (typeof window !== 'undefined' && window.Hls) {
            return Promise.resolve(window.Hls);
        }
        if (deps && typeof deps.loadHlsLibrary === 'function') {
            return Promise.resolve(deps.loadHlsLibrary(PINNED_HLS_JS_URL));
        }
        if (!doc || !doc.head || typeof doc.createElement !== 'function'
                || (typeof window !== 'undefined' && typeof window.MediaSource !== 'function')) {
            return Promise.resolve(null);
        }
        if (sharedHlsLoadPromise) {
            return sharedHlsLoadPromise;
        }
        sharedHlsLoadPromise = new Promise(function (resolve) {
            var script = doc.createElement('script');
            script.src = PINNED_HLS_JS_URL;
            script.async = true;
            if (typeof script.setAttribute === 'function') {
                script.setAttribute('data-kiemlai-hls-vendor', PINNED_HLS_JS_VERSION);
                script.setAttribute('integrity', PINNED_HLS_JS_INTEGRITY);
            } else {
                script.integrity = PINNED_HLS_JS_INTEGRITY;
            }
            script.onload = function () {
                var loaded = (typeof window !== 'undefined' && window.Hls) ? window.Hls : null;
                if (!loaded) {
                    sharedHlsLoadPromise = null;
                }
                resolve(loaded);
            };
            script.onerror = function () {
                sharedHlsLoadPromise = null;
                if (script.parentNode && typeof script.parentNode.removeChild === 'function') {
                    try { script.parentNode.removeChild(script); } catch (_) {}
                }
                resolve(null);
            };
            doc.head.appendChild(script);
        });
        return sharedHlsLoadPromise;
    }

    function isUnsupportedCodecOrDecodeError(data) {
        if (!data || typeof data !== 'object') {
            return false;
        }
        var details = typeof data.details === 'string' ? data.details : '';
        if (details === 'manifestIncompatibleCodecsError'
                || details === 'bufferAddCodecError'
                || details === 'bufferIncompatibleCodecsError'
                || details === 'fragParsingError') {
            return true;
        }
        var reason = typeof data.reason === 'string' ? data.reason.toLowerCase() : '';
        return reason.indexOf('codec') !== -1
                && (reason.indexOf('not supported') !== -1 || reason.indexOf('incompatible') !== -1);
    }

    function isSingleFourKPackage(hls) {
        if (!hls || !Array.isArray(hls.levels) || hls.levels.length === 0) {
            return false;
        }
        var choices = buildQualityChoices(hls.levels);
        return choices.length === 1 && choices[0].label === '4K (2160p)';
    }

    function buildFatalPlaybackErrorMessage(hls, data) {
        var codecOrDecode = isUnsupportedCodecOrDecodeError(data);
        var isMedia = data && data.type === 'mediaError';
        if ((codecOrDecode || isMedia) && isSingleFourKPackage(hls)) {
            return 'Thiết bị hoặc trình duyệt hiện tại không hỗ trợ giải mã video 4K (2160p) của tập phim này. Vui lòng thử trên thiết bị hỗ trợ phát 4K hoặc liên hệ quản trị viên.';
        }
        if (codecOrDecode) {
            return 'Thiết bị hoặc trình duyệt hiện tại không hỗ trợ định dạng mã hóa video của tập phim này. Vui lòng thử trình duyệt hoặc thiết bị khác.';
        }
        return 'Không thể phát video lúc này. Vui lòng kiểm tra kết nối mạng hoặc bấm Thử lại.';
    }

    function restoreProgressiveMp4Fallback(doc, hls, video, wrap, hybridPanel, modeLabel, playerController, unavailableMessage) {
        var resumeTime = (video && typeof video.currentTime === 'number' && isFinite(video.currentTime))
            ? video.currentTime
            : 0;
        if (hls && typeof hls.destroy === 'function') {
            try { hls.destroy(); } catch (_) {}
        }
        if (hybridPanel) {
            setSectionHidden(hybridPanel, true);
        }
        syncSettingsHubFromHls(doc, playerController, {
            quality: { available: false, label: '' },
            audio: { available: false, label: '' }
        });
        if (!hasMp4Fallback(wrap)) {
            return showHlsUnavailableState(
                doc,
                wrap,
                hybridPanel,
                unavailableMessage || 'Không thể phát video lúc này. Vui lòng kiểm tra kết nối mạng hoặc bấm Thử lại.',
                playerController
            );
        }
        var targetMode = modeLabel || 'MP4_FALLBACK';
        if (wrap && typeof wrap.setAttribute === 'function') {
            wrap.setAttribute('data-playback-mode', targetMode);
        }
        if (playerController && typeof playerController.setPlaybackMode === 'function') {
            playerController.setPlaybackMode(targetMode);
        }
        var mp4Src = wrap ? wrap.getAttribute('data-video-src') : null;
        if (video && mp4Src) {
            video.src = mp4Src;
            if (resumeTime > 0) {
                try { video.currentTime = resumeTime; } catch (_) {}
            }
        }
        return targetMode;
    }

    function switchToSafePublicAudioOrMp4(doc, hls, video, cfg, state, wrap, hybridPanel, playerController) {
        var tracks = (hls && Array.isArray(hls.audioTracks)) ? hls.audioTracks : [];
        for (var i = 0; i < tracks.length; i++) {
            var url = tracks[i] && tracks[i].url ? tracks[i].url : '';
            if (!TOKEN_PATH_RE.test(url)) {
                hls.audioTrack = i;
                return 'SWITCHED_PUBLIC_AUDIO';
            }
        }
        var outcome = restoreProgressiveMp4Fallback(doc, hls, video, wrap, hybridPanel, 'MP4_FALLBACK', playerController);
        return outcome === 'HLS_UNAVAILABLE' ? 'HLS_UNAVAILABLE' : 'FELL_BACK_TO_MP4';
    }

    function isAuthDenialError(data) {
        var code = data && data.response && typeof data.response.code === 'number'
            ? data.response.code
            : 0;
        return code === 401 || code === 403;
    }

    function init(rootDoc, deps) {
        var doc = rootDoc || (typeof document !== 'undefined' ? document : null);
        if (!doc || typeof doc.getElementById !== 'function') {
            return Promise.resolve({ mode: 'NO_DOM' });
        }
        var wrap = doc.getElementById('screenPlayerWrap');
        var video = doc.getElementById('screenWatchVideo');
        if (!wrap || !video) {
            return Promise.resolve({ mode: 'NO_PLAYER' });
        }

        // Clean up any previous HLS session on this video before re-initializing
        if (video._screenPlayerHlsController && typeof video._screenPlayerHlsController.destroy === 'function') {
            video._screenPlayerHlsController.destroy();
        }

        var playerController = video._screenPlayerController || null;
        var subtitleSection = doc.getElementById('screenPlayerSubtitleSettings');
        var subtitleContainer = doc.getElementById('screenPlayerSubtitleOptions');
        var hybridPanel = doc.getElementById('screenPlayerHybridSettings');
        var qualitySection = doc.getElementById('screenPlayerQualitySection');
        var audioSection = doc.getElementById('screenPlayerAudioSection');
        var audioContainer = doc.getElementById('screenPlayerAudioOptions');
        var qualityContainer = doc.getElementById('screenPlayerQualityOptions');

        var currentGen = 0;
        var destroyed = false;
        var currentMode = hasMp4Fallback(wrap) ? 'MP4_FALLBACK' : 'HLS_PENDING';
        var activeSourceIdentity = normalizeSourceIdentity(
            (playerController && typeof playerController.getProgressSourceKey === 'function'
                ? playerController.getProgressSourceKey()
                : '')
            || (typeof wrap.getAttribute === 'function' ? wrap.getAttribute('data-progress-source-key') : '')
            || (typeof wrap.getAttribute === 'function' ? wrap.getAttribute('data-video-src') : '')
        );
        var activeHls = null;
        var activeAbortController = null;
        var activeRecoveryTimer = null;
        var activeRecovering = false;
        var nativeMetadataHandler = null;
        var nativeBootstrapErrorHandler = null;
        var nativeAudioChangeHandler = null;
        var textTrackChangeHandler = null;
        var playingResetHandler = null;
        var ownPageHideHandler = null;
        var ownPageShowHandler = null;
        var tornDownByPageHide = false;

        var setTimeoutFn = (deps && typeof deps.setTimeout === 'function') ? deps.setTimeout : setTimeout;
        var clearTimeoutFn = (deps && typeof deps.clearTimeout === 'function') ? deps.clearTimeout : clearTimeout;

        function clearRecoveryTimer() {
            if (activeRecoveryTimer !== null) {
                clearTimeoutFn(activeRecoveryTimer);
                activeRecoveryTimer = null;
            }
            activeRecovering = false;
        }

        function abortInFlightConfig() {
            if (activeAbortController && typeof activeAbortController.abort === 'function') {
                try { activeAbortController.abort(); } catch (_) {}
            }
            activeAbortController = null;
        }

        function detachMediaListeners() {
            if (nativeMetadataHandler && typeof video.removeEventListener === 'function') {
                video.removeEventListener('loadedmetadata', nativeMetadataHandler);
            }
            nativeMetadataHandler = null;

            if (nativeBootstrapErrorHandler && typeof video.removeEventListener === 'function') {
                video.removeEventListener('error', nativeBootstrapErrorHandler);
            }
            nativeBootstrapErrorHandler = null;

            if (playingResetHandler && typeof video.removeEventListener === 'function') {
                video.removeEventListener('playing', playingResetHandler);
            }
            playingResetHandler = null;

            if (nativeAudioChangeHandler && video.audioTracks && typeof video.audioTracks.removeEventListener === 'function') {
                video.audioTracks.removeEventListener('change', nativeAudioChangeHandler);
                video.audioTracks.removeEventListener('addtrack', nativeAudioChangeHandler);
            }
            nativeAudioChangeHandler = null;

            if (textTrackChangeHandler && video.textTracks && typeof video.textTracks.removeEventListener === 'function') {
                video.textTracks.removeEventListener('addtrack', textTrackChangeHandler);
                video.textTracks.removeEventListener('change', textTrackChangeHandler);
            }
            textTrackChangeHandler = null;
        }

        function teardownActiveInstance() {
            clearRecoveryTimer();
            abortInFlightConfig();
            detachMediaListeners();
            if (activeHls && typeof activeHls.destroy === 'function') {
                try { activeHls.destroy(); } catch (_) {}
            }
            activeHls = null;
        }

        function destroy() {
            if (destroyed) {
                return;
            }
            destroyed = true;
            currentGen++;
            teardownActiveInstance();
            var globalWin = typeof window !== 'undefined' ? window : null;
            if (globalWin && typeof globalWin.removeEventListener === 'function') {
                if (ownPageHideHandler) {
                    globalWin.removeEventListener('pagehide', ownPageHideHandler);
                }
                if (ownPageShowHandler) {
                    globalWin.removeEventListener('pageshow', ownPageShowHandler);
                }
            }
            ownPageHideHandler = null;
            ownPageShowHandler = null;
            if (typeof unsubscribeSubtitleState === 'function') {
                try { unsubscribeSubtitleState(); } catch (_) {}
                unsubscribeSubtitleState = null;
            }
            if (video._screenPlayerHlsController === lifecycleController) {
                video._screenPlayerHlsController = null;
            }
        }

        function handleUnavailableOrFallback(reasonMessage) {
            setSectionHidden(qualitySection, true);
            setSectionHidden(audioSection, true);
            syncSettingsHubFromHls(doc, playerController, {
                quality: { available: false, label: '' },
                audio: { available: false, label: '' }
            });
            if (!hasMp4Fallback(wrap)) {
                currentMode = showHlsUnavailableState(doc, wrap, hybridPanel, reasonMessage, playerController);
                return { mode: currentMode, destroy: destroy, retry: retryPlayback };
            }
            currentMode = 'MP4_FALLBACK';
            setSectionHidden(hybridPanel, true);
            wrap.setAttribute('data-playback-mode', currentMode);
            if (playerController && typeof playerController.setPlaybackMode === 'function') {
                playerController.setPlaybackMode(currentMode);
            }
            attachTextTrackListener();
            renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);
            return { mode: currentMode, destroy: destroy, retry: retryPlayback };
        }

        var unsubscribeSubtitleState = (playerController && typeof playerController.onSubtitleStateChange === 'function')
            ? playerController.onSubtitleStateChange(function () {
                if (!destroyed) {
                    renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video, playerController);
                }
            })
            : null;

        function attachTextTrackListener() {
            if (video.textTracks && typeof video.textTracks.addEventListener === 'function') {
                if (textTrackChangeHandler && typeof video.textTracks.removeEventListener === 'function') {
                    video.textTracks.removeEventListener('addtrack', textTrackChangeHandler);
                    video.textTracks.removeEventListener('change', textTrackChangeHandler);
                }
                textTrackChangeHandler = function () {
                    renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video, playerController);
                };
                video.textTracks.addEventListener('addtrack', textTrackChangeHandler);
                video.textTracks.addEventListener('change', textTrackChangeHandler);
            }
        }

        async function startSession(startOptions) {
            var gen = ++currentGen;
            var opts = startOptions || {};
            teardownActiveInstance();

            if (destroyed) {
                return { mode: 'DESTROYED', destroy: destroy, retry: retryPlayback };
            }

            renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);

            var entryId = wrap.getAttribute('data-entry-id');
            if (!entryId) {
                return handleUnavailableOrFallback('Video hiện chưa sẵn sàng phát. Vui lòng thử lại sau.');
            }

            var fetchFn = (deps && deps.fetch) ? deps.fetch : (typeof fetch === 'function' ? fetch : null);
            var nowSecondsFn = (deps && typeof deps.nowSeconds === 'function')
                ? deps.nowSeconds
                : function () { return Math.floor(Date.now() / 1000); };
            if (!fetchFn) {
                return handleUnavailableOrFallback('Trình duyệt của bạn hiện không hỗ trợ phát video này.');
            }

            var cfg = null;
            var usedBootstrap = false;
            var sourceRefreshAttempt = (typeof opts.sourceRefreshAttempt === 'number' && opts.sourceRefreshAttempt > 0)
                ? opts.sourceRefreshAttempt
                : 0;
            var bootstrapEnabled = !opts.isRetry
                && !opts.forceConfigFetch
                && !(deps && deps.forceConfigFetch)
                && wrap.getAttribute('data-hybrid-bootstrap') === 'true';
            var bootstrapManifestUrl = bootstrapEnabled ? wrap.getAttribute('data-hybrid-manifest-url') : '';
            var bootstrapSourceIdentity = bootstrapEnabled
                ? normalizeSourceIdentity(wrap.getAttribute('data-progress-source-key'))
                : '';
            if (bootstrapEnabled && bootstrapManifestUrl && bootstrapManifestUrl.trim() && bootstrapSourceIdentity) {
                usedBootstrap = true;
                cfg = {
                    enabled: true,
                    manifestUrl: bootstrapManifestUrl.trim(),
                    tokenRenewalUrl: null,
                    subtitles: [],
                    sourceIdentity: bootstrapSourceIdentity
                };
            } else {
                var fetchOpts = { credentials: 'same-origin' };
                if (typeof AbortController === 'function') {
                    activeAbortController = new AbortController();
                    fetchOpts.signal = activeAbortController.signal;
                }

                var configResp;
                try {
                    configResp = await fetchFn('/api/screen/entries/' + entryId + '/hybrid-playback-config', fetchOpts);
                } catch (_) {
                    if (destroyed || gen !== currentGen) {
                        return { mode: 'STALE', destroy: destroy, retry: retryPlayback };
                    }
                    return handleUnavailableOrFallback('Không thể kết nối máy chủ để tải video. Vui lòng kiểm tra kết nối mạng và thử lại.');
                }
                activeAbortController = null;

                if (destroyed || gen !== currentGen) {
                    return { mode: 'STALE', destroy: destroy, retry: retryPlayback };
                }

                if (!configResp || !configResp.ok) {
                    return handleUnavailableOrFallback('Video hiện chưa sẵn sàng phát. Vui lòng thử lại sau.');
                }

                try {
                    cfg = await configResp.json();
                } catch (_) {
                    if (destroyed || gen !== currentGen) {
                        return { mode: 'STALE', destroy: destroy, retry: retryPlayback };
                    }
                    return handleUnavailableOrFallback('Không thể đọc cấu hình phát video. Vui lòng thử lại sau.');
                }

                if (destroyed || gen !== currentGen) {
                    return { mode: 'STALE', destroy: destroy, retry: retryPlayback };
                }
            }

            if (!cfg || !cfg.enabled || !cfg.manifestUrl) {
                return handleUnavailableOrFallback('Video hiện chưa sẵn sàng phát. Vui lòng thử lại sau.');
            }

            var previousSourceIdentity = activeSourceIdentity;
            var nextSourceIdentity = normalizeSourceIdentity(cfg.sourceIdentity);
            var sourceTransition = 'UNCHANGED';
            var currentSourceGen = (playerController && typeof playerController.getSourceIdentityGeneration === 'function')
                ? playerController.getSourceIdentityGeneration()
                : null;

            if (nextSourceIdentity) {
                if (playerController && typeof playerController.setProgressSourceKey === 'function') {
                    var updateRes = playerController.setProgressSourceKey(nextSourceIdentity);
                    if (updateRes && typeof updateRes === 'object') {
                        sourceTransition = updateRes.status || classifySourceIdentityTransition(previousSourceIdentity, nextSourceIdentity);
                        if (typeof updateRes.generation === 'number') {
                            currentSourceGen = updateRes.generation;
                        }
                    } else {
                        sourceTransition = classifySourceIdentityTransition(previousSourceIdentity, nextSourceIdentity);
                    }
                } else {
                    sourceTransition = classifySourceIdentityTransition(previousSourceIdentity, nextSourceIdentity);
                    if (wrap && typeof wrap.setAttribute === 'function') {
                        wrap.setAttribute('data-progress-source-key', nextSourceIdentity);
                    }
                }
                activeSourceIdentity = nextSourceIdentity;
            }

            var requestedSourceIncompatible = Boolean(
                opts.sourceKey
                && nextSourceIdentity
                && classifySourceIdentityTransition(opts.sourceKey, nextSourceIdentity) === 'INCOMPATIBLE'
            );
            var sourceReplaced = (sourceTransition === 'INCOMPATIBLE') || requestedSourceIncompatible;

            if (sourceReplaced) {
                try {
                    if (typeof video.currentTime === 'number' && video.currentTime > 0) {
                        video.currentTime = 0;
                    }
                } catch (_) {}
            }

            var HlsCtor = await loadPinnedHlsLibraryIfNeeded(doc, deps);

            if (destroyed || gen !== currentGen) {
                return { mode: 'STALE', destroy: destroy, retry: retryPlayback };
            }

            var preservedPosition = 0;
            if (!sourceReplaced) {
                preservedPosition = (typeof opts.resumePosition === 'number' && isFinite(opts.resumePosition) && opts.resumePosition > 0)
                    ? opts.resumePosition
                    : ((typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime > 0)
                        ? video.currentTime
                        : 0);
            }

            if (HlsCtor && typeof HlsCtor.isSupported === 'function' && HlsCtor.isSupported()) {
                attachWebVttSubtitles(doc, video, cfg.subtitles);
                if (playerController && typeof playerController.refreshSubtitleTracks === 'function') {
                    playerController.refreshSubtitleTracks({ preserveOff: true });
                }
                renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video, playerController);
                attachTextTrackListener();

                var inflightRefresh = {};
                var hlsRef = null;
                var qualityState = { requestedManualLevel: -1 };
                var networkRetryCount = 0;
                var mediaRetryCount = 0;
                var fellBackOnFatalError = false;

                var state = {
                    trackCache: {},
                    exhaustedTracks: {},
                    nowSeconds: nowSecondsFn,
                    refreshTrackToken: function (trackId) {
                        if (inflightRefresh[trackId]) {
                            return inflightRefresh[trackId];
                        }
                        inflightRefresh[trackId] = renewPrivateAudioToken(fetchFn, doc, cfg.tokenRenewalUrl, trackId)
                            .then(function (data) {
                                var parsedRef = parseWorkerTokenUrl(data && data.workerPlaylistUrl);
                                state.trackCache[trackId] = {
                                    exp: (data && data.expiresAtEpochSeconds) || (parsedRef && parsedRef.exp) || 0,
                                    workerPlaylistUrl: data.workerPlaylistUrl
                                };
                                delete inflightRefresh[trackId];
                                return data;
                            })
                            .catch(function (err) {
                                delete inflightRefresh[trackId];
                                throw err;
                            });
                        return inflightRefresh[trackId];
                    },
                    onTrackDenied: function () {
                        var action = switchToSafePublicAudioOrMp4(doc, hlsRef, video, cfg, state, wrap, hybridPanel, playerController);
                        if (action === 'HLS_UNAVAILABLE') {
                            currentMode = 'HLS_UNAVAILABLE';
                        } else if (action === 'FELL_BACK_TO_MP4') {
                            currentMode = 'MP4_FALLBACK';
                        }
                        renderAudioOptions(doc, audioContainer, hlsRef, state, audioSection);
                        syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);
                        return action;
                    }
                };

                var tokenAwareLoader = createTokenAwareLoaderClass(HlsCtor, state);
                var hlsConfig = {
                    enableWorker: true,
                    lowLatencyMode: false
                };
                if (tokenAwareLoader) {
                    hlsConfig.loader = tokenAwareLoader;
                }
                var hls = new HlsCtor(hlsConfig);
                hlsRef = hls;
                activeHls = hls;

                var pinnedManifestUrl = appendExpectedSourceParam(cfg.manifestUrl, nextSourceIdentity);
                hls.loadSource(pinnedManifestUrl);
                hls.attachMedia(video);
                currentMode = 'HLS_JS';
                wrap.setAttribute('data-playback-mode', currentMode);
                if (playerController && typeof playerController.setPlaybackMode === 'function') {
                    playerController.setPlaybackMode(currentMode);
                }
                if (playerController && typeof playerController.hideError === 'function') {
                    playerController.hideError();
                }

                if (hybridPanel) {
                    setSectionHidden(hybridPanel, false);
                }

                var resetRecoveryBudgets = function () {
                    networkRetryCount = 0;
                    mediaRetryCount = 0;
                    activeRecovering = false;
                };

                playingResetHandler = resetRecoveryBudgets;
                if (typeof video.addEventListener === 'function') {
                    video.addEventListener('playing', playingResetHandler);
                }

                var events = HlsCtor.Events || {};
                var evManifestParsed = events.MANIFEST_PARSED || 'hlsManifestParsed';
                var evAudioUpdated = events.AUDIO_TRACKS_UPDATED || 'hlsAudioTracksUpdated';
                var evLevelSwitched = events.LEVEL_SWITCHED || 'hlsLevelSwitched';
                var evFragBuffered = events.FRAG_BUFFERED || 'hlsFragBuffered';
                var evError = events.ERROR || 'hlsError';

                if (typeof hls.on === 'function') {
                    hls.on(evManifestParsed, function () {
                        if (destroyed || gen !== currentGen) {
                            return;
                        }
                        if (preservedPosition > 0) {
                            try { video.currentTime = preservedPosition; } catch (_) {}
                        }
                        renderQualityOptions(doc, qualityContainer, hls, qualityState, qualitySection);
                        renderAudioOptions(doc, audioContainer, hls, state, audioSection);
                        syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);
                        if (playerController && typeof playerController.onHlsMediaReady === 'function') {
                            playerController.onHlsMediaReady({
                                sourceKey: activeSourceIdentity,
                                sourceGeneration: currentSourceGen
                            });
                        }
                        if (opts.shouldPlay && typeof video.play === 'function') {
                            try {
                                var p = video.play();
                                if (p && typeof p.catch === 'function') {
                                    p.catch(function () {});
                                }
                            } catch (_) {}
                        }
                    });

                    hls.on(evLevelSwitched, function () {
                        if (destroyed || gen !== currentGen) {
                            return;
                        }
                        renderQualityOptions(doc, qualityContainer, hls, qualityState, qualitySection);
                        if (video && video._screenVideoSubtitleStage && typeof video._screenVideoSubtitleStage.scheduleUpdate === 'function') {
                            video._screenVideoSubtitleStage.scheduleUpdate();
                        }
                    });

                    hls.on(evAudioUpdated, function () {
                        if (destroyed || gen !== currentGen) {
                            return;
                        }
                        renderAudioOptions(doc, audioContainer, hls, state, audioSection);
                        syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);
                    });

                    hls.on(evFragBuffered, function () {
                        if (!destroyed && gen === currentGen) {
                            resetRecoveryBudgets();
                        }
                    });

                    hls.on(evError, function (_ev, data) {
                        if (destroyed || gen !== currentGen || !data || fellBackOnFatalError) {
                            return;
                        }

                        // CP03-R2: Manifest rejected with HTTP 409 because the episode's video sourceIdentity changed
                        // between SSR/config and manifest fetch. Discard stale bootstrap, invalidate stale resume/seeks,
                        // and re-fetch authoritative /hybrid-playback-config once (bounded; never infinite loop).
                        if (isSourceIdentityMismatchError(data) && sourceRefreshAttempt < 1) {
                            fellBackOnFatalError = true;
                            if (wrap && typeof wrap.setAttribute === 'function') {
                                wrap.setAttribute('data-hybrid-bootstrap', 'false');
                            }
                            clearRecoveryTimer();
                            startSession({
                                isRetry: true,
                                forceConfigFetch: true,
                                sourceRefreshAttempt: sourceRefreshAttempt + 1,
                                sourceKey: activeSourceIdentity,
                                resumePosition: 0,
                                shouldPlay: Boolean(opts.shouldPlay)
                            });
                            return;
                        }

                        if (!data.fatal) {
                            return;
                        }

                        var errorTypes = HlsCtor.ErrorTypes || { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
                        var isNetwork = data.type === errorTypes.NETWORK_ERROR || data.type === 'networkError';
                        var isMedia = data.type === errorTypes.MEDIA_ERROR || data.type === 'mediaError';
                        var unsupportedCodec = isUnsupportedCodecOrDecodeError(data);

                        if (isNetwork && !isAuthDenialError(data) && typeof hls.startLoad === 'function' && networkRetryCount < MAX_NETWORK_RETRIES) {
                            var delayMs = NETWORK_RETRY_BACKOFF_MS[Math.min(networkRetryCount, NETWORK_RETRY_BACKOFF_MS.length - 1)];
                            networkRetryCount++;
                            activeRecovering = true;
                            clearRecoveryTimer();
                            activeRecovering = true;
                            activeRecoveryTimer = setTimeoutFn(function () {
                                activeRecoveryTimer = null;
                                if (destroyed || gen !== currentGen || activeHls !== hls) {
                                    return;
                                }
                                try {
                                    hls.startLoad();
                                } catch (_) {
                                    activeRecovering = false;
                                }
                            }, delayMs);
                            return;
                        }

                        if (!unsupportedCodec && isMedia && typeof hls.recoverMediaError === 'function' && mediaRetryCount < MAX_MEDIA_RETRIES) {
                            mediaRetryCount++;
                            activeRecovering = true;
                            try {
                                if (mediaRetryCount === 2 && typeof hls.swapAudioCodec === 'function') {
                                    hls.swapAudioCodec();
                                }
                                hls.recoverMediaError();
                                return;
                            } catch (_) {
                                activeRecovering = false;
                            }
                        }

                        fellBackOnFatalError = true;
                        clearRecoveryTimer();
                        activeHls = null;
                        var fatalErrorMessage = buildFatalPlaybackErrorMessage(hls, data);
                        currentMode = restoreProgressiveMp4Fallback(
                            doc,
                            hls,
                            video,
                            wrap,
                            hybridPanel,
                            'MP4_FALLBACK_AFTER_HLS_ERROR',
                            playerController,
                            fatalErrorMessage
                        );
                    });
                }

                return {
                    mode: 'HLS_JS',
                    hls: hls,
                    loaderClass: tokenAwareLoader,
                    state: state,
                    qualityState: qualityState,
                    getRecoveryStats: function () {
                        return { networkRetries: networkRetryCount, mediaRetries: mediaRetryCount };
                    },
                    renewToken: function (trackId) {
                        return state.refreshTrackToken(trackId);
                    },
                    retry: retryPlayback,
                    destroy: destroy
                };
            }

            if (typeof video.canPlayType === 'function' && video.canPlayType('application/vnd.apple.mpegurl')) {
                // Safari/iOS native HLS: custom MSE loader interception is unavailable, so
                // private token renewal cannot be performed natively. Fail closed conservatively.
                if (cfg.tokenRenewalUrl) {
                    return handleUnavailableOrFallback('Trình duyệt hiện tại không hỗ trợ luồng âm thanh riêng tư cho tập phim này.');
                }

                // Keep inline playback attributes intact for iOS Safari
                video.playsInline = true;
                if (typeof video.setAttribute === 'function') {
                    video.setAttribute('playsinline', '');
                    video.setAttribute('webkit-playsinline', '');
                }

                attachWebVttSubtitles(doc, video, cfg.subtitles);
                if (playerController && typeof playerController.refreshSubtitleTracks === 'function') {
                    playerController.refreshSubtitleTracks({ preserveOff: true });
                }
                renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video, playerController);
                attachTextTrackListener();

                // Native Safari HLS does not expose manual ABR quality ladder -> never render fake quality choices
                setSectionHidden(qualitySection, true);
                if (qualityContainer && typeof qualityContainer.replaceChildren === 'function') {
                    qualityContainer.replaceChildren();
                }

                renderNativeAudioOptions(doc, audioContainer, video, audioSection);
                syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);

                if (video.audioTracks && typeof video.audioTracks.addEventListener === 'function') {
                    nativeAudioChangeHandler = function () {
                        if (destroyed || gen !== currentGen) {
                            return;
                        }
                        renderNativeAudioOptions(doc, audioContainer, video, audioSection);
                        syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);
                    };
                    video.audioTracks.addEventListener('change', nativeAudioChangeHandler);
                    video.audioTracks.addEventListener('addtrack', nativeAudioChangeHandler);
                }

                nativeMetadataHandler = function () {
                    if (destroyed || gen !== currentGen) {
                        return;
                    }
                    if (nativeBootstrapErrorHandler && typeof video.removeEventListener === 'function') {
                        video.removeEventListener('error', nativeBootstrapErrorHandler);
                        nativeBootstrapErrorHandler = null;
                    }
                    if (preservedPosition > 0) {
                        try { video.currentTime = preservedPosition; } catch (_) {}
                    }
                    renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);
                    renderNativeAudioOptions(doc, audioContainer, video, audioSection);
                    syncHybridPanelVisibility(hybridPanel, qualitySection, audioSection, qualityContainer, audioContainer);
                    if (playerController && typeof playerController.onHlsMediaReady === 'function') {
                        playerController.onHlsMediaReady({
                            sourceKey: activeSourceIdentity,
                            sourceGeneration: currentSourceGen
                        });
                    }
                };
                if (typeof video.addEventListener === 'function') {
                    video.addEventListener('loadedmetadata', nativeMetadataHandler);
                    if (usedBootstrap && sourceRefreshAttempt < 1) {
                        nativeBootstrapErrorHandler = function () {
                            if (destroyed || gen !== currentGen) {
                                return;
                            }
                            if (wrap && typeof wrap.setAttribute === 'function') {
                                wrap.setAttribute('data-hybrid-bootstrap', 'false');
                            }
                            startSession({
                                isRetry: true,
                                forceConfigFetch: true,
                                sourceRefreshAttempt: sourceRefreshAttempt + 1,
                                sourceKey: activeSourceIdentity,
                                resumePosition: 0,
                                shouldPlay: Boolean(opts.shouldPlay)
                            });
                        };
                        video.addEventListener('error', nativeBootstrapErrorHandler);
                    }
                }

                video.src = appendExpectedSourceParam(cfg.manifestUrl, nextSourceIdentity);
                currentMode = 'NATIVE_HLS_SAFARI';
                wrap.setAttribute('data-playback-mode', currentMode);
                if (playerController && typeof playerController.setPlaybackMode === 'function') {
                    playerController.setPlaybackMode(currentMode);
                }
                if (playerController && typeof playerController.hideError === 'function') {
                    playerController.hideError();
                }

                if (opts.shouldPlay && typeof video.play === 'function') {
                    try {
                        var nativePlay = video.play();
                        if (nativePlay && typeof nativePlay.catch === 'function') {
                            nativePlay.catch(function () {});
                        }
                    } catch (_) {}
                }

                return {
                    mode: 'NATIVE_HLS_SAFARI',
                    retry: retryPlayback,
                    destroy: destroy
                };
            }

            return handleUnavailableOrFallback('Trình duyệt của bạn hiện không hỗ trợ phát video này.');
        }

        function retryPlayback(retryOpts) {
            if (destroyed) {
                return Promise.resolve({ mode: 'DESTROYED' });
            }
            tornDownByPageHide = false;
            var merged = retryOpts ? Object.assign({ isRetry: true }, retryOpts) : { shouldPlay: true, isRetry: true };
            return startSession(merged);
        }

        function onPageHide() {
            if (destroyed) {
                return;
            }
            tornDownByPageHide = true;
            currentGen++;
            teardownActiveInstance();
        }

        function onPageShow(e) {
            if (destroyed || !tornDownByPageHide) {
                return;
            }
            if (e && e.persisted) {
                tornDownByPageHide = false;
                startSession({ shouldPlay: false, isRetry: true });
            }
        }

        var lifecycleController = {
            retry: retryPlayback,
            destroy: destroy,
            getMode: function () { return currentMode; },
            isRecovering: function () { return activeRecovering; },
            onPageHide: onPageHide,
            onPageShow: onPageShow
        };

        video._screenPlayerHlsController = lifecycleController;

        if (playerController && typeof playerController.registerHlsBridge === 'function') {
            playerController.registerHlsBridge(lifecycleController);
        } else {
            var globalWin = typeof window !== 'undefined' ? window : null;
            if (globalWin && typeof globalWin.addEventListener === 'function') {
                ownPageHideHandler = onPageHide;
                ownPageShowHandler = onPageShow;
                globalWin.addEventListener('pagehide', ownPageHideHandler);
                globalWin.addEventListener('pageshow', ownPageShowHandler);
            }
        }

        return startSession({ shouldPlay: false });
    }

    return {
        PINNED_HLS_JS_VERSION: PINNED_HLS_JS_VERSION,
        PINNED_HLS_JS_URL: PINNED_HLS_JS_URL,
        PINNED_HLS_JS_INTEGRITY: PINNED_HLS_JS_INTEGRITY,
        MAX_AUTH_RETRIES_PER_TRACK: MAX_AUTH_RETRIES_PER_TRACK,
        MAX_NETWORK_RETRIES: MAX_NETWORK_RETRIES,
        MAX_MEDIA_RETRIES: MAX_MEDIA_RETRIES,
        init: init,
        isUnsupportedCodecOrDecodeError: isUnsupportedCodecOrDecodeError,
        buildFatalPlaybackErrorMessage: buildFatalPlaybackErrorMessage,
        formatQualityLabel: formatQualityLabel,
        isAutoQualityEnabled: isAutoQualityEnabled,
        buildQualityChoices: buildQualityChoices,
        hasMp4Fallback: hasMp4Fallback,
        renderQualityOptions: renderQualityOptions,
        renewPrivateAudioToken: renewPrivateAudioToken,
        attachWebVttSubtitles: attachWebVttSubtitles,
        renderSubtitleOptions: renderSubtitleOptions,
        renderAudioOptions: renderAudioOptions,
        renderNativeAudioOptions: renderNativeAudioOptions,
        createTokenAwareLoaderClass: createTokenAwareLoaderClass,
        parseWorkerTokenUrl: parseWorkerTokenUrl,
        classifySourceIdentityTransition: classifySourceIdentityTransition,
        loadPinnedHlsLibraryIfNeeded: loadPinnedHlsLibraryIfNeeded,
        _resetHlsLoaderState: _resetHlsLoaderState
    };
}));
