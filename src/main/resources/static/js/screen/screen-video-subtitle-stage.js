/**
 * Shared Video-Relative Subtitle Stage Geometry, Font-Scaling & Picture-in-Picture Module
 * (MS08-VIDEO-RELATIVE-SUBTITLE-RENDERING01 — VRS-01..VRS-28).
 *
 * Strategy (Native WebVTT on Exact Movie-Image Viewport):
 * - Computes the exact displayed movie image rectangle inside any player stage (accounting for
 *   intrinsic videoWidth/videoHeight, container content-box borders/padding, object-position,
 *   horizontal letterboxing, and vertical pillarboxing — never assuming 16:9).
 * - Sizes the <video> element itself to match the exact displayed movie image rectangle inside a
 *   centered black stage wrapper so native W3C WebVTT placement (line/position/size/align) and
 *   native ::cue relative font scaling remain anchored strictly to the actual movie image across
 *   embedded view, resizing, 375px mobile portrait/landscape, fullscreen, in-page mini-player,
 *   HLS rendition switches, and Document Picture-in-Picture.
 * - Preserves authored WebVTT coordinates untouched (zero device-specific coordinate persistence),
 *   retains native OS caption accessibility, and supports Document PiP with graceful fallback to
 *   Native Video PiP (where native TextTracks remain active without duplication).
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenVideoSubtitleStage = factory();
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof self !== 'undefined' ? self : this), function () {
    'use strict';

    var BASE_FONT_RATIO_OF_IMAGE_HEIGHT = 0.05; // Matches browser native WebVTT 5% of video-image height baseline
    var MIN_FONT_BASE_PX = 10;
    var MAX_FONT_BASE_PX = 72;
    var ASPECT_EPSILON_PX = 1.5;

    function parsePx(val) {
        var n = parseFloat(val);
        return (typeof n === 'number' && isFinite(n) && n > 0) ? n : 0;
    }

    function parseObjectPositionPercent(rawPos) {
        if (!rawPos || typeof rawPos !== 'string') {
            return { xPct: 50, yPct: 50 };
        }
        var parts = rawPos.trim().split(/\s+/);
        function tokenToPct(tok, isVertical) {
            if (!tok) return 50;
            var lower = tok.toLowerCase();
            if (lower === 'center') return 50;
            if (!isVertical && lower === 'left') return 0;
            if (!isVertical && lower === 'right') return 100;
            if (isVertical && lower === 'top') return 0;
            if (isVertical && lower === 'bottom') return 100;
            if (lower.endsWith('%')) {
                var p = parseFloat(lower);
                if (isFinite(p)) return Math.max(0, Math.min(100, p));
            }
            return 50;
        }
        var xPct = tokenToPct(parts[0], false);
        var yPct = parts.length > 1 ? tokenToPct(parts[1], true) : 50;
        return { xPct: xPct, yPct: yPct };
    }

    /**
     * Computes the exact displayed movie image rectangle inside a stage container.
     *
     * @param {number} containerWidth Outer or content width in CSS px
     * @param {number} containerHeight Outer or content height in CSS px
     * @param {number} intrinsicWidth video.videoWidth
     * @param {number} intrinsicHeight video.videoHeight
     * @param {Object} [options] Optional insets { paddingLeft, paddingRight, paddingTop, paddingBottom, borderLeft, borderRight, borderTop, borderBottom, objectPosition }
     * @returns {Object|null} Geometry snapshot or null if dimensions are unavailable
     */
    function computeContainedVideoRect(containerWidth, containerHeight, intrinsicWidth, intrinsicHeight, options) {
        if (typeof containerWidth !== 'number' || !isFinite(containerWidth) || containerWidth <= 0
            || typeof containerHeight !== 'number' || !isFinite(containerHeight) || containerHeight <= 0
            || typeof intrinsicWidth !== 'number' || !isFinite(intrinsicWidth) || intrinsicWidth <= 0
            || typeof intrinsicHeight !== 'number' || !isFinite(intrinsicHeight) || intrinsicHeight <= 0) {
            return null;
        }

        var opts = options || {};
        var insetLeft = parsePx(opts.borderLeft) + parsePx(opts.paddingLeft);
        var insetRight = parsePx(opts.borderRight) + parsePx(opts.paddingRight);
        var insetTop = parsePx(opts.borderTop) + parsePx(opts.paddingTop);
        var insetBottom = parsePx(opts.borderBottom) + parsePx(opts.paddingBottom);

        var contentWidth = Math.max(0, containerWidth - insetLeft - insetRight);
        var contentHeight = Math.max(0, containerHeight - insetTop - insetBottom);
        if (contentWidth <= 0 || contentHeight <= 0) {
            return null;
        }

        var scale = Math.min(contentWidth / intrinsicWidth, contentHeight / intrinsicHeight);
        var imageWidth = intrinsicWidth * scale;
        var imageHeight = intrinsicHeight * scale;

        var pos = parseObjectPositionPercent(opts.objectPosition);
        var extraX = Math.max(0, contentWidth - imageWidth);
        var extraY = Math.max(0, contentHeight - imageHeight);
        var imageLeft = insetLeft + extraX * (pos.xPct / 100);
        var imageTop = insetTop + extraY * (pos.yPct / 100);

        var fitMode = 'NONE';
        if (extraY > ASPECT_EPSILON_PX && extraY >= extraX) {
            fitMode = 'LETTERBOX';
        } else if (extraX > ASPECT_EPSILON_PX && extraX > extraY) {
            fitMode = 'PILLARBOX';
        }

        var baseFontPx = Math.max(
            MIN_FONT_BASE_PX,
            Math.min(MAX_FONT_BASE_PX, imageHeight * BASE_FONT_RATIO_OF_IMAGE_HEIGHT)
        );

        return {
            containerWidth: containerWidth,
            containerHeight: containerHeight,
            contentWidth: contentWidth,
            contentHeight: contentHeight,
            intrinsicWidth: intrinsicWidth,
            intrinsicHeight: intrinsicHeight,
            intrinsicAspect: intrinsicWidth / intrinsicHeight,
            scale: scale,
            width: imageWidth,
            height: imageHeight,
            left: imageLeft,
            top: imageTop,
            letterboxTop: Math.max(0, imageTop - insetTop),
            letterboxBottom: Math.max(0, contentHeight - (imageTop - insetTop) - imageHeight),
            pillarboxLeft: Math.max(0, imageLeft - insetLeft),
            pillarboxRight: Math.max(0, contentWidth - (imageLeft - insetLeft) - imageWidth),
            fitMode: fitMode,
            baseFontSizePx: Number(baseFontPx.toFixed(2))
        };
    }

    function readContainerBox(containerEl, win) {
        if (!containerEl) return null;
        var width = 0;
        var height = 0;
        if (typeof containerEl.getBoundingClientRect === 'function') {
            var rect = containerEl.getBoundingClientRect();
            if (rect && rect.width > 0 && rect.height > 0) {
                width = rect.width;
                height = rect.height;
            }
        }
        if ((width <= 0 || height <= 0) && containerEl.clientWidth > 0 && containerEl.clientHeight > 0) {
            width = containerEl.clientWidth;
            height = containerEl.clientHeight;
        }
        if (width <= 0 || height <= 0) {
            return null;
        }

        var insets = {
            borderLeft: 0, borderRight: 0, borderTop: 0, borderBottom: 0,
            paddingLeft: 0, paddingRight: 0, paddingTop: 0, paddingBottom: 0
        };
        if (win && typeof win.getComputedStyle === 'function') {
            try {
                var cs = win.getComputedStyle(containerEl);
                if (cs) {
                    insets.borderLeft = parsePx(cs.borderLeftWidth);
                    insets.borderRight = parsePx(cs.borderRightWidth);
                    insets.borderTop = parsePx(cs.borderTopWidth);
                    insets.borderBottom = parsePx(cs.borderBottomWidth);
                    insets.paddingLeft = parsePx(cs.paddingLeft);
                    insets.paddingRight = parsePx(cs.paddingRight);
                    insets.paddingTop = parsePx(cs.paddingTop);
                    insets.paddingBottom = parsePx(cs.paddingBottom);
                }
            } catch (_) {}
        }
        return { width: width, height: height, insets: insets };
    }

    /**
     * Attaches event-driven video-image geometry fitting to a stage container + <video> pair.
     * Coalesces updates via requestAnimationFrame and releases all observers/listeners on destroy().
     */
    function attachVideoSubtitleStage(options) {
        var opts = options || {};
        var containerEl = opts.containerEl || null;
        var videoEl = opts.videoEl || null;
        if (!containerEl || !videoEl) {
            return null;
        }

        // Prevent duplicate stage attachment on the same video
        if (videoEl._screenVideoSubtitleStage && typeof videoEl._screenVideoSubtitleStage.destroy === 'function') {
            videoEl._screenVideoSubtitleStage.destroy();
        }

        var activeWin = opts.win || (typeof window !== 'undefined' ? window : null);
        var activeDoc = opts.doc || (containerEl.ownerDocument || (typeof document !== 'undefined' ? document : null));
        var ResizeObserverCtor = opts.ResizeObserverCtor || (activeWin && activeWin.ResizeObserver) || (typeof ResizeObserver !== 'undefined' ? ResizeObserver : null);
        var rafFn = opts.raf || (activeWin && typeof activeWin.requestAnimationFrame === 'function' ? activeWin.requestAnimationFrame.bind(activeWin) : null);
        var cafFn = opts.caf || (activeWin && typeof activeWin.cancelAnimationFrame === 'function' ? activeWin.cancelAnimationFrame.bind(activeWin) : null);
        var onGeometryChange = typeof opts.onGeometryChange === 'function' ? opts.onGeometryChange : null;

        var destroyed = false;
        var pendingRafId = null;
        var resizeObserver = null;
        var currentGeometry = null;
        var lastAppliedKey = '';

        function clearFittedInlineStyles() {
            if (!videoEl || !videoEl.style) return;
            videoEl.style.width = '';
            videoEl.style.height = '';
            if (containerEl && containerEl.classList) {
                containerEl.classList.remove('has-fitted-video-stage');
            }
            if (containerEl && typeof containerEl.removeAttribute === 'function') {
                containerEl.removeAttribute('data-video-fit-mode');
            }
            lastAppliedKey = '';
        }

        function updateNow() {
            if (destroyed || !containerEl || !videoEl) {
                return null;
            }
            var intrinsicW = Number(videoEl.videoWidth || 0);
            var intrinsicH = Number(videoEl.videoHeight || 0);
            if (!(intrinsicW > 0 && intrinsicH > 0)) {
                currentGeometry = null;
                clearFittedInlineStyles();
                return null;
            }

            var box = readContainerBox(containerEl, activeWin);
            if (!box) {
                return currentGeometry;
            }

            var objectPosition = '50% 50%';
            if (activeWin && typeof activeWin.getComputedStyle === 'function') {
                try {
                    var vcs = activeWin.getComputedStyle(videoEl);
                    if (vcs && vcs.objectPosition) {
                        objectPosition = vcs.objectPosition;
                    }
                } catch (_) {}
            }

            var geom = computeContainedVideoRect(box.width, box.height, intrinsicW, intrinsicH, {
                borderLeft: box.insets.borderLeft,
                borderRight: box.insets.borderRight,
                borderTop: box.insets.borderTop,
                borderBottom: box.insets.borderBottom,
                paddingLeft: box.insets.paddingLeft,
                paddingRight: box.insets.paddingRight,
                paddingTop: box.insets.paddingTop,
                paddingBottom: box.insets.paddingBottom,
                objectPosition: objectPosition
            });
            if (!geom) {
                return currentGeometry;
            }

            currentGeometry = geom;
            var pxW = Math.max(1, Math.round(geom.width));
            var pxH = Math.max(1, Math.round(geom.height));
            var key = pxW + 'x' + pxH + ':' + Math.round(geom.left) + ',' + Math.round(geom.top) + ':' + geom.fitMode;
            if (key !== lastAppliedKey) {
                lastAppliedKey = key;
                if (videoEl.style) {
                    videoEl.style.width = pxW + 'px';
                    videoEl.style.height = pxH + 'px';
                }
                if (containerEl.classList) {
                    containerEl.classList.add('has-fitted-video-stage');
                }
                if (typeof containerEl.setAttribute === 'function') {
                    containerEl.setAttribute('data-video-fit-mode', geom.fitMode);
                }
                if (containerEl.style && typeof containerEl.style.setProperty === 'function') {
                    containerEl.style.setProperty('--kl-video-image-width', pxW + 'px');
                    containerEl.style.setProperty('--kl-video-image-height', pxH + 'px');
                    containerEl.style.setProperty('--kl-video-image-left', Math.round(geom.left) + 'px');
                    containerEl.style.setProperty('--kl-video-image-top', Math.round(geom.top) + 'px');
                    containerEl.style.setProperty('--kl-video-font-base', geom.baseFontSizePx + 'px');
                }
                if (onGeometryChange) {
                    try { onGeometryChange(geom); } catch (_) {}
                }
            }
            return geom;
        }

        function scheduleUpdate() {
            if (destroyed) return;
            if (!rafFn) {
                updateNow();
                return;
            }
            if (pendingRafId !== null) {
                return;
            }
            pendingRafId = rafFn(function () {
                pendingRafId = null;
                updateNow();
            });
        }

        function onVideoGeometryEvent() {
            scheduleUpdate();
        }

        function onWindowOrFullscreenEvent() {
            scheduleUpdate();
        }

        function detachWindowListeners() {
            if (resizeObserver) {
                try { resizeObserver.disconnect(); } catch (_) {}
                resizeObserver = null;
            }
            if (activeWin && typeof activeWin.removeEventListener === 'function') {
                activeWin.removeEventListener('resize', onWindowOrFullscreenEvent);
                activeWin.removeEventListener('orientationchange', onWindowOrFullscreenEvent);
            }
            if (activeDoc && typeof activeDoc.removeEventListener === 'function') {
                activeDoc.removeEventListener('fullscreenchange', onWindowOrFullscreenEvent);
                activeDoc.removeEventListener('webkitfullscreenchange', onWindowOrFullscreenEvent);
            }
        }

        function attachWindowListeners() {
            var RoCtor = (activeWin && activeWin.ResizeObserver) || ResizeObserverCtor;
            if (typeof RoCtor === 'function') {
                try {
                    resizeObserver = new RoCtor(function () {
                        scheduleUpdate();
                    });
                    resizeObserver.observe(containerEl);
                } catch (_) {
                    resizeObserver = null;
                }
            }
            if (activeWin && typeof activeWin.addEventListener === 'function') {
                activeWin.addEventListener('resize', onWindowOrFullscreenEvent);
                activeWin.addEventListener('orientationchange', onWindowOrFullscreenEvent);
            }
            if (activeDoc && typeof activeDoc.addEventListener === 'function') {
                activeDoc.addEventListener('fullscreenchange', onWindowOrFullscreenEvent);
                activeDoc.addEventListener('webkitfullscreenchange', onWindowOrFullscreenEvent);
            }
        }

        if (typeof videoEl.addEventListener === 'function') {
            videoEl.addEventListener('loadedmetadata', onVideoGeometryEvent);
            videoEl.addEventListener('loadeddata', onVideoGeometryEvent);
            videoEl.addEventListener('resize', onVideoGeometryEvent);
            videoEl.addEventListener('enterpictureinpicture', onVideoGeometryEvent);
            videoEl.addEventListener('leavepictureinpicture', onVideoGeometryEvent);
        }
        attachWindowListeners();
        updateNow();

        function rebindWindow(newWin, newDoc) {
            if (destroyed) return;
            detachWindowListeners();
            activeWin = newWin || activeWin;
            activeDoc = newDoc || (activeWin && activeWin.document) || activeDoc;
            rafFn = opts.raf || (activeWin && typeof activeWin.requestAnimationFrame === 'function' ? activeWin.requestAnimationFrame.bind(activeWin) : null);
            cafFn = opts.caf || (activeWin && typeof activeWin.cancelAnimationFrame === 'function' ? activeWin.cancelAnimationFrame.bind(activeWin) : null);
            lastAppliedKey = '';
            attachWindowListeners();
            updateNow();
        }

        function destroy() {
            if (destroyed) return;
            destroyed = true;
            if (pendingRafId !== null && cafFn) {
                try { cafFn(pendingRafId); } catch (_) {}
            }
            pendingRafId = null;
            detachWindowListeners();
            if (typeof videoEl.removeEventListener === 'function') {
                videoEl.removeEventListener('loadedmetadata', onVideoGeometryEvent);
                videoEl.removeEventListener('loadeddata', onVideoGeometryEvent);
                videoEl.removeEventListener('resize', onVideoGeometryEvent);
                videoEl.removeEventListener('enterpictureinpicture', onVideoGeometryEvent);
                videoEl.removeEventListener('leavepictureinpicture', onVideoGeometryEvent);
            }
            clearFittedInlineStyles();
            if (videoEl._screenVideoSubtitleStage === controller) {
                videoEl._screenVideoSubtitleStage = null;
            }
        }

        var controller = {
            updateNow: updateNow,
            scheduleUpdate: scheduleUpdate,
            getGeometry: function () { return currentGeometry; },
            rebindWindow: rebindWindow,
            isDestroyed: function () { return destroyed; },
            destroy: destroy
        };
        videoEl._screenVideoSubtitleStage = controller;
        return controller;
    }

    function copySafeScreenStylesheets(sourceDoc, targetDoc) {
        if (!sourceDoc || !targetDoc || !targetDoc.head) return;
        if (typeof sourceDoc.querySelectorAll === 'function') {
            var links = sourceDoc.querySelectorAll('link[rel="stylesheet"]');
            for (var i = 0; i < links.length; i++) {
                var href = links[i].getAttribute('href') || '';
                if (href.indexOf('/css/screen/') !== -1 || href.indexOf('/css/theme.css') !== -1) {
                    var cloned = targetDoc.createElement('link');
                    cloned.rel = 'stylesheet';
                    cloned.href = links[i].href || href;
                    targetDoc.head.appendChild(cloned);
                }
            }
        }
        var baseStyle = targetDoc.createElement('style');
        baseStyle.textContent = [
            'html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000000; overflow: hidden; font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }',
            'body { display: flex; flex-direction: column; align-items: stretch; justify-content: stretch; }',
            '.is-doc-pip { width: 100% !important; height: 100% !important; max-height: none !important; max-width: none !important; aspect-ratio: auto !important; border-radius: 0 !important; border: none !important; margin: 0 !important; position: relative !important; inset: auto !important; flex: 1 1 auto !important; }'
        ].join('\n');
        targetDoc.head.appendChild(baseStyle);

        if (typeof sourceDoc.querySelector === 'function') {
            var prefStyle = sourceDoc.querySelector('style[data-kl-viewer-subtitle-prefs="true"]');
            if (prefStyle && prefStyle.textContent) {
                var clonedPref = targetDoc.createElement('style');
                if (prefStyle.id) {
                    clonedPref.id = prefStyle.id;
                }
                if (typeof clonedPref.setAttribute === 'function') {
                    clonedPref.setAttribute('data-kl-viewer-subtitle-prefs', 'true');
                }
                clonedPref.textContent = prefStyle.textContent;
                targetDoc.head.appendChild(clonedPref);
            }
        }
    }

    /**
     * Shared Picture-in-Picture controller supporting:
     * 1. Document Picture-in-Picture (reparents the active fitted stage host with zero second stream
     *    and preserves exact video-relative subtitle placement & scaling across PiP window resizes).
     * 2. Native Video Picture-in-Picture fallback (preserves active native TextTrack without duplication).
     */
    function createDocumentPipController(options) {
        var opts = options || {};
        var stageHostEl = opts.stageHostEl || null;
        var videoEl = opts.videoEl || null;
        var stageController = opts.stageController || null;
        var mainWin = opts.win || (typeof window !== 'undefined' ? window : null);
        var mainDoc = opts.doc || (stageHostEl && stageHostEl.ownerDocument) || (typeof document !== 'undefined' ? document : null);
        var onStateChange = typeof opts.onStateChange === 'function' ? opts.onStateChange : null;
        var chromeHeightPx = typeof opts.chromeHeightPx === 'number' ? opts.chromeHeightPx : 0;

        var activeMode = 'NONE'; // 'NONE' | 'DOCUMENT_PIP' | 'NATIVE_PIP'
        var pipWindow = null;
        var placeholderEl = null;
        var originalParent = null;
        var originalNextSibling = null;
        var destroyed = false;

        function supportsDocumentPip() {
            return Boolean(
                mainWin
                && mainWin.documentPictureInPicture
                && typeof mainWin.documentPictureInPicture.requestWindow === 'function'
                && stageHostEl
            );
        }

        function supportsNativePip() {
            return Boolean(
                mainDoc
                && mainDoc.pictureInPictureEnabled
                && videoEl
                && typeof videoEl.requestPictureInPicture === 'function'
                && !videoEl.disablePictureInPicture
            );
        }

        function getPreferredMode() {
            if (supportsDocumentPip()) return 'DOCUMENT_PIP';
            if (supportsNativePip()) return 'NATIVE_PIP';
            return 'UNSUPPORTED';
        }

        function notifyState() {
            if (onStateChange) {
                try {
                    onStateChange({ active: activeMode !== 'NONE', mode: activeMode });
                } catch (_) {}
            }
        }

        function onPipWindowResize() {
            if (stageController && typeof stageController.scheduleUpdate === 'function') {
                stageController.scheduleUpdate();
            }
        }

        function restoreFromDocumentPip() {
            var winToClose = pipWindow;
            pipWindow = null;

            if (winToClose && typeof winToClose.removeEventListener === 'function') {
                try { winToClose.removeEventListener('resize', onPipWindowResize); } catch (_) {}
                try { winToClose.removeEventListener('pagehide', restoreFromDocumentPip); } catch (_) {}
            }

            if (stageHostEl) {
                if (stageHostEl.classList) {
                    stageHostEl.classList.remove('is-doc-pip');
                }
                if (placeholderEl && placeholderEl.parentNode) {
                    placeholderEl.parentNode.insertBefore(stageHostEl, placeholderEl);
                    placeholderEl.parentNode.removeChild(placeholderEl);
                } else if (originalParent) {
                    if (originalNextSibling && originalNextSibling.parentNode === originalParent) {
                        originalParent.insertBefore(stageHostEl, originalNextSibling);
                    } else {
                        originalParent.appendChild(stageHostEl);
                    }
                }
            }
            placeholderEl = null;
            originalParent = null;
            originalNextSibling = null;

            if (winToClose && !winToClose.closed && typeof winToClose.close === 'function') {
                try { winToClose.close(); } catch (_) {}
            }

            if (stageController && typeof stageController.rebindWindow === 'function') {
                stageController.rebindWindow(mainWin, mainDoc);
            }
            if (activeMode === 'DOCUMENT_PIP') {
                activeMode = 'NONE';
                notifyState();
            }
        }

        function onNativeEnterPip() {
            if (destroyed) return;
            activeMode = 'NATIVE_PIP';
            notifyState();
        }

        function onNativeLeavePip() {
            if (destroyed) return;
            if (activeMode === 'NATIVE_PIP') {
                activeMode = 'NONE';
                notifyState();
            }
            if (stageController && typeof stageController.scheduleUpdate === 'function') {
                stageController.scheduleUpdate();
            }
        }

        function onMainPageHide() {
            if (activeMode === 'DOCUMENT_PIP') {
                restoreFromDocumentPip();
            }
        }

        if (videoEl && typeof videoEl.addEventListener === 'function') {
            videoEl.addEventListener('enterpictureinpicture', onNativeEnterPip);
            videoEl.addEventListener('leavepictureinpicture', onNativeLeavePip);
        }
        if (mainWin && typeof mainWin.addEventListener === 'function') {
            mainWin.addEventListener('pagehide', onMainPageHide);
        }

        function enterDocumentPip() {
            if (!supportsDocumentPip() || !stageHostEl || !stageHostEl.parentNode) {
                return Promise.resolve({ active: false, mode: 'UNSUPPORTED' });
            }
            var aspect = (videoEl && videoEl.videoWidth > 0 && videoEl.videoHeight > 0)
                ? (videoEl.videoWidth / videoEl.videoHeight)
                : (16 / 9);
            var targetWidth = 480;
            var targetHeight = Math.max(180, Math.min(440, Math.round(targetWidth / aspect) + chromeHeightPx));

            return Promise.resolve(mainWin.documentPictureInPicture.requestWindow({
                width: targetWidth,
                height: targetHeight
            })).then(function (openedWin) {
                if (destroyed || !openedWin || !openedWin.document || !openedWin.document.body) {
                    if (openedWin && typeof openedWin.close === 'function') {
                        try { openedWin.close(); } catch (_) {}
                    }
                    return { active: false, mode: 'NONE' };
                }

                pipWindow = openedWin;
                copySafeScreenStylesheets(mainDoc, openedWin.document);

                originalParent = stageHostEl.parentNode;
                originalNextSibling = stageHostEl.nextSibling;

                // Create lightweight accessible placeholder in main document
                placeholderEl = mainDoc.createElement('div');
                placeholderEl.className = 'screen-player-pip-placeholder';
                var label = mainDoc.createElement('span');
                label.textContent = 'Video đang phát trong cửa sổ nổi (Picture-in-Picture).';
                var returnBtn = mainDoc.createElement('button');
                returnBtn.type = 'button';
                returnBtn.className = 'screen-player-pip-return-btn';
                returnBtn.textContent = 'Đưa video trở lại trang';
                returnBtn.addEventListener('click', function () {
                    restoreFromDocumentPip();
                });
                placeholderEl.appendChild(label);
                placeholderEl.appendChild(returnBtn);
                originalParent.insertBefore(placeholderEl, stageHostEl);

                if (stageHostEl.classList) {
                    stageHostEl.classList.add('is-doc-pip');
                }
                openedWin.document.body.appendChild(stageHostEl);

                if (typeof openedWin.addEventListener === 'function') {
                    openedWin.addEventListener('resize', onPipWindowResize);
                    openedWin.addEventListener('pagehide', restoreFromDocumentPip);
                }

                activeMode = 'DOCUMENT_PIP';
                if (stageController && typeof stageController.rebindWindow === 'function') {
                    stageController.rebindWindow(openedWin, openedWin.document);
                }
                notifyState();
                return { active: true, mode: 'DOCUMENT_PIP' };
            });
        }

        function enterNativePip() {
            if (!supportsNativePip()) {
                return Promise.resolve({ active: false, mode: 'UNSUPPORTED' });
            }
            try {
                var p = videoEl.requestPictureInPicture();
                return Promise.resolve(p).then(function () {
                    activeMode = 'NATIVE_PIP';
                    notifyState();
                    return { active: true, mode: 'NATIVE_PIP' };
                }).catch(function () {
                    return { active: false, mode: 'NONE' };
                });
            } catch (_) {
                return Promise.resolve({ active: false, mode: 'NONE' });
            }
        }

        function enter() {
            if (destroyed) {
                return Promise.resolve({ active: false, mode: 'NONE' });
            }
            if (activeMode !== 'NONE') {
                return Promise.resolve({ active: true, mode: activeMode });
            }
            if (supportsDocumentPip()) {
                return enterDocumentPip().catch(function () {
                    if (supportsNativePip()) {
                        return enterNativePip();
                    }
                    return { active: false, mode: 'NONE' };
                });
            }
            return enterNativePip();
        }

        function exit() {
            if (activeMode === 'DOCUMENT_PIP') {
                restoreFromDocumentPip();
                return Promise.resolve({ active: false, mode: 'NONE' });
            }
            if (mainDoc && mainDoc.pictureInPictureElement && typeof mainDoc.exitPictureInPicture === 'function') {
                try {
                    return Promise.resolve(mainDoc.exitPictureInPicture()).then(function () {
                        activeMode = 'NONE';
                        notifyState();
                        return { active: false, mode: 'NONE' };
                    }).catch(function () {
                        return { active: false, mode: activeMode };
                    });
                } catch (_) {
                    return Promise.resolve({ active: false, mode: activeMode });
                }
            }
            activeMode = 'NONE';
            return Promise.resolve({ active: false, mode: 'NONE' });
        }

        function toggle() {
            if (activeMode !== 'NONE' || (mainDoc && mainDoc.pictureInPictureElement)) {
                return exit();
            }
            return enter();
        }

        function destroy() {
            if (destroyed) return;
            destroyed = true;
            if (activeMode === 'DOCUMENT_PIP') {
                restoreFromDocumentPip();
            }
            if (videoEl && typeof videoEl.removeEventListener === 'function') {
                videoEl.removeEventListener('enterpictureinpicture', onNativeEnterPip);
                videoEl.removeEventListener('leavepictureinpicture', onNativeLeavePip);
            }
            if (mainWin && typeof mainWin.removeEventListener === 'function') {
                mainWin.removeEventListener('pagehide', onMainPageHide);
            }
        }

        return {
            supportsDocumentPip: supportsDocumentPip,
            supportsNativePip: supportsNativePip,
            isSupported: function () { return supportsDocumentPip() || supportsNativePip(); },
            getPreferredMode: getPreferredMode,
            getMode: function () { return activeMode; },
            getPipWindow: function () { return pipWindow; },
            isActive: function () { return activeMode !== 'NONE'; },
            enter: enter,
            exit: exit,
            toggle: toggle,
            destroy: destroy
        };
    }

    return {
        BASE_FONT_RATIO_OF_IMAGE_HEIGHT: BASE_FONT_RATIO_OF_IMAGE_HEIGHT,
        MIN_FONT_BASE_PX: MIN_FONT_BASE_PX,
        MAX_FONT_BASE_PX: MAX_FONT_BASE_PX,
        computeContainedVideoRect: computeContainedVideoRect,
        parseObjectPositionPercent: parseObjectPositionPercent,
        attachVideoSubtitleStage: attachVideoSubtitleStage,
        createDocumentPipController: createDocumentPipController
    };
}));
