const { describe, test } = require('node:test');
const assert = require('node:assert');
const NavbarShell = require('../../../main/resources/static/js/navbar-shell.js');

function createMockClassList(initial = []) {
    const set = new Set(initial);
    return {
        add(c) { set.add(c); },
        remove(c) { set.delete(c); },
        contains(c) { return set.has(c); },
        toggle(c, force) {
            if (force === undefined) {
                if (set.has(c)) { set.delete(c); return false; }
                set.add(c); return true;
            }
            if (force) set.add(c); else set.delete(c);
            return force;
        }
    };
}

function createMockElement(id, initialAttrs = {}, initialClasses = [], tagName = 'DIV') {
    const attrs = { ...initialAttrs };
    const listeners = {};
    let focusCount = 0;
    const children = [];
    const el = {
        id,
        tagName: tagName.toUpperCase(),
        parentElement: null,
        inert: Object.prototype.hasOwnProperty.call(attrs, 'inert'),
        hidden: Object.prototype.hasOwnProperty.call(attrs, 'hidden'),
        disabled: false,
        children,
        classList: createMockClassList(initialClasses),
        getAttribute(k) { return Object.prototype.hasOwnProperty.call(attrs, k) ? attrs[k] : null; },
        setAttribute(k, v) {
            attrs[k] = String(v);
            if (k === 'hidden') el.hidden = true;
            if (k === 'inert') el.inert = true;
        },
        removeAttribute(k) {
            delete attrs[k];
            if (k === 'hidden') el.hidden = false;
            if (k === 'inert') el.inert = false;
        },
        hasAttribute(k) { return Object.prototype.hasOwnProperty.call(attrs, k); },
        addEventListener(type, fn) {
            if (!listeners[type]) listeners[type] = [];
            listeners[type].push(fn);
        },
        click() {
            const ev = { stopPropagation() {}, target: el };
            (listeners.click || []).forEach(fn => fn(ev));
        },
        focus() {
            focusCount++;
            if (el.__ownerDoc) {
                el.__ownerDoc.activeElement = el;
            }
        },
        getFocusCount() { return focusCount; },
        getListenerCount(type) { return (listeners[type] || []).length; },
        appendChild(child) {
            child.parentElement = el;
            children.push(child);
            return child;
        },
        closest(sel) {
            let cur = el;
            while (cur) {
                if (sel === 'nav' && cur.tagName === 'NAV') return cur;
                cur = cur.parentElement;
            }
            return null;
        },
        contains(target) {
            return target === el || children.some(c => c === target || (c.contains && c.contains(target)));
        },
        querySelector(sel) {
            for (const c of children) {
                if (sel === '.profile-avatar-button' && c.classList.contains('profile-avatar-button')) return c;
                if (sel === '.profile-dropdown' && c.classList.contains('profile-dropdown')) return c;
                if (sel === 'a, button' && (c.tagName === 'A' || c.tagName === 'BUTTON')) return c;
                const nested = c.querySelector ? c.querySelector(sel) : null;
                if (nested) return nested;
            }
            return null;
        },
        querySelectorAll(sel) {
            const out = [];
            for (const c of children) {
                const isFocusable = (
                    (c.tagName === 'A' && c.hasAttribute('href')) ||
                    (c.tagName === 'BUTTON' && !c.disabled) ||
                    (c.tagName === 'INPUT' && !c.disabled)
                );
                if (sel.includes('a[href]') && isFocusable) {
                    out.push(c);
                }
                if (c.querySelectorAll) {
                    out.push(...c.querySelectorAll(sel));
                }
            }
            return out;
        }
    };
    return el;
}

function createShellFixture({ innerWidth = 390 } = {}) {
    const nav = createMockElement('mainNav', {}, ['navbar', 'main-navbar', 'kl-navbar'], 'NAV');
    const navInner = createMockElement('navInner', {}, ['kl-navbar-inner'], 'DIV');
    const brandLink = createMockElement('brandLink', { href: '/home' }, ['kl-brand'], 'A');
    const desktopHomeLink = createMockElement('desktopHomeLink', { href: '/home', 'aria-current': 'page' }, ['navbar-home-link', 'active'], 'A');
    navInner.appendChild(brandLink);
    navInner.appendChild(desktopHomeLink);

    const profileMenu = createMockElement('profileMenu', {}, ['profile-menu'], 'DIV');
    const profileBtn = createMockElement('profileBtn', { 'aria-expanded': 'false' }, ['profile-avatar-button'], 'BUTTON');
    const profileDropdown = createMockElement('klAuthProfileDropdown', { hidden: '' }, ['profile-dropdown'], 'DIV');
    profileMenu.appendChild(profileBtn);
    profileMenu.appendChild(profileDropdown);
    navInner.appendChild(profileMenu);

    const mobileToggle = createMockElement('klMobileNavToggle', { 'aria-expanded': 'false', 'aria-label': 'Mở menu điều hướng' }, ['kl-mobile-nav-toggle'], 'BUTTON');
    navInner.appendChild(mobileToggle);
    nav.appendChild(navInner);

    const mobileBackdrop = createMockElement('klMobileNavBackdrop', { hidden: '' }, ['kl-mobile-nav-backdrop'], 'DIV');
    const mobileDrawer = createMockElement('klMobileNavDrawer', { hidden: '', role: 'dialog', 'aria-modal': 'true' }, ['kl-mobile-nav-drawer'], 'DIV');
    const mobileClose = createMockElement('klMobileNavClose', {}, ['kl-icon-btn'], 'BUTTON');
    const drawerLink1 = createMockElement('drawerHome', { href: '/home' }, ['kl-mobile-nav-link'], 'A');
    const drawerThemeBtn = createMockElement('klMobileThemeToggle', {}, ['kl-mobile-nav-link', 'kl-mobile-theme-btn'], 'BUTTON');
    mobileDrawer.appendChild(mobileClose);
    mobileDrawer.appendChild(drawerLink1);
    mobileDrawer.appendChild(drawerThemeBtn);
    nav.appendChild(mobileBackdrop);
    nav.appendChild(mobileDrawer);

    const mainRegion = createMockElement('mainContent', {}, [], 'MAIN');
    const preExistingInertRegion = createMockElement('preExistingInert', { inert: '' }, [], 'SECTION');
    const body = createMockElement('body', {}, [], 'BODY');
    body.appendChild(nav);
    body.appendChild(mainRegion);
    body.appendChild(preExistingInertRegion);

    const wikiSearch = createMockElement('navbarWikiSearch', {}, ['navbar-wiki-search'], 'DIV');
    const wikiSearchForm = createMockElement('navbarWikiSearchForm', { inert: '', 'aria-hidden': 'true' }, ['navbar-wiki-search-form'], 'FORM');
    const wikiSearchToggle = createMockElement('navbarWikiSearchToggle', { 'aria-expanded': 'false' }, ['navbar-wiki-search-toggle'], 'BUTTON');
    wikiSearchToggle.addEventListener('click', () => {
        const next = !wikiSearch.classList.contains('is-open');
        wikiSearch.classList.toggle('is-open', next);
        wikiSearchToggle.setAttribute('aria-expanded', String(next));
    });

    const notifPanel = createMockElement('navbarNotificationsPanel', { hidden: '' }, ['navbar-notifications-panel'], 'DIV');
    const bellBtn = createMockElement('navbarBellButton', { 'aria-expanded': 'false' }, ['navbar-bell-button'], 'BUTTON');
    bellBtn.addEventListener('click', () => {
        const willOpen = notifPanel.hasAttribute('hidden');
        if (willOpen) notifPanel.removeAttribute('hidden'); else notifPanel.setAttribute('hidden', '');
        bellBtn.setAttribute('aria-expanded', String(willOpen));
    });

    const byId = {
        klMobileNavToggle: mobileToggle,
        klMobileNavDrawer: mobileDrawer,
        klMobileNavBackdrop: mobileBackdrop,
        klMobileNavClose: mobileClose,
        navbarWikiSearch: wikiSearch,
        navbarWikiSearchForm: wikiSearchForm,
        navbarWikiSearchToggle: wikiSearchToggle,
        navbarNotificationsPanel: notifPanel,
        navbarBellButton: bellBtn
    };

    const docListeners = {};
    const winListeners = {};
    const outsideEl = createMockElement('outside', {}, [], 'BUTTON');

    const doc = {
        body,
        activeElement: null,
        getElementById(id) { return byId[id] || null; },
        querySelector(sel) {
            if (sel === '.kl-navbar' || sel === 'nav') return nav;
            if (sel === '.kl-nav-links a.active' || sel === '.kl-nav-links a[aria-current="page"]' || sel === '.kl-nav-links a') return desktopHomeLink;
            if (sel === '.kl-brand') return brandLink;
            return null;
        },
        querySelectorAll(sel) { return sel === '.profile-menu' ? [profileMenu] : []; },
        addEventListener(type, fn) {
            if (!docListeners[type]) docListeners[type] = [];
            docListeners[type].push(fn);
        },
        dispatchEvent(ev) {
            (docListeners[ev.type] || []).forEach(fn => fn(ev));
        },
        dispatchKeydown(key, extra = {}) {
            let defaultPrevented = false;
            const ev = { key, shiftKey: false, ...extra, preventDefault() { defaultPrevented = true; } };
            (docListeners.keydown || []).forEach(fn => fn(ev));
            return defaultPrevented;
        },
        dispatchFocusIn(target) {
            doc.activeElement = target;
            (docListeners.focusin || []).forEach(fn => fn({ target }));
        },
        dispatchOutsideClick() {
            (docListeners.click || []).forEach(fn => fn({ target: outsideEl }));
        },
        getListenerCount(type) { return (docListeners[type] || []).length; }
    };

    [
        brandLink, desktopHomeLink, profileBtn, mobileToggle,
        mobileClose, drawerLink1, drawerThemeBtn, outsideEl
    ].forEach((el) => { el.__ownerDoc = doc; });

    const win = {
        innerWidth,
        getComputedStyle(el) {
            if (el === mobileToggle) {
                return { display: win.innerWidth >= 768 ? 'none' : 'inline-flex', visibility: 'visible' };
            }
            if (el === desktopHomeLink) {
                return { display: win.innerWidth >= 768 ? 'inline-flex' : 'none', visibility: 'visible' };
            }
            return { display: 'block', visibility: 'visible' };
        },
        addEventListener(type, fn) {
            if (!winListeners[type]) winListeners[type] = [];
            winListeners[type].push(fn);
        },
        resizeTo(w) {
            win.innerWidth = w;
            (winListeners.resize || []).forEach(fn => fn());
        }
    };

    return {
        doc, win, nav, navInner, brandLink, desktopHomeLink, mainRegion, preExistingInertRegion,
        profileMenu, profileBtn, profileDropdown,
        mobileToggle, mobileDrawer, mobileClose, drawerLink1, drawerThemeBtn, mobileBackdrop,
        wikiSearch, wikiSearchForm, wikiSearchToggle, notifPanel, bellBtn, outsideEl
    };
}

describe('UIUX-STAGE04.2A Global Navbar Shell Controller Tests', () => {

    test('1. Profile menu toggles on click, sets aria-expanded, and closes on Escape with focus return', () => {
        const fx = createShellFixture();
        const ctrl = NavbarShell.initNavbarShell(fx.doc, fx.win);

        assert.strictEqual(ctrl.getState().isProfileOpen, false);
        assert.strictEqual(fx.profileDropdown.hasAttribute('hidden'), true);

        fx.profileBtn.click();
        assert.strictEqual(ctrl.getState().isProfileOpen, true);
        assert.strictEqual(fx.profileDropdown.hasAttribute('hidden'), false);
        assert.strictEqual(fx.profileBtn.getAttribute('aria-expanded'), 'true');

        fx.doc.dispatchKeydown('Escape');
        assert.strictEqual(ctrl.getState().isProfileOpen, false);
        assert.strictEqual(fx.profileDropdown.hasAttribute('hidden'), true);
        assert.strictEqual(fx.profileBtn.getAttribute('aria-expanded'), 'false');
        assert.strictEqual(fx.profileBtn.getFocusCount(), 1);
    });

    test('2. Mobile navigation drawer opens with body scroll lock, closes on Escape/backdrop/desktop-resize, and restores focus', () => {
        const fx = createShellFixture({ innerWidth: 390 });
        const ctrl = NavbarShell.initNavbarShell(fx.doc, fx.win);

        fx.mobileToggle.click();
        assert.strictEqual(ctrl.getState().isMobileNavOpen, true);
        assert.strictEqual(fx.mobileDrawer.hasAttribute('hidden'), false);
        assert.strictEqual(fx.mobileBackdrop.hasAttribute('hidden'), false);
        assert.strictEqual(fx.doc.body.classList.contains('kl-mobile-nav-open'), true);
        assert.strictEqual(fx.mobileClose.getFocusCount(), 1);

        // Backdrop click closes & restores focus to toggle
        fx.mobileBackdrop.click();
        assert.strictEqual(ctrl.getState().isMobileNavOpen, false);
        assert.strictEqual(fx.mobileDrawer.hasAttribute('hidden'), true);
        assert.strictEqual(fx.doc.body.classList.contains('kl-mobile-nav-open'), false);
        assert.strictEqual(fx.mobileToggle.getFocusCount(), 1);

        // Reopen then resize to desktop >= 768px -> auto-closes without scroll lock leak
        fx.mobileToggle.click();
        assert.strictEqual(ctrl.getState().isMobileNavOpen, true);
        fx.win.resizeTo(1024);
        assert.strictEqual(ctrl.getState().isMobileNavOpen, false);
        assert.strictEqual(fx.doc.body.classList.contains('kl-mobile-nav-open'), false);
    });

    test('3. Mutual exclusivity prevents Profile Dropdown, Mobile Drawer, Wiki Search, and Notifications from overlapping', () => {
        const fx = createShellFixture();
        const ctrl = NavbarShell.initNavbarShell(fx.doc, fx.win);

        // Open search & notifications first
        fx.wikiSearchToggle.click();
        fx.bellBtn.click();
        assert.strictEqual(fx.wikiSearch.classList.contains('is-open'), true);
        assert.strictEqual(fx.notifPanel.hasAttribute('hidden'), false);

        // Opening profile menu closes search & notifications
        fx.profileBtn.click();
        assert.strictEqual(ctrl.getState().isProfileOpen, true);
        assert.strictEqual(fx.wikiSearch.classList.contains('is-open'), false);
        assert.strictEqual(fx.notifPanel.hasAttribute('hidden'), true);

        // Opening mobile drawer closes profile menu
        fx.mobileToggle.click();
        assert.strictEqual(ctrl.getState().isMobileNavOpen, true);
        assert.strictEqual(ctrl.getState().isProfileOpen, false);
        assert.strictEqual(fx.profileDropdown.hasAttribute('hidden'), true);
    });

    test('4. Repeated initNavbarShell calls are idempotent and register zero duplicate listeners', () => {
        const fx = createShellFixture();
        const c1 = NavbarShell.initNavbarShell(fx.doc, fx.win);
        const c2 = NavbarShell.initNavbarShell(fx.doc, fx.win);
        assert.strictEqual(c1, c2);
        assert.strictEqual(fx.profileBtn.getListenerCount('click'), 1);
        assert.strictEqual(fx.mobileToggle.getListenerCount('click'), 1);
        assert.strictEqual(fx.doc.getListenerCount('keydown'), 1);
        assert.strictEqual(fx.doc.getListenerCount('click'), 1);
    });

    test('5. Mobile drawer traps Tab and Shift+Tab inside drawer and guards against focusin escape', () => {
        const fx = createShellFixture({ innerWidth: 390 });
        NavbarShell.initNavbarShell(fx.doc, fx.win);

        fx.mobileToggle.click();
        assert.strictEqual(fx.doc.activeElement, fx.mobileClose);

        // Shift+Tab from first focusable wraps to last drawer control
        const wrappedBack = fx.doc.dispatchKeydown('Tab', { shiftKey: true });
        assert.strictEqual(wrappedBack, true);
        assert.strictEqual(fx.doc.activeElement, fx.drawerThemeBtn);

        // Tab from last focusable wraps back to first drawer control
        const wrappedFwd = fx.doc.dispatchKeydown('Tab', { shiftKey: false });
        assert.strictEqual(wrappedFwd, true);
        assert.strictEqual(fx.doc.activeElement, fx.mobileClose);

        // Programmatic focusin outside drawer is pulled back inside drawer
        fx.doc.dispatchFocusIn(fx.outsideEl);
        assert.strictEqual(fx.doc.activeElement, fx.mobileClose);
    });

    test('6. Mobile drawer applies temporary inert to body siblings and .kl-navbar-inner without making <nav> inert, and restores cleanly on close', () => {
        const fx = createShellFixture({ innerWidth: 390 });
        const ctrl = NavbarShell.initNavbarShell(fx.doc, fx.win);

        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(fx.preExistingInertRegion.hasAttribute('inert'), true);

        fx.mobileToggle.click();
        assert.strictEqual(fx.nav.hasAttribute('inert'), false, 'Enclosing <nav> must NEVER be marked inert');
        assert.strictEqual(fx.mobileDrawer.hasAttribute('inert'), false);
        assert.strictEqual(fx.mobileBackdrop.hasAttribute('inert'), false);
        assert.strictEqual(fx.navInner.hasAttribute('inert'), true, '.kl-navbar-inner must be inert while modal drawer is open');
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), true, 'Main page sibling must be inert while modal drawer is open');

        fx.doc.dispatchKeydown('Escape');
        assert.strictEqual(ctrl.getState().isMobileNavOpen, false);
        assert.strictEqual(ctrl.getState().inertCount, 0);
        assert.strictEqual(fx.navInner.hasAttribute('inert'), false);
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(fx.preExistingInertRegion.hasAttribute('inert'), true, 'Pre-existing inert attribute must be preserved');
        assert.strictEqual(fx.doc.activeElement, fx.mobileToggle);
    });

    test('7. Desktop resize (>= 768px) releases inert/scroll-lock and restores focus to a visible desktop target rather than hidden mobile toggle', () => {
        const fx = createShellFixture({ innerWidth: 390 });
        const ctrl = NavbarShell.initNavbarShell(fx.doc, fx.win);

        fx.mobileToggle.click();
        assert.strictEqual(fx.doc.activeElement, fx.mobileClose);
        const toggleFocusBefore = fx.mobileToggle.getFocusCount();

        fx.win.resizeTo(1024);
        assert.strictEqual(ctrl.getState().isMobileNavOpen, false);
        assert.strictEqual(ctrl.getState().inertCount, 0);
        assert.strictEqual(fx.doc.body.classList.contains('kl-mobile-nav-open'), false);
        assert.strictEqual(fx.navInner.hasAttribute('inert'), false);
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(fx.mobileToggle.getFocusCount(), toggleFocusBefore, 'Hidden mobile toggle must not receive focus at desktop width');
        assert.strictEqual(fx.doc.activeElement, fx.desktopHomeLink, 'Visible active desktop nav link should receive restored focus');
    });
});
