/**
 * Public Novel Reader: Chapter Table of Contents (TOC) Drawer.
 *
 * Controls: .js-novel-toc-trigger, [aria-controls="novelTocDrawer"]
 * Drawer:   #novelTocDrawer
 * Backdrop: #novelTocBackdrop
 * Close:    #novelTocCloseBtn
 *
 * Responsibilities:
 * - Open, close, and toggle drawer state with modal dialog semantics.
 * - Backdrop click & Escape key closing with visible focus restoration.
 * - Synchronize aria-expanded and body scroll lock ('has-toc-open').
 * - Scope temporary `inert` to sibling background regions and guard `focusin`
 *   to prevent background focus leakage while open.
 * - Filter focusable elements across hidden/inert/aria-hidden/disabled ancestors.
 * - Coordinate mutual exclusivity with Navbar & Reader overlays via `kl:overlay-open`.
 */
(() => {
    "use strict";

    const DRAWER_ID = "novelTocDrawer";
    const BACKDROP_ID = "novelTocBackdrop";
    const CLOSE_BTN_ID = "novelTocCloseBtn";
    const TRIGGER_SELECTOR = '.js-novel-toc-trigger, [aria-controls="novelTocDrawer"]';
    const ACTIVE_ITEM_SELECTOR = ".novel-toc-item.is-active, [aria-current='page']";
    const OVERLAY_EVENT = "kl:overlay-open";

    const FOCUSABLE_SELECTOR = [
        "a[href]",
        "button:not([disabled])",
        'input:not([disabled]):not([type="hidden"])',
        "select:not([disabled])",
        "textarea:not([disabled])",
        '[tabindex]:not([tabindex="-1"])'
    ].join(", ");

    let lastActiveTrigger = null;
    let inertRecords = [];
    let closeHideTimer = null;

    function isNonInteractiveTag(el) {
        const tag = el && el.tagName ? String(el.tagName).toUpperCase() : "";
        return tag === "SCRIPT" || tag === "STYLE" || tag === "LINK" || tag === "META";
    }

    function isElementFocusable(el, win) {
        if (!el) {
            return false;
        }
        if (el.disabled || (typeof el.hasAttribute === "function" && el.hasAttribute("disabled"))) {
            return false;
        }
        const tag = el.tagName ? String(el.tagName).toUpperCase() : "";
        if (tag === "INPUT" && typeof el.getAttribute === "function" &&
            String(el.getAttribute("type") || "").toLowerCase() === "hidden") {
            return false;
        }
        if (typeof el.getAttribute === "function" && el.getAttribute("tabindex") === "-1") {
            return false;
        }

        const targetWin = win || (typeof window !== "undefined" ? window : null);
        let cur = el;
        while (cur) {
            if (cur.hidden || (typeof cur.hasAttribute === "function" && cur.hasAttribute("hidden"))) {
                return false;
            }
            if (cur.inert || (typeof cur.hasAttribute === "function" && cur.hasAttribute("inert"))) {
                return false;
            }
            if (typeof cur.getAttribute === "function" && cur.getAttribute("aria-hidden") === "true") {
                return false;
            }
            if (cur !== el && cur.tagName && String(cur.tagName).toUpperCase() === "FIELDSET" &&
                (cur.disabled || (typeof cur.hasAttribute === "function" && cur.hasAttribute("disabled")))) {
                return false;
            }
            if (targetWin && typeof targetWin.getComputedStyle === "function") {
                try {
                    const style = targetWin.getComputedStyle(cur);
                    if (style && (style.display === "none" || style.visibility === "hidden")) {
                        return false;
                    }
                } catch (_) {
                    // Fallback for non-browser DOM mocks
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
        if (!container || typeof container.querySelectorAll !== "function") {
            return [];
        }
        return Array.from(container.querySelectorAll(FOCUSABLE_SELECTOR)).filter(
            (el) => isElementFocusable(el, win)
        );
    }

    /**
     * Retrieves the DOM elements for TOC drawer.
     */
    function getElements() {
        return {
            drawer: document.getElementById(DRAWER_ID),
            backdrop: document.getElementById(BACKDROP_ID),
            closeBtn: document.getElementById(CLOSE_BTN_ID),
            triggers: document.querySelectorAll(TRIGGER_SELECTOR)
        };
    }

    function releaseDrawerBackgroundInert() {
        if (inertRecords.length === 0) {
            return;
        }
        inertRecords.forEach((rec) => {
            rec.el.inert = rec.prevProp;
            if (!rec.hadAttr && typeof rec.el.removeAttribute === "function") {
                rec.el.removeAttribute("inert");
            }
        });
        inertRecords = [];
    }

    function applyDrawerBackgroundInert(drawer, backdrop) {
        releaseDrawerBackgroundInert();
        if (!drawer || !document.body || !document.body.children) {
            return;
        }

        const targets = [];
        Array.from(document.body.children).forEach((child) => {
            if (!child || child === drawer || child === backdrop || isNonInteractiveTag(child)) {
                return;
            }
            if (typeof child.contains === "function" && child.contains(drawer)) {
                return;
            }
            targets.push(child);
        });

        targets.forEach((el) => {
            const hadAttr = typeof el.hasAttribute === "function" && el.hasAttribute("inert");
            const prevProp = Boolean(el.inert);
            inertRecords.push({ el, hadAttr, prevProp });
            el.inert = true;
            if (typeof el.setAttribute === "function") {
                el.setAttribute("inert", "");
            }
        });
    }

    function focusFirstInDrawer(drawer, closeBtn) {
        if (!drawer) {
            return;
        }
        const focusables = getFocusableElements(drawer);
        const target = (closeBtn && isElementFocusable(closeBtn))
            ? closeBtn
            : focusables[0];
        if (target && typeof target.focus === "function") {
            target.focus();
        }
    }

    function dispatchOverlayOpen() {
        if (typeof document.dispatchEvent !== "function") {
            return;
        }
        const detail = { source: "novel-toc" };
        try {
            if (typeof CustomEvent === "function") {
                document.dispatchEvent(new CustomEvent(OVERLAY_EVENT, { detail }));
            } else {
                document.dispatchEvent({ type: OVERLAY_EVENT, detail });
            }
        } catch (_) {
            document.dispatchEvent({ type: OVERLAY_EVENT, detail });
        }
    }

    /**
     * Opens the Table of Contents drawer.
     *
     * @param {HTMLElement} [trigger]
     */
    function openDrawer(trigger) {
        const { drawer, backdrop, closeBtn, triggers } = getElements();
        if (!drawer || !backdrop) {
            return;
        }

        if (closeHideTimer !== null) {
            clearTimeout(closeHideTimer);
            closeHideTimer = null;
        }

        dispatchOverlayOpen();

        lastActiveTrigger = trigger || null;

        drawer.hidden = false;
        backdrop.hidden = false;

        /* Force reflow for CSS transition */
        void drawer.offsetHeight;

        drawer.classList.add("is-open");
        backdrop.classList.add("is-open");
        document.body.classList.add("has-toc-open");

        triggers.forEach((btn) => {
            btn.setAttribute("aria-expanded", "true");
        });

        applyDrawerBackgroundInert(drawer, backdrop);

        /* Auto-scroll active item into visible scroll area */
        const activeItem = drawer.querySelector(ACTIVE_ITEM_SELECTOR);
        if (activeItem && typeof activeItem.scrollIntoView === "function") {
            activeItem.scrollIntoView({ block: "center", behavior: "smooth" });
        }

        focusFirstInDrawer(drawer, closeBtn);
    }

    /**
     * Closes the Table of Contents drawer.
     *
     * @param {boolean} [restoreFocus=true]
     */
    function closeDrawer(restoreFocus = true) {
        const { drawer, backdrop, triggers } = getElements();
        if (!drawer || !backdrop) {
            releaseDrawerBackgroundInert();
            return;
        }

        if (closeHideTimer !== null) {
            clearTimeout(closeHideTimer);
            closeHideTimer = null;
        }

        releaseDrawerBackgroundInert();

        drawer.classList.remove("is-open");
        backdrop.classList.remove("is-open");
        document.body.classList.remove("has-toc-open");

        triggers.forEach((btn) => {
            btn.setAttribute("aria-expanded", "false");
        });

        /* Hide after transition completes */
        closeHideTimer = setTimeout(() => {
            closeHideTimer = null;
            if (!drawer.classList.contains("is-open")) {
                drawer.hidden = true;
                backdrop.hidden = true;
            }
        }, 300);

        if (restoreFocus && lastActiveTrigger && isElementFocusable(lastActiveTrigger) &&
            typeof lastActiveTrigger.focus === "function") {
            lastActiveTrigger.focus();
        }
    }

    /**
     * Toggles the Table of Contents drawer open/closed.
     *
     * @param {HTMLElement} trigger
     */
    function toggleDrawer(trigger) {
        const { drawer } = getElements();
        if (!drawer) {
            return;
        }

        if (drawer.classList.contains("is-open")) {
            closeDrawer(true);
        } else {
            openDrawer(trigger);
        }
    }

    if (typeof document !== "undefined") {
        /* Event delegation on document */
        document.addEventListener("click", (event) => {
            const trigger = event.target && typeof event.target.closest === "function"
                ? event.target.closest(TRIGGER_SELECTOR)
                : null;
            if (trigger) {
                event.preventDefault();
                toggleDrawer(trigger);
                return;
            }

            const closeBtn = event.target && typeof event.target.closest === "function"
                ? event.target.closest(`#${CLOSE_BTN_ID}`)
                : null;
            if (closeBtn) {
                event.preventDefault();
                closeDrawer(true);
                return;
            }

            const backdrop = event.target && typeof event.target.closest === "function"
                ? event.target.closest(`#${BACKDROP_ID}`)
                : null;
            if (backdrop) {
                event.preventDefault();
                closeDrawer(true);
            }
        });

        /* Close TOC if another overlay opens */
        document.addEventListener(OVERLAY_EVENT, (event) => {
            if (!event || !event.detail || event.detail.source !== "novel-toc") {
                const { drawer } = getElements();
                if (drawer && drawer.classList.contains("is-open")) {
                    closeDrawer(false);
                }
            }
        });

        /* Prevent programmatic/sequential focus escape while modal TOC drawer is open */
        document.addEventListener("focusin", (event) => {
            const { drawer, closeBtn } = getElements();
            if (drawer && drawer.classList.contains("is-open") &&
                event && event.target && !drawer.contains(event.target)) {
                focusFirstInDrawer(drawer, closeBtn);
            }
        });

        /* Keyboard navigation: Escape closes drawer; Tab / Shift+Tab traps focus inside drawer */
        document.addEventListener("keydown", (event) => {
            const { drawer } = getElements();
            if (!drawer || !drawer.classList.contains("is-open")) {
                return;
            }

            if (event.key === "Escape") {
                if (typeof event.preventDefault === "function") {
                    event.preventDefault();
                }
                closeDrawer(true);
                return;
            }

            if (event.key === "Tab") {
                const focusable = getFocusableElements(drawer);
                if (focusable.length === 0) {
                    if (typeof event.preventDefault === "function") {
                        event.preventDefault();
                    }
                    return;
                }
                const first = focusable[0];
                const last = focusable[focusable.length - 1];
                const active = document.activeElement;
                const inside = active && drawer.contains(active);
                if (event.shiftKey) {
                    if (!inside || active === first) {
                        if (typeof event.preventDefault === "function") {
                            event.preventDefault();
                        }
                        if (typeof last.focus === "function") {
                            last.focus();
                        }
                    }
                } else if (!inside || active === last) {
                    if (typeof event.preventDefault === "function") {
                        event.preventDefault();
                    }
                    if (typeof first.focus === "function") {
                        first.focus();
                    }
                }
            }
        });
    }

    if (typeof module !== "undefined" && module.exports) {
        module.exports = {
            openDrawer,
            closeDrawer,
            toggleDrawer,
            isElementFocusable,
            getFocusableElements,
            getInertCount: () => inertRecords.length
        };
    }
})();
