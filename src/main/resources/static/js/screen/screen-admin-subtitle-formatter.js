/**
 * Screen Admin Subtitle Preview & Lightweight WebVTT Presentation Formatter UI
 * (MS08-HI-CLOSURE-AND-WEBVTT-FORMATTER01 + CORRECTIVE01 — IMP-01, R1, R4, R5, FMT-01..FMT-31).
 *
 * Supports:
 * - New-subtitle workflow (mode='create'): Import local .vtt -> Format -> Preview against HLS/MP4
 *   -> Export without persistence -> Single final DRAFT upload (POST /tracks/subtitles/upload).
 * - Existing-subtitle workflow (mode='format'): Load existing .vtt -> Format -> Preview -> Save/Replace
 *   (POST /tracks/subtitles/{id}/replace with expectedCurrentMediaAssetId).
 * - Preview-only workflow (mode='preview'): Read-only HLS/MP4 video + WebVTT preview.
 *
 * Guarantees:
 * - Monotonic sessionId & AbortController/FileReader fencing so late async responses from a closed
 *   or superseded session can never mutate a newer session (R4).
 * - Single active preview player instance; zero full-video JS Blob downloads.
 * - Zero HTTP requests per formatting keystroke/slider move (all live preview is local Blob URL).
 * - Sparse per-cue overrides and non-destructive opening (R5).
 * - Mandatory semantic/timing preservation gate before Export or Save.
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(
            require('./screen-webvtt-formatter-core.js'),
            require('./screen-video-subtitle-stage.js'),
            require('./screen-webvtt-editing-core.js'),
            require('./screen-webvtt-draft-store.js')
        );
    } else {
        root.ScreenAdminSubtitleFormatter = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenVideoSubtitleStage,
            root.ScreenWebVttEditingCore,
            root.ScreenWebVttDraftStore
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (Core, StageApi, EditingCore, DraftStore) {
    'use strict';

    var HLS_VENDOR_SCRIPT_URL = '/js/vendor/hls.js-1.5.18/hls.min.js';
    var PREVIEW_DEBOUNCE_MS = 140;
    var DEFAULT_AUTOSAVE_DEBOUNCE_MS = 700;
    var DEFAULT_AUTOSAVE_MAX_WAIT_MS = 2500;
    var hlsLoadPromise = null;

    function ensureHlsJsLoaded(doc, win) {
        var targetWin = win || (typeof window !== 'undefined' ? window : null);
        var targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        if (targetWin && typeof targetWin.Hls === 'function') {
            return Promise.resolve(targetWin.Hls);
        }
        if (!targetDoc || !targetDoc.head) {
            return Promise.resolve(null);
        }
        if (hlsLoadPromise) {
            return hlsLoadPromise;
        }
        hlsLoadPromise = new Promise(function (resolve) {
            var existing = targetDoc.querySelector('script[data-kl-hls-vendor="true"]');
            if (existing && targetWin && typeof targetWin.Hls === 'function') {
                resolve(targetWin.Hls);
                return;
            }
            var script = targetDoc.createElement('script');
            script.src = HLS_VENDOR_SCRIPT_URL;
            script.async = true;
            script.setAttribute('data-kl-hls-vendor', 'true');
            script.onload = function () {
                resolve(targetWin && typeof targetWin.Hls === 'function' ? targetWin.Hls : null);
            };
            script.onerror = function () {
                hlsLoadPromise = null;
                resolve(null);
            };
            targetDoc.head.appendChild(script);
        });
        return hlsLoadPromise;
    }

    function formatPreviewClock(sec) {
        if (typeof sec !== 'number' || !isFinite(sec) || sec < 0) return '0:00';
        var total = Math.floor(sec);
        var mins = Math.floor(total / 60);
        var rem = total % 60;
        return mins + ':' + (rem < 10 ? '0' + rem : String(rem));
    }

    /**
     * Shared Admin Video Preview Controller supporting video-relative fitted HLS/MP4 stage,
     * external non-overlapping controls, wrapper fullscreen, Document/Native PiP, and clean teardown.
     */
    function AdminVideoPreviewController(options) {
        this.videoEl = options.videoEl || null;
        this.viewportEl = options.viewportEl || null;
        this.stageBoxEl = options.stageBoxEl || null;
        this.controlsEl = options.controlsEl || null;
        this.playPauseBtn = options.playPauseBtn || null;
        this.seekSliderEl = options.seekSliderEl || null;
        this.timeDisplayEl = options.timeDisplayEl || null;
        this.muteBtn = options.muteBtn || null;
        this.pipBtn = options.pipBtn || null;
        this.fullscreenBtn = options.fullscreenBtn || null;
        this.statusEl = options.statusEl || null;
        this.tracksApi = options.tracksApi || '';
        this.fetchFn = options.fetchFn || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        this.win = options.win || (typeof window !== 'undefined' ? window : null);
        this.doc = options.doc || (typeof document !== 'undefined' ? document : null);
        this.urlApi = options.urlApi || (typeof URL !== 'undefined' ? URL : null);
        this.hlsLoader = options.hlsLoader || ensureHlsJsLoaded;
        this.stageApi = options.stageApi || StageApi || null;

        this.hlsInstance = null;
        this.stageController = null;
        this.pipController = null;
        this.activeTrackEl = null;
        this.activeBlobUrl = null;
        this.debounceTimer = null;
        this.abortController = null;
        this.loadSeq = 0;
        this.mode = 'IDLE';
        this.destroyed = false;
        this._boundPageHide = this.destroy.bind(this);
        this._controlCleanups = [];

        if (this.win && typeof this.win.addEventListener === 'function') {
            this.win.addEventListener('pagehide', this._boundPageHide);
        }

        // Disable native <video controls> when our external non-overlapping control bar is present
        // so browser native-controls collision avoidance never shifts WebVTT subtitles upward!
        if (this.videoEl && this.controlsEl) {
            this.videoEl.controls = false;
            if (typeof this.videoEl.removeAttribute === 'function') {
                this.videoEl.removeAttribute('controls');
            }
        }

        var fitContainer = this.viewportEl || this.stageBoxEl || null;
        if (this.stageApi && fitContainer && this.videoEl && typeof this.stageApi.attachVideoSubtitleStage === 'function') {
            this.stageController = this.stageApi.attachVideoSubtitleStage({
                containerEl: fitContainer,
                videoEl: this.videoEl,
                win: this.win,
                doc: this.doc
            });
        }

        this._bindPreviewControls();
    }

    AdminVideoPreviewController.prototype._bindPreviewControls = function () {
        var self = this;
        var v = this.videoEl;
        if (!v) return;

        function bind(el, evt, fn) {
            if (!el || typeof el.addEventListener !== 'function') return;
            el.addEventListener(evt, fn);
            self._controlCleanups.push(function () {
                try { el.removeEventListener(evt, fn); } catch (_) {}
            });
        }

        function syncPlayState() {
            if (self.playPauseBtn) {
                self.playPauseBtn.textContent = v.paused ? 'Phát' : 'Tạm dừng';
            }
        }

        function syncMuteState() {
            if (self.muteBtn) {
                self.muteBtn.textContent = v.muted ? 'Tắt tiếng' : 'Âm';
            }
        }

        function syncTimeState() {
            var dur = (typeof v.duration === 'number' && isFinite(v.duration) && v.duration > 0) ? v.duration : 0;
            var cur = (typeof v.currentTime === 'number' && isFinite(v.currentTime) && v.currentTime >= 0) ? v.currentTime : 0;
            if (self.seekSliderEl) {
                self.seekSliderEl.max = String(dur > 0 ? dur : 100);
                self.seekSliderEl.value = String(dur > 0 ? Math.min(cur, dur) : 0);
            }
            if (self.timeDisplayEl) {
                self.timeDisplayEl.textContent = formatPreviewClock(cur) + ' / ' + formatPreviewClock(dur);
            }
        }

        function syncFsState() {
            var active = Boolean(self.doc && (self.doc.fullscreenElement || self.doc.webkitFullscreenElement));
            if (self.stageBoxEl && self.stageBoxEl.classList) {
                self.stageBoxEl.classList.toggle('is-fullscreen', active);
            }
            if (self.fullscreenBtn) {
                self.fullscreenBtn.textContent = active ? 'Thoát toàn màn hình' : 'Toàn màn hình';
            }
            if (self.stageController && typeof self.stageController.scheduleUpdate === 'function') {
                self.stageController.scheduleUpdate();
            }
        }

        bind(v, 'play', syncPlayState);
        bind(v, 'pause', syncPlayState);
        bind(v, 'ended', syncPlayState);
        bind(v, 'volumechange', syncMuteState);
        bind(v, 'timeupdate', syncTimeState);
        bind(v, 'durationchange', syncTimeState);
        bind(v, 'loadedmetadata', syncTimeState);
        bind(v, 'click', function () {
            if (self.controlsEl) {
                if (v.paused) {
                    var p = v.play();
                    if (p && typeof p.catch === 'function') p.catch(function () {});
                } else {
                    v.pause();
                }
            }
        });

        bind(this.playPauseBtn, 'click', function () {
            if (v.paused) {
                var p = v.play();
                if (p && typeof p.catch === 'function') p.catch(function () {});
            } else {
                v.pause();
            }
        });

        bind(this.seekSliderEl, 'input', function () {
            var target = parseFloat(self.seekSliderEl.value);
            if (isFinite(target)) {
                self.seekToSeconds(target);
            }
        });

        bind(this.muteBtn, 'click', function () {
            v.muted = !v.muted;
            syncMuteState();
        });

        bind(this.fullscreenBtn, 'click', function () {
            var target = self.stageBoxEl || self.viewportEl || v;
            var d = self.doc;
            try {
                if (d && (d.fullscreenElement || d.webkitFullscreenElement)) {
                    if (typeof d.exitFullscreen === 'function') {
                        var ep = d.exitFullscreen();
                        if (ep && typeof ep.catch === 'function') ep.catch(function () {});
                    } else if (typeof d.webkitExitFullscreen === 'function') {
                        d.webkitExitFullscreen();
                    }
                } else if (target && typeof target.requestFullscreen === 'function') {
                    var rp = target.requestFullscreen();
                    if (rp && typeof rp.catch === 'function') rp.catch(function () {});
                } else if (target && typeof target.webkitRequestFullscreen === 'function') {
                    target.webkitRequestFullscreen();
                }
            } catch (_) {}
        });

        bind(this.doc, 'fullscreenchange', syncFsState);
        bind(this.doc, 'webkitfullscreenchange', syncFsState);

        if (this.pipBtn && this.stageApi && typeof this.stageApi.createDocumentPipController === 'function') {
            this.pipController = this.stageApi.createDocumentPipController({
                stageHostEl: this.stageBoxEl || this.viewportEl,
                videoEl: v,
                stageController: this.stageController,
                win: this.win,
                doc: this.doc,
                chromeHeightPx: 42,
                onStateChange: function (st) {
                    if (self.pipBtn) {
                        self.pipBtn.textContent = (st && st.active) ? 'Thoát PiP' : 'PiP';
                    }
                }
            });
            var supported = this.pipController.isSupported();
            this.pipBtn.hidden = !supported;
            bind(this.pipBtn, 'click', function () {
                if (self.pipController) {
                    self.pipController.toggle();
                }
            });
        }

        syncPlayState();
        syncMuteState();
        syncTimeState();
    };

    AdminVideoPreviewController.prototype.setStatus = function (type, message) {
        if (!this.statusEl) return;
        if (!message) {
            this.statusEl.style.display = 'none';
            this.statusEl.textContent = '';
            return;
        }
        this.statusEl.style.display = 'block';
        this.statusEl.className = 'vtt-fmt-preview-status vtt-fmt-preview-status--' + (type || 'info');
        this.statusEl.textContent = message;
    };

    AdminVideoPreviewController.prototype.detachVideoSource = function () {
        if (this.abortController) {
            try { this.abortController.abort(); } catch (e) {}
            this.abortController = null;
        }
        if (this.hlsInstance) {
            try {
                if (typeof this.hlsInstance.stopLoad === 'function') this.hlsInstance.stopLoad();
                if (typeof this.hlsInstance.detachMedia === 'function') this.hlsInstance.detachMedia();
                if (typeof this.hlsInstance.destroy === 'function') this.hlsInstance.destroy();
            } catch (e) {}
            this.hlsInstance = null;
        }
        if (this.videoEl) {
            try { this.videoEl.pause(); } catch (e) {}
            try { this.videoEl.removeAttribute('src'); } catch (e) {}
            try { if (typeof this.videoEl.load === 'function') this.videoEl.load(); } catch (e) {}
        }
    };

    AdminVideoPreviewController.prototype.clearSubtitleTrack = function () {
        if (this.debounceTimer) {
            clearTimeout(this.debounceTimer);
            this.debounceTimer = null;
        }
        if (this.activeTrackEl && this.activeTrackEl.parentNode) {
            try {
                if (this.activeTrackEl.track) this.activeTrackEl.track.mode = 'disabled';
            } catch (e) {}
            this.activeTrackEl.parentNode.removeChild(this.activeTrackEl);
        }
        this.activeTrackEl = null;
        if (this.activeBlobUrl && this.urlApi && typeof this.urlApi.revokeObjectURL === 'function') {
            try { this.urlApi.revokeObjectURL(this.activeBlobUrl); } catch (e) {}
        }
        this.activeBlobUrl = null;
    };

    AdminVideoPreviewController.prototype.loadVideo = function () {
        var self = this;
        if (this.destroyed || !this.videoEl || !this.fetchFn || !this.tracksApi) {
            return Promise.resolve({ available: false, mode: 'UNAVAILABLE' });
        }
        var seq = ++this.loadSeq;
        this.detachVideoSource();
        this.setStatus('info', 'Đang kiểm tra nguồn video xem trước...');

        var fetchOpts = {
            credentials: 'same-origin',
            headers: { 'Accept': 'application/json' }
        };
        if (typeof AbortController !== 'undefined') {
            this.abortController = new AbortController();
            fetchOpts.signal = this.abortController.signal;
        }

        return this.fetchFn(this.tracksApi + '/preview-playback', fetchOpts).then(function (resp) {
            if (self.destroyed || seq !== self.loadSeq) {
                return null;
            }
            if (!resp.ok) {
                throw new Error('HTTP ' + resp.status);
            }
            return resp.json();
        }).then(function (info) {
            if (self.destroyed || seq !== self.loadSeq || info === null) {
                return { available: false, mode: 'CANCELLED' };
            }
            if (!info || !info.available) {
                self.mode = 'UNAVAILABLE';
                self.setStatus('warning', (info && info.reason) || 'Tập phim chưa có video khả dụng để xem trước.');
                return info || { available: false, mode: 'UNAVAILABLE' };
            }

            if (info.mode === 'HLS' && info.manifestUrl) {
                return self._attachHls(info.manifestUrl, seq).then(function () {
                    return info;
                });
            }

            if (info.mode === 'MP4' && info.mp4Url) {
                self.mode = 'MP4';
                self.videoEl.src = info.mp4Url;
                self.setStatus('success', 'Nguồn xem trước: Video MP4 trực tiếp.');
                return info;
            }

            self.mode = 'UNAVAILABLE';
            self.setStatus('warning', 'Không xác định được nguồn phát xem trước.');
            return { available: false, mode: 'UNAVAILABLE' };
        }).catch(function () {
            if (self.destroyed || seq !== self.loadSeq) {
                return { available: false, mode: 'CANCELLED' };
            }
            self.mode = 'UNAVAILABLE';
            self.setStatus('warning', 'Không thể nạp nguồn video xem trước. Bạn vẫn có thể định dạng và xuất tệp .vtt.');
            return { available: false, mode: 'UNAVAILABLE' };
        });
    };

    AdminVideoPreviewController.prototype._attachHls = function (manifestUrl, seq) {
        var self = this;
        var nativeCanPlay = this.videoEl && typeof this.videoEl.canPlayType === 'function'
            && this.videoEl.canPlayType('application/vnd.apple.mpegurl') !== '';

        return this.hlsLoader(this.doc, this.win).then(function (HlsCtor) {
            if (self.destroyed || seq !== self.loadSeq) return;
            if (HlsCtor && typeof HlsCtor.isSupported === 'function' && HlsCtor.isSupported()) {
                // Do NOT force xhr.withCredentials = true: normal same-origin XHR automatically carries
                // Admin session cookies for preview-manifest.m3u8, while cross-origin public CDN
                // child playlists and segments must use non-credentialed CORS requests.
                var hls = new HlsCtor({
                    enableWorker: true,
                    lowLatencyMode: false,
                    startLevel: -1
                });
                self.hlsInstance = hls;
                self.mode = 'HLS';
                hls.on(HlsCtor.Events.ERROR, function (_evt, data) {
                    if (!self.destroyed && data && data.fatal) {
                        self.setStatus('warning', 'Luồng HLS xem trước gặp sự cố tạm thời (' + (data.details || 'network') + ').');
                    }
                });
                if (HlsCtor.Events && HlsCtor.Events.LEVEL_SWITCHED) {
                    hls.on(HlsCtor.Events.LEVEL_SWITCHED, function () {
                        if (!self.destroyed && self.stageController && typeof self.stageController.scheduleUpdate === 'function') {
                            self.stageController.scheduleUpdate();
                        }
                    });
                }
                hls.loadSource(manifestUrl);
                hls.attachMedia(self.videoEl);
                self.setStatus('success', 'Nguồn xem trước: Luồng HLS thích ứng (không tải toàn bộ video).');
                return;
            }
            if (nativeCanPlay) {
                self.mode = 'HLS_NATIVE';
                self.videoEl.src = manifestUrl;
                self.setStatus('success', 'Nguồn xem trước: HLS gốc của trình duyệt.');
                return;
            }
            self.mode = 'UNAVAILABLE';
            self.setStatus('warning', 'Trình duyệt không hỗ trợ phát HLS xem trước. Bạn vẫn có thể định dạng và xuất .vtt.');
        });
    };

    AdminVideoPreviewController.prototype.updateSubtitlePreview = function (vttText, trackMeta, immediate) {
        var self = this;
        if (this.destroyed || !this.videoEl) return;
        if (this.debounceTimer) {
            clearTimeout(this.debounceTimer);
            this.debounceTimer = null;
        }
        var applyNow = function () {
            self.debounceTimer = null;
            if (self.destroyed || !self.videoEl || !self.doc) return;
            var prevTrack = self.activeTrackEl;
            var prevBlob = self.activeBlobUrl;

            var blob = new Blob([vttText], { type: 'text/vtt;charset=utf-8' });
            var blobUrl = self.urlApi && typeof self.urlApi.createObjectURL === 'function'
                ? self.urlApi.createObjectURL(blob)
                : '';

            var trackEl = self.doc.createElement('track');
            trackEl.kind = 'subtitles';
            trackEl.label = (trackMeta && trackMeta.displayLabel) || 'Xem trước phụ đề';
            trackEl.srclang = (trackMeta && trackMeta.languageCode) || 'vi';
            trackEl.default = true;
            trackEl.setAttribute('data-kl-vtt-preview', 'true');
            trackEl.src = blobUrl;

            var activate = function () {
                if (self.destroyed) return;
                if (trackEl.track) {
                    trackEl.track.mode = 'showing';
                }
                if (self.videoEl && self.videoEl.textTracks) {
                    for (var i = 0; i < self.videoEl.textTracks.length; i++) {
                        var tt = self.videoEl.textTracks[i];
                        tt.mode = (trackEl.track && tt === trackEl.track) ? 'showing' : 'disabled';
                    }
                }
            };
            if (typeof trackEl.addEventListener === 'function') {
                trackEl.addEventListener('load', activate);
            }

            if (prevTrack && prevTrack.parentNode) {
                try { if (prevTrack.track) prevTrack.track.mode = 'disabled'; } catch (e) {}
                prevTrack.parentNode.removeChild(prevTrack);
            }
            if (prevBlob && self.urlApi && typeof self.urlApi.revokeObjectURL === 'function') {
                try { self.urlApi.revokeObjectURL(prevBlob); } catch (e) {}
            }

            self.activeTrackEl = trackEl;
            self.activeBlobUrl = blobUrl;
            self.videoEl.appendChild(trackEl);
            activate();
        };

        if (immediate) {
            applyNow();
        } else {
            this.debounceTimer = setTimeout(applyNow, PREVIEW_DEBOUNCE_MS);
        }
    };

    AdminVideoPreviewController.prototype.seekToSeconds = function (seconds) {
        if (!this.videoEl || !Number.isFinite(seconds)) return;
        var clamped = Math.max(0, seconds);
        if (Number.isFinite(this.videoEl.duration) && this.videoEl.duration > 0) {
            clamped = Math.min(clamped, Math.max(0, this.videoEl.duration - 0.1));
        }
        try {
            this.videoEl.currentTime = clamped;
        } catch (e) {}
    };

    AdminVideoPreviewController.prototype.getVideoGeometry = function () {
        return this.stageController ? this.stageController.getGeometry() : null;
    };

    AdminVideoPreviewController.prototype.destroy = function () {
        if (this.destroyed) return;
        this.destroyed = true;
        this.loadSeq++;
        if (this.pipController && typeof this.pipController.destroy === 'function') {
            try { this.pipController.destroy(); } catch (_) {}
            this.pipController = null;
        }
        if (this.stageController && typeof this.stageController.destroy === 'function') {
            try { this.stageController.destroy(); } catch (_) {}
            this.stageController = null;
        }
        for (var i = 0; i < this._controlCleanups.length; i++) {
            try { this._controlCleanups[i](); } catch (_) {}
        }
        this._controlCleanups = [];
        this.clearSubtitleTrack();
        this.detachVideoSource();
        if (this.win && typeof this.win.removeEventListener === 'function') {
            this.win.removeEventListener('pagehide', this._boundPageHide);
        }
    };

    /**
     * Initializes the Modal WebVTT Presentation Formatter on the Admin Screen Entry Detail page.
     */
    function initSubtitleFormatterModal(config) {
        var doc = config.doc || document;
        var win = config.win || window;
        var modal = doc.getElementById('subtitleFormatterModal');
        if (!modal || !Core) return null;

        var tracksApi = config.tracksApi;
        var getCsrfHeaders = config.getCsrfHeaders;
        var onSaved = typeof config.onSaved === 'function' ? config.onSaved : function () {};
        var fetchFn = config.fetchFn || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var FileReaderCtor = config.FileReaderCtor || (typeof FileReader !== 'undefined' ? FileReader : null);
        var urlApi = config.urlApi || (typeof URL !== 'undefined' ? URL : null);
        var hlsLoader = config.hlsLoader || ensureHlsJsLoaded;
        var sectionRoot = doc.getElementById('hybridTracksSection');
        var scopeTitleId = config.titleId || (sectionRoot && sectionRoot.getAttribute('data-title-id')) || '';
        var scopeEntryId = config.entryId || (sectionRoot && sectionRoot.getAttribute('data-entry-id')) || '';
        var scopeAccountId = config.accountId || (sectionRoot && sectionRoot.getAttribute('data-account-id')) || '';
        var onLocalDraftsChanged = typeof config.onLocalDraftsChanged === 'function' ? config.onLocalDraftsChanged : function () {};
        var autosaveDebounceMs = (typeof config.autosaveDebounceMs === 'number' && config.autosaveDebounceMs >= 0)
            ? config.autosaveDebounceMs
            : DEFAULT_AUTOSAVE_DEBOUNCE_MS;
        var autosaveMaxWaitMs = (typeof config.autosaveMaxWaitMs === 'number' && config.autosaveMaxWaitMs >= 0)
            ? config.autosaveMaxWaitMs
            : DEFAULT_AUTOSAVE_MAX_WAIT_MS;
        var hasExplicitWin = Boolean(config && config.win);
        var ownsDraftStore = !config.draftStore;
        var draftStore = config.draftStore
            || (DraftStore && typeof DraftStore.createDraftStore === 'function'
                ? DraftStore.createDraftStore({
                    indexedDB: hasExplicitWin
                        ? (win.indexedDB || null)
                        : ((win && win.indexedDB) || (typeof indexedDB !== 'undefined' ? indexedDB : null)),
                    BroadcastChannel: hasExplicitWin
                        ? (win.BroadcastChannel || null)
                        : ((win && win.BroadcastChannel) || (typeof BroadcastChannel !== 'undefined' ? BroadcastChannel : null))
                })
                : null);

        // DOM references inside modal
        var titleHeading = doc.getElementById('vttFmtTitle');
        var statusBadges = doc.getElementById('vttFmtBadges');
        var draftStatusEl = doc.getElementById('vttFmtDraftStatus');
        var alertBanner = doc.getElementById('vttFmtAlert');
        var conflictBanner = doc.getElementById('vttFmtConflictBox');
        var conflictReloadBtn = doc.getElementById('vttFmtConflictReloadBtn');
        var draftRecoveryBox = doc.getElementById('vttFmtDraftRecoveryBox');
        var draftRecoveryTitle = doc.getElementById('vttFmtDraftRecoveryTitle');
        var draftRecoveryMsg = doc.getElementById('vttFmtDraftRecoveryMsg');
        var draftSelectWrap = doc.getElementById('vttFmtDraftSelectWrap');
        var draftSelectEl = doc.getElementById('vttFmtDraftSelect');
        var draftRestoreBtn = doc.getElementById('vttFmtDraftRestoreBtn');
        var draftForkBtn = doc.getElementById('vttFmtDraftForkBtn');
        var draftTakeoverBtn = doc.getElementById('vttFmtDraftTakeoverBtn');
        var draftBackupStoredBtn = doc.getElementById('vttFmtDraftBackupStoredBtn');
        var draftDiscardBtn = doc.getElementById('vttFmtDraftDiscardBtn');
        var draftDismissBtn = doc.getElementById('vttFmtDraftDismissBtn');
        var newMetaBar = doc.getElementById('vttFmtNewMetaBar');
        var newLangInput = doc.getElementById('vttFmtNewLangInput');
        var newLabelInput = doc.getElementById('vttFmtNewLabelInput');
        var newAccessSelect = doc.getElementById('vttFmtNewAccessSelect');
        var newOrderInput = doc.getElementById('vttFmtNewOrderInput');
        var newDefaultCheckbox = doc.getElementById('vttFmtNewDefaultCheckbox');
        var closeBtn = doc.getElementById('vttFmtCloseBtn');
        var cancelBtn = doc.getElementById('vttFmtCancelBtn');
        var undoBtn = doc.getElementById('vttFmtUndoBtn');
        var redoBtn = doc.getElementById('vttFmtRedoBtn');
        var previewStageBox = doc.getElementById('vttFmtPreviewStageBox');
        var previewViewport = doc.getElementById('vttFmtVideoViewport');
        var previewControls = doc.getElementById('vttFmtPreviewControls');
        var previewPlayPauseBtn = doc.getElementById('vttFmtPlayPauseBtn');
        var previewSeekSlider = doc.getElementById('vttFmtSeekSlider');
        var previewTimeDisplay = doc.getElementById('vttFmtTimeDisplay');
        var previewMuteBtn = doc.getElementById('vttFmtMuteBtn');
        var previewPipBtn = doc.getElementById('vttFmtPipBtn');
        var previewFullscreenBtn = doc.getElementById('vttFmtFullscreenBtn');
        var videoEl = doc.getElementById('vttFmtPreviewVideo');
        var previewStatusEl = doc.getElementById('vttFmtPreviewStatus');
        var seekBackBtn = doc.getElementById('vttFmtSeekBackBtn');
        var seekFwdBtn = doc.getElementById('vttFmtSeekFwdBtn');
        var seekActiveCueBtn = doc.getElementById('vttFmtSeekSelectedCueBtn');
        var cueCountLabel = doc.getElementById('vttFmtCueCount');
        var overlapSummaryBadge = doc.getElementById('vttFmtOverlapSummaryBadge');
        var addCueBeforeBtn = doc.getElementById('vttFmtAddCueBeforeBtn');
        var addCueAfterBtn = doc.getElementById('vttFmtAddCueAfterBtn');
        var addCueAtPlayheadBtn = doc.getElementById('vttFmtAddCueAtPlayheadBtn');
        var deleteCueBtn = doc.getElementById('vttFmtDeleteCueBtn');
        var cueNavBar = doc.getElementById('vttFmtCueNavBar');
        var cuePagePrevBtn = doc.getElementById('vttFmtCuePagePrevBtn');
        var cuePageNextBtn = doc.getElementById('vttFmtCuePageNextBtn');
        var cueWindowInfo = doc.getElementById('vttFmtCueWindowInfo');
        var cueJumpInput = doc.getElementById('vttFmtCueJumpInput');
        var cueJumpBtn = doc.getElementById('vttFmtCueJumpBtn');
        var cueListEl = doc.getElementById('vttFmtCueList');
        var scopeTrackRadio = doc.getElementById('vttFmtScopeTrack');
        var scopeCueRadio = doc.getElementById('vttFmtScopeCue');
        var scopeCueLabel = doc.getElementById('vttFmtScopeCueLabel');
        var presetButtonsWrap = doc.getElementById('vttFmtPresets');
        var fontSelect = doc.getElementById('vttFmtFontFamily');
        var sizeRange = doc.getElementById('vttFmtFontSize');
        var sizeValue = doc.getElementById('vttFmtFontSizeValue');
        var boldCheckbox = doc.getElementById('vttFmtBold');
        var italicCheckbox = doc.getElementById('vttFmtItalic');
        var underlineCheckbox = doc.getElementById('vttFmtUnderline');
        var colorInput = doc.getElementById('vttFmtColor');
        var bgColorInput = doc.getElementById('vttFmtBgColor');
        var bgOpacityRange = doc.getElementById('vttFmtBgOpacity');
        var bgOpacityValue = doc.getElementById('vttFmtBgOpacityValue');
        var shadowSelect = doc.getElementById('vttFmtShadowMode');
        var placementPresetSelect = doc.getElementById('vttFmtPlacementPreset');
        var lineRange = doc.getElementById('vttFmtLine');
        var lineValue = doc.getElementById('vttFmtLineValue');
        var lineAlignSelect = doc.getElementById('vttFmtLineAlign');
        var positionRange = doc.getElementById('vttFmtPosition');
        var positionValue = doc.getElementById('vttFmtPositionValue');
        var widthRange = doc.getElementById('vttFmtWidth');
        var widthValue = doc.getElementById('vttFmtWidthValue');
        var alignSelect = doc.getElementById('vttFmtAlign');
        var cueBox = doc.getElementById('vttFmtSelectedCueBox');
        var cueTimestampEl = doc.getElementById('vttFmtSelectedCueTiming');
        var cueOverlapWarnEl = doc.getElementById('vttFmtSelectedCueOverlapWarn');
        var cueStartInput = doc.getElementById('vttFmtCueStartInput');
        var cueEndInput = doc.getElementById('vttFmtCueEndInput');
        var cueStartMinusBtn = doc.getElementById('vttFmtCueStartMinusBtn');
        var cueStartPlusBtn = doc.getElementById('vttFmtCueStartPlusBtn');
        var cueEndMinusBtn = doc.getElementById('vttFmtCueEndMinusBtn');
        var cueEndPlusBtn = doc.getElementById('vttFmtCueEndPlusBtn');
        var setStartFromPlayheadBtn = doc.getElementById('vttFmtSetStartFromPlayheadBtn');
        var setEndFromPlayheadBtn = doc.getElementById('vttFmtSetEndFromPlayheadBtn');
        var applyTimingBtn = doc.getElementById('vttFmtApplyTimingBtn');
        var cueTimingErrorEl = doc.getElementById('vttFmtCueTimingError');
        var cueLineBreakTextarea = doc.getElementById('vttFmtCueLineBreakInput');
        var cueLineBreakErrorEl = doc.getElementById('vttFmtCueLineBreakError');
        var cueApplyTextBtn = doc.getElementById('vttFmtApplyCueTextBtn');
        var cueApplyBreakBtn = doc.getElementById('vttFmtApplyLineBreakBtn');
        var cueSoftWrapBtn = doc.getElementById('vttFmtSoftWrapBtn');
        var cueResetBreakBtn = doc.getElementById('vttFmtResetLineBreakBtn');
        var cueClearOverrideBtn = doc.getElementById('vttFmtClearCueOverrideBtn');
        var importBtn = doc.getElementById('vttFmtImportBtn');
        var importFileInput = doc.getElementById('vttFmtImportFileInput');
        var exportBtn = doc.getElementById('vttFmtExportBtn');
        var backupExportBtn = doc.getElementById('vttFmtBackupExportBtn');
        var backupImportBtn = doc.getElementById('vttFmtBackupImportBtn');
        var backupImportInput = doc.getElementById('vttFmtBackupImportInput');
        var resetDefaultBtn = doc.getElementById('vttFmtResetDefaultBtn');
        var restoreOrigBtn = doc.getElementById('vttFmtRestoreOriginalBtn');
        var saveBtn = doc.getElementById('vttFmtSaveBtn');

        var CUE_WINDOW_SIZE = (EditingCore && EditingCore.CUE_LIST_WINDOW_SIZE) || 150;
        var tabId = (DraftStore && typeof DraftStore.generateTabId === 'function')
            ? DraftStore.generateTabId()
            : ('tab_' + Date.now());

        var session = {
            sessionId: 0,
            editRevision: 0,
            importSeq: 0,
            open: false,
            mode: 'format', // 'create' | 'format' | 'preview'
            subtitle: null,
            newDraftMeta: null,
            loadedMediaAssetId: null,
            originalRawVtt: '',
            sourceDoc: null,
            studio: null,
            parsedDoc: null,
            formattingState: Core.createDefaultFormattingState(),
            scope: 'track',
            selectedCueKey: null,
            selectedCueIndex: -1,
            activePlaybackCueIndex: -1,
            cueListWindowStart: 0,
            isComposingText: false,
            pendingTextDirty: false,
            pendingTimingDirty: false,
            hasInvalidTextDraft: false,
            hasInvalidTimingDraft: false,
            dirty: false,
            saving: false,
            abortController: null,
            activeFileReader: null,
            previewController: null,
            returnFocusEl: null,
            draft: {
                tabId: tabId,
                draftEpoch: 0,
                draftKey: null,
                localDraftId: null,
                sourceContentHash: null,
                sourceUpdatedAt: null,
                savedRevision: 0,
                lastSavedAt: null,
                lastPayloadBytes: 0,
                writeCount: 0,
                dirtySinceLastDraftSave: false,
                autosavePausedByConflict: false,
                autosaveBlockedByPendingRecovery: false,
                restoredFromStaleSource: false,
                status: 'idle',
                statusText: '',
                lastError: '',
                recoveryMode: 'none', // 'none' | 'recovery' | 'stale-source' | 'concurrent-conflict' | 'corrupted'
                pendingRecoveryList: [],
                selectedRecoveryKey: null,
                conflictRecord: null
            }
        };

        var draftDebounceTimer = null;
        var draftMaxWaitTimer = null;
        var draftOpChain = Promise.resolve();
        var draftWriteQueued = false;
        var tabSyncChannel = null;

        function isCurrentSession(capturedSessionId) {
            return session.open && capturedSessionId === session.sessionId;
        }

        function cancelSessionAsyncWork() {
            if (session.abortController) {
                try { session.abortController.abort(); } catch (e) {}
                session.abortController = null;
            }
            if (session.activeFileReader) {
                try {
                    if (typeof session.activeFileReader.abort === 'function') {
                        session.activeFileReader.abort();
                    }
                } catch (e) {}
                session.activeFileReader = null;
            }
        }

        function createSessionFetchSignal() {
            cancelSessionAsyncWork();
            if (typeof AbortController !== 'undefined') {
                session.abortController = new AbortController();
                return session.abortController.signal;
            }
            return undefined;
        }

        if (fontSelect) {
            fontSelect.replaceChildren();
            Core.FONT_STACKS.forEach(function (stack) {
                var opt = doc.createElement('option');
                opt.value = stack.id;
                opt.textContent = stack.label;
                fontSelect.appendChild(opt);
            });
        }

        function setTimingError(msg) {
            if (!cueTimingErrorEl) return;
            if (!msg) {
                cueTimingErrorEl.style.display = 'none';
                cueTimingErrorEl.textContent = '';
            } else {
                cueTimingErrorEl.style.display = 'block';
                cueTimingErrorEl.textContent = msg;
            }
        }

        function setTextError(msg) {
            if (!cueLineBreakErrorEl) return;
            if (!msg) {
                cueLineBreakErrorEl.style.display = 'none';
                cueLineBreakErrorEl.textContent = '';
            } else {
                cueLineBreakErrorEl.style.display = 'block';
                cueLineBreakErrorEl.textContent = msg;
            }
        }

        function clearDraftFlags() {
            session.pendingTextDirty = false;
            session.pendingTimingDirty = false;
            session.hasInvalidTextDraft = false;
            session.hasInvalidTimingDraft = false;
            setTimingError('');
            setTextError('');
        }

        // =====================================================================
        // H5: Local Draft Autosave, Recovery, Conflict Control & JSON Backup
        // =====================================================================

        function hasAuthenticatedDraftScope() {
            if (!DraftStore || !draftStore) return false;
            return Boolean(
                DraftStore.normalizeScopeToken(scopeAccountId)
                && DraftStore.normalizeScopeToken(scopeTitleId)
                && DraftStore.normalizeScopeToken(scopeEntryId)
            );
        }

        function computeDraftKeyForSession() {
            if (!hasAuthenticatedDraftScope()) return null;
            if (session.mode === 'format' && session.subtitle && session.subtitle.id) {
                return DraftStore.buildExistingDraftKey({
                    accountId: scopeAccountId,
                    titleId: scopeTitleId,
                    entryId: scopeEntryId,
                    subtitleId: session.subtitle.id
                });
            }
            if (session.mode === 'create' && session.draft.localDraftId) {
                return DraftStore.buildCreateDraftKey({
                    accountId: scopeAccountId,
                    titleId: scopeTitleId,
                    entryId: scopeEntryId,
                    localDraftId: session.draft.localDraftId
                });
            }
            return null;
        }

        function clearDraftTimers() {
            if (draftDebounceTimer) {
                clearTimeout(draftDebounceTimer);
                draftDebounceTimer = null;
            }
            if (draftMaxWaitTimer) {
                clearTimeout(draftMaxWaitTimer);
                draftMaxWaitTimer = null;
            }
        }

        function setDraftStatus(status, text, errorMsg) {
            session.draft.status = status || 'idle';
            session.draft.statusText = text || '';
            session.draft.lastError = errorMsg || '';
            if (!draftStatusEl) return;
            if (!text || session.mode === 'preview') {
                draftStatusEl.style.display = 'none';
                draftStatusEl.textContent = '';
                draftStatusEl.className = 'vtt-fmt-draft-status';
                return;
            }
            draftStatusEl.style.display = 'inline-flex';
            draftStatusEl.textContent = text;
            draftStatusEl.className = 'vtt-fmt-draft-status vtt-fmt-draft-status--' + session.draft.status;
            draftStatusEl.title = errorMsg || text;
        }

        function formatDraftSavedTime(epochMs) {
            if (typeof epochMs !== 'number' || !Number.isFinite(epochMs)) return '';
            try {
                return new Date(epochMs).toLocaleString('vi-VN');
            } catch (_) {
                return '';
            }
        }

        function getSelectedPendingRecoveryDraft() {
            var list = session.draft.pendingRecoveryList || [];
            if (list.length === 0) return null;
            if (session.draft.selectedRecoveryKey) {
                for (var i = 0; i < list.length; i++) {
                    if (list[i].draftKey === session.draft.selectedRecoveryKey) return list[i];
                }
            }
            return list[0];
        }

        function hideRecoveryBanner(opts) {
            opts = opts || {};
            session.draft.recoveryMode = 'none';
            session.draft.pendingRecoveryList = [];
            session.draft.selectedRecoveryKey = null;
            if (!opts.keepConflictRecord) {
                session.draft.conflictRecord = null;
            }
            session.draft.autosaveBlockedByPendingRecovery = false;
            if (draftRecoveryBox) {
                draftRecoveryBox.style.display = 'none';
                draftRecoveryBox.className = 'vtt-fmt-draft-recovery';
            }
            if (draftSelectWrap) draftSelectWrap.style.display = 'none';
        }

        function renderRecoveryBanner() {
            if (!draftRecoveryBox) return;
            var mode = session.draft.recoveryMode;
            if (mode === 'none' || session.mode === 'preview') {
                draftRecoveryBox.style.display = 'none';
                return;
            }

            draftRecoveryBox.style.display = 'flex';
            draftRecoveryBox.className = 'vtt-fmt-draft-recovery'
                + (mode === 'stale-source' || mode === 'corrupted' ? ' is-warning' : '')
                + (mode === 'concurrent-conflict' ? ' is-conflict' : '');

            var list = session.draft.pendingRecoveryList || [];
            var activeRec = mode === 'concurrent-conflict'
                ? session.draft.conflictRecord
                : getSelectedPendingRecoveryDraft();

            if (draftSelectWrap && draftSelectEl) {
                if ((mode === 'recovery' || mode === 'stale-source') && list.length > 1) {
                    draftSelectWrap.style.display = 'flex';
                    draftSelectEl.replaceChildren();
                    for (var i = 0; i < list.length; i++) {
                        var rec = list[i];
                        var opt = doc.createElement('option');
                        opt.value = rec.draftKey;
                        var labelPart = rec.displayLabel || (rec.createMeta && rec.createMeta.label) || (rec.sourceContext && rec.sourceContext.sourceFilename) || 'Bản nháp mới';
                        var langPart = (rec.language || (rec.createMeta && rec.createMeta.language) || '').toUpperCase();
                        var cuePart = rec.snapshot && Array.isArray(rec.snapshot.cues) ? (rec.snapshot.cues.length + ' câu') : '0 câu';
                        var timePart = formatDraftSavedTime(rec.savedAt);
                        opt.textContent = (langPart ? '[' + langPart + '] ' : '') + labelPart + ' — ' + cuePart + (timePart ? (' (' + timePart + ')') : '');
                        if (activeRec && rec.draftKey === activeRec.draftKey) {
                            opt.selected = true;
                        }
                        draftSelectEl.appendChild(opt);
                    }
                } else {
                    draftSelectWrap.style.display = 'none';
                }
            }

            var timeLabel = activeRec && activeRec.savedAt ? formatDraftSavedTime(activeRec.savedAt) : '';
            var cueCountLabelTxt = activeRec && activeRec.snapshot && Array.isArray(activeRec.snapshot.cues)
                ? (activeRec.snapshot.cues.length + ' câu')
                : '';

            if (mode === 'recovery') {
                if (draftRecoveryTitle) draftRecoveryTitle.textContent = 'Phát hiện bản nháp chưa hoàn tất';
                if (draftRecoveryMsg) {
                    draftRecoveryMsg.textContent = 'Có bản nháp cục bộ trên thiết bị này'
                        + (cueCountLabelTxt ? (' (' + cueCountLabelTxt + ')') : '')
                        + (timeLabel ? (' lưu lúc ' + timeLabel) : '')
                        + '. Nội dung từ máy chủ chưa bị ghi đè — hãy chọn Khôi phục bản nháp, Xuất bản sao lưu hoặc Xóa bản nháp.';
                }
            } else if (mode === 'stale-source') {
                if (draftRecoveryTitle) draftRecoveryTitle.textContent = 'Bản nháp cục bộ cũ — nguồn trên máy chủ đã thay đổi';
                if (draftRecoveryMsg) {
                    draftRecoveryMsg.textContent = 'Phụ đề trên máy chủ đã được cập nhật kể từ khi bản nháp này được lưu'
                        + (timeLabel ? (' (' + timeLabel + ')') : '')
                        + '. Hệ thống KHÔNG tự động ghi đè bản mới. Bạn có thể Xuất bản sao lưu, Xóa bản nháp, hoặc Khôi phục bản nháp để kiểm tra/xuất .vtt (lưu đè lên máy chủ vẫn bị chặn xung đột phiên bản).';
                }
            } else if (mode === 'concurrent-conflict') {
                if (draftRecoveryTitle) draftRecoveryTitle.textContent = 'Xung đột chỉnh sửa giữa các tab trình duyệt';
                if (draftRecoveryMsg) {
                    draftRecoveryMsg.textContent = 'Một tab khác vừa cập nhật bản nháp này'
                        + (timeLabel ? (' lúc ' + timeLabel) : '')
                        + '. Tự động lưu đã tạm dừng để tránh ghi đè ngầm. Hãy chọn Khôi phục bản nháp từ tab kia, Lưu bản sao tách biệt, Tiếp quản trên tab này hoặc Xuất bản sao lưu.';
                }
            } else if (mode === 'corrupted') {
                if (draftRecoveryTitle) draftRecoveryTitle.textContent = 'Bản nháp cục bộ không thể đọc';
                if (draftRecoveryMsg) {
                    draftRecoveryMsg.textContent = 'Bản nháp lưu trên trình duyệt bị hỏng hoặc không tương thích phiên bản. Tài liệu hiện tại vẫn an toàn; bạn có thể xóa bản nháp hỏng.';
                }
            }

            if (draftRestoreBtn) {
                draftRestoreBtn.style.display = (mode === 'recovery' || mode === 'stale-source' || (mode === 'concurrent-conflict' && !!activeRec)) ? '' : 'none';
            }
            if (draftForkBtn) {
                draftForkBtn.style.display = (mode === 'concurrent-conflict') ? '' : 'none';
            }
            if (draftTakeoverBtn) {
                draftTakeoverBtn.style.display = (mode === 'concurrent-conflict') ? '' : 'none';
            }
            if (draftBackupStoredBtn) {
                draftBackupStoredBtn.style.display = (mode !== 'corrupted' && (!!activeRec || !!session.studio)) ? '' : 'none';
            }
            if (draftDiscardBtn) {
                draftDiscardBtn.style.display = (mode !== 'concurrent-conflict') ? '' : 'none';
            }
            if (draftDismissBtn) {
                draftDismissBtn.style.display = '';
            }
        }

        function capturePendingInputsState() {
            if (!session.pendingTextDirty && !session.hasInvalidTextDraft
                && !session.pendingTimingDirty && !session.hasInvalidTimingDraft) {
                return null;
            }
            return {
                cueKey: session.selectedCueKey || null,
                textDirty: !!session.pendingTextDirty,
                textValue: cueLineBreakTextarea ? String(cueLineBreakTextarea.value || '') : '',
                hasInvalidTextDraft: !!session.hasInvalidTextDraft,
                textError: (cueLineBreakErrorEl && cueLineBreakErrorEl.textContent) ? String(cueLineBreakErrorEl.textContent) : '',
                timingDirty: !!session.pendingTimingDirty,
                startValue: cueStartInput ? String(cueStartInput.value || '') : '',
                endValue: cueEndInput ? String(cueEndInput.value || '') : '',
                hasInvalidTimingDraft: !!session.hasInvalidTimingDraft,
                timingError: (cueTimingErrorEl && cueTimingErrorEl.textContent) ? String(cueTimingErrorEl.textContent) : ''
            };
        }

        function computePendingSignature() {
            var p = capturePendingInputsState();
            return p ? JSON.stringify(p) : '';
        }

        function buildCurrentDraftRecord(buildOpts) {
            buildOpts = buildOpts || {};
            var forBackup = !!buildOpts.forBackup;
            if (!DraftStore || !session.studio || typeof session.studio.captureSnapshot !== 'function') {
                return null;
            }
            // Side-effect-free capture: NEVER commits pending gestures, blurs, or mutates history!
            var snapshot = session.studio.captureSnapshot();
            var pendingInputs = capturePendingInputsState();
            var isCreate = session.mode === 'create';
            var draftKey = forBackup ? null : (buildOpts.overrideDraftKey || session.draft.draftKey || computeDraftKeyForSession());
            var acct = DraftStore.normalizeScopeToken(scopeAccountId);
            var tId = DraftStore.normalizeScopeToken(scopeTitleId);
            var eId = DraftStore.normalizeScopeToken(scopeEntryId);
            var entryScope = (!forBackup && acct && tId && eId) ? DraftStore.buildEntryAccountScope(acct, tId, eId) : null;

            var createMeta = null;
            if (isCreate && session.newDraftMeta) {
                var resolvedAccessMode = session.newDraftMeta.accessMode === 'PRIVATE' ? 'PRIVATE' : 'PUBLIC';
                var rawDisplayOrder = Number(session.newDraftMeta.displayOrder);
                var resolvedDisplayOrder = (Number.isInteger(rawDisplayOrder) && rawDisplayOrder >= 0 && rawDisplayOrder <= 999)
                    ? rawDisplayOrder
                    : 0;
                createMeta = {
                    language: String(session.newDraftMeta.languageCode || 'vi').trim() || 'vi',
                    label: String(session.newDraftMeta.displayLabel || '').trim(),
                    accessMode: resolvedAccessMode,
                    isDefault: resolvedAccessMode === 'PUBLIC' && !!session.newDraftMeta.isDefault,
                    displayOrder: resolvedDisplayOrder,
                    filename: String(session.newDraftMeta.filename || 'subtitle.vtt').trim() || 'subtitle.vtt'
                };
            }

            var langCode = isCreate
                ? (createMeta ? createMeta.language : 'vi')
                : ((session.subtitle && session.subtitle.languageCode) || '');
            var dispLabel = isCreate
                ? ((createMeta && (createMeta.label || createMeta.filename)) || 'Phụ đề mới')
                : ((session.subtitle && (session.subtitle.displayLabel || session.subtitle.languageCode)) || '');

            var sourceHash = session.draft.sourceContentHash
                || (session.originalRawVtt ? DraftStore.computeContentFingerprint(session.originalRawVtt) : null);

            return {
                schemaVersion: DraftStore.DRAFT_SCHEMA_VERSION,
                draftKey: draftKey,
                entryAccountScope: entryScope,
                accountId: forBackup ? null : acct,
                titleId: tId,
                entryId: eId,
                mode: isCreate ? 'create' : 'format',
                subtitleId: isCreate ? null : ((session.subtitle && session.subtitle.id) || null),
                localDraftId: isCreate ? (buildOpts.overrideLocalDraftId || session.draft.localDraftId) : null,
                language: langCode,
                displayLabel: dispLabel,
                draftRevision: session.draft.savedRevision || 0,
                savedAt: Date.now(),
                writerTabId: forBackup ? null : session.draft.tabId,
                sourceContext: {
                    sourceMediaAssetId: isCreate ? null : (session.loadedMediaAssetId || null),
                    sourceUpdatedAt: isCreate ? null : (session.draft.sourceUpdatedAt || null),
                    sourceContentHash: sourceHash,
                    sourceFilename: isCreate && createMeta ? createMeta.filename : null,
                    originalRawVtt: isCreate ? (session.originalRawVtt || 'WEBVTT\n\n') : null
                },
                createMeta: createMeta,
                snapshot: snapshot,
                pendingInputs: pendingInputs
            };
        }

        function triggerJsonFileDownload(jsonText, filename) {
            var blob = new Blob([jsonText], { type: 'application/json;charset=utf-8' });
            if (urlApi && typeof urlApi.createObjectURL === 'function') {
                var url = urlApi.createObjectURL(blob);
                var a = doc.createElement('a');
                a.href = url;
                a.download = filename;
                doc.body.appendChild(a);
                a.click();
                doc.body.removeChild(a);
                setTimeout(function () {
                    if (typeof urlApi.revokeObjectURL === 'function') urlApi.revokeObjectURL(url);
                }, 1000);
            }
        }

        function enqueueDraftDelete(draftKey, deleteOpts) {
            if (!draftStore || !draftKey) return Promise.resolve({ ok: true, deleted: false });
            var op = draftOpChain.then(function () {
                return draftStore.deleteDraft(draftKey, deleteOpts);
            }).then(function (res) {
                if (res && res.ok && res.deleted) {
                    if (tabSyncChannel) {
                        tabSyncChannel.postMessage({
                            type: 'DRAFT_DELETED',
                            draftKey: draftKey,
                            tabId: session.draft.tabId
                        });
                    }
                    onLocalDraftsChanged();
                }
                return res || { ok: false, code: 'TRANSACTION_ERROR', deleted: false, error: 'Không thể xóa bản nháp cục bộ khỏi trình duyệt.' };
            }).catch(function (err) {
                return {
                    ok: false,
                    code: 'TRANSACTION_ERROR',
                    deleted: false,
                    error: (err && err.message) ? err.message : 'Không thể xóa bản nháp cục bộ khỏi trình duyệt.'
                };
            });
            draftOpChain = op.then(function () {}, function () {});
            return op;
        }

        function flushDraftAutosaveNow(flushOpts) {
            flushOpts = flushOpts || {};
            clearDraftTimers();
            draftWriteQueued = false;

            if (!session.studio || session.mode === 'preview'
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return Promise.resolve({ ok: false, skipped: true });
            }

            if (!hasAuthenticatedDraftScope()) {
                if (DraftStore && (scopeTitleId || scopeEntryId)) {
                    setDraftStatus(
                        'error',
                        'Không thể lưu bản nháp',
                        'Thiếu mã tài khoản xác thực nên bản nháp tự động bị tắt. Hãy dùng "Xuất bản sao lưu".'
                    );
                }
                return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE' });
            }

            if (session.draft.autosavePausedByConflict && !flushOpts.allowTakeover) {
                return Promise.resolve({ ok: false, code: 'CONFLICT_PAUSED' });
            }
            if (session.draft.autosaveBlockedByPendingRecovery && !flushOpts.allowTakeover) {
                return Promise.resolve({ ok: false, code: 'RECOVERY_PENDING' });
            }

            if (!session.draft.draftKey) {
                session.draft.draftKey = computeDraftKeyForSession();
            }
            var record = buildCurrentDraftRecord({ forBackup: false });
            if (!record || !record.draftKey) {
                return Promise.resolve({ ok: false, code: 'INVALID_SCOPE' });
            }

            var capturedSessionId = session.sessionId;
            var capturedEpoch = session.draft.draftEpoch;
            var capturedDraftKey = record.draftKey;
            var capturedEditRev = session.editRevision;
            var capturedPendingSig = computePendingSignature();
            var allowAfterClose = !!flushOpts.allowAfterClose;
            var allowTakeover = !!flushOpts.allowTakeover;

            if (!allowAfterClose) {
                setDraftStatus('saving', 'Đang lưu bản nháp...');
            }

            var op = draftOpChain.then(function () {
                if (!allowAfterClose && (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch)) {
                    return { ok: false, skipped: true, code: 'STALE_EPOCH' };
                }
                if (capturedDraftKey !== record.draftKey) {
                    return { ok: false, skipped: true, code: 'KEY_CHANGED' };
                }
                var expectedRev = allowAfterClose
                    ? record.draftRevision
                    : session.draft.savedRevision;
                return draftStore.saveDraftAtomic(record, {
                    expectedRevision: expectedRev,
                    allowTakeover: allowTakeover
                }).then(function (res) {
                    if (!res) {
                        return { ok: false, code: 'TRANSACTION_ERROR', error: 'Lỗi lưu bản nháp cục bộ.' };
                    }
                    if (!allowAfterClose && (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch)) {
                        return Object.assign({}, res, { staleSession: true });
                    }
                    if (res.ok) {
                        if (isCurrentSession(capturedSessionId) && capturedEpoch === session.draft.draftEpoch
                            && session.draft.draftKey === capturedDraftKey) {
                            session.draft.savedRevision = res.draftRevision;
                            session.draft.lastSavedAt = res.savedAt;
                            session.draft.lastPayloadBytes = res.payloadBytes || 0;
                            session.draft.writeCount++;
                            session.draft.autosavePausedByConflict = false;
                            if (session.draft.recoveryMode === 'concurrent-conflict') {
                                hideRecoveryBanner();
                            }
                            if (session.editRevision === capturedEditRev
                                && computePendingSignature() === capturedPendingSig
                                && !draftWriteQueued) {
                                session.draft.dirtySinceLastDraftSave = false;
                                setDraftStatus('saved', 'Đã lưu bản nháp trên thiết bị');
                            } else {
                                setDraftStatus('unsaved', 'Có thay đổi chưa được lưu');
                            }
                        }
                        if (tabSyncChannel) {
                            tabSyncChannel.postMessage({
                                type: 'DRAFT_SAVED',
                                draftKey: capturedDraftKey,
                                draftRevision: res.draftRevision,
                                savedAt: res.savedAt,
                                tabId: session.draft.tabId
                            });
                        }
                        onLocalDraftsChanged();
                        return res;
                    }

                    if (res.code === 'CONCURRENT_TAB_CONFLICT') {
                        session.draft.autosavePausedByConflict = true;
                        session.draft.conflictRecord = res.existingRecord || null;
                        session.draft.recoveryMode = 'concurrent-conflict';
                        setDraftStatus('warning', 'Không thể lưu bản nháp', res.error);
                        renderRecoveryBanner();
                        return res;
                    }

                    setDraftStatus('error', 'Không thể lưu bản nháp', res.error);
                    showBanner('warning', res.error || 'Không thể lưu bản nháp cục bộ. Hãy dùng "Xuất bản sao lưu" để giữ lại công việc.');
                    return res;
                });
            });

            draftOpChain = op.then(function () {}, function () {});
            return op;
        }

        function scheduleDraftAutosave() {
            if (!session.open || session.mode === 'preview' || !session.studio
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return;
            }
            if (!hasAuthenticatedDraftScope()) {
                if (DraftStore && (scopeTitleId || scopeEntryId)) {
                    setDraftStatus(
                        'error',
                        'Không thể lưu bản nháp',
                        'Thiếu mã tài khoản xác thực nên bản nháp tự động bị tắt. Hãy dùng "Xuất bản sao lưu".'
                    );
                }
                return;
            }
            if (session.draft.autosavePausedByConflict || session.draft.autosaveBlockedByPendingRecovery) {
                return;
            }

            session.draft.dirtySinceLastDraftSave = true;
            draftWriteQueued = true;
            setDraftStatus('unsaved', 'Có thay đổi chưa được lưu');

            if (draftDebounceTimer) {
                clearTimeout(draftDebounceTimer);
            }
            draftDebounceTimer = setTimeout(function () {
                draftDebounceTimer = null;
                if (draftMaxWaitTimer) {
                    clearTimeout(draftMaxWaitTimer);
                    draftMaxWaitTimer = null;
                }
                flushDraftAutosaveNow();
            }, autosaveDebounceMs);

            if (!draftMaxWaitTimer && autosaveMaxWaitMs > 0) {
                draftMaxWaitTimer = setTimeout(function () {
                    draftMaxWaitTimer = null;
                    if (draftDebounceTimer) {
                        clearTimeout(draftDebounceTimer);
                        draftDebounceTimer = null;
                    }
                    flushDraftAutosaveNow();
                }, autosaveMaxWaitMs);
            }
        }

        function restoreDraftRecordIntoSession(draftRecord, restoreOpts) {
            restoreOpts = restoreOpts || {};
            if (!draftRecord || !draftRecord.snapshot || !EditingCore) {
                showBanner('error', 'Dữ liệu bản nháp không hợp lệ để khôi phục.');
                return false;
            }

            var restoredUnknownAccessMode = false;
            if (session.mode === 'create') {
                // In create mode, preserve original source separately from the restored edited snapshot!
                var origVtt = (draftRecord.sourceContext && typeof draftRecord.sourceContext.originalRawVtt === 'string')
                    ? draftRecord.sourceContext.originalRawVtt
                    : (session.originalRawVtt || 'WEBVTT\n\n');
                var parsedOrig;
                try {
                    parsedOrig = Core.parseWebVtt(origVtt);
                } catch (err) {
                    showBanner('error', 'Không thể phân tích WebVTT gốc của bản nháp: ' + ((err && err.message) || 'lỗi WebVTT.'));
                    return false;
                }
                var snapPreCheck = EditingCore.validateStudioSnapshot(draftRecord.snapshot);
                if (!snapPreCheck.valid) {
                    showBanner('error', 'Từ chối khôi phục bản nháp không hợp lệ: ' + snapPreCheck.error);
                    return false;
                }
                attachStudioFromParsed(origVtt, parsedOrig, true);
                if (DraftStore) {
                    session.draft.sourceContentHash = DraftStore.computeContentFingerprint(origVtt);
                }
                if (draftRecord.createMeta) {
                    var cm = draftRecord.createMeta;
                    var existingMeta = session.newDraftMeta || {};
                    var nextAccessMode;
                    if (cm.accessMode === 'PUBLIC' || cm.accessMode === 'PRIVATE') {
                        nextAccessMode = cm.accessMode;
                    } else {
                        // Privacy-safe fail-closed handling for older payloads missing accessMode:
                        // NEVER silently infer PUBLIC!
                        nextAccessMode = 'PRIVATE';
                        restoredUnknownAccessMode = true;
                    }
                    var nextDisplayOrder;
                    if (Number.isInteger(cm.displayOrder) && cm.displayOrder >= 0 && cm.displayOrder <= 999) {
                        nextDisplayOrder = cm.displayOrder;
                    } else if (Number.isInteger(existingMeta.displayOrder) && existingMeta.displayOrder >= 0 && existingMeta.displayOrder <= 999) {
                        nextDisplayOrder = existingMeta.displayOrder;
                    } else {
                        nextDisplayOrder = 0;
                    }
                    session.newDraftMeta = Object.assign({}, existingMeta, {
                        languageCode: cm.language || 'vi',
                        displayLabel: cm.label || '',
                        accessMode: nextAccessMode,
                        isDefault: nextAccessMode === 'PUBLIC' && !!cm.isDefault,
                        displayOrder: nextDisplayOrder,
                        filename: cm.filename || 'subtitle.vtt'
                    });
                    // Force-sync create-mode DOM controls immediately so restored metadata reaches explicit Save FormData
                    if (newLangInput) newLangInput.value = session.newDraftMeta.languageCode;
                    if (newLabelInput) newLabelInput.value = session.newDraftMeta.displayLabel;
                    if (newAccessSelect) newAccessSelect.value = session.newDraftMeta.accessMode;
                    if (newOrderInput) newOrderInput.value = String(session.newDraftMeta.displayOrder);
                    if (newDefaultCheckbox) newDefaultCheckbox.checked = !!session.newDraftMeta.isDefault;
                    syncNewMetaPrivateConstraint();
                }
                if (!restoreOpts.fromBackup && draftRecord.localDraftId) {
                    session.draft.localDraftId = draftRecord.localDraftId;
                    session.draft.draftKey = computeDraftKeyForSession();
                }
            } else if (!session.studio) {
                showBanner('error', 'Chưa nạp tài liệu phụ đề để khôi phục bản nháp.');
                return false;
            }

            var res = session.studio.restoreFromSnapshot(draftRecord.snapshot, {
                resetHistory: true,
                markDirty: true
            });
            if (!res || !res.ok) {
                showBanner('error', (res && res.error) || 'Không thể khôi phục bản chụp biên tập.');
                return false;
            }

            clearDraftFlags();
            session.editRevision++;
            syncFromStudio();
            ensureSelectedCueInWindow();

            // Stale-source optimistic-concurrency safety (H5 Section 4.6):
            // NEVER rewrite expectedCurrentMediaAssetId to the newer server asset when restoring a stale draft!
            if (restoreOpts.isStaleSource) {
                session.draft.restoredFromStaleSource = true;
                if (draftRecord.sourceContext && draftRecord.sourceContext.sourceMediaAssetId) {
                    session.loadedMediaAssetId = draftRecord.sourceContext.sourceMediaAssetId;
                }
                showConflictBox(true);
            } else {
                session.draft.restoredFromStaleSource = false;
            }

            if (!restoreOpts.fromBackup && Number.isInteger(draftRecord.draftRevision)) {
                session.draft.savedRevision = draftRecord.draftRevision;
                session.draft.lastSavedAt = draftRecord.savedAt || null;
            }
            session.draft.autosavePausedByConflict = false;
            hideRecoveryBanner();

            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);

            // Restore pending & invalid editor inputs verbatim (H5 Section 4.3)!
            var pending = draftRecord.pendingInputs;
            if (pending && (!pending.cueKey || pending.cueKey === session.selectedCueKey)) {
                if (pending.textDirty || pending.hasInvalidTextDraft) {
                    if (cueLineBreakTextarea) {
                        cueLineBreakTextarea.value = pending.textValue;
                    }
                    var textCheck = EditingCore.validateCueTextEdit(pending.textValue);
                    session.pendingTextDirty = true;
                    if (!textCheck.valid) {
                        session.hasInvalidTextDraft = true;
                        setTextError(textCheck.error || pending.textError || 'Nội dung lời thoại chưa hợp lệ.');
                    } else {
                        session.hasInvalidTextDraft = false;
                        setTextError('');
                    }
                }
                if (pending.timingDirty || pending.hasInvalidTimingDraft) {
                    if (cueStartInput) cueStartInput.value = pending.startValue;
                    if (cueEndInput) cueEndInput.value = pending.endValue;
                    var rangeCheck = EditingCore.validateTimestampRange(pending.startValue, pending.endValue);
                    session.pendingTimingDirty = true;
                    if (!rangeCheck.valid) {
                        session.hasInvalidTimingDraft = true;
                        setTimingError(rangeCheck.error || pending.timingError || 'Mốc thời gian chưa hợp lệ.');
                    } else {
                        session.hasInvalidTimingDraft = false;
                        setTimingError('');
                    }
                }
            }

            renderHeaderBadges();
            syncControlsFromState();
            refreshPreviewAndMeta(true);

            var hasPendingInvalid = session.hasInvalidTextDraft || session.hasInvalidTimingDraft;
            if (restoreOpts.isStaleSource) {
                showBanner(
                    'warning',
                    'Đã khôi phục bản nháp cũ để kiểm tra/xuất .vtt. Vì bản trên máy chủ đã thay đổi, lưu đè trực tiếp sẽ bị từ chối để bảo vệ phiên bản mới nhất.'
                );
            } else if (restoredUnknownAccessMode) {
                showBanner(
                    'warning',
                    'Đã khôi phục bản nháp cũ chưa lưu quyền truy cập. Để an toàn riêng tư, quyền truy cập đã đặt về Riêng tư (PRIVATE) — vui lòng kiểm tra lại trước khi lưu lên máy chủ.'
                );
            } else if (hasPendingInvalid) {
                showBanner(
                    'warning',
                    'Đã khôi phục bản nháp cùng dữ liệu đang nhập chưa hợp lệ. Hãy chỉnh sửa hoặc hoàn tác trước khi Xuất .vtt hoặc Lưu lên máy chủ.'
                );
            } else if (restoreOpts.fromBackup) {
                showBanner('success', 'Đã nhập và khôi phục bản sao lưu thành công (chưa lưu lên máy chủ).');
            } else {
                showBanner('success', 'Đã khôi phục bản nháp cục bộ (chưa lưu lên máy chủ).');
            }

            if (restoreOpts.fromBackup) {
                scheduleDraftAutosave();
            } else {
                setDraftStatus('saved', 'Đã lưu bản nháp trên thiết bị');
            }
            return true;
        }

        function discoverDraftsForCurrentSession(capturedSessionId, capturedEpoch) {
            if (!hasAuthenticatedDraftScope() || session.mode === 'preview') {
                return Promise.resolve();
            }
            if (session.mode === 'format') {
                var key = session.draft.draftKey;
                if (!key) return Promise.resolve();
                return draftStore.getDraft(key).then(function (res) {
                    if (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch) return;
                    if (!res) return;
                    if (!res.ok && res.code === 'CORRUPTED_DRAFT') {
                        session.draft.recoveryMode = 'corrupted';
                        session.draft.autosaveBlockedByPendingRecovery = false;
                        setDraftStatus('warning', 'Không thể lưu bản nháp', res.error);
                        renderRecoveryBanner();
                        return;
                    }
                    if (!res.ok || !res.found || !res.record) return;

                    var stale = DraftStore.compareSourceVersion(res.record, {
                        sourceMediaAssetId: session.loadedMediaAssetId,
                        sourceContentHash: session.draft.sourceContentHash
                    });
                    session.draft.pendingRecoveryList = [res.record];
                    session.draft.selectedRecoveryKey = res.record.draftKey;
                    session.draft.recoveryMode = stale.isStale ? 'stale-source' : 'recovery';
                    session.draft.autosaveBlockedByPendingRecovery = true;
                    setDraftStatus('warning', 'Phát hiện bản nháp chưa hoàn tất');
                    renderRecoveryBanner();
                }).catch(function () { /* non-fatal */ });
            }

            if (session.mode === 'create') {
                return draftStore.listEntryDrafts(scopeAccountId, scopeTitleId, scopeEntryId).then(function (res) {
                    if (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch) return;
                    if (!res || !res.ok) return;
                    var createDrafts = (res.drafts || []).filter(function (d) { return d.mode === 'create'; });
                    if (createDrafts.length === 0) return;
                    session.draft.pendingRecoveryList = createDrafts;
                    session.draft.selectedRecoveryKey = createDrafts[0].draftKey;
                    session.draft.recoveryMode = 'recovery';
                    // In create mode, each new session has a distinct localDraftId so recovery never blocks new work
                    session.draft.autosaveBlockedByPendingRecovery = false;
                    setDraftStatus('warning', 'Phát hiện bản nháp chưa hoàn tất');
                    renderRecoveryBanner();
                }).catch(function () { /* non-fatal */ });
            }

            return Promise.resolve();
        }

        function closeTabSyncChannel() {
            if (tabSyncChannel) {
                try { tabSyncChannel.close(); } catch (_) {}
                tabSyncChannel = null;
            }
        }

        function openTabSyncChannelIfNeeded() {
            closeTabSyncChannel();
            if (!session.open || session.mode === 'preview' || !hasAuthenticatedDraftScope()) {
                return;
            }
            if (!draftStore || typeof draftStore.createTabSyncChannel !== 'function') return;
            tabSyncChannel = draftStore.createTabSyncChannel(function (msg) {
                if (!msg || !session.open || session.mode === 'preview') return;
                if (msg.tabId && msg.tabId === session.draft.tabId) return;
                if (!session.draft.draftKey || msg.draftKey !== session.draft.draftKey) return;

                var capturedSessionId = session.sessionId;
                var capturedEpoch = session.draft.draftEpoch;

                if (msg.type === 'DRAFT_SAVED' && Number.isInteger(msg.draftRevision)
                    && msg.draftRevision > session.draft.savedRevision) {
                    session.draft.autosavePausedByConflict = true;
                    clearDraftTimers();
                    draftStore.getDraft(msg.draftKey).then(function (res) {
                        if (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch) return;
                        session.draft.conflictRecord = (res && res.ok && res.found) ? res.record : null;
                        session.draft.recoveryMode = 'concurrent-conflict';
                        setDraftStatus('warning', 'Không thể lưu bản nháp', 'Phát hiện tab khác vừa cập nhật bản nháp này.');
                        renderRecoveryBanner();
                    });
                } else if (msg.type === 'DRAFT_DELETED') {
                    if (session.draft.savedRevision > 0) {
                        session.draft.savedRevision = 0;
                    }
                    if (session.draft.recoveryMode === 'recovery' || session.draft.recoveryMode === 'stale-source') {
                        hideRecoveryBanner();
                        setDraftStatus('idle', '');
                    }
                }
            });
        }

        function syncFromStudio() {
            if (!session.studio) {
                session.parsedDoc = null;
                session.formattingState = Core.createDefaultFormattingState();
                session.selectedCueKey = null;
                session.selectedCueIndex = -1;
                session.scope = 'track';
                session.dirty = false;
                return null;
            }
            var st = session.studio.getState();
            session.parsedDoc = session.studio.getIntendedDoc();
            session.formattingState = st.formattingState;
            session.selectedCueKey = st.selectedCueKey;
            session.selectedCueIndex = st.selectedCueIndex;
            session.scope = st.scope;
            session.dirty = st.dirty;
            return st;
        }

        function attachStudioFromParsed(rawVtt, parsed, startDirty) {
            session.originalRawVtt = rawVtt;
            session.sourceDoc = parsed;
            session.studio = EditingCore.createStudioDocumentController(parsed, { startDirty: !!startDirty });
            session.cueListWindowStart = 0;
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
        }

        function ensureCreateEmptyStudioIfNeeded() {
            if (session.studio || session.mode !== 'create') return !!session.studio;
            var emptyRaw = 'WEBVTT\n\n';
            var parsed = Core.parseWebVtt(emptyRaw);
            attachStudioFromParsed(emptyRaw, parsed, true);
            return true;
        }

        function ensureSelectedCueInWindow() {
            var count = session.parsedDoc ? session.parsedDoc.cues.length : 0;
            if (count <= CUE_WINDOW_SIZE) {
                session.cueListWindowStart = 0;
                return;
            }
            var maxStart = Math.max(0, count - CUE_WINDOW_SIZE);
            if (session.cueListWindowStart > maxStart) {
                session.cueListWindowStart = maxStart;
            }
            if (session.selectedCueIndex >= 0) {
                if (session.selectedCueIndex < session.cueListWindowStart
                    || session.selectedCueIndex >= session.cueListWindowStart + CUE_WINDOW_SIZE) {
                    session.cueListWindowStart = Math.floor(session.selectedCueIndex / CUE_WINDOW_SIZE) * CUE_WINDOW_SIZE;
                }
            }
        }

        function seekPreviewToCue(cue) {
            if (!session.previewController || !cue) return;
            var durationSec = Math.max(0.001, (cue.endMs - cue.startMs) / 1000);
            var offset = Math.min(0.05, durationSec / 2);
            session.previewController.seekToSeconds((cue.startMs / 1000) + offset);
        }

        function syncEditorInputsFromSelectedCue(options) {
            if (!session.studio || !session.parsedDoc) return;
            var st = session.studio.getState();
            var cue = st.selectedCue;
            if (!cue) return;
            var ov = st.formattingState.cueOverridesByKey[cue.cueKey] || null;
            var forceTiming = options === true || !!(options && options.timing);
            var forceText = options === true || !!(options && options.text);
            var preserveTiming = session.pendingTimingDirty || session.hasInvalidTimingDraft;
            var preserveText = session.pendingTextDirty || session.hasInvalidTextDraft;

            if (cueStartInput && (forceTiming || (!preserveTiming && doc.activeElement !== cueStartInput))) {
                cueStartInput.value = cue.startText;
            }
            if (cueEndInput && (forceTiming || (!preserveTiming && doc.activeElement !== cueEndInput))) {
                cueEndInput.value = cue.endText;
            }
            if (cueLineBreakTextarea && !session.isComposingText && (forceText || (!preserveText && doc.activeElement !== cueLineBreakTextarea))) {
                var activeLines = (ov && Array.isArray(ov.lines)) ? ov.lines : cue.originalPlainLines;
                cueLineBreakTextarea.value = activeLines.join('\n');
            }
        }

        function commitPendingTimingInput(opts) {
            opts = opts || {};
            if (!session.studio || !session.selectedCueKey || !cueStartInput || !cueEndInput) {
                return { ok: true, changed: false };
            }
            var st = session.studio.getState();
            var cue = st.selectedCue;
            if (!cue) return { ok: true, changed: false };

            var rawStart = cueStartInput.value;
            var rawEnd = cueEndInput.value;
            if (!session.pendingTimingDirty && !session.hasInvalidTimingDraft && rawStart === cue.startText && rawEnd === cue.endText) {
                setTimingError('');
                session.hasInvalidTimingDraft = false;
                return { ok: true, changed: false };
            }

            var res = session.studio.editCueTiming(cue.cueKey, rawStart, rawEnd);
            if (!res.ok) {
                if (opts.discardInvalid) {
                    session.pendingTimingDirty = false;
                    session.hasInvalidTimingDraft = false;
                    setTimingError('');
                    syncEditorInputsFromSelectedCue({ timing: true });
                    return { ok: true, changed: false, discardedInvalid: true, error: res.error };
                }
                session.pendingTimingDirty = true;
                session.hasInvalidTimingDraft = true;
                setTimingError(res.error);
                syncControlsFromState();
                scheduleDraftAutosave();
                return { ok: false, error: res.error, field: 'timing' };
            }

            session.pendingTimingDirty = false;
            session.hasInvalidTimingDraft = false;
            setTimingError('');
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                ensureSelectedCueInWindow();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
            }
            return res;
        }

        function commitPendingTextInput(opts) {
            opts = opts || {};
            if (!session.studio || !session.selectedCueKey || !cueLineBreakTextarea) {
                return { ok: true, changed: false };
            }
            if (session.isComposingText && !opts.forceDuringComposition) {
                if (session.hasInvalidTextDraft) {
                    return {
                        ok: false,
                        error: (cueLineBreakErrorEl && cueLineBreakErrorEl.textContent) || 'Nội dung lời thoại chưa hợp lệ.',
                        field: 'text'
                    };
                }
                return { ok: true, changed: false };
            }
            var st = session.studio.getState();
            var cue = st.selectedCue;
            if (!cue) return { ok: true, changed: false };
            var ov = st.formattingState.cueOverridesByKey[cue.cueKey];
            var curDisplayed = (ov && Array.isArray(ov.lines)) ? ov.lines : cue.originalPlainLines;
            var rawText = cueLineBreakTextarea.value;

            if (!session.pendingTextDirty && !session.hasInvalidTextDraft && rawText === curDisplayed.join('\n') && !opts.lineBreakOnly) {
                setTextError('');
                session.hasInvalidTextDraft = false;
                return { ok: true, changed: false };
            }

            var res = session.studio.editCueText(cue.cueKey, rawText, { lineBreakOnly: !!opts.lineBreakOnly });
            if (!res.ok) {
                if (opts.discardInvalid) {
                    session.pendingTextDirty = false;
                    session.hasInvalidTextDraft = false;
                    setTextError('');
                    syncEditorInputsFromSelectedCue({ text: true });
                    return { ok: true, changed: false, discardedInvalid: true, error: res.error };
                }
                session.pendingTextDirty = true;
                session.hasInvalidTextDraft = true;
                setTextError(res.error);
                syncControlsFromState();
                scheduleDraftAutosave();
                return { ok: false, error: res.error, field: 'text' };
            }

            session.pendingTextDirty = false;
            session.hasInvalidTextDraft = false;
            setTextError('');
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
            }
            return res;
        }

        function flushPendingEditorInputs(opts) {
            opts = opts || {};
            if (!session.studio || session.mode === 'preview') {
                return { ok: true };
            }
            var timingRes = commitPendingTimingInput({ discardInvalid: !!opts.discardInvalid });
            if (!timingRes.ok) return timingRes;
            var textRes = commitPendingTextInput({ discardInvalid: !!opts.discardInvalid });
            if (!textRes.ok) return textRes;
            if (session.studio) {
                session.studio.commitPendingGesture();
            }
            return {
                ok: true,
                discardedInvalid: !!(timingRes.discardedInvalid || textRes.discardedInvalid)
            };
        }

        function performUndo() {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs || session.saving || session.mode === 'preview') return;
            if (session.hasInvalidTimingDraft || session.hasInvalidTextDraft) {
                clearDraftFlags();
                syncEditorInputsFromSelectedCue(true);
                showBanner('info', 'Đã hủy nhập liệu chưa hợp lệ và giữ nguyên bản hợp lệ gần nhất.');
                syncControlsFromState();
                scheduleDraftAutosave();
                return;
            }
            var flushRes = flushPendingEditorInputs();
            if (!flushRes.ok) {
                clearDraftFlags();
                syncEditorInputsFromSelectedCue(true);
                showBanner('info', 'Đã hủy nhập liệu chưa hợp lệ và giữ nguyên bản hợp lệ gần nhất.');
                syncControlsFromState();
                scheduleDraftAutosave();
                return;
            }
            var res = session.studio.undo();
            if (!res.ok) return;
            session.editRevision++;
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
        }

        function performRedo() {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs || session.saving || session.mode === 'preview') return;
            if (session.hasInvalidTimingDraft || session.hasInvalidTextDraft) {
                clearDraftFlags();
                syncEditorInputsFromSelectedCue(true);
            }
            var res = session.studio.redo();
            if (!res.ok) return;
            session.editRevision++;
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
        }

        if (presetButtonsWrap) {
            presetButtonsWrap.replaceChildren();
            Core.BUILT_IN_PRESETS.forEach(function (preset) {
                var btn = doc.createElement('button');
                btn.type = 'button';
                btn.className = 'admin-secondary-button hls-btn-sm vtt-fmt-preset-btn';
                btn.setAttribute('data-preset-id', preset.id);
                btn.title = preset.description;
                btn.textContent = preset.label;
                btn.addEventListener('click', function () {
                    if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
                    var flushRes = flushPendingEditorInputs();
                    if (!flushRes.ok) return;
                    var res = session.studio.applyPreset(preset.id);
                    if (!res.ok) return;
                    session.editRevision++;
                    syncFromStudio();
                    syncControlsFromState();
                    refreshPreviewAndMeta(true);
                    scheduleDraftAutosave();
                });
                presetButtonsWrap.appendChild(btn);
            });
        }

        function showBanner(type, message) {
            if (!alertBanner) return;
            if (!message) {
                alertBanner.style.display = 'none';
                alertBanner.textContent = '';
                return;
            }
            alertBanner.style.display = 'block';
            alertBanner.className = 'hls-alert hls-alert-' + (type || 'info');
            alertBanner.textContent = message;
        }

        function showConflictBox(visible) {
            if (conflictBanner) {
                conflictBanner.style.display = visible ? 'flex' : 'none';
            }
        }

        function getEditableStyleTarget() {
            var base = session.formattingState.trackStyle || Core.createDefaultStyle();
            if (session.scope === 'cue' && session.selectedCueKey && session.formattingState.cueOverridesByKey) {
                var ov = session.formattingState.cueOverridesByKey[session.selectedCueKey];
                if (ov && ov.style) {
                    return Object.assign({}, base, ov.style);
                }
            }
            return base;
        }

        function getEditablePlacementTarget() {
            var base = session.formattingState.trackPlacement || Core.createDefaultPlacement();
            if (session.scope === 'cue' && session.selectedCueKey && session.formattingState.cueOverridesByKey) {
                var ov = session.formattingState.cueOverridesByKey[session.selectedCueKey];
                if (ov && ov.placement) {
                    return Object.assign({}, base, ov.placement);
                }
            }
            return base;
        }

        function mutateStyleField(field, value, transient) {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
            var res = session.studio.updateStyleField(session.scope, session.selectedCueKey, field, value, { transient: !!transient });
            if (!res.ok) return;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
        }

        function mutatePlacement(mutator, transient, gestureKey) {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
            var res = session.studio.updatePlacement(session.scope, session.selectedCueKey, mutator, {
                transient: !!transient,
                gestureKey: gestureKey
            });
            if (!res.ok) return;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
        }

        function commitSliderGesture() {
            if (!session.studio) return;
            if (session.studio.commitPendingGesture()) {
                syncFromStudio();
                syncControlsFromState();
            }
        }

        function syncNewMetaPrivateConstraint() {
            if (!newAccessSelect || !newDefaultCheckbox) return;
            if (newAccessSelect.value === 'PRIVATE') {
                newDefaultCheckbox.checked = false;
                newDefaultCheckbox.disabled = true;
            } else {
                newDefaultCheckbox.disabled = session.saving;
            }
        }

        function syncControlsFromState() {
            var studioState = session.studio ? session.studio.getState() : null;
            var cues = studioState ? studioState.cues : [];
            var hasCues = cues.length > 0;
            var selectedCue = studioState ? studioState.selectedCue : null;
            var selectedIdx = studioState ? studioState.selectedCueIndex : -1;
            var overlaps = studioState ? studioState.overlaps : null;
            var blocked = !session.studio || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs) || session.saving;
            var isCreate = session.mode === 'create';
            var isPreview = session.mode === 'preview';
            var style = getEditableStyleTarget();
            var placement = getEditablePlacementTarget();

            if (undoBtn) {
                undoBtn.disabled = blocked || isPreview || !(studioState && studioState.canUndo || session.hasInvalidTimingDraft || session.hasInvalidTextDraft);
            }
            if (redoBtn) {
                redoBtn.disabled = blocked || isPreview || !(studioState && studioState.canRedo);
            }

            if (addCueBeforeBtn) {
                addCueBeforeBtn.disabled = isPreview || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs) || (!session.studio && !isCreate);
            }
            if (addCueAfterBtn) {
                addCueAfterBtn.disabled = isPreview || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs) || (!session.studio && !isCreate);
            }
            if (addCueAtPlayheadBtn) {
                addCueAtPlayheadBtn.disabled = isPreview || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs) || (!session.studio && !isCreate);
            }
            if (deleteCueBtn) {
                deleteCueBtn.disabled = blocked || isPreview || !selectedCue;
            }

            if (overlapSummaryBadge) {
                if (overlaps && overlaps.hasOverlaps) {
                    overlapSummaryBadge.style.display = 'inline-flex';
                    overlapSummaryBadge.textContent = overlaps.overlappingCueCount + ' câu trùng giờ';
                } else {
                    overlapSummaryBadge.style.display = 'none';
                    overlapSummaryBadge.textContent = '';
                }
            }

            if (newMetaBar) {
                newMetaBar.style.display = isCreate ? 'block' : 'none';
            }
            if (isCreate && session.newDraftMeta) {
                if (newLangInput && doc.activeElement !== newLangInput) newLangInput.value = session.newDraftMeta.languageCode || 'vi';
                if (newLabelInput && doc.activeElement !== newLabelInput) newLabelInput.value = session.newDraftMeta.displayLabel || '';
                if (newAccessSelect) newAccessSelect.value = session.newDraftMeta.accessMode || 'PUBLIC';
                if (newOrderInput && doc.activeElement !== newOrderInput) newOrderInput.value = String(session.newDraftMeta.displayOrder != null ? session.newDraftMeta.displayOrder : 0);
                if (newDefaultCheckbox) newDefaultCheckbox.checked = !!session.newDraftMeta.isDefault && (session.newDraftMeta.accessMode !== 'PRIVATE');
                if (newLangInput) newLangInput.disabled = session.saving;
                if (newLabelInput) newLabelInput.disabled = session.saving;
                if (newAccessSelect) newAccessSelect.disabled = session.saving;
                if (newOrderInput) newOrderInput.disabled = session.saving;
                syncNewMetaPrivateConstraint();
            }

            if (scopeTrackRadio) scopeTrackRadio.checked = (session.scope !== 'cue');
            if (scopeCueRadio) {
                scopeCueRadio.checked = (session.scope === 'cue');
                scopeCueRadio.disabled = !hasCues || blocked;
            }
            if (scopeCueLabel) {
                scopeCueLabel.textContent = hasCues && selectedIdx >= 0
                    ? ('Riêng câu #' + (selectedIdx + 1))
                    : 'Riêng câu đang chọn';
            }

            if (presetButtonsWrap) {
                var pBtns = presetButtonsWrap.querySelectorAll('[data-preset-id]');
                for (var i = 0; i < pBtns.length; i++) {
                    var pid = pBtns[i].getAttribute('data-preset-id');
                    pBtns[i].classList.toggle('is-active', pid === session.formattingState.presetId);
                    pBtns[i].disabled = blocked;
                }
            }

            if (fontSelect) { fontSelect.value = style.fontFamilyId || 'system-sans'; fontSelect.disabled = blocked; }
            if (sizeRange) { sizeRange.value = String(style.fontSizePercent || 100); sizeRange.disabled = blocked; }
            if (sizeValue) { sizeValue.textContent = (style.fontSizePercent || 100) + '%'; }
            if (boldCheckbox) { boldCheckbox.checked = !!style.bold; boldCheckbox.disabled = blocked; }
            if (italicCheckbox) { italicCheckbox.checked = !!style.italic; italicCheckbox.disabled = blocked; }
            if (underlineCheckbox) { underlineCheckbox.checked = !!style.underline; underlineCheckbox.disabled = blocked; }
            if (colorInput) { colorInput.value = style.color || '#ffffff'; colorInput.disabled = blocked; }
            if (bgColorInput) { bgColorInput.value = style.backgroundColor || '#000000'; bgColorInput.disabled = blocked; }
            if (bgOpacityRange) { bgOpacityRange.value = String(style.backgroundOpacity != null ? style.backgroundOpacity : 55); bgOpacityRange.disabled = blocked; }
            if (bgOpacityValue) { bgOpacityValue.textContent = (style.backgroundOpacity != null ? style.backgroundOpacity : 55) + '%'; }
            if (shadowSelect) { shadowSelect.value = style.shadowMode || 'soft'; shadowSelect.disabled = blocked; }

            if (placementPresetSelect) {
                placementPresetSelect.value = placement.preset || 'default';
                placementPresetSelect.disabled = blocked;
            }
            var effLine = placement.line != null ? placement.line : 88;
            var effLineAlign = placement.lineAlign
                || (placement.line != null
                    ? (placement.preset === 'top' ? 'start' : (placement.preset === 'middle' ? 'center' : 'end'))
                    : '');
            var effPos = placement.position != null ? placement.position : 50;
            var effSize = placement.size != null ? placement.size : 88;
            var effAlign = placement.align || 'center';
            if (lineRange) { lineRange.value = String(effLine); lineRange.disabled = blocked; }
            if (lineValue) {
                var alignTag = effLineAlign === 'start' ? ' (neo trên)'
                    : (effLineAlign === 'center' ? ' (neo giữa)' : ' (neo dưới)');
                lineValue.textContent = placement.line != null ? (effLine + '%' + alignTag) : 'Mặc định';
            }
            if (lineAlignSelect) {
                lineAlignSelect.value = effLineAlign;
                lineAlignSelect.disabled = blocked;
            }
            if (positionRange) { positionRange.value = String(effPos); positionRange.disabled = blocked; }
            if (positionValue) { positionValue.textContent = placement.position != null ? (effPos + '%') : 'Mặc định'; }
            if (widthRange) { widthRange.value = String(effSize); widthRange.disabled = blocked; }
            if (widthValue) { widthValue.textContent = placement.size != null ? (effSize + '%') : 'Mặc định'; }
            if (alignSelect) { alignSelect.value = effAlign; alignSelect.disabled = blocked; }

            if (cueBox) {
                if (!hasCues || !selectedCue) {
                    cueBox.style.display = 'none';
                } else {
                    cueBox.style.display = 'block';
                    var ov = (session.formattingState.cueOverridesByKey && session.formattingState.cueOverridesByKey[selectedCue.cueKey]) || null;
                    if (cueTimestampEl) {
                        var idPart = selectedCue.id ? ('  •  ID: ' + selectedCue.id) : '';
                        cueTimestampEl.textContent = '#' + (selectedIdx + 1) + '  •  ' + selectedCue.startText + ' --> ' + selectedCue.endText + idPart;
                    }
                    if (cueOverlapWarnEl) {
                        var cueOverlaps = overlaps && overlaps.overlapsByKey ? overlaps.overlapsByKey[selectedCue.cueKey] : null;
                        if (cueOverlaps && cueOverlaps.length > 0) {
                            var summaryList = cueOverlaps.slice(0, 3).map(function (o) {
                                return '#' + o.displayNumber + ' (' + o.startText + ' → ' + o.endText + ')';
                            }).join(', ');
                            cueOverlapWarnEl.style.display = 'block';
                            cueOverlapWarnEl.textContent = 'Cảnh báo trùng thời gian với câu ' + summaryList
                                + (cueOverlaps.length > 3 ? ' và ' + (cueOverlaps.length - 3) + ' câu khác' : '')
                                + '. Hợp lệ nếu hiển thị lời thoại và chú thích song song.';
                        } else {
                            cueOverlapWarnEl.style.display = 'none';
                            cueOverlapWarnEl.textContent = '';
                        }
                    }
                    syncEditorInputsFromSelectedCue(false);
                    if (cueStartInput) cueStartInput.disabled = blocked;
                    if (cueEndInput) cueEndInput.disabled = blocked;
                    if (cueStartMinusBtn) cueStartMinusBtn.disabled = blocked;
                    if (cueStartPlusBtn) cueStartPlusBtn.disabled = blocked;
                    if (cueEndMinusBtn) cueEndMinusBtn.disabled = blocked;
                    if (cueEndPlusBtn) cueEndPlusBtn.disabled = blocked;
                    if (setStartFromPlayheadBtn) setStartFromPlayheadBtn.disabled = blocked;
                    if (setEndFromPlayheadBtn) setEndFromPlayheadBtn.disabled = blocked;
                    if (applyTimingBtn) applyTimingBtn.disabled = blocked;
                    if (cueLineBreakTextarea) cueLineBreakTextarea.disabled = blocked;
                    if (cueApplyTextBtn) cueApplyTextBtn.disabled = blocked;
                    if (cueApplyBreakBtn) cueApplyBreakBtn.disabled = blocked;
                    if (cueSoftWrapBtn) cueSoftWrapBtn.disabled = blocked;
                    if (cueResetBreakBtn) cueResetBreakBtn.disabled = blocked || !(ov && Array.isArray(ov.lines));
                    if (cueClearOverrideBtn) {
                        cueClearOverrideBtn.disabled = blocked || !ov;
                    }
                }
            }

            if (saveBtn) {
                var isArchived = session.subtitle && session.subtitle.publicationStatus === 'ARCHIVED';
                saveBtn.disabled = blocked || isArchived || isPreview;
                saveBtn.style.display = isPreview ? 'none' : '';
                saveBtn.textContent = isCreate
                    ? 'Lưu thành phụ đề Bản nháp'
                    : 'Lưu & thay thế phụ đề';
            }
            if (exportBtn) {
                exportBtn.disabled = !session.parsedDoc || session.saving;
            }
            if (backupExportBtn) {
                backupExportBtn.style.display = isPreview ? 'none' : '';
                backupExportBtn.disabled = !session.studio || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs);
            }
            if (backupImportBtn) {
                backupImportBtn.style.display = isPreview ? 'none' : '';
                backupImportBtn.disabled = session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs);
            }
            if (resetDefaultBtn) resetDefaultBtn.disabled = blocked;
            if (restoreOrigBtn) restoreOrigBtn.disabled = !session.originalRawVtt || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs);
        }

        function renderCueList() {
            if (!cueListEl) return;
            cueListEl.replaceChildren();
            var studioState = session.studio ? session.studio.getState() : null;
            var cues = studioState ? studioState.cues : [];
            var overlaps = studioState ? studioState.overlaps : null;

            if (!session.studio || cues.length === 0) {
                if (cueCountLabel) cueCountLabel.textContent = '0 câu';
                if (cueNavBar) cueNavBar.style.display = 'none';
                var emptyDiv = doc.createElement('div');
                emptyDiv.className = 'hls-subtext';
                emptyDiv.style.padding = '10px';
                emptyDiv.textContent = session.studio
                    ? 'Tệp phụ đề chỉ có phần đầu WEBVTT (chưa có câu thoại). Nhấn "+ Thêm tại mốc video" hoặc "+ Thêm sau" để tạo câu đầu tiên.'
                    : 'Chưa nạp tệp phụ đề. Nhấn "Nhập .vtt" hoặc "+ Thêm tại mốc video" để bắt đầu.';
                cueListEl.appendChild(emptyDiv);
                return;
            }

            if (cueCountLabel) cueCountLabel.textContent = cues.length + ' câu';

            var startIdx = 0;
            var endIdx = cues.length;
            if (cues.length > CUE_WINDOW_SIZE) {
                var maxStart = Math.max(0, cues.length - CUE_WINDOW_SIZE);
                if (session.cueListWindowStart < 0) session.cueListWindowStart = 0;
                if (session.cueListWindowStart > maxStart) session.cueListWindowStart = maxStart;
                startIdx = session.cueListWindowStart;
                endIdx = Math.min(cues.length, startIdx + CUE_WINDOW_SIZE);
                if (cueNavBar) {
                    cueNavBar.style.display = 'flex';
                }
                if (cueWindowInfo) {
                    cueWindowInfo.textContent = (startIdx + 1) + '–' + endIdx + ' / ' + cues.length;
                }
                if (cuePagePrevBtn) cuePagePrevBtn.disabled = startIdx <= 0;
                if (cuePageNextBtn) cuePageNextBtn.disabled = endIdx >= cues.length;
                if (cueJumpInput) {
                    cueJumpInput.max = String(cues.length);
                }
            } else if (cueNavBar) {
                cueNavBar.style.display = 'none';
            }

            var currentVideoMs = (videoEl && Number.isFinite(videoEl.currentTime)) ? (videoEl.currentTime * 1000) : -1;

            for (var i = startIdx; i < endIdx; i++) {
                (function (cue, displayIdx) {
                    var ov = (session.formattingState.cueOverridesByKey && session.formattingState.cueOverridesByKey[cue.cueKey]) || null;
                    var item = doc.createElement('button');
                    item.type = 'button';
                    item.className = 'vtt-fmt-cue-item';
                    item.setAttribute('role', 'option');
                    var isSelected = cue.cueKey === session.selectedCueKey;
                    if (isSelected) item.classList.add('is-selected');
                    item.setAttribute('aria-selected', isSelected ? 'true' : 'false');
                    if (currentVideoMs >= 0 && currentVideoMs >= cue.startMs && currentVideoMs <= cue.endMs) {
                        item.classList.add('is-playing');
                    }
                    item.setAttribute('data-cue-index', String(displayIdx));
                    item.setAttribute('data-cue-key', cue.cueKey);

                    var head = doc.createElement('div');
                    head.className = 'vtt-fmt-cue-head';
                    var timeSpan = doc.createElement('span');
                    timeSpan.className = 'vtt-fmt-cue-time';
                    timeSpan.textContent = '#' + (displayIdx + 1) + '  ' + cue.startText + ' → ' + cue.endText;
                    head.appendChild(timeSpan);

                    var badgesWrap = doc.createElement('span');
                    badgesWrap.className = 'vtt-fmt-cue-badges';
                    if (overlaps && overlaps.overlappingKeys && overlaps.overlappingKeys[cue.cueKey]) {
                        var ovlBadge = doc.createElement('span');
                        ovlBadge.className = 'hls-badge hls-badge-warning';
                        ovlBadge.textContent = 'Trùng giờ';
                        badgesWrap.appendChild(ovlBadge);
                    }
                    if (ov && ((ov.style && Object.keys(ov.style).length > 0) || ov.placement || ov.lines)) {
                        var badge = doc.createElement('span');
                        badge.className = 'hls-badge hls-badge-info';
                        badge.textContent = 'Ghi đè';
                        badgesWrap.appendChild(badge);
                    }
                    if (badgesWrap.children.length > 0) {
                        head.appendChild(badgesWrap);
                    }
                    item.appendChild(head);

                    var textDiv = doc.createElement('div');
                    textDiv.className = 'vtt-fmt-cue-text';
                    var shownLines = (ov && Array.isArray(ov.lines)) ? ov.lines : cue.originalPlainLines;
                    textDiv.textContent = shownLines.join(' / ');
                    item.appendChild(textDiv);

                    item.addEventListener('click', function () {
                        if (!session.studio) return;
                        if (cue.cueKey !== session.selectedCueKey) {
                            var flushRes = flushPendingEditorInputs({ discardInvalid: true });
                            if (flushRes.discardedInvalid) {
                                showBanner('warning', 'Chỉnh sửa không hợp lệ ở câu trước chưa được áp dụng; dữ liệu hợp lệ trước đó vẫn được giữ nguyên.');
                            }
                            session.studio.selectCueByKey(cue.cueKey);
                            clearDraftFlags();
                            syncFromStudio();
                        }
                        seekPreviewToCue(cue);
                        syncControlsFromState();
                        syncEditorInputsFromSelectedCue(true);
                        renderCueList();
                    });

                    cueListEl.appendChild(item);
                    if (isSelected && typeof item.scrollIntoView === 'function') {
                        try { item.scrollIntoView({ block: 'nearest' }); } catch (_) {}
                    }
                })(cues[i], i);
            }
        }

        function getActiveTrackMeta() {
            if (session.mode === 'create' && session.newDraftMeta) {
                return {
                    languageCode: session.newDraftMeta.languageCode || 'vi',
                    displayLabel: session.newDraftMeta.displayLabel || 'Phụ đề mới'
                };
            }
            return session.subtitle || { languageCode: 'vi', displayLabel: 'Xem trước phụ đề' };
        }

        function refreshPreviewAndMeta(immediate) {
            if (!session.studio || !session.parsedDoc) return;
            var vttText = session.originalRawVtt;
            if (!session.parsedDoc.hasUnsupportedConstructs) {
                try {
                    var serialized = Core.serializeWebVtt(session.parsedDoc, session.formattingState);
                    vttText = serialized.vttText;
                } catch (err) {
                    showBanner('error', err.message || 'Lỗi tạo bản xem trước WebVTT.');
                    return;
                }
            }
            if (session.previewController) {
                session.previewController.updateSubtitlePreview(vttText, getActiveTrackMeta(), immediate);
            }
            renderCueList();
        }

        function renderHeaderBadges() {
            if (!statusBadges) return;
            statusBadges.replaceChildren();

            var langText = session.mode === 'create'
                ? ((session.newDraftMeta && session.newDraftMeta.languageCode) || 'VI')
                : ((session.subtitle && session.subtitle.languageCode) || '');
            if (langText) {
                var langBadge = doc.createElement('span');
                langBadge.className = 'hls-badge hls-badge-neutral';
                langBadge.textContent = langText.toUpperCase();
                statusBadges.appendChild(langBadge);
            }

            var pubBadge = doc.createElement('span');
            if (session.mode === 'create') {
                pubBadge.className = 'hls-badge hls-badge-warning';
                pubBadge.textContent = 'Chưa lưu (Bản nháp cục bộ)';
            } else {
                var isPub = session.subtitle && session.subtitle.publicationStatus === 'PUBLISHED';
                pubBadge.className = 'hls-badge ' + (isPub ? 'hls-badge-success' : 'hls-badge-neutral');
                pubBadge.textContent = isPub ? 'Đang xuất bản' : 'Bản nháp';
            }
            statusBadges.appendChild(pubBadge);

            var modeBadge = doc.createElement('span');
            modeBadge.className = 'hls-badge hls-badge-info';
            modeBadge.textContent = session.mode === 'preview' ? 'Chỉ xem trước' : 'Biên tập & Định dạng WebVTT';
            statusBadges.appendChild(modeBadge);
        }

        function startPreviewController(capturedSessionId) {
            if (session.previewController) {
                session.previewController.destroy();
                session.previewController = null;
            }
            session.previewController = new AdminVideoPreviewController({
                videoEl: videoEl,
                viewportEl: previewViewport,
                stageBoxEl: previewStageBox,
                controlsEl: previewControls,
                playPauseBtn: previewPlayPauseBtn,
                seekSliderEl: previewSeekSlider,
                timeDisplayEl: previewTimeDisplay,
                muteBtn: previewMuteBtn,
                pipBtn: previewPipBtn,
                fullscreenBtn: previewFullscreenBtn,
                statusEl: previewStatusEl,
                tracksApi: tracksApi,
                fetchFn: fetchFn,
                win: win,
                doc: doc,
                urlApi: urlApi,
                hlsLoader: hlsLoader
            });
            session.previewController.loadVideo().then(function () {
                if (isCurrentSession(capturedSessionId) && session.parsedDoc) {
                    refreshPreviewAndMeta(true);
                }
            });
        }

        function loadSubtitleContentIntoSession(sub, capturedSessionId) {
            showBanner('info', 'Đang nạp nội dung phụ đề WebVTT...');
            showConflictBox(false);
            var signal = createSessionFetchSignal();
            var fetchOpts = {
                credentials: 'same-origin',
                headers: { 'Accept': 'text/vtt, text/plain' }
            };
            if (signal) fetchOpts.signal = signal;

            return fetchFn(tracksApi + '/subtitles/' + encodeURIComponent(sub.id) + '/content', fetchOpts)
                .then(function (resp) {
                    if (!isCurrentSession(capturedSessionId)) return null;
                    if (!resp.ok) {
                        throw new Error('Không thể nạp tệp phụ đề hiện tại (HTTP ' + resp.status + ').');
                    }
                    return resp.text();
                })
                .then(function (rawVtt) {
                    if (rawVtt === null || !isCurrentSession(capturedSessionId)) return;
                    var parsed = Core.parseWebVtt(rawVtt);
                    attachStudioFromParsed(rawVtt, parsed, false);
                    session.editRevision++;
                    if (DraftStore) {
                        session.draft.sourceContentHash = DraftStore.computeContentFingerprint(rawVtt);
                    }

                    if (parsed.hasUnsupportedConstructs) {
                        showBanner(
                            'warning',
                            'Tệp phụ đề chứa thẻ nâng cao (' + parsed.unsupportedConstructs[0].reason
                            + '). Trình biên tập đã khóa chỉnh sửa để bảo vệ tệp gốc; bạn vẫn có thể xem trước hoặc xuất bản gốc.'
                        );
                    } else {
                        showBanner('', '');
                    }

                    syncControlsFromState();
                    syncEditorInputsFromSelectedCue(true);
                    refreshPreviewAndMeta(true);

                    if (!parsed.hasUnsupportedConstructs && session.mode === 'format') {
                        return discoverDraftsForCurrentSession(capturedSessionId, session.draft.draftEpoch);
                    }
                })
                .catch(function (err) {
                    if (!isCurrentSession(capturedSessionId)) return;
                    if (err && err.name === 'AbortError') return;
                    session.studio = null;
                    session.sourceDoc = null;
                    syncFromStudio();
                    showBanner('error', (err && err.message) || 'Không thể phân tích tệp phụ đề WebVTT.');
                    syncControlsFromState();
                });
        }

        function openModalShell(capturedSessionId) {
            modal.classList.toggle('is-preview-only', session.mode === 'preview');
            modal.hidden = false;
            modal.style.display = 'flex';
            if (doc.body) doc.body.classList.add('vtt-fmt-modal-open');
            startPreviewController(capturedSessionId);
            if (closeBtn && typeof closeBtn.focus === 'function') {
                closeBtn.focus();
            }
        }

        function openForSubtitle(sub, options) {
            if (!sub || !sub.id) return;
            options = options || {};
            cancelSessionAsyncWork();
            var capturedSessionId = ++session.sessionId;
            session.open = true;
            session.mode = options.mode === 'preview' ? 'preview' : 'format';
            session.subtitle = sub;
            session.newDraftMeta = null;
            session.loadedMediaAssetId = sub.subtitleMediaAssetId || null;
            session.originalRawVtt = '';
            session.sourceDoc = null;
            session.studio = null;
            clearDraftFlags();
            syncFromStudio();
            session.saving = false;
            session.editRevision++;
            session.returnFocusEl = doc.activeElement || null;

            clearDraftTimers();
            draftWriteQueued = false;
            session.draft.draftEpoch++;
            session.draft.localDraftId = null;
            session.draft.sourceContentHash = null;
            session.draft.sourceUpdatedAt = sub.updatedAt || null;
            session.draft.savedRevision = 0;
            session.draft.lastSavedAt = null;
            session.draft.dirtySinceLastDraftSave = false;
            session.draft.autosavePausedByConflict = false;
            session.draft.restoredFromStaleSource = false;
            hideRecoveryBanner();
            session.draft.draftKey = session.mode === 'format' ? computeDraftKeyForSession() : null;
            openTabSyncChannelIfNeeded();
            if (session.mode === 'format' && !hasAuthenticatedDraftScope() && DraftStore && (scopeTitleId || scopeEntryId)) {
                setDraftStatus('error', 'Không thể lưu bản nháp', 'Thiếu mã tài khoản xác thực nên bản nháp tự động bị tắt. Hãy dùng "Xuất bản sao lưu".');
            } else {
                setDraftStatus('idle', '');
            }

            if (titleHeading) {
                titleHeading.textContent = (session.mode === 'preview' ? 'Xem thử phụ đề: ' : 'Biên tập & Định dạng phụ đề: ')
                    + (sub.displayLabel || sub.languageCode || 'WebVTT');
            }
            renderHeaderBadges();
            syncControlsFromState();
            openModalShell(capturedSessionId);
            return loadSubtitleContentIntoSession(sub, capturedSessionId);
        }

        /**
         * R1 (FMT-31): Open formatter for a brand-new local WebVTT file BEFORE initial server upload.
         * Performs ZERO MediaAsset allocation or DB writes until explicit Save.
         */
        function openForNewSubtitle(draftInput) {
            draftInput = draftInput || {};
            cancelSessionAsyncWork();
            var capturedSessionId = ++session.sessionId;
            session.open = true;
            session.mode = 'create';
            session.subtitle = null;
            session.loadedMediaAssetId = null;
            session.newDraftMeta = {
                filename: draftInput.filename || 'subtitle.vtt',
                languageCode: (draftInput.languageCode || 'vi').trim(),
                displayLabel: (draftInput.displayLabel || '').trim(),
                accessMode: draftInput.accessMode || 'PUBLIC',
                isDefault: !!draftInput.isDefault && draftInput.accessMode !== 'PRIVATE',
                displayOrder: Number.isFinite(Number(draftInput.displayOrder)) ? Number(draftInput.displayOrder) : 0
            };
            session.originalRawVtt = '';
            session.sourceDoc = null;
            session.studio = null;
            clearDraftFlags();
            syncFromStudio();
            session.saving = false;
            session.editRevision++;
            session.returnFocusEl = doc.activeElement || null;

            clearDraftTimers();
            draftWriteQueued = false;
            session.draft.draftEpoch++;
            session.draft.localDraftId = (DraftStore && typeof DraftStore.generateLocalDraftId === 'function')
                ? DraftStore.generateLocalDraftId()
                : ('ld_' + Date.now());
            session.draft.sourceContentHash = null;
            session.draft.sourceUpdatedAt = null;
            session.draft.savedRevision = 0;
            session.draft.lastSavedAt = null;
            session.draft.dirtySinceLastDraftSave = false;
            session.draft.autosavePausedByConflict = false;
            session.draft.restoredFromStaleSource = false;
            hideRecoveryBanner();
            session.draft.draftKey = computeDraftKeyForSession();
            openTabSyncChannelIfNeeded();
            if (!hasAuthenticatedDraftScope() && DraftStore && (scopeTitleId || scopeEntryId)) {
                setDraftStatus('error', 'Không thể lưu bản nháp', 'Thiếu mã tài khoản xác thực nên bản nháp tự động bị tắt. Hãy dùng "Xuất bản sao lưu".');
            } else {
                setDraftStatus('idle', '');
            }

            if (titleHeading) {
                titleHeading.textContent = 'Biên tập & Định dạng phụ đề mới trước khi tải lên'
                    + (session.newDraftMeta.filename ? ': ' + session.newDraftMeta.filename : '');
            }
            showConflictBox(false);
            renderHeaderBadges();

            if (typeof draftInput.rawVtt === 'string' && draftInput.rawVtt.length > 0) {
                try {
                    var parsed = Core.parseWebVtt(draftInput.rawVtt);
                    attachStudioFromParsed(draftInput.rawVtt, parsed, true);
                    if (DraftStore) {
                        session.draft.sourceContentHash = DraftStore.computeContentFingerprint(draftInput.rawVtt);
                    }
                    if (parsed.hasUnsupportedConstructs) {
                        showBanner(
                            'warning',
                            'Tệp phụ đề chứa thẻ nâng cao (' + parsed.unsupportedConstructs[0].reason
                            + '). Trình biên tập đã khóa chỉnh sửa; bạn vẫn có thể xem trước hoặc xuất bản gốc.'
                        );
                    } else {
                        showBanner('info', 'Đã nạp "' + session.newDraftMeta.filename + '" (' + parsed.cues.length + ' câu). Chưa tải lên máy chủ — hãy xem trước, biên tập, định dạng và nhấn "Lưu thành phụ đề Bản nháp".');
                        scheduleDraftAutosave();
                    }
                } catch (err) {
                    showBanner('error', 'Tệp .vtt không hợp lệ: ' + ((err && err.message) || 'Lỗi WebVTT.'));
                }
            } else {
                showBanner('info', 'Nhấn "Nhập .vtt" để nạp tệp phụ đề cục bộ hoặc nhấn "+ Thêm tại mốc video" để bắt đầu tạo câu phụ đề mới.');
            }

            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            openModalShell(capturedSessionId);
            if (session.parsedDoc) {
                refreshPreviewAndMeta(true);
            } else {
                renderCueList();
            }
            return discoverDraftsForCurrentSession(capturedSessionId, session.draft.draftEpoch);
        }

        function requestClose(force) {
            if (!session.open) return;
            if (!force && session.saving) {
                if (!win.confirm('Đang lưu phụ đề lên máy chủ. Đóng cửa sổ sẽ bỏ qua kết quả hiển thị của phiên lưu này. Tiếp tục đóng?')) {
                    return;
                }
            } else if (!force && (session.dirty || session.pendingTextDirty || session.pendingTimingDirty)) {
                if (!win.confirm('Bạn có thay đổi phụ đề chưa lưu. Đóng trình biên tập và bỏ các thay đổi này?')) {
                    return;
                }
            }
            // Best-effort flush of unsaved local draft before tearing down the editing session
            if (!force && session.studio && session.mode !== 'preview'
                && session.draft.dirtySinceLastDraftSave
                && !session.draft.autosavePausedByConflict
                && !session.draft.autosaveBlockedByPendingRecovery
                && hasAuthenticatedDraftScope()) {
                flushDraftAutosaveNow({ allowAfterClose: true });
            }
            clearDraftTimers();
            draftWriteQueued = false;
            closeTabSyncChannel();
            session.draft.draftEpoch++;
            session.sessionId++; // Invalidates any late in-flight async callbacks belonging to this closed session (R4)
            cancelSessionAsyncWork();
            session.open = false;
            session.studio = null;
            session.sourceDoc = null;
            session.parsedDoc = null;
            session.dirty = false;
            session.saving = false;
            clearDraftFlags();
            hideRecoveryBanner();
            setDraftStatus('idle', '');
            if (session.previewController) {
                session.previewController.destroy();
                session.previewController = null;
            }
            modal.hidden = true;
            modal.style.display = 'none';
            if (doc.body) doc.body.classList.remove('vtt-fmt-modal-open');
            if (session.returnFocusEl && typeof session.returnFocusEl.focus === 'function') {
                try { session.returnFocusEl.focus(); } catch (e) {}
            }
            session.returnFocusEl = null;
        }

        // Best-effort local draft flush on tab backgrounding / pagehide (recovery guarantees extend to last completed durable transaction)
        function handleLifecycleFlush() {
            if (!session.open || session.mode === 'preview' || !session.studio) return;
            if (session.draft.dirtySinceLastDraftSave
                && !session.draft.autosavePausedByConflict
                && !session.draft.autosaveBlockedByPendingRecovery
                && hasAuthenticatedDraftScope()) {
                flushDraftAutosaveNow();
            }
        }
        function onVisibilityChange() {
            if (doc.hidden) {
                handleLifecycleFlush();
            }
        }
        function onPageHide() {
            handleLifecycleFlush();
            closeTabSyncChannel();
        }
        if (doc && typeof doc.addEventListener === 'function') {
            doc.addEventListener('visibilitychange', onVisibilityChange);
        }
        if (win && typeof win.addEventListener === 'function') {
            win.addEventListener('pagehide', onPageHide);
        }

        // Bind new-subtitle metadata bar events (create mode)
        if (newLangInput) newLangInput.addEventListener('input', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.languageCode = newLangInput.value.trim();
                renderHeaderBadges();
                scheduleDraftAutosave();
            }
        });
        if (newLabelInput) newLabelInput.addEventListener('input', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.displayLabel = newLabelInput.value.trim();
                scheduleDraftAutosave();
            }
        });
        if (newAccessSelect) newAccessSelect.addEventListener('change', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.accessMode = newAccessSelect.value;
                if (newAccessSelect.value === 'PRIVATE') session.newDraftMeta.isDefault = false;
                syncNewMetaPrivateConstraint();
                scheduleDraftAutosave();
            }
        });
        if (newOrderInput) newOrderInput.addEventListener('input', function () {
            if (session.newDraftMeta) {
                var parsedOrder = parseInt(newOrderInput.value || '0', 10);
                session.newDraftMeta.displayOrder = (Number.isFinite(parsedOrder) && parsedOrder >= 0)
                    ? Math.min(999, parsedOrder)
                    : 0;
                scheduleDraftAutosave();
            }
        });
        if (newDefaultCheckbox) newDefaultCheckbox.addEventListener('change', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.isDefault = !!newDefaultCheckbox.checked;
                scheduleDraftAutosave();
            }
        });

        // Modal close, Undo/Redo buttons, and keyboard shortcuts (Escape, Ctrl+Z, Ctrl+Y, Ctrl+Shift+Z)
        if (closeBtn) closeBtn.addEventListener('click', function () { requestClose(false); });
        if (cancelBtn) cancelBtn.addEventListener('click', function () { requestClose(false); });
        if (undoBtn) undoBtn.addEventListener('click', function () { performUndo(); });
        if (redoBtn) redoBtn.addEventListener('click', function () { performRedo(); });
        modal.addEventListener('click', function (e) {
            if (e.target === modal) requestClose(false);
        });
        doc.addEventListener('keydown', function (e) {
            if (!session.open) return;
            if (e.key === 'Escape') {
                e.preventDefault();
                requestClose(false);
                return;
            }
            if (session.mode === 'preview' || session.saving || !session.studio || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return;
            }
            if (session.isComposingText) {
                return;
            }
            var action = EditingCore.classifyHistoryShortcut(e, doc.activeElement);
            if (action === 'undo') {
                e.preventDefault();
                performUndo();
            } else if (action === 'redo') {
                e.preventDefault();
                performRedo();
            }
        });

        if (videoEl) {
            videoEl.addEventListener('timeupdate', function () {
                if (!session.open || !session.parsedDoc) return;
                var cues = session.parsedDoc.cues || [];
                var tMs = (typeof videoEl.currentTime === 'number' && Number.isFinite(videoEl.currentTime))
                    ? videoEl.currentTime * 1000
                    : -1;
                var activeIdx = Core.findActiveCueIndexAtTime(cues, videoEl.currentTime);
                session.activePlaybackCueIndex = activeIdx;
                if (cueListEl) {
                    var activeKeyMap = {};
                    if (tMs >= 0) {
                        for (var c = 0; c < cues.length; c++) {
                            if (tMs >= cues[c].startMs && tMs <= cues[c].endMs) {
                                activeKeyMap[cues[c].cueKey] = true;
                            }
                        }
                    }
                    var buttons = cueListEl.querySelectorAll('.vtt-fmt-cue-item');
                    for (var i = 0; i < buttons.length; i++) {
                        var ck = buttons[i].getAttribute('data-cue-key');
                        buttons[i].classList.toggle('is-playing', !!(ck && activeKeyMap[ck]));
                    }
                }
            });
        }

        if (seekBackBtn) seekBackBtn.addEventListener('click', function () {
            if (session.previewController && videoEl) session.previewController.seekToSeconds((videoEl.currentTime || 0) - 5);
        });
        if (seekFwdBtn) seekFwdBtn.addEventListener('click', function () {
            if (session.previewController && videoEl) session.previewController.seekToSeconds((videoEl.currentTime || 0) + 5);
        });
        if (seekActiveCueBtn) seekActiveCueBtn.addEventListener('click', function () {
            if (session.previewController && session.studio) {
                var st = session.studio.getState();
                if (st.selectedCue) {
                    seekPreviewToCue(st.selectedCue);
                }
            }
        });

        // Cue creation & deletion controls
        function handleCueAdded(res, feedbackMsg) {
            if (!res || !res.ok) {
                if (res && res.error) showBanner('error', res.error);
                return;
            }
            session.editRevision++;
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
            if (feedbackMsg) showBanner('info', feedbackMsg);
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
            if (res.cue) {
                seekPreviewToCue(res.cue);
            }
        }

        if (addCueBeforeBtn) addCueBeforeBtn.addEventListener('click', function () {
            if (session.mode === 'preview' || session.saving) return;
            if (!ensureCreateEmptyStudioIfNeeded()) return;
            if (!flushPendingEditorInputs().ok) return;
            var res = session.studio.addCueBefore(session.selectedCueKey);
            handleCueAdded(res, 'Đã thêm câu phụ đề mới phía trước câu đang chọn.');
        });

        if (addCueAfterBtn) addCueAfterBtn.addEventListener('click', function () {
            if (session.mode === 'preview' || session.saving) return;
            if (!ensureCreateEmptyStudioIfNeeded()) return;
            if (!flushPendingEditorInputs().ok) return;
            var res = session.studio.addCueAfter(session.selectedCueKey);
            handleCueAdded(res, 'Đã thêm câu phụ đề mới phía sau câu đang chọn.');
        });

        if (addCueAtPlayheadBtn) addCueAtPlayheadBtn.addEventListener('click', function () {
            if (session.mode === 'preview' || session.saving) return;
            if (!ensureCreateEmptyStudioIfNeeded()) return;
            if (!flushPendingEditorInputs().ok) return;
            var currentSec = (videoEl && Number.isFinite(videoEl.currentTime) && videoEl.currentTime >= 0)
                ? videoEl.currentTime
                : 0;
            var res = session.studio.addCueAtTime(currentSec);
            handleCueAdded(res, 'Đã thêm câu phụ đề mới tại mốc video ' + EditingCore.formatTimestampMs(Math.round(currentSec * 1000)) + '.');
        });

        if (deleteCueBtn) deleteCueBtn.addEventListener('click', function () {
            if (!session.studio || !session.selectedCueKey || session.mode === 'preview' || session.saving) return;
            var deletedDisplayNum = session.selectedCueIndex + 1;
            clearDraftFlags();
            var res = session.studio.deleteCue(session.selectedCueKey);
            if (!res.ok) {
                showBanner('error', res.error || 'Không thể xóa câu phụ đề đang chọn.');
                return;
            }
            session.editRevision++;
            syncFromStudio();
            ensureSelectedCueInWindow();
            showBanner('info', 'Đã xóa câu phụ đề #' + deletedDisplayNum + '. Bạn có thể nhấn Hoàn tác (Ctrl+Z) để khôi phục.');
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
        });

        // Long-document cue list pagination & direct jump
        if (cuePagePrevBtn) cuePagePrevBtn.addEventListener('click', function () {
            session.cueListWindowStart = Math.max(0, session.cueListWindowStart - CUE_WINDOW_SIZE);
            renderCueList();
        });
        if (cuePageNextBtn) cuePageNextBtn.addEventListener('click', function () {
            var count = session.parsedDoc ? session.parsedDoc.cues.length : 0;
            var maxStart = Math.max(0, count - CUE_WINDOW_SIZE);
            session.cueListWindowStart = Math.min(maxStart, session.cueListWindowStart + CUE_WINDOW_SIZE);
            renderCueList();
        });
        function jumpToCueNumber() {
            if (!session.studio || !cueJumpInput) return;
            var count = session.parsedDoc ? session.parsedDoc.cues.length : 0;
            if (count === 0) return;
            var rawNum = parseInt(cueJumpInput.value, 10);
            if (!Number.isFinite(rawNum) || rawNum < 1 || rawNum > count) {
                showBanner('error', 'Vui lòng nhập số thứ tự câu hợp lệ từ 1 đến ' + count + '.');
                return;
            }
            var flushRes = flushPendingEditorInputs({ discardInvalid: true });
            if (flushRes.discardedInvalid) {
                showBanner('warning', 'Chỉnh sửa không hợp lệ ở câu trước chưa được áp dụng.');
            }
            session.studio.selectCueByIndex(rawNum - 1);
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
            var st = session.studio.getState();
            if (st.selectedCue) seekPreviewToCue(st.selectedCue);
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            renderCueList();
        }
        if (cueJumpBtn) cueJumpBtn.addEventListener('click', jumpToCueNumber);
        if (cueJumpInput) cueJumpInput.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') {
                e.preventDefault();
                jumpToCueNumber();
            }
        });

        // Selected cue timestamp editing controls
        if (cueStartInput) {
            cueStartInput.addEventListener('input', function () {
                session.pendingTimingDirty = true;
                scheduleDraftAutosave();
            });
            cueStartInput.addEventListener('blur', function () {
                commitPendingTimingInput();
            });
            cueStartInput.addEventListener('keydown', function (e) {
                if (e.key === 'Enter') {
                    e.preventDefault();
                    commitPendingTimingInput();
                }
            });
        }
        if (cueEndInput) {
            cueEndInput.addEventListener('input', function () {
                session.pendingTimingDirty = true;
                scheduleDraftAutosave();
            });
            cueEndInput.addEventListener('blur', function () {
                commitPendingTimingInput();
            });
            cueEndInput.addEventListener('keydown', function (e) {
                if (e.key === 'Enter') {
                    e.preventDefault();
                    commitPendingTimingInput();
                }
            });
        }
        if (applyTimingBtn) {
            applyTimingBtn.addEventListener('click', function () {
                session.pendingTimingDirty = true;
                commitPendingTimingInput();
            });
        }

        function handleNudgeTiming(edge, deltaMs) {
            if (!session.studio || !session.selectedCueKey || session.saving) return;
            var timingFlush = commitPendingTimingInput();
            if (!timingFlush.ok) {
                return;
            }
            var res = session.studio.nudgeCueTiming(session.selectedCueKey, edge, deltaMs);
            if (!res.ok) {
                setTimingError(res.error);
                return;
            }
            setTimingError('');
            session.pendingTimingDirty = false;
            session.hasInvalidTimingDraft = false;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                ensureSelectedCueInWindow();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
            }
        }
        if (cueStartMinusBtn) cueStartMinusBtn.addEventListener('click', function () { handleNudgeTiming('start', -100); });
        if (cueStartPlusBtn) cueStartPlusBtn.addEventListener('click', function () { handleNudgeTiming('start', 100); });
        if (cueEndMinusBtn) cueEndMinusBtn.addEventListener('click', function () { handleNudgeTiming('end', -100); });
        if (cueEndPlusBtn) cueEndPlusBtn.addEventListener('click', function () { handleNudgeTiming('end', 100); });

        function handleSetEdgeFromPlayhead(edge) {
            if (!session.studio || !session.selectedCueKey || session.saving) return;
            var timingFlush = commitPendingTimingInput();
            if (!timingFlush.ok) {
                return;
            }
            var playheadSec = (videoEl && Number.isFinite(videoEl.currentTime) && videoEl.currentTime >= 0)
                ? videoEl.currentTime
                : 0;
            var playheadMs = Math.round(playheadSec * 1000);
            var res = session.studio.setCueEdgeFromPlayhead(session.selectedCueKey, edge, playheadSec);
            if (!res.ok) {
                // Populate the targeted input so the operator sees the playhead timestamp without corrupting the last valid document
                var formatted = EditingCore.formatTimestampMs(playheadMs);
                if (edge === 'start' && cueStartInput) cueStartInput.value = formatted;
                if (edge === 'end' && cueEndInput) cueEndInput.value = formatted;
                session.pendingTimingDirty = true;
                session.hasInvalidTimingDraft = true;
                setTimingError(res.error);
                syncControlsFromState();
                scheduleDraftAutosave();
                return;
            }
            setTimingError('');
            session.pendingTimingDirty = false;
            session.hasInvalidTimingDraft = false;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                ensureSelectedCueInWindow();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ timing: true });
            }
        }
        if (setStartFromPlayheadBtn) setStartFromPlayheadBtn.addEventListener('click', function () { handleSetEdgeFromPlayhead('start'); });
        if (setEndFromPlayheadBtn) setEndFromPlayheadBtn.addEventListener('click', function () { handleSetEdgeFromPlayhead('end'); });

        // Selected cue dialogue textarea (supports IME composition & blur commit)
        if (cueLineBreakTextarea) {
            cueLineBreakTextarea.addEventListener('compositionstart', function () {
                session.isComposingText = true;
            });
            cueLineBreakTextarea.addEventListener('compositionend', function () {
                session.isComposingText = false;
                session.pendingTextDirty = true;
                scheduleDraftAutosave();
            });
            cueLineBreakTextarea.addEventListener('input', function () {
                if (!session.isComposingText) {
                    session.pendingTextDirty = true;
                    scheduleDraftAutosave();
                }
            });
            cueLineBreakTextarea.addEventListener('blur', function () {
                if (!session.isComposingText) {
                    commitPendingTextInput();
                }
            });
        }
        if (cueApplyTextBtn) {
            cueApplyTextBtn.addEventListener('click', function () {
                session.pendingTextDirty = true;
                commitPendingTextInput({ forceDuringComposition: true });
            });
        }

        if (scopeTrackRadio) scopeTrackRadio.addEventListener('change', function () {
            if (scopeTrackRadio.checked && session.studio) {
                session.studio.setScope('track');
                syncFromStudio();
                syncControlsFromState();
            }
        });
        if (scopeCueRadio) scopeCueRadio.addEventListener('change', function () {
            if (scopeCueRadio.checked && session.studio) {
                session.studio.setScope('cue');
                syncFromStudio();
                syncControlsFromState();
            }
        });

        if (fontSelect) fontSelect.addEventListener('change', function () { mutateStyleField('fontFamilyId', fontSelect.value, false); });
        if (sizeRange) {
            sizeRange.addEventListener('input', function () { mutateStyleField('fontSizePercent', parseInt(sizeRange.value, 10) || 100, true); });
            sizeRange.addEventListener('change', commitSliderGesture);
        }
        if (boldCheckbox) boldCheckbox.addEventListener('change', function () { mutateStyleField('bold', !!boldCheckbox.checked, false); });
        if (italicCheckbox) italicCheckbox.addEventListener('change', function () { mutateStyleField('italic', !!italicCheckbox.checked, false); });
        if (underlineCheckbox) underlineCheckbox.addEventListener('change', function () { mutateStyleField('underline', !!underlineCheckbox.checked, false); });
        if (colorInput) {
            colorInput.addEventListener('input', function () { mutateStyleField('color', colorInput.value, true); });
            colorInput.addEventListener('change', commitSliderGesture);
        }
        if (bgColorInput) {
            bgColorInput.addEventListener('input', function () { mutateStyleField('backgroundColor', bgColorInput.value, true); });
            bgColorInput.addEventListener('change', commitSliderGesture);
        }
        if (bgOpacityRange) {
            bgOpacityRange.addEventListener('input', function () { mutateStyleField('backgroundOpacity', parseInt(bgOpacityRange.value, 10), true); });
            bgOpacityRange.addEventListener('change', commitSliderGesture);
        }
        if (shadowSelect) shadowSelect.addEventListener('change', function () { mutateStyleField('shadowMode', shadowSelect.value, false); });

        if (placementPresetSelect) placementPresetSelect.addEventListener('change', function () {
            var presetKey = placementPresetSelect.value;
            var preset = Core.PLACEMENT_PRESETS[presetKey];
            mutatePlacement(function (p) {
                if (preset) {
                    p.preset = preset.id;
                    p.line = preset.line;
                    p.lineAlign = preset.lineAlign != null ? preset.lineAlign : null;
                    p.position = preset.position;
                    p.align = preset.align;
                    p.size = preset.size;
                } else {
                    p.preset = 'custom';
                }
            }, false);
        });
        if (lineRange) {
            lineRange.addEventListener('input', function () {
                var nextLine = parseInt(lineRange.value, 10);
                mutatePlacement(function (p) {
                    var prevPreset = p.preset;
                    p.preset = 'custom';
                    p.line = nextLine;
                    if (!p.lineAlign || prevPreset === 'top' || prevPreset === 'middle') {
                        p.lineAlign = nextLine <= 25 ? 'start' : 'end';
                    }
                }, true, 'placement:line:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            lineRange.addEventListener('change', commitSliderGesture);
        }
        if (lineAlignSelect) lineAlignSelect.addEventListener('change', function () {
            var selectedAlign = lineAlignSelect.value || null;
            mutatePlacement(function (p, draft) {
                p.preset = 'custom';
                p.lineAlign = selectedAlign;
                if (selectedAlign && p.line == null) {
                    var hasExistingLineSetting = false;
                    var cuesArr = (draft && Array.isArray(draft.cues)) ? draft.cues : [];
                    if (session.scope === 'cue' && session.selectedCueKey) {
                        var selCue = cuesArr.find(function (c) { return c.cueKey === session.selectedCueKey; });
                        hasExistingLineSetting = Boolean(selCue && selCue.settingsMap && selCue.settingsMap.line && selCue.settingsMap.line !== 'auto');
                    } else {
                        hasExistingLineSetting = cuesArr.some(function (c) {
                            return Boolean(c.settingsMap && c.settingsMap.line && c.settingsMap.line !== 'auto');
                        });
                    }
                    if (!hasExistingLineSetting) {
                        p.line = selectedAlign === 'start' ? 12 : (selectedAlign === 'center' ? 50 : 88);
                    }
                }
            }, false);
        });
        if (positionRange) {
            positionRange.addEventListener('input', function () {
                mutatePlacement(function (p) { p.preset = 'custom'; p.position = parseInt(positionRange.value, 10); }, true, 'placement:position:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            positionRange.addEventListener('change', commitSliderGesture);
        }
        if (widthRange) {
            widthRange.addEventListener('input', function () {
                mutatePlacement(function (p) { p.preset = 'custom'; p.size = parseInt(widthRange.value, 10); }, true, 'placement:size:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            widthRange.addEventListener('change', commitSliderGesture);
        }
        if (alignSelect) alignSelect.addEventListener('change', function () {
            mutatePlacement(function (p) { p.preset = 'custom'; p.align = alignSelect.value; }, false);
        });

        if (cueApplyBreakBtn) cueApplyBreakBtn.addEventListener('click', function () {
            if (!session.studio || !session.selectedCueKey || !cueLineBreakTextarea) return;
            session.pendingTextDirty = true;
            commitPendingTextInput({ lineBreakOnly: true, forceDuringComposition: true });
        });

        if (cueSoftWrapBtn) cueSoftWrapBtn.addEventListener('click', function () {
            if (!session.studio || !session.selectedCueKey) return;
            var textFlush = commitPendingTextInput();
            if (!textFlush.ok) {
                return;
            }
            var res = session.studio.applySoftWrap(session.selectedCueKey, 42);
            if (!res.ok) {
                setTextError(res.error);
                return;
            }
            setTextError('');
            session.pendingTextDirty = false;
            session.hasInvalidTextDraft = false;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
            }
        });

        if (cueResetBreakBtn) cueResetBreakBtn.addEventListener('click', function () {
            if (!session.studio || !session.selectedCueKey) return;
            var textFlush = commitPendingTextInput();
            if (!textFlush.ok) {
                return;
            }
            var res = session.studio.resetCueLineBreaks(session.selectedCueKey);
            if (!res.ok) return;
            setTextError('');
            session.pendingTextDirty = false;
            session.hasInvalidTextDraft = false;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
                syncEditorInputsFromSelectedCue({ text: true });
            }
        });

        if (cueClearOverrideBtn) cueClearOverrideBtn.addEventListener('click', function () {
            if (!session.studio || !session.selectedCueKey) return;
            var prevOv = session.formattingState.cueOverridesByKey && session.formattingState.cueOverridesByKey[session.selectedCueKey];
            var hadLineOverride = !!(prevOv && Array.isArray(prevOv.lines));
            if (hadLineOverride) {
                var textFlush = commitPendingTextInput();
                if (!textFlush.ok) {
                    return;
                }
            }
            var res = session.studio.clearCueOverride(session.selectedCueKey);
            if (!res.ok) return;
            if (res.changed) {
                if (hadLineOverride) {
                    setTextError('');
                    session.pendingTextDirty = false;
                    session.hasInvalidTextDraft = false;
                }
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                syncEditorInputsFromSelectedCue(hadLineOverride ? { text: true } : false);
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
            }
        });

        if (resetDefaultBtn) resetDefaultBtn.addEventListener('click', function () {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
            if (!flushPendingEditorInputs().ok) return;
            var res = session.studio.resetFormattingDefaults();
            if (!res.ok) return;
            session.editRevision++;
            syncFromStudio();
            showBanner('info', 'Đã đặt lại kiểu hiển thị mặc định (giữ nguyên các câu phụ đề đã chỉnh sửa; có thể Hoàn tác).');
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
        });

        if (restoreOrigBtn) restoreOrigBtn.addEventListener('click', function () {
            if (!session.studio || !session.originalRawVtt) return;
            clearDraftFlags();
            var res = session.studio.restoreOriginalSource();
            if (!res.ok) return;
            session.editRevision++;
            syncFromStudio();
            ensureSelectedCueInWindow();
            showBanner('info', 'Đã khôi phục về nguyên bản tệp phụ đề vừa nạp (nhấn Hoàn tác nếu muốn quay lại bản vừa sửa).');
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            refreshPreviewAndMeta(true);
            scheduleDraftAutosave();
        });

        function handleLocalImportFile(file) {
            if (!file) return;
            if (file.size > Core.MAX_WEBVTT_BYTES) {
                showBanner('error', 'Tệp .vtt nhập vào vượt quá giới hạn 2 MiB. Bản hiện tại được giữ nguyên.');
                return;
            }
            if (!FileReaderCtor) {
                showBanner('error', 'Trình duyệt không hỗ trợ đọc tệp cục bộ.');
                return;
            }
            var capturedSessionId = session.sessionId;
            var capturedImportSeq = ++session.importSeq;
            if (session.activeFileReader && typeof session.activeFileReader.abort === 'function') {
                try { session.activeFileReader.abort(); } catch (e) {}
            }
            var reader = new FileReaderCtor();
            session.activeFileReader = reader;
            reader.onload = function () {
                if (session.activeFileReader === reader) session.activeFileReader = null;
                if (!isCurrentSession(capturedSessionId) || capturedImportSeq !== session.importSeq) return;
                try {
                    var raw = String(reader.result || '');
                    var parsed = Core.parseWebVtt(raw);
                    attachStudioFromParsed(raw, parsed, true);
                    session.editRevision++;
                    if (DraftStore) {
                        session.draft.sourceContentHash = DraftStore.computeContentFingerprint(raw);
                    }
                    session.draft.restoredFromStaleSource = false;
                    if (session.mode === 'create' && session.newDraftMeta) {
                        session.newDraftMeta.filename = file.name || session.newDraftMeta.filename;
                    }
                    if (parsed.hasUnsupportedConstructs) {
                        showBanner('warning', 'Đã nạp "' + file.name + '" nhưng tệp chứa thẻ nâng cao. Lưu ghi đè bị khóa để bảo vệ bản gốc.');
                    } else {
                        showBanner('success', 'Đã nhập tệp "' + file.name + '" (' + parsed.cues.length + ' câu). Chưa ghi lên máy chủ cho tới khi nhấn Lưu.');
                        scheduleDraftAutosave();
                    }
                    syncControlsFromState();
                    syncEditorInputsFromSelectedCue(true);
                    refreshPreviewAndMeta(true);
                } catch (err) {
                    showBanner('error', 'Tệp nhập không hợp lệ (bản đang mở được giữ nguyên): ' + ((err && err.message) || 'Lỗi WebVTT.'));
                }
            };
            reader.onerror = function () {
                if (session.activeFileReader === reader) session.activeFileReader = null;
                if (!isCurrentSession(capturedSessionId) || capturedImportSeq !== session.importSeq) return;
                showBanner('error', 'Không thể đọc tệp .vtt cục bộ. Bản đang mở được giữ nguyên.');
            };
            reader.readAsText(file, 'utf-8');
        }

        if (importBtn && importFileInput) {
            importBtn.addEventListener('click', function () {
                if (session.dirty && session.parsedDoc && !win.confirm('Nhập tệp .vtt mới sẽ thay thế bản nháp định dạng đang mở trong khung này. Tiếp tục?')) {
                    return;
                }
                importFileInput.value = '';
                importFileInput.click();
            });
            importFileInput.addEventListener('change', function () {
                var file = importFileInput.files && importFileInput.files[0];
                importFileInput.value = '';
                handleLocalImportFile(file);
            });
        }

        if (exportBtn) {
            exportBtn.addEventListener('click', function () {
                if (!session.studio || !session.parsedDoc) return;
                if (!session.parsedDoc.hasUnsupportedConstructs) {
                    var flushRes = flushPendingEditorInputs();
                    if (!flushRes.ok) {
                        showBanner('error', 'Vui lòng sửa hoặc hoàn tác dữ liệu không hợp lệ ở câu đang chọn trước khi xuất tệp .vtt.');
                        return;
                    }
                }
                var textToExport = session.originalRawVtt;
                if (!session.parsedDoc.hasUnsupportedConstructs) {
                    try {
                        textToExport = session.studio.serialize().vttText;
                    } catch (err) {
                        showBanner('error', err.message || 'Không thể xuất tệp WebVTT.');
                        return;
                    }
                }
                var meta = getActiveTrackMeta();
                var lang = meta.languageCode || 'sub';
                var filename = 'subtitle-' + lang + '-formatted.vtt';
                var blob = new Blob([textToExport], { type: 'text/vtt;charset=utf-8' });
                if (urlApi && typeof urlApi.createObjectURL === 'function') {
                    var url = urlApi.createObjectURL(blob);
                    var a = doc.createElement('a');
                    a.href = url;
                    a.download = filename;
                    doc.body.appendChild(a);
                    a.click();
                    doc.body.removeChild(a);
                    setTimeout(function () {
                        if (typeof urlApi.revokeObjectURL === 'function') urlApi.revokeObjectURL(url);
                    }, 1000);
                }
            });
        }

        // H5: JSON Draft Backup Export & Import (remains available even when IndexedDB fails or pending inputs are invalid)
        function handleBackupExport(explicitDraftRecord) {
            if (!DraftStore) {
                showBanner('error', 'Mô-đun sao lưu bản nháp chưa sẵn sàng.');
                return false;
            }
            var record = explicitDraftRecord || buildCurrentDraftRecord({ forBackup: true });
            if (!record) {
                showBanner('error', 'Chưa có tài liệu phụ đề để xuất bản sao lưu.');
                return false;
            }
            var built = DraftStore.buildBackupEnvelope(record);
            if (!built || !built.ok) {
                showBanner('error', (built && built.error) || 'Không thể tạo tệp sao lưu bản nháp.');
                return false;
            }
            triggerJsonFileDownload(built.jsonText, built.filename);
            showBanner('info', 'Đã xuất bản sao lưu bản nháp (' + Math.ceil(built.byteLength / 1024) + ' KiB). Tệp này lưu toàn bộ bản chỉnh sửa cùng dữ liệu đang nhập.');
            return true;
        }

        function handleBackupImportText(rawJsonText, filename) {
            if (!DraftStore) {
                showBanner('error', 'Mô-đun sao lưu bản nháp chưa sẵn sàng.');
                return false;
            }
            var currentCtx = {
                titleId: scopeTitleId,
                entryId: scopeEntryId,
                mode: session.mode,
                subtitleId: session.subtitle ? session.subtitle.id : null,
                sourceMediaAssetId: session.loadedMediaAssetId,
                sourceContentHash: session.draft.sourceContentHash
            };
            var parsed = DraftStore.parseAndValidateBackupJson(rawJsonText, currentCtx);
            if (!parsed || !parsed.ok) {
                showBanner('error', 'Từ chối nhập bản sao lưu (dữ liệu đang mở được giữ nguyên): ' + ((parsed && parsed.error) || 'Tệp không hợp lệ.'));
                return false;
            }
            var analysis = parsed.analysis || { hasMismatch: false, warnings: [], sourceStale: false };
            var hasUnsavedCurrent = Boolean(session.dirty || session.pendingTextDirty || session.pendingTimingDirty);
            if (analysis.hasMismatch || hasUnsavedCurrent) {
                var lines = ['Xác nhận nhập bản sao lưu' + (filename ? (' "' + filename + '"') : '') + '?'];
                if (hasUnsavedCurrent) {
                    lines.push('- Thao tác này sẽ thay thế các thay đổi chưa lưu hiện tại trong khung biên tập.');
                }
                for (var wi = 0; wi < analysis.warnings.length; wi++) {
                    lines.push('- Cảnh báo: ' + analysis.warnings[wi]);
                }
                if (!win.confirm(lines.join('\n'))) {
                    return false;
                }
            }
            return restoreDraftRecordIntoSession(parsed.draft, {
                fromBackup: true,
                isStaleSource: !!analysis.sourceStale,
                analysis: analysis
            });
        }

        function handleBackupImportFile(file) {
            if (!file || !DraftStore) return;
            if (file.size > DraftStore.MAX_DRAFT_PAYLOAD_BYTES) {
                showBanner('error', 'Tệp sao lưu vượt quá giới hạn dung lượng cho phép (' + Math.floor(DraftStore.MAX_DRAFT_PAYLOAD_BYTES / 1024) + ' KiB). Dữ liệu đang mở được giữ nguyên.');
                return;
            }
            if (!FileReaderCtor) {
                showBanner('error', 'Trình duyệt không hỗ trợ đọc tệp sao lưu cục bộ.');
                return;
            }
            var capturedSessionId = session.sessionId;
            var capturedImportSeq = ++session.importSeq;
            var reader = new FileReaderCtor();
            session.activeFileReader = reader;
            reader.onload = function () {
                if (session.activeFileReader === reader) session.activeFileReader = null;
                if (!isCurrentSession(capturedSessionId) || capturedImportSeq !== session.importSeq) return;
                handleBackupImportText(String(reader.result || ''), file.name || '');
            };
            reader.onerror = function () {
                if (session.activeFileReader === reader) session.activeFileReader = null;
                if (!isCurrentSession(capturedSessionId) || capturedImportSeq !== session.importSeq) return;
                showBanner('error', 'Không thể đọc tệp sao lưu JSON. Dữ liệu đang mở được giữ nguyên.');
            };
            reader.readAsText(file, 'utf-8');
        }

        if (backupExportBtn) {
            backupExportBtn.addEventListener('click', function () {
                handleBackupExport(null);
            });
        }
        if (backupImportBtn && backupImportInput) {
            backupImportBtn.addEventListener('click', function () {
                backupImportInput.value = '';
                backupImportInput.click();
            });
            backupImportInput.addEventListener('change', function () {
                var file = backupImportInput.files && backupImportInput.files[0];
                backupImportInput.value = '';
                handleBackupImportFile(file);
            });
        }

        // H5: Recovery & Concurrent-Tab Conflict Banner Actions
        if (draftSelectEl) {
            draftSelectEl.addEventListener('change', function () {
                session.draft.selectedRecoveryKey = draftSelectEl.value || null;
                renderRecoveryBanner();
            });
        }
        if (draftRestoreBtn) {
            draftRestoreBtn.addEventListener('click', function () {
                var mode = session.draft.recoveryMode;
                if (mode === 'concurrent-conflict') {
                    var rec = session.draft.conflictRecord;
                    if (!rec) return;
                    restoreDraftRecordIntoSession(rec, {
                        fromBackup: false,
                        isStaleSource: false
                    });
                    return;
                }
                var selected = getSelectedPendingRecoveryDraft();
                if (!selected) return;
                restoreDraftRecordIntoSession(selected, {
                    fromBackup: false,
                    isStaleSource: mode === 'stale-source'
                });
            });
        }
        if (draftBackupStoredBtn) {
            draftBackupStoredBtn.addEventListener('click', function () {
                var mode = session.draft.recoveryMode;
                if (mode === 'concurrent-conflict') {
                    // Export THIS tab's live working copy so user never loses current unsaved edits
                    handleBackupExport(null);
                    return;
                }
                var selected = getSelectedPendingRecoveryDraft();
                handleBackupExport(selected || null);
            });
        }
        if (draftDiscardBtn) {
            draftDiscardBtn.addEventListener('click', function () {
                var mode = session.draft.recoveryMode;
                var isCorruptedDiscard = (mode === 'corrupted');
                var selected = isCorruptedDiscard ? null : getSelectedPendingRecoveryDraft();
                var targetKey = isCorruptedDiscard
                    ? session.draft.draftKey
                    : (selected ? selected.draftKey : session.draft.draftKey);
                if (!targetKey) {
                    hideRecoveryBanner();
                    setDraftStatus('idle', '');
                    return;
                }
                var expectedMaxRevision = null;
                if (!isCorruptedDiscard) {
                    if (selected && Number.isInteger(selected.draftRevision)) {
                        expectedMaxRevision = selected.draftRevision;
                    } else if (targetKey === session.draft.draftKey && Number.isInteger(session.draft.savedRevision)) {
                        expectedMaxRevision = session.draft.savedRevision;
                    }
                }
                clearDraftTimers();
                draftWriteQueued = false;
                var capturedSessionId = session.sessionId;
                var capturedEpoch = ++session.draft.draftEpoch;
                var deleteOpts = isCorruptedDiscard
                    ? { corruptedOnly: true }
                    : {
                        maxRevision: expectedMaxRevision,
                        allowOwnTabId: session.draft.tabId,
                        conflictOnNewer: true
                    };
                enqueueDraftDelete(targetKey, deleteOpts).then(function (delRes) {
                    if (!isCurrentSession(capturedSessionId) || capturedEpoch !== session.draft.draftEpoch) {
                        return;
                    }
                    if (delRes && delRes.code === 'CONCURRENT_TAB_CONFLICT') {
                        session.draft.conflictRecord = delRes.existingRecord || null;
                        session.draft.autosavePausedByConflict = true;
                        session.draft.recoveryMode = 'concurrent-conflict';
                        setDraftStatus('warning', 'Không thể xóa bản nháp', delRes.error);
                        renderRecoveryBanner();
                        showBanner(
                            'warning',
                            delRes.error || 'Không thể xóa bản nháp vì một tab khác vừa cập nhật phiên bản mới hơn. Dữ liệu mới đã được giữ lại.'
                        );
                        return;
                    }
                    if (!delRes || !delRes.ok) {
                        var errMsg = (delRes && delRes.error) || 'Không thể xóa bản nháp cục bộ khỏi trình duyệt.';
                        setDraftStatus('error', 'Không thể xóa bản nháp', errMsg);
                        showBanner('error', errMsg);
                        return;
                    }
                    var remaining = (session.draft.pendingRecoveryList || []).filter(function (d) {
                        return d.draftKey !== targetKey;
                    });
                    if (targetKey === session.draft.draftKey) {
                        session.draft.savedRevision = 0;
                        session.draft.dirtySinceLastDraftSave = false;
                        session.draft.autosavePausedByConflict = false;
                    }
                    if (remaining.length > 0) {
                        session.draft.pendingRecoveryList = remaining;
                        session.draft.selectedRecoveryKey = remaining[0].draftKey;
                        renderRecoveryBanner();
                    } else {
                        hideRecoveryBanner();
                        setDraftStatus('idle', '');
                    }
                    showBanner('info', 'Đã xóa bản nháp cục bộ khỏi trình duyệt.');
                });
            });
        }
        if (draftForkBtn) {
            draftForkBtn.addEventListener('click', function () {
                if (!DraftStore || !session.studio) return;
                // Fork this tab's work into a separate local create draft so BOTH tabs' edits survive!
                var origVtt = session.originalRawVtt || 'WEBVTT\n\n';
                var baseLang = (session.subtitle && session.subtitle.languageCode)
                    || (session.newDraftMeta && session.newDraftMeta.languageCode)
                    || 'vi';
                var baseLabel = (session.subtitle && session.subtitle.displayLabel)
                    || (session.newDraftMeta && session.newDraftMeta.displayLabel)
                    || 'Phụ đề';
                var baseAccessMode = ((session.subtitle && session.subtitle.accessMode === 'PRIVATE')
                    || (session.newDraftMeta && session.newDraftMeta.accessMode === 'PRIVATE'))
                    ? 'PRIVATE'
                    : 'PUBLIC';
                var baseDisplayOrder = (session.subtitle && Number.isInteger(session.subtitle.displayOrder))
                    ? session.subtitle.displayOrder
                    : ((session.newDraftMeta && Number.isInteger(session.newDraftMeta.displayOrder))
                        ? session.newDraftMeta.displayOrder
                        : 0);
                clearDraftTimers();
                draftWriteQueued = false;
                session.draft.draftEpoch++;
                session.mode = 'create';
                session.subtitle = null;
                session.loadedMediaAssetId = null;
                session.newDraftMeta = {
                    filename: 'fork-' + baseLang + '.vtt',
                    languageCode: baseLang,
                    displayLabel: baseLabel + ' (bản sao)',
                    accessMode: baseAccessMode,
                    isDefault: false,
                    displayOrder: Math.max(0, Math.min(999, baseDisplayOrder))
                };
                session.originalRawVtt = origVtt;
                session.draft.localDraftId = DraftStore.generateLocalDraftId();
                session.draft.draftKey = computeDraftKeyForSession();
                session.draft.savedRevision = 0;
                session.draft.autosavePausedByConflict = false;
                session.draft.restoredFromStaleSource = false;
                hideRecoveryBanner();
                renderHeaderBadges();
                syncControlsFromState();
                showBanner('info', 'Đã tách công việc trên tab này thành bản nháp cục bộ độc lập để bảo toàn cả hai tab.');
                flushDraftAutosaveNow({ allowTakeover: true });
            });
        }
        if (draftTakeoverBtn) {
            draftTakeoverBtn.addEventListener('click', function () {
                session.draft.autosavePausedByConflict = false;
                hideRecoveryBanner();
                flushDraftAutosaveNow({ allowTakeover: true }).then(function (res) {
                    if (res && res.ok) {
                        showBanner('info', 'Tab này đã tiếp quản bản nháp cục bộ và tiếp tục tự động lưu.');
                    }
                });
            });
        }
        if (draftDismissBtn) {
            draftDismissBtn.addEventListener('click', function () {
                // Dismiss banner WITHOUT deleting any stored draft!
                hideRecoveryBanner({ keepConflictRecord: true });
                if (session.draft.autosavePausedByConflict) {
                    setDraftStatus('warning', 'Không thể lưu bản nháp', 'Tự động lưu đang tạm dừng do xung đột tab.');
                } else {
                    setDraftStatus('idle', '');
                }
            });
        }

        if (conflictReloadBtn) {
            conflictReloadBtn.addEventListener('click', function () {
                if (!session.subtitle || session.mode === 'create') return;
                var capturedSessionId = session.sessionId;
                var targetSubId = session.subtitle.id;
                clearDraftTimers();
                draftWriteQueued = false;
                session.draft.draftEpoch++;
                session.draft.savedRevision = 0;
                session.draft.restoredFromStaleSource = false;
                hideRecoveryBanner();
                var signal = createSessionFetchSignal();
                var opts = { credentials: 'same-origin', headers: { 'Accept': 'application/json' } };
                if (signal) opts.signal = signal;

                fetchFn(tracksApi, opts)
                    .then(function (r) {
                        if (!isCurrentSession(capturedSessionId)) return null;
                        return r.ok ? r.json() : null;
                    })
                    .then(function (snap) {
                        if (!isCurrentSession(capturedSessionId)) return;
                        if (snap && Array.isArray(snap.subtitles)) {
                            var fresh = snap.subtitles.find(function (s) { return s.id === targetSubId; });
                            if (fresh) {
                                session.subtitle = fresh;
                                session.loadedMediaAssetId = fresh.subtitleMediaAssetId;
                                session.draft.sourceUpdatedAt = fresh.updatedAt || null;
                            }
                        }
                        return loadSubtitleContentIntoSession(session.subtitle, capturedSessionId);
                    })
                    .catch(function (err) {
                        if (!isCurrentSession(capturedSessionId) || (err && err.name === 'AbortError')) return;
                        showBanner('error', 'Không thể tải lại phụ đề mới nhất từ máy chủ.');
                    });
            });
        }

        if (saveBtn) {
            saveBtn.addEventListener('click', function () {
                if (!session.studio || !session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs || session.saving) return;

                var flushRes = flushPendingEditorInputs();
                if (!flushRes.ok) {
                    showBanner('error', 'Vui lòng sửa hoặc hoàn tác dữ liệu không hợp lệ ở câu đang chọn trước khi lưu.');
                    return;
                }

                var serialized;
                try {
                    serialized = session.studio.serialize();
                } catch (err) {
                    showBanner('error', err.message || 'Kiểm tra bảo toàn phụ đề thất bại.');
                    return;
                }

                var isCreate = session.mode === 'create';
                if (!isCreate && !session.subtitle) return;

                if (isCreate) {
                    var lang = (newLangInput ? newLangInput.value : (session.newDraftMeta && session.newDraftMeta.languageCode) || '').trim();
                    var label = (newLabelInput ? newLabelInput.value : (session.newDraftMeta && session.newDraftMeta.displayLabel) || '').trim();
                    var accessMode = (newAccessSelect ? newAccessSelect.value : (session.newDraftMeta && session.newDraftMeta.accessMode) || 'PUBLIC');
                    var order = parseInt((newOrderInput ? newOrderInput.value : (session.newDraftMeta && session.newDraftMeta.displayOrder)) || '0', 10) || 0;
                    var isDefault = !!(newDefaultCheckbox ? newDefaultCheckbox.checked : (session.newDraftMeta && session.newDraftMeta.isDefault)) && accessMode !== 'PRIVATE';

                    if (!lang || !label) {
                        showBanner('error', 'Vui lòng nhập đầy đủ mã ngôn ngữ (vd: vi, en) và tên hiển thị trước khi lưu Bản nháp.');
                        return;
                    }
                    session.newDraftMeta = Object.assign({}, session.newDraftMeta, {
                        languageCode: lang,
                        displayLabel: label,
                        accessMode: accessMode,
                        displayOrder: order,
                        isDefault: isDefault
                    });
                } else if (session.subtitle.publicationStatus === 'PUBLISHED') {
                    var confirmed = win.confirm(
                        'Cập nhật phụ đề đang xuất bản?\n\n'
                        + 'Tệp WebVTT mới (' + serialized.cueCount + ' câu) sẽ thay thế bản đang phát cho người xem ngay sau khi lưu.'
                    );
                    if (!confirmed) return;
                }

                var capturedSessionId = session.sessionId;
                var capturedEditRevision = session.editRevision;
                var capturedDraftKey = session.draft.draftKey;
                var capturedDraftRevision = session.draft.savedRevision;
                clearDraftTimers();
                draftWriteQueued = false;
                session.saving = true;
                showConflictBox(false);
                showBanner('info', isCreate ? 'Đang tải lên và lưu phụ đề Bản nháp...' : 'Đang lưu và thay thế tệp phụ đề WebVTT...');
                syncControlsFromState();

                var formData = new FormData();
                var uploadUrl;
                if (isCreate) {
                    var fname = (session.newDraftMeta.filename || ('subtitle-' + session.newDraftMeta.languageCode + '.vtt'));
                    if (!fname.toLowerCase().endsWith('.vtt')) fname = fname + '.vtt';
                    formData.append('file', new Blob([serialized.vttText], { type: 'text/vtt;charset=utf-8' }), fname);
                    formData.append('languageCode', session.newDraftMeta.languageCode);
                    formData.append('displayLabel', session.newDraftMeta.displayLabel);
                    formData.append('accessMode', session.newDraftMeta.accessMode);
                    formData.append('isDefault', String(session.newDraftMeta.isDefault));
                    formData.append('displayOrder', String(session.newDraftMeta.displayOrder));
                    uploadUrl = tracksApi + '/subtitles/upload';
                } else {
                    var langCode = session.subtitle.languageCode || 'sub';
                    formData.append('file', new Blob([serialized.vttText], { type: 'text/vtt;charset=utf-8' }), 'subtitle-' + langCode + '.vtt');
                    if (session.loadedMediaAssetId) {
                        formData.append('expectedCurrentMediaAssetId', session.loadedMediaAssetId);
                    }
                    uploadUrl = tracksApi + '/subtitles/' + encodeURIComponent(session.subtitle.id) + '/replace';
                }

                var headers = getCsrfHeaders ? getCsrfHeaders() : {};
                headers['Accept'] = 'application/json';

                fetchFn(uploadUrl, {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: headers,
                    body: formData
                }).then(function (resp) {
                    return resp.json().catch(function () { return null; }).then(function (data) {
                        // R4: Never mutate a closed or reopened formatter session from a late save callback!
                        if (!isCurrentSession(capturedSessionId)) {
                            if (resp.ok) {
                                if (capturedDraftKey && capturedDraftRevision > 0 && capturedDraftKey !== session.draft.draftKey) {
                                    enqueueDraftDelete(capturedDraftKey, { maxRevision: capturedDraftRevision });
                                }
                                onSaved(data, { created: isCreate, staleSession: true });
                            }
                            return;
                        }
                        if (resp.status === 409) {
                            if (!isCreate) showConflictBox(true);
                            showBanner(
                                'error',
                                (data && data.message)
                                || (isCreate
                                    ? 'Ngôn ngữ phụ đề này đã tồn tại trên tập phim. Bạn có thể đổi mã ngôn ngữ hoặc xuất .vtt.'
                                    : 'Phụ đề đã được cập nhật từ phiên làm việc khác. Thay đổi của bạn vẫn được giữ nguyên tại đây — hãy xuất .vtt sao lưu hoặc tải lại bản mới nhất.')
                            );
                            // Retain local draft on 409 conflict!
                            if (session.draft.dirtySinceLastDraftSave) {
                                scheduleDraftAutosave();
                            }
                            return;
                        }
                        if (!resp.ok) {
                            showBanner('error', (data && data.message) || ('Lưu phụ đề thất bại (HTTP ' + resp.status + ').'));
                            // Retain local draft on server error!
                            if (session.draft.dirtySinceLastDraftSave) {
                                scheduleDraftAutosave();
                            }
                            return;
                        }

                        var hasNewerInFlightEdits = (session.editRevision !== capturedEditRevision)
                            || session.pendingTextDirty
                            || session.pendingTimingDirty;

                        if (data && data.id) {
                            session.subtitle = data;
                            session.loadedMediaAssetId = data.subtitleMediaAssetId || null;
                            session.draft.sourceUpdatedAt = data.updatedAt || null;
                            session.mode = 'format';
                            session.newDraftMeta = null;
                        }
                        session.originalRawVtt = serialized.vttText;
                        if (DraftStore) {
                            session.draft.sourceContentHash = DraftStore.computeContentFingerprint(serialized.vttText);
                        }
                        session.draft.restoredFromStaleSource = false;

                        if (!hasNewerInFlightEdits && session.studio) {
                            // Confirmed server Save with zero newer edits: clean up exact saved local draft revision only!
                            session.studio.markSaved();
                            syncFromStudio();
                            clearDraftTimers();
                            draftWriteQueued = false;
                            session.draft.draftEpoch++;
                            var newTrackKey = computeDraftKeyForSession();
                            var revAtCleanup = Math.max(capturedDraftRevision, session.draft.savedRevision);
                            if (capturedDraftKey) {
                                // Run delete on draftOpChain so any in-flight write settles first and cannot resurrect the draft!
                                var cleanupOp = draftOpChain.then(function () {
                                    var finalMaxRev = Math.max(revAtCleanup, session.draft.savedRevision);
                                    return draftStore
                                        ? draftStore.deleteDraft(capturedDraftKey, { maxRevision: finalMaxRev })
                                        : { ok: true, deleted: false };
                                }).then(function (delRes) {
                                    if (delRes && delRes.ok && delRes.deleted) {
                                        if (tabSyncChannel) {
                                            tabSyncChannel.postMessage({
                                                type: 'DRAFT_DELETED',
                                                draftKey: capturedDraftKey,
                                                tabId: session.draft.tabId
                                            });
                                        }
                                        onLocalDraftsChanged();
                                    }
                                }).catch(function () {});
                                draftOpChain = cleanupOp.then(function () {}, function () {});
                            }
                            session.draft.localDraftId = null;
                            session.draft.draftKey = newTrackKey;
                            session.draft.savedRevision = 0;
                            session.draft.dirtySinceLastDraftSave = false;
                            session.draft.autosavePausedByConflict = false;
                            hideRecoveryBanner();
                            setDraftStatus('idle', '');
                        } else {
                            // Newer edits occurred while server Save was in flight: preserve newer edits!
                            if (isCreate && data && data.id) {
                                // Clean up ONLY the old create draft revision, then migrate newer edits to the new real track key
                                if (capturedDraftKey && capturedDraftRevision > 0) {
                                    enqueueDraftDelete(capturedDraftKey, { maxRevision: capturedDraftRevision });
                                }
                                session.draft.localDraftId = null;
                                session.draft.draftKey = computeDraftKeyForSession();
                                session.draft.savedRevision = 0;
                            }
                            scheduleDraftAutosave();
                        }

                        if (titleHeading && session.subtitle) {
                            titleHeading.textContent = 'Biên tập & Định dạng phụ đề: ' + (session.subtitle.displayLabel || session.subtitle.languageCode || 'WebVTT');
                        }
                        renderHeaderBadges();
                        showBanner(
                            'success',
                            isCreate
                                ? 'Đã lưu phụ đề mới (' + serialized.cueCount + ' câu) ở trạng thái Bản nháp. Bạn có thể nhấn "Xuất bản" trong danh sách phụ đề khi sẵn sàng.'
                                : 'Đã lưu và thay thế tệp phụ đề thành công (' + serialized.cueCount + ' câu).'
                        );
                        onSaved(data, { created: isCreate });
                    });
                }).catch(function () {
                    if (!isCurrentSession(capturedSessionId)) return;
                    showBanner('error', 'Lỗi mạng khi lưu phụ đề. Bản chỉnh sửa vẫn được giữ nguyên — bạn có thể thử lưu lại hoặc xuất .vtt.');
                    if (session.draft.dirtySinceLastDraftSave) {
                        scheduleDraftAutosave();
                    }
                }).finally(function () {
                    if (!isCurrentSession(capturedSessionId)) return;
                    session.saving = false;
                    syncControlsFromState();
                });
            });
        }

        function listDiscoverableCreateDrafts() {
            if (!hasAuthenticatedDraftScope()) return Promise.resolve([]);
            return draftStore.listEntryDrafts(scopeAccountId, scopeTitleId, scopeEntryId).then(function (res) {
                if (!res || !res.ok) return [];
                return (res.drafts || []).filter(function (d) { return d.mode === 'create'; });
            }).catch(function () {
                return [];
            });
        }

        function destroy() {
            requestClose(true);
            clearDraftTimers();
            closeTabSyncChannel();
            if (doc && typeof doc.removeEventListener === 'function') {
                try { doc.removeEventListener('visibilitychange', onVisibilityChange); } catch (_) {}
            }
            if (win && typeof win.removeEventListener === 'function') {
                try { win.removeEventListener('pagehide', onPageHide); } catch (_) {}
            }
            if (ownsDraftStore && draftStore && typeof draftStore.close === 'function') {
                draftStore.close();
            }
        }

        return {
            openForSubtitle: openForSubtitle,
            openForNewSubtitle: openForNewSubtitle,
            handleLocalImportFile: handleLocalImportFile,
            handleBackupImportFile: handleBackupImportFile,
            handleBackupImportText: handleBackupImportText,
            handleBackupExport: handleBackupExport,
            flushDraftAutosaveNow: flushDraftAutosaveNow,
            listDiscoverableCreateDrafts: listDiscoverableCreateDrafts,
            waitForDraftQueue: function () { return draftOpChain; },
            close: function () { requestClose(true); },
            destroy: destroy,
            getSession: function () { return session; }
        };
    }

    return {
        HLS_VENDOR_SCRIPT_URL: HLS_VENDOR_SCRIPT_URL,
        ensureHlsJsLoaded: ensureHlsJsLoaded,
        AdminVideoPreviewController: AdminVideoPreviewController,
        initSubtitleFormatterModal: initSubtitleFormatterModal
    };
}));
