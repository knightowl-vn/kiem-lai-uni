/**
 * KiemLai Universe — Global Navbar Quick Search Controller
 *
 * Guarantees:
 * - Closed search controls (#navbarWikiKeyword, submit button) are non-focusable
 *   via `inert`, `aria-hidden`, and tabindex management.
 * - Opening search restores focusability, sets aria-expanded="true", and moves focus
 *   into #navbarWikiKeyword safely without race conditions on rapid dismissal.
 * - Escape closes search and restores focus to #navbarWikiSearchToggle.
 * - Coordinates mutual exclusivity with sibling navbar overlays via `kl:overlay-open`
 *   without synthetic click loops or competing search controllers.
 */
(function (root, factory) {
    'use strict';
    if (typeof module === 'object' && typeof module.exports === 'object') {
        module.exports = factory();
    } else {
        const exports = factory();
        root.NavbarSearch = exports;
        if (!root.KiemLai) {
            root.KiemLai = {};
        }
        root.KiemLai.NavbarSearch = exports;
    }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
    'use strict';

    const OVERLAY_EVENT = 'kl:overlay-open';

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

    function initNavbarSearch(doc, win) {
        const d = doc || (typeof document !== 'undefined' ? document : null);
        const w = win || (typeof window !== 'undefined' ? window : null);
        if (!d) {
            return null;
        }

        if (d.__klNavbarSearchController) {
            return d.__klNavbarSearchController;
        }

        const searchContainer = d.getElementById('navbarWikiSearch');
        const toggleButton = d.getElementById('navbarWikiSearchToggle');
        const searchForm = d.getElementById('navbarWikiSearchForm');
        const searchInput = d.getElementById('navbarWikiKeyword');

        if (!searchContainer || !toggleButton || !searchForm || !searchInput) {
            return null;
        }

        const submitButton = typeof searchForm.querySelector === 'function'
            ? searchForm.querySelector('.navbar-wiki-search-submit')
            : null;

        let focusTimer = null;

        function clearFocusTimer() {
            if (focusTimer !== null && w && typeof w.clearTimeout === 'function') {
                w.clearTimeout(focusTimer);
            }
            focusTimer = null;
        }

        function syncClosedAccessibility(isClosed) {
            if (isClosed) {
                searchForm.inert = true;
                searchForm.setAttribute('inert', '');
                searchForm.setAttribute('aria-hidden', 'true');
                searchInput.setAttribute('tabindex', '-1');
                if (submitButton) {
                    submitButton.setAttribute('tabindex', '-1');
                }
            } else {
                searchForm.inert = false;
                searchForm.removeAttribute('inert');
                searchForm.removeAttribute('aria-hidden');
                searchInput.removeAttribute('tabindex');
                if (submitButton) {
                    submitButton.removeAttribute('tabindex');
                }
            }
        }

        function isOpen() {
            return !!(searchContainer.classList && searchContainer.classList.contains('is-open'));
        }

        function focusInput() {
            if (!isOpen()) {
                return;
            }
            if (typeof searchInput.focus === 'function') {
                searchInput.focus();
            }
            if (typeof searchInput.select === 'function') {
                searchInput.select();
            }
        }

        function openSearch() {
            if (isOpen()) {
                focusInput();
                return;
            }

            dispatchOverlayOpen(d, w, 'search');
            if (d.__klNavbarShellController) {
                if (typeof d.__klNavbarShellController.closeProfileMenus === 'function') {
                    d.__klNavbarShellController.closeProfileMenus(false);
                }
                if (typeof d.__klNavbarShellController.closeMobileNav === 'function') {
                    d.__klNavbarShellController.closeMobileNav(false);
                }
            }
            if (d.__klNavbarNotificationsController && typeof d.__klNavbarNotificationsController.closePanel === 'function') {
                d.__klNavbarNotificationsController.closePanel();
            }

            searchContainer.classList.add('is-open');
            syncClosedAccessibility(false);
            toggleButton.setAttribute('aria-expanded', 'true');
            toggleButton.setAttribute('aria-label', 'Đóng tìm kiếm');

            clearFocusTimer();
            focusInput();

            if (w && typeof w.setTimeout === 'function') {
                focusTimer = w.setTimeout(function () {
                    focusTimer = null;
                    if (isOpen() && d.activeElement !== searchInput) {
                        focusInput();
                    }
                }, 60);
            }
        }

        function closeSearch(restoreFocus) {
            clearFocusTimer();
            const wasOpen = isOpen();
            searchContainer.classList.remove('is-open');
            syncClosedAccessibility(true);
            toggleButton.setAttribute('aria-expanded', 'false');
            toggleButton.setAttribute('aria-label', 'Mở tìm kiếm');

            if (wasOpen && restoreFocus && typeof toggleButton.focus === 'function') {
                toggleButton.focus();
            }
        }

        // Enforce non-focusable closed state immediately on initialization
        syncClosedAccessibility(!isOpen());

        toggleButton.addEventListener('click', function (e) {
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            if (isOpen()) {
                closeSearch(false);
            } else {
                openSearch();
            }
        });

        d.addEventListener('keydown', function (event) {
            if (event && event.key === 'Escape' && isOpen()) {
                if (typeof event.preventDefault === 'function') {
                    event.preventDefault();
                }
                closeSearch(true);
            }
        });

        d.addEventListener('click', function (event) {
            if (isOpen() && event && !searchContainer.contains(event.target)) {
                closeSearch(false);
            }
        });

        d.addEventListener(OVERLAY_EVENT, function (event) {
            const source = event && event.detail ? event.detail.source : null;
            if (source && source !== 'search' && isOpen()) {
                closeSearch(false);
            }
        });

        if (w && typeof w.addEventListener === 'function') {
            w.addEventListener('resize', function () {
                syncClosedAccessibility(!isOpen());
            });
        }

        searchForm.addEventListener('submit', function () {
            if (typeof searchInput.value === 'string') {
                searchInput.value = searchInput.value.trim();
            }
        });

        const controller = {
            openSearch,
            closeSearch,
            isOpen,
            getState: function () {
                return {
                    isOpen: isOpen(),
                    formInert: Boolean(searchForm.inert) || searchForm.hasAttribute('inert')
                };
            }
        };

        d.__klNavbarSearchController = controller;
        return controller;
    }

    if (typeof window !== 'undefined' && typeof document !== 'undefined') {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', function () {
                initNavbarSearch(document, window);
            });
        } else {
            initNavbarSearch(document, window);
        }
    }

    return {
        OVERLAY_EVENT,
        initNavbarSearch
    };
});
