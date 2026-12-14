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
            require('./screen-webvtt-draft-store.js'),
            require('./screen-webvtt-preset-store.js'),
            (function () {
                try { return require('./screen-subtitle-layer-renderer.js'); } catch (_) { return null; }
            })()
        );
    } else {
        root.ScreenAdminSubtitleFormatter = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenVideoSubtitleStage,
            root.ScreenWebVttEditingCore,
            root.ScreenWebVttDraftStore,
            root.ScreenWebVttPresetStore,
            root.ScreenSubtitleLayerRenderer || null
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (Core, StageApi, EditingCore, DraftStore, PresetStore, LayerRenderer) {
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
        this.onGeometryChange = typeof options.onGeometryChange === 'function' ? options.onGeometryChange : null;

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
                doc: this.doc,
                onGeometryChange: this.onGeometryChange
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
            if (typeof self.onGeometryChange === 'function') {
                self.onGeometryChange(self.getVideoContentGeometry(), { reason: 'fullscreenchange' });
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
                    if (typeof self.onGeometryChange === 'function') {
                        self.onGeometryChange(self.getVideoContentGeometry(), { reason: 'pipchange' });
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

    AdminVideoPreviewController.prototype.getVideoContentGeometry = function () {
        if (this.stageController && typeof this.stageController.getGeometry === 'function') {
            return this.stageController.getGeometry();
        }
        return null;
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
        var LayerRendererApi = config.LayerRenderer !== undefined ? config.LayerRenderer : LayerRenderer;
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
        var resolvedIndexedDb = hasExplicitWin
            ? (win.indexedDB || null)
            : ((win && win.indexedDB) || (typeof indexedDB !== 'undefined' ? indexedDB : null));
        var draftStore = config.draftStore
            || (DraftStore && typeof DraftStore.createDraftStore === 'function'
                ? DraftStore.createDraftStore({
                    indexedDB: resolvedIndexedDb,
                    BroadcastChannel: hasExplicitWin
                        ? (win.BroadcastChannel || null)
                        : ((win && win.BroadcastChannel) || (typeof BroadcastChannel !== 'undefined' ? BroadcastChannel : null))
                })
                : null);
        var ownsPresetStore = !config.presetStore;
        var presetStore = config.presetStore
            || (PresetStore && typeof PresetStore.createPresetStore === 'function'
                ? PresetStore.createPresetStore({
                    indexedDB: resolvedIndexedDb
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
        var subtitleLayerStageEl = doc.getElementById('vttFmtSubtitleLayerStage');
        var previewStatusEl = doc.getElementById('vttFmtPreviewStatus');
        var seekBackBtn = doc.getElementById('vttFmtSeekBackBtn');
        var seekFwdBtn = doc.getElementById('vttFmtSeekFwdBtn');
        var seekActiveCueBtn = doc.getElementById('vttFmtSeekSelectedCueBtn');
        var visualPosToggleBtn = doc.getElementById('vttFmtVisualPosToggle');
        var visualPosBarEl = doc.getElementById('vttFmtVisualPosBar');
        var visualPosTargetEl = doc.getElementById('vttFmtVisualPosTarget');
        var visualPosReadoutEl = doc.getElementById('vttFmtVisualPosReadout');
        var posSnapToggle = doc.getElementById('vttFmtPosSnapToggle');
        var visualPosSeekCueBtn = doc.getElementById('vttFmtVisualPosSeekCueBtn');
        var visualPosCycleLayerBtn = doc.getElementById('vttFmtVisualPosCycleLayerBtn');
        var visualPosWarnEl = doc.getElementById('vttFmtVisualPosWarn');
        var posOverlayEl = doc.getElementById('vttFmtPositionOverlay');
        var posFrameEl = doc.getElementById('vttFmtPosFrame');
        var posGuidesEl = doc.getElementById('vttFmtPosGuides');
        var posPeerLayerEl = doc.getElementById('vttFmtPosPeerLayer');
        var posHandleEl = doc.getElementById('vttFmtPosHandle');
        var posHandleTagEl = doc.getElementById('vttFmtPosHandleTag');
        var posHandleDotEl = doc.getElementById('vttFmtPosHandleDot');
        var cueCountLabel = doc.getElementById('vttFmtCueCount');
        var overlapSummaryBadge = doc.getElementById('vttFmtOverlapSummaryBadge');
        var addCueBeforeBtn = doc.getElementById('vttFmtAddCueBeforeBtn');
        var addCueAfterBtn = doc.getElementById('vttFmtAddCueAfterBtn');
        var addCueAtPlayheadBtn = doc.getElementById('vttFmtAddCueAtPlayheadBtn');
        var deleteCueBtn = doc.getElementById('vttFmtDeleteCueBtn');
        var followPlaybackToggle = doc.getElementById('vttFmtFollowPlaybackToggle');
        var followStatusBadge = doc.getElementById('vttFmtFollowStatusBadge');
        var resumeFollowBtn = doc.getElementById('vttFmtResumeFollowBtn');
        var selectionCountBadge = doc.getElementById('vttFmtSelectionCountBadge');
        var selectAllCuesBtn = doc.getElementById('vttFmtSelectAllCuesBtn');
        var clearSelectionBtn = doc.getElementById('vttFmtClearSelectionBtn');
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
        var scopeBatchRadio = doc.getElementById('vttFmtScopeBatch');
        var scopeBatchLabel = doc.getElementById('vttFmtScopeBatchLabel');
        var batchSummaryBar = doc.getElementById('vttFmtBatchSummaryBar');
        var batchSummaryText = doc.getElementById('vttFmtBatchSummaryText');
        var batchResetFormattingBtn = doc.getElementById('vttFmtBatchResetFormattingBtn');
        var presetButtonsWrap = doc.getElementById('vttFmtPresets');
        var userPresetsGroup = doc.getElementById('vttFmtUserPresetsGroup');
        var presetExportBtn = doc.getElementById('vttFmtPresetExportBtn');
        var presetImportBtn = doc.getElementById('vttFmtPresetImportBtn');
        var presetImportInput = doc.getElementById('vttFmtPresetImportInput');
        var userPresetNameInput = doc.getElementById('vttFmtUserPresetNameInput');
        var userPresetCaptureSource = doc.getElementById('vttFmtUserPresetCaptureSource');
        var saveNewPresetBtn = doc.getElementById('vttFmtSaveNewPresetBtn');
        var updatePresetBtn = doc.getElementById('vttFmtUpdatePresetBtn');
        var cancelEditPresetBtn = doc.getElementById('vttFmtCancelEditPresetBtn');
        var userPresetStatusEl = doc.getElementById('vttFmtUserPresetStatus');
        var userPresetListEl = doc.getElementById('vttFmtUserPresetList');
        var fontSelect = doc.getElementById('vttFmtFontFamily');
        var fontPreviewEl = doc.getElementById('vttFmtFontPreview');
        var fontPreviewTextEl = doc.getElementById('vttFmtFontPreviewText');
        var lineHeightRange = doc.getElementById('vttFmtLineHeight');
        var lineHeightValue = doc.getElementById('vttFmtLineHeightValue');
        var lineHeightResetBtn = doc.getElementById('vttFmtLineHeightResetBtn');
        var sizeRange = doc.getElementById('vttFmtFontSize');
        var sizeValue = doc.getElementById('vttFmtFontSizeValue');
        var boldCheckbox = doc.getElementById('vttFmtBold');
        var italicCheckbox = doc.getElementById('vttFmtItalic');
        var underlineCheckbox = doc.getElementById('vttFmtUnderline');
        var authorLockCheckbox = doc.getElementById('vttFmtAuthorLock');
        var authorLockMixedTag = doc.getElementById('vttFmtAuthorLockMixedTag');
        var colorInput = doc.getElementById('vttFmtColor');
        var colorMixedTag = doc.getElementById('vttFmtColorMixedTag');
        var bgColorInput = doc.getElementById('vttFmtBgColor');
        var bgColorMixedTag = doc.getElementById('vttFmtBgColorMixedTag');
        var bgOpacityRange = doc.getElementById('vttFmtBgOpacity');
        var bgOpacityValue = doc.getElementById('vttFmtBgOpacityValue');
        var shadowSelect = doc.getElementById('vttFmtShadowMode');
        var effectModeSelect = doc.getElementById('vttFmtEffectMode');
        var effectResetBtn = doc.getElementById('vttFmtEffectResetBtn');
        var fadeInField = doc.getElementById('vttFmtFadeInField');
        var fadeInRange = doc.getElementById('vttFmtFadeIn');
        var fadeInNumInput = doc.getElementById('vttFmtFadeInNum');
        var fadeInValue = doc.getElementById('vttFmtFadeInValue');
        var fadeOutField = doc.getElementById('vttFmtFadeOutField');
        var fadeOutRange = doc.getElementById('vttFmtFadeOut');
        var fadeOutNumInput = doc.getElementById('vttFmtFadeOutNum');
        var fadeOutValue = doc.getElementById('vttFmtFadeOutValue');
        var effectHintEl = doc.getElementById('vttFmtEffectHint');
        var effectErrorEl = doc.getElementById('vttFmtEffectError');
        var placementPresetSelect = doc.getElementById('vttFmtPlacementPreset');
        var lineRange = doc.getElementById('vttFmtLine');
        var lineNumInput = doc.getElementById('vttFmtLineNum');
        var lineValue = doc.getElementById('vttFmtLineValue');
        var lineAlignSelect = doc.getElementById('vttFmtLineAlign');
        var positionRange = doc.getElementById('vttFmtPosition');
        var positionNumInput = doc.getElementById('vttFmtPositionNum');
        var positionValue = doc.getElementById('vttFmtPositionValue');
        var positionAlignSelect = doc.getElementById('vttFmtPositionAlign');
        var widthRange = doc.getElementById('vttFmtWidth');
        var widthNumInput = doc.getElementById('vttFmtWidthNum');
        var widthValue = doc.getElementById('vttFmtWidthValue');
        var alignSelect = doc.getElementById('vttFmtAlign');
        var quickAnchorsEl = doc.getElementById('vttFmtQuickAnchors');
        var placementErrorEl = doc.getElementById('vttFmtPlacementError');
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
            layerRenderer: null,
            layerMode: 'native-fallback', // 'independent' | 'native-fallback'
            layerEligibility: null,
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
            },
            playbackFollow: {
                enabled: true,
                suspended: false,
                suspendReason: '',
                activeCueKeys: [],
                lastScrolledCueKey: null,
                programmaticScrollUntil: 0,
                programmaticScrollTarget: null,
                autoScrollCount: 0
            },
            visualPositioning: {
                enabled: false,
                snapGuides: false,
                dragging: false,
                dragCueKey: null,
                dragPointerId: null,
                startX: null,
                startY: null,
                draftX: null,
                draftY: null,
                anchorOffsetX: 0,
                anchorOffsetY: 0,
                hasMoved: false,
                geometryValid: false,
                lastGeometry: null,
                handleMetrics: null,
                handleBoundsSource: 'measured-fallback',
                renderedBounds: null,
                overlappingActiveCueKeys: [],
                measureComputeCount: 0,
                committedDragCount: 0,
                pointerMoveCount: 0
            },
            presets: {
                items: [],
                editingPresetId: null,
                loadedAccountId: null,
                lastError: ''
            }
        };

        var draftDebounceTimer = null;
        var draftMaxWaitTimer = null;
        var draftOpChain = Promise.resolve();
        var draftWriteQueued = false;
        var handleMeasureCache = Object.create(null);
        var handleMeasureCacheKeys = [];
        var measureCanvasCtx = undefined;
        var MAX_HANDLE_MEASURE_CACHE = 64;
        var fontLoadEpoch = 0;
        var requestedArtisticFonts = Object.create(null);
        var tabSyncChannel = null;

        function invalidateHandleMeasureCache() {
            handleMeasureCache = Object.create(null);
            handleMeasureCacheKeys = [];
        }

        function ensureArtisticFontLoaded(fontFamilyId, styleHint) {
            if (!fontFamilyId || !Core || typeof Core.getFontStackById !== 'function') return;
            var stack = Core.getFontStackById(fontFamilyId);
            if (!stack || !stack.artistic || !stack.fontFaceFamily) return;
            if (!doc || !doc.fonts || typeof doc.fonts.load !== 'function') return;
            var weight = (styleHint && styleHint.bold) ? '700' : '400';
            var italic = (styleHint && styleHint.italic) ? 'italic ' : '';
            var spec = italic + weight + ' 24px "' + stack.fontFaceFamily + '"';
            if (requestedArtisticFonts[spec]) return;
            requestedArtisticFonts[spec] = true;
            try {
                var p = doc.fonts.load(spec, 'Trần Bình An Đđ');
                if (p && typeof p.then === 'function') {
                    p.then(function () {
                        fontLoadEpoch++;
                        invalidateHandleMeasureCache();
                        if (session.open && !session.visualPositioning.dragging) {
                            syncVisualPositionOverlay();
                        }
                    }).catch(function () {});
                }
            } catch (_) {}
        }

        function onDocumentFontsLoadingDone() {
            fontLoadEpoch++;
            invalidateHandleMeasureCache();
            if (session.open && !session.visualPositioning.dragging) {
                if (session.layerMode === 'independent' && session.layerRenderer) {
                    session.layerRenderer.setGeometry(resolveLiveVideoContentGeometry());
                }
                syncVisualPositionOverlay();
            }
        }

        if (doc && doc.fonts && typeof doc.fonts.addEventListener === 'function') {
            doc.fonts.addEventListener('loadingdone', onDocumentFontsLoadingDone);
        }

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
            setEffectError('');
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
            cancelVisualDrag({ skipOverlaySync: true });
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
                if (session.visualPositioning && session.visualPositioning.dragging) {
                    cancelVisualDrag({ skipOverlaySync: true });
                }
                return null;
            }
            var st = session.studio.getState();
            session.parsedDoc = session.studio.getIntendedDoc();
            session.formattingState = st.formattingState;
            session.selectedCueKey = st.selectedCueKey;
            session.selectedCueIndex = st.selectedCueIndex;
            session.scope = st.scope;
            session.dirty = st.dirty;
            if (session.visualPositioning && session.visualPositioning.dragging && !isActiveDragTargetValid(st)) {
                cancelVisualDrag({ skipOverlaySync: true });
            }
            return st;
        }

        function buildLayerFallbackNotice(eligibility) {
            if (!eligibility || eligibility.eligible || !Array.isArray(eligibility.reasons) || eligibility.reasons.length === 0) {
                return '';
            }
            var parts = [];
            if (eligibility.reasons.indexOf('FOREIGN_STYLE_BLOCK') >= 0) {
                parts.push('khối STYLE tùy chỉnh bên ngoài');
            }
            if (eligibility.reasons.indexOf('UNSUPPORTED_SNAP_TO_LINES') >= 0) {
                parts.push('định vị line theo dòng (snap-to-lines)');
            }
            if (eligibility.reasons.indexOf('UNSUPPORTED_VERTICAL_OR_REGION') >= 0) {
                parts.push('REGION hoặc chữ dọc WebVTT');
            }
            if (parts.length === 0) {
                return '';
            }
            return 'Tệp phụ đề chứa ' + parts.join(', ')
                + '; bản xem trước đang dùng chế độ trình phát WebVTT gốc để giữ nguyên nội dung và tương thích.';
        }

        function evaluateAndApplyLayerMode() {
            if (session.layerRenderer && session.sourceDoc
                && LayerRendererApi && typeof LayerRendererApi.evaluateTrackLayerEligibility === 'function') {
                var elig = LayerRendererApi.evaluateTrackLayerEligibility(session.sourceDoc, { policy: 'studio' });
                session.layerEligibility = elig;
                session.layerMode = elig.eligible ? 'independent' : 'native-fallback';
            } else {
                session.layerEligibility = null;
                session.layerMode = 'native-fallback';
            }
            if (session.layerRenderer) {
                if (session.layerMode !== 'independent') {
                    session.layerRenderer.clear();
                }
                session.layerRenderer.setVisible(session.layerMode === 'independent');
            }
            return session.layerMode;
        }

        function syncLayerRendererDocument() {
            if (!session.layerRenderer) return false;
            if (session.layerMode !== 'independent' || !session.studio) {
                session.layerRenderer.setVisible(false);
                return false;
            }
            // Disable duplicate native <track> subtitle presentation in independent-layer mode
            if (session.previewController && typeof session.previewController.clearSubtitleTrack === 'function') {
                session.previewController.clearSubtitleTrack();
            }
            session.layerRenderer.setVisible(true);
            session.layerRenderer.setGeometry(resolveLiveVideoContentGeometry());
            session.layerRenderer.setStudioSource(session.studio);
            return true;
        }

        function attachStudioFromParsed(rawVtt, parsed, startDirty) {
            cancelVisualDrag({ skipOverlaySync: true });
            session.originalRawVtt = rawVtt;
            session.sourceDoc = parsed;
            session.studio = EditingCore.createStudioDocumentController(parsed, { startDirty: !!startDirty });
            session.cueListWindowStart = 0;
            clearDraftFlags();
            syncFromStudio();
            evaluateAndApplyLayerMode();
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
            cancelVisualDrag({ skipOverlaySync: true });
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
            cancelVisualDrag({ skipOverlaySync: true });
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
                    var res;
                    if (session.scope === 'batch') {
                        var stBatch = session.studio.getState();
                        res = session.studio.batchApplyStylePreset(stBatch.selectedCueKeys, {
                            style: preset.style,
                            placement: preset.placement
                        });
                    } else if (session.scope === 'cue' && session.selectedCueKey) {
                        res = session.studio.batchApplyStylePreset([session.selectedCueKey], {
                            style: preset.style,
                            placement: preset.placement
                        });
                    } else {
                        var flushRes = flushPendingEditorInputs();
                        if (!flushRes.ok) return;
                        res = session.studio.applyPreset(preset.id);
                    }
                    if (!res || !res.ok) {
                        if (res && res.error) showBanner('error', res.error);
                        return;
                    }
                    if (res.changed === false) return;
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
            var st = session.studio ? session.studio.getState() : null;
            var fs = st ? st.formattingState : session.formattingState;
            var cueKey = st ? st.selectedCueKey : session.selectedCueKey;
            var scope = session.scope || (st ? st.scope : 'track');
            if (scope === 'cue' && cueKey && session.studio && typeof session.studio.getEffectiveCueStyle === 'function') {
                return session.studio.getEffectiveCueStyle(cueKey);
            }
            var def = Core.createDefaultStyle();
            var base = Object.assign({}, def, (fs && fs.trackStyle) ? fs.trackStyle : {});
            if (scope === 'cue' && cueKey && fs && fs.cueOverridesByKey) {
                var ov = fs.cueOverridesByKey[cueKey];
                if (ov && ov.style) {
                    return Object.assign({}, base, ov.style);
                }
            }
            base.lineHeight = base.lineHeight !== undefined ? base.lineHeight : null;
            base.authorLock = Boolean(base.authorLock);
            return base;
        }

        function getEditablePlacementTarget() {
            var st = session.studio ? session.studio.getState() : null;
            var fs = st ? st.formattingState : session.formattingState;
            var cueKey = st ? st.selectedCueKey : session.selectedCueKey;
            var scope = session.scope || (st ? st.scope : 'track');
            if (scope === 'cue' && cueKey && session.studio && typeof session.studio.getEffectiveCuePlacement === 'function') {
                return session.studio.getEffectiveCuePlacement(cueKey);
            }
            var base = (fs && fs.trackPlacement) ? fs.trackPlacement : Core.createDefaultPlacement();
            if (scope === 'cue' && cueKey && fs && fs.cueOverridesByKey) {
                var ov = fs.cueOverridesByKey[cueKey];
                if (ov && ov.placement) {
                    return Object.assign({}, base, ov.placement);
                }
            }
            return base;
        }

        function getEditableEffectTarget() {
            var st = session.studio ? session.studio.getState() : null;
            var fs = st ? st.formattingState : session.formattingState;
            var cueKey = st ? st.selectedCueKey : session.selectedCueKey;
            var scope = session.scope || (st ? st.scope : 'track');
            if (scope === 'cue' && cueKey && session.studio && typeof session.studio.getEffectiveCueEffect === 'function') {
                return session.studio.getEffectiveCueEffect(cueKey);
            }
            if (Core && typeof Core.resolveEffectiveCueEffect === 'function') {
                return Core.resolveEffectiveCueEffect(fs, null, -1);
            }
            return { fadeInMs: 0, fadeOutMs: 0, mode: 'none', hasOverride: false };
        }

        function setEffectError(msg) {
            if (!effectErrorEl) return;
            if (!msg) {
                effectErrorEl.style.display = 'none';
                effectErrorEl.textContent = '';
            } else {
                effectErrorEl.style.display = 'block';
                effectErrorEl.textContent = msg;
            }
        }

        function mutateEffectFields(partialEffect, transient, gestureKey) {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return { ok: false };
            var res;
            if (session.scope === 'batch') {
                var stBatch = session.studio.getState();
                if (!stBatch.selectedCueKeys || stBatch.selectedCueKeys.length === 0) return { ok: false };
                res = session.studio.batchUpdateEffectFields(stBatch.selectedCueKeys, partialEffect, {
                    transient: !!transient,
                    gestureKey: gestureKey || ('batch-effect:' + Object.keys(partialEffect || {}).join(','))
                });
            } else {
                res = session.studio.updateEffectFields(session.scope, session.selectedCueKey, partialEffect, {
                    transient: !!transient,
                    gestureKey: gestureKey || ('effect:' + session.scope + ':' + (session.selectedCueKey || 'track'))
                });
            }
            if (!res || !res.ok) {
                if (res && res.error) setEffectError(res.error);
                return res || { ok: false };
            }
            setEffectError('');
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            } else {
                syncControlsFromState();
            }
            return res;
        }

        function handleResetEffectOverride() {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs || session.saving || session.mode === 'preview') return { ok: false };
            var st = session.studio.getState();
            var target = session.scope === 'batch' ? st.selectedCueKeys : st.selectedCueKey;
            var res = session.studio.resetEffectOverride(session.scope, target);
            if (!res || !res.ok) {
                if (res && res.error) setEffectError(res.error);
                return res || { ok: false };
            }
            setEffectError('');
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
            return res;
        }

        function handleFontFamilySelection(fontFamilyId) {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
            var res;
            if (session.scope === 'batch') {
                var stBatch = session.studio.getState();
                if (!stBatch.selectedCueKeys || stBatch.selectedCueKeys.length === 0) return;
                res = session.studio.selectFontFamily('batch', stBatch.selectedCueKeys, fontFamilyId, { autoLockArtistic: true });
            } else {
                res = session.studio.selectFontFamily(session.scope, session.selectedCueKey, fontFamilyId, { autoLockArtistic: true });
            }
            if (!res || !res.ok) return;
            ensureArtisticFontLoaded(fontFamilyId, getEditableStyleTarget());
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
        }

        function syncFontPreviewUi(styleObj, isMixedFont) {
            if (!fontPreviewEl) return;
            if (isMixedFont) {
                fontPreviewEl.style.fontFamily = Core.FONT_STACKS[0].css;
                fontPreviewEl.style.fontWeight = '400';
                fontPreviewEl.style.fontStyle = 'normal';
                fontPreviewEl.style.lineHeight = '1.32';
                if (fontPreviewTextEl) {
                    fontPreviewTextEl.textContent = 'Nhiều phông chữ trong vùng chọn — chọn một phông để áp dụng hàng loạt';
                }
                return;
            }
            var s = styleObj || Core.createDefaultStyle();
            var stack = (typeof Core.getFontStackById === 'function')
                ? Core.getFontStackById(s.fontFamilyId)
                : Core.FONT_STACKS[0];
            fontPreviewEl.style.fontFamily = stack ? stack.css : Core.FONT_STACKS[0].css;
            fontPreviewEl.style.fontWeight = s.bold ? '700' : '400';
            fontPreviewEl.style.fontStyle = s.italic ? 'italic' : 'normal';
            fontPreviewEl.style.lineHeight = (s.lineHeight != null && Number.isFinite(s.lineHeight))
                ? String(s.lineHeight)
                : '1.32';
            if (fontPreviewTextEl) {
                fontPreviewTextEl.textContent = 'Trần Bình An · Thiếu niên tiểu trấn · Kiếm khí dài ba vạn dặm';
            }
            if (stack && stack.artistic) {
                ensureArtisticFontLoaded(stack.id, s);
            }
        }

        function mutateStyleField(field, value, transient) {
            if (!session.studio || session.sourceDoc.hasUnsupportedConstructs) return;
            var res;
            if (session.scope === 'batch') {
                var stBatch = session.studio.getState();
                if (!stBatch.selectedCueKeys || stBatch.selectedCueKeys.length === 0) return;
                var partial = {};
                partial[field] = value;
                res = session.studio.batchUpdateStyleFields(stBatch.selectedCueKeys, partial, {
                    transient: !!transient,
                    gestureKey: 'batch-style:' + field
                });
            } else {
                res = session.studio.updateStyleField(session.scope, session.selectedCueKey, field, value, { transient: !!transient });
            }
            if (!res || !res.ok) return;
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
            var res;
            if (session.scope === 'batch') {
                var stBatch = session.studio.getState();
                if (!stBatch.selectedCueKeys || stBatch.selectedCueKeys.length === 0) return;
                res = session.studio.batchUpdatePlacement(stBatch.selectedCueKeys, mutator, {
                    transient: !!transient,
                    gestureKey: gestureKey ? ('batch:' + gestureKey) : 'batch-placement'
                });
            } else {
                res = session.studio.updatePlacement(session.scope, session.selectedCueKey, mutator, {
                    transient: !!transient,
                    gestureKey: gestureKey
                });
            }
            if (!res || !res.ok) return;
            if (res.changed) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
        }

        function syncSelectWithMixed(selectEl, isMixed, value, fallbackValue) {
            if (!selectEl) return;
            var existingMixedOpt = null;
            var opts = selectEl.children || [];
            for (var i = 0; i < opts.length; i++) {
                if (opts[i] && opts[i].value === '__mixed__') {
                    existingMixedOpt = opts[i];
                    break;
                }
            }
            if (isMixed) {
                if (!existingMixedOpt) {
                    existingMixedOpt = doc.createElement('option');
                    existingMixedOpt.value = '__mixed__';
                    existingMixedOpt.disabled = true;
                    existingMixedOpt.textContent = 'Nhiều giá trị';
                    if (typeof selectEl.insertBefore === 'function' && selectEl.children && selectEl.children.length > 0) {
                        selectEl.insertBefore(existingMixedOpt, selectEl.children[0]);
                    } else {
                        selectEl.appendChild(existingMixedOpt);
                    }
                }
                selectEl.value = '__mixed__';
            } else {
                if (existingMixedOpt && existingMixedOpt.parentNode === selectEl && typeof selectEl.removeChild === 'function') {
                    selectEl.removeChild(existingMixedOpt);
                }
                selectEl.value = (value !== undefined && value !== null) ? String(value) : String(fallbackValue || '');
            }
        }

        function syncCheckboxWithMixed(checkboxEl, isMixed, value) {
            if (!checkboxEl) return;
            if (isMixed) {
                checkboxEl.indeterminate = true;
                checkboxEl.checked = false;
                checkboxEl.title = 'Nhiều giá trị';
            } else {
                checkboxEl.indeterminate = false;
                checkboxEl.checked = !!value;
                checkboxEl.title = '';
            }
        }

        function syncFollowPlaybackUi() {
            var pf = session.playbackFollow;
            if (followPlaybackToggle) {
                followPlaybackToggle.checked = !!pf.enabled;
            }
            if (resumeFollowBtn) {
                resumeFollowBtn.style.display = (pf.enabled && pf.suspended) ? 'inline-flex' : 'none';
            }
            if (followStatusBadge) {
                if (pf.enabled && pf.suspended) {
                    followStatusBadge.style.display = 'inline-flex';
                    followStatusBadge.className = 'hls-badge hls-badge-warning';
                    followStatusBadge.textContent = pf.suspendReason === 'editing'
                        ? 'Tạm dừng cuộn khi đang sửa'
                        : (pf.suspendReason === 'selection' ? 'Tạm dừng cuộn khi đang chọn' : 'Tạm dừng cuộn tự động');
                } else {
                    followStatusBadge.style.display = 'none';
                    followStatusBadge.textContent = '';
                }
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
            var batchKeys = studioState && Array.isArray(studioState.selectedCueKeys) ? studioState.selectedCueKeys : [];
            var batchCount = batchKeys.length;
            var isBatchScope = (session.scope === 'batch' && batchCount > 0);
            var batchSummary = isBatchScope && session.studio && typeof session.studio.computeSelectionFormattingSummary === 'function'
                ? session.studio.computeSelectionFormattingSummary(batchKeys)
                : null;
            var style = getEditableStyleTarget();
            var placement = getEditablePlacementTarget();
            var effect = getEditableEffectTarget();

            syncFollowPlaybackUi();

            if (selectionCountBadge) {
                selectionCountBadge.textContent = 'Đã chọn ' + batchCount + ' câu';
                selectionCountBadge.className = 'hls-badge ' + (batchCount > 0 ? 'hls-badge-info' : 'hls-badge-neutral');
            }
            if (selectAllCuesBtn) {
                selectAllCuesBtn.disabled = blocked || isPreview || !hasCues;
            }
            if (clearSelectionBtn) {
                clearSelectionBtn.disabled = blocked || isPreview || batchCount === 0;
            }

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

            if (scopeTrackRadio) scopeTrackRadio.checked = (session.scope !== 'cue' && !isBatchScope);
            if (scopeCueRadio) {
                scopeCueRadio.checked = (session.scope === 'cue');
                scopeCueRadio.disabled = !hasCues || blocked;
            }
            if (scopeCueLabel) {
                scopeCueLabel.textContent = hasCues && selectedIdx >= 0
                    ? ('Riêng câu #' + (selectedIdx + 1))
                    : 'Riêng câu đang chọn';
            }
            if (scopeBatchRadio) {
                scopeBatchRadio.checked = isBatchScope;
                scopeBatchRadio.disabled = batchCount === 0 || blocked;
            }
            if (scopeBatchLabel) {
                scopeBatchLabel.textContent = 'Định dạng hàng loạt (' + batchCount + ' câu)';
            }
            if (batchSummaryBar) {
                if (isBatchScope && batchSummary) {
                    batchSummaryBar.style.display = 'flex';
                    if (batchSummaryText) {
                        batchSummaryText.textContent = 'Định dạng hàng loạt: ' + batchCount + ' câu'
                            + (batchSummary.hasAnyMixed
                                ? ' • Nhiều giá trị (chỉ áp dụng thuộc tính bạn thay đổi)'
                                : ' • Các thuộc tính đồng nhất');
                    }
                    if (batchResetFormattingBtn) {
                        batchResetFormattingBtn.disabled = blocked || !batchSummary.hasAnyFormattingOverride;
                    }
                } else {
                    batchSummaryBar.style.display = 'none';
                }
            }
            if (userPresetCaptureSource) {
                userPresetCaptureSource.style.display = (isBatchScope && batchSummary && batchSummary.hasAnyMixed) ? 'block' : 'none';
                userPresetCaptureSource.disabled = blocked;
            }
            if (saveNewPresetBtn) saveNewPresetBtn.disabled = blocked || isPreview;
            if (updatePresetBtn) updatePresetBtn.disabled = blocked || isPreview;
            if (presetExportBtn) presetExportBtn.disabled = isPreview || !session.presets.items.length;
            if (presetImportBtn) presetImportBtn.disabled = isPreview || session.saving;

            if (presetButtonsWrap) {
                var pBtns = presetButtonsWrap.querySelectorAll('[data-preset-id]');
                for (var i = 0; i < pBtns.length; i++) {
                    var pid = pBtns[i].getAttribute('data-preset-id');
                    pBtns[i].classList.toggle('is-active', !isBatchScope && pid === session.formattingState.presetId);
                    pBtns[i].disabled = blocked;
                }
            }

            if (isBatchScope && batchSummary) {
                var bs = batchSummary.style;
                var bp = batchSummary.placement;
                syncSelectWithMixed(fontSelect, bs.fontFamilyId.mixed, bs.fontFamilyId.value, 'system-sans');
                if (fontSelect) fontSelect.disabled = blocked;
                syncFontPreviewUi(
                    {
                        fontFamilyId: bs.fontFamilyId.mixed ? 'system-sans' : (bs.fontFamilyId.value || 'system-sans'),
                        bold: !bs.bold.mixed && !!bs.bold.value,
                        italic: !bs.italic.mixed && !!bs.italic.value,
                        lineHeight: (bs.lineHeight && !bs.lineHeight.mixed) ? bs.lineHeight.value : null
                    },
                    bs.fontFamilyId.mixed
                );
                if (lineHeightRange && bs.lineHeight) {
                    if (!bs.lineHeight.mixed) {
                        lineHeightRange.value = String(bs.lineHeight.value != null ? bs.lineHeight.value : 1.32);
                    }
                    lineHeightRange.disabled = blocked;
                }
                if (lineHeightValue && bs.lineHeight) {
                    lineHeightValue.textContent = bs.lineHeight.mixed
                        ? 'Nhiều giá trị'
                        : (bs.lineHeight.value != null ? (bs.lineHeight.value + '×') : 'Mặc định');
                }
                if (lineHeightResetBtn) {
                    lineHeightResetBtn.disabled = blocked || (bs.lineHeight && !bs.lineHeight.mixed && bs.lineHeight.value == null);
                }
                if (sizeRange) {
                    if (!bs.fontSizePercent.mixed) sizeRange.value = String(bs.fontSizePercent.value || 100);
                    sizeRange.disabled = blocked;
                }
                if (sizeValue) sizeValue.textContent = bs.fontSizePercent.mixed ? 'Nhiều giá trị' : ((bs.fontSizePercent.value || 100) + '%');
                syncCheckboxWithMixed(boldCheckbox, bs.bold.mixed, bs.bold.value);
                if (boldCheckbox) boldCheckbox.disabled = blocked;
                syncCheckboxWithMixed(italicCheckbox, bs.italic.mixed, bs.italic.value);
                if (italicCheckbox) italicCheckbox.disabled = blocked;
                syncCheckboxWithMixed(underlineCheckbox, bs.underline.mixed, bs.underline.value);
                if (underlineCheckbox) underlineCheckbox.disabled = blocked;
                if (bs.authorLock) {
                    syncCheckboxWithMixed(authorLockCheckbox, bs.authorLock.mixed, bs.authorLock.value);
                    if (authorLockCheckbox) authorLockCheckbox.disabled = blocked;
                    if (authorLockMixedTag) authorLockMixedTag.style.display = bs.authorLock.mixed ? 'inline-block' : 'none';
                }
                if (colorInput) {
                    if (!bs.color.mixed) colorInput.value = bs.color.value || '#ffffff';
                    colorInput.disabled = blocked;
                }
                if (colorMixedTag) colorMixedTag.style.display = bs.color.mixed ? 'inline-block' : 'none';
                if (bgColorInput) {
                    if (!bs.backgroundColor.mixed) bgColorInput.value = bs.backgroundColor.value || '#000000';
                    bgColorInput.disabled = blocked;
                }
                if (bgColorMixedTag) bgColorMixedTag.style.display = bs.backgroundColor.mixed ? 'inline-block' : 'none';
                if (bgOpacityRange) {
                    if (!bs.backgroundOpacity.mixed) bgOpacityRange.value = String(bs.backgroundOpacity.value != null ? bs.backgroundOpacity.value : 55);
                    bgOpacityRange.disabled = blocked;
                }
                if (bgOpacityValue) bgOpacityValue.textContent = bs.backgroundOpacity.mixed ? 'Nhiều giá trị' : ((bs.backgroundOpacity.value != null ? bs.backgroundOpacity.value : 55) + '%');
                syncSelectWithMixed(shadowSelect, bs.shadowMode.mixed, bs.shadowMode.value, 'soft');
                if (shadowSelect) shadowSelect.disabled = blocked;

                var be = batchSummary.effect || {
                    mode: { mixed: false, value: 'none' },
                    fadeInMs: { mixed: false, value: 0 },
                    fadeOutMs: { mixed: false, value: 0 }
                };
                syncSelectWithMixed(effectModeSelect, be.mode.mixed, be.mode.value, 'none');
                if (effectModeSelect) effectModeSelect.disabled = blocked;
                var batchFadeInInactive = !be.fadeInMs.mixed && !(be.fadeInMs.value > 0);
                var batchFadeOutInactive = !be.fadeOutMs.mixed && !(be.fadeOutMs.value > 0);
                if (fadeInField && fadeInField.classList) fadeInField.classList.toggle('is-inactive', batchFadeInInactive);
                if (fadeOutField && fadeOutField.classList) fadeOutField.classList.toggle('is-inactive', batchFadeOutInactive);
                if (fadeInRange) {
                    if (!be.fadeInMs.mixed) fadeInRange.value = String(be.fadeInMs.value || 0);
                    fadeInRange.disabled = blocked || batchFadeInInactive;
                }
                if (fadeInNumInput) {
                    if (doc.activeElement !== fadeInNumInput) {
                        fadeInNumInput.value = !be.fadeInMs.mixed ? String(be.fadeInMs.value || 0) : '';
                    }
                    fadeInNumInput.placeholder = be.fadeInMs.mixed ? 'Nhiều giá trị' : '0–2000';
                    fadeInNumInput.disabled = blocked || batchFadeInInactive;
                }
                if (fadeInValue) {
                    fadeInValue.textContent = be.fadeInMs.mixed
                        ? 'Nhiều giá trị'
                        : (be.fadeInMs.value > 0 ? (be.fadeInMs.value + ' ms') : '0 ms (tắt)');
                }
                if (fadeOutRange) {
                    if (!be.fadeOutMs.mixed) fadeOutRange.value = String(be.fadeOutMs.value || 0);
                    fadeOutRange.disabled = blocked || batchFadeOutInactive;
                }
                if (fadeOutNumInput) {
                    if (doc.activeElement !== fadeOutNumInput) {
                        fadeOutNumInput.value = !be.fadeOutMs.mixed ? String(be.fadeOutMs.value || 0) : '';
                    }
                    fadeOutNumInput.placeholder = be.fadeOutMs.mixed ? 'Nhiều giá trị' : '0–2000';
                    fadeOutNumInput.disabled = blocked || batchFadeOutInactive;
                }
                if (fadeOutValue) {
                    fadeOutValue.textContent = be.fadeOutMs.mixed
                        ? 'Nhiều giá trị'
                        : (be.fadeOutMs.value > 0 ? (be.fadeOutMs.value + ' ms') : '0 ms (tắt)');
                }
                if (effectResetBtn) {
                    effectResetBtn.textContent = 'Xóa ghi đè hiệu ứng';
                    effectResetBtn.disabled = blocked || !batchSummary.hasAnyEffectOverride;
                }
                if (effectHintEl) {
                    effectHintEl.textContent = be.mode.mixed || be.fadeInMs.mixed || be.fadeOutMs.mixed
                        ? 'Các câu đang chọn có nhiều thiết lập hiệu ứng khác nhau. Thay đổi kiểu hoặc thời lượng sẽ áp dụng cho toàn bộ nhóm đang chọn.'
                        : 'Đang chỉnh hiệu ứng cho ' + batchCount + ' câu được chọn (1 thao tác Hoàn tác).';
                }

                syncSelectWithMixed(placementPresetSelect, bp.preset.mixed, bp.preset.value, 'default');
                if (placementPresetSelect) placementPresetSelect.disabled = blocked;
                if (lineRange) {
                    if (!bp.line.mixed) lineRange.value = String(bp.line.value != null ? bp.line.value : 88);
                    lineRange.disabled = blocked;
                }
                if (lineNumInput) {
                    if (doc.activeElement !== lineNumInput) {
                        lineNumInput.value = (!bp.line.mixed && bp.line.value != null) ? String(bp.line.value) : '';
                    }
                    lineNumInput.placeholder = bp.line.mixed ? 'Nhiều giá trị' : '0–100';
                    lineNumInput.disabled = blocked;
                }
                if (lineValue) {
                    if (bp.line.mixed || bp.lineAlign.mixed) {
                        lineValue.textContent = 'Nhiều giá trị';
                    } else if (bp.line.value != null) {
                        var bAlignTag = bp.lineAlign.value === 'start' ? ' (neo trên)'
                            : (bp.lineAlign.value === 'center' ? ' (neo giữa)' : ' (neo dưới)');
                        lineValue.textContent = bp.line.value + '%' + bAlignTag;
                    } else {
                        lineValue.textContent = 'Mặc định';
                    }
                }
                syncSelectWithMixed(lineAlignSelect, bp.lineAlign.mixed, bp.lineAlign.value || '', '');
                if (lineAlignSelect) lineAlignSelect.disabled = blocked;
                if (positionRange) {
                    if (!bp.position.mixed) positionRange.value = String(bp.position.value != null ? bp.position.value : 50);
                    positionRange.disabled = blocked;
                }
                if (positionNumInput) {
                    if (doc.activeElement !== positionNumInput) {
                        positionNumInput.value = (!bp.position.mixed && bp.position.value != null) ? String(bp.position.value) : '';
                    }
                    positionNumInput.placeholder = bp.position.mixed ? 'Nhiều giá trị' : '0–100';
                    positionNumInput.disabled = blocked;
                }
                if (positionValue) {
                    if (bp.position.mixed || (bp.positionAlign && bp.positionAlign.mixed)) {
                        positionValue.textContent = 'Nhiều giá trị';
                    } else if (bp.position.value != null) {
                        var bPosTag = (bp.positionAlign && bp.positionAlign.value === 'line-left') ? ' (neo trái)'
                            : ((bp.positionAlign && bp.positionAlign.value === 'line-right') ? ' (neo phải)'
                                : ((bp.positionAlign && bp.positionAlign.value === 'center') ? ' (neo giữa)' : ''));
                        positionValue.textContent = bp.position.value + '%' + bPosTag;
                    } else {
                        positionValue.textContent = 'Mặc định';
                    }
                }
                if (bp.positionAlign) {
                    syncSelectWithMixed(positionAlignSelect, bp.positionAlign.mixed, bp.positionAlign.value || '', '');
                }
                if (positionAlignSelect) positionAlignSelect.disabled = blocked;
                if (widthRange) {
                    if (!bp.size.mixed) widthRange.value = String(bp.size.value != null ? bp.size.value : 88);
                    widthRange.disabled = blocked;
                }
                if (widthNumInput) {
                    if (doc.activeElement !== widthNumInput) {
                        widthNumInput.value = (!bp.size.mixed && bp.size.value != null) ? String(bp.size.value) : '';
                    }
                    widthNumInput.placeholder = bp.size.mixed ? 'Nhiều giá trị' : '1–100';
                    widthNumInput.disabled = blocked;
                }
                if (widthValue) widthValue.textContent = bp.size.mixed ? 'Nhiều giá trị' : (bp.size.value != null ? (bp.size.value + '%') : 'Mặc định');
                syncSelectWithMixed(alignSelect, bp.align.mixed, bp.align.value || 'center', 'center');
                if (alignSelect) alignSelect.disabled = blocked;
            } else {
                syncSelectWithMixed(fontSelect, false, style.fontFamilyId || 'system-sans', 'system-sans');
                if (fontSelect) fontSelect.disabled = blocked;
                syncFontPreviewUi(style, false);
                var effLineHeight = (style.lineHeight !== undefined && style.lineHeight !== null) ? style.lineHeight : null;
                if (lineHeightRange) {
                    lineHeightRange.value = String(effLineHeight != null ? effLineHeight : 1.32);
                    lineHeightRange.disabled = blocked;
                }
                if (lineHeightValue) {
                    lineHeightValue.textContent = effLineHeight != null ? (effLineHeight + '×') : 'Mặc định';
                }
                if (lineHeightResetBtn) {
                    lineHeightResetBtn.disabled = blocked || effLineHeight == null;
                }
                if (sizeRange) { sizeRange.value = String(style.fontSizePercent || 100); sizeRange.disabled = blocked; }
                if (sizeValue) { sizeValue.textContent = (style.fontSizePercent || 100) + '%'; }
                syncCheckboxWithMixed(boldCheckbox, false, !!style.bold);
                if (boldCheckbox) boldCheckbox.disabled = blocked;
                syncCheckboxWithMixed(italicCheckbox, false, !!style.italic);
                if (italicCheckbox) italicCheckbox.disabled = blocked;
                syncCheckboxWithMixed(underlineCheckbox, false, !!style.underline);
                if (underlineCheckbox) underlineCheckbox.disabled = blocked;
                syncCheckboxWithMixed(authorLockCheckbox, false, !!style.authorLock);
                if (authorLockCheckbox) authorLockCheckbox.disabled = blocked;
                if (authorLockMixedTag) authorLockMixedTag.style.display = 'none';
                if (colorInput) { colorInput.value = style.color || '#ffffff'; colorInput.disabled = blocked; }
                if (colorMixedTag) colorMixedTag.style.display = 'none';
                if (bgColorInput) { bgColorInput.value = style.backgroundColor || '#000000'; bgColorInput.disabled = blocked; }
                if (bgColorMixedTag) bgColorMixedTag.style.display = 'none';
                if (bgOpacityRange) { bgOpacityRange.value = String(style.backgroundOpacity != null ? style.backgroundOpacity : 55); bgOpacityRange.disabled = blocked; }
                if (bgOpacityValue) { bgOpacityValue.textContent = (style.backgroundOpacity != null ? style.backgroundOpacity : 55) + '%'; }
                syncSelectWithMixed(shadowSelect, false, style.shadowMode || 'soft', 'soft');
                if (shadowSelect) shadowSelect.disabled = blocked;

                var effModeVal = (effect && effect.mode) || 'none';
                var effInVal = (effect && typeof effect.fadeInMs === 'number') ? effect.fadeInMs : 0;
                var effOutVal = (effect && typeof effect.fadeOutMs === 'number') ? effect.fadeOutMs : 0;
                var fadeInInactive = !(effInVal > 0);
                var fadeOutInactive = !(effOutVal > 0);
                syncSelectWithMixed(effectModeSelect, false, effModeVal, 'none');
                if (effectModeSelect) effectModeSelect.disabled = blocked;
                if (fadeInField && fadeInField.classList) fadeInField.classList.toggle('is-inactive', fadeInInactive);
                if (fadeOutField && fadeOutField.classList) fadeOutField.classList.toggle('is-inactive', fadeOutInactive);
                if (fadeInRange) {
                    fadeInRange.value = String(effInVal);
                    fadeInRange.disabled = blocked || fadeInInactive;
                }
                if (fadeInNumInput) {
                    if (doc.activeElement !== fadeInNumInput) fadeInNumInput.value = String(effInVal);
                    fadeInNumInput.placeholder = '0–2000';
                    fadeInNumInput.disabled = blocked || fadeInInactive;
                }
                if (fadeInValue) {
                    fadeInValue.textContent = effInVal > 0 ? (effInVal + ' ms') : '0 ms (tắt)';
                }
                if (fadeOutRange) {
                    fadeOutRange.value = String(effOutVal);
                    fadeOutRange.disabled = blocked || fadeOutInactive;
                }
                if (fadeOutNumInput) {
                    if (doc.activeElement !== fadeOutNumInput) fadeOutNumInput.value = String(effOutVal);
                    fadeOutNumInput.placeholder = '0–2000';
                    fadeOutNumInput.disabled = blocked || fadeOutInactive;
                }
                if (fadeOutValue) {
                    fadeOutValue.textContent = effOutVal > 0 ? (effOutVal + ' ms') : '0 ms (tắt)';
                }
                if (effectResetBtn) {
                    if (session.scope === 'cue') {
                        var cueEffOv = selectedCue && session.formattingState.cueOverridesByKey
                            && session.formattingState.cueOverridesByKey[selectedCue.cueKey]
                            && session.formattingState.cueOverridesByKey[selectedCue.cueKey].effect;
                        effectResetBtn.textContent = 'Dùng mặc định tệp';
                        effectResetBtn.disabled = blocked || !cueEffOv;
                    } else {
                        effectResetBtn.textContent = 'Đặt lại hiệu ứng';
                        effectResetBtn.disabled = blocked || (effInVal === 0 && effOutVal === 0);
                    }
                }
                if (effectHintEl) {
                    var fallbackNote = (session.layerMode === 'native-fallback')
                        ? ' Lưu ý: tệp đang xem ở chế độ WebVTT gốc nên hiệu ứng mờ không chạy trong chế độ dự phòng.'
                        : '';
                    if (session.scope === 'cue' && selectedCue) {
                        var hasCueEffOv = Boolean(session.formattingState.cueOverridesByKey
                            && session.formattingState.cueOverridesByKey[selectedCue.cueKey]
                            && session.formattingState.cueOverridesByKey[selectedCue.cueKey].effect);
                        effectHintEl.textContent = (hasCueEffOv
                            ? 'Câu đang chọn có ghi đè hiệu ứng riêng (ưu tiên hơn mặc định toàn tệp).'
                            : 'Câu đang chọn đang kế thừa hiệu ứng mặc định của toàn tệp.') + fallbackNote;
                    } else {
                        effectHintEl.textContent = 'Mặc định áp dụng cho toàn tệp; câu có ghi đè riêng (kể cả "Không hiệu ứng") sẽ giữ thiết lập riêng.' + fallbackNote;
                    }
                }

                syncSelectWithMixed(placementPresetSelect, false, placement.preset || 'default', 'default');
                if (placementPresetSelect) placementPresetSelect.disabled = blocked;
                var effLine = placement.line != null ? placement.line : 88;
                var effLineAlign = placement.lineAlign
                    || (placement.line != null
                        ? (placement.preset === 'top' ? 'start' : (placement.preset === 'middle' ? 'center' : 'end'))
                        : '');
                var effPos = placement.position != null ? placement.position : 50;
                var effPosAlign = placement.positionAlign || '';
                var effSize = placement.size != null ? placement.size : 88;
                var effAlign = placement.align || 'center';
                if (lineRange) { lineRange.value = String(effLine); lineRange.disabled = blocked; }
                if (lineNumInput) {
                    if (doc.activeElement !== lineNumInput) {
                        lineNumInput.value = placement.line != null ? String(placement.line) : '';
                    }
                    lineNumInput.placeholder = '0–100';
                    lineNumInput.disabled = blocked;
                }
                if (lineValue) {
                    var alignTag = effLineAlign === 'start' ? ' (neo trên)'
                        : (effLineAlign === 'center' ? ' (neo giữa)' : ' (neo dưới)');
                    lineValue.textContent = placement.line != null ? (effLine + '%' + alignTag) : 'Mặc định';
                }
                syncSelectWithMixed(lineAlignSelect, false, effLineAlign, '');
                if (lineAlignSelect) lineAlignSelect.disabled = blocked;
                if (positionRange) { positionRange.value = String(effPos); positionRange.disabled = blocked; }
                if (positionNumInput) {
                    if (doc.activeElement !== positionNumInput) {
                        positionNumInput.value = placement.position != null ? String(placement.position) : '';
                    }
                    positionNumInput.placeholder = '0–100';
                    positionNumInput.disabled = blocked;
                }
                if (positionValue) {
                    var posTag = effPosAlign === 'line-left' ? ' (neo trái)'
                        : (effPosAlign === 'line-right' ? ' (neo phải)'
                            : (effPosAlign === 'center' ? ' (neo giữa)' : ''));
                    positionValue.textContent = placement.position != null ? (effPos + '%' + posTag) : 'Mặc định';
                }
                syncSelectWithMixed(positionAlignSelect, false, effPosAlign, '');
                if (positionAlignSelect) positionAlignSelect.disabled = blocked;
                if (widthRange) { widthRange.value = String(effSize); widthRange.disabled = blocked; }
                if (widthNumInput) {
                    if (doc.activeElement !== widthNumInput) {
                        widthNumInput.value = placement.size != null ? String(placement.size) : '';
                    }
                    widthNumInput.placeholder = '1–100';
                    widthNumInput.disabled = blocked;
                }
                if (widthValue) { widthValue.textContent = placement.size != null ? (effSize + '%') : 'Mặc định'; }
                syncSelectWithMixed(alignSelect, false, effAlign, 'center');
                if (alignSelect) alignSelect.disabled = blocked;
            }

            if (quickAnchorsEl) {
                var qaBtns = quickAnchorsEl.querySelectorAll('[data-quick-anchor]');
                for (var qa = 0; qa < qaBtns.length; qa++) {
                    qaBtns[qa].disabled = blocked;
                }
            }
            if (visualPosToggleBtn) {
                visualPosToggleBtn.disabled = blocked || isPreview || !hasCues;
            }
            syncVisualPositionOverlay();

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
            var batchKeySet = (studioState && studioState.selectedCueKeySet) || {};
            var isPreviewMode = session.mode === 'preview';

            for (var i = startIdx; i < endIdx; i++) {
                (function (cue, displayIdx) {
                    var ov = (session.formattingState.cueOverridesByKey && session.formattingState.cueOverridesByKey[cue.cueKey]) || null;
                    var isSelected = cue.cueKey === session.selectedCueKey;
                    var isBatchSelected = !!batchKeySet[cue.cueKey];
                    var isPlaying = (currentVideoMs >= 0 && currentVideoMs >= cue.startMs && currentVideoMs <= cue.endMs);

                    // Valid non-nested interactive HTML: wrapper row holds sibling checkbox + cue button!
                    var row = doc.createElement('div');
                    row.className = 'vtt-fmt-cue-row';
                    row.setAttribute('data-cue-index', String(displayIdx));
                    row.setAttribute('data-cue-key', cue.cueKey);
                    if (isSelected) row.classList.add('is-selected');
                    if (isBatchSelected) row.classList.add('is-batch-selected');
                    if (isPlaying) row.classList.add('is-playing');

                    if (!isPreviewMode) {
                        var checkWrap = doc.createElement('label');
                        checkWrap.className = 'vtt-fmt-cue-check-wrap';
                        var cb = doc.createElement('input');
                        cb.type = 'checkbox';
                        cb.className = 'vtt-fmt-cue-checkbox';
                        cb.checked = isBatchSelected;
                        cb.setAttribute('data-cue-key', cue.cueKey);
                        cb.setAttribute('data-cue-index', String(displayIdx));
                        cb.setAttribute('aria-label', 'Chọn câu #' + (displayIdx + 1) + ' để định dạng hàng loạt');
                        cb.addEventListener('click', function (ev) {
                            if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();
                            if (!session.studio) return;
                            suspendPlaybackFollow('selection');
                            if (ev && ev.shiftKey) {
                                session.studio.selectCueRange(cue.cueKey, { additive: true });
                            } else {
                                session.studio.toggleCueSelection(cue.cueKey);
                            }
                            var stAfter = session.studio.getState();
                            if (stAfter.selectedCueCount > 0 && session.scope !== 'batch') {
                                session.studio.setScope('batch');
                            }
                            syncFromStudio();
                            syncControlsFromState();
                            renderCueList({ skipAutoScroll: true });
                        });
                        checkWrap.appendChild(cb);
                        row.appendChild(checkWrap);
                    }

                    var item = doc.createElement('button');
                    item.type = 'button';
                    item.className = 'vtt-fmt-cue-item';
                    item.setAttribute('role', 'option');
                    if (isSelected) item.classList.add('is-selected');
                    item.setAttribute('aria-selected', isSelected ? 'true' : 'false');
                    if (isPlaying) {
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
                    if (ov && ((ov.style && Object.keys(ov.style).length > 0) || ov.placement || (ov.effect && Object.keys(ov.effect).length > 0) || ov.lines)) {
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

                    item.addEventListener('click', function (ev) {
                        if (!session.studio) return;
                        if (!isPreviewMode && ev && (ev.ctrlKey || ev.metaKey)) {
                            suspendPlaybackFollow('selection');
                            session.studio.toggleCueSelection(cue.cueKey);
                            var stToggle = session.studio.getState();
                            if (stToggle.selectedCueCount > 0) session.studio.setScope('batch');
                            syncFromStudio();
                            syncControlsFromState();
                            renderCueList({ skipAutoScroll: true });
                            return;
                        }
                        if (!isPreviewMode && ev && ev.shiftKey) {
                            suspendPlaybackFollow('selection');
                            session.studio.selectCueRange(cue.cueKey, { additive: false });
                            var stRange = session.studio.getState();
                            if (stRange.selectedCueCount > 0) session.studio.setScope('batch');
                            syncFromStudio();
                            syncControlsFromState();
                            renderCueList({ skipAutoScroll: true });
                            return;
                        }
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

                    row.appendChild(item);
                    cueListEl.appendChild(row);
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
            if (session.layerMode === 'independent' && session.layerRenderer) {
                syncLayerRendererDocument();
                syncVisualPositionOverlay();
                renderCueList();
                return;
            }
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
            if (session.layerRenderer) {
                session.layerRenderer.clear();
            }
            session.layerMode = 'native-fallback';
            session.layerEligibility = null;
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
                hlsLoader: hlsLoader,
                onGeometryChange: function (_geom, meta) {
                    if (meta && (meta.reason === 'fullscreenchange' || meta.reason === 'pipchange')
                        && session.visualPositioning.dragging) {
                        cancelVisualDrag({ skipOverlaySync: true });
                    }
                    if (session.open) {
                        if (session.layerMode === 'independent' && session.layerRenderer) {
                            session.layerRenderer.setGeometry(resolveLiveVideoContentGeometry());
                        }
                        syncVisualPositionOverlay();
                    }
                }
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
                        var openFallbackNotice = buildLayerFallbackNotice(session.layerEligibility);
                        if (openFallbackNotice) {
                            showBanner('info', openFallbackNotice);
                        } else {
                            showBanner('', '');
                        }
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
            cancelVisualDrag({ skipOverlaySync: true });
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
            resetPlaybackFollowForSession();
            refreshUserPresets(capturedSessionId);
            return loadSubtitleContentIntoSession(sub, capturedSessionId);
        }

        /**
         * R1 (FMT-31): Open formatter for a brand-new local WebVTT file BEFORE initial server upload.
         * Performs ZERO MediaAsset allocation or DB writes until explicit Save.
         */
        function openForNewSubtitle(draftInput) {
            draftInput = draftInput || {};
            cancelVisualDrag({ skipOverlaySync: true });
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
                        var newFallbackNotice = buildLayerFallbackNotice(session.layerEligibility);
                        showBanner(
                            'info',
                            'Đã nạp "' + session.newDraftMeta.filename + '" (' + parsed.cues.length + ' câu). Chưa tải lên máy chủ — hãy xem trước, biên tập, định dạng và nhấn "Lưu thành phụ đề Bản nháp".'
                                + (newFallbackNotice ? (' ' + newFallbackNotice) : '')
                        );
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
            resetPlaybackFollowForSession();
            refreshUserPresets(capturedSessionId);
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
            resetPlaybackFollowForSession();
            cancelVisualDrag();
            session.visualPositioning.enabled = false;
            session.visualPositioning.handleMetrics = null;
            handleMeasureCache = Object.create(null);
            handleMeasureCacheKeys = [];
            syncVisualPositionOverlay();
            session.presets.editingPresetId = null;
            if (session.layerRenderer) {
                session.layerRenderer.clear();
            }
            session.layerMode = 'native-fallback';
            session.layerEligibility = null;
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

        // =====================================================================
        // H6: Follow Playback & Automatic Cue-List Scrolling
        // =====================================================================

        function resetPlaybackFollowForSession() {
            session.playbackFollow.suspended = false;
            session.playbackFollow.suspendReason = '';
            session.playbackFollow.activeCueKeys = [];
            session.playbackFollow.lastScrolledCueKey = null;
            session.playbackFollow.programmaticScrollUntil = 0;
            session.playbackFollow.programmaticScrollTarget = null;
            syncFollowPlaybackUi();
        }

        function suspendPlaybackFollow(reason) {
            if (!session.playbackFollow.enabled) return;
            session.playbackFollow.suspended = true;
            session.playbackFollow.suspendReason = reason || 'manual-nav';
            syncFollowPlaybackUi();
        }

        function scrollCueRowIntoViewIfNeeded(targetRowEl) {
            if (!targetRowEl || !cueListEl) return false;
            var clientH = (typeof cueListEl.clientHeight === 'number') ? cueListEl.clientHeight : 0;
            if (clientH <= 0) return false;

            var rowTopInScroll = null;
            var rowHeight = 0;
            var isAlreadyVisible = false;

            // Compute exact cue-row coordinates in cueListEl's own scroll-container coordinate space
            // via DOMRect math so offsetParent differences (e.g., modal/body) can never skew scrollTop.
            if (typeof targetRowEl.getBoundingClientRect === 'function'
                && typeof cueListEl.getBoundingClientRect === 'function') {
                var listRect = cueListEl.getBoundingClientRect();
                var rowRect = targetRowEl.getBoundingClientRect();
                if (listRect && rowRect && listRect.height > 0 && rowRect.height > 0) {
                    var relTop = rowRect.top - listRect.top;
                    var relBottom = rowRect.bottom - listRect.top;
                    isAlreadyVisible = (relTop >= 0 && relBottom <= clientH);
                    rowTopInScroll = (cueListEl.scrollTop || 0) + relTop;
                    rowHeight = rowRect.height;
                }
            }

            // Fallback for synthetic DOM test harnesses without getBoundingClientRect
            if (rowTopInScroll === null
                && typeof targetRowEl.offsetTop === 'number'
                && typeof targetRowEl.offsetHeight === 'number') {
                var offsetBase = (targetRowEl.offsetParent && targetRowEl.offsetParent !== cueListEl
                    && typeof cueListEl.offsetTop === 'number')
                    ? cueListEl.offsetTop
                    : 0;
                rowTopInScroll = Math.max(0, targetRowEl.offsetTop - offsetBase);
                rowHeight = targetRowEl.offsetHeight;
                var viewTop = cueListEl.scrollTop || 0;
                var viewBottom = viewTop + clientH;
                isAlreadyVisible = (rowTopInScroll >= viewTop && (rowTopInScroll + rowHeight) <= viewBottom);
            }

            if (rowTopInScroll === null || isAlreadyVisible) {
                return false;
            }

            var desiredTop = Math.round(rowTopInScroll - Math.max(0, (clientH - rowHeight) / 2));
            if (desiredTop < 0) desiredTop = 0;
            var scrollH = (typeof cueListEl.scrollHeight === 'number' && cueListEl.scrollHeight > 0)
                ? cueListEl.scrollHeight
                : 0;
            if (scrollH > 0) {
                var maxTop = Math.max(0, scrollH - clientH);
                if (desiredTop > maxTop) desiredTop = maxTop;
            }

            var prevTop = cueListEl.scrollTop || 0;
            if (Math.abs(desiredTop - prevTop) < 1) {
                return false;
            }

            var now = Date.now();
            session.playbackFollow.programmaticScrollUntil = now + 400;
            session.playbackFollow.programmaticScrollTarget = desiredTop;
            cueListEl.scrollTop = desiredTop;
            session.playbackFollow.autoScrollCount++;
            return true;
        }

        function updatePlaybackFollowForCurrentTime(forceScroll) {
            if (!session.open || !session.parsedDoc) return;
            var cues = session.parsedDoc.cues || [];
            var curSec = (videoEl && typeof videoEl.currentTime === 'number' && Number.isFinite(videoEl.currentTime))
                ? videoEl.currentTime
                : -1;
            var activeEntries = (curSec >= 0 && EditingCore && typeof EditingCore.findActiveCuesAtTime === 'function')
                ? EditingCore.findActiveCuesAtTime(cues, curSec)
                : [];
            session.activePlaybackCueIndex = activeEntries.length > 0 ? activeEntries[0].index : -1;
            session.playbackFollow.activeCueKeys = activeEntries.map(function (a) { return a.cueKey; });

            var activeKeyMap = Object.create(null);
            for (var ai = 0; ai < activeEntries.length; ai++) {
                activeKeyMap[activeEntries[ai].cueKey] = true;
            }

            var pf = session.playbackFollow;
            var shouldAutoFollow = Boolean(pf.enabled && !pf.suspended && !session.isComposingText && activeEntries.length > 0);
            var primaryActive = activeEntries.length > 0 ? activeEntries[0] : null;
            var windowChanged = false;

            if (shouldAutoFollow && primaryActive && cues.length > CUE_WINDOW_SIZE) {
                var targetIdx = primaryActive.index;
                if (targetIdx < session.cueListWindowStart || targetIdx >= session.cueListWindowStart + CUE_WINDOW_SIZE) {
                    session.cueListWindowStart = Math.floor(targetIdx / CUE_WINDOW_SIZE) * CUE_WINDOW_SIZE;
                    windowChanged = true;
                    // Guard against browser scroll clamping events caused by replacing cue-list DOM rows
                    pf.programmaticScrollUntil = Date.now() + 400;
                    renderCueList({ skipAutoScroll: true });
                }
            }

            if (cueListEl && !windowChanged) {
                var rows = cueListEl.querySelectorAll('.vtt-fmt-cue-row');
                for (var r = 0; r < rows.length; r++) {
                    var rKey = rows[r].getAttribute('data-cue-key');
                    rows[r].classList.toggle('is-playing', !!(rKey && activeKeyMap[rKey]));
                }
                var buttons = cueListEl.querySelectorAll('.vtt-fmt-cue-item');
                for (var i = 0; i < buttons.length; i++) {
                    var ck = buttons[i].getAttribute('data-cue-key');
                    buttons[i].classList.toggle('is-playing', !!(ck && activeKeyMap[ck]));
                }
            }

            if (shouldAutoFollow && primaryActive && cueListEl) {
                if (forceScroll || windowChanged || pf.lastScrolledCueKey !== primaryActive.cueKey) {
                    var allRows = cueListEl.querySelectorAll('.vtt-fmt-cue-row');
                    var targetRow = null;
                    for (var tr = 0; tr < allRows.length; tr++) {
                        if (allRows[tr].getAttribute('data-cue-key') === primaryActive.cueKey) {
                            targetRow = allRows[tr];
                            break;
                        }
                    }
                    if (!targetRow) {
                        var allBtns = cueListEl.querySelectorAll('.vtt-fmt-cue-item');
                        for (var tb = 0; tb < allBtns.length; tb++) {
                            if (allBtns[tb].getAttribute('data-cue-key') === primaryActive.cueKey) {
                                targetRow = allBtns[tb];
                                break;
                            }
                        }
                    }
                    if (targetRow) {
                        scrollCueRowIntoViewIfNeeded(targetRow);
                        pf.lastScrolledCueKey = primaryActive.cueKey;
                    }
                }
            }
        }

        function resumePlaybackFollow() {
            session.playbackFollow.enabled = true;
            session.playbackFollow.suspended = false;
            session.playbackFollow.suspendReason = '';
            session.playbackFollow.lastScrolledCueKey = null;
            session.playbackFollow.programmaticScrollTarget = null;
            syncFollowPlaybackUi();
            updatePlaybackFollowForCurrentTime(true);
        }

        if (followPlaybackToggle) {
            followPlaybackToggle.addEventListener('change', function () {
                session.playbackFollow.enabled = !!followPlaybackToggle.checked;
                if (session.playbackFollow.enabled) {
                    session.playbackFollow.suspended = false;
                    session.playbackFollow.suspendReason = '';
                    session.playbackFollow.lastScrolledCueKey = null;
                    session.playbackFollow.programmaticScrollTarget = null;
                    syncFollowPlaybackUi();
                    updatePlaybackFollowForCurrentTime(true);
                } else {
                    session.playbackFollow.suspended = false;
                    session.playbackFollow.suspendReason = '';
                    session.playbackFollow.programmaticScrollTarget = null;
                    syncFollowPlaybackUi();
                }
            });
        }
        if (resumeFollowBtn) {
            resumeFollowBtn.addEventListener('click', function () {
                resumePlaybackFollow();
            });
        }

        function onCueListManualPointerOrWheel() {
            if (!session.open || !session.playbackFollow.enabled) return;
            session.playbackFollow.programmaticScrollUntil = 0;
            session.playbackFollow.programmaticScrollTarget = null;
            suspendPlaybackFollow('manual-nav');
        }
        function onCueListScroll() {
            if (!session.open || !session.playbackFollow.enabled) return;
            var pf = session.playbackFollow;
            if (Date.now() < pf.programmaticScrollUntil) return;
            if (pf.programmaticScrollTarget !== null && cueListEl
                && Math.abs((cueListEl.scrollTop || 0) - pf.programmaticScrollTarget) <= 2) {
                pf.programmaticScrollTarget = null;
                return;
            }
            pf.programmaticScrollTarget = null;
            suspendPlaybackFollow('manual-nav');
        }
        if (cueListEl) {
            cueListEl.addEventListener('wheel', onCueListManualPointerOrWheel);
            cueListEl.addEventListener('scroll', onCueListScroll);
            cueListEl.addEventListener('pointerdown', onCueListManualPointerOrWheel);
        }

        // Modal close, Undo/Redo buttons, and keyboard shortcuts (Escape, Ctrl+Z, Ctrl+Y, Ctrl+Shift+Z, Ctrl+A)
        if (closeBtn) closeBtn.addEventListener('click', function () { requestClose(false); });
        if (cancelBtn) cancelBtn.addEventListener('click', function () { requestClose(false); });
        if (undoBtn) undoBtn.addEventListener('click', function () { performUndo(); });
        if (redoBtn) redoBtn.addEventListener('click', function () { performRedo(); });
        modal.addEventListener('click', function (e) {
            if (e.target === modal) requestClose(false);
        });

        function onDocKeyDown(e) {
            if (!session.open) return;
            if (e.key === 'Escape') {
                if (session.visualPositioning.dragging) {
                    e.preventDefault();
                    cancelVisualDrag();
                    return;
                }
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
            var action = (EditingCore && typeof EditingCore.classifyStudioShortcut === 'function')
                ? EditingCore.classifyStudioShortcut(e, doc.activeElement)
                : EditingCore.classifyHistoryShortcut(e, doc.activeElement);
            if (action === 'undo') {
                e.preventDefault();
                performUndo();
            } else if (action === 'redo') {
                e.preventDefault();
                performRedo();
            } else if (action === 'select-all') {
                e.preventDefault();
                suspendPlaybackFollow('selection');
                var selRes = session.studio.selectAllCues();
                if (selRes.selectedCount > 0) session.studio.setScope('batch');
                syncFromStudio();
                syncControlsFromState();
                renderCueList({ skipAutoScroll: true });
            }
        }
        if (doc && typeof doc.addEventListener === 'function') {
            doc.addEventListener('keydown', onDocKeyDown);
        }

        function onVideoTimeUpdate() {
            updatePlaybackFollowForCurrentTime(false);
            if (session.visualPositioning.enabled && !session.visualPositioning.dragging) {
                syncVisualPositionOverlay();
            }
        }
        function onVideoSeeked() {
            updatePlaybackFollowForCurrentTime(true);
            if (session.visualPositioning.enabled && !session.visualPositioning.dragging) {
                syncVisualPositionOverlay();
            }
        }
        function onVideoGeometryMeta() {
            if (!session.open) return;
            if (session.layerMode === 'independent' && session.layerRenderer) {
                session.layerRenderer.setGeometry(resolveLiveVideoContentGeometry());
            }
            if (session.visualPositioning.enabled) {
                syncVisualPositionOverlay();
            }
        }
        if (videoEl) {
            videoEl.addEventListener('timeupdate', onVideoTimeUpdate);
            videoEl.addEventListener('seeked', onVideoSeeked);
            videoEl.addEventListener('loadedmetadata', onVideoGeometryMeta);
            videoEl.addEventListener('resize', onVideoGeometryMeta);
        }

        if (selectAllCuesBtn) {
            selectAllCuesBtn.addEventListener('click', function () {
                if (!session.studio || session.mode === 'preview' || session.saving) return;
                suspendPlaybackFollow('selection');
                var res = session.studio.selectAllCues();
                if (res.selectedCount > 0) session.studio.setScope('batch');
                syncFromStudio();
                syncControlsFromState();
                renderCueList({ skipAutoScroll: true });
            });
        }
        if (clearSelectionBtn) {
            clearSelectionBtn.addEventListener('click', function () {
                if (!session.studio || session.mode === 'preview' || session.saving) return;
                session.studio.clearCueSelection();
                syncFromStudio();
                syncControlsFromState();
                renderCueList({ skipAutoScroll: true });
            });
        }
        if (batchResetFormattingBtn) {
            batchResetFormattingBtn.addEventListener('click', function () {
                if (!session.studio || session.mode === 'preview' || session.saving || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) return;
                var st = session.studio.getState();
                if (!st.selectedCueKeys || st.selectedCueKeys.length === 0) return;
                var res = session.studio.batchResetFormatting(st.selectedCueKeys);
                if (!res || !res.ok) {
                    if (res && res.error) showBanner('error', res.error);
                    return;
                }
                if (res.changed) {
                    session.editRevision++;
                    syncFromStudio();
                    syncControlsFromState();
                    refreshPreviewAndMeta(true);
                    scheduleDraftAutosave();
                    showBanner('info', 'Đã đặt lại kiểu chữ & vị trí cho ' + res.affectedCount + ' câu đã chọn (giữ nguyên lời thoại và ngắt dòng thủ công; có thể Hoàn tác).');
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
            cancelVisualDrag({ skipOverlaySync: true });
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
            suspendPlaybackFollow('manual-nav');
            session.cueListWindowStart = Math.max(0, session.cueListWindowStart - CUE_WINDOW_SIZE);
            renderCueList();
        });
        if (cuePageNextBtn) cuePageNextBtn.addEventListener('click', function () {
            suspendPlaybackFollow('manual-nav');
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
            suspendPlaybackFollow('manual-nav');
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
            cueStartInput.addEventListener('focus', function () {
                suspendPlaybackFollow('editing');
            });
            cueStartInput.addEventListener('input', function () {
                suspendPlaybackFollow('editing');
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
            cueEndInput.addEventListener('focus', function () {
                suspendPlaybackFollow('editing');
            });
            cueEndInput.addEventListener('input', function () {
                suspendPlaybackFollow('editing');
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
            cueLineBreakTextarea.addEventListener('focus', function () {
                suspendPlaybackFollow('editing');
            });
            cueLineBreakTextarea.addEventListener('compositionstart', function () {
                session.isComposingText = true;
                suspendPlaybackFollow('editing');
            });
            cueLineBreakTextarea.addEventListener('compositionend', function () {
                session.isComposingText = false;
                session.pendingTextDirty = true;
                scheduleDraftAutosave();
            });
            cueLineBreakTextarea.addEventListener('input', function () {
                suspendPlaybackFollow('editing');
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
        if (scopeBatchRadio) scopeBatchRadio.addEventListener('change', function () {
            if (scopeBatchRadio.checked && session.studio) {
                session.studio.setScope('batch');
                syncFromStudio();
                syncControlsFromState();
            }
        });

        if (fontSelect) fontSelect.addEventListener('change', function () {
            if (fontSelect.value === '__mixed__') return;
            handleFontFamilySelection(fontSelect.value);
        });
        if (lineHeightRange) {
            lineHeightRange.addEventListener('input', function () {
                var parsedLh = parseFloat(lineHeightRange.value);
                if (!Number.isFinite(parsedLh)) return;
                mutateStyleField('lineHeight', Math.round(parsedLh * 100) / 100, true);
            });
            lineHeightRange.addEventListener('change', commitSliderGesture);
        }
        if (lineHeightResetBtn) {
            lineHeightResetBtn.addEventListener('click', function () {
                mutateStyleField('lineHeight', null, false);
            });
        }
        if (sizeRange) {
            sizeRange.addEventListener('input', function () { mutateStyleField('fontSizePercent', parseInt(sizeRange.value, 10) || 100, true); });
            sizeRange.addEventListener('change', commitSliderGesture);
        }
        if (boldCheckbox) boldCheckbox.addEventListener('change', function () { mutateStyleField('bold', !!boldCheckbox.checked, false); });
        if (italicCheckbox) italicCheckbox.addEventListener('change', function () { mutateStyleField('italic', !!italicCheckbox.checked, false); });
        if (underlineCheckbox) underlineCheckbox.addEventListener('change', function () { mutateStyleField('underline', !!underlineCheckbox.checked, false); });
        if (authorLockCheckbox) authorLockCheckbox.addEventListener('change', function () {
            mutateStyleField('authorLock', !!authorLockCheckbox.checked, false);
        });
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
        if (shadowSelect) shadowSelect.addEventListener('change', function () {
            if (shadowSelect.value === '__mixed__') return;
            mutateStyleField('shadowMode', shadowSelect.value, false);
        });

        function handleEffectModeSelectChange(nextMode) {
            if (!nextMode || nextMode === '__mixed__') return;
            var defDur = (Core && Core.EFFECT_BOUNDS) ? Core.EFFECT_BOUNDS.defaultDurationMs : 300;
            var cur = getEditableEffectTarget();
            var curIn = (cur && cur.fadeInMs > 0) ? cur.fadeInMs : defDur;
            var curOut = (cur && cur.fadeOutMs > 0) ? cur.fadeOutMs : defDur;
            var patch;
            if (nextMode === 'none') {
                patch = { fadeInMs: 0, fadeOutMs: 0 };
            } else if (nextMode === 'fade-in') {
                patch = { fadeInMs: curIn, fadeOutMs: 0 };
            } else if (nextMode === 'fade-out') {
                patch = { fadeInMs: 0, fadeOutMs: curOut };
            } else if (nextMode === 'fade-in-out') {
                patch = { fadeInMs: curIn, fadeOutMs: curOut };
            } else {
                return;
            }
            mutateEffectFields(patch, false, 'effect-mode:' + nextMode);
        }

        function commitEffectNumericInput(field, rawValue, labelVi) {
            var trimmed = String(rawValue == null ? '' : rawValue).trim();
            if (trimmed === '') {
                setEffectError('');
                syncControlsFromState();
                return false;
            }
            var parsed = Number(trimmed);
            var minMs = (Core && Core.EFFECT_BOUNDS) ? Core.EFFECT_BOUNDS.minMs : 0;
            var maxMs = (Core && Core.EFFECT_BOUNDS) ? Core.EFFECT_BOUNDS.maxMs : 2000;
            if (!Number.isFinite(parsed) || !Number.isInteger(parsed) || parsed < minMs || parsed > maxMs) {
                setEffectError(labelVi + ' phải là số nguyên từ ' + minMs + ' đến ' + maxMs + ' ms.');
                return false;
            }
            var patch = {};
            patch[field] = parsed;
            var res = mutateEffectFields(patch, false, 'effect-num:' + field);
            return Boolean(res && res.ok);
        }

        if (effectModeSelect) {
            effectModeSelect.addEventListener('change', function () {
                handleEffectModeSelectChange(effectModeSelect.value);
            });
        }
        if (fadeInRange) {
            fadeInRange.addEventListener('input', function () {
                var val = parseInt(fadeInRange.value, 10);
                if (!Number.isFinite(val)) return;
                mutateEffectFields({ fadeInMs: val }, true, 'effect:fadeInMs:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            fadeInRange.addEventListener('change', commitSliderGesture);
        }
        if (fadeInNumInput) {
            fadeInNumInput.addEventListener('change', function () {
                commitEffectNumericInput('fadeInMs', fadeInNumInput.value, 'Thời lượng hiện dần');
            });
        }
        if (fadeOutRange) {
            fadeOutRange.addEventListener('input', function () {
                var val = parseInt(fadeOutRange.value, 10);
                if (!Number.isFinite(val)) return;
                mutateEffectFields({ fadeOutMs: val }, true, 'effect:fadeOutMs:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            fadeOutRange.addEventListener('change', commitSliderGesture);
        }
        if (fadeOutNumInput) {
            fadeOutNumInput.addEventListener('change', function () {
                commitEffectNumericInput('fadeOutMs', fadeOutNumInput.value, 'Thời lượng mờ dần');
            });
        }
        if (effectResetBtn) {
            effectResetBtn.addEventListener('click', function () {
                handleResetEffectOverride();
            });
        }

        function setPlacementError(msg) {
            if (!placementErrorEl) return;
            if (msg) {
                placementErrorEl.textContent = msg;
                placementErrorEl.style.display = 'block';
            } else {
                placementErrorEl.textContent = '';
                placementErrorEl.style.display = 'none';
            }
        }

        function computePointerPercentInVideoRect(clientX, clientY, frameRect, snapEnabled) {
            if (!frameRect || !(frameRect.width > 0) || !(frameRect.height > 0)
                || !Number.isFinite(clientX) || !Number.isFinite(clientY)) {
                return null;
            }
            var rawX = ((clientX - frameRect.left) / frameRect.width) * 100;
            var rawY = ((clientY - frameRect.top) / frameRect.height) * 100;
            var x = Core.normalizeDecimalPercent(rawX, 0, 100, 50);
            var y = Core.normalizeDecimalPercent(rawY, 0, 100, 88);
            if (snapEnabled) {
                if (Math.abs(x - 50) <= 1.5) x = 50;
                if (Math.abs(y - 50) <= 1.5) y = 50;
            }
            return { x: x, y: y };
        }

        function resolveLiveVideoContentGeometry() {
            var liveVw = videoEl ? Number(videoEl.videoWidth || 0) : 0;
            var liveVh = videoEl ? Number(videoEl.videoHeight || 0) : 0;
            if (videoEl && (!(liveVw > 0) || !(liveVh > 0))) {
                return null;
            }
            var cw = 0;
            var ch = 0;
            if (previewViewport) {
                var vpRect = (typeof previewViewport.getBoundingClientRect === 'function')
                    ? previewViewport.getBoundingClientRect()
                    : null;
                cw = (vpRect && vpRect.width > 0) ? vpRect.width : Number(previewViewport.clientWidth || 0);
                ch = (vpRect && vpRect.height > 0) ? vpRect.height : Number(previewViewport.clientHeight || 0);
                if (!(cw > 0) || !(ch > 0)) {
                    return null;
                }
            }
            if (StageApi && typeof StageApi.computeContainedVideoRect === 'function' && cw > 0 && ch > 0 && liveVw > 0 && liveVh > 0) {
                var computed = StageApi.computeContainedVideoRect(cw, ch, liveVw, liveVh);
                if (computed && computed.width > 0 && computed.height > 0) {
                    return computed;
                }
                return null;
            }
            if (session.previewController && typeof session.previewController.getVideoContentGeometry === 'function') {
                var stageGeom = session.previewController.getVideoContentGeometry();
                if (stageGeom && stageGeom.width > 0 && stageGeom.height > 0) {
                    return stageGeom;
                }
            }
            return null;
        }

        function isDragGeometryCompatible(dragGeom, liveGeom) {
            if (!liveGeom || !(liveGeom.width > 0) || !(liveGeom.height > 0)) {
                return false;
            }
            if (!dragGeom || !(dragGeom.width > 0) || !(dragGeom.height > 0)) {
                return true;
            }
            return Math.abs(liveGeom.width - dragGeom.width) <= 2
                && Math.abs(liveGeom.height - dragGeom.height) <= 2
                && Math.abs(liveGeom.left - dragGeom.left) <= 2
                && Math.abs(liveGeom.top - dragGeom.top) <= 2;
        }

        function isActiveDragTargetValid(knownState) {
            var vp = session.visualPositioning;
            if (!vp || !vp.dragging) return false;
            if (!session.open || !vp.enabled || !session.studio || session.saving || session.mode === 'preview'
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return false;
            }
            if (vp.dragSessionId !== session.sessionId || vp.dragStudio !== session.studio || !vp.dragCueKey) {
                return false;
            }
            // Fast O(1) path during pointermove when no document edit occurred since pointerdown
            if (!knownState && vp.dragEditRevision === session.editRevision) {
                return true;
            }
            var st = knownState || session.studio.getState();
            var cues = (st && Array.isArray(st.cues)) ? st.cues : [];
            for (var i = 0; i < cues.length; i++) {
                if (cues[i].cueKey === vp.dragCueKey) {
                    return true;
                }
            }
            return false;
        }

        function resolveVisualAnchorTransform(placement) {
            var p = placement || {};
            var hAnchor = p.positionAlign
                || (p.align === 'start' || p.align === 'left' ? 'line-left'
                    : (p.align === 'end' || p.align === 'right' ? 'line-right' : 'center'));
            var vAnchor = p.lineAlign
                || (p.preset === 'top' ? 'start' : (p.preset === 'middle' ? 'center' : 'end'));
            var tx = hAnchor === 'line-left' ? '0%' : (hAnchor === 'line-right' ? '-100%' : '-50%');
            var ty = vAnchor === 'start' ? '0%' : (vAnchor === 'center' ? '-50%' : '-100%');
            var dotLeft = hAnchor === 'line-left' ? '0%' : (hAnchor === 'line-right' ? '100%' : '50%');
            var dotTop = vAnchor === 'start' ? '0%' : (vAnchor === 'center' ? '50%' : '100%');
            return { hAnchor: hAnchor, vAnchor: vAnchor, tx: tx, ty: ty, dotLeft: dotLeft, dotTop: dotTop };
        }

        function getTextMeasureContext() {
            if (measureCanvasCtx !== undefined) {
                return measureCanvasCtx;
            }
            measureCanvasCtx = null;
            if (doc && typeof doc.createElement === 'function') {
                try {
                    var canvas = doc.createElement('canvas');
                    if (canvas && typeof canvas.getContext === 'function') {
                        var ctx = canvas.getContext('2d');
                        if (ctx && typeof ctx.measureText === 'function') {
                            measureCanvasCtx = ctx;
                        }
                    }
                } catch (_) {
                    measureCanvasCtx = null;
                }
            }
            return measureCanvasCtx;
        }

        function estimateTextWidthFallbackPx(text, fontSizePx, isBold) {
            var str = String(text || '');
            if (!str) return 0;
            var total = 0;
            var boldScale = isBold ? 1.07 : 1.0;
            for (var i = 0; i < str.length; i++) {
                var code = str.charCodeAt(i);
                if (code === 32 || code === 9) {
                    total += fontSizePx * 0.28;
                } else if (code >= 0x3000 && code <= 0x9FFF) {
                    total += fontSizePx * 0.96;
                } else if ('ilI1|.,:;!\'\"`'.indexOf(str.charAt(i)) >= 0) {
                    total += fontSizePx * 0.30;
                } else if ('mwMW@#%&'.indexOf(str.charAt(i)) >= 0) {
                    total += fontSizePx * 0.80;
                } else if (code >= 65 && code <= 90) {
                    total += fontSizePx * 0.64;
                } else {
                    total += fontSizePx * 0.56;
                }
            }
            return total * boldScale;
        }

        function measureCueHandleDimensions(cue, st, effP, geom) {
            if (!cue || !geom || !(geom.width > 0) || !(geom.height > 0)) {
                return null;
            }
            var ov = (st && st.formattingState && st.formattingState.cueOverridesByKey && st.formattingState.cueOverridesByKey[cue.cueKey]) || null;
            var rawLines = (ov && Array.isArray(ov.lines) && ov.lines.length > 0)
                ? ov.lines
                : (Array.isArray(cue.originalPlainLines) ? cue.originalPlainLines : []);
            var plainLines = rawLines.length > 0
                ? rawLines.map(function (ln) {
                    return String(ln == null ? '' : ln).replace(/<\/?(?:b|i|u|c(?:\.[^>\s]+)?)>/gi, '');
                })
                : [''];

            var effStyle = (session.studio && typeof session.studio.getEffectiveCueStyle === 'function')
                ? session.studio.getEffectiveCueStyle(cue.cueKey)
                : Core.createDefaultStyle();
            var fontFamilyCss = 'sans-serif';
            if (Array.isArray(Core.FONT_STACKS)) {
                for (var fi = 0; fi < Core.FONT_STACKS.length; fi++) {
                    if (Core.FONT_STACKS[fi] && Core.FONT_STACKS[fi].id === effStyle.fontFamilyId) {
                        fontFamilyCss = Core.FONT_STACKS[fi].css || fontFamilyCss;
                        break;
                    }
                }
                if (fontFamilyCss === 'sans-serif' && Core.FONT_STACKS[0] && Core.FONT_STACKS[0].css) {
                    fontFamilyCss = Core.FONT_STACKS[0].css;
                }
            }
            var fontSizePct = (typeof effStyle.fontSizePercent === 'number' && Number.isFinite(effStyle.fontSizePercent))
                ? Math.max(50, Math.min(250, effStyle.fontSizePercent))
                : 100;
            var isBold = !!effStyle.bold;
            var isItalic = !!effStyle.italic;
            var fontWeight = isBold ? '700' : '400';
            var fontStyle = isItalic ? 'italic' : 'normal';

            var frameW = Math.max(1, Number(geom.width));
            var frameH = Math.max(1, Number(geom.height));
            // Match native browser WebVTT 5vh baseline relative to fitted video-content height
            var baseFontPx = Math.max(9, frameH * 0.05);
            var fontSizePx = Math.max(9, baseFontPx * (fontSizePct / 100));
            var lineHeightFactor = (typeof effStyle.lineHeight === 'number' && Number.isFinite(effStyle.lineHeight))
                ? Math.max(0.9, Math.min(2.0, effStyle.lineHeight))
                : ((Core && Core.LINE_HEIGHT_BOUNDS && Core.LINE_HEIGHT_BOUNDS.defaultBaseline) || 1.32);
            var lineHeightPx = fontSizePx * lineHeightFactor;
            var authoredSizePct = (effP && effP.size != null && Number.isFinite(effP.size)) ? effP.size : 88;
            var maxWrapWidthPx = Math.max(12, Math.min(frameW, (authoredSizePct / 100) * frameW));

            var cacheKey = [
                cue.cueKey,
                plainLines.join('\n'),
                effStyle.fontFamilyId || '',
                Math.round(fontSizePct),
                lineHeightFactor.toFixed(2),
                isBold ? 1 : 0,
                isItalic ? 1 : 0,
                authoredSizePct,
                Math.round(frameW),
                Math.round(frameH),
                fontLoadEpoch
            ].join('|');

            if (handleMeasureCache[cacheKey]) {
                return handleMeasureCache[cacheKey];
            }

            session.visualPositioning.measureComputeCount++;

            var ctx = getTextMeasureContext();
            if (ctx) {
                ctx.font = fontStyle + ' ' + fontWeight + ' ' + fontSizePx.toFixed(2) + 'px ' + fontFamilyCss;
            }

            function measureRunPx(text) {
                if (!text) return 0;
                if (ctx) {
                    var m = ctx.measureText(text);
                    if (m && typeof m.width === 'number' && Number.isFinite(m.width)) {
                        return m.width;
                    }
                }
                return estimateTextWidthFallbackPx(text, fontSizePx, isBold);
            }

            // Simulate W3C WebVTT white-space: pre-line automatic wrapping inside authored maxWrapWidthPx
            var maxLineW = 0;
            var totalVisualLines = 0;
            for (var li = 0; li < plainLines.length; li++) {
                var normalized = plainLines[li].replace(/[ \t]+/g, ' ').trim();
                if (!normalized) {
                    totalVisualLines++;
                    continue;
                }
                var fullW = measureRunPx(normalized);
                if (fullW <= maxWrapWidthPx) {
                    totalVisualLines++;
                    if (fullW > maxLineW) maxLineW = fullW;
                    continue;
                }
                var words = normalized.split(' ');
                var currentLine = '';
                var currentW = 0;
                for (var wi = 0; wi < words.length; wi++) {
                    var word = words[wi];
                    var candidate = currentLine ? (currentLine + ' ' + word) : word;
                    var candW = measureRunPx(candidate);
                    if (candW <= maxWrapWidthPx) {
                        currentLine = candidate;
                        currentW = candW;
                    } else {
                        if (currentLine) {
                            totalVisualLines++;
                            if (currentW > maxLineW) maxLineW = currentW;
                        }
                        var wordW = measureRunPx(word);
                        if (wordW > maxWrapWidthPx) {
                            var extraLines = Math.max(1, Math.ceil(wordW / maxWrapWidthPx));
                            totalVisualLines += extraLines;
                            maxLineW = Math.max(maxLineW, maxWrapWidthPx);
                            currentLine = '';
                            currentW = 0;
                        } else {
                            currentLine = word;
                            currentW = wordW;
                        }
                    }
                }
                if (currentLine) {
                    totalVisualLines++;
                    if (currentW > maxLineW) maxLineW = currentW;
                }
            }
            if (totalVisualLines < 1) totalVisualLines = 1;

            var HANDLE_PAD_X = 12;
            var HANDLE_PAD_Y = 8;
            var MIN_HANDLE_W = 28;
            var MIN_HANDLE_H = 20;
            var clampedTextW = Math.min(maxWrapWidthPx, maxLineW);
            var widthPx = Math.min(frameW, Math.max(MIN_HANDLE_W, Math.ceil(clampedTextW + HANDLE_PAD_X)));
            var heightPx = Math.min(frameH, Math.max(MIN_HANDLE_H, Math.ceil((totalVisualLines * lineHeightPx) + HANDLE_PAD_Y)));

            var metrics = {
                widthPx: widthPx,
                heightPx: heightPx,
                widthPct: Number(((widthPx / frameW) * 100).toFixed(2)),
                heightPct: Number(((heightPx / frameH) * 100).toFixed(2)),
                lineCount: totalVisualLines,
                fontSizePx: Number(fontSizePx.toFixed(2)),
                maxWrapWidthPx: Number(maxWrapWidthPx.toFixed(1)),
                authoredSizePct: authoredSizePct,
                cacheKey: cacheKey
            };

            if (handleMeasureCacheKeys.length >= MAX_HANDLE_MEASURE_CACHE) {
                var oldestKey = handleMeasureCacheKeys.shift();
                delete handleMeasureCache[oldestKey];
            }
            handleMeasureCache[cacheKey] = metrics;
            handleMeasureCacheKeys.push(cacheKey);
            return metrics;
        }

        function applyHandleVisualPosition(xPct, yPct, widthPct, placement, cueDisplayNum, handleMetrics, frameSize, renderedLayerBounds) {
            if (!posHandleEl) return;
            var vp = session.visualPositioning;
            var anchor = resolveVisualAnchorTransform(placement);
            var safeW = widthPct != null ? widthPct : 88;
            var frameW = (frameSize && frameSize.width > 0) ? frameSize.width : 0;
            var frameH = (frameSize && frameSize.height > 0) ? frameSize.height : 0;

            if (renderedLayerBounds && renderedLayerBounds.width > 0 && renderedLayerBounds.height > 0 && frameW > 0 && frameH > 0) {
                // Follow exact rendered subtitle-layer DOM bounds (real geometry, not canvas approximation)
                var pad = 2;
                var boxW = Math.min(frameW, Math.max(20, Math.ceil(renderedLayerBounds.width + (pad * 2))));
                var boxH = Math.min(frameH, Math.max(18, Math.ceil(renderedLayerBounds.height + (pad * 2))));
                var clampedLeft = Math.max(0, Math.min(Math.max(0, frameW - boxW), renderedLayerBounds.left - pad));
                var clampedTop = Math.max(0, Math.min(Math.max(0, frameH - boxH), renderedLayerBounds.top - pad));
                var anchorX = (xPct / 100) * frameW;
                var anchorY = (yPct / 100) * frameH;

                vp.handleBoundsSource = 'rendered-layer';
                vp.renderedBounds = renderedLayerBounds;
                posHandleEl.style.left = Number(clampedLeft.toFixed(1)) + 'px';
                posHandleEl.style.top = Number(clampedTop.toFixed(1)) + 'px';
                posHandleEl.style.width = boxW + 'px';
                posHandleEl.style.height = boxH + 'px';
                posHandleEl.style.transform = 'none';
                if (posHandleEl.classList) {
                    posHandleEl.classList.toggle('is-tag-below', clampedTop < 22);
                    posHandleEl.classList.toggle('is-tag-right', (clampedLeft + 125) > frameW);
                }
                if (posHandleDotEl) {
                    var rDotX = Math.max(0, Math.min(boxW, anchorX - clampedLeft));
                    var rDotY = Math.max(0, Math.min(boxH, anchorY - clampedTop));
                    posHandleDotEl.style.left = Number(rDotX.toFixed(1)) + 'px';
                    posHandleDotEl.style.top = Number(rDotY.toFixed(1)) + 'px';
                }
            } else if (handleMetrics && frameW > 0 && frameH > 0) {
                vp.handleBoundsSource = 'measured-fallback';
                vp.renderedBounds = null;
                var boxW2 = Math.min(frameW, Math.max(1, Math.round(handleMetrics.widthPx)));
                var boxH2 = Math.min(frameH, Math.max(1, Math.round(handleMetrics.heightPx)));
                var anchorX2 = (xPct / 100) * frameW;
                var anchorY2 = (yPct / 100) * frameH;

                // Mirror W3C WebVTT cue-box placement + text alignment inside the authored box width
                // when selected cue is not active at playhead or running in non-layout DOM mocks.
                var authoredBoxW = Math.min(frameW, Math.max(boxW2, (safeW / 100) * frameW));
                var cueBoxW;
                var cueBoxLeft;
                if (anchor.hAnchor === 'line-left') {
                    cueBoxW = Math.min(authoredBoxW, Math.max(boxW2, frameW - anchorX2));
                    cueBoxLeft = Math.max(0, Math.min(frameW - cueBoxW, anchorX2));
                } else if (anchor.hAnchor === 'line-right') {
                    cueBoxW = Math.min(authoredBoxW, Math.max(boxW2, anchorX2));
                    cueBoxLeft = Math.max(0, anchorX2 - cueBoxW);
                } else {
                    var maxCenteredSpan = Math.max(boxW2, 2 * Math.min(anchorX2, frameW - anchorX2));
                    cueBoxW = Math.min(authoredBoxW, Math.min(frameW, maxCenteredSpan));
                    cueBoxLeft = Math.max(0, Math.min(frameW - cueBoxW, anchorX2 - (cueBoxW / 2)));
                }

                var textAlign = (placement && placement.align) ? String(placement.align).toLowerCase() : 'center';
                var rawLeft;
                if (textAlign === 'start' || textAlign === 'left') {
                    rawLeft = cueBoxLeft;
                } else if (textAlign === 'end' || textAlign === 'right') {
                    rawLeft = cueBoxLeft + cueBoxW - boxW2;
                } else {
                    rawLeft = cueBoxLeft + ((cueBoxW - boxW2) / 2);
                }

                var rawTop = anchor.vAnchor === 'start'
                    ? anchorY2
                    : (anchor.vAnchor === 'center' ? (anchorY2 - (boxH2 / 2)) : (anchorY2 - boxH2));
                var clampedLeft2 = Math.max(0, Math.min(Math.max(0, frameW - boxW2), rawLeft));
                var clampedTop2 = Math.max(0, Math.min(Math.max(0, frameH - boxH2), rawTop));

                posHandleEl.style.left = Number(clampedLeft2.toFixed(1)) + 'px';
                posHandleEl.style.top = Number(clampedTop2.toFixed(1)) + 'px';
                posHandleEl.style.width = boxW2 + 'px';
                posHandleEl.style.height = boxH2 + 'px';
                posHandleEl.style.transform = 'none';
                if (posHandleEl.classList) {
                    posHandleEl.classList.toggle('is-tag-below', clampedTop2 < 22);
                    posHandleEl.classList.toggle('is-tag-right', (clampedLeft2 + 125) > frameW);
                }
                if (posHandleDotEl) {
                    var dotX = Math.max(0, Math.min(boxW2, anchorX2 - clampedLeft2));
                    var dotY = Math.max(0, Math.min(boxH2, anchorY2 - clampedTop2));
                    posHandleDotEl.style.left = Number(dotX.toFixed(1)) + 'px';
                    posHandleDotEl.style.top = Number(dotY.toFixed(1)) + 'px';
                }
            } else {
                vp.handleBoundsSource = 'percent-fallback';
                vp.renderedBounds = null;
                posHandleEl.style.left = xPct + '%';
                posHandleEl.style.top = yPct + '%';
                posHandleEl.style.width = Math.max(8, safeW) + '%';
                posHandleEl.style.height = '';
                posHandleEl.style.transform = 'translate(' + anchor.tx + ', ' + anchor.ty + ')';
                if (posHandleDotEl) {
                    posHandleDotEl.style.left = anchor.dotLeft;
                    posHandleDotEl.style.top = anchor.dotTop;
                }
            }

            posHandleEl.setAttribute('aria-valuenow', String(xPct));
            posHandleEl.setAttribute('aria-valuetext', 'X ' + xPct + '%, Y ' + yPct + '%, Rộng ' + safeW + '%');
            var labelText = '#' + cueDisplayNum + ' • X:' + xPct + '% Y:' + yPct + '%';
            if (posHandleTagEl) {
                posHandleTagEl.textContent = labelText;
            }
            if (visualPosReadoutEl) {
                visualPosReadoutEl.textContent = 'X: ' + xPct + '% • Y: ' + yPct + '% • Rộng: ' + safeW + '%';
            }
        }

        function syncVisualPositionOverlay() {
            var vp = session.visualPositioning;
            var canShow = Boolean(
                vp.enabled
                && session.open
                && session.mode !== 'preview'
                && session.studio
                && !(session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)
            );
            if (visualPosToggleBtn) {
                visualPosToggleBtn.setAttribute('aria-pressed', vp.enabled ? 'true' : 'false');
                visualPosToggleBtn.classList.toggle('is-active', vp.enabled);
            }
            if (visualPosBarEl) {
                visualPosBarEl.style.display = canShow ? 'flex' : 'none';
            }
            if (posOverlayEl) {
                posOverlayEl.hidden = !canShow;
            }
            if (posGuidesEl) {
                posGuidesEl.hidden = !(canShow && vp.snapGuides);
            }
            if (posSnapToggle) {
                posSnapToggle.checked = !!vp.snapGuides;
            }
            if (!canShow) {
                if (vp.dragging) {
                    cancelVisualDrag({ skipOverlaySync: true });
                }
                return;
            }

            var st = session.studio.getState();
            var cue = st.selectedCue;
            var cueIdx = st.selectedCueIndex;
            if (!cue) {
                vp.geometryValid = false;
                if (vp.dragging) {
                    cancelVisualDrag({ skipOverlaySync: true });
                }
                if (posFrameEl) posFrameEl.classList.add('is-disabled');
                if (posHandleEl) posHandleEl.style.display = 'none';
                if (visualPosTargetEl) visualPosTargetEl.textContent = 'Chưa có câu phụ đề để định vị';
                return;
            }

            if (visualPosTargetEl) {
                var scopeNote = (session.scope === 'batch' || session.scope === 'track')
                    ? ' (chỉ di chuyển riêng câu này, không đổi toàn tệp/chọn hàng loạt)'
                    : ' (di chuyển riêng câu này)';
                visualPosTargetEl.textContent = 'Câu #' + (cueIdx + 1) + scopeNote;
            }

            var geom = resolveLiveVideoContentGeometry();
            vp.lastGeometry = geom;
            vp.geometryValid = Boolean(geom && geom.width > 0 && geom.height > 0);
            if (vp.dragging && (!vp.geometryValid || !isActiveDragTargetValid(st) || !isDragGeometryCompatible(vp.dragGeometry, geom))) {
                cancelVisualDrag({ skipOverlaySync: true });
            }
            if (posFrameEl) {
                posFrameEl.classList.toggle('is-disabled', !vp.geometryValid);
                if (vp.geometryValid) {
                    posFrameEl.style.left = Math.round(geom.left) + 'px';
                    posFrameEl.style.top = Math.round(geom.top) + 'px';
                    posFrameEl.style.width = Math.max(1, Math.round(geom.width)) + 'px';
                    posFrameEl.style.height = Math.max(1, Math.round(geom.height)) + 'px';
                }
            }
            if (visualPosWarnEl) {
                if (!vp.geometryValid) {
                    visualPosWarnEl.style.display = 'inline';
                    visualPosWarnEl.textContent = 'Chưa xác định kích thước khung hình video — hãy chờ nạp video hoặc nhập tọa độ số.';
                } else {
                    visualPosWarnEl.style.display = 'none';
                    visualPosWarnEl.textContent = '';
                }
            }

            // Show convenience seek button if selected cue is not active at current playhead (never alters cue timing)
            var curSec = (videoEl && typeof videoEl.currentTime === 'number' && Number.isFinite(videoEl.currentTime))
                ? videoEl.currentTime
                : -1;
            var curMs = curSec >= 0 ? curSec * 1000 : -1;
            var selectedIsVisibleNow = curMs >= cue.startMs && curMs <= cue.endMs;
            if (visualPosSeekCueBtn) {
                visualPosSeekCueBtn.style.display = selectedIsVisibleNow ? 'none' : 'inline-flex';
            }

            var effP = session.studio.getEffectiveCuePlacement(cue.cueKey);
            var dispX = (vp.dragging && vp.draftX != null) ? vp.draftX : (effP.position != null ? effP.position : 50);
            var dispY = (vp.dragging && vp.draftY != null) ? vp.draftY : (effP.line != null ? effP.line : 88);
            var dispW = effP.size != null ? effP.size : 88;
            var liveLayerBounds = null;
            var overlapKeys = [];
            if (vp.geometryValid && session.layerMode === 'independent' && session.layerRenderer) {
                if (!vp.dragging) {
                    session.layerRenderer.setGeometry(geom);
                    session.layerRenderer.renderAtTime(curSec >= 0 ? curSec : 0, false);
                }
                liveLayerBounds = session.layerRenderer.getRenderedCueBounds(cue.cueKey);
                overlapKeys = session.layerRenderer.findOverlappingActiveCueKeys(cue.cueKey);
            }
            vp.overlappingActiveCueKeys = overlapKeys;
            if (visualPosCycleLayerBtn) {
                if (overlapKeys.length >= 2) {
                    var activePos = overlapKeys.indexOf(cue.cueKey);
                    visualPosCycleLayerBtn.style.display = 'inline-flex';
                    visualPosCycleLayerBtn.textContent = 'Chuyển lớp chồng (' + (activePos >= 0 ? (activePos + 1) : 1) + '/' + overlapKeys.length + ')';
                } else {
                    visualPosCycleLayerBtn.style.display = 'none';
                }
            }
            var handleMetrics = (vp.geometryValid && !liveLayerBounds)
                ? measureCueHandleDimensions(cue, st, effP, geom)
                : (vp.geometryValid ? measureCueHandleDimensions(cue, st, effP, geom) : null);
            vp.handleMetrics = handleMetrics;
            if (posHandleEl) {
                posHandleEl.style.display = vp.geometryValid ? 'block' : 'none';
                posHandleEl.classList.toggle('is-dragging', !!vp.dragging);
            }
            applyHandleVisualPosition(dispX, dispY, dispW, effP, cueIdx + 1, handleMetrics, geom, liveLayerBounds);

            // Render non-interactive peer markers for OTHER simultaneous active cues at playhead
            if (posPeerLayerEl) {
                posPeerLayerEl.replaceChildren();
                if (vp.geometryValid && curSec >= 0 && EditingCore && typeof EditingCore.findActiveCuesAtTime === 'function') {
                    var activePeers = EditingCore.findActiveCuesAtTime(st.cues, curSec);
                    for (var ap = 0; ap < activePeers.length; ap++) {
                        if (activePeers[ap].cueKey === cue.cueKey) continue;
                        var peerP = session.studio.getEffectiveCuePlacement(activePeers[ap].cueKey);
                        var pX = peerP.position != null ? peerP.position : 50;
                        var pY = peerP.line != null ? peerP.line : 88;
                        var peerAnchor = resolveVisualAnchorTransform(peerP);
                        var marker = doc.createElement('div');
                        marker.className = 'vtt-fmt-pos-peer-marker';
                        marker.setAttribute('data-peer-cue-key', activePeers[ap].cueKey);
                        marker.style.left = pX + '%';
                        marker.style.top = pY + '%';
                        marker.style.transform = 'translate(' + peerAnchor.tx + ', ' + peerAnchor.ty + ')';
                        marker.textContent = '#' + (activePeers[ap].index + 1);
                        posPeerLayerEl.appendChild(marker);
                    }
                }
            }
        }

        function setVisualPositioningEnabled(enabled) {
            var next = Boolean(enabled);
            if (!next && session.visualPositioning.dragging) {
                cancelVisualDrag();
            }
            session.visualPositioning.enabled = next;
            syncVisualPositionOverlay();
        }

        function releaseDragPointerCapture(pointerId) {
            if (posFrameEl && pointerId != null && typeof posFrameEl.releasePointerCapture === 'function') {
                try { posFrameEl.releasePointerCapture(pointerId); } catch (_) {}
            }
        }

        function cycleOverlappingLayer(pointClientX, pointClientY) {
            if (!session.open || !session.studio || session.mode === 'preview' || session.saving
                || session.layerMode !== 'independent' || !session.layerRenderer) {
                return { ok: false, cycled: false };
            }
            var st = session.studio.getState();
            var keys = (Number.isFinite(pointClientX) && Number.isFinite(pointClientY))
                ? session.layerRenderer.findActiveCueKeysAtPoint(pointClientX, pointClientY)
                : [];
            if (keys.length < 2 && st.selectedCueKey) {
                keys = session.layerRenderer.findOverlappingActiveCueKeys(st.selectedCueKey);
            }
            if (keys.length < 2) {
                return { ok: false, cycled: false, candidates: keys };
            }
            var curIdx = st.selectedCueKey ? keys.indexOf(st.selectedCueKey) : -1;
            var nextKey = keys[(curIdx + 1) % keys.length];
            if (!nextKey || nextKey === st.selectedCueKey) {
                return { ok: false, cycled: false, candidates: keys };
            }
            var flushRes = flushPendingEditorInputs({ discardInvalid: true });
            if (flushRes.discardedInvalid) {
                showBanner('warning', 'Chỉnh sửa không hợp lệ ở câu trước chưa được áp dụng; dữ liệu hợp lệ trước đó vẫn được giữ nguyên.');
            }
            session.studio.selectCueByKey(nextKey);
            clearDraftFlags();
            syncFromStudio();
            ensureSelectedCueInWindow();
            syncControlsFromState();
            syncEditorInputsFromSelectedCue(true);
            renderCueList({ skipAutoScroll: true });
            syncVisualPositionOverlay();
            return { ok: true, cycled: true, selectedCueKey: nextKey, candidates: keys };
        }

        function cancelVisualDrag(cancelOpts) {
            cancelOpts = cancelOpts || {};
            var vp = session.visualPositioning;
            if (!vp.dragging) return false;
            var pid = vp.dragPointerId;
            var prevDragCueKey = vp.dragCueKey;
            vp.dragging = false;
            vp.dragCueKey = null;
            vp.dragSessionId = null;
            vp.dragStudio = null;
            vp.dragEditRevision = null;
            vp.dragGeometry = null;
            vp.dragEffPlacement = null;
            vp.dragHandleMetrics = null;
            vp.dragFrameSize = null;
            vp.dragCueDisplayNum = 0;
            vp.dragPointerId = null;
            vp.startX = null;
            vp.startY = null;
            vp.draftX = null;
            vp.draftY = null;
            vp.anchorOffsetX = 0;
            vp.anchorOffsetY = 0;
            vp.hasMoved = false;
            if (posHandleEl) posHandleEl.classList.remove('is-dragging');
            releaseDragPointerCapture(pid);
            if (session.layerMode === 'independent' && session.layerRenderer && prevDragCueKey) {
                session.layerRenderer.clearTransientCuePosition(prevDragCueKey);
            }
            if (!cancelOpts.skipOverlaySync) {
                syncVisualPositionOverlay();
            }
            return true;
        }

        function startVisualDrag(ev) {
            var vp = session.visualPositioning;
            if (!vp.enabled || !session.open || !session.studio || session.saving || session.mode === 'preview'
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return;
            }
            if (ev && typeof ev.button === 'number' && ev.button !== 0) {
                return;
            }
            // Alt+Click deterministically cycles overlapping cues under the cursor without moving any cue
            if (ev && ev.altKey && session.layerMode === 'independent' && session.layerRenderer) {
                if (typeof ev.preventDefault === 'function') ev.preventDefault();
                if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
                cycleOverlappingLayer(ev.clientX, ev.clientY);
                return;
            }
            var st = session.studio.getState();
            var liveGeom = resolveLiveVideoContentGeometry();
            vp.lastGeometry = liveGeom;
            vp.geometryValid = Boolean(liveGeom && liveGeom.width > 0 && liveGeom.height > 0);
            if (!st.selectedCue || !vp.geometryValid || !posFrameEl) return;
            var frameRect = (typeof posFrameEl.getBoundingClientRect === 'function')
                ? posFrameEl.getBoundingClientRect()
                : null;
            if (!frameRect || !(frameRect.width > 0) || !(frameRect.height > 0)) {
                return;
            }
            if (ev && typeof ev.preventDefault === 'function') ev.preventDefault();
            if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();

            var effP = session.studio.getEffectiveCuePlacement(st.selectedCue.cueKey);
            var startX = effP.position != null ? effP.position : 50;
            var startY = effP.line != null ? effP.line : 88;
            var anchorClientX = frameRect.left + (startX / 100) * frameRect.width;
            var anchorClientY = frameRect.top + (startY / 100) * frameRect.height;

            vp.dragging = true;
            vp.dragCueKey = st.selectedCue.cueKey;
            vp.dragSessionId = session.sessionId;
            vp.dragStudio = session.studio;
            vp.dragEditRevision = session.editRevision;
            vp.dragGeometry = {
                left: liveGeom.left,
                top: liveGeom.top,
                width: liveGeom.width,
                height: liveGeom.height
            };
            vp.dragCueDisplayNum = st.selectedCueIndex + 1;
            vp.dragEffPlacement = effP;
            vp.dragFrameSize = { width: liveGeom.width, height: liveGeom.height };
            vp.dragHandleMetrics = measureCueHandleDimensions(st.selectedCue, st, effP, liveGeom);
            vp.handleMetrics = vp.dragHandleMetrics;
            vp.dragPointerId = (ev && ev.pointerId !== undefined) ? ev.pointerId : null;
            vp.startX = startX;
            vp.startY = startY;
            vp.draftX = startX;
            vp.draftY = startY;
            vp.hasMoved = false;

            var clickedHandle = Boolean(ev && posHandleEl && (ev.target === posHandleEl
                || (typeof posHandleEl.contains === 'function' && ev.target && posHandleEl.contains(ev.target))));
            if (clickedHandle && ev && Number.isFinite(ev.clientX) && Number.isFinite(ev.clientY)) {
                vp.anchorOffsetX = anchorClientX - ev.clientX;
                vp.anchorOffsetY = anchorClientY - ev.clientY;
            } else {
                vp.anchorOffsetX = 0;
                vp.anchorOffsetY = 0;
                if (ev && Number.isFinite(ev.clientX) && Number.isFinite(ev.clientY)) {
                    var directPos = computePointerPercentInVideoRect(ev.clientX, ev.clientY, frameRect, vp.snapGuides);
                    if (directPos) {
                        vp.draftX = directPos.x;
                        vp.draftY = directPos.y;
                        vp.hasMoved = (Math.abs(directPos.x - startX) >= 0.1 || Math.abs(directPos.y - startY) >= 0.1);
                    }
                }
            }

            if (posFrameEl && vp.dragPointerId != null && typeof posFrameEl.setPointerCapture === 'function') {
                try { posFrameEl.setPointerCapture(vp.dragPointerId); } catch (_) {}
            }
            suspendPlaybackFollow('editing');
            if (posHandleEl) posHandleEl.classList.add('is-dragging');
            var startLiveBounds = null;
            if (session.layerMode === 'independent' && session.layerRenderer) {
                if (vp.hasMoved) {
                    session.layerRenderer.setTransientCuePosition(vp.dragCueKey, vp.draftX, vp.draftY, effP);
                }
                startLiveBounds = session.layerRenderer.getRenderedCueBounds(vp.dragCueKey);
            }
            applyHandleVisualPosition(vp.draftX, vp.draftY, effP.size != null ? effP.size : 88, effP, st.selectedCueIndex + 1, vp.dragHandleMetrics, vp.dragFrameSize, startLiveBounds);
        }

        function moveVisualDrag(ev) {
            var vp = session.visualPositioning;
            if (!vp.dragging || !posFrameEl) return;
            if (vp.dragPointerId != null && ev && ev.pointerId !== undefined && ev.pointerId !== vp.dragPointerId) {
                return;
            }
            if (!isActiveDragTargetValid()) {
                cancelVisualDrag();
                return;
            }
            var liveGeom = resolveLiveVideoContentGeometry();
            if (!isDragGeometryCompatible(vp.dragGeometry, liveGeom)) {
                cancelVisualDrag();
                return;
            }
            var frameRect = (typeof posFrameEl.getBoundingClientRect === 'function')
                ? posFrameEl.getBoundingClientRect()
                : null;
            if (!frameRect || !(frameRect.width > 0) || !(frameRect.height > 0)) {
                cancelVisualDrag();
                return;
            }
            if (ev && typeof ev.preventDefault === 'function') ev.preventDefault();
            var computed = computePointerPercentInVideoRect(
                ev.clientX + vp.anchorOffsetX,
                ev.clientY + vp.anchorOffsetY,
                frameRect,
                vp.snapGuides
            );
            if (!computed) return;
            vp.pointerMoveCount++;
            vp.draftX = computed.x;
            vp.draftY = computed.y;
            if (Math.abs(computed.x - vp.startX) >= 0.1 || Math.abs(computed.y - vp.startY) >= 0.1) {
                vp.hasMoved = true;
            }
            // Lightweight O(1) visual-only update during pointermove: moves the actual rendered
            // subtitle layer & handle with ZERO text measurement, ZERO getState(), ZERO serialization,
            // ZERO Undo entry, and ZERO IndexedDB write!
            var cachedP = vp.dragEffPlacement || {};
            var liveMovedBounds = null;
            if (session.layerMode === 'independent' && session.layerRenderer && vp.dragCueKey) {
                session.layerRenderer.setTransientCuePosition(vp.dragCueKey, vp.draftX, vp.draftY, cachedP);
                liveMovedBounds = session.layerRenderer.getRenderedCueBounds(vp.dragCueKey);
            }
            applyHandleVisualPosition(vp.draftX, vp.draftY, cachedP.size != null ? cachedP.size : 88, cachedP, vp.dragCueDisplayNum || 1, vp.dragHandleMetrics, vp.dragFrameSize, liveMovedBounds);
        }

        function finishVisualDrag(ev) {
            var vp = session.visualPositioning;
            if (!vp.dragging) return;
            if (vp.dragPointerId != null && ev && ev.pointerId !== undefined && ev.pointerId !== vp.dragPointerId) {
                return;
            }
            var targetCueKey = vp.dragCueKey;
            var dragGeom = vp.dragGeometry;
            var finalX = vp.draftX;
            var finalY = vp.draftY;
            var didMove = vp.hasMoved && (finalX !== vp.startX || finalY !== vp.startY);
            var targetValid = isActiveDragTargetValid(session.studio ? session.studio.getState() : null);
            var liveGeom = resolveLiveVideoContentGeometry();
            var frameRect = (posFrameEl && typeof posFrameEl.getBoundingClientRect === 'function')
                ? posFrameEl.getBoundingClientRect()
                : null;
            var geomStillValid = Boolean(
                vp.geometryValid
                && isDragGeometryCompatible(dragGeom, liveGeom)
                && frameRect
                && frameRect.width > 0
                && frameRect.height > 0
            );
            var pid = vp.dragPointerId;

            vp.dragging = false;
            vp.dragCueKey = null;
            vp.dragSessionId = null;
            vp.dragStudio = null;
            vp.dragEditRevision = null;
            vp.dragGeometry = null;
            vp.dragEffPlacement = null;
            vp.dragHandleMetrics = null;
            vp.dragFrameSize = null;
            vp.dragCueDisplayNum = 0;
            vp.dragPointerId = null;
            vp.startX = null;
            vp.startY = null;
            vp.draftX = null;
            vp.draftY = null;
            vp.anchorOffsetX = 0;
            vp.anchorOffsetY = 0;
            vp.hasMoved = false;
            if (posHandleEl) posHandleEl.classList.remove('is-dragging');
            releaseDragPointerCapture(pid);

            if (!didMove || !targetValid || !geomStillValid || !session.studio || !targetCueKey) {
                if (session.layerMode === 'independent' && session.layerRenderer && targetCueKey) {
                    session.layerRenderer.clearTransientCuePosition(targetCueKey);
                }
                syncVisualPositionOverlay();
                return;
            }

            // Preserve authoritative effective anchors (imported, inherited, or per-cue) on coordinate-only drag.
            var effP = session.studio.getEffectiveCuePlacement(targetCueKey);
            var preservedLineAlign = effP.lineAlign || 'end';
            var preservedPositionAlign = effP.positionAlign || null;

            var res = session.studio.updatePlacement('cue', targetCueKey, function (p) {
                p.preset = 'custom';
                p.position = finalX;
                p.line = finalY;
                p.lineAlign = preservedLineAlign;
                if (preservedPositionAlign) {
                    p.positionAlign = preservedPositionAlign;
                }
            });
            if (res && res.ok && res.changed) {
                vp.committedDragCount++;
                session.editRevision++;
                setPlacementError('');
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            } else {
                if (session.layerMode === 'independent' && session.layerRenderer) {
                    session.layerRenderer.clearTransientCuePosition(targetCueKey);
                }
                syncVisualPositionOverlay();
            }
        }

        function onPosFramePointerCancel() {
            cancelVisualDrag();
        }
        function onPosFrameLostCapture() {
            if (session.visualPositioning.dragging) {
                cancelVisualDrag();
            }
        }
        function onPosHandleKeyDown(ev) {
            if (!session.open || !session.studio || !session.visualPositioning.enabled || session.saving || session.mode === 'preview') {
                return;
            }
            var key = ev.key;
            if (key === 'Escape' && session.visualPositioning.dragging) {
                ev.preventDefault();
                cancelVisualDrag();
                return;
            }
            var dx = 0;
            var dy = 0;
            var step = ev.shiftKey ? 5 : (ev.altKey ? 0.5 : 1);
            if (key === 'ArrowLeft') dx = -step;
            else if (key === 'ArrowRight') dx = step;
            else if (key === 'ArrowUp') dy = -step;
            else if (key === 'ArrowDown') dy = step;
            else return;

            ev.preventDefault();
            if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
            var st = session.studio.getState();
            if (!st.selectedCue) return;
            var effP = session.studio.getEffectiveCuePlacement(st.selectedCue.cueKey);
            var curX = effP.position != null ? effP.position : 50;
            var curY = effP.line != null ? effP.line : 88;
            var nextX = Core.normalizeDecimalPercent(curX + dx, 0, 100, curX);
            var nextY = Core.normalizeDecimalPercent(curY + dy, 0, 100, curY);
            var preservedLineAlign = effP.lineAlign || 'end';
            var preservedPositionAlign = effP.positionAlign || null;
            var res = session.studio.updatePlacement('cue', st.selectedCue.cueKey, function (p) {
                p.preset = 'custom';
                p.position = nextX;
                p.line = nextY;
                p.lineAlign = preservedLineAlign;
                if (preservedPositionAlign) {
                    p.positionAlign = preservedPositionAlign;
                }
            });
            if (res && res.ok && res.changed) {
                session.editRevision++;
                setPlacementError('');
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
        }

        if (visualPosToggleBtn) {
            visualPosToggleBtn.addEventListener('click', function () {
                setVisualPositioningEnabled(!session.visualPositioning.enabled);
            });
        }
        if (posSnapToggle) {
            posSnapToggle.addEventListener('change', function () {
                session.visualPositioning.snapGuides = !!posSnapToggle.checked;
                syncVisualPositionOverlay();
            });
        }
        if (visualPosSeekCueBtn) {
            visualPosSeekCueBtn.addEventListener('click', function () {
                if (!session.studio) return;
                var cue = session.studio.getState().selectedCue;
                if (cue) {
                    seekPreviewToCue(cue);
                    syncVisualPositionOverlay();
                }
            });
        }
        function onCycleLayerBtnClick() {
            cycleOverlappingLayer();
        }
        if (visualPosCycleLayerBtn) {
            visualPosCycleLayerBtn.addEventListener('click', onCycleLayerBtnClick);
        }
        if (LayerRendererApi && typeof LayerRendererApi.createSubtitleLayerRenderer === 'function' && subtitleLayerStageEl) {
            session.layerRenderer = LayerRendererApi.createSubtitleLayerRenderer({
                stageEl: subtitleLayerStageEl,
                videoEl: videoEl,
                doc: doc,
                win: win,
                FormatterCore: Core,
                getGeometry: resolveLiveVideoContentGeometry,
                onActiveCuesChange: function () {
                    if (session.open && !session.visualPositioning.dragging && session.visualPositioning.enabled) {
                        syncVisualPositionOverlay();
                    }
                }
            });
        }
        if (posFrameEl) {
            posFrameEl.addEventListener('pointerdown', startVisualDrag);
            posFrameEl.addEventListener('pointermove', moveVisualDrag);
            posFrameEl.addEventListener('pointerup', finishVisualDrag);
            posFrameEl.addEventListener('pointercancel', onPosFramePointerCancel);
            posFrameEl.addEventListener('lostpointercapture', onPosFrameLostCapture);
        }
        if (posHandleEl) {
            posHandleEl.addEventListener('keydown', onPosHandleKeyDown);
        }

        function applyQuickAnchor(anchorId) {
            if (!session.studio || session.saving || session.mode === 'preview'
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return { ok: false };
            }
            var st = session.studio.getState();
            var target = session.scope === 'batch' ? st.selectedCueKeys : st.selectedCueKey;
            var res = session.studio.applyQuickAnchorPreset(session.scope, target, anchorId);
            if (!res || !res.ok) {
                if (res && res.error) setPlacementError(res.error);
                return res || { ok: false };
            }
            setPlacementError('');
            if (res.changed !== false) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(false);
                scheduleDraftAutosave();
            }
            return res;
        }

        if (quickAnchorsEl) {
            var anchorBtns = quickAnchorsEl.querySelectorAll('[data-quick-anchor]');
            for (var ab = 0; ab < anchorBtns.length; ab++) {
                (function (btn) {
                    btn.addEventListener('click', function () {
                        applyQuickAnchor(btn.getAttribute('data-quick-anchor'));
                    });
                })(anchorBtns[ab]);
            }
        }

        function commitNumericPlacementInput(field, rawValue, minVal, maxVal, labelVi) {
            var trimmed = String(rawValue == null ? '' : rawValue).trim();
            if (trimmed === '') {
                setPlacementError('');
                syncControlsFromState();
                return false;
            }
            var parsed = Number(trimmed);
            if (!Number.isFinite(parsed) || parsed < minVal || parsed > maxVal) {
                setPlacementError(labelVi + ' phải nằm trong khoảng ' + minVal + '–' + maxVal + '%.');
                return false;
            }
            var clean = Core.normalizeDecimalPercent(parsed, minVal, maxVal, minVal);
            setPlacementError('');
            mutatePlacement(function (p) {
                var prevPreset = p.preset;
                p.preset = 'custom';
                p[field] = clean;
                if (field === 'line' && (!p.lineAlign || prevPreset === 'top' || prevPreset === 'middle')) {
                    p.lineAlign = clean <= 25 ? 'start' : 'end';
                }
            }, false);
            return true;
        }

        if (placementPresetSelect) placementPresetSelect.addEventListener('change', function () {
            var presetKey = placementPresetSelect.value;
            if (presetKey === '__mixed__') return;
            var preset = Core.PLACEMENT_PRESETS[presetKey];
            setPlacementError('');
            mutatePlacement(function (p) {
                if (preset) {
                    p.preset = preset.id;
                    p.line = preset.line;
                    p.lineAlign = preset.lineAlign != null ? preset.lineAlign : null;
                    p.position = preset.position;
                    p.positionAlign = preset.positionAlign != null ? preset.positionAlign : null;
                    p.align = preset.align;
                    p.size = preset.size;
                } else {
                    p.preset = 'custom';
                }
            }, false);
        });
        if (lineRange) {
            lineRange.addEventListener('input', function () {
                var nextLine = Core.normalizeDecimalPercent(parseFloat(lineRange.value), 0, 100, 88);
                setPlacementError('');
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
        if (lineNumInput) {
            lineNumInput.addEventListener('change', function () {
                commitNumericPlacementInput('line', lineNumInput.value, 0, 100, 'Vị trí dọc Y (line)');
            });
        }
        if (lineAlignSelect) lineAlignSelect.addEventListener('change', function () {
            if (lineAlignSelect.value === '__mixed__') return;
            var selectedAlign = lineAlignSelect.value || null;
            setPlacementError('');
            mutatePlacement(function (p, draft, targetCueKey) {
                p.preset = 'custom';
                p.lineAlign = selectedAlign;
                if (selectedAlign && p.line == null) {
                    var hasExistingLineSetting = false;
                    var cuesArr = (draft && Array.isArray(draft.cues)) ? draft.cues : [];
                    var lookupKey = targetCueKey || (session.scope === 'cue' ? session.selectedCueKey : null);
                    if (lookupKey) {
                        var selCue = cuesArr.find(function (c) { return c.cueKey === lookupKey; });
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
                var nextPos = Core.normalizeDecimalPercent(parseFloat(positionRange.value), 0, 100, 50);
                setPlacementError('');
                mutatePlacement(function (p) { p.preset = 'custom'; p.position = nextPos; }, true, 'placement:position:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            positionRange.addEventListener('change', commitSliderGesture);
        }
        if (positionNumInput) {
            positionNumInput.addEventListener('change', function () {
                commitNumericPlacementInput('position', positionNumInput.value, 0, 100, 'Vị trí ngang X (position)');
            });
        }
        if (positionAlignSelect) {
            positionAlignSelect.addEventListener('change', function () {
                if (positionAlignSelect.value === '__mixed__') return;
                var selectedPosAlign = positionAlignSelect.value || null;
                setPlacementError('');
                mutatePlacement(function (p, draft, targetCueKey) {
                    p.preset = 'custom';
                    p.positionAlign = selectedPosAlign;
                    if (selectedPosAlign && p.position == null) {
                        var hasExistingPos = false;
                        var cuesArr = (draft && Array.isArray(draft.cues)) ? draft.cues : [];
                        var lookupKey = targetCueKey || (session.scope === 'cue' ? session.selectedCueKey : null);
                        if (lookupKey) {
                            var selCue = cuesArr.find(function (c) { return c.cueKey === lookupKey; });
                            hasExistingPos = Boolean(selCue && selCue.settingsMap && selCue.settingsMap.position);
                        } else {
                            hasExistingPos = cuesArr.some(function (c) {
                                return Boolean(c.settingsMap && c.settingsMap.position);
                            });
                        }
                        if (!hasExistingPos) {
                            p.position = selectedPosAlign === 'line-left' ? 0 : (selectedPosAlign === 'line-right' ? 100 : 50);
                        }
                    }
                }, false);
            });
        }
        if (widthRange) {
            widthRange.addEventListener('input', function () {
                var nextW = Core.normalizeDecimalPercent(parseFloat(widthRange.value), 1, 100, 88);
                setPlacementError('');
                mutatePlacement(function (p) { p.preset = 'custom'; p.size = nextW; }, true, 'placement:size:' + session.scope + ':' + (session.selectedCueKey || 'track'));
            });
            widthRange.addEventListener('change', commitSliderGesture);
        }
        if (widthNumInput) {
            widthNumInput.addEventListener('change', function () {
                commitNumericPlacementInput('size', widthNumInput.value, 1, 100, 'Độ rộng hộp (size)');
            });
        }
        if (alignSelect) alignSelect.addEventListener('change', function () {
            if (alignSelect.value === '__mixed__') return;
            setPlacementError('');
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
            cancelVisualDrag({ skipOverlaySync: true });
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
                        var importFallbackNotice = buildLayerFallbackNotice(session.layerEligibility);
                        showBanner(
                            importFallbackNotice ? 'info' : 'success',
                            'Đã nhập tệp "' + file.name + '" (' + parsed.cues.length + ' câu). Chưa ghi lên máy chủ cho tới khi nhấn Lưu.'
                                + (importFallbackNotice ? (' ' + importFallbackNotice) : '')
                        );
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

        // =====================================================================
        // H6: Reusable Named Style Presets (Account-Scoped, Independent of Drafts)
        // =====================================================================

        function hasAuthenticatedPresetScope() {
            return Boolean(
                PresetStore
                && presetStore
                && PresetStore.normalizeScopeToken(scopeAccountId)
            );
        }

        function setUserPresetStatus(msg, isError) {
            session.presets.lastError = isError ? (msg || '') : '';
            if (!userPresetStatusEl) return;
            if (!msg) {
                userPresetStatusEl.style.display = 'none';
                userPresetStatusEl.textContent = '';
                return;
            }
            userPresetStatusEl.style.display = 'block';
            userPresetStatusEl.style.color = isError ? '#b91c1c' : '#374151';
            userPresetStatusEl.textContent = msg;
        }

        function setEditingPresetMode(preset) {
            if (!preset) {
                session.presets.editingPresetId = null;
                if (updatePresetBtn) updatePresetBtn.style.display = 'none';
                if (cancelEditPresetBtn) cancelEditPresetBtn.style.display = 'none';
                if (saveNewPresetBtn) saveNewPresetBtn.style.display = '';
                return;
            }
            session.presets.editingPresetId = preset.presetId;
            if (userPresetNameInput) userPresetNameInput.value = preset.name;
            if (updatePresetBtn) updatePresetBtn.style.display = '';
            if (cancelEditPresetBtn) cancelEditPresetBtn.style.display = '';
            if (saveNewPresetBtn) saveNewPresetBtn.style.display = 'none';
            setUserPresetStatus('Đang sửa mẫu "' + preset.name + '". Điều chỉnh kiểu/vị trí phía dưới rồi nhấn "Cập nhật mẫu đang sửa".', false);
            renderUserPresetList();
        }

        function captureFormattingForUserPreset() {
            if (!session.studio) {
                return { ok: false, error: 'Chưa nạp tài liệu phụ đề để trích xuất mẫu định dạng.' };
            }
            var st = session.studio.getState();
            if (session.scope === 'batch' && st.selectedCueKeys && st.selectedCueKeys.length > 0) {
                var summary = session.studio.computeSelectionFormattingSummary(st.selectedCueKeys);
                if (summary.hasAnyMixed) {
                    var sourceMode = (userPresetCaptureSource && userPresetCaptureSource.value) || 'primary';
                    if (sourceMode === 'uniform') {
                        var uStyle = Object.keys(summary.uniformStyle).length > 0 ? summary.uniformStyle : null;
                        var uPlace = Object.keys(summary.uniformPlacement).length > 0 ? summary.uniformPlacement : null;
                        var uEffect = (summary.uniformEffect && Object.keys(summary.uniformEffect).length > 0) ? summary.uniformEffect : null;
                        if (!uStyle && !uPlace && !uEffect) {
                            return {
                                ok: false,
                                error: 'Các câu đã chọn có tất cả thuộc tính khác nhau. Hãy chọn "Lấy từ câu chính đang chọn" để lưu mẫu rõ ràng.'
                            };
                        }
                        return { ok: true, style: uStyle, placement: uPlace, effect: uEffect };
                    }
                    // Explicitly capture from unambiguous primary cue (including imported WebVTT placement & effect)!
                    var primaryKey = st.selectedCueKey;
                    var resolvedPrimaryStyle = (typeof session.studio.getEffectiveCueStyle === 'function')
                        ? session.studio.getEffectiveCueStyle(primaryKey)
                        : Object.assign({}, st.formattingState.trackStyle || Core.createDefaultStyle(), ((primaryKey && st.formattingState.cueOverridesByKey && st.formattingState.cueOverridesByKey[primaryKey] && st.formattingState.cueOverridesByKey[primaryKey].style) || {}));
                    var resolvedPrimaryPlacement = (typeof session.studio.getEffectiveCuePlacement === 'function')
                        ? session.studio.getEffectiveCuePlacement(primaryKey)
                        : Object.assign({}, st.formattingState.trackPlacement || Core.createDefaultPlacement(), ((primaryKey && st.formattingState.cueOverridesByKey && st.formattingState.cueOverridesByKey[primaryKey] && st.formattingState.cueOverridesByKey[primaryKey].placement) || {}));
                    var resolvedPrimaryEffRaw = (typeof session.studio.getEffectiveCueEffect === 'function')
                        ? session.studio.getEffectiveCueEffect(primaryKey)
                        : { fadeInMs: 0, fadeOutMs: 0 };
                    return {
                        ok: true,
                        style: resolvedPrimaryStyle,
                        placement: resolvedPrimaryPlacement,
                        effect: { fadeInMs: resolvedPrimaryEffRaw.fadeInMs, fadeOutMs: resolvedPrimaryEffRaw.fadeOutMs }
                    };
                }
                return {
                    ok: true,
                    style: Object.assign({}, summary.uniformStyle),
                    placement: Object.assign({}, summary.uniformPlacement),
                    effect: summary.uniformEffect ? Object.assign({}, summary.uniformEffect) : { fadeInMs: 0, fadeOutMs: 0 }
                };
            }
            var effTarget = getEditableEffectTarget();
            return {
                ok: true,
                style: Object.assign({}, getEditableStyleTarget()),
                placement: Object.assign({}, getEditablePlacementTarget()),
                effect: { fadeInMs: effTarget.fadeInMs, fadeOutMs: effTarget.fadeOutMs }
            };
        }

        function handleApplyUserPreset(preset) {
            if (!preset || !session.studio || session.mode === 'preview' || session.saving
                || (session.sourceDoc && session.sourceDoc.hasUnsupportedConstructs)) {
                return { ok: false };
            }
            var st = session.studio.getState();
            var snapshot = {
                style: preset.style || null,
                placement: preset.placement || null,
                effect: preset.effect || null
            };
            var res;
            if (session.scope === 'batch' && st.selectedCueKeys && st.selectedCueKeys.length > 0) {
                res = session.studio.batchApplyStylePreset(st.selectedCueKeys, snapshot);
            } else if (session.scope === 'cue' && st.selectedCueKey) {
                res = session.studio.batchApplyStylePreset([st.selectedCueKey], snapshot);
            } else {
                res = session.studio.applyTrackStylePreset(snapshot);
            }
            if (!res || !res.ok) {
                if (res && res.error) showBanner('error', res.error);
                return res || { ok: false };
            }
            if (res.changed !== false) {
                session.editRevision++;
                syncFromStudio();
                syncControlsFromState();
                refreshPreviewAndMeta(true);
                scheduleDraftAutosave();
                showBanner('info', 'Đã áp dụng mẫu "' + preset.name + '" (' + (session.scope === 'batch' ? (st.selectedCueKeys.length + ' câu') : (session.scope === 'cue' ? 'câu đang chọn' : 'toàn bộ tệp')) + ').');
            }
            return res;
        }

        function renderUserPresetList() {
            if (!userPresetListEl) return;
            userPresetListEl.replaceChildren();
            var items = session.presets.items || [];
            if (presetExportBtn) presetExportBtn.disabled = (session.mode === 'preview') || items.length === 0;
            if (items.length === 0) {
                var empty = doc.createElement('div');
                empty.className = 'hls-subtext';
                empty.textContent = hasAuthenticatedPresetScope()
                    ? 'Chưa có mẫu người dùng nào (vd: Lời thoại, Thơ, Thư pháp, Tên nhân vật). Nhập tên rồi nhấn "Lưu mẫu mới".'
                    : 'Thiếu mã tài khoản xác thực để lưu mẫu định dạng trên thiết bị này.';
                userPresetListEl.appendChild(empty);
                return;
            }
            for (var i = 0; i < items.length; i++) {
                (function (preset) {
                    var row = doc.createElement('div');
                    row.className = 'vtt-fmt-user-preset-item';
                    row.setAttribute('data-user-preset-id', preset.presetId);
                    if (session.presets.editingPresetId === preset.presetId) {
                        row.classList.add('is-editing');
                    }

                    var meta = doc.createElement('div');
                    meta.className = 'vtt-fmt-user-preset-meta';
                    var nameEl = doc.createElement('span');
                    nameEl.className = 'vtt-fmt-user-preset-name';
                    nameEl.textContent = preset.name;
                    meta.appendChild(nameEl);
                    if (preset.description) {
                        var descEl = doc.createElement('span');
                        descEl.className = 'vtt-fmt-small-label';
                        descEl.textContent = preset.description;
                        meta.appendChild(descEl);
                    }
                    row.appendChild(meta);

                    var actions = doc.createElement('div');
                    actions.className = 'vtt-fmt-user-preset-actions';

                    var applyBtn = doc.createElement('button');
                    applyBtn.type = 'button';
                    applyBtn.className = 'admin-primary-button hls-btn-sm vtt-fmt-btn-xs';
                    applyBtn.setAttribute('data-preset-action', 'apply');
                    applyBtn.textContent = 'Áp dụng mẫu';
                    applyBtn.addEventListener('click', function () {
                        handleApplyUserPreset(preset);
                    });
                    actions.appendChild(applyBtn);

                    var editBtn = doc.createElement('button');
                    editBtn.type = 'button';
                    editBtn.className = 'admin-secondary-button hls-btn-sm vtt-fmt-btn-xs';
                    editBtn.setAttribute('data-preset-action', 'edit');
                    editBtn.textContent = 'Sửa';
                    editBtn.addEventListener('click', function () {
                        setEditingPresetMode(preset);
                    });
                    actions.appendChild(editBtn);

                    var renameBtn = doc.createElement('button');
                    renameBtn.type = 'button';
                    renameBtn.className = 'admin-secondary-button hls-btn-sm vtt-fmt-btn-xs';
                    renameBtn.setAttribute('data-preset-action', 'rename');
                    renameBtn.textContent = 'Đổi tên';
                    renameBtn.addEventListener('click', function () {
                        var nextName = (typeof win.prompt === 'function')
                            ? win.prompt('Nhập tên mới cho mẫu định dạng:', preset.name)
                            : null;
                        if (nextName === null || nextName === undefined) return;
                        handleRenameUserPreset(preset.presetId, nextName);
                    });
                    actions.appendChild(renameBtn);

                    var dupBtn = doc.createElement('button');
                    dupBtn.type = 'button';
                    dupBtn.className = 'admin-secondary-button hls-btn-sm vtt-fmt-btn-xs';
                    dupBtn.setAttribute('data-preset-action', 'duplicate');
                    dupBtn.textContent = 'Nhân bản';
                    dupBtn.addEventListener('click', function () {
                        handleDuplicateUserPreset(preset.presetId);
                    });
                    actions.appendChild(dupBtn);

                    var delBtn = doc.createElement('button');
                    delBtn.type = 'button';
                    delBtn.className = 'admin-danger-button hls-btn-sm vtt-fmt-btn-xs';
                    delBtn.setAttribute('data-preset-action', 'delete');
                    delBtn.textContent = 'Xóa mẫu';
                    delBtn.addEventListener('click', function () {
                        handleDeleteUserPreset(preset.presetId);
                    });
                    actions.appendChild(delBtn);

                    row.appendChild(actions);
                    userPresetListEl.appendChild(row);
                })(items[i]);
            }
        }

        function refreshUserPresets(capturedSessionId) {
            var sid = capturedSessionId !== undefined ? capturedSessionId : session.sessionId;
            if (!hasAuthenticatedPresetScope()) {
                session.presets.items = [];
                session.presets.loadedAccountId = null;
                renderUserPresetList();
                return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE', presets: [] });
            }
            return presetStore.listPresets(scopeAccountId).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    session.presets.items = [];
                    setUserPresetStatus((res && res.error) || 'Không thể tải danh sách mẫu định dạng cục bộ.', true);
                    renderUserPresetList();
                    return res;
                }
                session.presets.items = res.presets || [];
                session.presets.loadedAccountId = scopeAccountId;
                if (res.corruptedCount > 0) {
                    setUserPresetStatus('Đã bỏ qua ' + res.corruptedCount + ' bản ghi mẫu bị hỏng trong trình duyệt.', true);
                } else if (!session.presets.editingPresetId) {
                    setUserPresetStatus('', false);
                }
                renderUserPresetList();
                return res;
            });
        }

        function handleSaveNewUserPreset(explicitName, explicitDescription) {
            if (!hasAuthenticatedPresetScope()) {
                var noScopeErr = 'Thiếu mã tài khoản xác thực nên không thể lưu mẫu định dạng cục bộ.';
                setUserPresetStatus(noScopeErr, true);
                return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE', error: noScopeErr });
            }
            var rawName = explicitName !== undefined ? explicitName : (userPresetNameInput ? userPresetNameInput.value : '');
            var captured = captureFormattingForUserPreset();
            if (!captured.ok) {
                setUserPresetStatus(captured.error, true);
                return Promise.resolve({ ok: false, code: 'AMBIGUOUS_MIXED', error: captured.error });
            }
            var sid = session.sessionId;
            return presetStore.savePreset(scopeAccountId, {
                name: rawName,
                description: explicitDescription || '',
                style: captured.style,
                placement: captured.placement,
                effect: captured.effect || null
            }, { allowOverwriteId: false }).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Không thể lưu mẫu định dạng mới.', true);
                    return res;
                }
                if (userPresetNameInput) userPresetNameInput.value = '';
                setEditingPresetMode(null);
                setUserPresetStatus('Đã lưu mẫu "' + res.preset.name + '" dùng lại cho mọi tập phim trên thiết bị này.', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleUpdateUserPreset(presetId, explicitName) {
            var targetId = presetId || session.presets.editingPresetId;
            if (!targetId || !hasAuthenticatedPresetScope()) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: 'Không có mẫu đang chọn để cập nhật.' });
            }
            var existing = (session.presets.items || []).find(function (p) { return p.presetId === targetId; });
            var rawName = explicitName !== undefined
                ? explicitName
                : (userPresetNameInput && userPresetNameInput.value.trim() ? userPresetNameInput.value.trim() : (existing ? existing.name : ''));
            var captured = captureFormattingForUserPreset();
            if (!captured.ok) {
                setUserPresetStatus(captured.error, true);
                return Promise.resolve({ ok: false, code: 'AMBIGUOUS_MIXED', error: captured.error });
            }
            var sid = session.sessionId;
            return presetStore.savePreset(scopeAccountId, {
                presetId: targetId,
                name: rawName,
                description: existing ? existing.description : '',
                style: captured.style,
                placement: captured.placement,
                effect: captured.effect || null,
                createdAt: existing ? existing.createdAt : undefined
            }, { allowOverwriteId: true }).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Không thể cập nhật mẫu định dạng.', true);
                    return res;
                }
                if (userPresetNameInput) userPresetNameInput.value = '';
                setEditingPresetMode(null);
                setUserPresetStatus('Đã cập nhật mẫu "' + res.preset.name + '" (không làm thay đổi các câu đã định dạng trước đó).', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleRenameUserPreset(presetId, newName) {
            if (!hasAuthenticatedPresetScope()) return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE' });
            var sid = session.sessionId;
            return presetStore.renamePreset(scopeAccountId, presetId, newName).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Không thể đổi tên mẫu định dạng.', true);
                    return res;
                }
                setUserPresetStatus('Đã đổi tên mẫu thành "' + res.preset.name + '".', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleDuplicateUserPreset(presetId) {
            if (!hasAuthenticatedPresetScope()) return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE' });
            var sid = session.sessionId;
            return presetStore.duplicatePreset(scopeAccountId, presetId).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Không thể nhân bản mẫu định dạng.', true);
                    return res;
                }
                setUserPresetStatus('Đã nhân bản thành mẫu "' + res.preset.name + '".', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleDeleteUserPreset(presetId) {
            if (!hasAuthenticatedPresetScope()) return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE' });
            var sid = session.sessionId;
            return presetStore.deletePreset(scopeAccountId, presetId).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Không thể xóa mẫu định dạng.', true);
                    return res;
                }
                if (session.presets.editingPresetId === presetId) {
                    setEditingPresetMode(null);
                }
                setUserPresetStatus('Đã xóa mẫu khỏi thư viện cá nhân (các câu đã định dạng trước đó không bị ảnh hưởng).', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleExportUserPresets() {
            if (!PresetStore) {
                setUserPresetStatus('Mô-đun mẫu định dạng chưa sẵn sàng.', true);
                return { ok: false };
            }
            var built = PresetStore.buildPresetBackupEnvelope(session.presets.items || []);
            if (!built || !built.ok) {
                setUserPresetStatus((built && built.error) || 'Không thể xuất bộ mẫu định dạng.', true);
                return built || { ok: false };
            }
            triggerJsonFileDownload(built.jsonText, built.filename);
            setUserPresetStatus('Đã xuất bộ ' + built.count + ' mẫu định dạng (' + Math.ceil(built.byteLength / 1024) + ' KiB).', false);
            return built;
        }

        function handleImportUserPresetsText(rawJsonText, importOpts) {
            importOpts = importOpts || {};
            if (!hasAuthenticatedPresetScope()) {
                var noAcct = 'Thiếu mã tài khoản xác thực nên không thể nhập bộ mẫu định dạng.';
                setUserPresetStatus(noAcct, true);
                return Promise.resolve({ ok: false, code: 'NO_AUTHENTICATED_SCOPE', error: noAcct });
            }
            var sid = session.sessionId;
            var strategy = importOpts.conflictStrategy || 'reject';
            return presetStore.importPresetBackup(scopeAccountId, rawJsonText, { conflictStrategy: strategy }).then(function (res) {
                if (session.open && sid !== session.sessionId) return res;
                if (res && !res.ok && res.code === 'PRESET_CONFLICT' && !importOpts.conflictStrategy) {
                    // Explicit non-silent conflict resolution: ask owner to keep duplicates under new names instead of overwriting!
                    var names = (res.conflicts || []).slice(0, 5).map(function (c) { return c.name; }).join(', ');
                    var dupConfirm = typeof win.confirm === 'function' && win.confirm(
                        res.error + '\nMẫu trùng: ' + names
                        + '\n\nNhấn OK để nhập các mẫu trùng dưới tên mới (không ghi đè mẫu cũ), hoặc Hủy để giữ nguyên thư viện hiện tại.'
                    );
                    if (!dupConfirm) {
                        setUserPresetStatus('Đã hủy nhập bộ mẫu do trùng tên/mã; các mẫu hiện có được giữ nguyên.', true);
                        return res;
                    }
                    return presetStore.importPresetBackup(scopeAccountId, rawJsonText, { conflictStrategy: 'duplicate' }).then(function (dupRes) {
                        if (session.open && sid !== session.sessionId) return dupRes;
                        if (!dupRes || !dupRes.ok) {
                            setUserPresetStatus((dupRes && dupRes.error) || 'Nhập bộ mẫu thất bại.', true);
                            return dupRes;
                        }
                        setUserPresetStatus('Đã nhập ' + dupRes.importedCount + ' mẫu định dạng (tạo tên mới cho mẫu trùng).', false);
                        return refreshUserPresets(sid).then(function () { return dupRes; });
                    });
                }
                if (!res || !res.ok) {
                    setUserPresetStatus((res && res.error) || 'Tệp bộ mẫu định dạng không hợp lệ; các mẫu hiện có được giữ nguyên.', true);
                    return res;
                }
                setUserPresetStatus('Đã nhập thành công ' + res.importedCount + ' mẫu định dạng.', false);
                return refreshUserPresets(sid).then(function () { return res; });
            });
        }

        function handleImportUserPresetsFile(file) {
            if (!file || !PresetStore) return;
            if (file.size > PresetStore.MAX_PRESET_BACKUP_BYTES) {
                setUserPresetStatus('Tệp bộ mẫu vượt quá giới hạn ' + Math.floor(PresetStore.MAX_PRESET_BACKUP_BYTES / 1024) + ' KiB.', true);
                return;
            }
            if (!FileReaderCtor) {
                setUserPresetStatus('Trình duyệt không hỗ trợ đọc tệp bộ mẫu cục bộ.', true);
                return;
            }
            var capturedSessionId = session.sessionId;
            var reader = new FileReaderCtor();
            reader.onload = function () {
                if (!isCurrentSession(capturedSessionId)) return;
                handleImportUserPresetsText(String(reader.result || ''));
            };
            reader.onerror = function () {
                if (!isCurrentSession(capturedSessionId)) return;
                setUserPresetStatus('Không thể đọc tệp bộ mẫu JSON.', true);
            };
            reader.readAsText(file, 'utf-8');
        }

        if (saveNewPresetBtn) {
            saveNewPresetBtn.addEventListener('click', function () {
                handleSaveNewUserPreset();
            });
        }
        if (updatePresetBtn) {
            updatePresetBtn.addEventListener('click', function () {
                handleUpdateUserPreset();
            });
        }
        if (cancelEditPresetBtn) {
            cancelEditPresetBtn.addEventListener('click', function () {
                if (userPresetNameInput) userPresetNameInput.value = '';
                setEditingPresetMode(null);
                setUserPresetStatus('', false);
            });
        }
        if (presetExportBtn) {
            presetExportBtn.addEventListener('click', function () {
                handleExportUserPresets();
            });
        }
        if (presetImportBtn && presetImportInput) {
            presetImportBtn.addEventListener('click', function () {
                presetImportInput.value = '';
                presetImportInput.click();
            });
            presetImportInput.addEventListener('change', function () {
                var file = presetImportInput.files && presetImportInput.files[0];
                presetImportInput.value = '';
                handleImportUserPresetsFile(file);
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
            if (doc && doc.fonts && typeof doc.fonts.removeEventListener === 'function') {
                try { doc.fonts.removeEventListener('loadingdone', onDocumentFontsLoadingDone); } catch (_) {}
            }
            if (doc && typeof doc.removeEventListener === 'function') {
                try { doc.removeEventListener('visibilitychange', onVisibilityChange); } catch (_) {}
                try { doc.removeEventListener('keydown', onDocKeyDown); } catch (_) {}
            }
            if (win && typeof win.removeEventListener === 'function') {
                try { win.removeEventListener('pagehide', onPageHide); } catch (_) {}
            }
            if (videoEl && typeof videoEl.removeEventListener === 'function') {
                try { videoEl.removeEventListener('timeupdate', onVideoTimeUpdate); } catch (_) {}
                try { videoEl.removeEventListener('seeked', onVideoSeeked); } catch (_) {}
                try { videoEl.removeEventListener('loadedmetadata', onVideoGeometryMeta); } catch (_) {}
                try { videoEl.removeEventListener('resize', onVideoGeometryMeta); } catch (_) {}
            }
            if (posFrameEl && typeof posFrameEl.removeEventListener === 'function') {
                try { posFrameEl.removeEventListener('pointerdown', startVisualDrag); } catch (_) {}
                try { posFrameEl.removeEventListener('pointermove', moveVisualDrag); } catch (_) {}
                try { posFrameEl.removeEventListener('pointerup', finishVisualDrag); } catch (_) {}
                try { posFrameEl.removeEventListener('pointercancel', onPosFramePointerCancel); } catch (_) {}
                try { posFrameEl.removeEventListener('lostpointercapture', onPosFrameLostCapture); } catch (_) {}
            }
            if (posHandleEl && typeof posHandleEl.removeEventListener === 'function') {
                try { posHandleEl.removeEventListener('keydown', onPosHandleKeyDown); } catch (_) {}
            }
            if (visualPosCycleLayerBtn && typeof visualPosCycleLayerBtn.removeEventListener === 'function') {
                try { visualPosCycleLayerBtn.removeEventListener('click', onCycleLayerBtnClick); } catch (_) {}
            }
            if (session.layerRenderer && typeof session.layerRenderer.destroy === 'function') {
                session.layerRenderer.destroy();
                session.layerRenderer = null;
            }
            if (cueListEl && typeof cueListEl.removeEventListener === 'function') {
                try { cueListEl.removeEventListener('wheel', onCueListManualPointerOrWheel); } catch (_) {}
                try { cueListEl.removeEventListener('scroll', onCueListScroll); } catch (_) {}
                try { cueListEl.removeEventListener('pointerdown', onCueListManualPointerOrWheel); } catch (_) {}
            }
            if (ownsDraftStore && draftStore && typeof draftStore.close === 'function') {
                draftStore.close();
            }
            if (ownsPresetStore && presetStore && typeof presetStore.close === 'function') {
                presetStore.close();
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
            refreshUserPresets: refreshUserPresets,
            handleSaveNewUserPreset: handleSaveNewUserPreset,
            handleUpdateUserPreset: handleUpdateUserPreset,
            handleApplyUserPreset: handleApplyUserPreset,
            handleRenameUserPreset: handleRenameUserPreset,
            handleDuplicateUserPreset: handleDuplicateUserPreset,
            handleDeleteUserPreset: handleDeleteUserPreset,
            handleExportUserPresets: handleExportUserPresets,
            handleImportUserPresetsText: handleImportUserPresetsText,
            handleImportUserPresetsFile: handleImportUserPresetsFile,
            resumePlaybackFollow: resumePlaybackFollow,
            suspendPlaybackFollow: suspendPlaybackFollow,
            setVisualPositioningEnabled: setVisualPositioningEnabled,
            cycleOverlappingLayer: cycleOverlappingLayer,
            cancelVisualDrag: cancelVisualDrag,
            syncVisualPositionOverlay: syncVisualPositionOverlay,
            applyQuickAnchor: applyQuickAnchor,
            computePointerPercentInVideoRect: computePointerPercentInVideoRect,
            invalidateHandleMeasureCache: invalidateHandleMeasureCache,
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
