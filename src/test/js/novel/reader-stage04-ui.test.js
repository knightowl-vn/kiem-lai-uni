const { test, describe, beforeEach } = require('node:test');
const assert = require('node:assert');
const path = require('path');

class MiniElement {
    constructor(tagName, attrs = {}) {
        this.tagName = tagName.toUpperCase();
        this.attrs = { ...attrs };
        this.dataset = {};
        this.hidden = Boolean(attrs.hidden);
        this.inert = Boolean(attrs.inert);
        this.disabled = Boolean(attrs.disabled);
        this.textContent = '';
        this.title = '';
        this.children = [];
        this.parentNode = null;
        this.parentElement = null;
        this.listeners = {};
        this.focused = false;
        this.style = {};
        this.classSet = new Set((attrs.class || '').split(/\s+/).filter(Boolean));
        this.classList = {
            add: (...cls) => cls.forEach(c => this.classSet.add(c)),
            remove: (...cls) => cls.forEach(c => this.classSet.delete(c)),
            contains: (c) => this.classSet.has(c),
            toggle: (c, force) => {
                if (force === undefined) {
                    if (this.classSet.has(c)) {
                        this.classSet.delete(c);
                        return false;
                    }
                    this.classSet.add(c);
                    return true;
                }
                if (force) this.classSet.add(c);
                else this.classSet.delete(c);
                return Boolean(force);
            }
        };
    }

    appendChild(child) {
        child.parentNode = this;
        child.parentElement = this;
        this.children.push(child);
        return child;
    }

    remove() {
        if (this.parentNode) {
            this.parentNode.children = this.parentNode.children.filter(c => c !== this);
            this.parentNode = null;
            this.parentElement = null;
        }
    }

    getAttribute(name) {
        if (name === 'hidden') return this.hidden ? '' : null;
        if (name === 'inert') return this.inert ? '' : null;
        if (name === 'disabled') return this.disabled ? '' : null;
        return Object.prototype.hasOwnProperty.call(this.attrs, name) ? this.attrs[name] : null;
    }

    setAttribute(name, value) {
        this.attrs[name] = String(value);
        if (name === 'hidden') this.hidden = true;
        if (name === 'inert') this.inert = true;
        if (name === 'disabled') this.disabled = true;
    }

    removeAttribute(name) {
        delete this.attrs[name];
        if (name === 'hidden') this.hidden = false;
        if (name === 'inert') this.inert = false;
        if (name === 'disabled') this.disabled = false;
    }

    hasAttribute(name) {
        if (name === 'hidden') return this.hidden;
        if (name === 'inert') return this.inert;
        if (name === 'disabled') return this.disabled;
        return Object.prototype.hasOwnProperty.call(this.attrs, name);
    }

    focus() {
        this.focused = true;
        if (global.document) global.document.activeElement = this;
    }

    addEventListener(type, fn) {
        if (!this.listeners[type]) this.listeners[type] = [];
        this.listeners[type].push(fn);
    }

    dispatch(type, event = {}) {
        const evt = {
            type,
            target: this,
            defaultPrevented: false,
            preventDefault() { this.defaultPrevented = true; },
            stopPropagation() { this.propagationStopped = true; },
            ...event
        };
        (this.listeners[type] || []).forEach(fn => fn(evt));
        return evt;
    }

    contains(node) {
        if (node === this) return true;
        return this.children.some(c => c.contains(node));
    }

    closest(selector) {
        let cur = this;
        while (cur) {
            if (cur.matches(selector)) return cur;
            cur = cur.parentNode;
        }
        return null;
    }

    matches(selector) {
        return selector.split(',').some(sel => {
            const s = sel.trim();
            if (!s) return false;
            if (s === 'a[href]') return this.tagName === 'A' && this.hasAttribute('href');
            if (s === 'button:not([disabled])') return this.tagName === 'BUTTON' && !this.disabled;
            if (s === 'input:not([disabled]):not([type="hidden"])') {
                return this.tagName === 'INPUT' && !this.disabled && this.getAttribute('type') !== 'hidden';
            }
            if (s === 'select:not([disabled])') return this.tagName === 'SELECT' && !this.disabled;
            if (s === 'textarea:not([disabled])') return this.tagName === 'TEXTAREA' && !this.disabled;
            if (s === '[tabindex]:not([tabindex="-1"])') {
                return this.hasAttribute('tabindex') && this.getAttribute('tabindex') !== '-1';
            }
            if (s.startsWith('.')) return this.classSet.has(s.slice(1));
            if (s.startsWith('#')) return this.attrs.id === s.slice(1);
            if (s.startsWith('[') && s.endsWith(']')) {
                const inner = s.slice(1, -1);
                const [attrName, attrVal] = inner.split('=');
                if (attrVal !== undefined) {
                    const expected = attrVal.replace(/^['"]|['"]$/g, '');
                    return this.getAttribute(attrName) === expected;
                }
                return this.hasAttribute(attrName);
            }
            return false;
        });
    }

    querySelector(selector) {
        return this.querySelectorAll(selector)[0] || null;
    }

    querySelectorAll(selector) {
        const out = [];
        const walk = (node) => {
            for (const c of node.children) {
                if (c.matches(selector)) out.push(c);
                walk(c);
            }
        };
        walk(this);
        return out;
    }
}

class MiniDocument {
    constructor() {
        this.nodeType = 9;
        this.documentElement = new MiniElement('HTML');
        this.body = new MiniElement('BODY');
        this.documentElement.appendChild(this.body);
        this.readyState = 'complete';
        this.activeElement = null;
        this.listeners = {};
    }

    getElementById(id) {
        return this.documentElement.querySelector('#' + id);
    }

    querySelector(selector) {
        return this.documentElement.querySelector(selector);
    }

    querySelectorAll(selector) {
        return this.documentElement.querySelectorAll(selector);
    }

    addEventListener(type, fn) {
        if (!this.listeners[type]) this.listeners[type] = [];
        this.listeners[type].push(fn);
    }

    dispatchEvent(event) {
        const evt = {
            defaultPrevented: false,
            preventDefault() { this.defaultPrevented = true; },
            ...event
        };
        (this.listeners[evt.type] || []).forEach(fn => fn(evt));
        return evt;
    }
}

class MemoryStorage {
    constructor() {
        this.map = new Map();
        this.writes = 0;
        this.removals = 0;
        this.blockWrites = false;
    }
    getItem(k) { return this.map.has(k) ? this.map.get(k) : null; }
    setItem(k, v) {
        if (this.blockWrites) throw new Error('QuotaExceededError');
        this.writes += 1;
        this.map.set(k, String(v));
    }
    removeItem(k) {
        if (this.blockWrites) throw new Error('SecurityError');
        this.removals += 1;
        this.map.delete(k);
    }
}

function createMockWindow(localStore, sessionStore, width = 1440) {
    const winListeners = {};
    const win = {
        innerWidth: width,
        localStorage: localStore,
        sessionStorage: sessionStore,
        location: { href: '/novel/chapters/chuong-1' },
        matchMedia(query) {
            const m = /max-width:\s*(\d+)px/.exec(query);
            return { matches: m ? win.innerWidth <= Number(m[1]) : false };
        },
        getComputedStyle(el) {
            return {
                display: (el && el.style && el.style.display) || 'block',
                visibility: (el && el.style && el.style.visibility) || 'visible',
                fontSize: (el && el.style && el.style.fontSize) || ''
            };
        },
        addEventListener(type, fn) {
            if (!winListeners[type]) winListeners[type] = [];
            winListeners[type].push(fn);
        },
        dispatchEvent(event) {
            (winListeners[event.type] || []).forEach(fn => fn(event));
        }
    };
    return win;
}

describe('Stage04.5 Public Novel UI Scripts — Reading Surface, Font Readout, Bookmark Edit Mode & Keyboard/Modal Focus', () => {
    let doc;
    let storage;
    let sessionStore;
    let win;

    beforeEach(() => {
        doc = new MiniDocument();
        storage = new MemoryStorage();
        sessionStore = new MemoryStorage();
        win = createMockWindow(storage, sessionStore, 1440);
        global.document = doc;
        global.Element = MiniElement;
        global.localStorage = storage;
        global.window = win;
        global.CustomEvent = class CustomEvent {
            constructor(type, init = {}) {
                this.type = type;
                this.detail = init.detail;
            }
        };
    });

    test('reader-reading-settings.js normalizes and persists Paper/Sepia/Night surfaces independently of data-theme', () => {
        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-reading-settings.js');
        delete require.cache[require.resolve(modPath)];
        const settingsMod = require(modPath);

        doc.documentElement.setAttribute('data-theme', 'dark');

        const paperBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'paper' });
        const sepiaBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'sepia' });
        const defaultBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'default' });
        doc.body.appendChild(paperBtn);
        doc.body.appendChild(sepiaBtn);
        doc.body.appendChild(defaultBtn);

        // Apply Sepia while global theme stays dark
        settingsMod.applyReaderSurface('sepia', true, doc, win);
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'sepia');
        assert.strictEqual(doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(storage.getItem(settingsMod.SURFACE_STORAGE_KEY), 'sepia');
        assert.strictEqual(sepiaBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(paperBtn.getAttribute('aria-pressed'), 'false');

        // Reset to default removes data-reader-surface and clears localStorage
        settingsMod.applyReaderSurface('default', true, doc, win);
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), null);
        assert.strictEqual(storage.getItem(settingsMod.SURFACE_STORAGE_KEY), null);
        assert.strictEqual(defaultBtn.getAttribute('aria-pressed'), 'true');

        // Invalid value falls back to default
        assert.strictEqual(settingsMod.normalizeSurface('invalid-mode'), 'default');
    });

    test('reader-reading-settings.js defensively filters storage events, handles clear/removal/invalid values without write-back, and syncs effective surface when storage writes are blocked', () => {
        const wrapper = new MiniElement('DIV', { class: 'novel-reading-settings-wrapper' });
        const trigger = new MiniElement('BUTTON', { id: 'novelReadingSettingsTrigger', 'aria-expanded': 'false' });
        const popover = new MiniElement('DIV', { id: 'novelReadingSettingsPopover', hidden: true });
        const closeBtn = new MiniElement('BUTTON', { id: 'novelReadingSettingsCloseBtn' });
        const defaultBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'default', 'aria-pressed': 'true' });
        const sepiaBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'sepia', 'aria-pressed': 'false' });
        const nightBtn = new MiniElement('BUTTON', { 'data-reader-surface-set': 'night', 'aria-pressed': 'false' });

        popover.appendChild(closeBtn);
        popover.appendChild(defaultBtn);
        popover.appendChild(sepiaBtn);
        popover.appendChild(nightBtn);
        wrapper.appendChild(trigger);
        wrapper.appendChild(popover);
        doc.body.appendChild(wrapper);

        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-reading-settings.js');
        delete require.cache[require.resolve(modPath)];
        const settingsMod = require(modPath);

        // 1. Genuine localStorage event updates surface without writing back
        const writesBefore = storage.writes;
        const removalsBefore = storage.removals;
        win.dispatchEvent({
            type: 'storage',
            storageArea: storage,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: 'sepia'
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'sepia');
        assert.strictEqual(sepiaBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(storage.writes, writesBefore);
        assert.strictEqual(storage.removals, removalsBefore);

        // 2. sessionStorage event is ignored
        win.dispatchEvent({
            type: 'storage',
            storageArea: sessionStore,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: 'night'
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'sepia');

        // 3. Unattributed event (missing storageArea) is ignored
        win.dispatchEvent({
            type: 'storage',
            storageArea: null,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: 'paper'
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'sepia');

        // 4. Genuine localStorage.clear() (key === null) resets to default without write-back
        win.dispatchEvent({
            type: 'storage',
            storageArea: storage,
            key: null,
            newValue: null
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), null);
        assert.strictEqual(defaultBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(storage.writes, writesBefore);
        assert.strictEqual(storage.removals, removalsBefore);

        // 5. Genuine key removal resets to default; invalid value falls back to default
        win.dispatchEvent({
            type: 'storage',
            storageArea: storage,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: 'night'
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'night');

        win.dispatchEvent({
            type: 'storage',
            storageArea: storage,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: null
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), null);

        win.dispatchEvent({
            type: 'storage',
            storageArea: storage,
            key: settingsMod.SURFACE_STORAGE_KEY,
            newValue: 'neon-garbage'
        });
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), null);
        assert.strictEqual(storage.writes, writesBefore);
        assert.strictEqual(storage.removals, removalsBefore);

        // 6. Throwing localStorage getter is handled safely
        const throwingWin = {
            get localStorage() { throw new Error('SecurityError'); }
        };
        assert.strictEqual(settingsMod.isLocalStorageEvent(throwingWin, { storageArea: storage, key: settingsMod.SURFACE_STORAGE_KEY }), false);
        assert.strictEqual(settingsMod.resolveStorageEventSurface(throwingWin, { storageArea: storage, key: settingsMod.SURFACE_STORAGE_KEY, newValue: 'sepia' }), null);

        // 7. Blocked storage writes: openPopover() reflects actual effective data-reader-surface ('sepia'), not stale storage ('default')
        storage.blockWrites = true;
        settingsMod.applyReaderSurface('sepia', true, doc, win);
        assert.strictEqual(doc.documentElement.getAttribute('data-reader-surface'), 'sepia');
        assert.strictEqual(storage.getItem(settingsMod.SURFACE_STORAGE_KEY), null);

        doc.__klNovelReadingSettingsController.openPopover();
        assert.strictEqual(sepiaBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(defaultBtn.getAttribute('aria-pressed'), 'false');
    });

    test('reader-reading-settings.js readout reflects actual displayed 18px-base prose size across scale steps and computed styles', () => {
        const sizeDisplay = new MiniElement('SPAN', { 'data-reading-font-size-display': '' });
        const article = new MiniElement('ARTICLE', { class: 'novel-reader-chapter-body' });
        doc.body.appendChild(sizeDisplay);
        doc.body.appendChild(article);

        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-reading-settings.js');
        delete require.cache[require.resolve(modPath)];
        const settingsMod = require(modPath);

        // Default (16 / scale 1 -> 18px)
        doc.documentElement.setAttribute('data-reading-font-size', '16');
        doc.documentElement.setAttribute('data-reading-scale', '1');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '18px');
        assert.strictEqual(sizeDisplay.textContent, '18px');

        // Decrease (14 / scale 0.875 -> 15.75 -> 16px)
        doc.documentElement.setAttribute('data-reading-font-size', '14');
        doc.documentElement.setAttribute('data-reading-scale', '0.875');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '16px');

        // Increase steps (18 -> 20px, 20 -> 23px, 22 -> 25px, 24 -> 27px)
        doc.documentElement.setAttribute('data-reading-font-size', '18');
        doc.documentElement.setAttribute('data-reading-scale', '1.125');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '20px');

        doc.documentElement.setAttribute('data-reading-font-size', '20');
        doc.documentElement.setAttribute('data-reading-scale', '1.25');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '23px');

        doc.documentElement.setAttribute('data-reading-font-size', '22');
        doc.documentElement.setAttribute('data-reading-scale', '1.375');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '25px');

        doc.documentElement.setAttribute('data-reading-font-size', '24');
        doc.documentElement.setAttribute('data-reading-scale', '1.5');
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '27px');

        // Live computed font-size on .novel-reader-chapter-body takes precedence
        article.style.fontSize = '22.5px';
        assert.strictEqual(settingsMod.syncFontSizeReadout(doc, win), '23px');
    });

    test('reader-reading-settings.js uses non-modal disclosure on desktop and modal sheet with inert + resize cleanup on mobile', () => {
        const nav = new MiniElement('NAV', { class: 'kl-navbar' });
        const main = new MiniElement('MAIN', { class: 'novel-chapter-reading' });
        const utilityRow = new MiniElement('DIV', { class: 'novel-chapter-utility-row' });
        const breadcrumb = new MiniElement('NAV', { class: 'novel-chapter-breadcrumb' });
        const wrapper = new MiniElement('DIV', { class: 'novel-reading-settings-wrapper' });
        const trigger = new MiniElement('BUTTON', { id: 'novelReadingSettingsTrigger', 'aria-expanded': 'false' });
        const popover = new MiniElement('DIV', { id: 'novelReadingSettingsPopover', hidden: true });
        const closeBtn = new MiniElement('BUTTON', { id: 'novelReadingSettingsCloseBtn' });
        const incBtn = new MiniElement('BUTTON', { 'data-reading-font-action': 'increase' });
        const backdrop = new MiniElement('DIV', { id: 'novelReadingSettingsBackdrop', hidden: true });
        const article = new MiniElement('ARTICLE', { class: 'novel-reader-chapter-body' });

        popover.appendChild(closeBtn);
        popover.appendChild(incBtn);
        wrapper.appendChild(trigger);
        wrapper.appendChild(popover);
        utilityRow.appendChild(breadcrumb);
        utilityRow.appendChild(wrapper);
        main.appendChild(utilityRow);
        main.appendChild(article);
        doc.body.appendChild(nav);
        doc.body.appendChild(main);
        doc.body.appendChild(backdrop);

        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-reading-settings.js');
        delete require.cache[require.resolve(modPath)];
        require(modPath);

        const ctrl = doc.__klNovelReadingSettingsController;

        // Desktop 1440px: non-modal popover (no aria-modal, no inert, no scroll lock, Tab NOT trapped)
        win.innerWidth = 1440;
        ctrl.openPopover();
        assert.strictEqual(popover.getAttribute('aria-modal'), null);
        assert.strictEqual(doc.body.classList.contains('has-reading-settings-sheet-open'), false);
        assert.strictEqual(ctrl.getState().inertCount, 0);
        assert.strictEqual(closeBtn.focused, true);

        doc.activeElement = incBtn;
        const desktopTab = doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false });
        assert.strictEqual(desktopTab.defaultPrevented, false);

        // Escape restores focus to trigger
        doc.dispatchEvent({ type: 'keydown', key: 'Escape' });
        assert.strictEqual(popover.hasAttribute('hidden'), true);
        assert.strictEqual(trigger.focused, true);

        // Mobile 390px: modal sheet (aria-modal=true, scroll lock, background inert, backdrop interactive, Tab wraps)
        win.innerWidth = 390;
        ctrl.openPopover();
        assert.strictEqual(popover.getAttribute('aria-modal'), 'true');
        assert.strictEqual(doc.body.classList.contains('has-reading-settings-sheet-open'), true);
        assert.strictEqual(backdrop.hasAttribute('hidden'), false);
        assert.strictEqual(backdrop.inert, false);
        assert.strictEqual(nav.inert, true);
        assert.strictEqual(article.inert, true);
        assert.strictEqual(popover.inert, false);

        doc.activeElement = incBtn;
        const mobileTab = doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false });
        assert.strictEqual(mobileTab.defaultPrevented, true);
        assert.strictEqual(doc.activeElement, closeBtn);

        // Resize to desktop 1024px cleanly releases modal inert, backdrop, aria-modal, and scroll lock
        win.innerWidth = 1024;
        win.dispatchEvent({ type: 'resize' });
        assert.strictEqual(popover.getAttribute('aria-modal'), null);
        assert.strictEqual(doc.body.classList.contains('has-reading-settings-sheet-open'), false);
        assert.strictEqual(nav.inert, false);
        assert.strictEqual(article.inert, false);
        assert.strictEqual(backdrop.hasAttribute('hidden'), true);
        assert.strictEqual(ctrl.getState().inertCount, 0);
    });

    test('reader-bookmark.js toggles Bookmarks Edit Mode cleanly and updates live count on removal', async () => {
        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-bookmark.js');
        delete require.cache[require.resolve(modPath)];
        const bookmarkMod = require(modPath);

        const countEl = new MiniElement('SPAN', { id: 'novelBookmarksCount' });
        countEl.textContent = '1 / 100 chương';
        const toggleBtn = new MiniElement('BUTTON', { id: 'novelBookmarksEditToggle', 'aria-pressed': 'false' });
        const statusEl = new MiniElement('DIV', { id: 'novelBookmarksStatus' });
        const listEl = new MiniElement('DIV', { id: 'novelBookmarksList', class: 'novel-bookmarks-list' });
        const itemEl = new MiniElement('DIV', { class: 'novel-bookmark-item' });
        const removeBtn = new MiniElement('BUTTON', {
            class: 'novel-bookmark-remove-btn js-novel-bookmark-remove-btn',
            'data-unbookmark-url': '/novel/chapters/abc/bookmark',
            'data-csrf-token': 'tok',
            'data-csrf-header': 'X-CSRF-TOKEN'
        });
        const emptyEl = new MiniElement('DIV', { id: 'novelBookmarksEmpty', class: 'd-none' });
        const footnoteEl = new MiniElement('P', { id: 'novelBookmarksFootnote' });

        itemEl.appendChild(removeBtn);
        listEl.appendChild(itemEl);
        doc.body.appendChild(countEl);
        doc.body.appendChild(toggleBtn);
        doc.body.appendChild(statusEl);
        doc.body.appendChild(listEl);
        doc.body.appendChild(emptyEl);
        doc.body.appendChild(footnoteEl);

        bookmarkMod.initBookmarkEditModeToggle();
        bookmarkMod.initBookmarkListRemoval();

        toggleBtn.dispatch('click');
        assert.strictEqual(listEl.classList.contains('is-editing'), true);
        assert.strictEqual(toggleBtn.getAttribute('aria-pressed'), 'true');

        global.fetch = async () => ({ ok: false, status: 500 });
        await removeBtn.dispatch('click');
        await new Promise(r => setImmediate(r));
        assert.strictEqual(itemEl.classList.contains('is-removing'), false);
        assert.strictEqual(removeBtn.disabled, false);
        assert.strictEqual(statusEl.classList.contains('is-error'), true);

        global.fetch = async () => ({ ok: true, status: 204 });
        await removeBtn.dispatch('click');
        await new Promise(r => setImmediate(r));
        assert.strictEqual(countEl.textContent, '0 / 100 chương');
        assert.strictEqual(listEl.classList.contains('d-none'), true);
        assert.strictEqual(emptyEl.classList.contains('d-none'), false);
        assert.strictEqual(toggleBtn.hidden, true);
        assert.strictEqual(footnoteEl.hidden, true);
    });

    test('reader-chapter-toc.js filters hidden/inert/disabled ancestors, traps Tab & focusin with background inert, and releases cleanly on close/overlay-open', () => {
        const modPath = path.join(__dirname, '../../../main/resources/static/js/novel/reader-chapter-toc.js');
        delete require.cache[require.resolve(modPath)];
        const tocMod = require(modPath);

        const nav = new MiniElement('NAV', { class: 'kl-navbar' });
        const main = new MiniElement('MAIN', { class: 'novel-chapter-reading' });
        const trigger = new MiniElement('BUTTON', { class: 'js-novel-toc-trigger', 'aria-expanded': 'false' });
        const backdrop = new MiniElement('DIV', { id: 'novelTocBackdrop', hidden: true });
        const drawer = new MiniElement('ASIDE', { id: 'novelTocDrawer', hidden: true });
        const closeBtn = new MiniElement('BUTTON', { id: 'novelTocCloseBtn' });
        const visibleLink = new MiniElement('A', { href: '/novel/chapters/chuong-1', class: 'novel-toc-link' });

        // Controls inside hidden, inert, aria-hidden, display:none, and disabled-fieldset ancestors must be excluded
        const hiddenAncestor = new MiniElement('DIV', { hidden: true });
        const hiddenChildLink = new MiniElement('A', { href: '/hidden' });
        hiddenAncestor.appendChild(hiddenChildLink);

        const inertAncestor = new MiniElement('DIV', { inert: true });
        const inertChildBtn = new MiniElement('BUTTON');
        inertAncestor.appendChild(inertChildBtn);

        const ariaHiddenAncestor = new MiniElement('DIV', { 'aria-hidden': 'true' });
        const ariaHiddenChildLink = new MiniElement('A', { href: '/aria-hidden' });
        ariaHiddenAncestor.appendChild(ariaHiddenChildLink);

        const cssHiddenAncestor = new MiniElement('DIV');
        cssHiddenAncestor.style.display = 'none';
        const cssHiddenChildBtn = new MiniElement('BUTTON');
        cssHiddenAncestor.appendChild(cssHiddenChildBtn);

        const disabledFieldset = new MiniElement('FIELDSET', { disabled: true });
        const fieldsetBtn = new MiniElement('BUTTON');
        disabledFieldset.appendChild(fieldsetBtn);

        drawer.appendChild(closeBtn);
        drawer.appendChild(visibleLink);
        drawer.appendChild(hiddenAncestor);
        drawer.appendChild(inertAncestor);
        drawer.appendChild(ariaHiddenAncestor);
        drawer.appendChild(cssHiddenAncestor);
        drawer.appendChild(disabledFieldset);

        main.appendChild(trigger);
        doc.body.appendChild(nav);
        doc.body.appendChild(main);
        doc.body.appendChild(backdrop);
        doc.body.appendChild(drawer);

        tocMod.openDrawer(trigger);
        assert.strictEqual(drawer.hidden, false);
        assert.strictEqual(drawer.classList.contains('is-open'), true);
        assert.strictEqual(doc.body.classList.contains('has-toc-open'), true);
        assert.strictEqual(trigger.getAttribute('aria-expanded'), 'true');
        assert.strictEqual(nav.inert, true);
        assert.strictEqual(main.inert, true);
        assert.strictEqual(drawer.inert, false);
        assert.strictEqual(closeBtn.focused, true);

        const focusables = tocMod.getFocusableElements(drawer, win);
        assert.deepStrictEqual(focusables, [closeBtn, visibleLink]);

        // Shift+Tab from first wraps to last visible link (skipping hidden/inert/disabled descendants)
        doc.activeElement = closeBtn;
        const shiftTab = doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: true });
        assert.strictEqual(shiftTab.defaultPrevented, true);
        assert.strictEqual(doc.activeElement, visibleLink);

        // focusin escape back into drawer
        doc.dispatchEvent({ type: 'focusin', target: nav });
        assert.strictEqual(doc.activeElement, closeBtn);

        // Escape closes drawer, releases inert & scroll lock, restores focus to trigger
        doc.dispatchEvent({ type: 'keydown', key: 'Escape' });
        assert.strictEqual(drawer.classList.contains('is-open'), false);
        assert.strictEqual(doc.body.classList.contains('has-toc-open'), false);
        assert.strictEqual(nav.inert, false);
        assert.strictEqual(main.inert, false);
        assert.strictEqual(tocMod.getInertCount(), 0);
        assert.strictEqual(trigger.getAttribute('aria-expanded'), 'false');
        assert.strictEqual(trigger.focused, true);

        // Mutual exclusion via kl:overlay-open from Navbar drawer releases inert & scroll lock without stealing focus
        tocMod.openDrawer(trigger);
        assert.strictEqual(nav.inert, true);
        doc.dispatchEvent(new CustomEvent('kl:overlay-open', { detail: { source: 'mobile-nav' } }));
        assert.strictEqual(drawer.classList.contains('is-open'), false);
        assert.strictEqual(nav.inert, false);
        assert.strictEqual(main.inert, false);
        assert.strictEqual(doc.body.classList.contains('has-toc-open'), false);
    });
});
