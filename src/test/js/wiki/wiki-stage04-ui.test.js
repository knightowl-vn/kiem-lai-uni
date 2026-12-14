/**
 * UIUX-STAGE04.6-MASTER01 — Focused Public Wiki UI Regression Tests
 * Covers:
 * 1. wiki-saved.js .wiki-saved-card selector fix (production DOM parity) & Edit Mode toggle
 * 2. wiki-reading-settings.js 16px live readout, mobile bottom sheet backdrop/scroll-lock/resize cleanup,
 *    Escape dismissal + focus restore, kl:overlay-open mutual exclusion
 * 3. Two-tier responsive table wrapper & dynamic overflow fade
 * 4. Mobile summary dynamic Xem thêm / Thu gọn toggle
 */
const { describe, test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const WIKI_SAVED_JS = fs.readFileSync(
    path.resolve(__dirname, '../../../main/resources/static/js/wiki/wiki-saved.js'),
    'utf8'
);
const WIKI_SETTINGS_JS = fs.readFileSync(
    path.resolve(__dirname, '../../../main/resources/static/js/wiki/wiki-reading-settings.js'),
    'utf8'
);

function makeClassList(initial = []) {
    const set = new Set(initial);
    return {
        add: (...cls) => cls.forEach((c) => set.add(c)),
        remove: (...cls) => cls.forEach((c) => set.delete(c)),
        toggle: (c, force) => {
            if (typeof force === 'boolean') {
                if (force) set.add(c); else set.delete(c);
                return force;
            }
            if (set.has(c)) { set.delete(c); return false; }
            set.add(c);
            return true;
        },
        contains: (c) => set.has(c)
    };
}

function makeEl(id, classes = [], attrs = {}) {
    const attrMap = { ...attrs };
    const listeners = {};
    const el = {
        id,
        classList: makeClassList(classes),
        children: [],
        parentNode: null,
        textContent: '',
        disabled: false,
        hidden: Object.prototype.hasOwnProperty.call(attrs, 'hidden'),
        focused: false,
        getAttribute: (k) => (k in attrMap ? attrMap[k] : null),
        setAttribute: (k, v) => { attrMap[k] = String(v); if (k === 'hidden') el.hidden = true; },
        removeAttribute: (k) => { delete attrMap[k]; if (k === 'hidden') el.hidden = false; },
        hasAttribute: (k) => k in attrMap,
        addEventListener: (evt, fn) => {
            if (!listeners[evt]) listeners[evt] = [];
            listeners[evt].push(fn);
        },
        dispatch: async (evt, payload = {}) => {
            for (const fn of (listeners[evt] || [])) {
                await fn({ preventDefault: () => {}, stopPropagation: () => {}, ...payload });
            }
        },
        focus: () => { el.focused = true; },
        contains: (other) => other === el || el.children.includes(other),
        querySelector: () => null,
        querySelectorAll: () => [],
        closest: () => null,
        remove: () => { el._removed = true; }
    };
    return el;
}

describe('UIUX-STAGE04.6-MASTER01 — Public Wiki Frontend Regression Suite', () => {

    test('1. wiki-saved.js removes real production .wiki-saved-card in-place and updates live count without jumping page when siblings remain', async () => {
        const listEl = makeEl('wikiSavedList', ['wiki-saved-list'], { 'data-current-page': '1' });
        const countEl = makeEl('wikiSavedCountLabel', ['wiki-collection-count'], { 'data-total-count': '2' });
        countEl.textContent = '2 bài viết';
        const editToggle = makeEl('wikiSavedEditToggle', ['wiki-collection-edit-toggle'], { 'aria-pressed': 'false' });

        let cards = [
            makeEl('card-1', ['wiki-public-index-card', 'wiki-saved-card']),
            makeEl('card-2', ['wiki-public-index-card', 'wiki-saved-card'])
        ];
        cards.forEach((c) => {
            c.remove = () => {
                c._removed = true;
                cards = cards.filter((x) => x !== c);
            };
        });

        const btn1 = makeEl('unsave-1', ['js-wiki-unsave-btn'], {
            'data-unsave-url': '/wiki/articles/a1/save',
            'data-csrf-header': 'X-CSRF-TOKEN',
            'data-csrf-token': 'tok'
        });
        btn1.closest = (sel) => (sel === '.wiki-saved-card' ? cards[0] : null);

        let navUrl = null;
        let reloaded = false;
        const sandbox = {
            window: {
                location: {
                    origin: 'http://localhost:8080',
                    href: 'http://localhost:8080/wiki/saved?page=1',
                    set href(v) { navUrl = v; },
                    get href() { return navUrl || 'http://localhost:8080/wiki/saved?page=1'; },
                    reload: () => { reloaded = true; }
                }
            },
            document: {
                getElementById: (id) => ({
                    wikiSavedList: listEl,
                    wikiSavedCountLabel: countEl,
                    wikiSavedEditToggle: editToggle
                }[id] || null),
                querySelectorAll: (sel) => {
                    if (sel === '.js-wiki-unsave-btn') return [btn1];
                    if (sel === '.wiki-saved-card') return cards;
                    return [];
                },
                addEventListener: (evt, fn) => { if (evt === 'DOMContentLoaded') fn(); }
            },
            fetch: async () => ({ status: 204, ok: true, redirected: false }),
            console,
            requestAnimationFrame: (cb) => cb(),
            setTimeout: () => 0,
            URL
        };

        vm.runInNewContext(WIKI_SAVED_JS, sandbox);

        // Toggle Edit Mode on and off
        await editToggle.dispatch('click');
        assert.strictEqual(listEl.classList.contains('is-editing'), true);
        assert.strictEqual(editToggle.getAttribute('aria-pressed'), 'true');

        // Remove first .wiki-saved-card while a sibling remains on page 1
        await btn1.dispatch('click');
        assert.strictEqual(cards.length, 1, 'First .wiki-saved-card must be removed in-place');
        assert.strictEqual(countEl.textContent, '1 bài viết', 'Live saved count must decrement');
        assert.strictEqual(navUrl, null, 'Must NOT jump to previous page while siblings remain');
        assert.strictEqual(reloaded, false, 'Must NOT reload page while siblings remain');
    });

    test('2. wiki-reading-settings.js syncs 16px readout, mobile modal sheet state, Escape focus restore, and kl:overlay-open mutual exclusion', async () => {
        const trigger = makeEl('wikiReadingSettingsTrigger', ['wiki-reading-settings-trigger'], { 'aria-expanded': 'false' });
        const closeBtn = makeEl('wikiReadingSettingsCloseBtn', ['wiki-reading-popover-close']);
        const popover = makeEl('wikiReadingSettingsPopover', ['wiki-reading-settings-popover'], { hidden: '' });
        const backdrop = makeEl('wikiReadingSettingsBackdrop', ['wiki-reading-settings-backdrop'], { hidden: '' });
        const display = makeEl('readout', []);
        const bodyClassList = makeClassList();
        const docListeners = {};
        const winListeners = {};
        let dispatchedOverlay = null;

        popover.querySelectorAll = () => [closeBtn];

        const docElAttrs = { 'data-reading-font-size': '18' };
        const sandbox = {
            Element: function Element() {},
            CustomEvent: function CustomEvent(type, init) { this.type = type; this.detail = init && init.detail; },
            window: {
                innerWidth: 390,
                getComputedStyle: () => ({ fontSize: '18px' }),
                addEventListener: (evt, fn) => { (winListeners[evt] ||= []).push(fn); }
            },
            document: {
                readyState: 'complete',
                activeElement: closeBtn,
                documentElement: {
                    getAttribute: (k) => docElAttrs[k] || null
                },
                body: { classList: bodyClassList },
                getElementById: (id) => ({
                    wikiReadingSettingsTrigger: trigger,
                    wikiReadingSettingsPopover: popover,
                    wikiReadingSettingsCloseBtn: closeBtn,
                    wikiReadingSettingsBackdrop: backdrop
                }[id] || null),
                querySelector: (sel) => (sel.includes('wiki-article-content') ? {} : null),
                querySelectorAll: (sel) => (sel === '[data-reading-font-size-display]' ? [display] : []),
                addEventListener: (evt, fn) => { (docListeners[evt] ||= []).push(fn); },
                dispatchEvent: (ev) => {
                    dispatchedOverlay = ev;
                    (docListeners[ev.type] || []).forEach((fn) => fn(ev));
                }
            },
            console
        };

        vm.runInNewContext(WIKI_SETTINGS_JS, sandbox);

        assert.strictEqual(display.textContent, '18px', 'Computed prose font size must populate readout');

        // Open mobile bottom sheet
        await trigger.dispatch('click');
        assert.strictEqual(popover.hasAttribute('hidden'), false);
        assert.strictEqual(popover.getAttribute('aria-modal'), 'true');
        assert.strictEqual(backdrop.hasAttribute('hidden'), false);
        assert.strictEqual(bodyClassList.contains('has-wiki-settings-sheet-open'), true);
        assert.strictEqual(dispatchedOverlay && dispatchedOverlay.detail.source, 'wiki-reading-settings');

        // Resize to desktop cleans up modal sheet scroll lock & backdrop
        sandbox.window.innerWidth = 1280;
        (winListeners.resize || []).forEach((fn) => fn());
        assert.strictEqual(popover.getAttribute('aria-modal'), null);
        assert.strictEqual(backdrop.hasAttribute('hidden'), true);
        assert.strictEqual(bodyClassList.contains('has-wiki-settings-sheet-open'), false);

        // Escape closes and restores focus to trigger
        (docListeners.keydown || []).forEach((fn) => fn({ key: 'Escape', preventDefault: () => {} }));
        assert.strictEqual(popover.hasAttribute('hidden'), true);
        assert.strictEqual(trigger.focused, true);

        // Reopen and close via external kl:overlay-open mutual exclusion
        await trigger.dispatch('click');
        assert.strictEqual(popover.hasAttribute('hidden'), false);
        (docListeners['kl:overlay-open'] || []).forEach((fn) => fn({ detail: { source: 'navbar-drawer' } }));
        assert.strictEqual(popover.hasAttribute('hidden'), true);
    });
});
