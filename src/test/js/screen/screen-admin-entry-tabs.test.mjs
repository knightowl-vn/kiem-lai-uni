import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const entryTabs = require('../../../main/resources/static/js/screen/screen-admin-entry-tabs.js');

function createTabDomHarness(initialHash = '') {
    const elements = new Map();
    const docListeners = new Map();
    const dispatched = [];
    const replacedHashes = [];

    function makeEl(id, attrs = {}) {
        const listeners = new Map();
        const el = {
            id,
            attributes: { ...attrs },
            hidden: attrs.hidden === '' || attrs.hidden === true,
            focused: false,
            getAttribute(name) {
                return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
            },
            setAttribute(name, val) {
                this.attributes[name] = String(val);
            },
            removeAttribute(name) {
                delete this.attributes[name];
            },
            addEventListener(type, fn) {
                if (!listeners.has(type)) listeners.set(type, []);
                listeners.get(type).push(fn);
            },
            dispatch(type, event = {}) {
                const list = listeners.get(type) || [];
                for (const fn of list) fn(event);
            },
            focus() {
                this.focused = true;
            }
        };
        if (id) elements.set(id, el);
        return el;
    }

    const tabs = [
        makeEl('tabBtnInfo', { role: 'tab', 'data-tab-key': 'info', 'aria-controls': 'tabPanelInfo', 'aria-selected': 'false', tabindex: '-1' }),
        makeEl('tabBtnVideo', { role: 'tab', 'data-tab-key': 'video', 'aria-controls': 'tabPanelVideo', 'aria-selected': 'true', tabindex: '0' }),
        makeEl('tabBtnTracks', { role: 'tab', 'data-tab-key': 'tracks', 'aria-controls': 'tabPanelTracks', 'aria-selected': 'false', tabindex: '-1' }),
        makeEl('tabBtnAdvanced', { role: 'tab', 'data-tab-key': 'advanced', 'aria-controls': 'tabPanelAdvanced', 'aria-selected': 'false', tabindex: '-1' })
    ];

    const panels = {
        info: makeEl('tabPanelInfo', { role: 'tabpanel', hidden: '' }),
        video: makeEl('tabPanelVideo', { role: 'tabpanel' }),
        tracks: makeEl('tabPanelTracks', { role: 'tabpanel', hidden: '' }),
        advanced: makeEl('tabPanelAdvanced', { role: 'tabpanel', hidden: '' })
    };

    const tablist = makeEl('screenEntryTabList', { role: 'tablist', 'data-default-tab': 'video' });
    tablist.querySelectorAll = () => tabs;

    const doc = {
        getElementById(id) {
            return elements.get(id) || null;
        },
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        dispatchEvent(ev) {
            dispatched.push(ev);
            const list = docListeners.get(ev.type) || [];
            for (const fn of list) fn(ev);
            return true;
        }
    };

    const win = {
        location: { hash: initialHash },
        history: {
            replaceState(_state, _title, url) {
                replacedHashes.push(url);
                win.location.hash = url;
            }
        }
    };

    return { doc, win, tablist, tabs, panels, dispatched, replacedHashes };
}

function withTabGlobals(harness, fn) {
    const prevDoc = globalThis.document;
    const prevWin = globalThis.window;
    globalThis.document = harness.doc;
    globalThis.window = harness.win;
    try {
        return fn();
    } finally {
        globalThis.document = prevDoc;
        globalThis.window = prevWin;
    }
}

test('parseTabFromHash accepts only valid tab keys', () => {
    assert.equal(entryTabs.parseTabFromHash('#tab=info'), 'info');
    assert.equal(entryTabs.parseTabFromHash('#tab=video'), 'video');
    assert.equal(entryTabs.parseTabFromHash('#tab=tracks'), 'tracks');
    assert.equal(entryTabs.parseTabFromHash('#tab=characters'), 'characters');
    assert.equal(entryTabs.parseTabFromHash('#tab=advanced'), 'advanced');
    assert.equal(entryTabs.parseTabFromHash('#tab=UNKNOWN'), null);
    assert.equal(entryTabs.parseTabFromHash(''), null);
});

test('initScreenEntryTabs activates default Video tab, hides inactive panels, and supports Arrow/Home/End keyboard navigation', () => {
    const harness = createTabDomHarness();

    withTabGlobals(harness, () => {
        const api = entryTabs.initScreenEntryTabs();
        assert.equal(api.getActiveTab(), 'video');
        assert.equal(harness.panels.video.hidden, false);
        assert.equal(harness.panels.info.hidden, true);
        assert.equal(harness.panels.tracks.hidden, true);
        assert.equal(harness.panels.advanced.hidden, true);
        assert.equal(harness.tabs[1].getAttribute('aria-selected'), 'true');
        assert.equal(harness.tabs[1].getAttribute('tabindex'), '0');
        assert.equal(harness.tabs[3].getAttribute('aria-selected'), 'false');
        assert.equal(harness.tabs[3].getAttribute('tabindex'), '-1');

        // ArrowRight from Video (index 1) -> Tracks (index 2)
        let prevented = false;
        harness.tabs[1].dispatch('keydown', { key: 'ArrowRight', preventDefault() { prevented = true; } });
        assert.equal(prevented, true);
        assert.equal(api.getActiveTab(), 'tracks');
        assert.equal(harness.panels.tracks.hidden, false);
        assert.equal(harness.panels.video.hidden, true);
        assert.equal(harness.tabs[2].focused, true);
        assert.equal(harness.replacedHashes.at(-1), '#tab=tracks');

        // End -> Advanced (index 3)
        harness.tabs[2].dispatch('keydown', { key: 'End', preventDefault() {} });
        assert.equal(api.getActiveTab(), 'advanced');
        assert.equal(harness.panels.advanced.hidden, false);
        assert.equal(harness.panels.tracks.hidden, true);
        assert.equal(harness.tabs[3].focused, true);

        // Home -> Info (index 0)
        harness.tabs[3].dispatch('keydown', { key: 'Home', preventDefault() {} });
        assert.equal(api.getActiveTab(), 'info');
        assert.equal(harness.panels.info.hidden, false);
        assert.equal(harness.panels.advanced.hidden, true);
        assert.equal(harness.tabs[0].focused, true);

        // ArrowLeft wraps from Info (0) -> Advanced (3)
        harness.tabs[0].dispatch('keydown', { key: 'ArrowLeft', preventDefault() {} });
        assert.equal(api.getActiveTab(), 'advanced');
        assert.equal(harness.panels.advanced.hidden, false);

        // Event notifications include all transitions
        const keys = harness.dispatched.map((e) => e.detail.tabKey);
        assert.deepEqual(keys, ['video', 'tracks', 'advanced', 'info', 'advanced']);
    });
});

test('initScreenEntryTabs honors deep-link URL hash #tab=tracks on initial load', () => {
    const harness = createTabDomHarness('#tab=tracks');
    withTabGlobals(harness, () => {
        const api = entryTabs.initScreenEntryTabs();
        assert.equal(api.getActiveTab(), 'tracks');
        assert.equal(harness.panels.tracks.hidden, false);
        assert.equal(harness.panels.video.hidden, true);
    });
});
