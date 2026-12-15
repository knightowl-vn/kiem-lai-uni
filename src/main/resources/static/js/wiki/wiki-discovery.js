(() => {
    "use strict";

    /* =====================================================
       PUBLIC WIKI DISCOVERY — MOBILE CATEGORY DISCLOSURE
       Handles Escape dismissal, focus restoration, outside-click
       close, breakpoint resize cleanup, and kl:overlay-open
       mutual exclusion with Global Navbar overlays.
       ===================================================== */

    const OVERLAY_EVENT = "kl:overlay-open";
    const OVERLAY_SOURCE = "wiki-category-sheet";
    const MOBILE_MAX_WIDTH = 767.98;

    function dispatchOverlayOpen(doc) {
        if (!doc || typeof doc.dispatchEvent !== "function") {
            return;
        }
        const detail = { source: OVERLAY_SOURCE };
        try {
            if (typeof CustomEvent === "function") {
                doc.dispatchEvent(new CustomEvent(OVERLAY_EVENT, { detail }));
            } else {
                doc.dispatchEvent({ type: OVERLAY_EVENT, detail });
            }
        } catch (_) {
            doc.dispatchEvent({ type: OVERLAY_EVENT, detail });
        }
    }

    function initWikiDiscoveryCategorySheet(doc, win) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        const targetWin = win || (typeof window !== "undefined" ? window : null);
        if (!targetDoc || typeof targetDoc.querySelector !== "function") {
            return null;
        }

        const sheet = targetDoc.querySelector(".wiki-category-more-sheet");
        if (!sheet) {
            return null;
        }
        const summary = sheet.querySelector("summary");

        function closeSheet(restoreFocus) {
            if (!sheet.open) {
                return;
            }
            sheet.open = false;
            if (restoreFocus && summary && typeof summary.focus === "function") {
                summary.focus();
            }
        }

        sheet.addEventListener("toggle", () => {
            if (sheet.open) {
                dispatchOverlayOpen(targetDoc);
            }
        });

        targetDoc.addEventListener("keydown", (event) => {
            if (event && event.key === "Escape" && sheet.open) {
                if (typeof event.preventDefault === "function") {
                    event.preventDefault();
                }
                closeSheet(true);
            }
        });

        targetDoc.addEventListener("click", (event) => {
            if (!sheet.open || !event || !event.target) {
                return;
            }
            if (typeof sheet.contains === "function" && !sheet.contains(event.target)) {
                closeSheet(false);
            }
        });

        targetDoc.addEventListener(OVERLAY_EVENT, (event) => {
            if (!event || !event.detail || event.detail.source !== OVERLAY_SOURCE) {
                closeSheet(false);
            }
        });

        if (targetWin && typeof targetWin.addEventListener === "function") {
            targetWin.addEventListener("resize", () => {
                if (sheet.open && typeof targetWin.innerWidth === "number" && targetWin.innerWidth > MOBILE_MAX_WIDTH) {
                    closeSheet(false);
                }
            }, { passive: true });
        }

        return { closeSheet };
    }

    if (typeof document !== "undefined") {
        if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", () => {
                initWikiDiscoveryCategorySheet(document, typeof window !== "undefined" ? window : null);
            });
        } else {
            initWikiDiscoveryCategorySheet(document, typeof window !== "undefined" ? window : null);
        }
    }

    if (typeof module !== "undefined" && module.exports) {
        module.exports = { initWikiDiscoveryCategorySheet };
    }
})();
