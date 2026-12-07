/**
 * Progressive Hybrid HLS Player Extension for KiemLai Screen (MS-08 OFFLINE-MASTER01-CORRECTIVE01).
 *
 * Design:
 * - Queries `/api/screen/entries/{entryId}/hybrid-playback-config` on watch pages.
 * - Preserves progressive MP4 playback seamlessly whenever config returns 404, disabled,
 *   incompatible packages, missing MSE/hls.js support, or script loading failure.
 * - Lazy-loads pinned `hls.js@1.5.18` only after backend confirms hybrid HLS is enabled & READY.
 * - Integrates private audio token expiry checks & bounded retry-on-401/403 directly into a
 *   custom `hls.js` loader so expired tokens never loop indefinitely across playback, pause/resume,
 *   or seeking. On denial/exhaustion, falls back cleanly to default public audio or MP4.
 * - Keeps Safari native HLS conservative (custom MSE loader interception unavailable; private
 *   audio renewal/switching disabled/restricted natively).
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenPlayerHls = factory();
    }
}(typeof self !== 'undefined' ? self : this, function () {
    'use strict';

    var PINNED_HLS_JS_URL = 'https://cdn.jsdelivr.net/npm/hls.js@1.5.18/dist/hls.min.js';
    var TOKEN_PATH_RE = /\/t\/([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)\/([a-zA-Z0-9_.-]+)$/;
    var TOKEN_EXPIRY_SAFETY_MARGIN_SECONDS = 30;
    var MAX_AUTH_RETRIES_PER_TRACK = 2;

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

    function renderSubtitleOptions(doc, sectionEl, container, video) {
        if (!doc || !container || !video) {
            return;
        }
        var textTracks = video.textTracks;
        var trackList = [];
        if (textTracks && typeof textTracks.length === 'number') {
            for (var i = 0; i < textTracks.length; i++) {
                var tt = textTracks[i];
                if (tt && (tt.kind === 'subtitles' || tt.kind === 'captions' || !tt.kind)) {
                    trackList.push({ index: i, label: tt.label || tt.language || ('Phụ đề ' + (i + 1)), mode: tt.mode, ref: tt });
                }
            }
        }
        container.replaceChildren();
        if (trackList.length === 0) {
            if (sectionEl) sectionEl.hidden = true;
            return;
        }
        if (sectionEl) sectionEl.hidden = false;

        var anyShowing = trackList.some(function (t) { return t.mode === 'showing'; });

        var offBtn = doc.createElement('button');
        offBtn.type = 'button';
        offBtn.className = 'screen-player-speed-option' + (!anyShowing ? ' is-active' : '');
        offBtn.textContent = 'Tắt';
        offBtn.addEventListener('click', function () {
            trackList.forEach(function (t) { t.ref.mode = 'disabled'; });
            renderSubtitleOptions(doc, sectionEl, container, video);
        });
        container.appendChild(offBtn);

        trackList.forEach(function (item) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            btn.className = 'screen-player-speed-option' + (item.mode === 'showing' ? ' is-active' : '');
            btn.textContent = item.label;
            btn.addEventListener('click', function () {
                trackList.forEach(function (t) {
                    t.ref.mode = (t.index === item.index) ? 'showing' : 'disabled';
                });
                renderSubtitleOptions(doc, sectionEl, container, video);
            });
            container.appendChild(btn);
        });
    }

    function renderAudioOptions(doc, container, hls, state) {
        if (!doc || !container) {
            return;
        }
        container.replaceChildren();
        var tracks = (hls && Array.isArray(hls.audioTracks)) ? hls.audioTracks : [];
        tracks.forEach(function (track, idx) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            var trackDenied = state && track && track.url && isTrackDeniedInUrl(track.url, state);
            btn.className = 'screen-player-speed-option'
                + (hls.audioTrack === idx ? ' is-active' : '')
                + (trackDenied ? ' is-locked' : '');
            btn.setAttribute('data-audio-index', String(idx));
            if (trackDenied) {
                btn.setAttribute('aria-disabled', 'true');
                btn.disabled = true;
            }
            btn.textContent = (track.name || track.lang || ('Audio ' + (idx + 1)));
            btn.addEventListener('click', function () {
                if (trackDenied) {
                    return;
                }
                hls.audioTrack = idx;
                renderAudioOptions(doc, container, hls, state);
            });
            container.appendChild(btn);
        });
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

    function hasMp4Fallback(wrap) {
        if (!wrap || typeof wrap.getAttribute !== 'function') {
            return false;
        }
        var src = wrap.getAttribute('data-video-src');
        return typeof src === 'string' && src.trim().length > 0;
    }

    function showHlsUnavailableState(doc, wrap, hybridPanel, message) {
        if (hybridPanel) {
            hybridPanel.hidden = true;
        }
        if (wrap && typeof wrap.setAttribute === 'function') {
            wrap.setAttribute('data-playback-mode', 'HLS_UNAVAILABLE');
        }
        if (doc && typeof doc.getElementById === 'function') {
            var errorCard = doc.getElementById('screenPlayerError');
            var errorMsg = doc.getElementById('screenPlayerErrorMessage');
            if (errorMsg) {
                errorMsg.textContent = message || 'Không thể tải luồng phát HLS cho video này. Vui lòng thử lại sau.';
            }
            if (errorCard) {
                errorCard.hidden = false;
            }
        }
        return 'HLS_UNAVAILABLE';
    }

    function renderQualityOptions(doc, container, hls) {
        if (!doc || !container || !hls || !Array.isArray(hls.levels) || hls.levels.length === 0) {
            return;
        }
        container.replaceChildren();
        var autoBtn = doc.createElement('button');
        autoBtn.type = 'button';
        autoBtn.className = 'screen-player-speed-option' + (hls.currentLevel === -1 ? ' is-active' : '');
        autoBtn.textContent = 'Tự động';
        autoBtn.addEventListener('click', function () {
            hls.currentLevel = -1;
            renderQualityOptions(doc, container, hls);
        });
        container.appendChild(autoBtn);

        hls.levels.forEach(function (lvl, idx) {
            var btn = doc.createElement('button');
            btn.type = 'button';
            btn.className = 'screen-player-speed-option' + (hls.currentLevel === idx ? ' is-active' : '');
            btn.textContent = formatQualityLabel(lvl, idx);
            btn.addEventListener('click', function () {
                hls.currentLevel = idx;
                renderQualityOptions(doc, container, hls);
            });
            container.appendChild(btn);
        });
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
            return deps.loadHlsLibrary(PINNED_HLS_JS_URL);
        }
        if (!doc || !doc.head || typeof doc.createElement !== 'function'
                || (typeof window !== 'undefined' && typeof window.MediaSource !== 'function')) {
            return Promise.resolve(null);
        }
        return new Promise(function (resolve) {
            var script = doc.createElement('script');
            script.src = PINNED_HLS_JS_URL;
            script.async = true;
            script.onload = function () {
                resolve(typeof window !== 'undefined' ? window.Hls || null : null);
            };
            script.onerror = function () {
                resolve(null);
            };
            doc.head.appendChild(script);
        });
    }

    function restoreProgressiveMp4Fallback(doc, hls, video, wrap, hybridPanel, modeLabel) {
        var resumeTime = (video && typeof video.currentTime === 'number' && isFinite(video.currentTime))
            ? video.currentTime
            : 0;
        if (hls && typeof hls.destroy === 'function') {
            try { hls.destroy(); } catch (_) {}
        }
        if (hybridPanel) {
            hybridPanel.hidden = true;
        }
        if (!hasMp4Fallback(wrap)) {
            return showHlsUnavailableState(
                doc,
                wrap,
                hybridPanel,
                'Không thể phát luồng video HLS. Video này phát trực tuyến hoàn toàn bằng HLS và không có bản MP4 dự phòng.'
            );
        }
        if (wrap && typeof wrap.setAttribute === 'function') {
            wrap.setAttribute('data-playback-mode', modeLabel || 'MP4_FALLBACK');
        }
        var mp4Src = wrap ? wrap.getAttribute('data-video-src') : null;
        if (video && mp4Src) {
            video.src = mp4Src;
            if (resumeTime > 0) {
                try { video.currentTime = resumeTime; } catch (_) {}
            }
        }
        return modeLabel || 'MP4_FALLBACK';
    }

    function switchToSafePublicAudioOrMp4(doc, hls, video, cfg, state, wrap, hybridPanel) {
        var tracks = (hls && Array.isArray(hls.audioTracks)) ? hls.audioTracks : [];
        for (var i = 0; i < tracks.length; i++) {
            var url = tracks[i] && tracks[i].url ? tracks[i].url : '';
            if (!TOKEN_PATH_RE.test(url)) {
                hls.audioTrack = i;
                return 'SWITCHED_PUBLIC_AUDIO';
            }
        }
        var outcome = restoreProgressiveMp4Fallback(doc, hls, video, wrap, hybridPanel, 'MP4_FALLBACK');
        return outcome === 'HLS_UNAVAILABLE' ? 'HLS_UNAVAILABLE' : 'FELL_BACK_TO_MP4';
    }

    async function init(rootDoc, deps) {
        var doc = rootDoc || (typeof document !== 'undefined' ? document : null);
        if (!doc || typeof doc.getElementById !== 'function') {
            return { mode: 'NO_DOM' };
        }
        var wrap = doc.getElementById('screenPlayerWrap');
        var video = doc.getElementById('screenWatchVideo');
        if (!wrap || !video) {
            return { mode: 'NO_PLAYER' };
        }
        var subtitleSection = doc.getElementById('screenPlayerSubtitleSettings');
        var subtitleContainer = doc.getElementById('screenPlayerSubtitleOptions');
        renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);

        var hybridPanel = doc.getElementById('screenPlayerHybridSettings');
        var audioContainer = doc.getElementById('screenPlayerAudioOptions');
        var qualityContainer = doc.getElementById('screenPlayerQualityOptions');

        function handleUnavailableOrFallback(reasonMessage) {
            if (!hasMp4Fallback(wrap)) {
                showHlsUnavailableState(doc, wrap, hybridPanel, reasonMessage);
                return { mode: 'HLS_UNAVAILABLE' };
            }
            wrap.setAttribute('data-playback-mode', 'MP4_FALLBACK');
            return { mode: 'MP4_FALLBACK' };
        }

        var entryId = wrap.getAttribute('data-entry-id');
        if (!entryId) {
            return handleUnavailableOrFallback('Thiếu mã tập phim để khởi tạo trình phát HLS.');
        }

        var fetchFn = (deps && deps.fetch) ? deps.fetch : (typeof fetch === 'function' ? fetch : null);
        var nowSecondsFn = (deps && typeof deps.nowSeconds === 'function')
            ? deps.nowSeconds
            : function () { return Math.floor(Date.now() / 1000); };
        if (!fetchFn) {
            return handleUnavailableOrFallback('Trình duyệt không hỗ trợ tải cấu hình phát HLS.');
        }

        var configResp;
        try {
            configResp = await fetchFn('/api/screen/entries/' + entryId + '/hybrid-playback-config', {
                credentials: 'same-origin'
            });
        } catch (_) {
            return handleUnavailableOrFallback('Không thể kết nối máy chủ để tải luồng phát HLS.');
        }

        if (!configResp || !configResp.ok) {
            return handleUnavailableOrFallback('Luồng phát HLS hiện chưa sẵn sàng cho tập phim này.');
        }

        var cfg = await configResp.json();
        if (!cfg || !cfg.enabled || !cfg.manifestUrl) {
            return handleUnavailableOrFallback('Luồng phát HLS chưa được kích hoạt cho tập phim này.');
        }

        var HlsCtor = await loadPinnedHlsLibraryIfNeeded(doc, deps);

        if (HlsCtor && typeof HlsCtor.isSupported === 'function' && HlsCtor.isSupported()) {
            attachWebVttSubtitles(doc, video, cfg.subtitles);
            renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);

            var inflightRefresh = {};
            var hlsRef = null;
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
                    var action = switchToSafePublicAudioOrMp4(doc, hlsRef, video, cfg, state, wrap, hybridPanel);
                    renderAudioOptions(doc, audioContainer, hlsRef, state);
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
            var fellBackOnFatalError = false;

            var preservedPosition = (typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime > 0)
                ? video.currentTime
                : 0;

            hls.loadSource(cfg.manifestUrl);
            hls.attachMedia(video);
            wrap.setAttribute('data-playback-mode', 'HLS_JS');

            if (hybridPanel) {
                hybridPanel.hidden = false;
            }

            if (typeof hls.on === 'function') {
                hls.on(HlsCtor.Events ? HlsCtor.Events.MANIFEST_PARSED : 'hlsManifestParsed', function () {
                    if (preservedPosition > 0) {
                        try { video.currentTime = preservedPosition; } catch (_) {}
                    }
                    renderQualityOptions(doc, qualityContainer, hls);
                    renderAudioOptions(doc, audioContainer, hls, state);
                });
                hls.on(HlsCtor.Events ? HlsCtor.Events.AUDIO_TRACKS_UPDATED : 'hlsAudioTracksUpdated', function () {
                    renderAudioOptions(doc, audioContainer, hls, state);
                });
                hls.on(HlsCtor.Events ? HlsCtor.Events.ERROR : 'hlsError', function (_ev, data) {
                    if (data && data.fatal && !fellBackOnFatalError) {
                        fellBackOnFatalError = true;
                        restoreProgressiveMp4Fallback(doc, hls, video, wrap, hybridPanel, 'MP4_FALLBACK_AFTER_HLS_ERROR');
                    }
                });
            }

            return {
                mode: 'HLS_JS',
                hls: hls,
                loaderClass: tokenAwareLoader,
                state: state,
                renewToken: function (trackId) {
                    return state.refreshTrackToken(trackId);
                }
            };
        }

        if (typeof video.canPlayType === 'function' && video.canPlayType('application/vnd.apple.mpegurl')) {
            // Safari native HLS fallback: cannot refresh private Worker signed URLs via custom MSE loader.
            // Only activate when session has no private token renewal requirement; otherwise preserve MP4 fallback.
            if (cfg.tokenRenewalUrl) {
                return handleUnavailableOrFallback('Trình duyệt hiện tại không hỗ trợ làm mới phiên âm thanh bảo vệ qua HLS gốc.');
            }
            attachWebVttSubtitles(doc, video, cfg.subtitles);
            renderSubtitleOptions(doc, subtitleSection, subtitleContainer, video);
            video.src = cfg.manifestUrl;
            wrap.setAttribute('data-playback-mode', 'NATIVE_HLS_SAFARI');
            return { mode: 'NATIVE_HLS_SAFARI' };
        }

        return handleUnavailableOrFallback('Trình duyệt của bạn không hỗ trợ phát trực tuyến HLS.');
    }

    return {
        PINNED_HLS_JS_URL: PINNED_HLS_JS_URL,
        MAX_AUTH_RETRIES_PER_TRACK: MAX_AUTH_RETRIES_PER_TRACK,
        init: init,
        formatQualityLabel: formatQualityLabel,
        hasMp4Fallback: hasMp4Fallback,
        renderQualityOptions: renderQualityOptions,
        renewPrivateAudioToken: renewPrivateAudioToken,
        attachWebVttSubtitles: attachWebVttSubtitles,
        renderSubtitleOptions: renderSubtitleOptions,
        renderAudioOptions: renderAudioOptions,
        createTokenAwareLoaderClass: createTokenAwareLoaderClass,
        parseWorkerTokenUrl: parseWorkerTokenUrl
    };
}));
