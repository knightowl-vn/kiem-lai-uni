(function (globalScope) {
    "use strict";

    const STORAGE_KEY = "kiemlai-theme";

    function isValidTheme(value) {
        return value === "dark" || value === "light";
    }

    function getStoredTheme(win) {
        try {
            if (!win || !win.localStorage) {
                return null;
            }
            const storedTheme = win.localStorage.getItem(STORAGE_KEY);
            return isValidTheme(storedTheme) ? storedTheme : null;
        } catch (e) {
            return null;
        }
    }

    function getSystemTheme(win) {
        try {
            if (win && typeof win.matchMedia === "function") {
                return win.matchMedia("(prefers-color-scheme: dark)").matches
                    ? "dark"
                    : "light";
            }
        } catch (e) {
            // Fall back deterministically when matchMedia is unavailable or throws.
        }
        return "light";
    }

    function resolveTheme(win) {
        return getStoredTheme(win) || getSystemTheme(win);
    }

    function persistTheme(win, theme) {
        if (!isValidTheme(theme)) {
            return false;
        }
        try {
            if (win && win.localStorage) {
                win.localStorage.setItem(STORAGE_KEY, theme);
                return true;
            }
        } catch (e) {
            if (typeof console !== "undefined" && typeof console.warn === "function") {
                console.warn("Không thể lưu theme.", e);
            }
        }
        return false;
    }

    function updateCheckbox(doc, theme) {
        if (!doc || typeof doc.getElementById !== "function") {
            return;
        }
        const checkbox = doc.getElementById("themeToggleCheckbox");
        if (checkbox) {
            checkbox.checked = theme === "dark";
        }
    }

    function updateThemeButtons(doc, theme) {
        if (!doc || typeof doc.querySelectorAll !== "function") {
            return;
        }
        const themeButtons = doc.querySelectorAll("[data-theme-set]");
        themeButtons.forEach(function (button) {
            const targetTheme = button.getAttribute("data-theme-set");
            const isActive = targetTheme === theme;
            if (button.classList && typeof button.classList.toggle === "function") {
                button.classList.toggle("is-active", isActive);
            }
            if (typeof button.setAttribute === "function") {
                button.setAttribute("aria-pressed", String(isActive));
            }
        });
    }

    function updateThemeToggles(doc, theme) {
        if (!doc || typeof doc.querySelectorAll !== "function") {
            return;
        }
        const isDark = theme === "dark";
        const nextLabel = isDark ? "Chuyển sang chế độ sáng" : "Chuyển sang chế độ tối";
        const toggles = doc.querySelectorAll("[data-theme-toggle]");
        toggles.forEach(function (button) {
            if (typeof button.setAttribute === "function") {
                button.setAttribute("aria-pressed", String(isDark));
                button.setAttribute("aria-label", nextLabel);
                button.setAttribute("data-theme-current", theme);
            }
        });
    }

    function syncRootAttributes(doc, theme) {
        const root = doc && doc.documentElement;
        if (!root) {
            return;
        }
        if (root.getAttribute("data-theme") !== theme) {
            root.setAttribute("data-theme", theme);
        }
        if (root.getAttribute("data-bs-theme") !== theme) {
            root.setAttribute("data-bs-theme", theme);
        }
    }

    function applyTheme(doc, theme) {
        const safeTheme = isValidTheme(theme) ? theme : "light";
        syncRootAttributes(doc, safeTheme);
        updateCheckbox(doc, safeTheme);
        updateThemeButtons(doc, safeTheme);
        updateThemeToggles(doc, safeTheme);
        return safeTheme;
    }

    function isLocalStorageEvent(win, event) {
        if (!win || !event) {
            return false;
        }
        let localStore = null;
        try {
            localStore = win.localStorage;
        } catch (e) {
            return false;
        }
        if (!localStore) {
            return false;
        }
        return event.storageArea === localStore;
    }

    function resolveStorageEventTheme(win, event) {
        if (!isLocalStorageEvent(win, event)) {
            return null;
        }
        if (event.key === null) {
            return getSystemTheme(win);
        }
        if (event.key !== STORAGE_KEY) {
            return null;
        }
        return isValidTheme(event.newValue)
            ? event.newValue
            : getSystemTheme(win);
    }

    function initThemeController(win, doc) {
        if (!win || !doc) {
            return null;
        }

        if (win.__klThemeController) {
            return win.__klThemeController;
        }

        function getCurrentOrResolvedTheme() {
            const root = doc.documentElement;
            const currentAttr = root && typeof root.getAttribute === "function"
                ? root.getAttribute("data-theme")
                : null;
            return isValidTheme(currentAttr) ? currentAttr : resolveTheme(win);
        }

        // Preserve the pre-paint theme unless an authoritative stored preference requires updating it,
        // without performing redundant attribute writes during hydration.
        const initialTheme = getStoredTheme(win) || getCurrentOrResolvedTheme();
        applyTheme(doc, initialTheme);

        let domBound = false;
        let boundCheckbox = null;

        function bindDomControls() {
            if (domBound) {
                return;
            }
            domBound = true;

            const currentTheme = getCurrentOrResolvedTheme();
            applyTheme(doc, currentTheme);

            const checkbox = typeof doc.getElementById === "function"
                ? doc.getElementById("themeToggleCheckbox")
                : null;

            if (checkbox && checkbox !== boundCheckbox && typeof checkbox.addEventListener === "function") {
                boundCheckbox = checkbox;
                checkbox.addEventListener("change", function () {
                    const nextTheme = checkbox.checked ? "dark" : "light";
                    persistTheme(win, nextTheme);
                    applyTheme(doc, nextTheme);
                });
            }

            if (typeof doc.addEventListener === "function") {
                doc.addEventListener("click", function (event) {
                    const target = event && event.target;
                    if (!target || typeof target.closest !== "function") {
                        return;
                    }
                    const themeBtn = target.closest("[data-theme-set]");
                    if (themeBtn && typeof themeBtn.getAttribute === "function") {
                        const nextTheme = themeBtn.getAttribute("data-theme-set");
                        if (isValidTheme(nextTheme)) {
                            persistTheme(win, nextTheme);
                            applyTheme(doc, nextTheme);
                        }
                        return;
                    }
                    const toggleBtn = target.closest("[data-theme-toggle]");
                    if (toggleBtn) {
                        const nextTheme = getCurrentOrResolvedTheme() === "dark" ? "light" : "dark";
                        persistTheme(win, nextTheme);
                        applyTheme(doc, nextTheme);
                    }
                });
            }
        }

        if (doc.readyState === "loading" && typeof doc.addEventListener === "function") {
            doc.addEventListener("DOMContentLoaded", bindDomControls);
        } else {
            bindDomControls();
        }

        if (typeof win.addEventListener === "function") {
            win.addEventListener("storage", function (event) {
                const nextTheme = resolveStorageEventTheme(win, event);
                if (nextTheme) {
                    applyTheme(doc, nextTheme);
                }
            });
        }

        const controller = {
            getTheme: getCurrentOrResolvedTheme,
            setTheme: function (theme) {
                if (!isValidTheme(theme)) {
                    return getCurrentOrResolvedTheme();
                }
                persistTheme(win, theme);
                return applyTheme(doc, theme);
            }
        };

        win.__klThemeController = controller;
        return controller;
    }

    const SCROLL_LOCK_CLASSES = [
        "has-toc-open",
        "has-block-discussion-open",
        "has-reading-settings-sheet-open",
        "has-wiki-contributors-modal-open",
        "has-wiki-contribution-modal-open",
        "has-wiki-lookup-sheet-open",
        "has-wiki-settings-sheet-open",
        "has-community-modal-open",
        "has-community-comments-open",
        "has-community-composer-open",
        "kl-mobile-nav-open",
        "notifications-panel-open"
    ];

    function measureScrollbarWidth(win, doc) {
        if (!win || !doc || !doc.documentElement) {
            return 0;
        }
        const innerW = win.innerWidth;
        const clientW = doc.documentElement.clientWidth;
        if (typeof innerW !== "number" || typeof clientW !== "number") {
            return 0;
        }
        return Math.max(0, Math.round(innerW - clientW));
    }

    function hasActiveScrollLockClass(doc) {
        const body = doc && doc.body;
        if (!body || !body.classList || typeof body.classList.contains !== "function") {
            return false;
        }
        for (let i = 0; i < SCROLL_LOCK_CLASSES.length; i++) {
            if (body.classList.contains(SCROLL_LOCK_CLASSES[i])) {
                return true;
            }
        }
        return false;
    }

    function isRootOverflowLocked(win, doc) {
        if (!win || !doc || !doc.documentElement || !doc.body) {
            return false;
        }
        if (typeof win.getComputedStyle !== "function") {
            return hasActiveScrollLockClass(doc);
        }
        try {
            const bodyStyle = win.getComputedStyle(doc.body);
            const htmlStyle = win.getComputedStyle(doc.documentElement);
            const bodyOverflowY = bodyStyle && (bodyStyle.overflowY || bodyStyle.overflow);
            const htmlOverflowY = htmlStyle && (htmlStyle.overflowY || htmlStyle.overflow);
            return bodyOverflowY === "hidden" || htmlOverflowY === "hidden";
        } catch (e) {
            return hasActiveScrollLockClass(doc);
        }
    }

    function initScrollLockCompensation(win, doc) {
        if (!win || !doc || !doc.documentElement) {
            return null;
        }
        if (win.__klScrollLockController) {
            return win.__klScrollLockController;
        }

        const explicitOwners = new Set();
        let lastKnownScrollbarWidth = measureScrollbarWidth(win, doc);
        let isCompensated = false;
        let appliedCompPx = 0;
        let hasSavedInlinePaddingRight = false;
        let savedInlinePaddingRight = "";
        let boundBody = null;
        let observer = null;
        let listenersBound = false;

        function refreshMeasurementIfUnlocked() {
            if (isCompensated || !doc.body) {
                return lastKnownScrollbarWidth;
            }
            if (!isRootOverflowLocked(win, doc)) {
                lastKnownScrollbarWidth = measureScrollbarWidth(win, doc);
            }
            return lastKnownScrollbarWidth;
        }

        function applyCompensation(compPx) {
            const body = doc.body;
            const root = doc.documentElement;
            if (!body || !root || compPx <= 0) {
                return;
            }
            if (body.style && typeof body.style.paddingRight === "string" && body.style.paddingRight.trim() !== "") {
                savedInlinePaddingRight = body.style.paddingRight;
                hasSavedInlinePaddingRight = true;
                body.style.paddingRight = "calc(" + savedInlinePaddingRight + " + " + compPx + "px)";
            } else {
                hasSavedInlinePaddingRight = false;
                savedInlinePaddingRight = "";
            }
            if (root.style && typeof root.style.setProperty === "function") {
                root.style.setProperty("--kl-scrollbar-comp", compPx + "px");
            }
            if (typeof body.setAttribute === "function") {
                body.setAttribute("data-kl-scroll-locked", "true");
            }
            isCompensated = true;
            appliedCompPx = compPx;
        }

        function clearCompensation() {
            const body = doc.body;
            const root = doc.documentElement;
            if (body && typeof body.removeAttribute === "function") {
                body.removeAttribute("data-kl-scroll-locked");
            }
            if (root && root.style && typeof root.style.removeProperty === "function") {
                root.style.removeProperty("--kl-scrollbar-comp");
            }
            if (hasSavedInlinePaddingRight && body && body.style) {
                body.style.paddingRight = savedInlinePaddingRight;
            }
            hasSavedInlinePaddingRight = false;
            savedInlinePaddingRight = "";
            isCompensated = false;
            appliedCompPx = 0;
            if (body && !isRootOverflowLocked(win, doc)) {
                lastKnownScrollbarWidth = measureScrollbarWidth(win, doc);
            }
        }

        function syncScrollLock() {
            if (!doc.body) {
                return;
            }
            const hasLockOwner = explicitOwners.size > 0 || hasActiveScrollLockClass(doc);
            const overflowLocked = explicitOwners.size > 0 || (hasLockOwner && isRootOverflowLocked(win, doc));

            if (overflowLocked) {
                if (isCompensated) {
                    return;
                }
                const currentBar = measureScrollbarWidth(win, doc);
                if (currentBar > 0) {
                    lastKnownScrollbarWidth = currentBar;
                    return;
                }
                if (lastKnownScrollbarWidth > 0) {
                    applyCompensation(lastKnownScrollbarWidth);
                }
            } else if (isCompensated) {
                clearCompensation();
            } else {
                lastKnownScrollbarWidth = measureScrollbarWidth(win, doc);
            }
        }

        function handleResize() {
            if (!doc.body) {
                return;
            }
            if (!isCompensated) {
                refreshMeasurementIfUnlocked();
                return;
            }
            const stillLocked = explicitOwners.size > 0 || (hasActiveScrollLockClass(doc) && isRootOverflowLocked(win, doc));
            if (!stillLocked) {
                clearCompensation();
                return;
            }
            try {
                if (typeof win.matchMedia === "function" && win.matchMedia("(hover: none) and (pointer: coarse)").matches) {
                    clearCompensation();
                }
            } catch (e) {
                // Keep existing compensation safely if matchMedia is unavailable.
            }
        }

        function bindBodyObserver() {
            if (!doc.body || boundBody === doc.body) {
                return;
            }
            boundBody = doc.body;
            refreshMeasurementIfUnlocked();

            const ObserverCtor = win.MutationObserver || (typeof MutationObserver === "function" ? MutationObserver : null);
            if (typeof ObserverCtor === "function") {
                observer = new ObserverCtor(function () {
                    syncScrollLock();
                });
                observer.observe(boundBody, {
                    attributes: true,
                    attributeFilter: ["class"]
                });
            }

            if (!listenersBound) {
                listenersBound = true;
                if (typeof win.addEventListener === "function") {
                    win.addEventListener("resize", handleResize);
                    win.addEventListener("load", refreshMeasurementIfUnlocked);
                }
                if (typeof doc.addEventListener === "function") {
                    doc.addEventListener("pointerdown", refreshMeasurementIfUnlocked, { capture: true, passive: true });
                    doc.addEventListener("keydown", refreshMeasurementIfUnlocked, { capture: true, passive: true });
                }
            }

            syncScrollLock();
        }

        if (doc.body) {
            bindBodyObserver();
        } else if (doc.readyState === "loading" && typeof doc.addEventListener === "function") {
            doc.addEventListener("DOMContentLoaded", bindBodyObserver);
        }

        const scrollLockController = {
            sync: syncScrollLock,
            refresh: refreshMeasurementIfUnlocked,
            acquire: function (owner) {
                const key = owner || "default";
                if (!isCompensated) {
                    refreshMeasurementIfUnlocked();
                }
                explicitOwners.add(key);
                syncScrollLock();
                return appliedCompPx;
            },
            release: function (owner) {
                const key = owner || "default";
                explicitOwners.delete(key);
                syncScrollLock();
                return appliedCompPx;
            },
            isCompensated: function () {
                return isCompensated;
            },
            getCompensationPx: function () {
                return appliedCompPx;
            },
            getLastKnownScrollbarWidth: function () {
                return lastKnownScrollbarWidth;
            },
            destroy: function () {
                if (observer && typeof observer.disconnect === "function") {
                    observer.disconnect();
                }
                observer = null;
                clearCompensation();
                explicitOwners.clear();
                boundBody = null;
            }
        };

        win.__klScrollLockController = scrollLockController;
        return scrollLockController;
    }

    if (typeof window !== "undefined" && typeof document !== "undefined") {
        initThemeController(window, document);
        initScrollLockCompensation(window, document);
    }

    const exported = {
        STORAGE_KEY: STORAGE_KEY,
        SCROLL_LOCK_CLASSES: SCROLL_LOCK_CLASSES,
        isValidTheme: isValidTheme,
        getStoredTheme: getStoredTheme,
        getSystemTheme: getSystemTheme,
        resolveTheme: resolveTheme,
        persistTheme: persistTheme,
        applyTheme: applyTheme,
        resolveStorageEventTheme: resolveStorageEventTheme,
        initThemeController: initThemeController,
        measureScrollbarWidth: measureScrollbarWidth,
        hasActiveScrollLockClass: hasActiveScrollLockClass,
        isRootOverflowLocked: isRootOverflowLocked,
        initScrollLockCompensation: initScrollLockCompensation
    };

    if (typeof module !== "undefined" && module.exports) {
        module.exports = exported;
    } else if (globalScope) {
        globalScope.KiemLaiTheme = exported;
    }
})(typeof globalThis !== "undefined" ? globalThis : this);
