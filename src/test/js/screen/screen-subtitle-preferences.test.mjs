import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Prefs = require('../../../main/resources/static/js/screen/screen-subtitle-preferences.js');
const Stage = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');

function createMemoryStorage(initial = {}) {
    const map = new Map(Object.entries(initial));
    return {
        getItem(k) { return map.has(k) ? map.get(k) : null; },
        setItem(k, v) { map.set(k, String(v)); },
        removeItem(k) { map.delete(k); },
        dump() { return Object.fromEntries(map.entries()); }
    };
}

function createFakeDom(extra = {}) {
    const attrs = new Map();
    const classes = new Set();
    const listeners = new Map();
    const children = [];
    const node = {
        attrs,
        classes,
        listeners,
        children,
        parentNode: null,
        nextSibling: null,
        id: '',
        textContent: '',
        disabled: false,
        hidden: false,
        style: {},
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
        setAttribute(k, v) { attrs.set(k, String(v)); if (k === 'id') node.id = String(v); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        removeAttribute(k) { attrs.delete(k); },
        addEventListener(ev, fn) {
            if (!listeners.has(ev)) listeners.set(ev, []);
            listeners.get(ev).push(fn);
        },
        removeEventListener(ev, fn) {
            const arr = listeners.get(ev);
            if (!arr) return;
            const i = arr.indexOf(fn);
            if (i >= 0) arr.splice(i, 1);
        },
        dispatch(ev, payload = {}) {
            const arr = (listeners.get(ev) || []).slice();
            for (const fn of arr) fn({ currentTarget: node, target: node, preventDefault() {}, stopPropagation() {}, ...payload });
        },
        click() { node.dispatch('click'); },
        appendChild(child) {
            if (child.parentNode && child.parentNode !== node) child.parentNode.removeChild(child);
            if (children.length > 0) children[children.length - 1].nextSibling = child;
            child.parentNode = node;
            child.nextSibling = null;
            children.push(child);
            return child;
        },
        insertBefore(newNode, refNode) {
            const idx = refNode ? children.indexOf(refNode) : -1;
            if (idx < 0) return node.appendChild(newNode);
            children.splice(idx, 0, newNode);
            newNode.parentNode = node;
            return newNode;
        },
        removeChild(child) {
            const idx = children.indexOf(child);
            if (idx >= 0) {
                children.splice(idx, 1);
                child.parentNode = null;
                child.nextSibling = null;
            }
            return child;
        },
        ...extra
    };
    return node;
}

function createFakeDocument() {
    const head = createFakeDom({ tagName: 'HEAD' });
    const body = createFakeDom({ tagName: 'BODY' });
    const doc = createFakeDom({
        head,
        body,
        createElement(tag) {
            return createFakeDom({ tagName: String(tag).toUpperCase() });
        },
        getElementById(id) {
            for (const ch of head.children) {
                if (ch.id === id) return ch;
            }
            return null;
        },
        querySelector(sel) {
            if (sel === 'style[data-kl-viewer-subtitle-prefs="true"]') {
                return head.children.find((c) => c.getAttribute('data-kl-viewer-subtitle-prefs') === 'true') || null;
            }
            return null;
        },
        querySelectorAll() { return []; }
    });
    return doc;
}

test('VSP-01 & VSP-05: Default preferences emit zero CSS overrides so authored WebVTT STYLE renders untouched', () => {
    const def = Prefs.createDefaultPreferences();
    assert.deepEqual(def, { size: 'medium', font: 'default', appearance: 'default' });
    assert.equal(Prefs.isDefaultPreferences(def), true);
    assert.equal(Prefs.buildViewerCueStyleCss(def), '');

    const doc = createFakeDocument();
    const css = Prefs.applyPreferencesToDocument(doc, def);
    assert.equal(css, '');
    assert.equal(doc.head.children.length, 0, 'No override <style> element should be injected when using movie defaults');
});

test('VSP-02, VSP-03, VSP-04, VSP-07 (Corrective01): Size scales relative to authored track/per-cue sizes via ::-webkit-media-text-track-display without replacing ::cue font-size, preserving authored inheritance and rule isolation', () => {
    // Size-only override MUST target ::-webkit-media-text-track-display (child of browser live base
    // font-size container) and MUST NOT emit ::cue { font-size: ... } which would replace authored 70%–160% track sizes.
    const largeCss = Prefs.buildViewerCueStyleCss({ size: 'large', font: 'default', appearance: 'default' });
    assert.equal(largeCss, 'video.screen-watch-video::-webkit-media-text-track-display { font-size: 130% !important; }');
    assert.ok(!largeCss.includes('::cue'), 'Size-only rule must not replace authored ::cue or ::cue(.kl-cN) font-size');
    assert.ok(!largeCss.includes('color:'));
    assert.ok(!largeCss.includes('font-family:'));
    assert.ok(!largeCss.includes('background-color:'));

    const smallCss = Prefs.buildViewerCueStyleCss({ size: 'small', font: 'default', appearance: 'default' });
    assert.equal(smallCss, 'video.screen-watch-video::-webkit-media-text-track-display { font-size: 80% !important; }');
    assert.equal(Prefs.SIZE_PRESETS.small.scaleFactor, 0.8);
    assert.equal(Prefs.SIZE_PRESETS.medium.scaleFactor, 1.0);
    assert.equal(Prefs.SIZE_PRESETS.large.scaleFactor, 1.3);

    // Font-only override uses selective lock-aware selectors (never ::cue(*) which would clobber locked cues)
    const serifCss = Prefs.buildViewerCueStyleCss({ size: 'medium', font: 'serif', appearance: 'default' });
    assert.ok(serifCss.includes('video.screen-watch-video:not(.kl-has-locked-cues)::cue'));
    assert.ok(serifCss.includes('video.screen-watch-video:not(.kl-has-locked-cues)::cue(c:not(.kl-lock))'));
    assert.ok(serifCss.includes('video.screen-watch-video.kl-has-locked-cues::cue(.kl-ul)'));
    assert.ok(!serifCss.includes('::cue(*)'), 'Must not emit broad ::cue(*) wildcard that overrides locked cues');
    assert.ok(serifCss.includes('Noto Serif'));
    assert.ok(serifCss.includes('Songti SC'));
    assert.ok(!serifCss.includes('font-size:'));
    assert.ok(!serifCss.includes('color:'));

    // Appearance-only override sets color/bg/shadow without touching font-size or font-family
    const yellowCss = Prefs.buildViewerCueStyleCss({ size: 'medium', font: 'default', appearance: 'yellow-dark-bg' });
    assert.ok(yellowCss.includes('color: #fde047 !important;'));
    assert.ok(yellowCss.includes('background-color: rgba(0, 0, 0, 0.82) !important;'));
    assert.ok(yellowCss.includes('text-shadow:'));
    assert.ok(!yellowCss.includes('font-size:'));
    assert.ok(!yellowCss.includes('font-family:'));

    // Combined size + font + appearance MUST keep ::-webkit-media-text-track-display in a SEPARATE rule from ::cue
    // so browsers that ignore the vendor pseudo-element still apply font-family and appearance cleanly.
    const combinedCss = Prefs.buildViewerCueStyleCss({ size: 'large', font: 'serif', appearance: 'yellow-dark-bg' });
    const ruleLines = combinedCss.split('\n');
    assert.equal(ruleLines.length, 2);
    assert.equal(ruleLines[0], 'video.screen-watch-video::-webkit-media-text-track-display { font-size: 130% !important; }');
    assert.ok(ruleLines[1].startsWith('video.screen-watch-video:not(.kl-has-locked-cues)::cue, video.screen-watch-video:not(.kl-has-locked-cues)::cue(c:not(.kl-lock)), video.screen-watch-video.kl-has-locked-cues::cue(.kl-ul) {'));
    assert.ok(!ruleLines[1].includes('font-size:'), 'Combined ::cue rule must never inject font-size');

    // Resetting ONLY size to medium preserves independent font & appearance overrides
    const mediumWithSerif = Prefs.buildViewerCueStyleCss({ size: 'medium', font: 'serif', appearance: 'white-dark-bg' });
    assert.ok(!mediumWithSerif.includes('::-webkit-media-text-track-display'));
    assert.ok(!mediumWithSerif.includes('font-size:'));
    assert.ok(mediumWithSerif.includes('Noto Serif'));
    assert.ok(mediumWithSerif.includes('rgba(0, 0, 0, 0.78)'));

    const whiteShadowCss = Prefs.buildViewerCueStyleCss({ size: 'medium', font: 'default', appearance: 'white-shadow' });
    assert.ok(whiteShadowCss.includes('color: #ffffff !important;'));
    assert.ok(whiteShadowCss.includes('background-color: transparent !important;'));

    const whiteDarkCss = Prefs.buildViewerCueStyleCss({ size: 'medium', font: 'default', appearance: 'white-dark-bg' });
    assert.ok(whiteDarkCss.includes('background-color: rgba(0, 0, 0, 0.78) !important;'));
});

test('Corrective01: Multiplicative relative scaling invariants across no-STYLE, 70%/100%/120%/150%/160% authored sizes, per-cue 130% coexistence, non-compounding transitions, and track switching', () => {
    // Verify exact CSS cascade multiplication math (basePx * displayScale * trackAuthoredPct * perCuePct)
    // without clamping to Admin authoring limits (70%..160%).
    const authoredTrackPcts = [null, 70, 100, 120, 150, 160];
    const expectedEffective = {
        null: { small: 80, medium: 100, large: 130 },
        70: { small: 56, medium: 70, large: 91 },
        100: { small: 80, medium: 100, large: 130 },
        120: { small: 96, medium: 120, large: 156 },
        150: { small: 120, medium: 150, large: 195 },
        160: { small: 128, medium: 160, large: 208 }
    };

    for (const authored of authoredTrackPcts) {
        const trackPct = authored === null ? 100 : authored;
        for (const mode of ['small', 'medium', 'large']) {
            const css = Prefs.buildViewerCueStyleCss({ size: mode, font: 'default', appearance: 'default' });
            const scaleMatch = /font-size:\s*(\d+)%/.exec(css);
            const displayScale = scaleMatch ? (Number(scaleMatch[1]) / 100) : 1.0;
            const effectivePct = Number((trackPct * displayScale).toFixed(2));
            assert.equal(effectivePct, expectedEffective[String(authored)][mode]);
        }
        // Strict ordering: Small < Medium (authored default) < Large
        const smallEff = trackPct * Prefs.SIZE_PRESETS.small.scaleFactor;
        const medEff = trackPct * Prefs.SIZE_PRESETS.medium.scaleFactor;
        const largeEff = trackPct * Prefs.SIZE_PRESETS.large.scaleFactor;
        assert.ok(smallEff < medEff && medEff < largeEff, `Expected Small < Medium < Large for authored=${authored}`);
    }

    // Track-wide 150% combined with per-cue 130% scales proportionally (156% / 195% / 253.5%)
    const authoredCombined = 150 * 1.3; // 195%
    assert.equal(Number((authoredCombined * Prefs.SIZE_PRESETS.small.scaleFactor).toFixed(2)), 156);
    assert.equal(Number((authoredCombined * Prefs.SIZE_PRESETS.medium.scaleFactor).toFixed(2)), 195);
    assert.equal(Number((authoredCombined * Prefs.SIZE_PRESETS.large.scaleFactor).toFixed(2)), 253.5);

    // Repeated Small -> Large -> Small -> Large -> Medium transitions never compound in DOM <style>
    const doc = createFakeDocument();
    const seq = ['small', 'large', 'small', 'large', 'small', 'medium', 'large'];
    for (const sz of seq) {
        Prefs.applyPreferencesToDocument(doc, { size: sz, font: 'default', appearance: 'default' });
    }
    const styleEl = doc.getElementById(Prefs.STYLE_ELEMENT_ID);
    assert.ok(styleEl);
    assert.equal(styleEl.textContent, 'video.screen-watch-video::-webkit-media-text-track-display { font-size: 130% !important; }');

    // Switching back to Medium removes the style element completely when no other overrides are active
    Prefs.applyPreferencesToDocument(doc, { size: 'medium', font: 'default', appearance: 'default' });
    assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);

    // Switching back to Medium while font='sans' is active removes ONLY display size rule and preserves font rule
    Prefs.applyPreferencesToDocument(doc, { size: 'large', font: 'sans', appearance: 'default' });
    assert.ok(doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('::-webkit-media-text-track-display'));
    Prefs.applyPreferencesToDocument(doc, { size: 'medium', font: 'sans', appearance: 'default' });
    const afterMed = doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent;
    assert.ok(!afterMed.includes('::-webkit-media-text-track-display'));
    assert.ok(afterMed.includes('Be Vietnam Pro'));
});

test('VSP-06, VSP-08, VSP-10: localStorage persistence, schema validation, corrupt/blocked storage safety, and clean reset removal', () => {
    const storage = createMemoryStorage();
    assert.deepEqual(Prefs.loadPreferences(storage), { size: 'medium', font: 'default', appearance: 'default' });

    const saved = Prefs.savePreferences(storage, { size: 'large', font: 'sans', appearance: 'yellow-dark-bg' });
    assert.equal(saved.saved, true);
    assert.equal(saved.cleared, false);
    assert.ok(storage.getItem(Prefs.STORAGE_KEY).includes('"version":1'));
    assert.deepEqual(Prefs.loadPreferences(storage), { size: 'large', font: 'sans', appearance: 'yellow-dark-bg' });

    // Saving defaults clears the storage key cleanly
    const backToDefault = Prefs.savePreferences(storage, { size: 'medium', font: 'default', appearance: 'default' });
    assert.equal(backToDefault.cleared, true);
    assert.equal(storage.getItem(Prefs.STORAGE_KEY), null);

    // Corrupt JSON, wrong version, and invalid enum values fail safely to defaults
    const corruptStorage = createMemoryStorage({ [Prefs.STORAGE_KEY]: '{not-valid-json' });
    assert.deepEqual(Prefs.loadPreferences(corruptStorage), { size: 'medium', font: 'default', appearance: 'default' });

    const oldVersionStorage = createMemoryStorage({ [Prefs.STORAGE_KEY]: JSON.stringify({ version: 99, size: 'large' }) });
    assert.deepEqual(Prefs.loadPreferences(oldVersionStorage), { size: 'medium', font: 'default', appearance: 'default' });

    const unknownValuesStorage = createMemoryStorage({
        [Prefs.STORAGE_KEY]: JSON.stringify({ version: 1, size: 'huge', font: 'comic', appearance: 'rainbow' })
    });
    assert.deepEqual(Prefs.loadPreferences(unknownValuesStorage), { size: 'medium', font: 'default', appearance: 'default' });

    // Throwing/blocked storage never throws
    const blockedStorage = {
        getItem() { throw new Error('SecurityError'); },
        setItem() { throw new Error('QuotaExceededError'); },
        removeItem() { throw new Error('SecurityError'); }
    };
    assert.deepEqual(Prefs.loadPreferences(blockedStorage), { size: 'medium', font: 'default', appearance: 'default' });
    assert.equal(Prefs.savePreferences(blockedStorage, { size: 'large' }).saved, false);
    assert.deepEqual(Prefs.clearPreferences(blockedStorage), { size: 'medium', font: 'default', appearance: 'default' });
});

test('VSP-09 & VSP-11..VSP-14: ScreenPlayer integrates simplified viewer subtitle settings, live Document PiP sync, reload persistence, and clean teardown', async () => {
    const storage = createMemoryStorage({
        [Prefs.STORAGE_KEY]: JSON.stringify({ version: 1, size: 'small', font: 'serif', appearance: 'white-dark-bg' })
    });

    const doc = createFakeDocument();
    const pipDoc = createFakeDocument();
    const pipWin = createFakeDom({
        document: pipDoc,
        closed: false,
        close() { this.closed = true; }
    });

    const sizeBtns = ['small', 'medium', 'large'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-size', v);
        return b;
    });
    const fontBtns = ['default', 'sans', 'serif'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-font', v);
        return b;
    });
    const appBtns = ['default', 'white-shadow', 'white-dark-bg', 'yellow-dark-bg'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-appearance', v);
        return b;
    });
    const resetBtn = createFakeDom({ tagName: 'BUTTON', id: 'screenPlayerSubtitleStyleResetBtn' });
    const subStyleSection = createFakeDom({
        id: 'screenPlayerSubtitleStyleSettings',
        querySelectorAll(sel) {
            if (sel === '[data-sub-size]') return sizeBtns;
            if (sel === '[data-sub-font]') return fontBtns;
            if (sel === '[data-sub-appearance]') return appBtns;
            return [];
        }
    });

    const video = createFakeDom({
        tagName: 'VIDEO',
        videoWidth: 1920,
        videoHeight: 804,
        paused: true,
        volume: 1,
        muted: false,
        currentTime: 0,
        duration: 1200,
        querySelectorAll() { return []; }
    });
    const playerWrap = createFakeDom({ id: 'screenPlayerWrap' });
    const hostSlot = createFakeDom();
    hostSlot.appendChild(playerWrap);
    playerWrap.appendChild(video);

    const errorContainer = createFakeDom({ id: 'screenPlayerError', querySelector() { return null; } });
    const pipBtn = createFakeDom({ id: 'screenPlayerPipBtn' });

    const rootContext = {
        head: doc.head,
        body: doc.body,
        fullscreenElement: null,
        createElement: doc.createElement,
        getElementById: doc.getElementById,
        querySelector(sel) {
            if (sel === '.screen-watch-video' || sel === 'video') return video;
            if (sel === '#screenPlayerError') return errorContainer;
            if (sel === '#screenPlayerWrap') return playerWrap;
            if (sel === '#screenPlayerPipBtn') return pipBtn;
            if (sel === '#screenPlayerSubtitleStyleSettings') return subStyleSection;
            if (sel === '#screenPlayerSubtitleStyleResetBtn') return resetBtn;
            if (sel === 'style[data-kl-viewer-subtitle-prefs="true"]') return doc.querySelector(sel);
            return null;
        },
        querySelectorAll() { return []; },
        addEventListener() {},
        removeEventListener() {}
    };

    // Provide a fake Document PiP API + supported CSS.supports capability on global window for this test
    const prevWindow = globalThis.window;
    const unsupportedNote = createFakeDom({ tagName: 'DIV', id: 'screenPlayerSubtitleSizeUnsupportedNote', hidden: true });
    const origQuerySelector = rootContext.querySelector;
    rootContext.querySelector = (sel) => {
        if (sel === '#screenPlayerSubtitleSizeUnsupportedNote') return unsupportedNote;
        return origQuerySelector(sel);
    };
    globalThis.window = {
        CSS: {
            supports: (query) => query === Prefs.RELATIVE_SIZE_SELECTOR_QUERY
        },
        addEventListener() {},
        removeEventListener() {},
        documentPictureInPicture: {
            requestWindow: async () => pipWin
        }
    };

    try {
        const player = ScreenPlayer.init(rootContext, {
            storage,
            subtitlePreferences: Prefs,
            videoSubtitleStage: Stage
        });

        assert.equal(player.isSubtitleRelativeSizeSupported(), true);
        assert.equal(unsupportedNote.hidden, true, 'Unsupported notice must stay hidden on supported browsers');
        assert.equal(sizeBtns[0].disabled, false);
        assert.equal(sizeBtns[1].disabled, false);
        assert.equal(sizeBtns[2].disabled, false);

        // 1. Loaded preferences from storage are immediately reflected in UI + main document <style>
        assert.deepEqual(player.getSubtitlePreferences(), { size: 'small', font: 'serif', appearance: 'white-dark-bg' });
        assert.equal(sizeBtns[0].classList.contains('is-active'), true);
        assert.equal(fontBtns[2].classList.contains('is-active'), true);
        assert.equal(appBtns[2].classList.contains('is-active'), true);
        assert.equal(resetBtn.disabled, false);
        const mainStyle = doc.getElementById(Prefs.STYLE_ELEMENT_ID);
        assert.ok(mainStyle && mainStyle.textContent.includes('::-webkit-media-text-track-display { font-size: 80% !important; }'));

        // 2. Enter Document PiP -> viewer preference <style> is copied into PiP document
        pipBtn.click();
        await new Promise((r) => setTimeout(r, 10));
        assert.equal(player.getPipMode(), 'DOCUMENT_PIP');
        const pipStyleInitial = pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID);
        assert.ok(pipStyleInitial && pipStyleInitial.textContent.includes('::-webkit-media-text-track-display { font-size: 80% !important; }'));

        // 3. Changing viewer preference while in Document PiP updates BOTH main and PiP documents live
        sizeBtns[2].click(); // 'large'
        appBtns[3].click();  // 'yellow-dark-bg'
        assert.deepEqual(player.getSubtitlePreferences(), { size: 'large', font: 'serif', appearance: 'yellow-dark-bg' });
        assert.ok(doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('::-webkit-media-text-track-display { font-size: 130% !important; }'));
        assert.ok(doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('#fde047'));
        assert.ok(pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('::-webkit-media-text-track-display { font-size: 130% !important; }'));
        assert.ok(pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('#fde047'));

        // 3b. Selecting Medium resets ONLY size while preserving serif + yellow-dark-bg in both main and PiP docs
        sizeBtns[1].click(); // 'medium'
        assert.deepEqual(player.getSubtitlePreferences(), { size: 'medium', font: 'serif', appearance: 'yellow-dark-bg' });
        assert.ok(!doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('::-webkit-media-text-track-display'));
        assert.ok(doc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('#fde047'));
        assert.ok(!pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('::-webkit-media-text-track-display'));
        assert.ok(pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID).textContent.includes('#fde047'));
        sizeBtns[2].click(); // restore 'large' for reload persistence assertion below

        // 4. Persisted to localStorage so a fresh player instance on reload/another episode inherits it
        const savedJson = JSON.parse(storage.getItem(Prefs.STORAGE_KEY));
        assert.equal(savedJson.size, 'large');
        assert.equal(savedJson.appearance, 'yellow-dark-bg');

        // 5. Clicking Restore movie defaults clears overrides in main doc, PiP doc, and localStorage
        resetBtn.click();
        assert.deepEqual(player.getSubtitlePreferences(), { size: 'medium', font: 'default', appearance: 'default' });
        assert.equal(resetBtn.disabled, true);
        assert.equal(storage.getItem(Prefs.STORAGE_KEY), null);
        assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);
        assert.equal(pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID), null);

        // 6. Destroy cleans up listeners and injected style cleanly
        player.setSubtitlePreferences({ size: 'large' }, true);
        assert.ok(doc.getElementById(Prefs.STYLE_ELEMENT_ID));
        player.destroy();
        assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);
        assert.equal((sizeBtns[0].listeners.get('click') || []).length, 0);
        assert.equal((resetBtn.listeners.get('click') || []).length, 0);
    } finally {
        globalThis.window = prevWindow;
    }
});

test('VSP-15 & Owner UX Revision: watch.html exposes ONLY simplified Netflix-inspired viewer presets (zero color pickers, sliders, weight/italic/underline toggles, or viewer positioning controls)', () => {
    const watchHtmlPath = path.resolve(process.cwd(), 'src/main/resources/templates/screen/watch.html');
    const html = fs.readFileSync(watchHtmlPath, 'utf8');
    const start = html.indexOf('id="screenPlayerSubtitleStyleSettings"');
    assert.ok(start > 0, 'watch.html must include #screenPlayerSubtitleStyleSettings');
    const end = html.indexOf('id="screenPlayerHybridSettings"', start);
    assert.ok(end > start);
    const sectionHtml = html.slice(start, end);

    // Required simplified controls
    assert.ok(sectionHtml.includes('Kiểu phụ đề'));
    assert.ok(sectionHtml.includes('data-sub-size="small"'));
    assert.ok(sectionHtml.includes('data-sub-size="medium"'));
    assert.ok(sectionHtml.includes('data-sub-size="large"'));
    assert.ok(sectionHtml.includes('data-sub-font="default"'));
    assert.ok(sectionHtml.includes('data-sub-font="sans"'));
    assert.ok(sectionHtml.includes('data-sub-font="serif"'));
    assert.ok(sectionHtml.includes('data-sub-appearance="default"'));
    assert.ok(sectionHtml.includes('data-sub-appearance="white-shadow"'));
    assert.ok(sectionHtml.includes('data-sub-appearance="white-dark-bg"'));
    assert.ok(sectionHtml.includes('data-sub-appearance="yellow-dark-bg"'));
    assert.ok(sectionHtml.includes('id="screenPlayerSubtitleStyleResetBtn"'));
    assert.ok(sectionHtml.includes('Khôi phục mặc định phim'));

    // Strictly forbidden complex viewer controls per Owner UX Revision
    assert.ok(!sectionHtml.includes('type="color"'), 'Viewer menu must NOT expose color pickers');
    assert.ok(!sectionHtml.includes('type="range"'), 'Viewer menu must NOT expose opacity/position sliders');
    assert.ok(!sectionHtml.includes('type="checkbox"'), 'Viewer menu must NOT expose bold/italic/underline checkboxes');
    assert.ok(!/lineAlign|vttFmt|position:/i.test(sectionHtml), 'Viewer menu must NOT expose WebVTT positioning controls');
    assert.ok(html.includes('/js/screen/screen-subtitle-preferences.js'), 'watch.html must load screen-subtitle-preferences.js');
    assert.ok(sectionHtml.includes('id="screenPlayerSubtitleSizeUnsupportedNote"'), 'watch.html must include unsupported size notice hook');
    assert.ok(sectionHtml.includes(Prefs.SIZE_UNSUPPORTED_MESSAGE), 'watch.html must include exact Vietnamese unsupported size copy');
});

test('COMPATIBILITY01: Capability guard detects CSS.supports cleanly, fails closed on missing/throwing CSS.supports, disables size controls on unsupported browsers without erasing stored size, and keeps font/appearance/reset operational', async () => {
    // 1. Unit checks for supportsRelativeSizeScaling
    assert.equal(Prefs.supportsRelativeSizeScaling({ CSS: { supports: (q) => q === 'selector(video::-webkit-media-text-track-display)' } }), true);
    assert.equal(Prefs.supportsRelativeSizeScaling({ CSS: { supports: () => false } }), false);
    assert.equal(Prefs.supportsRelativeSizeScaling({ CSS: {} }), false);
    assert.equal(Prefs.supportsRelativeSizeScaling({}), false);
    assert.equal(Prefs.supportsRelativeSizeScaling(null), false);
    assert.equal(Prefs.supportsRelativeSizeScaling({ CSS: { supports() { throw new Error('unsupported'); } } }), false);

    // 2. buildViewerCueStyleCss with relativeSizeSupported=false omits ONLY display size rule while keeping font & appearance
    assert.equal(
        Prefs.buildViewerCueStyleCss({ size: 'large', font: 'default', appearance: 'default' }, null, { relativeSizeSupported: false }),
        '',
        'Unsupported size-only preference must emit empty CSS to preserve movie-authored size'
    );
    const partialUnsupportedCss = Prefs.buildViewerCueStyleCss(
        { size: 'large', font: 'serif', appearance: 'yellow-dark-bg' },
        null,
        { relativeSizeSupported: false }
    );
    assert.ok(!partialUnsupportedCss.includes('::-webkit-media-text-track-display'));
    assert.ok(!partialUnsupportedCss.includes('font-size:'));
    assert.ok(partialUnsupportedCss.includes('Noto Serif'));
    assert.ok(partialUnsupportedCss.includes('#fde047'));

    // 3. Full ScreenPlayer integration on an UNSUPPORTED browser (CSS.supports returns false)
    //    with a valid stored size='large' from another browser in localStorage.
    const storage = createMemoryStorage({
        [Prefs.STORAGE_KEY]: JSON.stringify({ version: 1, size: 'large', font: 'default', appearance: 'default' })
    });
    const doc = createFakeDocument();
    const pipDoc = createFakeDocument();
    const pipWin = createFakeDom({ document: pipDoc, closed: false, close() { this.closed = true; } });
    const sizeBtns = ['small', 'medium', 'large'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-size', v);
        return b;
    });
    const fontBtns = ['default', 'sans', 'serif'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-font', v);
        return b;
    });
    const appBtns = ['default', 'white-shadow', 'white-dark-bg', 'yellow-dark-bg'].map((v) => {
        const b = createFakeDom({ tagName: 'BUTTON' });
        b.setAttribute('data-sub-appearance', v);
        return b;
    });
    const resetBtn = createFakeDom({ tagName: 'BUTTON', id: 'screenPlayerSubtitleStyleResetBtn' });
    const unsupportedNote = createFakeDom({
        tagName: 'DIV',
        id: 'screenPlayerSubtitleSizeUnsupportedNote',
        hidden: true,
        textContent: Prefs.SIZE_UNSUPPORTED_MESSAGE
    });
    const subStyleSection = createFakeDom({
        id: 'screenPlayerSubtitleStyleSettings',
        querySelectorAll(sel) {
            if (sel === '[data-sub-size]') return sizeBtns;
            if (sel === '[data-sub-font]') return fontBtns;
            if (sel === '[data-sub-appearance]') return appBtns;
            return [];
        }
    });
    const video = createFakeDom({
        tagName: 'VIDEO', videoWidth: 1920, videoHeight: 804, paused: true, volume: 1, muted: false, currentTime: 0, duration: 1200,
        querySelectorAll() { return []; }
    });
    const playerWrap = createFakeDom({ id: 'screenPlayerWrap' });
    const hostSlot = createFakeDom();
    hostSlot.appendChild(playerWrap);
    playerWrap.appendChild(video);
    const errorContainer = createFakeDom({ id: 'screenPlayerError', querySelector() { return null; } });
    const pipBtn = createFakeDom({ id: 'screenPlayerPipBtn' });

    const rootContext = {
        head: doc.head,
        body: doc.body,
        fullscreenElement: null,
        createElement: doc.createElement,
        getElementById: doc.getElementById,
        querySelector(sel) {
            if (sel === '.screen-watch-video' || sel === 'video') return video;
            if (sel === '#screenPlayerError') return errorContainer;
            if (sel === '#screenPlayerWrap') return playerWrap;
            if (sel === '#screenPlayerPipBtn') return pipBtn;
            if (sel === '#screenPlayerSubtitleStyleSettings') return subStyleSection;
            if (sel === '#screenPlayerSubtitleStyleResetBtn') return resetBtn;
            if (sel === '#screenPlayerSubtitleSizeUnsupportedNote') return unsupportedNote;
            if (sel === 'style[data-kl-viewer-subtitle-prefs="true"]') return doc.querySelector(sel);
            return null;
        },
        querySelectorAll() { return []; },
        addEventListener() {},
        removeEventListener() {}
    };

    const prevWindow = globalThis.window;
    globalThis.window = {
        CSS: { supports: () => false },
        addEventListener() {},
        removeEventListener() {},
        documentPictureInPicture: { requestWindow: async () => pipWin }
    };

    try {
        const player = ScreenPlayer.init(rootContext, {
            storage,
            subtitlePreferences: Prefs,
            videoSubtitleStage: Stage
        });

        assert.equal(player.isSubtitleRelativeSizeSupported(), false);
        assert.equal(unsupportedNote.hidden, false, 'Unsupported notice must be visible when selector is unsupported');
        assert.equal(unsupportedNote.textContent, 'Trình duyệt hiện tại chưa hỗ trợ thay đổi cỡ chữ phụ đề.');

        // All size buttons disabled & NEVER misleadingly marked active/checked despite stored size='large'
        for (const btn of sizeBtns) {
            assert.equal(btn.disabled, true);
            assert.equal(btn.getAttribute('aria-disabled'), 'true');
            assert.equal(btn.getAttribute('aria-checked'), 'false');
            assert.equal(btn.classList.contains('is-active'), false);
            assert.equal(btn.getAttribute('aria-describedby'), 'screenPlayerSubtitleSizeUnsupportedNote');
        }
        // No override <style> injected & stored size='large' NOT erased in localStorage
        assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);
        assert.equal(JSON.parse(storage.getItem(Prefs.STORAGE_KEY)).size, 'large');
        assert.equal(resetBtn.disabled, true, 'Reset stays disabled when no applicable override is active');

        // Clicking Small or Large is ignored and preserves stored size='large'
        sizeBtns[0].click();
        assert.equal(JSON.parse(storage.getItem(Prefs.STORAGE_KEY)).size, 'large');
        assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);

        // Changing font & appearance works normally, syncs to Document PiP, and preserves stored size='large'
        fontBtns[2].click(); // serif
        appBtns[3].click();  // yellow-dark-bg
        assert.equal(resetBtn.disabled, false);
        assert.equal(fontBtns[2].classList.contains('is-active'), true);
        assert.equal(appBtns[3].classList.contains('is-active'), true);
        const mainStyle = doc.getElementById(Prefs.STYLE_ELEMENT_ID);
        assert.ok(mainStyle && mainStyle.textContent.includes('Noto Serif') && mainStyle.textContent.includes('#fde047'));
        assert.ok(!mainStyle.textContent.includes('::-webkit-media-text-track-display'));
        assert.equal(JSON.parse(storage.getItem(Prefs.STORAGE_KEY)).size, 'large', 'Stored size must survive font/appearance edits');

        pipBtn.click();
        await new Promise((r) => setTimeout(r, 10));
        const pipStyle = pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID);
        assert.ok(pipStyle && pipStyle.textContent.includes('#fde047') && !pipStyle.textContent.includes('::-webkit-media-text-track-display'));

        // Reset restores authored font & appearance, clears <style> in main & PiP docs, and STILL preserves stored size='large'
        resetBtn.click();
        assert.equal(doc.getElementById(Prefs.STYLE_ELEMENT_ID), null);
        assert.equal(pipDoc.getElementById(Prefs.STYLE_ELEMENT_ID), null);
        assert.equal(resetBtn.disabled, true);
        const storedAfterReset = JSON.parse(storage.getItem(Prefs.STORAGE_KEY));
        assert.equal(storedAfterReset.size, 'large');
        assert.equal(storedAfterReset.font, 'default');
        assert.equal(storedAfterReset.appearance, 'default');

        player.destroy();

        // 4. Missing CSS.supports fallback also disables size controls safely without throwing
        globalThis.window = { addEventListener() {}, removeEventListener() {} };
        const fallbackPlayer = ScreenPlayer.init(rootContext, {
            storage: createMemoryStorage(),
            subtitlePreferences: Prefs,
            videoSubtitleStage: Stage
        });
        assert.equal(fallbackPlayer.isSubtitleRelativeSizeSupported(), false);
        assert.equal(unsupportedNote.hidden, false);
        assert.equal(sizeBtns[2].disabled, true);
        fallbackPlayer.destroy();
    } finally {
        globalThis.window = prevWindow;
    }
});
