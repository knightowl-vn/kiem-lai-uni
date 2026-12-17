const { describe, test } = require('node:test');
const assert = require('node:assert');

const NavbarSearch = require('../../../main/resources/static/js/navbar-search.js');
const NavbarNotifications = require('../../../main/resources/static/js/navbar-notifications.js');
const NavbarShell = require('../../../main/resources/static/js/navbar-shell.js');

function createElement(tagName, id = '', initialClasses = [], initialAttrs = {}) {
    const attrs = { ...initialAttrs };
    const classes = new Set(initialClasses);
    const listeners = {};
    const children = [];
    let focusCount = 0;
    let selectCount = 0;

    const el = {
        tagName: tagName.toUpperCase(),
        id,
        value: '',
        textContent: '',
        href: attrs.href || '',
        disabled: false,
        hidden: Object.prototype.hasOwnProperty.call(attrs, 'hidden'),
        inert: Object.prototype.hasOwnProperty.call(attrs, 'inert'),
        parentElement: null,
        ownerDocument: null,
        children,
        get innerHTML() { return ''; },
        set innerHTML(val) { if (val === '') children.length = 0; },
        get className() { return Array.from(classes).join(' '); },
        set className(val) {
            classes.clear();
            String(val || '').split(/\s+/).filter(Boolean).forEach((c) => classes.add(c));
        },
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c),
            toggle: (c, force) => {
                const next = typeof force === 'boolean' ? force : !classes.has(c);
                if (next) classes.add(c); else classes.delete(c);
                return next;
            }
        },
        setAttribute(k, v) {
            attrs[k] = String(v);
            if (k === 'hidden') el.hidden = true;
            if (k === 'inert') el.inert = true;
            if (k === 'href') el.href = String(v);
        },
        getAttribute(k) {
            if (k === 'hidden') return el.hidden ? '' : null;
            return Object.prototype.hasOwnProperty.call(attrs, k) ? attrs[k] : null;
        },
        removeAttribute(k) {
            delete attrs[k];
            if (k === 'hidden') el.hidden = false;
            if (k === 'inert') el.inert = false;
        },
        hasAttribute(k) {
            if (k === 'hidden') return el.hidden;
            return Object.prototype.hasOwnProperty.call(attrs, k);
        },
        appendChild(child) {
            child.parentElement = el;
            child.ownerDocument = el.ownerDocument;
            children.push(child);
            return child;
        },
        removeChild(child) {
            const idx = children.indexOf(child);
            if (idx >= 0) {
                children.splice(idx, 1);
                child.parentElement = null;
            }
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
            if (!target) return false;
            if (target === el) return true;
            return children.some((c) => c === target || c.contains(target));
        },
        matchesSelector(sel) {
            if (sel === '.profile-menu') return classes.has('profile-menu');
            if (sel === '.profile-avatar-button') return classes.has('profile-avatar-button');
            if (sel === '.profile-dropdown') return classes.has('profile-dropdown');
            if (sel === '.navbar-wiki-search-submit') return classes.has('navbar-wiki-search-submit');
            if (sel === '.kl-navbar' || sel === 'nav') return el.tagName === 'NAV';
            if (sel === '.kl-brand') return classes.has('kl-brand');
            if (sel === '.kl-nav-links a.active' || sel === '.kl-nav-links a[aria-current="page"]' || sel === '.kl-nav-links a') {
                return classes.has('navbar-home-link');
            }
            if (sel === 'a, button') return el.tagName === 'A' || el.tagName === 'BUTTON';
            if (sel.includes('a[href]')) {
                return (
                    (el.tagName === 'A' && el.hasAttribute('href')) ||
                    (el.tagName === 'BUTTON' && !el.disabled) ||
                    (el.tagName === 'INPUT' && !el.disabled && el.getAttribute('type') !== 'hidden') ||
                    (el.getAttribute('tabindex') !== null && el.getAttribute('tabindex') !== '-1')
                );
            }
            return false;
        },
        querySelector(sel) {
            for (const c of children) {
                if (c.matchesSelector(sel)) return c;
                const nested = c.querySelector(sel);
                if (nested) return nested;
            }
            return null;
        },
        querySelectorAll(sel) {
            const out = [];
            for (const c of children) {
                if (c.matchesSelector(sel)) out.push(c);
                out.push(...c.querySelectorAll(sel));
            }
            return out;
        },
        addEventListener(type, fn) {
            if (!listeners[type]) listeners[type] = [];
            listeners[type].push(fn);
        },
        dispatchEvent(ev) {
            if (!ev.target) ev.target = el;
            let stopped = false;
            const origStop = ev.stopPropagation;
            ev.stopPropagation = () => {
                stopped = true;
                if (origStop) origStop();
            };
            (listeners[ev.type] || []).forEach((fn) => fn(ev));
            if (!stopped && el.parentElement) {
                el.parentElement.dispatchEvent(ev);
            } else if (!stopped && el.ownerDocument) {
                el.ownerDocument.dispatchEvent(ev);
            }
        },
        click() {
            el.dispatchEvent({ type: 'click', target: el, preventDefault() {}, stopPropagation() {} });
        },
        focus() {
            focusCount++;
            if (el.ownerDocument) {
                el.ownerDocument.activeElement = el;
            }
        },
        blur() {
            if (el.ownerDocument && el.ownerDocument.activeElement === el) {
                el.ownerDocument.activeElement = null;
            }
        },
        select() {
            selectCount++;
        },
        getFocusCount: () => focusCount,
        getSelectCount: () => selectCount
    };
    return el;
}

function createFullNavbarFixture({ innerWidth = 1024 } = {}) {
    const docListeners = {};
    const winListeners = {};
    const byId = {};
    const fetchLog = [];

    const doc = {
        activeElement: null,
        body: null,
        getElementById(id) { return byId[id] || null; },
        createElement(tag) {
            const el = createElement(tag);
            el.ownerDocument = doc;
            return el;
        },
        querySelector(sel) {
            return doc.body ? doc.body.querySelector(sel) : null;
        },
        querySelectorAll(sel) {
            return doc.body ? doc.body.querySelectorAll(sel) : [];
        },
        addEventListener(type, fn) {
            if (!docListeners[type]) docListeners[type] = [];
            docListeners[type].push(fn);
        },
        dispatchEvent(ev) {
            (docListeners[ev.type] || []).forEach((fn) => fn(ev));
        }
    };

    function reg(el) {
        el.ownerDocument = doc;
        if (el.id) byId[el.id] = el;
        return el;
    }

    const body = reg(createElement('body'));
    doc.body = body;

    const nav = reg(createElement('nav', 'mainNav', ['navbar', 'main-navbar', 'kl-navbar']));
    const navInner = reg(createElement('div', 'navInner', ['kl-navbar-inner']));
    const brand = reg(createElement('a', 'brandLink', ['kl-brand'], { href: '/home' }));
    const homeLink = reg(createElement('a', 'homeLink', ['navbar-home-link', 'active'], { href: '/home', 'aria-current': 'page' }));
    const actions = reg(createElement('div', 'navActions', ['kl-nav-actions']));

    // Search
    const searchContainer = reg(createElement('div', 'navbarWikiSearch', ['navbar-wiki-search']));
    const searchForm = reg(createElement('form', 'navbarWikiSearchForm', ['navbar-wiki-search-form'], { inert: '', 'aria-hidden': 'true' }));
    const searchInput = reg(createElement('input', 'navbarWikiKeyword', ['navbar-wiki-search-input'], { type: 'search', name: 'q' }));
    const searchSubmit = reg(createElement('button', 'navbarWikiSubmit', ['navbar-wiki-search-submit'], { type: 'submit' }));
    const searchToggle = reg(createElement('button', 'navbarWikiSearchToggle', ['navbar-wiki-search-toggle', 'kl-shell-btn'], { 'aria-expanded': 'false' }));
    searchForm.appendChild(searchInput);
    searchForm.appendChild(searchSubmit);
    searchContainer.appendChild(searchForm);
    searchContainer.appendChild(searchToggle);

    // Notifications
    const notifContainer = reg(createElement('div', 'navbarNotifications', ['navbar-notifications'], { 'data-csrf-token': 'tok', 'data-csrf-header': 'X-CSRF-TOKEN' }));
    const bellBtn = reg(createElement('button', 'navbarBellButton', ['navbar-bell-button', 'kl-shell-btn'], { 'aria-expanded': 'false' }));
    const bellBadge = reg(createElement('span', 'navbarBellBadge', ['navbar-bell-badge'], { hidden: '' }));
    const bellBadgeSr = reg(createElement('span', 'navbarBellBadgeSr', ['visually-hidden']));
    bellBtn.appendChild(bellBadge);
    bellBtn.appendChild(bellBadgeSr);
    const notifPanel = reg(createElement('div', 'navbarNotificationsPanel', ['navbar-notifications-panel'], { role: 'region', hidden: '' }));
    const notifBack = reg(createElement('button', 'notifMobileBackButton', ['notif-mobile-back-button']));
    const notifMarkAll = reg(createElement('button', 'notifMarkAllBtn', ['notif-mark-all-btn']));
    const notifFilterAll = reg(createElement('button', 'notifFilterAll', ['notif-filter-btn', 'is-active']));
    const notifFilterUnread = reg(createElement('button', 'notifFilterUnread', ['notif-filter-btn']));
    const notifFeedList = reg(createElement('div', 'notifFeedList', ['notif-feed-list']));
    const notifFeedFooter = reg(createElement('div', 'notifFeedFooter', ['notif-feed-footer'], { hidden: '' }));
    const notifLoadMore = reg(createElement('button', 'notifLoadMoreBtn', ['notif-load-more-btn']));
    notifFeedFooter.appendChild(notifLoadMore);
    notifPanel.appendChild(notifBack);
    notifPanel.appendChild(notifMarkAll);
    notifPanel.appendChild(notifFilterAll);
    notifPanel.appendChild(notifFilterUnread);
    notifPanel.appendChild(notifFeedList);
    notifPanel.appendChild(notifFeedFooter);
    notifContainer.appendChild(bellBtn);
    notifContainer.appendChild(notifPanel);

    // Mobile drawer trigger
    const mobileToggle = reg(createElement('button', 'klMobileNavToggle', ['kl-mobile-nav-toggle'], { 'aria-expanded': 'false' }));

    // Profile menu
    const profileMenu = reg(createElement('div', 'profileMenu', ['profile-menu']));
    const profileBtn = reg(createElement('button', 'profileBtn', ['profile-avatar-button'], { 'aria-expanded': 'false' }));
    const profileDropdown = reg(createElement('div', 'klAuthProfileDropdown', ['profile-dropdown'], { hidden: '' }));
    profileMenu.appendChild(profileBtn);
    profileMenu.appendChild(profileDropdown);

    actions.appendChild(searchContainer);
    actions.appendChild(notifContainer);
    actions.appendChild(mobileToggle);
    actions.appendChild(profileMenu);

    navInner.appendChild(brand);
    navInner.appendChild(homeLink);
    navInner.appendChild(actions);

    const mobileBackdrop = reg(createElement('div', 'klMobileNavBackdrop', ['kl-mobile-nav-backdrop'], { hidden: '' }));
    const mobileDrawer = reg(createElement('div', 'klMobileNavDrawer', ['kl-mobile-nav-drawer'], { role: 'dialog', 'aria-modal': 'true', hidden: '' }));
    const mobileClose = reg(createElement('button', 'klMobileNavClose', ['kl-icon-btn']));
    const drawerLink = reg(createElement('a', 'drawerHomeLink', ['kl-mobile-nav-link'], { href: '/home' }));
    mobileDrawer.appendChild(mobileClose);
    mobileDrawer.appendChild(drawerLink);

    nav.appendChild(navInner);
    nav.appendChild(mobileBackdrop);
    nav.appendChild(mobileDrawer);

    const mainRegion = reg(createElement('main', 'pageMain'));
    const mainBtn = reg(createElement('button', 'mainBtn'));
    mainRegion.appendChild(mainBtn);

    body.appendChild(nav);
    body.appendChild(mainRegion);

    const win = {
        innerWidth,
        setTimeout: () => 1,
        clearTimeout: () => {},
        getComputedStyle(el) {
            if (el === mobileToggle) {
                return { display: win.innerWidth >= 768 ? 'none' : 'inline-flex', visibility: 'visible' };
            }
            if (el === notifBack) {
                return { display: win.innerWidth >= 768 ? 'none' : 'inline-flex', visibility: 'visible' };
            }
            if (el === homeLink) {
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
            (winListeners.resize || []).forEach((fn) => fn());
        },
        fetch: async (url) => {
            fetchLog.push(url);
            if (url.includes('/unread-count')) {
                return { ok: true, status: 200, json: async () => ({ unreadCount: 2 }) };
            }
            if (url.includes('/api/notifications?')) {
                return {
                    ok: true,
                    status: 200,
                    json: async () => ({
                        page: 0,
                        hasNext: false,
                        items: [
                            { id: 'n1', type: 'COMMENT_REPLY', actorDisplayNameSnapshot: 'Trần Bình An', targetTitleSnapshot: 'Chương 1', unread: true, actionUrl: '/novel', createdAt: new Date().toISOString() }
                        ]
                    })
                };
            }
            return { ok: true, status: 204, json: async () => ({}) };
        }
    };

    const searchCtrl = NavbarSearch.initNavbarSearch(doc, win);
    const notifCtrl = NavbarNotifications.initNavbarNotifications(doc, win);
    const shellCtrl = NavbarShell.initNavbarShell(doc, win);

    return {
        doc, win, fetchLog,
        nav, navInner, mainRegion, mainBtn, homeLink,
        searchContainer, searchForm, searchInput, searchSubmit, searchToggle,
        notifContainer, bellBtn, notifPanel, notifBack, notifMarkAll, notifFilterUnread,
        profileBtn, profileDropdown,
        mobileToggle, mobileDrawer, mobileClose, drawerLink, mobileBackdrop,
        searchCtrl, notifCtrl, shellCtrl
    };
}

function countOpenOverlays(fx) {
    return [
        fx.searchCtrl.isOpen(),
        fx.notifCtrl.getState().isOpen,
        fx.shellCtrl.getState().isProfileOpen,
        fx.shellCtrl.getState().isMobileNavOpen
    ].filter(Boolean).length;
}

describe('UIUX-STAGE04.2A-CORRECTIVE01 Real Multi-Controller Overlay & Keyboard Integration Tests', () => {

    test('1. Closed search is non-focusable (inert + tabindex=-1); open restores focusability & focuses input; Escape closes & returns focus to toggle', () => {
        const fx = createFullNavbarFixture({ innerWidth: 1440 });

        // Closed state on init
        assert.strictEqual(fx.searchCtrl.isOpen(), false);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), true);
        assert.strictEqual(fx.searchForm.getAttribute('aria-hidden'), 'true');
        assert.strictEqual(fx.searchInput.getAttribute('tabindex'), '-1');
        assert.strictEqual(fx.searchSubmit.getAttribute('tabindex'), '-1');
        assert.strictEqual(fx.searchToggle.getAttribute('aria-expanded'), 'false');

        // Open search -> focusable and focused
        fx.searchToggle.click();
        assert.strictEqual(fx.searchCtrl.isOpen(), true);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), false);
        assert.strictEqual(fx.searchForm.getAttribute('aria-hidden'), null);
        assert.strictEqual(fx.searchInput.getAttribute('tabindex'), null);
        assert.strictEqual(fx.searchSubmit.getAttribute('tabindex'), null);
        assert.strictEqual(fx.searchToggle.getAttribute('aria-expanded'), 'true');
        assert.strictEqual(fx.doc.activeElement, fx.searchInput);

        // Breakpoint resize keeps open state consistent
        fx.win.resizeTo(768);
        assert.strictEqual(fx.searchCtrl.isOpen(), true);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), false);

        // Escape closes search & restores focus to toggle
        fx.doc.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
        assert.strictEqual(fx.searchCtrl.isOpen(), false);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), true);
        assert.strictEqual(fx.searchInput.getAttribute('tabindex'), '-1');
        assert.strictEqual(fx.searchToggle.getAttribute('aria-expanded'), 'false');
        assert.strictEqual(fx.doc.activeElement, fx.searchToggle);

        // Breakpoint resize while closed preserves inert
        fx.win.resizeTo(390);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), true);
    });

    test('2. Real production controllers enforce strict mutual exclusivity across all overlay orderings with zero click loops and zero duplicate notification fetches', async () => {
        const fx = createFullNavbarFixture({ innerWidth: 390 });
        await new Promise((r) => setImmediate(r));

        let searchToggleClicks = 0;
        let bellClicks = 0;
        fx.searchToggle.addEventListener('click', () => { searchToggleClicks++; });
        fx.bellBtn.addEventListener('click', () => { bellClicks++; });

        // Order: Search -> Notifications -> Profile -> Mobile Drawer -> Search -> Profile -> Notifications -> Mobile Drawer
        fx.searchToggle.click();
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.searchCtrl.isOpen(), true);

        fx.bellBtn.click();
        await new Promise((r) => setImmediate(r));
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.searchCtrl.isOpen(), false);
        assert.strictEqual(fx.searchForm.hasAttribute('inert'), true);

        fx.profileBtn.click();
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.shellCtrl.getState().isProfileOpen, true);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, false);
        assert.strictEqual(fx.doc.body.classList.contains('notifications-panel-open'), false);

        fx.mobileToggle.click();
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.shellCtrl.getState().isMobileNavOpen, true);
        assert.strictEqual(fx.shellCtrl.getState().isProfileOpen, false);

        // Direct openSearch from drawer open closes drawer cleanly & releases scroll lock + inert
        fx.searchCtrl.openSearch();
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.searchCtrl.isOpen(), true);
        assert.strictEqual(fx.shellCtrl.getState().isMobileNavOpen, false);
        assert.strictEqual(fx.shellCtrl.getState().inertCount, 0);
        assert.strictEqual(fx.doc.body.classList.contains('kl-mobile-nav-open'), false);

        // Profile -> Notifications -> Mobile Drawer
        fx.profileBtn.click();
        assert.strictEqual(countOpenOverlays(fx), 1);
        fx.bellBtn.click();
        await new Promise((r) => setImmediate(r));
        assert.strictEqual(countOpenOverlays(fx), 1);
        fx.shellCtrl.openMobileNav();
        assert.strictEqual(countOpenOverlays(fx), 1);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, false);
        assert.strictEqual(fx.notifCtrl.getState().inertCount, 0);

        // Verify zero synthetic click loops (only our genuine clicks fired!)
        assert.strictEqual(searchToggleClicks, 1, 'Zero synthetic clicks on search toggle');
        assert.strictEqual(bellClicks, 2, 'Zero synthetic clicks on bell button');

        // Verify notification feed fetched strictly ONCE across multiple open/close cycles
        const feedFetches = fx.fetchLog.filter((u) => u.includes('/api/notifications?'));
        assert.strictEqual(feedFetches.length, 1, 'Lazy notification feed must not duplicate fetches');
    });

    test('3. Mobile full-screen notification panel (< 768px) enforces modal focus containment, avoids marking <nav> inert, and cleans up on Escape or desktop resize', async () => {
        const fx = createFullNavbarFixture({ innerWidth: 390 });
        await new Promise((r) => setImmediate(r));

        fx.bellBtn.click();
        await new Promise((r) => setImmediate(r));

        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, true);
        assert.strictEqual(fx.notifPanel.getAttribute('role'), 'dialog');
        assert.strictEqual(fx.notifPanel.getAttribute('aria-modal'), 'true');
        assert.strictEqual(fx.doc.activeElement, fx.notifBack);
        assert.strictEqual(fx.nav.hasAttribute('inert'), false, 'Enclosing <nav> must not be inert');
        assert.strictEqual(fx.notifContainer.hasAttribute('inert'), false);
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), true);

        // Shift+Tab from first control wraps inside panel and skips controls nested inside hidden #notifFeedFooter
        let prevented = false;
        fx.doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: true, preventDefault() { prevented = true; } });
        assert.strictEqual(prevented, true);
        assert.strictEqual(fx.notifPanel.contains(fx.doc.activeElement), true);
        assert.notStrictEqual(fx.doc.activeElement, fx.doc.getElementById('notifLoadMoreBtn'), 'Button inside hidden #notifFeedFooter must not be treated as focusable');

        // Attempted focusin outside panel stays contained and does not close modal
        fx.doc.dispatchEvent({ type: 'focusin', target: fx.mainBtn });
        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.notifPanel.contains(fx.doc.activeElement), true);

        // Desktop resize exits mobile modal mode cleanly without inert or scroll-lock leak
        fx.win.resizeTo(1024);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, false);
        assert.strictEqual(fx.notifCtrl.getState().inertCount, 0);
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), false);
        assert.strictEqual(fx.notifPanel.getAttribute('role'), 'region');
        assert.strictEqual(fx.notifPanel.getAttribute('aria-modal'), null);
        assert.strictEqual(fx.doc.body.classList.contains('notifications-panel-open'), false);
    });

    test('4. Desktop-to-mobile resize closes open desktop notification popover, restores visible bell focus, and handles repeated breakpoint crossings without duplicate fetches', async () => {
        const fx = createFullNavbarFixture({ innerWidth: 1440 });
        await new Promise((r) => setImmediate(r));

        // 1. Open notifications on desktop (1440px)
        fx.bellBtn.click();
        await new Promise((r) => setImmediate(r));
        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, false);
        assert.strictEqual(fx.notifPanel.getAttribute('role'), 'region');

        // 2. Resize Desktop -> Mobile (390px): must close popover & focus visible bell trigger (never un-trapped full-screen region)
        fx.win.resizeTo(390);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, false);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, false);
        assert.strictEqual(fx.notifCtrl.getState().inertCount, 0);
        assert.strictEqual(fx.notifPanel.hasAttribute('hidden'), true);
        assert.strictEqual(fx.bellBtn.getAttribute('aria-expanded'), 'false');
        assert.strictEqual(fx.doc.activeElement, fx.bellBtn);
        assert.strictEqual(fx.doc.body.classList.contains('notifications-panel-open'), false);

        // 3. Re-open on mobile (390px): activates full mobile modal semantics without re-fetching feed
        fx.bellBtn.click();
        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, true);
        assert.strictEqual(fx.notifPanel.getAttribute('role'), 'dialog');
        assert.strictEqual(fx.notifPanel.getAttribute('aria-modal'), 'true');
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), true);

        // 4. Resize Mobile -> Desktop (1440px): cleanly exits modal mode
        fx.win.resizeTo(1440);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, true);
        assert.strictEqual(fx.notifCtrl.getState().isMobileModal, false);
        assert.strictEqual(fx.notifCtrl.getState().inertCount, 0);
        assert.strictEqual(fx.notifPanel.getAttribute('role'), 'region');
        assert.strictEqual(fx.mainRegion.hasAttribute('inert'), false);

        // 5. Resize Desktop -> Mobile (390px) again: closes cleanly & restores bell focus
        fx.win.resizeTo(390);
        assert.strictEqual(fx.notifCtrl.getState().isOpen, false);
        assert.strictEqual(fx.notifPanel.hasAttribute('hidden'), true);
        assert.strictEqual(fx.doc.activeElement, fx.bellBtn);
        assert.strictEqual(fx.notifCtrl.getState().inertCount, 0);

        // Lazy feed fetched strictly once across all repeated transitions
        const feedFetches = fx.fetchLog.filter((u) => u.includes('/api/notifications?'));
        assert.strictEqual(feedFetches.length, 1);
    });
});
