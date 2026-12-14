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

    if (typeof window !== "undefined" && typeof document !== "undefined") {
        initThemeController(window, document);
    }

    const exported = {
        STORAGE_KEY: STORAGE_KEY,
        isValidTheme: isValidTheme,
        getStoredTheme: getStoredTheme,
        getSystemTheme: getSystemTheme,
        resolveTheme: resolveTheme,
        persistTheme: persistTheme,
        applyTheme: applyTheme,
        resolveStorageEventTheme: resolveStorageEventTheme,
        initThemeController: initThemeController
    };

    if (typeof module !== "undefined" && module.exports) {
        module.exports = exported;
    } else if (globalScope) {
        globalScope.KiemLaiTheme = exported;
    }
})(typeof globalThis !== "undefined" ? globalThis : this);
