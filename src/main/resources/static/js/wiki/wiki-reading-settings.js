(() => {

    "use strict";

    /* =====================================================
       PUBLIC WIKI — READING SETTINGS, RESPONSIVE TABLES &
       MOBILE SUMMARY OVERFLOW CONTROLLER (STAGE04.6)
       Preference state & storage remain in reading-preferences.js.
       Desktop Reading Settings remains strictly NON-MODAL.
       Mobile Reading Settings (<= 767.98px) acts as a modal sheet
       with scoped background inert, Tab containment, focusin guard,
       Escape dismissal, focus restoration, and resize cleanup.
       ===================================================== */

    const MOBILE_SHEET_BREAKPOINT = 767.98;
    const BASE_WIKI_PROSE_PX = 16;
    const OVERLAY_EVENT = "kl:overlay-open";
    const OVERLAY_SOURCE = "wiki-reading-settings";
    const BODY_SHEET_OPEN_CLASS = "has-wiki-settings-sheet-open";

    const FOCUSABLE_SELECTOR = [
        "a[href]",
        "button:not([disabled])",
        'input:not([disabled]):not([type="hidden"])',
        "select:not([disabled])",
        "textarea:not([disabled])",
        '[tabindex]:not([tabindex="-1"])'
    ].join(", ");

    function isMobileViewport() {
        return typeof window !== "undefined" && window.innerWidth <= MOBILE_SHEET_BREAKPOINT;
    }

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
        if (typeof el.getAttribute === "function") {
            const tabIdx = el.getAttribute("tabindex");
            if (tabIdx !== null && parseInt(tabIdx, 10) < 0) {
                return false;
            }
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
                    // Ignore non-browser mocks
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
            el => isElementFocusable(el, win)
        );
    }

    function syncFontSizeReadout() {
        const displays = document.querySelectorAll("[data-reading-font-size-display]");
        if (!displays.length) {
            return;
        }
        let px = null;
        const articleBody = document.querySelector(".wiki-public-reading-content .wiki-article-content");
        if (articleBody && typeof window !== "undefined" && typeof window.getComputedStyle === "function") {
            const computed = parseFloat(window.getComputedStyle(articleBody).fontSize);
            if (!Number.isNaN(computed) && computed > 0) {
                px = Math.round(computed);
            }
        }
        if (px === null) {
            const attrSize = parseFloat(document.documentElement.getAttribute("data-reading-font-size") || "");
            const attrScale = parseFloat(document.documentElement.getAttribute("data-reading-scale") || "");
            if (!Number.isNaN(attrSize) && attrSize > 0) {
                px = Math.round(attrSize);
            } else if (!Number.isNaN(attrScale) && attrScale > 0) {
                px = Math.round(BASE_WIKI_PROSE_PX * attrScale);
            } else {
                px = BASE_WIKI_PROSE_PX;
            }
        }
        displays.forEach(el => {
            el.textContent = px + "px";
        });
    }

    function initWikiReadingSettings() {
        const trigger = document.getElementById("wikiReadingSettingsTrigger");
        const popover = document.getElementById("wikiReadingSettingsPopover");
        const closeBtn = document.getElementById("wikiReadingSettingsCloseBtn");
        const backdrop = document.getElementById("wikiReadingSettingsBackdrop");

        if (!trigger || !popover) {
            return;
        }

        let isModalSheetActive = false;
        let inertRecords = [];

        function isPopoverOpen() {
            return !popover.hasAttribute("hidden");
        }

        function releaseSheetBackgroundInert() {
            if (inertRecords.length === 0) {
                return;
            }
            inertRecords.forEach(rec => {
                rec.el.inert = rec.prevProp;
                if (!rec.hadAttr && typeof rec.el.removeAttribute === "function") {
                    rec.el.removeAttribute("inert");
                }
            });
            inertRecords = [];
        }

        function applySheetBackgroundInert() {
            releaseSheetBackgroundInert();
            if (!document.body) {
                return;
            }
            const targets = [];
            let current = popover;
            while (current && current !== document.body) {
                const parent = current.parentElement || current.parentNode;
                if (!parent || !parent.children) {
                    break;
                }
                Array.from(parent.children).forEach(sibling => {
                    if (!sibling || sibling === current || sibling === backdrop || isNonInteractiveTag(sibling)) {
                        return;
                    }
                    if (typeof sibling.contains === "function" && sibling.contains(popover)) {
                        return;
                    }
                    targets.push(sibling);
                });
                current = parent;
            }
            targets.forEach(el => {
                const hadAttr = typeof el.hasAttribute === "function" && el.hasAttribute("inert");
                const prevProp = Boolean(el.inert);
                inertRecords.push({ el, hadAttr, prevProp });
                el.inert = true;
                if (typeof el.setAttribute === "function") {
                    el.setAttribute("inert", "");
                }
            });
        }

        function activateMobileModalMode() {
            if (isModalSheetActive) {
                return;
            }
            isModalSheetActive = true;
            popover.setAttribute("aria-modal", "true");
            if (backdrop) {
                backdrop.removeAttribute("hidden");
            }
            if (document.body && document.body.classList) {
                document.body.classList.add(BODY_SHEET_OPEN_CLASS);
            }
            applySheetBackgroundInert();
        }

        function deactivateMobileModalMode() {
            isModalSheetActive = false;
            popover.removeAttribute("aria-modal");
            if (backdrop) {
                backdrop.setAttribute("hidden", "");
            }
            if (document.body && document.body.classList) {
                document.body.classList.remove(BODY_SHEET_OPEN_CLASS);
            }
            releaseSheetBackgroundInert();
        }

        function focusFirstInPopover() {
            const focusables = getFocusableElements(popover);
            const target = (closeBtn && isElementFocusable(closeBtn))
                ? closeBtn
                : focusables[0];
            if (target && typeof target.focus === "function") {
                target.focus();
            }
        }

        function setSheetModalState(open) {
            if (open && isMobileViewport()) {
                activateMobileModalMode();
            } else {
                deactivateMobileModalMode();
            }
        }

        function dispatchOverlayOpen() {
            if (typeof document.dispatchEvent !== "function") {
                return;
            }
            const detail = { source: OVERLAY_SOURCE };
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

        function openPopover() {
            dispatchOverlayOpen();
            popover.removeAttribute("hidden");
            trigger.setAttribute("aria-expanded", "true");
            trigger.classList.add("is-active");
            setSheetModalState(true);
            syncFontSizeReadout();
            if (isModalSheetActive) {
                focusFirstInPopover();
            }
        }

        function closePopover(restoreFocus) {
            if (!isPopoverOpen()) {
                if (isModalSheetActive || inertRecords.length > 0) {
                    deactivateMobileModalMode();
                }
                return;
            }
            deactivateMobileModalMode();
            popover.setAttribute("hidden", "");
            trigger.setAttribute("aria-expanded", "false");
            trigger.classList.remove("is-active");
            if (restoreFocus && isElementFocusable(trigger) && typeof trigger.focus === "function") {
                trigger.focus();
            }
        }

        // Toggle popover on trigger click
        trigger.addEventListener("click", event => {
            event.stopPropagation();
            if (!isPopoverOpen()) {
                openPopover();
            } else {
                closePopover(false);
            }
        });

        if (closeBtn) {
            closeBtn.addEventListener("click", event => {
                event.stopPropagation();
                closePopover(true);
            });
        }

        if (backdrop) {
            backdrop.addEventListener("click", event => {
                event.stopPropagation();
                closePopover(true);
            });
        }

        // Close on clicking outside (outside-click detection preserves clicks inside popover)
        document.addEventListener("click", event => {
            const target = event && event.target;
            if (isPopoverOpen() && target && typeof popover.contains === "function" &&
                !popover.contains(target) && !trigger.contains(target)) {
                closePopover(false);
            }
        });

        // Escape dismissal + mobile-only modal Tab containment
        document.addEventListener("keydown", event => {
            if (!event || !isPopoverOpen()) {
                return;
            }
            if (event.key === "Escape") {
                if (typeof event.preventDefault === "function") {
                    event.preventDefault();
                }
                closePopover(true);
                return;
            }
            if (event.key === "Tab" && isModalSheetActive) {
                const focusables = getFocusableElements(popover);
                if (focusables.length === 0) {
                    if (typeof event.preventDefault === "function") {
                        event.preventDefault();
                    }
                    return;
                }
                const first = focusables[0];
                const last = focusables[focusables.length - 1];
                const active = document.activeElement;
                const inside = active && typeof popover.contains === "function" && popover.contains(active);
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

        // Prevent focus leakage while mobile bottom sheet is modal
        document.addEventListener("focusin", event => {
            if (isModalSheetActive && isPopoverOpen() && event && event.target &&
                typeof popover.contains === "function" && !popover.contains(event.target)) {
                focusFirstInPopover();
            }
        });

        // Mutual exclusion with Navbar / TOC / Contribution / other overlays
        document.addEventListener(OVERLAY_EVENT, event => {
            if (event && event.detail && event.detail.source === OVERLAY_SOURCE) {
                return;
            }
            closePopover(false);
        });

        // Clean mobile sheet state on viewport breakpoint crossing
        window.addEventListener("resize", () => {
            if (!isPopoverOpen()) {
                if (isModalSheetActive || inertRecords.length > 0) {
                    deactivateMobileModalMode();
                }
                return;
            }
            setSheetModalState(true);
        });

        // Observe reading preference mutations on <html> to keep px readout, tables & summary fresh
        if (typeof MutationObserver !== "undefined") {
            const observer = new MutationObserver(() => {
                syncFontSizeReadout();
                refreshWikiResponsiveTables();
                refreshWikiSummaryOverflow();
            });
            observer.observe(document.documentElement, {
                attributes: true,
                attributeFilter: ["data-reading-font-size", "data-reading-scale", "data-reading-font", "style"]
            });
        }

        syncFontSizeReadout();

        if (typeof document !== "undefined") {
            document.__klWikiReadingSettingsController = {
                openPopover,
                closePopover,
                getState: () => ({
                    isOpen: isPopoverOpen(),
                    isModalSheetActive,
                    inertCount: inertRecords.length
                })
            };
        }
    }

    /* =====================================================
       TWO-TIER RESPONSIVE TABLES (Figma 268:3590 / 264:3536)
       Tier 1 fits naturally with 0 scroll; Tier 2 activates
       local overflow-x + 32px right fade + keyboard region
       ONLY when measured scrollWidth exceeds clientWidth.
       ===================================================== */

    function updateTableFadeState(container, wrap) {
        const scrollable = wrap.scrollWidth > wrap.clientWidth + 1;
        wrap.classList.toggle("is-scrollable", scrollable);
        if (scrollable) {
            if (typeof wrap.setAttribute === "function") {
                wrap.setAttribute("tabindex", "0");
                wrap.setAttribute("role", "region");
                wrap.setAttribute("aria-label", "Bảng dữ liệu cuộn ngang");
            }
        } else if (typeof wrap.removeAttribute === "function") {
            wrap.removeAttribute("tabindex");
            wrap.removeAttribute("role");
            wrap.removeAttribute("aria-label");
        }
        const hint = container.querySelector(".wiki-table-scroll-hint");
        if (hint) {
            hint.hidden = !scrollable;
        }
        if (!scrollable) {
            container.classList.remove("has-fade-right");
            return;
        }
        const remaining = wrap.scrollWidth - wrap.clientWidth - wrap.scrollLeft;
        container.classList.toggle("has-fade-right", remaining > 2);
    }

    function refreshWikiResponsiveTables() {
        const containers = document.querySelectorAll(".wiki-table-scroll-container");
        containers.forEach(container => {
            const wrap = container.querySelector(".wiki-table-scroll-wrap");
            if (wrap) {
                updateTableFadeState(container, wrap);
            }
        });
    }

    function initWikiResponsiveTables() {
        const articleBody = document.querySelector(".wiki-article-content");
        if (!articleBody) {
            return;
        }
        const tables = Array.from(articleBody.querySelectorAll("table"));
        tables.forEach(table => {
            if (table.closest(".wiki-table-scroll-container")) {
                return;
            }
            const container = document.createElement("div");
            container.className = "wiki-table-scroll-container has-table-frame";

            const frame = document.createElement("div");
            frame.className = "wiki-table-scroll-frame";

            const wrap = document.createElement("div");
            wrap.className = "wiki-table-scroll-wrap";

            const hint = document.createElement("p");
            hint.className = "wiki-table-scroll-hint";
            hint.textContent = "Vuốt ngang để xem đầy đủ bảng";
            hint.hidden = true;

            if (table.parentNode) {
                table.parentNode.insertBefore(container, table);
                wrap.appendChild(table);
                frame.appendChild(wrap);
                container.appendChild(frame);
                container.appendChild(hint);
                wrap.addEventListener("scroll", () => {
                    updateTableFadeState(container, wrap);
                }, { passive: true });
                updateTableFadeState(container, wrap);
            }
        });

        window.addEventListener("resize", refreshWikiResponsiveTables, { passive: true });

        if (typeof ResizeObserver !== "undefined" && typeof articleBody === "object") {
            try {
                const ro = new ResizeObserver(() => {
                    refreshWikiResponsiveTables();
                });
                ro.observe(articleBody);
            } catch (_) {
                // Ignore mock environments
            }
        }

        if (document.fonts && typeof document.fonts.ready === "object" && typeof document.fonts.ready.then === "function") {
            document.fonts.ready.then(() => {
                refreshWikiResponsiveTables();
                refreshWikiSummaryOverflow();
            }).catch(() => {});
        }
    }

    /* =====================================================
       MOBILE PORTRAIT FLOAT-WRAP SUMMARY OVERFLOW
       Shows Xem thêm / Thu gọn ONLY when real text overflows.
       ===================================================== */

    let summaryExpanded = false;

    function refreshWikiSummaryOverflow() {
        const summaryEl = document.getElementById("wikiArticleSummary");
        const toggleBtn = document.getElementById("wikiSummaryToggleBtn");
        if (!summaryEl || !toggleBtn) {
            return;
        }

        if (!isMobileViewport()) {
            summaryEl.classList.remove("is-clamped");
            toggleBtn.setAttribute("hidden", "");
            return;
        }

        if (summaryExpanded) {
            summaryEl.classList.remove("is-clamped");
            toggleBtn.removeAttribute("hidden");
            toggleBtn.setAttribute("aria-expanded", "true");
            const label = toggleBtn.querySelector(".wiki-summary-toggle-label");
            if (label) label.textContent = "Thu gọn";
            return;
        }

        summaryEl.classList.add("is-clamped");
        const overflows = summaryEl.scrollHeight > summaryEl.clientHeight + 2;
        if (overflows) {
            toggleBtn.removeAttribute("hidden");
            toggleBtn.setAttribute("aria-expanded", "false");
            const label = toggleBtn.querySelector(".wiki-summary-toggle-label");
            if (label) label.textContent = "Xem thêm";
        } else {
            summaryEl.classList.remove("is-clamped");
            toggleBtn.setAttribute("hidden", "");
        }
    }

    function initWikiSummaryOverflow() {
        const summaryEl = document.getElementById("wikiArticleSummary");
        const toggleBtn = document.getElementById("wikiSummaryToggleBtn");
        if (!summaryEl || !toggleBtn) {
            return;
        }

        toggleBtn.addEventListener("click", () => {
            summaryExpanded = !summaryExpanded;
            refreshWikiSummaryOverflow();
        });

        window.addEventListener("resize", refreshWikiSummaryOverflow, { passive: true });

        const coverImg = document.querySelector(".wiki-public-cover-image");
        if (coverImg && !coverImg.complete) {
            coverImg.addEventListener("load", refreshWikiSummaryOverflow, { once: true });
        }

        refreshWikiSummaryOverflow();
    }

    function initAll() {
        initWikiReadingSettings();
        initWikiResponsiveTables();
        initWikiSummaryOverflow();
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", initAll);
    } else {
        initAll();
    }

    if (typeof module !== "undefined" && module.exports) {
        module.exports = {
            isElementFocusable,
            getFocusableElements,
            refreshWikiResponsiveTables,
            syncFontSizeReadout
        };
    }

})();
