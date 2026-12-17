/**
 * KiemLai Universe — Wiki Public Contributors Modal Interaction (MS-05H9.1 / Stage04.6)
 *
 * Responsibilities:
 * 1. Listen for trigger clicks on elements with [data-wiki-contributors-modal-trigger].
 * 2. Open #wikiContributorsModal with full modal accessibility:
 *    - Visible initial focus, Tab / Shift+Tab containment, focusin guard.
 *    - Scoped background inert preserving pre-existing inert attributes.
 *    - Dedicated body class scroll-lock ownership (has-wiki-contributors-modal-open).
 *    - Mutual exclusion via kl:overlay-open without focus-stealing or stale scroll-lock release.
 * 3. Handle closing via close button, backdrop click, or Escape key with focus restoration.
 */
(function (root, factory) {
    'use strict';
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && typeof module.exports === 'object') {
        module.exports = factory();
    } else {
        const exports = factory();
        root.WikiContributors = exports;
        if (!root.KiemLai) {
            root.KiemLai = {};
        }
        root.KiemLai.WikiContributors = exports;
    }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
    'use strict';

    const OVERLAY_EVENT = 'kl:overlay-open';
    const OVERLAY_SOURCE = 'wiki-contributors-modal';
    const BODY_OPEN_CLASS = 'has-wiki-contributors-modal-open';
    const FOCUSABLE_SELECTOR = [
        'a[href]',
        'button:not([disabled])',
        'input:not([disabled]):not([type="hidden"])',
        'select:not([disabled])',
        'textarea:not([disabled])',
        '[tabindex]:not([tabindex="-1"])'
    ].join(', ');

    let lastActiveElement = null;
    let inertRecords = [];

    function isNonInteractiveTag(el) {
        const tag = el && el.tagName ? String(el.tagName).toUpperCase() : '';
        return tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META';
    }

    function isElementFocusable(el, win) {
        if (!el) {
            return false;
        }
        if (el.disabled || (typeof el.hasAttribute === 'function' && el.hasAttribute('disabled'))) {
            return false;
        }
        const tag = el.tagName ? String(el.tagName).toUpperCase() : '';
        if (tag === 'INPUT' && typeof el.getAttribute === 'function' &&
            String(el.getAttribute('type') || '').toLowerCase() === 'hidden') {
            return false;
        }
        if (typeof el.getAttribute === 'function') {
            const tabIdx = el.getAttribute('tabindex');
            if (tabIdx !== null && parseInt(tabIdx, 10) < 0) {
                return false;
            }
        }
        const targetWin = win || (typeof window !== 'undefined' ? window : null);
        let cur = el;
        while (cur) {
            if (cur.hidden || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('hidden'))) {
                return false;
            }
            if (cur.inert || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('inert'))) {
                return false;
            }
            if (typeof cur.getAttribute === 'function' && cur.getAttribute('aria-hidden') === 'true') {
                return false;
            }
            if (cur !== el && cur.tagName && String(cur.tagName).toUpperCase() === 'FIELDSET' &&
                (cur.disabled || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('disabled')))) {
                return false;
            }
            if (targetWin && typeof targetWin.getComputedStyle === 'function') {
                try {
                    const style = targetWin.getComputedStyle(cur);
                    if (style && (style.display === 'none' || style.visibility === 'hidden')) {
                        return false;
                    }
                } catch (_) {
                    // Ignore non-browser DOM mocks
                }
            }
            cur = cur.parentElement || cur.parentNode || null;
            if (cur && cur.nodeType === 9) {
                break;
            }
        }
        return true;
    }

    function getFocusableElements(container, win) {
        if (!container || typeof container.querySelectorAll !== 'function') {
            return [];
        }
        return Array.from(container.querySelectorAll(FOCUSABLE_SELECTOR)).filter(function (el) {
            return isElementFocusable(el, win);
        });
    }

    function releaseBackgroundInert() {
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

    function applyBackgroundInert(modal) {
        releaseBackgroundInert();
        if (!modal || typeof document === 'undefined' || !document.body) {
            return;
        }
        const targets = [];
        let current = modal;
        while (current && current !== document.body) {
            const parent = current.parentElement || current.parentNode;
            if (!parent || !parent.children) {
                break;
            }
            Array.from(parent.children).forEach(function (sibling) {
                if (!sibling || sibling === current || isNonInteractiveTag(sibling)) {
                    return;
                }
                if (typeof sibling.contains === 'function' && sibling.contains(modal)) {
                    return;
                }
                targets.push(sibling);
            });
            current = parent;
        }
        targets.forEach(function (el) {
            const hadAttr = typeof el.hasAttribute === 'function' && el.hasAttribute('inert');
            const prevProp = Boolean(el.inert);
            inertRecords.push({ el: el, hadAttr: hadAttr, prevProp: prevProp });
            el.inert = true;
            if (typeof el.setAttribute === 'function') {
                el.setAttribute('inert', '');
            }
        });
    }

    function dispatchOverlayOpen() {
        if (typeof document === 'undefined' || typeof document.dispatchEvent !== 'function') {
            return;
        }
        const detail = { source: OVERLAY_SOURCE };
        try {
            if (typeof CustomEvent === 'function') {
                document.dispatchEvent(new CustomEvent(OVERLAY_EVENT, { detail: detail }));
            } else {
                document.dispatchEvent({ type: OVERLAY_EVENT, detail: detail });
            }
        } catch (_) {
            document.dispatchEvent({ type: OVERLAY_EVENT, detail: detail });
        }
    }

    function init() {
        const modal = document.getElementById('wikiContributorsModal');
        if (!modal) {
            return;
        }

        const triggers = document.querySelectorAll('[data-wiki-contributors-modal-trigger]');
        const closeButtons = modal.querySelectorAll('[data-wiki-contributors-modal-close]');

        function isModalOpen() {
            return !modal.hasAttribute('hidden');
        }

        function focusFirstInModal() {
            const closeBtn = modal.querySelector('.wiki-contributors-modal-close-btn');
            const focusables = getFocusableElements(modal);
            const target = (closeBtn && isElementFocusable(closeBtn)) ? closeBtn : focusables[0];
            if (target && typeof target.focus === 'function') {
                target.focus();
            }
        }

        function openModal(triggerEl) {
            dispatchOverlayOpen();
            lastActiveElement = triggerEl || document.activeElement;
            modal.removeAttribute('hidden');
            if (document.body && document.body.classList) {
                document.body.classList.add(BODY_OPEN_CLASS);
            }
            applyBackgroundInert(modal);
            focusFirstInModal();
        }

        function closeModal(restoreFocus) {
            const shouldRestore = restoreFocus !== false;
            if (!isModalOpen()) {
                releaseBackgroundInert();
                return;
            }
            releaseBackgroundInert();
            modal.setAttribute('hidden', '');
            if (document.body && document.body.classList) {
                document.body.classList.remove(BODY_OPEN_CLASS);
            }

            if (shouldRestore && lastActiveElement &&
                isElementFocusable(lastActiveElement) &&
                typeof lastActiveElement.focus === 'function') {
                if (typeof document.contains !== 'function' || document.contains(lastActiveElement)) {
                    lastActiveElement.focus();
                }
            }
            lastActiveElement = null;
        }

        triggers.forEach(function (trigger) {
            trigger.addEventListener('click', function (e) {
                e.preventDefault();
                openModal(trigger);
            });
        });

        closeButtons.forEach(function (btn) {
            btn.addEventListener('click', function (e) {
                e.preventDefault();
                closeModal(true);
            });
        });

        document.addEventListener(OVERLAY_EVENT, function (e) {
            if (!e || !e.detail || e.detail.source !== OVERLAY_SOURCE) {
                if (isModalOpen()) {
                    closeModal(false);
                }
            }
        });

        document.addEventListener('focusin', function (e) {
            if (isModalOpen() && e && e.target && typeof modal.contains === 'function' && !modal.contains(e.target)) {
                focusFirstInModal();
            }
        });

        document.addEventListener('keydown', function (e) {
            if (!isModalOpen()) {
                return;
            }
            if (e.key === 'Escape') {
                e.preventDefault();
                closeModal(true);
                return;
            }
            if (e.key === 'Tab') {
                const focusables = getFocusableElements(modal);
                if (focusables.length === 0) {
                    e.preventDefault();
                    return;
                }
                const first = focusables[0];
                const last = focusables[focusables.length - 1];
                const active = document.activeElement;
                const inside = active && typeof modal.contains === 'function' && modal.contains(active);
                if (e.shiftKey) {
                    if (!inside || active === first) {
                        e.preventDefault();
                        last.focus();
                    }
                } else if (!inside || active === last) {
                    e.preventDefault();
                    first.focus();
                }
            }
        });
    }

    if (typeof document !== 'undefined') {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', init);
        } else {
            init();
        }
    }

    return {
        init: init,
        isElementFocusable: isElementFocusable,
        getFocusableElements: getFocusableElements,
        getInertCount: function () { return inertRecords.length; }
    };
});
