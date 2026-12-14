import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Stage = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');
const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');

function createEventHost(extra = {}) {
    const listeners = new Map();
    const attrs = new Map();
    const classes = new Set();
    const styleProps = new Map();
    const children = [];
    const node = {
        listeners,
        attrs,
        children,
        parentNode: null,
        nextSibling: null,
        style: {
            width: '',
            height: '',
            setProperty(k, v) { styleProps.set(k, v); },
            getPropertyValue(k) { return styleProps.get(k) || ''; }
        },
        classList: {
            add(c) { classes.add(c); },
            remove(c) { classes.delete(c); },
            toggle(c, force) {
                if (force === undefined) {
                    if (classes.has(c)) classes.delete(c); else classes.add(c);
                } else if (force) classes.add(c); else classes.delete(c);
            },
            contains(c) { return classes.has(c); }
        },
        setAttribute(k, v) { attrs.set(k, String(v)); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        removeAttribute(k) { attrs.delete(k); },
        addEventListener(ev, fn) {
            if (!listeners.has(ev)) listeners.set(ev, []);
            listeners.get(ev).push(fn);
        },
        removeEventListener(ev, fn) {
            const arr = listeners.get(ev);
            if (!arr) return;
            const idx = arr.indexOf(fn);
            if (idx >= 0) arr.splice(idx, 1);
        },
        dispatch(ev, payload = {}) {
            const arr = (listeners.get(ev) || []).slice();
            for (const fn of arr) fn(payload);
        },
        appendChild(child) {
            if (child.parentNode && child.parentNode !== node) {
                child.parentNode.removeChild(child);
            }
            if (children.length > 0) children[children.length - 1].nextSibling = child;
            child.parentNode = node;
            child.nextSibling = null;
            children.push(child);
            return child;
        },
        insertBefore(newNode, refNode) {
            if (newNode.parentNode && newNode.parentNode !== node) {
                newNode.parentNode.removeChild(newNode);
            }
            const idx = refNode ? children.indexOf(refNode) : -1;
            if (idx < 0) return node.appendChild(newNode);
            children.splice(idx, 0, newNode);
            newNode.parentNode = node;
            for (let i = 0; i < children.length; i++) {
                children[i].nextSibling = i + 1 < children.length ? children[i + 1] : null;
            }
            return newNode;
        },
        removeChild(child) {
            const idx = children.indexOf(child);
            if (idx >= 0) {
                children.splice(idx, 1);
                child.parentNode = null;
                child.nextSibling = null;
                for (let i = 0; i < children.length; i++) {
                    children[i].nextSibling = i + 1 < children.length ? children[i + 1] : null;
                }
            }
            return child;
        },
        ...extra
    };
    return node;
}

test('VRS-01..VRS-05: computeContainedVideoRect handles 16:9, 2:1, 2.39:1 letterbox, 4:3/9:16 pillarbox, borders/padding, and object-position', () => {
    // 16:9 in 16:9 -> NONE
    const g169 = Stage.computeContainedVideoRect(960, 540, 1920, 1080);
    assert.equal(g169.fitMode, 'NONE');
    assert.equal(Math.round(g169.width), 960);
    assert.equal(Math.round(g169.height), 540);
    assert.equal(Math.round(g169.letterboxTop), 0);

    // 2:1 in 16:9 -> LETTERBOX
    const g21 = Stage.computeContainedVideoRect(960, 540, 1920, 960);
    assert.equal(g21.fitMode, 'LETTERBOX');
    assert.equal(Math.round(g21.width), 960);
    assert.equal(Math.round(g21.height), 480);
    assert.equal(Math.round(g21.top), 30);

    // Cinematic ~2.39:1 (3840x1608) in 1920x1080 fullscreen -> LETTERBOX
    const g239 = Stage.computeContainedVideoRect(1920, 1080, 3840, 1608);
    assert.equal(g239.fitMode, 'LETTERBOX');
    assert.equal(Math.round(g239.width), 1920);
    assert.equal(Math.round(g239.height), 804);
    assert.equal(Math.round(g239.top), 138);
    assert.equal(Math.round(g239.letterboxBottom), 138);
    assert.equal(g239.baseFontSizePx, 40.2);

    // Vertical pillarbox (9:16 portrait video 1080x1920 in 960x540 landscape container)
    const gPillar = Stage.computeContainedVideoRect(960, 540, 1080, 1920);
    assert.equal(gPillar.fitMode, 'PILLARBOX');
    assert.equal(Math.round(gPillar.height), 540);
    assert.equal(Math.round(gPillar.width), 304);
    assert.equal(Math.round(gPillar.pillarboxLeft), 328);

    // Border & padding insets + top-left object-position
    const gInset = Stage.computeContainedVideoRect(1000, 600, 1920, 804, {
        borderLeft: 2, borderRight: 2, borderTop: 2, borderBottom: 2,
        paddingLeft: 18, paddingRight: 18, paddingTop: 28, paddingBottom: 28,
        objectPosition: 'center top'
    });
    assert.equal(gInset.contentWidth, 960);
    assert.equal(gInset.contentHeight, 540);
    assert.equal(Math.round(gInset.width), 960);
    assert.equal(Math.round(gInset.height), 402);
    assert.equal(Math.round(gInset.top), 30); // borderTop(2) + paddingTop(28)
});

test('VRS-06..VRS-08, VRS-12, VRS-26: attachVideoSubtitleStage refits via ResizeObserver/fullscreen/video.resize and releases all resources on destroy', () => {
    let boxW = 960;
    let boxH = 540;
    const containerEl = createEventHost({
        getBoundingClientRect: () => ({ width: boxW, height: boxH })
    });
    const videoEl = createEventHost({
        videoWidth: 0,
        videoHeight: 0
    });

    const observers = [];
    class FakeResizeObserver {
        constructor(cb) {
            this.cb = cb;
            this.disconnected = false;
            observers.push(this);
        }
        observe(el) { this.observed = el; }
        disconnect() { this.disconnected = true; }
    }

    const win = createEventHost({ ResizeObserver: FakeResizeObserver });
    const doc = createEventHost();
    const rafQueue = [];

    const stage = Stage.attachVideoSubtitleStage({
        containerEl,
        videoEl,
        win,
        doc,
        raf: (fn) => { rafQueue.push(fn); return rafQueue.length; },
        caf: () => {}
    });

    // Before metadata: no inline override
    assert.equal(stage.getGeometry(), null);
    assert.equal(videoEl.style.width, '');

    // Metadata arrives (2.39:1 cinematic)
    videoEl.videoWidth = 1920;
    videoEl.videoHeight = 804;
    videoEl.dispatch('loadedmetadata');
    assert.equal(rafQueue.length, 1);
    rafQueue.shift()();

    assert.equal(videoEl.style.width, '960px');
    assert.equal(videoEl.style.height, '402px');
    assert.equal(containerEl.getAttribute('data-video-fit-mode'), 'LETTERBOX');
    assert.equal(containerEl.style.getPropertyValue('--kl-video-font-base'), '20.1px');

    // Multiple rapid resizes coalesce into 1 rAF
    boxW = 375; boxH = 211;
    observers[0].cb();
    observers[0].cb();
    win.dispatch('resize');
    assert.equal(rafQueue.length, 1, 'Resize events must coalesce into a single rAF pass');
    rafQueue.shift()();
    assert.equal(videoEl.style.width, '375px');
    assert.equal(videoEl.style.height, '157px');

    // Fullscreen expansion (1920x1080)
    boxW = 1920; boxH = 1080;
    doc.dispatch('fullscreenchange');
    rafQueue.shift()();
    assert.equal(videoEl.style.width, '1920px');
    assert.equal(videoEl.style.height, '804px');
    assert.equal(containerEl.style.getPropertyValue('--kl-video-font-base'), '40.2px');

    // Complete teardown releases ResizeObserver, listeners, and inline styles
    stage.destroy();
    assert.equal(observers[0].disconnected, true);
    assert.equal(videoEl.style.width, '');
    assert.equal(videoEl.style.height, '');
    assert.equal((videoEl.listeners.get('loadedmetadata') || []).length, 0);
    assert.equal((win.listeners.get('resize') || []).length, 0);
    assert.equal((doc.listeners.get('fullscreenchange') || []).length, 0);
});

test('VRS-17, VRS-18, VRS-25, VRS-26: createDocumentPipController reparents SAME stage host, copies only safe screen CSS, refits on resize, restores cleanly, and falls back to Native PiP', async () => {
    const parentSlot = createEventHost();
    const stageHostEl = createEventHost();
    const videoEl = createEventHost({ videoWidth: 1920, videoHeight: 804 });
    parentSlot.appendChild(stageHostEl);

    const safeLink = { getAttribute: () => '/css/screen/screen.css', href: 'http://localhost:8080/css/screen/screen.css' };
    const adminUnrelatedLink = { getAttribute: () => '/css/admin-secret.css', href: 'http://localhost:8080/css/admin-secret.css' };
    const mainDoc = createEventHost({
        pictureInPictureEnabled: true,
        querySelectorAll: () => [safeLink, adminUnrelatedLink],
        createElement: (tag) => createEventHost({ tagName: tag.toUpperCase(), textContent: '' })
    });

    const pipHead = createEventHost();
    const pipBody = createEventHost();
    const pipDoc = createEventHost({
        head: pipHead,
        body: pipBody,
        createElement: (tag) => createEventHost({ tagName: tag.toUpperCase(), textContent: '' })
    });
    const pipWin = createEventHost({
        document: pipDoc,
        closed: false,
        close() { this.closed = true; }
    });

    let rebindLog = [];
    let updateScheduled = 0;
    const fakeStageController = {
        rebindWindow(w) { rebindLog.push(w === pipWin ? 'PIP_WIN' : 'MAIN_WIN'); },
        scheduleUpdate() { updateScheduled++; }
    };

    let requestedOpts = null;
    const mainWin = createEventHost({
        documentPictureInPicture: {
            requestWindow: async (opts) => {
                requestedOpts = opts;
                return pipWin;
            }
        }
    });

    const states = [];
    const pip = Stage.createDocumentPipController({
        stageHostEl,
        videoEl,
        stageController: fakeStageController,
        win: mainWin,
        doc: mainDoc,
        onStateChange: (s) => states.push(s)
    });

    assert.equal(pip.getPreferredMode(), 'DOCUMENT_PIP');
    const entered = await pip.enter();
    assert.equal(entered.mode, 'DOCUMENT_PIP');
    assert.equal(requestedOpts.width, 480);
    assert.equal(requestedOpts.height, 201); // matches 2.39:1 aspect!
    assert.equal(stageHostEl.parentNode, pipBody, 'Same stage host must be reparented without second video/HLS');
    assert.equal(stageHostEl.classList.contains('is-doc-pip'), true);
    assert.equal(parentSlot.children.length, 1, 'Placeholder occupies original slot');
    // Only safe screen stylesheet copied (plus inline base style), NOT adminUnrelatedLink
    const copiedLinks = pipHead.children.filter((el) => el.tagName === 'LINK');
    assert.equal(copiedLinks.length, 1);
    assert.equal(copiedLinks[0].href, 'http://localhost:8080/css/screen/screen.css');
    assert.deepEqual(rebindLog, ['PIP_WIN']);

    // Resizing PiP window triggers geometry refit
    pipWin.dispatch('resize');
    assert.equal(updateScheduled, 1);

    // Closing PiP window restores stageHostEl to exact original parent slot
    pipWin.dispatch('pagehide');
    assert.equal(stageHostEl.parentNode, parentSlot);
    assert.equal(stageHostEl.classList.contains('is-doc-pip'), false);
    assert.equal(pip.getMode(), 'NONE');
    assert.deepEqual(rebindLog, ['PIP_WIN', 'MAIN_WIN']);
    pip.destroy();

    // Native Video PiP fallback when Document PiP is unsupported
    let nativePipRequested = 0;
    const nativeVideo = createEventHost({
        disablePictureInPicture: false,
        requestPictureInPicture: async () => { nativePipRequested++; }
    });
    const nativePip = Stage.createDocumentPipController({
        stageHostEl,
        videoEl: nativeVideo,
        stageController: fakeStageController,
        win: createEventHost(), // no documentPictureInPicture
        doc: createEventHost({ pictureInPictureEnabled: true })
    });
    assert.equal(nativePip.getPreferredMode(), 'NATIVE_PIP');
    const nativeEntered = await nativePip.enter();
    assert.equal(nativeEntered.mode, 'NATIVE_PIP');
    assert.equal(nativePipRequested, 1);
    nativePip.destroy();
});

test('VRS-16, VRS-19, VRS-22, VRS-27: AdminVideoPreviewController disables native controls when external bar exists, refits on LEVEL_SWITCHED, and preserves HLS-CORS-FIX01', async () => {
    const capturedConfigs = [];
    const levelSwitchedHandlers = [];
    class FakeHls {
        static isSupported() { return true; }
        static Events = { ERROR: 'hlsError', LEVEL_SWITCHED: 'hlsLevelSwitched' };
        constructor(cfg) { capturedConfigs.push(cfg); }
        on(ev, fn) { if (ev === 'hlsLevelSwitched') levelSwitchedHandlers.push(fn); }
        loadSource() {}
        attachMedia() {}
        stopLoad() {}
        detachMedia() {}
        destroy() {}
    }

    const viewportEl = createEventHost({ getBoundingClientRect: () => ({ width: 520, height: 292 }) });
    const stageBoxEl = createEventHost();
    const controlsEl = createEventHost();
    const videoEl = createEventHost({
        controls: true,
        paused: true,
        muted: false,
        currentTime: 0,
        duration: 100,
        videoWidth: 1920,
        videoHeight: 804,
        canPlayType: () => '',
        pause() { this.paused = true; },
        play() { this.paused = false; return Promise.resolve(); },
        load() {}
    });

    const controller = new FormatterUi.AdminVideoPreviewController({
        videoEl,
        viewportEl,
        stageBoxEl,
        controlsEl,
        playPauseBtn: createEventHost(),
        seekSliderEl: createEventHost(),
        timeDisplayEl: createEventHost(),
        muteBtn: createEventHost(),
        fullscreenBtn: createEventHost(),
        statusEl: createEventHost(),
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        fetchFn: async () => ({
            ok: true,
            status: 200,
            json: async () => ({ available: true, mode: 'HLS', manifestUrl: '/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8' })
        }),
        win: createEventHost(),
        doc: createEventHost(),
        urlApi: { createObjectURL: () => 'blob:1', revokeObjectURL() {} },
        hlsLoader: async () => FakeHls
    });

    // Native <video controls> disabled so Chrome never shifts subtitles up by ~20%
    assert.equal(videoEl.controls, false);
    assert.equal(videoEl.style.width, '520px');
    assert.equal(videoEl.style.height, '218px');

    await controller.loadVideo();
    assert.equal(capturedConfigs.length, 1);
    assert.equal(capturedConfigs[0].xhrSetup, undefined, 'HLS-CORS-FIX01 must remain intact');
    assert.equal(levelSwitchedHandlers.length, 1);

    // Rendition switch updates fitted geometry cleanly
    videoEl.videoWidth = 1280;
    videoEl.videoHeight = 536;
    levelSwitchedHandlers[0]();
    assert.equal(videoEl.style.width, '520px');
    assert.equal(videoEl.style.height, '218px');

    controller.destroy();
    assert.equal(controller.destroyed, true);
    assert.equal(videoEl.style.width, '');
});

test('UD-12 / ODC-01: Public ScreenPlayer fits stage cleanly, removes in-page mini-player and I shortcut, and preserves PiP', () => {
    const parent = createEventHost();
    const wrap = createEventHost({
        id: 'screenPlayerWrap',
        getBoundingClientRect: () => ({ width: 960, height: 540 }),
        querySelector: () => null
    });
    const video = createEventHost({
        videoWidth: 1920,
        videoHeight: 804,
        paused: true,
        readyState: 2,
        currentTime: 12,
        duration: 120,
        querySelectorAll: () => []
    });
    const errorEl = createEventHost({ id: 'screenPlayerError', hidden: true, querySelector: () => null });
    const controlsEl = createEventHost({ id: 'screenPlayerControls' });
    const pipBtn = createEventHost({ id: 'screenPlayerPipBtn', hidden: true });
    parent.appendChild(wrap);

    const bySelector = {
        '.screen-watch-video': video,
        '#screenPlayerError': errorEl,
        '#screenPlayerWrap': wrap,
        '#screenPlayerControls': controlsEl,
        '#screenPlayerPipBtn': pipBtn
    };
    const fakeDoc = createEventHost({
        querySelector: (sel) => bySelector[sel] || null,
        createElement: (tag) => createEventHost({ tagName: tag.toUpperCase(), textContent: '' })
    });
    wrap.ownerDocument = fakeDoc;

    const player = ScreenPlayer.init(fakeDoc, { videoSubtitleStage: Stage });
    assert.ok(player);
    assert.equal(video.style.width, '960px');
    assert.equal(video.style.height, '402px');

    // UD-12: In-page Mini-player API and shortcut are completely removed
    assert.equal(player.miniBtn, undefined);
    assert.equal(player.toggleMiniPlayer, undefined);
    assert.equal(player.isMiniPlayerActive, undefined);
    assert.equal(player.pipBtn, pipBtn, 'Single PiP control remains wired');

    let preventCalled = false;
    const iHandled = player.handleKeyDown({ key: 'i', preventDefault() { preventCalled = true; } });
    assert.equal(iHandled, false, 'Lowercase i shortcut must no longer activate mini-player');
    assert.equal(preventCalled, false);
    const upperIHandled = player.handleKeyDown({ key: 'I', preventDefault() { preventCalled = true; } });
    assert.equal(upperIHandled, false, 'Uppercase I shortcut must no longer activate mini-player');
    assert.equal(wrap.classList.contains('is-mini-player'), false);
    assert.equal(parent.children.length, 1, 'No mini-player placeholder inserted');

    player.destroy();
    assert.equal(video.style.width, '');
});
