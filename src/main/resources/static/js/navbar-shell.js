/**
 * KiemLai Universe — Global Navbar Shell Interactive Controller (Stage04.2A)
 *
 * Responsibilities:
 * - Accessible click & keyboard disclosure for Guest and Authenticated account menus
 *   (aria-expanded, Escape dismissal & focus restoration).
 * - Accessible modal Mobile Navigation Drawer (#klMobileNavDrawer) with:
 *   - Tab / Shift+Tab focus containment and focusin guard.
 *   - Scoped temporary `inert` on background page regions and `.kl-navbar-inner`
 *     (never marking the enclosing `<nav>` inert).
 *   - Escape & backdrop dismissal with visible focus restoration.
 *   - Desktop resize (>= 768px) cleanup removing inert/scroll-lock and moving
 *     focus to a visible desktop target rather than the hidden mobile toggle.
 * - Mutual exclusivity across shell overlays (Profile Dropdown, Mobile Nav Drawer,
 *   Wiki Search, and Notification Panel) via `kl:overlay-open` without synthetic
 *   click loops or duplicate notification fetching.
 */
(function (root, factory) {
    'use strict';
    if (typeof module === 'object' && typeof module.exports === 'object') {
        module.exports = factory();
    } else {
        const exports = factory();
        root.NavbarShell = exports;
        if (!root.KiemLai) {
            root.KiemLai = {};
        }
        root.KiemLai.NavbarShell = exports;
    }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
    'use strict';

    const DESKTOP_BREAKPOINT = 768;
    const OVERLAY_EVENT = 'kl:overlay-open';
    const FOCUSABLE_SELECTOR = [
        'a[href]',
        'button:not([disabled])',
        'input:not([disabled]):not([type="hidden"])',
        'select:not([disabled])',
        'textarea:not([disabled])',
        '[tabindex]:not([tabindex="-1"])'
    ].join(', ');

    function dispatchOverlayOpen(doc, win, source) {
        if (!doc || typeof doc.dispatchEvent !== 'function') {
            return;
        }
        try {
            const EventCtor = (win && typeof win.CustomEvent === 'function')
                ? win.CustomEvent
                : (typeof CustomEvent === 'function' ? CustomEvent : null);
            if (EventCtor) {
                doc.dispatchEvent(new EventCtor(OVERLAY_EVENT, { detail: { source } }));
            } else {
                doc.dispatchEvent({ type: OVERLAY_EVENT, detail: { source } });
            }
        } catch (_err) {
            doc.dispatchEvent({ type: OVERLAY_EVENT, detail: { source } });
        }
    }

    function isElementVisible(el, win) {
        if (!el) {
            return false;
        }
        let cur = el;
        while (cur) {
            if (cur.hidden || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('hidden'))) {
                return false;
            }
            if (cur.inert || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('inert'))) {
                return false;
            }
            if (win && typeof win.getComputedStyle === 'function') {
                try {
                    const style = win.getComputedStyle(cur);
                    if (style && (style.display === 'none' || style.visibility === 'hidden')) {
                        return false;
                    }
                } catch (_err) {
                    // Fallback for non-browser mocks
                }
            }
            cur = cur.parentElement;
        }
        return true;
    }

    function getFocusableElements(container, win) {
        if (!container || typeof container.querySelectorAll !== 'function') {
            return [];
        }
        const candidates = Array.from(container.querySelectorAll(FOCUSABLE_SELECTOR));
        return candidates.filter(function (el) {
            if (el.disabled) {
                return false;
            }
            const tabIdx = typeof el.getAttribute === 'function' ? el.getAttribute('tabindex') : null;
            if (tabIdx === '-1') {
                return false;
            }
            return isElementVisible(el, win);
        });
    }

    function closeWikiSearchIfOpen(doc) {
        if (doc.__klNavbarSearchController && typeof doc.__klNavbarSearchController.closeSearch === 'function') {
            doc.__klNavbarSearchController.closeSearch(false);
            return;
        }
        const searchContainer = doc.getElementById('navbarWikiSearch');
        const toggleBtn = doc.getElementById('navbarWikiSearchToggle');
        const searchForm = doc.getElementById('navbarWikiSearchForm');
        if (searchContainer && searchContainer.classList && searchContainer.classList.contains('is-open')) {
            searchContainer.classList.remove('is-open');
            if (searchForm) {
                searchForm.inert = true;
                searchForm.setAttribute('inert', '');
                searchForm.setAttribute('aria-hidden', 'true');
            }
            if (toggleBtn) {
                toggleBtn.setAttribute('aria-expanded', 'false');
                toggleBtn.setAttribute('aria-label', 'Mở tìm kiếm');
            }
        }
    }

    function closeNotificationsIfOpen(doc) {
        if (doc.__klNavbarNotificationsController && typeof doc.__klNavbarNotificationsController.closePanel === 'function') {
            doc.__klNavbarNotificationsController.closePanel();
            return;
        }
        const notifPanel = doc.getElementById('navbarNotificationsPanel');
        const bellBtn = doc.getElementById('navbarBellButton');
        if (notifPanel && !notifPanel.hasAttribute('hidden')) {
            notifPanel.setAttribute('hidden', '');
            if (bellBtn) {
                bellBtn.setAttribute('aria-expanded', 'false');
            }
            if (doc.body && doc.body.classList) {
                doc.body.classList.remove('notifications-panel-open');
            }
        }
    }

    function initNavbarShell(doc, win) {
        const d = doc || (typeof document !== 'undefined' ? document : null);
        const w = win || (typeof window !== 'undefined' ? window : null);
        if (!d) {
            return null;
        }

        if (d.__klNavbarShellController) {
            return d.__klNavbarShellController;
        }

        const profileMenus = Array.from(d.querySelectorAll('.profile-menu'));
        const mobileToggle = d.getElementById('klMobileNavToggle');
        const mobileDrawer = d.getElementById('klMobileNavDrawer');
        const mobileBackdrop = d.getElementById('klMobileNavBackdrop');
        const mobileClose = d.getElementById('klMobileNavClose');

        let openProfileMenu = null;
        let isMobileNavOpen = false;
        let inertRecords = [];

        function getProfileParts(menu) {
            if (!menu) return { button: null, dropdown: null };
            return {
                button: menu.querySelector('.profile-avatar-button'),
                dropdown: menu.querySelector('.profile-dropdown')
            };
        }

        function findEnclosingNavbar() {
            if (mobileDrawer && typeof mobileDrawer.closest === 'function') {
                const nav = mobileDrawer.closest('nav');
                if (nav) {
                    return nav;
                }
            }
            if (typeof d.querySelector === 'function') {
                return d.querySelector('.kl-navbar') || d.querySelector('nav');
            }
            return null;
        }

        function isNonInteractiveTag(el) {
            const tag = el && el.tagName ? String(el.tagName).toUpperCase() : '';
            return tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META';
        }

        function applyDrawerBackgroundInert() {
            releaseDrawerBackgroundInert();
            if (!mobileDrawer) {
                return;
            }

            const targets = [];
            const navEl = findEnclosingNavbar();

            // 1. Sibling regions under <body> outside the enclosing <nav> (NEVER mark <nav> inert!)
            if (d.body && d.body.children) {
                Array.from(d.body.children).forEach(function (child) {
                    if (!child || child === navEl || child === mobileDrawer || child === mobileBackdrop) {
                        return;
                    }
                    if (typeof child.contains === 'function' && child.contains(mobileDrawer)) {
                        return;
                    }
                    if (!isNonInteractiveTag(child)) {
                        targets.push(child);
                    }
                });
            }

            // 2. Sibling regions inside <nav> (such as .kl-navbar-inner) excluding the drawer & backdrop
            if (navEl && navEl.children) {
                Array.from(navEl.children).forEach(function (child) {
                    if (!child || child === mobileDrawer || child === mobileBackdrop) {
                        return;
                    }
                    if (typeof child.contains === 'function' && child.contains(mobileDrawer)) {
                        return;
                    }
                    if (!isNonInteractiveTag(child)) {
                        targets.push(child);
                    }
                });
            }

            targets.forEach(function (el) {
                const hadAttr = typeof el.hasAttribute === 'function' && el.hasAttribute('inert');
                const prevProp = Boolean(el.inert);
                inertRecords.push({ el, hadAttr, prevProp });
                el.inert = true;
                if (typeof el.setAttribute === 'function') {
                    el.setAttribute('inert', '');
                }
            });
        }

        function releaseDrawerBackgroundInert() {
            if (inertRecords.length === 0) {
                return;
            }
            inertRecords.forEach(function (rec) {
                rec.el.inert = rec.prevProp;
                if (!rec.hadAttr && typeof rec.el.removeAttribute === 'function') {
                    rec.el.removeAttribute('inert');
                }
            });
            inertRecords = [];
        }

        function findVisibleDesktopFocusFallback() {
            const selectors = [
                '.kl-nav-links a.active',
                '.kl-nav-links a[aria-current="page"]',
                '.kl-nav-links a',
                '.kl-brand'
            ];
            if (typeof d.querySelector !== 'function') {
                return null;
            }
            for (let i = 0; i < selectors.length; i++) {
                const candidate = d.querySelector(selectors[i]);
                if (candidate && isElementVisible(candidate, w) && typeof candidate.focus === 'function') {
                    return candidate;
                }
            }
            return null;
        }

        function focusFirstInDrawer() {
            if (!mobileDrawer) {
                return;
            }
            const focusables = getFocusableElements(mobileDrawer, w);
            const target = (mobileClose && isElementVisible(mobileClose, w))
                ? mobileClose
                : (focusables[0] || (typeof mobileDrawer.querySelector === 'function' ? mobileDrawer.querySelector('a, button') : null));
            if (target && typeof target.focus === 'function') {
                target.focus();
            }
        }

        function closeProfileMenus(restoreFocus) {
            if (!openProfileMenu) {
                return;
            }
            const { button, dropdown } = getProfileParts(openProfileMenu);
            openProfileMenu.classList.remove('is-open');
            if (dropdown) {
                dropdown.setAttribute('hidden', '');
            }
            if (button) {
                button.setAttribute('aria-expanded', 'false');
                if (restoreFocus && isElementVisible(button, w) && typeof button.focus === 'function') {
                    button.focus();
                }
            }
            openProfileMenu = null;
        }

        function openProfile(menu) {
            if (!menu) return;
            if (openProfileMenu && openProfileMenu !== menu) {
                closeProfileMenus(false);
            }
            closeMobileNav(false);
            dispatchOverlayOpen(d, w, 'profile');
            closeWikiSearchIfOpen(d);
            closeNotificationsIfOpen(d);

            const { button, dropdown } = getProfileParts(menu);
            menu.classList.add('is-open');
            if (dropdown) {
                dropdown.removeAttribute('hidden');
            }
            if (button) {
                button.setAttribute('aria-expanded', 'true');
            }
            openProfileMenu = menu;
        }

        function focusWithoutScroll(el) {
            if (!el || typeof el.focus !== 'function') {
                return;
            }
            try {
                el.focus({ preventScroll: true });
            } catch (_err) {
                el.focus();
            }
        }

        function closeMobileNav(restoreFocus) {
            if (!isMobileNavOpen) {
                return;
            }
            isMobileNavOpen = false;
            releaseDrawerBackgroundInert();

            if (mobileDrawer) {
                mobileDrawer.setAttribute('hidden', '');
            }
            if (mobileBackdrop) {
                mobileBackdrop.setAttribute('hidden', '');
            }
            if (mobileToggle) {
                mobileToggle.setAttribute('aria-expanded', 'false');
                mobileToggle.setAttribute('aria-label', 'Mở menu điều hướng');
            }
            if (d.body && d.body.classList) {
                d.body.classList.remove('kl-mobile-nav-open');
            }

            if (restoreFocus) {
                const isDesktopViewport = w && typeof w.innerWidth === 'number' && w.innerWidth >= DESKTOP_BREAKPOINT;
                if (!isDesktopViewport && mobileToggle && isElementVisible(mobileToggle, w) && typeof mobileToggle.focus === 'function') {
                    focusWithoutScroll(mobileToggle);
                } else {
                    const fallback = findVisibleDesktopFocusFallback();
                    if (fallback) {
                        focusWithoutScroll(fallback);
                    }
                }
            }
        }

        function openMobileNav() {
            if (!mobileDrawer || isMobileNavOpen) {
                return;
            }
            closeProfileMenus(false);
            dispatchOverlayOpen(d, w, 'mobile-nav');
            closeWikiSearchIfOpen(d);
            closeNotificationsIfOpen(d);

            isMobileNavOpen = true;
            mobileDrawer.removeAttribute('hidden');
            if (mobileBackdrop) {
                mobileBackdrop.removeAttribute('hidden');
            }
            if (mobileToggle) {
                mobileToggle.setAttribute('aria-expanded', 'true');
                mobileToggle.setAttribute('aria-label', 'Đóng menu điều hướng');
            }
            if (d.body && d.body.classList) {
                d.body.classList.add('kl-mobile-nav-open');
            }

            applyDrawerBackgroundInert();
            focusFirstInDrawer();
        }

        // Bind profile menu buttons (accessible click + keyboard toggle)
        profileMenus.forEach(function (menu) {
            const { button, dropdown } = getProfileParts(menu);
            if (!button || !dropdown) {
                return;
            }
            button.addEventListener('click', function (e) {
                e.stopPropagation();
                if (openProfileMenu === menu) {
                    closeProfileMenus(false);
                } else {
                    openProfile(menu);
                }
            });
        });

        // Bind mobile navigation drawer controls
        if (mobileToggle && mobileDrawer) {
            mobileToggle.addEventListener('click', function (e) {
                e.stopPropagation();
                if (isMobileNavOpen) {
                    closeMobileNav(false);
                } else {
                    openMobileNav();
                }
            });
        }

        if (mobileClose) {
            mobileClose.addEventListener('click', function (e) {
                e.stopPropagation();
                closeMobileNav(true);
            });
        }

        if (mobileBackdrop) {
            mobileBackdrop.addEventListener('click', function () {
                closeMobileNav(true);
            });
        }

        // Keyboard handling: Escape dismissal + Tab / Shift+Tab modal focus containment inside mobile drawer
        d.addEventListener('keydown', function (e) {
            if (!e) {
                return;
            }
            if (e.key === 'Tab' && isMobileNavOpen && mobileDrawer) {
                const focusables = getFocusableElements(mobileDrawer, w);
                if (focusables.length === 0) {
                    if (typeof e.preventDefault === 'function') {
                        e.preventDefault();
                    }
                    return;
                }
                const first = focusables[0];
                const last = focusables[focusables.length - 1];
                const active = d.activeElement;
                const insideDrawer = active && mobileDrawer.contains(active);

                if (e.shiftKey) {
                    if (!insideDrawer || active === first) {
                        if (typeof e.preventDefault === 'function') {
                            e.preventDefault();
                        }
                        if (typeof last.focus === 'function') {
                            last.focus();
                        }
                    }
                } else {
                    if (!insideDrawer || active === last) {
                        if (typeof e.preventDefault === 'function') {
                            e.preventDefault();
                        }
                        if (typeof first.focus === 'function') {
                            first.focus();
                        }
                    }
                }
                return;
            }

            if (e.key !== 'Escape') {
                return;
            }
            if (isMobileNavOpen) {
                closeMobileNav(true);
                return;
            }
            if (openProfileMenu) {
                closeProfileMenus(true);
            }
        });

        // Focusin guard prevents programmatic or sequential focus from escaping open mobile drawer
        d.addEventListener('focusin', function (e) {
            if (isMobileNavOpen && mobileDrawer && e && e.target && !mobileDrawer.contains(e.target)) {
                focusFirstInDrawer();
            }
        });

        // Mutual exclusivity listener for sibling controllers
        d.addEventListener(OVERLAY_EVENT, function (e) {
            const source = e && e.detail ? e.detail.source : null;
            if (!source) {
                return;
            }
            if (source !== 'profile' && openProfileMenu) {
                closeProfileMenus(false);
            }
            if (source !== 'mobile-nav' && isMobileNavOpen) {
                closeMobileNav(false);
            }
        });

        // Outside click closes open profile menu / drawer
        d.addEventListener('click', function (e) {
            const target = e.target;
            if (openProfileMenu && !openProfileMenu.contains(target)) {
                closeProfileMenus(false);
            }
            if (isMobileNavOpen && mobileDrawer && !mobileDrawer.contains(target) && (!mobileToggle || !mobileToggle.contains(target))) {
                closeMobileNav(false);
            }
        });

        // Automatically close mobile drawer when resizing to desktop viewport with visible focus fallback
        if (w && typeof w.addEventListener === 'function') {
            w.addEventListener('resize', function () {
                if (isMobileNavOpen && w.innerWidth >= DESKTOP_BREAKPOINT) {
                    const hadFocusInsideDrawer = Boolean(
                        d.activeElement && mobileDrawer && mobileDrawer.contains(d.activeElement)
                    );
                    closeMobileNav(hadFocusInsideDrawer);
                }
            });
        }

        const controller = {
            openProfile,
            closeProfileMenus,
            openMobileNav,
            closeMobileNav,
            getState: function () {
                return {
                    isProfileOpen: openProfileMenu !== null,
                    isMobileNavOpen: isMobileNavOpen,
                    inertCount: inertRecords.length
                };
            }
        };

        d.__klNavbarShellController = controller;
        return controller;
    }

    if (typeof window !== 'undefined' && typeof document !== 'undefined') {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', function () {
                initNavbarShell(document, window);
            });
        } else {
            initNavbarShell(document, window);
        }
    }

    return {
        DESKTOP_BREAKPOINT,
        OVERLAY_EVENT,
        initNavbarShell
    };
});
