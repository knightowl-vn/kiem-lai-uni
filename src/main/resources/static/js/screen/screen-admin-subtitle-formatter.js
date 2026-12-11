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
            require('./screen-video-subtitle-stage.js')
        );
    } else {
        root.ScreenAdminSubtitleFormatter = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenVideoSubtitleStage
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (Core, StageApi) {
    'use strict';

    var HLS_VENDOR_SCRIPT_URL = '/js/vendor/hls.js-1.5.18/hls.min.js';
    var PREVIEW_DEBOUNCE_MS = 140;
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

        // DOM references inside modal
        var titleHeading = doc.getElementById('vttFmtTitle');
        var statusBadges = doc.getElementById('vttFmtBadges');
        var alertBanner = doc.getElementById('vttFmtAlert');
        var conflictBanner = doc.getElementById('vttFmtConflictBox');
        var conflictReloadBtn = doc.getElementById('vttFmtConflictReloadBtn');
        var newMetaBar = doc.getElementById('vttFmtNewMetaBar');
        var newLangInput = doc.getElementById('vttFmtNewLangInput');
        var newLabelInput = doc.getElementById('vttFmtNewLabelInput');
        var newAccessSelect = doc.getElementById('vttFmtNewAccessSelect');
        var newOrderInput = doc.getElementById('vttFmtNewOrderInput');
        var newDefaultCheckbox = doc.getElementById('vttFmtNewDefaultCheckbox');
        var closeBtn = doc.getElementById('vttFmtCloseBtn');
        var cancelBtn = doc.getElementById('vttFmtCancelBtn');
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
        var cueLineBreakTextarea = doc.getElementById('vttFmtCueLineBreakInput');
        var cueLineBreakErrorEl = doc.getElementById('vttFmtCueLineBreakError');
        var cueApplyBreakBtn = doc.getElementById('vttFmtApplyLineBreakBtn');
        var cueSoftWrapBtn = doc.getElementById('vttFmtSoftWrapBtn');
        var cueResetBreakBtn = doc.getElementById('vttFmtResetLineBreakBtn');
        var cueClearOverrideBtn = doc.getElementById('vttFmtClearCueOverrideBtn');
        var importBtn = doc.getElementById('vttFmtImportBtn');
        var importFileInput = doc.getElementById('vttFmtImportFileInput');
        var exportBtn = doc.getElementById('vttFmtExportBtn');
        var resetDefaultBtn = doc.getElementById('vttFmtResetDefaultBtn');
        var restoreOrigBtn = doc.getElementById('vttFmtRestoreOriginalBtn');
        var saveBtn = doc.getElementById('vttFmtSaveBtn');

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
            parsedDoc: null,
            formattingState: Core.createDefaultFormattingState(),
            scope: 'track',
            selectedCueIndex: 0,
            activePlaybackCueIndex: -1,
            dirty: false,
            saving: false,
            abortController: null,
            activeFileReader: null,
            previewController: null,
            returnFocusEl: null
        };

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
                    if (!session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs) return;
                    session.formattingState = Core.applyPresetToState(session.formattingState, preset.id);
                    session.scope = 'track';
                    session.dirty = true;
                    session.editRevision++;
                    syncControlsFromState();
                    refreshPreviewAndMeta(true);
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
            if (session.scope === 'cue' && session.parsedDoc && session.parsedDoc.cues[session.selectedCueIndex]) {
                var ov = session.formattingState.cueOverrides[session.selectedCueIndex];
                if (ov && ov.style) {
                    return Object.assign({}, base, ov.style);
                }
            }
            return base;
        }

        function getEditablePlacementTarget() {
            var base = session.formattingState.trackPlacement || Core.createDefaultPlacement();
            if (session.scope === 'cue' && session.parsedDoc && session.parsedDoc.cues[session.selectedCueIndex]) {
                var ov = session.formattingState.cueOverrides[session.selectedCueIndex];
                if (ov && ov.placement) {
                    return Object.assign({}, base, ov.placement);
                }
            }
            return base;
        }

        function ensureCueOverrideBucket(cueIndex) {
            if (!session.formattingState.cueOverrides[cueIndex]) {
                session.formattingState.cueOverrides[cueIndex] = {};
            }
            return session.formattingState.cueOverrides[cueIndex];
        }

        function mutateStyleField(field, value) {
            if (!session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs) return;
            if (session.scope === 'cue' && session.parsedDoc.cues[session.selectedCueIndex]) {
                var bucket = ensureCueOverrideBucket(session.selectedCueIndex);
                if (!bucket.style) bucket.style = {};
                bucket.style[field] = value;
                if (field === 'backgroundOpacity' && bucket.style.backgroundColor === undefined) {
                    bucket.style.backgroundColor = session.formattingState.trackStyle.backgroundColor;
                } else if (field === 'backgroundColor' && bucket.style.backgroundOpacity === undefined) {
                    bucket.style.backgroundOpacity = session.formattingState.trackStyle.backgroundOpacity;
                }
            } else {
                session.formattingState.presetId = 'custom';
                session.formattingState.trackStyleActive = true;
                session.formattingState.trackStyle[field] = value;
            }
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(false);
        }

        function mutatePlacement(mutator) {
            if (!session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs) return;
            if (session.scope === 'cue' && session.parsedDoc.cues[session.selectedCueIndex]) {
                var bucket = ensureCueOverrideBucket(session.selectedCueIndex);
                if (!bucket.placement) bucket.placement = {};
                mutator(bucket.placement);
            } else {
                session.formattingState.presetId = 'custom';
                mutator(session.formattingState.trackPlacement);
            }
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(false);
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
            var hasCues = !!(session.parsedDoc && session.parsedDoc.cues.length > 0);
            var blocked = !session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs || session.saving;
            var isCreate = session.mode === 'create';
            var style = getEditableStyleTarget();
            var placement = getEditablePlacementTarget();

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
                scopeCueLabel.textContent = hasCues
                    ? ('Riêng câu #' + (session.selectedCueIndex + 1))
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
                if (!hasCues) {
                    cueBox.style.display = 'none';
                } else {
                    cueBox.style.display = 'block';
                    var cue = session.parsedDoc.cues[session.selectedCueIndex];
                    var ov = session.formattingState.cueOverrides[session.selectedCueIndex];
                    if (cueTimestampEl) {
                        cueTimestampEl.textContent = '#' + (cue.index + 1) + '  •  ' + cue.startText + ' --> ' + cue.endText + ' (Khóa thời gian)';
                    }
                    if (cueLineBreakTextarea && doc.activeElement !== cueLineBreakTextarea) {
                        var activeLines = (ov && Array.isArray(ov.lines)) ? ov.lines : cue.originalPlainLines;
                        cueLineBreakTextarea.value = activeLines.join('\n');
                    }
                    if (cueLineBreakTextarea) cueLineBreakTextarea.disabled = blocked;
                    if (cueApplyBreakBtn) cueApplyBreakBtn.disabled = blocked;
                    if (cueSoftWrapBtn) cueSoftWrapBtn.disabled = blocked;
                    if (cueResetBreakBtn) cueResetBreakBtn.disabled = blocked;
                    if (cueClearOverrideBtn) {
                        cueClearOverrideBtn.disabled = blocked || !ov;
                    }
                }
            }

            if (saveBtn) {
                var isArchived = session.subtitle && session.subtitle.publicationStatus === 'ARCHIVED';
                saveBtn.disabled = blocked || isArchived || session.mode === 'preview';
                saveBtn.style.display = session.mode === 'preview' ? 'none' : '';
                saveBtn.textContent = isCreate
                    ? 'Lưu thành phụ đề Bản nháp'
                    : 'Lưu & thay thế phụ đề';
            }
            if (exportBtn) {
                exportBtn.disabled = !session.parsedDoc || session.saving;
            }
            if (resetDefaultBtn) resetDefaultBtn.disabled = blocked;
            if (restoreOrigBtn) restoreOrigBtn.disabled = !session.originalRawVtt || session.saving;
        }

        function renderCueList() {
            if (!cueListEl) return;
            cueListEl.replaceChildren();
            if (!session.parsedDoc || session.parsedDoc.cues.length === 0) {
                if (cueCountLabel) cueCountLabel.textContent = '0 câu';
                var emptyDiv = doc.createElement('div');
                emptyDiv.className = 'hls-subtext';
                emptyDiv.style.padding = '10px';
                emptyDiv.textContent = 'Tệp phụ đề chỉ có phần đầu WEBVTT (chưa có câu thoại).';
                cueListEl.appendChild(emptyDiv);
                return;
            }

            var cues = session.parsedDoc.cues;
            if (cueCountLabel) cueCountLabel.textContent = cues.length + ' câu';

            var maxVisible = 300;
            var startIdx = 0;
            var endIdx = cues.length;
            if (cues.length > maxVisible) {
                startIdx = Math.max(0, session.selectedCueIndex - 100);
                endIdx = Math.min(cues.length, startIdx + maxVisible);
            }

            for (var i = startIdx; i < endIdx; i++) {
                (function (cue) {
                    var ov = session.formattingState.cueOverrides[cue.index];
                    var item = doc.createElement('button');
                    item.type = 'button';
                    item.className = 'vtt-fmt-cue-item';
                    if (cue.index === session.selectedCueIndex) item.classList.add('is-selected');
                    if (cue.index === session.activePlaybackCueIndex) item.classList.add('is-playing');
                    item.setAttribute('data-cue-index', String(cue.index));

                    var head = doc.createElement('div');
                    head.className = 'vtt-fmt-cue-head';
                    var timeSpan = doc.createElement('span');
                    timeSpan.className = 'vtt-fmt-cue-time';
                    timeSpan.textContent = '#' + (cue.index + 1) + '  ' + cue.startText + ' → ' + cue.endText;
                    head.appendChild(timeSpan);

                    if (ov && ((ov.style && Object.keys(ov.style).length > 0) || ov.placement || ov.lines)) {
                        var badge = doc.createElement('span');
                        badge.className = 'hls-badge hls-badge-info';
                        badge.textContent = 'Ghi đè';
                        head.appendChild(badge);
                    }
                    item.appendChild(head);

                    var textDiv = doc.createElement('div');
                    textDiv.className = 'vtt-fmt-cue-text';
                    var shownLines = (ov && Array.isArray(ov.lines)) ? ov.lines : cue.originalPlainLines;
                    textDiv.textContent = shownLines.join(' / ');
                    item.appendChild(textDiv);

                    item.addEventListener('click', function () {
                        session.selectedCueIndex = cue.index;
                        if (cueLineBreakErrorEl) {
                            cueLineBreakErrorEl.style.display = 'none';
                            cueLineBreakErrorEl.textContent = '';
                        }
                        if (session.previewController) {
                            session.previewController.seekToSeconds((cue.startMs / 1000) + 0.05);
                        }
                        syncControlsFromState();
                        renderCueList();
                    });

                    cueListEl.appendChild(item);
                })(cues[i]);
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
            if (!session.parsedDoc) return;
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

            var lockBadge = doc.createElement('span');
            lockBadge.className = 'hls-badge hls-badge-info';
            lockBadge.textContent = 'Giữ nguyên mốc thời gian';
            statusBadges.appendChild(lockBadge);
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
                    session.originalRawVtt = rawVtt;
                    session.parsedDoc = parsed;
                    session.formattingState = Core.deriveInitialFormattingState(parsed);
                    session.selectedCueIndex = 0;
                    session.scope = 'track';
                    session.dirty = false;
                    session.editRevision++;

                    if (parsed.hasUnsupportedConstructs) {
                        showBanner(
                            'warning',
                            'Tệp phụ đề chứa thẻ nâng cao (' + parsed.unsupportedConstructs[0].reason
                            + '). Trình định dạng đã khóa lưu ghi đè để bảo vệ tệp gốc; bạn vẫn có thể xem trước hoặc xuất bản gốc.'
                        );
                    } else {
                        showBanner('', '');
                    }

                    syncControlsFromState();
                    refreshPreviewAndMeta(true);
                })
                .catch(function (err) {
                    if (!isCurrentSession(capturedSessionId)) return;
                    if (err && err.name === 'AbortError') return;
                    session.parsedDoc = null;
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
            session.parsedDoc = null;
            session.formattingState = Core.createDefaultFormattingState();
            session.scope = 'track';
            session.selectedCueIndex = 0;
            session.dirty = false;
            session.saving = false;
            session.editRevision++;
            session.returnFocusEl = doc.activeElement || null;

            if (titleHeading) {
                titleHeading.textContent = (session.mode === 'preview' ? 'Xem thử phụ đề: ' : 'Định dạng phụ đề: ')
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
            session.parsedDoc = null;
            session.formattingState = Core.createDefaultFormattingState();
            session.scope = 'track';
            session.selectedCueIndex = 0;
            session.dirty = false;
            session.saving = false;
            session.editRevision++;
            session.returnFocusEl = doc.activeElement || null;

            if (titleHeading) {
                titleHeading.textContent = 'Định dạng phụ đề mới trước khi tải lên'
                    + (session.newDraftMeta.filename ? ': ' + session.newDraftMeta.filename : '');
            }
            showConflictBox(false);
            renderHeaderBadges();

            if (typeof draftInput.rawVtt === 'string' && draftInput.rawVtt.length > 0) {
                try {
                    var parsed = Core.parseWebVtt(draftInput.rawVtt);
                    session.originalRawVtt = draftInput.rawVtt;
                    session.parsedDoc = parsed;
                    session.formattingState = Core.deriveInitialFormattingState(parsed);
                    session.dirty = true;
                    if (parsed.hasUnsupportedConstructs) {
                        showBanner(
                            'warning',
                            'Tệp phụ đề chứa thẻ nâng cao (' + parsed.unsupportedConstructs[0].reason
                            + '). Trình định dạng đã khóa lưu ghi đè; bạn vẫn có thể xem trước hoặc xuất bản gốc.'
                        );
                    } else {
                        showBanner('info', 'Đã nạp "' + session.newDraftMeta.filename + '" (' + parsed.cues.length + ' câu). Chưa tải lên máy chủ — hãy xem trước, định dạng và nhấn "Lưu thành phụ đề Bản nháp".');
                    }
                } catch (err) {
                    showBanner('error', 'Tệp .vtt không hợp lệ: ' + ((err && err.message) || 'Lỗi WebVTT.'));
                }
            } else {
                showBanner('info', 'Nhấn "Nhập .vtt" để nạp tệp phụ đề cục bộ, xem trước với video và định dạng trước khi lưu.');
            }

            syncControlsFromState();
            openModalShell(capturedSessionId);
            if (session.parsedDoc) {
                refreshPreviewAndMeta(true);
            }
        }

        function requestClose(force) {
            if (!session.open) return;
            if (!force && session.saving) {
                if (!win.confirm('Đang lưu phụ đề lên máy chủ. Đóng cửa sổ sẽ bỏ qua kết quả hiển thị của phiên lưu này. Tiếp tục đóng?')) {
                    return;
                }
            } else if (!force && session.dirty) {
                if (!win.confirm('Bạn có thay đổi định dạng phụ đề chưa lưu. Đóng trình định dạng và bỏ các thay đổi này?')) {
                    return;
                }
            }
            session.sessionId++; // Invalidates any late in-flight async callbacks belonging to this closed session (R4)
            cancelSessionAsyncWork();
            session.open = false;
            session.dirty = false;
            session.saving = false;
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

        // Bind new-subtitle metadata bar events (create mode)
        if (newLangInput) newLangInput.addEventListener('input', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.languageCode = newLangInput.value.trim();
                renderHeaderBadges();
            }
        });
        if (newLabelInput) newLabelInput.addEventListener('input', function () {
            if (session.newDraftMeta) session.newDraftMeta.displayLabel = newLabelInput.value.trim();
        });
        if (newAccessSelect) newAccessSelect.addEventListener('change', function () {
            if (session.newDraftMeta) {
                session.newDraftMeta.accessMode = newAccessSelect.value;
                if (newAccessSelect.value === 'PRIVATE') session.newDraftMeta.isDefault = false;
                syncNewMetaPrivateConstraint();
            }
        });
        if (newOrderInput) newOrderInput.addEventListener('input', function () {
            if (session.newDraftMeta) session.newDraftMeta.displayOrder = parseInt(newOrderInput.value || '0', 10) || 0;
        });
        if (newDefaultCheckbox) newDefaultCheckbox.addEventListener('change', function () {
            if (session.newDraftMeta) session.newDraftMeta.isDefault = !!newDefaultCheckbox.checked;
        });

        // Modal close & keyboard Escape
        if (closeBtn) closeBtn.addEventListener('click', function () { requestClose(false); });
        if (cancelBtn) cancelBtn.addEventListener('click', function () { requestClose(false); });
        modal.addEventListener('click', function (e) {
            if (e.target === modal) requestClose(false);
        });
        doc.addEventListener('keydown', function (e) {
            if (e.key === 'Escape' && session.open) {
                e.preventDefault();
                requestClose(false);
            }
        });

        if (videoEl) {
            videoEl.addEventListener('timeupdate', function () {
                if (!session.open || !session.parsedDoc) return;
                var activeIdx = Core.findActiveCueIndexAtTime(session.parsedDoc.cues, videoEl.currentTime);
                if (activeIdx !== session.activePlaybackCueIndex) {
                    session.activePlaybackCueIndex = activeIdx;
                    if (cueListEl) {
                        var buttons = cueListEl.querySelectorAll('.vtt-fmt-cue-item');
                        for (var i = 0; i < buttons.length; i++) {
                            var idx = parseInt(buttons[i].getAttribute('data-cue-index'), 10);
                            buttons[i].classList.toggle('is-playing', idx === activeIdx);
                        }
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
            if (session.previewController && session.parsedDoc && session.parsedDoc.cues[session.selectedCueIndex]) {
                session.previewController.seekToSeconds((session.parsedDoc.cues[session.selectedCueIndex].startMs / 1000) + 0.05);
            }
        });

        if (scopeTrackRadio) scopeTrackRadio.addEventListener('change', function () {
            if (scopeTrackRadio.checked) { session.scope = 'track'; syncControlsFromState(); }
        });
        if (scopeCueRadio) scopeCueRadio.addEventListener('change', function () {
            if (scopeCueRadio.checked) { session.scope = 'cue'; syncControlsFromState(); }
        });

        if (fontSelect) fontSelect.addEventListener('change', function () { mutateStyleField('fontFamilyId', fontSelect.value); });
        if (sizeRange) sizeRange.addEventListener('input', function () { mutateStyleField('fontSizePercent', parseInt(sizeRange.value, 10) || 100); });
        if (boldCheckbox) boldCheckbox.addEventListener('change', function () { mutateStyleField('bold', !!boldCheckbox.checked); });
        if (italicCheckbox) italicCheckbox.addEventListener('change', function () { mutateStyleField('italic', !!italicCheckbox.checked); });
        if (underlineCheckbox) underlineCheckbox.addEventListener('change', function () { mutateStyleField('underline', !!underlineCheckbox.checked); });
        if (colorInput) colorInput.addEventListener('input', function () { mutateStyleField('color', colorInput.value); });
        if (bgColorInput) bgColorInput.addEventListener('input', function () { mutateStyleField('backgroundColor', bgColorInput.value); });
        if (bgOpacityRange) bgOpacityRange.addEventListener('input', function () { mutateStyleField('backgroundOpacity', parseInt(bgOpacityRange.value, 10)); });
        if (shadowSelect) shadowSelect.addEventListener('change', function () { mutateStyleField('shadowMode', shadowSelect.value); });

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
            });
        });
        if (lineRange) lineRange.addEventListener('input', function () {
            var nextLine = parseInt(lineRange.value, 10);
            mutatePlacement(function (p) {
                var prevPreset = p.preset;
                p.preset = 'custom';
                p.line = nextLine;
                if (!p.lineAlign || prevPreset === 'top' || prevPreset === 'middle') {
                    p.lineAlign = nextLine <= 25 ? 'start' : 'end';
                }
            });
        });
        if (lineAlignSelect) lineAlignSelect.addEventListener('change', function () {
            var selectedAlign = lineAlignSelect.value || null;
            mutatePlacement(function (p) {
                p.preset = 'custom';
                p.lineAlign = selectedAlign;
                if (selectedAlign && p.line == null) {
                    var hasExistingLineSetting = false;
                    if (session.parsedDoc && Array.isArray(session.parsedDoc.cues)) {
                        if (session.scope === 'cue' && session.parsedDoc.cues[session.selectedCueIndex]) {
                            var selCue = session.parsedDoc.cues[session.selectedCueIndex];
                            hasExistingLineSetting = Boolean(selCue.settingsMap && selCue.settingsMap.line && selCue.settingsMap.line !== 'auto');
                        } else {
                            hasExistingLineSetting = session.parsedDoc.cues.some(function (c) {
                                return Boolean(c.settingsMap && c.settingsMap.line && c.settingsMap.line !== 'auto');
                            });
                        }
                    }
                    if (!hasExistingLineSetting) {
                        p.line = selectedAlign === 'start' ? 12 : (selectedAlign === 'center' ? 50 : 88);
                    }
                }
            });
        });
        if (positionRange) positionRange.addEventListener('input', function () {
            mutatePlacement(function (p) { p.preset = 'custom'; p.position = parseInt(positionRange.value, 10); });
        });
        if (widthRange) widthRange.addEventListener('input', function () {
            mutatePlacement(function (p) { p.preset = 'custom'; p.size = parseInt(widthRange.value, 10); });
        });
        if (alignSelect) alignSelect.addEventListener('change', function () {
            mutatePlacement(function (p) { p.preset = 'custom'; p.align = alignSelect.value; });
        });

        if (cueApplyBreakBtn) cueApplyBreakBtn.addEventListener('click', function () {
            if (!session.parsedDoc || !session.parsedDoc.cues[session.selectedCueIndex] || !cueLineBreakTextarea) return;
            var cue = session.parsedDoc.cues[session.selectedCueIndex];
            var check = Core.validateManualLineBreakEdit(cue.originalPlainLines, cueLineBreakTextarea.value);
            if (!check.valid) {
                if (cueLineBreakErrorEl) {
                    cueLineBreakErrorEl.style.display = 'block';
                    cueLineBreakErrorEl.textContent = check.error;
                }
                return;
            }
            if (cueLineBreakErrorEl) {
                cueLineBreakErrorEl.style.display = 'none';
                cueLineBreakErrorEl.textContent = '';
            }
            var bucket = ensureCueOverrideBucket(cue.index);
            bucket.lines = check.lines;
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(true);
        });

        if (cueSoftWrapBtn) cueSoftWrapBtn.addEventListener('click', function () {
            if (!session.parsedDoc || !session.parsedDoc.cues[session.selectedCueIndex]) return;
            var cue = session.parsedDoc.cues[session.selectedCueIndex];
            var wrapped = Core.applyReversibleSoftWrap(cue.originalPlainLines, 42);
            var bucket = ensureCueOverrideBucket(cue.index);
            bucket.lines = wrapped;
            if (cueLineBreakTextarea) cueLineBreakTextarea.value = wrapped.join('\n');
            if (cueLineBreakErrorEl) cueLineBreakErrorEl.style.display = 'none';
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(true);
        });

        if (cueResetBreakBtn) cueResetBreakBtn.addEventListener('click', function () {
            if (!session.parsedDoc || !session.parsedDoc.cues[session.selectedCueIndex]) return;
            var cue = session.parsedDoc.cues[session.selectedCueIndex];
            var ov = session.formattingState.cueOverrides[cue.index];
            if (ov) {
                delete ov.lines;
                if (!ov.style && !ov.placement) delete session.formattingState.cueOverrides[cue.index];
            }
            if (cueLineBreakTextarea) cueLineBreakTextarea.value = cue.originalPlainLines.join('\n');
            if (cueLineBreakErrorEl) cueLineBreakErrorEl.style.display = 'none';
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(true);
        });

        if (cueClearOverrideBtn) cueClearOverrideBtn.addEventListener('click', function () {
            if (!session.parsedDoc) return;
            delete session.formattingState.cueOverrides[session.selectedCueIndex];
            session.dirty = true;
            session.editRevision++;
            syncControlsFromState();
            refreshPreviewAndMeta(true);
        });

        if (resetDefaultBtn) resetDefaultBtn.addEventListener('click', function () {
            if (!session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs) return;
            // Reset clears managed styling & overrides cleanly back to unstyled native defaults
            session.formattingState = Core.createDefaultFormattingState();
            session.scope = 'track';
            session.dirty = true;
            session.editRevision++;
            showBanner('info', 'Đã đặt lại về kiểu hiển thị mặc định (xóa các ghi đè định dạng của trình soạn).');
            syncControlsFromState();
            refreshPreviewAndMeta(true);
        });

        if (restoreOrigBtn) restoreOrigBtn.addEventListener('click', function () {
            if (!session.originalRawVtt) return;
            var parsed = Core.parseWebVtt(session.originalRawVtt);
            session.parsedDoc = parsed;
            session.formattingState = Core.deriveInitialFormattingState(parsed);
            session.scope = 'track';
            session.dirty = (session.mode === 'create');
            session.editRevision++;
            showBanner('info', 'Đã khôi phục về nguyên bản tệp phụ đề vừa nạp.');
            syncControlsFromState();
            refreshPreviewAndMeta(true);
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
                    session.originalRawVtt = raw;
                    session.parsedDoc = parsed;
                    session.formattingState = Core.deriveInitialFormattingState(parsed);
                    session.selectedCueIndex = 0;
                    session.scope = 'track';
                    session.dirty = true;
                    session.editRevision++;
                    if (session.mode === 'create' && session.newDraftMeta) {
                        session.newDraftMeta.filename = file.name || session.newDraftMeta.filename;
                    }
                    if (parsed.hasUnsupportedConstructs) {
                        showBanner('warning', 'Đã nạp "' + file.name + '" nhưng tệp chứa thẻ nâng cao. Lưu ghi đè bị khóa để bảo vệ bản gốc.');
                    } else {
                        showBanner('success', 'Đã nhập tệp "' + file.name + '" (' + parsed.cues.length + ' câu). Chưa ghi lên máy chủ cho tới khi nhấn Lưu.');
                    }
                    syncControlsFromState();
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
                if (!session.parsedDoc) return;
                var textToExport = session.originalRawVtt;
                if (!session.parsedDoc.hasUnsupportedConstructs) {
                    try {
                        textToExport = Core.serializeWebVtt(session.parsedDoc, session.formattingState).vttText;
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

        if (conflictReloadBtn) {
            conflictReloadBtn.addEventListener('click', function () {
                if (!session.subtitle || session.mode === 'create') return;
                var capturedSessionId = session.sessionId;
                var targetSubId = session.subtitle.id;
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
                if (!session.parsedDoc || session.parsedDoc.hasUnsupportedConstructs || session.saving) return;

                var serialized;
                try {
                    serialized = Core.serializeWebVtt(session.parsedDoc, session.formattingState);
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
                        'Cập nhật định dạng phụ đề đang xuất bản?\n\n'
                        + 'Tệp WebVTT mới sẽ thay thế bản đang phát cho người xem ngay sau khi lưu. '
                        + 'Toàn bộ ' + serialized.cueCount + ' câu và mốc thời gian được giữ nguyên.'
                    );
                    if (!confirmed) return;
                }

                var capturedSessionId = session.sessionId;
                var capturedEditRevision = session.editRevision;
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
                            if (resp.ok) onSaved(data, { created: isCreate, staleSession: true });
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
                            return;
                        }
                        if (!resp.ok) {
                            showBanner('error', (data && data.message) || ('Lưu phụ đề thất bại (HTTP ' + resp.status + ').'));
                            return;
                        }
                        if (data && data.id) {
                            session.subtitle = data;
                            session.loadedMediaAssetId = data.subtitleMediaAssetId || null;
                            session.mode = 'format';
                            session.newDraftMeta = null;
                        }
                        session.originalRawVtt = serialized.vttText;
                        // R4: Only clear dirty & re-sync working doc if user made zero newer edits while save was in flight!
                        if (session.editRevision === capturedEditRevision) {
                            session.parsedDoc = Core.parseWebVtt(serialized.vttText);
                            session.dirty = false;
                        }
                        if (titleHeading && session.subtitle) {
                            titleHeading.textContent = 'Định dạng phụ đề: ' + (session.subtitle.displayLabel || session.subtitle.languageCode || 'WebVTT');
                        }
                        renderHeaderBadges();
                        showBanner(
                            'success',
                            isCreate
                                ? 'Đã lưu phụ đề mới ở trạng thái Bản nháp (giữ nguyên toàn bộ ' + serialized.cueCount + ' mốc thời gian). Bạn có thể nhấn "Xuất bản" trong danh sách phụ đề khi sẵn sàng.'
                                : 'Đã lưu và thay thế định dạng phụ đề thành công (giữ nguyên toàn bộ ' + serialized.cueCount + ' mốc thời gian).'
                        );
                        onSaved(data, { created: isCreate });
                    });
                }).catch(function () {
                    if (!isCurrentSession(capturedSessionId)) return;
                    showBanner('error', 'Lỗi mạng khi lưu phụ đề. Bản chỉnh sửa vẫn được giữ nguyên — bạn có thể thử lưu lại hoặc xuất .vtt.');
                }).finally(function () {
                    if (!isCurrentSession(capturedSessionId)) return;
                    session.saving = false;
                    syncControlsFromState();
                });
            });
        }

        return {
            openForSubtitle: openForSubtitle,
            openForNewSubtitle: openForNewSubtitle,
            handleLocalImportFile: handleLocalImportFile,
            close: function () { requestClose(true); },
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
