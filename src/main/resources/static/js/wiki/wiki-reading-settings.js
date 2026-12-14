(() => {

    "use strict";

    /* =====================================================
       PUBLIC WIKI — READING SETTINGS, RESPONSIVE TABLES &
       MOBILE SUMMARY OVERFLOW CONTROLLER (STAGE04.6)
       Preference state & storage remain in reading-preferences.js.
       ===================================================== */

    const MOBILE_SHEET_BREAKPOINT = 767.98;
    const BASE_WIKI_PROSE_PX = 16;

    function isMobileViewport() {
        return typeof window !== "undefined" && window.innerWidth <= MOBILE_SHEET_BREAKPOINT;
    }

    function getFocusableElements(container) {
        if (!container || typeof container.querySelectorAll !== "function") {
            return [];
        }
        const nodes = Array.from(container.querySelectorAll(
            'button:not([disabled]), a[href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
        ));
        return nodes.filter(el => {
            if (!el || el.hidden || el.getAttribute("aria-hidden") === "true") {
                return false;
            }
            if (typeof el.closest === "function" && el.closest('[hidden], [inert], [aria-hidden="true"]')) {
                return false;
            }
            return true;
        });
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

        function setSheetModalState(open) {
            const mobile = isMobileViewport();
            if (open && mobile) {
                popover.setAttribute("aria-modal", "true");
                if (backdrop) {
                    backdrop.removeAttribute("hidden");
                }
                document.body.classList.add("has-wiki-settings-sheet-open");
            } else {
                popover.removeAttribute("aria-modal");
                if (backdrop) {
                    backdrop.setAttribute("hidden", "");
                }
                document.body.classList.remove("has-wiki-settings-sheet-open");
            }
        }

        function openPopover() {
            document.dispatchEvent(new CustomEvent("kl:overlay-open", {
                detail: { source: "wiki-reading-settings" }
            }));
            popover.removeAttribute("hidden");
            trigger.setAttribute("aria-expanded", "true");
            trigger.classList.add("is-active");
            setSheetModalState(true);
            syncFontSizeReadout();
            if (isMobileViewport()) {
                const focusables = getFocusableElements(popover);
                if (focusables.length > 0 && typeof focusables[0].focus === "function") {
                    focusables[0].focus();
                }
            }
        }

        function closePopover(restoreFocus) {
            if (popover.hasAttribute("hidden")) {
                return;
            }
            popover.setAttribute("hidden", "");
            trigger.setAttribute("aria-expanded", "false");
            trigger.classList.remove("is-active");
            setSheetModalState(false);
            if (restoreFocus && typeof trigger.focus === "function") {
                trigger.focus();
            }
        }

        // Toggle popover on trigger click
        trigger.addEventListener("click", event => {
            event.stopPropagation();
            const isHidden = popover.hasAttribute("hidden");
            if (isHidden) {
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
            backdrop.addEventListener("click", () => {
                closePopover(true);
            });
        }

        // Close on clicking outside (outside-click detection preserves clicks inside popover)
        document.addEventListener("click", event => {
            const target = event.target;
            if (target instanceof Element && !popover.contains(target) && !trigger.contains(target)) {
                closePopover(false);
            }
        });

        // Escape dismissal + mobile modal Tab containment
        document.addEventListener("keydown", event => {
            if (popover.hasAttribute("hidden")) {
                return;
            }
            if (event.key === "Escape") {
                closePopover(true);
                return;
            }
            if (event.key === "Tab" && isMobileViewport()) {
                const focusables = getFocusableElements(popover);
                if (focusables.length === 0) {
                    return;
                }
                const first = focusables[0];
                const last = focusables[focusables.length - 1];
                if (event.shiftKey && document.activeElement === first) {
                    event.preventDefault();
                    last.focus();
                } else if (!event.shiftKey && document.activeElement === last) {
                    event.preventDefault();
                    first.focus();
                }
            }
        });

        // Mutual exclusion with Navbar / TOC / other overlays
        document.addEventListener("kl:overlay-open", event => {
            if (event && event.detail && event.detail.source === "wiki-reading-settings") {
                return;
            }
            closePopover(false);
        });

        // Clean mobile sheet state on viewport breakpoint crossing
        window.addEventListener("resize", () => {
            if (!popover.hasAttribute("hidden")) {
                setSheetModalState(true);
            }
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
    }

    /* =====================================================
       TWO-TIER RESPONSIVE TABLES (Figma 268:3590 / 264:3536)
       Tier 1 fits naturally with 0 scroll; Tier 2 activates
       local overflow-x + 32px right fade ONLY when overflowing.
       ===================================================== */

    function updateTableFadeState(container, wrap) {
        const scrollable = wrap.scrollWidth > wrap.clientWidth + 1;
        wrap.classList.toggle("is-scrollable", scrollable);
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
            container.className = "wiki-table-scroll-container";

            const wrap = document.createElement("div");
            wrap.className = "wiki-table-scroll-wrap";

            if (table.parentNode) {
                table.parentNode.insertBefore(container, table);
                wrap.appendChild(table);
                container.appendChild(wrap);
                wrap.addEventListener("scroll", () => {
                    updateTableFadeState(container, wrap);
                }, { passive: true });
                updateTableFadeState(container, wrap);
            }
        });

        window.addEventListener("resize", refreshWikiResponsiveTables, { passive: true });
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

})();
