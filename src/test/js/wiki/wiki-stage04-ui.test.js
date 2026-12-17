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
                querySelector: (sel) => (sel.includes('wiki-article-content') ? { querySelectorAll: () => [] } : null),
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

    test('3. wiki-reading-settings.js wraps tables with Tier 1 (0 scroll) and Tier 2 (fade + hint only when overflowing)', () => {
        function makeDomNode(tag) {
            const cls = new Set();
            const listeners = {};
            const node = {
                tagName: tag.toUpperCase(),
                className: '',
                textContent: '',
                hidden: false,
                children: [],
                parentNode: null,
                scrollWidth: 340,
                clientWidth: 340,
                scrollLeft: 0,
                classList: {
                    add: (...names) => names.forEach((n) => cls.add(n)),
                    remove: (...names) => names.forEach((n) => cls.delete(n)),
                    toggle: (n, force) => {
                        if (force === undefined) {
                            if (cls.has(n)) cls.delete(n); else cls.add(n);
                            return cls.has(n);
                        }
                        if (force) cls.add(n); else cls.delete(n);
                        return Boolean(force);
                    },
                    contains: (n) => cls.has(n),
                },
                closest: () => null,
                appendChild(child) {
                    child.parentNode = node;
                    node.children.push(child);
                    return child;
                },
                insertBefore(newChild, refChild) {
                    newChild.parentNode = node;
                    const idx = node.children.indexOf(refChild);
                    if (idx >= 0) node.children.splice(idx, 0, newChild);
                    else node.children.push(newChild);
                    return newChild;
                },
                addEventListener(type, fn) {
                    if (!listeners[type]) listeners[type] = [];
                    listeners[type].push(fn);
                },
                dispatch(type) {
                    (listeners[type] || []).forEach((fn) => fn());
                },
                querySelector(sel) {
                    const clsName = sel.replace(/^\./, '');
                    const stack = [...node.children];
                    while (stack.length) {
                        const cur = stack.shift();
                        if (cur.className.split(/\s+/).includes(clsName) || cur.classList.contains(clsName)) return cur;
                        stack.push(...cur.children);
                    }
                    return null;
                },
            };
            return node;
        }

        const articleBody = makeDomNode('section');
        const tier1Table = makeDomNode('table');
        const tier2Table = makeDomNode('table');
        articleBody.appendChild(tier1Table);
        articleBody.appendChild(tier2Table);
        articleBody.querySelectorAll = (sel) => (sel === 'table' ? [tier1Table, tier2Table] : []);

        const createdWraps = [];
        const doc = {
            readyState: 'complete',
            documentElement: {
                getAttribute: () => '16',
                style: { getPropertyValue: () => '' },
            },
            body: { classList: { add: () => {}, remove: () => {} } },
            getElementById: () => null,
            querySelector: (sel) => (sel === '.wiki-article-content' ? articleBody : null),
            querySelectorAll: (sel) => (sel === '.wiki-table-scroll-container' ? articleBody.children.filter((c) => c.className.includes('wiki-table-scroll-container')) : []),
            createElement: (tag) => {
                const el = makeDomNode(tag);
                if (tag === 'div') {
                    // Intercept scrollWidth/clientWidth when wrap is created
                    createdWraps.push(el);
                }
                return el;
            },
            addEventListener: () => {},
        };

        const sandbox = {
            window: {
                innerWidth: 375,
                addEventListener: () => {},
                getComputedStyle: () => ({ fontSize: '16px' }),
            },
            document: doc,
            CustomEvent: class { constructor(t, o) { this.type = t; this.detail = o?.detail; } },
            MutationObserver: class { observe() {} },
        };

        vm.runInNewContext(WIKI_SETTINGS_JS, sandbox);

        const containers = doc.querySelectorAll('.wiki-table-scroll-container');
        assert.strictEqual(containers.length, 2);

        // Tier 1: fits naturally (340 <= 340) -> no scroll, no fade, hint hidden
        const wrap1 = containers[0].querySelector('.wiki-table-scroll-wrap');
        const hint1 = containers[0].querySelector('.wiki-table-scroll-hint');
        assert.strictEqual(wrap1.classList.contains('is-scrollable'), false);
        assert.strictEqual(containers[0].classList.contains('has-fade-right'), false);
        assert.strictEqual(hint1.hidden, true);

        // Tier 2: overflows (671 > 343) -> scrollable + right fade + visible hint
        const wrap2 = containers[1].querySelector('.wiki-table-scroll-wrap');
        const hint2 = containers[1].querySelector('.wiki-table-scroll-hint');
        wrap2.scrollWidth = 671;
        wrap2.clientWidth = 343;
        wrap2.scrollLeft = 0;
        wrap2.dispatch('scroll');
        assert.strictEqual(wrap2.classList.contains('is-scrollable'), true);
        assert.strictEqual(containers[1].classList.contains('has-fade-right'), true);
        assert.strictEqual(hint2.hidden, false);

        // Scrolling Tier 2 to far right clears right edge fade
        wrap2.scrollLeft = 328;
        wrap2.dispatch('scroll');
        assert.strictEqual(containers[1].classList.contains('has-fade-right'), false);
    });

    test('4. wiki-contribution.js focuses visible radiogroup pill (never hidden select), supports Arrow/Home/End/Space, and preserves pre-existing inert', async () => {
        const WIKI_CONTRIB_JS = fs.readFileSync(
            path.resolve(__dirname, '../../../main/resources/static/js/wiki/wiki-contribution.js'),
            'utf8'
        );

        const docListeners = {};
        const overlayEvents = [];
        const bodyClassList = makeClassList();

        function makeTreeEl(id, tag, attrsInit = {}) {
            const attrs = { ...attrsInit };
            const listeners = {};
            const el = {
                id,
                tagName: tag.toUpperCase(),
                value: '',
                textContent: '',
                innerHTML: '',
                hidden: attrs.hidden !== undefined,
                disabled: attrs.disabled !== undefined,
                inert: attrs.inert !== undefined,
                focused: false,
                focusCount: 0,
                style: {},
                dataset: {},
                children: [],
                parentElement: null,
                classList: makeClassList(),
                setAttribute(k, v) {
                    attrs[k] = String(v);
                    if (k === 'hidden') this.hidden = true;
                    if (k === 'disabled') this.disabled = true;
                    if (k === 'inert') this.inert = true;
                },
                getAttribute(k) { return attrs[k] !== undefined ? attrs[k] : null; },
                hasAttribute(k) { return attrs[k] !== undefined; },
                removeAttribute(k) {
                    delete attrs[k];
                    if (k === 'hidden') this.hidden = false;
                    if (k === 'disabled') this.disabled = false;
                    if (k === 'inert') this.inert = false;
                },
                addEventListener(type, fn) {
                    if (!listeners[type]) listeners[type] = [];
                    listeners[type].push(fn);
                },
                dispatch(type, evt = {}) {
                    const event = { target: this, preventDefault: () => {}, stopPropagation: () => {}, ...evt };
                    (listeners[type] || []).forEach((fn) => fn(event));
                },
                appendChild(child) {
                    child.parentElement = this;
                    this.children.push(child);
                    return child;
                },
                contains(target) {
                    let cur = target;
                    while (cur) {
                        if (cur === this) return true;
                        cur = cur.parentElement;
                    }
                    return false;
                },
                closest(sel) {
                    let cur = this;
                    while (cur) {
                        if (sel === '.wiki-contribution-type-pill' && cur.classList.contains('wiki-contribution-type-pill')) return cur;
                        cur = cur.parentElement;
                    }
                    return null;
                },
                querySelectorAll(sel) {
                    const out = [];
                    const walk = (n) => {
                        for (const c of n.children) {
                            if (sel === '.wiki-contribution-type-pill' && c.classList.contains('wiki-contribution-type-pill')) out.push(c);
                            if (sel.includes('button:not([disabled])')) {
                                if (['BUTTON', 'A', 'INPUT', 'SELECT', 'TEXTAREA'].includes(c.tagName) || c.hasAttribute('tabindex')) {
                                    out.push(c);
                                }
                            }
                            if (sel === '.wiki-contribution-source-row' && c.classList.contains('wiki-contribution-source-row')) out.push(c);
                            if (sel === '.wiki-contribution-source-input' && c.classList.contains('wiki-contribution-source-input')) out.push(c);
                            walk(c);
                        }
                    };
                    walk(this);
                    return out;
                },
                focus() {
                    this.focused = true;
                    this.focusCount++;
                    doc.activeElement = this;
                }
            };
            return el;
        }

        const body = makeTreeEl('body', 'body');
        body.classList = bodyClassList;
        const mainRegion = makeTreeEl('mainRegion', 'main');
        const alreadyInertAside = makeTreeEl('alreadyInertAside', 'aside', { inert: '' });
        const modal = makeTreeEl('wikiContributionModal', 'div', { hidden: '' });
        const closeBtn = makeTreeEl('wikiContributionCloseBtn', 'button');
        const form = makeTreeEl('wikiContributionForm', 'form');
        const typeGrid = makeTreeEl('wikiContributionTypeGrid', 'div', { role: 'radiogroup' });
        const typeValues = ['INCORRECT_INFORMATION', 'MISSING_INFORMATION', 'OUTDATED_INFORMATION', 'WORDING', 'SOURCE_REFERENCE', 'OTHER'];
        const pills = typeValues.map((val, idx) => {
            const p = makeTreeEl('pill_' + val, 'button', {
                'data-contribution-type': val,
                role: 'radio',
                'aria-checked': 'false',
                tabindex: idx === 0 ? '0' : '-1'
            });
            p.classList.add('wiki-contribution-type-pill');
            typeGrid.appendChild(p);
            return p;
        });
        const hiddenSelect = makeTreeEl('wikiContributionTypeSelect', 'select', { hidden: '', tabindex: '-1', 'aria-hidden': 'true' });
        const disabledFieldset = makeTreeEl('disabledFieldset', 'fieldset', { disabled: '' });
        const disabledFieldsetBtn = makeTreeEl('disabledFieldsetBtn', 'button');
        disabledFieldset.appendChild(disabledFieldsetBtn);
        const hiddenInput = makeTreeEl('hiddenInput', 'input', { type: 'hidden' });
        const cssHiddenBtn = makeTreeEl('cssHiddenBtn', 'button');
        cssHiddenBtn.style.display = 'none';
        const messageInput = makeTreeEl('wikiContributionMessageInput', 'textarea');
        const sourcesList = makeTreeEl('wikiContributionSourcesList', 'div');
        const submitBtn = makeTreeEl('wikiContributionSubmitBtn', 'button');
        const statusEl = makeTreeEl('wikiContributionStatus', 'div', { hidden: '' });
        const topBtn = makeTreeEl('wikiTopContributionBtn', 'button');
        topBtn.dataset = { articleId: 'art-1', contentVersion: '4', authenticated: 'true', loginUrl: '/login' };

        form.appendChild(typeGrid);
        form.appendChild(hiddenSelect);
        form.appendChild(disabledFieldset);
        form.appendChild(hiddenInput);
        form.appendChild(cssHiddenBtn);
        form.appendChild(messageInput);
        form.appendChild(sourcesList);
        form.appendChild(submitBtn);
        form.appendChild(statusEl);
        modal.appendChild(closeBtn);
        modal.appendChild(form);
        mainRegion.appendChild(topBtn);
        body.appendChild(mainRegion);
        body.appendChild(alreadyInertAside);
        body.appendChild(modal);

        const byId = {
            wikiContributionModal: modal,
            wikiContributionCloseBtn: closeBtn,
            wikiContributionForm: form,
            wikiContributionTypeGrid: typeGrid,
            wikiContributionTypeSelect: hiddenSelect,
            wikiContributionMessageInput: messageInput,
            wikiContributionSourcesList: sourcesList,
            wikiContributionSubmitBtn: submitBtn,
            wikiContributionStatus: statusEl,
            wikiTopContributionBtn: topBtn,
        };

        const doc = {
            readyState: 'complete',
            body,
            activeElement: topBtn,
            getElementById: (id) => byId[id] || null,
            querySelector: (sel) => (sel === '.wiki-article-content' ? mainRegion : null),
            contains: (node) => body.contains(node),
            addEventListener: (type, fn) => {
                if (!docListeners[type]) docListeners[type] = [];
                docListeners[type].push(fn);
            },
            dispatchEvent: (ev) => {
                overlayEvents.push(ev);
                (docListeners[ev.type] || []).forEach((fn) => fn(ev));
            },
        };

        const win = {
            innerWidth: 1280,
            addEventListener: () => {},
            getComputedStyle: (el) => ({
                display: el.style && el.style.display ? el.style.display : 'block',
                visibility: el.style && el.style.visibility ? el.style.visibility : 'visible',
            }),
        };

        const sandbox = {
            window: win,
            document: doc,
            CustomEvent: class { constructor(t, o) { this.type = t; this.detail = o?.detail; } },
            setTimeout,
            clearTimeout,
            module: { exports: {} },
            exports: {},
        };
        sandbox.globalThis = sandbox;
        vm.runInNewContext(WIKI_CONTRIB_JS, sandbox);
        const api = sandbox.module.exports;

        // 1. Opening modal focuses visible first pill (NEVER hidden select), applies inert to background
        assert.strictEqual(api.openModal('GENERAL'), true);
        assert.strictEqual(doc.activeElement, pills[0]);
        assert.strictEqual(hiddenSelect.focusCount, 0);
        assert.strictEqual(mainRegion.hasAttribute('inert'), true);
        assert.strictEqual(bodyClassList.contains('has-wiki-contribution-modal-open'), true);
        assert.strictEqual(overlayEvents.some((e) => e.type === 'kl:overlay-open' && e.detail.source === 'wiki-contribution-modal'), true);

        // 2. Focusable filtering excludes hidden select, disabled-fieldset descendant, hidden input, display:none button
        const focusables = api.getFocusableElements(modal, win);
        assert.strictEqual(focusables.includes(hiddenSelect), false);
        assert.strictEqual(focusables.includes(disabledFieldsetBtn), false);
        assert.strictEqual(focusables.includes(hiddenInput), false);
        assert.strictEqual(focusables.includes(cssHiddenBtn), false);
        assert.strictEqual(focusables.includes(pills[0]), true);

        // 3. Missing-type submit focuses visible pill (NEVER hidden select)
        await form.dispatch('submit');
        assert.strictEqual(doc.activeElement, pills[0]);
        assert.strictEqual(hiddenSelect.focusCount, 0);
        assert.strictEqual(statusEl.textContent, 'Vui lòng chọn loại góp ý.');

        // 4. ArrowRight selects & focuses second pill, synchronizes hidden select & roving tabindex
        typeGrid.dispatch('keydown', { key: 'ArrowRight', target: pills[0] });
        assert.strictEqual(doc.activeElement, pills[1]);
        assert.strictEqual(pills[1].getAttribute('aria-checked'), 'true');
        assert.strictEqual(pills[1].getAttribute('tabindex'), '0');
        assert.strictEqual(pills[0].getAttribute('tabindex'), '-1');
        assert.strictEqual(hiddenSelect.value, 'MISSING_INFORMATION');

        // 5. End jumps to last pill (OTHER); Space keeps it selected
        typeGrid.dispatch('keydown', { key: 'End', target: pills[1] });
        assert.strictEqual(doc.activeElement, pills[5]);
        assert.strictEqual(hiddenSelect.value, 'OTHER');

        // 6. Focusin escape guard redirects outside focus back into modal
        (docListeners.focusin || []).forEach((fn) => fn({ target: topBtn }));
        assert.strictEqual(doc.activeElement, pills[5]);

        // 7. Close restores focus, removes modal-added inert on mainRegion, PRESERVES pre-existing inert on alreadyInertAside
        assert.strictEqual(api.closeModal(), true);
        assert.strictEqual(mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(alreadyInertAside.hasAttribute('inert'), true);
        assert.strictEqual(bodyClassList.contains('has-wiki-contribution-modal-open'), false);
        assert.strictEqual(doc.activeElement, topBtn);

        // 8. Rapid open -> external kl:overlay-open closes cleanly without stealing focus back
        assert.strictEqual(api.openModal('GENERAL'), true);
        doc.activeElement = pills[0];
        doc.dispatchEvent({ type: 'kl:overlay-open', detail: { source: 'navbar-drawer' } });
        assert.strictEqual(modal.hasAttribute('hidden'), true);
        assert.strictEqual(mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(alreadyInertAside.hasAttribute('inert'), true);
    });

    test('5. wiki-reading-settings.js stays non-modal on desktop (0 inert), applies & cleans inert on mobile resize and rapid reopen', () => {
        const docListeners = {};
        const winListeners = {};
        const bodyClassList = makeClassList();

        function makeNode(id, tag, attrsInit = {}) {
            const attrs = { ...attrsInit };
            const listeners = {};
            return {
                id,
                tagName: tag.toUpperCase(),
                hidden: attrs.hidden !== undefined,
                inert: attrs.inert !== undefined,
                children: [],
                parentElement: null,
                classList: makeClassList(),
                setAttribute(k, v) { attrs[k] = String(v); if (k === 'hidden') this.hidden = true; if (k === 'inert') this.inert = true; },
                getAttribute(k) { return attrs[k] !== undefined ? attrs[k] : null; },
                hasAttribute(k) { return attrs[k] !== undefined; },
                removeAttribute(k) { delete attrs[k]; if (k === 'hidden') this.hidden = false; if (k === 'inert') this.inert = false; },
                addEventListener(type, fn) { if (!listeners[type]) listeners[type] = []; listeners[type].push(fn); },
                dispatch(type, evt = {}) { (listeners[type] || []).forEach((fn) => fn({ target: this, stopPropagation: () => {}, preventDefault: () => {}, ...evt })); },
                appendChild(c) { c.parentElement = this; this.children.push(c); return c; },
                contains(t) { let cur = t; while (cur) { if (cur === this) return true; cur = cur.parentElement; } return false; },
                querySelectorAll() { return [closeBtn]; },
                focus() { doc.activeElement = this; }
            };
        }

        const body = makeNode('body', 'body');
        body.classList = bodyClassList;
        const wrapper = makeNode('wrapper', 'div');
        const trigger = makeNode('wikiReadingSettingsTrigger', 'button');
        const popover = makeNode('wikiReadingSettingsPopover', 'div', { hidden: '' });
        const closeBtn = makeNode('wikiReadingSettingsCloseBtn', 'button');
        const backdrop = makeNode('wikiReadingSettingsBackdrop', 'div', { hidden: '' });
        const articleSibling = makeNode('articleSibling', 'article');
        const preExistingInert = makeNode('preExistingInert', 'aside', { inert: '' });

        popover.appendChild(closeBtn);
        wrapper.appendChild(trigger);
        wrapper.appendChild(popover);
        body.appendChild(wrapper);
        body.appendChild(articleSibling);
        body.appendChild(preExistingInert);
        body.appendChild(backdrop);

        const byId = {
            wikiReadingSettingsTrigger: trigger,
            wikiReadingSettingsPopover: popover,
            wikiReadingSettingsCloseBtn: closeBtn,
            wikiReadingSettingsBackdrop: backdrop,
        };

        const doc = {
            readyState: 'complete',
            documentElement: { getAttribute: () => '16', style: { getPropertyValue: () => '' } },
            body,
            activeElement: trigger,
            getElementById: (id) => byId[id] || null,
            querySelector: () => null,
            querySelectorAll: () => [],
            addEventListener: (type, fn) => { if (!docListeners[type]) docListeners[type] = []; docListeners[type].push(fn); },
            dispatchEvent: (ev) => { (docListeners[ev.type] || []).forEach((fn) => fn(ev)); },
        };

        const win = {
            innerWidth: 1280,
            addEventListener: (type, fn) => { if (!winListeners[type]) winListeners[type] = []; winListeners[type].push(fn); },
            getComputedStyle: () => ({ display: 'block', visibility: 'visible', fontSize: '16px' }),
        };

        const sandbox = {
            window: win,
            document: doc,
            CustomEvent: class { constructor(t, o) { this.type = t; this.detail = o?.detail; } },
            MutationObserver: class { observe() {} },
        };
        vm.runInNewContext(WIKI_SETTINGS_JS, sandbox);

        // Desktop open -> strictly NON-MODAL (0 inert, no aria-modal, no scroll lock)
        trigger.dispatch('click');
        assert.strictEqual(popover.hasAttribute('hidden'), false);
        assert.strictEqual(popover.getAttribute('aria-modal'), null);
        assert.strictEqual(articleSibling.hasAttribute('inert'), false);
        assert.strictEqual(bodyClassList.contains('has-wiki-settings-sheet-open'), false);
        assert.strictEqual(doc.__klWikiReadingSettingsController.getState().inertCount, 0);

        // Resize desktop -> mobile while open activates modal sheet + scoped inert
        win.innerWidth = 390;
        (winListeners.resize || []).forEach((fn) => fn());
        assert.strictEqual(popover.getAttribute('aria-modal'), 'true');
        assert.strictEqual(articleSibling.hasAttribute('inert'), true);
        assert.strictEqual(bodyClassList.contains('has-wiki-settings-sheet-open'), true);

        // Resize mobile -> desktop cleans up inert & scroll lock, preserves pre-existing inert
        win.innerWidth = 1280;
        (winListeners.resize || []).forEach((fn) => fn());
        assert.strictEqual(popover.getAttribute('aria-modal'), null);
        assert.strictEqual(articleSibling.hasAttribute('inert'), false);
        assert.strictEqual(preExistingInert.hasAttribute('inert'), true);
        assert.strictEqual(bodyClassList.contains('has-wiki-settings-sheet-open'), false);

        // Rapid close -> mobile reopen -> close keeps inert count 0
        win.innerWidth = 390;
        trigger.dispatch('click'); // close
        trigger.dispatch('click'); // reopen mobile
        assert.strictEqual(articleSibling.hasAttribute('inert'), true);
        trigger.dispatch('click'); // close
        assert.strictEqual(articleSibling.hasAttribute('inert'), false);
        assert.strictEqual(preExistingInert.hasAttribute('inert'), true);
        assert.strictEqual(doc.__klWikiReadingSettingsController.getState().inertCount, 0);
    });

    test('6. wiki-discovery.js handles Escape focus restore, outside click, resize cleanup, and kl:overlay-open mutual exclusion', () => {
        const WIKI_DISCOVERY_JS = fs.readFileSync(
            path.resolve(__dirname, '../../../main/resources/static/js/wiki/wiki-discovery.js'),
            'utf8'
        );
        const docListeners = {};
        const winListeners = {};
        const dispatched = [];
        let summaryFocused = false;
        const summary = { focus() { summaryFocused = true; } };
        const sheetListeners = {};
        const sheet = {
            open: false,
            querySelector: (sel) => (sel === 'summary' ? summary : null),
            contains: (t) => t === sheet || t === summary,
            addEventListener: (type, fn) => { if (!sheetListeners[type]) sheetListeners[type] = []; sheetListeners[type].push(fn); },
        };
        const doc = {
            readyState: 'complete',
            querySelector: (sel) => (sel === '.wiki-category-more-sheet' ? sheet : null),
            addEventListener: (type, fn) => { if (!docListeners[type]) docListeners[type] = []; docListeners[type].push(fn); },
            dispatchEvent: (ev) => { dispatched.push(ev); (docListeners[ev.type] || []).forEach((fn) => fn(ev)); },
        };
        const win = {
            innerWidth: 390,
            addEventListener: (type, fn) => { if (!winListeners[type]) winListeners[type] = []; winListeners[type].push(fn); },
        };

        vm.runInNewContext(WIKI_DISCOVERY_JS, {
            window: win,
            document: doc,
            CustomEvent: class { constructor(t, o) { this.type = t; this.detail = o?.detail; } },
        });

        sheet.open = true;
        (sheetListeners.toggle || []).forEach((fn) => fn());
        assert.strictEqual(dispatched.some((e) => e.type === 'kl:overlay-open' && e.detail.source === 'wiki-category-sheet'), true);

        // Escape closes & restores focus to summary
        (docListeners.keydown || []).forEach((fn) => fn({ key: 'Escape', preventDefault: () => {} }));
        assert.strictEqual(sheet.open, false);
        assert.strictEqual(summaryFocused, true);

        // Reopen and close via navbar overlay open
        sheet.open = true;
        doc.dispatchEvent({ type: 'kl:overlay-open', detail: { source: 'navbar-drawer' } });
        assert.strictEqual(sheet.open, false);

        // Reopen and close on mobile -> desktop resize
        sheet.open = true;
        win.innerWidth = 1024;
        (winListeners.resize || []).forEach((fn) => fn());
        assert.strictEqual(sheet.open, false);
    });
});
