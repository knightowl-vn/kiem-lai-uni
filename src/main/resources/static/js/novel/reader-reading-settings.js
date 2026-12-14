(() => {

    "use strict";

    /* =====================================================
       NOVEL CHAPTER READER — READING SETTINGS POPOVER & SURFACE
       Manages open/close interactions for the Gear popover (desktop)
       and modal bottom sheet (mobile <= 767px), reflects the effective
       displayed prose size from shared reading-preferences.js + reader.css,
       and manages Novel-scoped reader appearance surface (Paper / Sepia / Night)
       independently of global application theme.
       ===================================================== */

    const SURFACE_STORAGE_KEY = "kiemlai:novel:reader-surface";
    const ALLOWED_SURFACES = ["default", "paper", "sepia", "night"];
    const DEFAULT_SURFACE = "default";
    const BASE_PROSE_SIZE_PX = 18;
    const SHARED_DEFAULT_FONT_SIZE = 16;
    const MOBILE_SHEET_MAX_WIDTH = 767;
    const OVERLAY_EVENT = "kl:overlay-open";
    const BODY_SHEET_OPEN_CLASS = "has-reading-settings-sheet-open";

    const FOCUSABLE_SELECTOR = [
        "a[href]",
        "button:not([disabled])",
        'input:not([disabled]):not([type="hidden"])',
        "select:not([disabled])",
        "textarea:not([disabled])",
        '[tabindex]:not([tabindex="-1"])'
    ].join(", ");

    function normalizeSurface(value) {
        if (typeof value === "string") {
            const normalized = value.toLowerCase().trim();
            if (ALLOWED_SURFACES.includes(normalized)) {
                return normalized;
            }
        }
        return DEFAULT_SURFACE;
    }

    function getLocalStorageSafe(win) {
        try {
            const targetWin = win || (typeof window !== "undefined" ? window : null);
            if (targetWin && targetWin.localStorage) {
                return targetWin.localStorage;
            }
            if (!win && typeof localStorage !== "undefined" && localStorage) {
                return localStorage;
            }
        } catch (_) {
            return null;
        }
        return null;
    }

    function loadSavedSurface(win) {
        try {
            const store = getLocalStorageSafe(win);
            if (!store || typeof store.getItem !== "function") {
                return DEFAULT_SURFACE;
            }
            const saved = store.getItem(SURFACE_STORAGE_KEY);
            return saved === null ? DEFAULT_SURFACE : normalizeSurface(saved);
        } catch (_) {
            return DEFAULT_SURFACE;
        }
    }

    function saveSurface(surface, win) {
        try {
            const store = getLocalStorageSafe(win);
            if (!store) {
                return false;
            }
            if (surface === DEFAULT_SURFACE) {
                if (typeof store.removeItem === "function") {
                    store.removeItem(SURFACE_STORAGE_KEY);
                    return true;
                }
            } else if (typeof store.setItem === "function") {
                store.setItem(SURFACE_STORAGE_KEY, surface);
                return true;
            }
        } catch (_) {
            // Ignore storage restrictions (e.g. private mode / blocked storage)
        }
        return false;
    }

    function isLocalStorageEvent(win, event) {
        if (!event) {
            return false;
        }
        const localStore = getLocalStorageSafe(win);
        if (!localStore) {
            return false;
        }
        return event.storageArea === localStore;
    }

    function resolveStorageEventSurface(win, event) {
        if (!isLocalStorageEvent(win, event)) {
            return null;
        }
        if (event.key === null) {
            return DEFAULT_SURFACE;
        }
        if (event.key !== SURFACE_STORAGE_KEY) {
            return null;
        }
        return event.newValue === null
            ? DEFAULT_SURFACE
            : normalizeSurface(event.newValue);
    }

    function getEffectiveSurface(doc) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        const root = targetDoc && targetDoc.documentElement;
        if (!root || typeof root.getAttribute !== "function") {
            return DEFAULT_SURFACE;
        }
        const attr = root.getAttribute("data-reader-surface");
        return attr === null ? DEFAULT_SURFACE : normalizeSurface(attr);
    }

    function updateSurfaceControls(surface, doc) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        if (!targetDoc || typeof targetDoc.querySelectorAll !== "function") {
            return;
        }
        const buttons = targetDoc.querySelectorAll("[data-reader-surface-set]");
        buttons.forEach(button => {
            const targetSurface = button.getAttribute("data-reader-surface-set");
            const isActive = targetSurface === surface;
            if (button.classList && typeof button.classList.toggle === "function") {
                button.classList.toggle("is-active", isActive);
            }
            if (typeof button.setAttribute === "function") {
                button.setAttribute("aria-pressed", String(isActive));
            }
        });
    }

    function applyReaderSurface(surface, persist, doc, win) {
        const normalized = normalizeSurface(surface);
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        const root = targetDoc ? targetDoc.documentElement : null;
        if (root) {
            if (normalized === DEFAULT_SURFACE) {
                root.removeAttribute("data-reader-surface");
            } else {
                root.setAttribute("data-reader-surface", normalized);
            }
        }
        if (persist) {
            saveSurface(normalized, win);
        }
        updateSurfaceControls(normalized, targetDoc);
        return normalized;
    }

    function resolveEffectiveProseSizePx(doc, win) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        const targetWin = win || (typeof window !== "undefined" ? window : null);

        if (targetDoc && typeof targetDoc.querySelector === "function" &&
            targetWin && typeof targetWin.getComputedStyle === "function") {
            const article = targetDoc.querySelector(".novel-reader-chapter-body");
            if (article) {
                try {
                    const style = targetWin.getComputedStyle(article);
                    if (style && typeof style.fontSize === "string" && style.fontSize.trim().endsWith("px")) {
                        const computedPx = parseFloat(style.fontSize);
                        if (Number.isFinite(computedPx) && computedPx > 0) {
                            return Math.round(computedPx);
                        }
                    }
                } catch (_) {
                    // Fall back to scale calculation below
                }
            }
        }

        const root = targetDoc && targetDoc.documentElement;
        let scale = 1;

        if (root && typeof root.getAttribute === "function") {
            const scaleAttr = root.getAttribute("data-reading-scale");
            const parsedScale = scaleAttr !== null && scaleAttr !== "" ? Number(scaleAttr) : NaN;
            if (Number.isFinite(parsedScale) && parsedScale > 0) {
                scale = parsedScale;
            } else {
                const sizeAttr = root.getAttribute("data-reading-font-size");
                const parsedSize = sizeAttr !== null && sizeAttr !== "" ? Number(sizeAttr) : NaN;
                if (Number.isFinite(parsedSize) && parsedSize > 0) {
                    scale = parsedSize / SHARED_DEFAULT_FONT_SIZE;
                }
            }
        }

        return Math.round(BASE_PROSE_SIZE_PX * scale);
    }

    function syncFontSizeReadout(doc, win) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        if (!targetDoc || typeof targetDoc.querySelectorAll !== "function") {
            return "";
        }
        const displayText = `${resolveEffectiveProseSizePx(targetDoc, win)}px`;
        targetDoc.querySelectorAll("[data-reading-font-size-display]").forEach(el => {
            el.textContent = displayText;
        });
        return displayText;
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

    function isMobileSheetViewport(win) {
        const targetWin = win || (typeof window !== "undefined" ? window : null);
        if (!targetWin) {
            return false;
        }
        if (typeof targetWin.matchMedia === "function") {
            try {
                return Boolean(targetWin.matchMedia(`(max-width: ${MOBILE_SHEET_MAX_WIDTH}px)`).matches);
            } catch (_) {
                // Fall back to innerWidth
            }
        }
        return typeof targetWin.innerWidth === "number" && targetWin.innerWidth <= MOBILE_SHEET_MAX_WIDTH;
    }

    function isNonInteractiveTag(el) {
        const tag = el && el.tagName ? String(el.tagName).toUpperCase() : "";
        return tag === "SCRIPT" || tag === "STYLE" || tag === "LINK" || tag === "META";
    }

    function initNovelReadingSettings(doc, win) {
        const targetDoc = doc || (typeof document !== "undefined" ? document : null);
        const targetWin = win || (typeof window !== "undefined" ? window : null);
        if (!targetDoc) {
            return null;
        }

        if (targetDoc.__klNovelReadingSettingsController) {
            return targetDoc.__klNovelReadingSettingsController;
        }

        const trigger = typeof targetDoc.getElementById === "function"
            ? targetDoc.getElementById("novelReadingSettingsTrigger")
            : null;
        const popover = typeof targetDoc.getElementById === "function"
            ? targetDoc.getElementById("novelReadingSettingsPopover")
            : null;
        const closeBtn = typeof targetDoc.getElementById === "function"
            ? targetDoc.getElementById("novelReadingSettingsCloseBtn")
            : null;
        const sheetBackdrop = typeof targetDoc.getElementById === "function"
            ? targetDoc.getElementById("novelReadingSettingsBackdrop")
            : null;

        applyReaderSurface(loadSavedSurface(targetWin), false, targetDoc, targetWin);
        syncFontSizeReadout(targetDoc, targetWin);

        if (typeof MutationObserver !== "undefined" && targetDoc.documentElement) {
            const observer = new MutationObserver(() => {
                syncFontSizeReadout(targetDoc, targetWin);
            });
            observer.observe(targetDoc.documentElement, {
                attributes: true,
                attributeFilter: ["data-reading-font-size", "data-reading-scale", "data-reading-font", "style"]
            });
        }

        if (targetWin && typeof targetWin.addEventListener === "function") {
            targetWin.addEventListener("storage", event => {
                const nextSurface = resolveStorageEventSurface(targetWin, event);
                if (nextSurface !== null) {
                    applyReaderSurface(nextSurface, false, targetDoc, targetWin);
                }
            });
        }

        if (!trigger || !popover) {
            return null;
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
            if (!targetDoc.body) {
                return;
            }

            const targets = [];
            let current = popover;
            while (current && current !== targetDoc.body) {
                const parent = current.parentElement || current.parentNode;
                if (!parent || !parent.children) {
                    break;
                }
                Array.from(parent.children).forEach(sibling => {
                    if (!sibling || sibling === current || sibling === sheetBackdrop || isNonInteractiveTag(sibling)) {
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
            if (sheetBackdrop) {
                sheetBackdrop.removeAttribute("hidden");
            }
            if (targetDoc.body && targetDoc.body.classList) {
                targetDoc.body.classList.add(BODY_SHEET_OPEN_CLASS);
            }
            applySheetBackgroundInert();
        }

        function deactivateMobileModalMode() {
            isModalSheetActive = false;
            popover.removeAttribute("aria-modal");
            if (sheetBackdrop) {
                sheetBackdrop.setAttribute("hidden", "");
            }
            if (targetDoc.body && targetDoc.body.classList) {
                targetDoc.body.classList.remove(BODY_SHEET_OPEN_CLASS);
            }
            releaseSheetBackgroundInert();
        }

        function focusFirstInPopover() {
            const focusables = getFocusableElements(popover, targetWin);
            const target = (closeBtn && isElementFocusable(closeBtn, targetWin))
                ? closeBtn
                : focusables[0];
            if (target && typeof target.focus === "function") {
                target.focus();
            }
        }

        function dispatchOverlayOpen() {
            if (typeof targetDoc.dispatchEvent !== "function") {
                return;
            }
            const detail = { source: "novel-reading-settings" };
            try {
                const EventCtor = (targetWin && typeof targetWin.CustomEvent === "function")
                    ? targetWin.CustomEvent
                    : (typeof CustomEvent === "function" ? CustomEvent : null);
                if (EventCtor) {
                    targetDoc.dispatchEvent(new EventCtor(OVERLAY_EVENT, { detail }));
                } else {
                    targetDoc.dispatchEvent({ type: OVERLAY_EVENT, detail });
                }
            } catch (_) {
                targetDoc.dispatchEvent({ type: OVERLAY_EVENT, detail });
            }
        }

        function openPopover() {
            dispatchOverlayOpen();
            popover.removeAttribute("hidden");
            trigger.setAttribute("aria-expanded", "true");
            trigger.classList.add("is-active");
            syncFontSizeReadout(targetDoc, targetWin);
            updateSurfaceControls(getEffectiveSurface(targetDoc), targetDoc);

            if (isMobileSheetViewport(targetWin)) {
                activateMobileModalMode();
            } else {
                deactivateMobileModalMode();
            }

            focusFirstInPopover();
        }

        function closePopover(restoreFocus) {
            if (!isPopoverOpen()) {
                return;
            }
            deactivateMobileModalMode();
            popover.setAttribute("hidden", "");
            trigger.setAttribute("aria-expanded", "false");
            trigger.classList.remove("is-active");
            if (restoreFocus && isElementFocusable(trigger, targetWin) && typeof trigger.focus === "function") {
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

        if (sheetBackdrop) {
            sheetBackdrop.addEventListener("click", event => {
                event.stopPropagation();
                closePopover(true);
            });
        }

        // Delegated surface selection & outside-click detection without blocking document preference listeners
        targetDoc.addEventListener("click", event => {
            const target = event && event.target;
            if (!target || typeof target.closest !== "function") {
                return;
            }

            const surfaceBtn = target.closest("[data-reader-surface-set]");
            if (surfaceBtn) {
                const selected = surfaceBtn.getAttribute("data-reader-surface-set");
                if (selected) {
                    applyReaderSurface(selected, true, targetDoc, targetWin);
                }
                return;
            }

            if (isPopoverOpen() && !popover.contains(target) && !trigger.contains(target)) {
                closePopover(false);
            }
        });

        // Close when another overlay opens (navbar drawer, TOC, discussion drawer)
        targetDoc.addEventListener(OVERLAY_EVENT, event => {
            if (!event || !event.detail || event.detail.source !== "novel-reading-settings") {
                closePopover(false);
            }
        });

        // Keyboard handling: Escape closes popover/sheet; Tab traps ONLY in mobile modal sheet mode
        targetDoc.addEventListener("keydown", event => {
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
                const focusables = getFocusableElements(popover, targetWin);
                if (focusables.length === 0) {
                    if (typeof event.preventDefault === "function") {
                        event.preventDefault();
                    }
                    return;
                }
                const first = focusables[0];
                const last = focusables[focusables.length - 1];
                const active = targetDoc.activeElement;
                const inside = active && popover.contains(active);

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

        // Prevent focus escape while mobile bottom sheet is modal
        targetDoc.addEventListener("focusin", event => {
            if (isModalSheetActive && isPopoverOpen() && event && event.target && !popover.contains(event.target)) {
                focusFirstInPopover();
            }
        });

        // Responsive cleanup when crossing desktop/mobile breakpoint
        if (targetWin && typeof targetWin.addEventListener === "function") {
            targetWin.addEventListener("resize", () => {
                if (!isPopoverOpen()) {
                    if (isModalSheetActive || inertRecords.length > 0) {
                        deactivateMobileModalMode();
                    }
                    return;
                }
                if (isMobileSheetViewport(targetWin)) {
                    activateMobileModalMode();
                } else {
                    deactivateMobileModalMode();
                }
            });
        }

        const controller = {
            openPopover,
            closePopover,
            getState: () => ({
                isOpen: isPopoverOpen(),
                isModalSheetActive,
                inertCount: inertRecords.length,
                effectiveSurface: getEffectiveSurface(targetDoc)
            })
        };

        targetDoc.__klNovelReadingSettingsController = controller;
        return controller;
    }

    if (typeof document !== "undefined") {
        // Apply saved surface early to avoid flash on chapter load
        applyReaderSurface(loadSavedSurface(), false);

        if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", () => initNovelReadingSettings(document, typeof window !== "undefined" ? window : null));
        } else {
            initNovelReadingSettings(document, typeof window !== "undefined" ? window : null);
        }
    }

    if (typeof module !== "undefined" && module.exports) {
        module.exports = {
            SURFACE_STORAGE_KEY,
            ALLOWED_SURFACES,
            DEFAULT_SURFACE,
            BASE_PROSE_SIZE_PX,
            MOBILE_SHEET_MAX_WIDTH,
            normalizeSurface,
            loadSavedSurface,
            saveSurface,
            isLocalStorageEvent,
            resolveStorageEventSurface,
            getEffectiveSurface,
            applyReaderSurface,
            resolveEffectiveProseSizePx,
            syncFontSizeReadout,
            isElementFocusable,
            getFocusableElements,
            initNovelReadingSettings
        };
    }

})();
