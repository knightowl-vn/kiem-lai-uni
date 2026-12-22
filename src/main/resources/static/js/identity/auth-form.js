/**
 * KiemLaiUni — Stage 5 Production Authentication Form & Static Theme Controller (AUTH-PROD01)
 * ============================================================================
 * Responsibilities:
 * - Active-theme-only static artwork synchronization (observes html[data-theme] managed by theme.js).
 * - Progressive-enhancement Login/Register tab toggle updating canonical URL (/login <-> /register)
 *   while preserving ?returnTo=... and browser Back/Forward history.
 * - Accessible password visibility toggles.
 * - Real JSON registration submission to POST /api/auth/register matching RegisterUserRequest
 *   & PasswordPolicy, redirecting via NavbarAuth.computeRegistrationSuccessUrl on 201 Created.
 *
 * Strictly zero mock auth, zero artificial Google OAuth delay, zero animation loops.
 */
(function (root, factory) {
  "use strict";
  if (typeof module === "object" && typeof module.exports === "object") {
    module.exports = factory();
  } else {
    var api = factory();
    if (!root.KiemLai) {
      root.KiemLai = {};
    }
    root.KiemLai.AuthForm = api;
    if (typeof document !== "undefined") {
      if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", function () {
          api.initAuthPage(document, root);
        });
      } else {
        api.initAuthPage(document, root);
      }
    }
  }
})(typeof globalThis !== "undefined" ? globalThis : typeof window !== "undefined" ? window : this, function () {
  "use strict";

  var EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/;
  var EPHEMERAL_PRG_THEME_KEY = "kl_auth_prg_theme";
  var EPHEMERAL_PRG_THEME_TTL_MS = 15000;

  var MODE_META = {
    login: {
      title: "Đăng nhập — KiemLaiUni",
      srHeading: "Đăng nhập hoặc tạo tài khoản KiemLaiUni",
      recoveryTitle: ""
    },
    register: {
      title: "Tạo tài khoản — KiemLaiUni",
      srHeading: "Đăng nhập hoặc tạo tài khoản KiemLaiUni",
      recoveryTitle: ""
    },
    forgot: {
      title: "Quên mật khẩu — KiemLaiUni",
      srHeading: "Quên mật khẩu — KiemLaiUni",
      recoveryTitle: "Quên mật khẩu"
    },
    "reset-valid": {
      title: "Đặt lại mật khẩu — KiemLaiUni",
      srHeading: "Đặt lại mật khẩu — KiemLaiUni",
      recoveryTitle: "Đặt lại mật khẩu"
    },
    "reset-invalid": {
      title: "Liên kết không hợp lệ — KiemLaiUni",
      srHeading: "Liên kết đặt lại mật khẩu không hợp lệ — KiemLaiUni",
      recoveryTitle: "Liên kết không hợp lệ"
    }
  };

  function validateForgotEmail(emailRaw) {
    var email = typeof emailRaw === "string" ? emailRaw.trim() : "";
    if (!email) {
      return { valid: false, error: "Vui lòng nhập địa chỉ email.", normalized: "" };
    }
    if (!EMAIL_REGEX.test(email)) {
      return { valid: false, error: "Email không đúng định dạng.", normalized: email };
    }
    return { valid: true, error: "", normalized: email };
  }

  function validateResetPasswordPayload(payload) {
    var errors = {};
    var newPassword = payload && typeof payload.newPassword === "string" ? payload.newPassword : "";
    var confirmPassword = payload && typeof payload.confirmPassword === "string" ? payload.confirmPassword : "";

    if (!newPassword) {
      errors.newPassword = "Mật khẩu mới không được để trống.";
    } else if (newPassword.length < 8 || newPassword.length > 64) {
      errors.newPassword = "Mật khẩu phải từ 8 đến 64 ký tự.";
    } else if (!/[A-Z]/.test(newPassword) || !/[a-z]/.test(newPassword) || !/\d/.test(newPassword)) {
      errors.newPassword = "Mật khẩu phải gồm ít nhất 1 chữ hoa, 1 chữ thường và 1 chữ số.";
    }

    if (!confirmPassword) {
      errors.confirmPassword = "Vui lòng xác nhận mật khẩu mới.";
    } else if (newPassword !== confirmPassword) {
      errors.confirmPassword = "Xác nhận mật khẩu không khớp.";
    }

    return {
      valid: Object.keys(errors).length === 0,
      errors: errors
    };
  }

  // Strictly ephemeral tab-scoped handoff across genuine native Recovery POST/PRG reload ONLY.
  // Never writes to localStorage["kiemlai-theme"], never stores passwords or reset tokens.
  function saveEphemeralPrgTheme(doc, win) {
    if (!doc || !doc.documentElement || !win || !win.sessionStorage) {
      return false;
    }
    var localOverride = doc.documentElement.getAttribute("data-auth-theme-target")
      || doc.documentElement.getAttribute("data-auth-theme");
    if (localOverride !== "dark" && localOverride !== "light") {
      return false;
    }
    try {
      win.sessionStorage.setItem(
        EPHEMERAL_PRG_THEME_KEY,
        JSON.stringify({
          theme: localOverride,
          exp: Date.now() + EPHEMERAL_PRG_THEME_TTL_MS
        })
      );
      return true;
    } catch (e) {
      return false;
    }
  }

  function resolveModeFromLocation(pathname, hasResetValid, hasResetInvalid) {
    var path = typeof pathname === "string" ? pathname : "";
    if (path.indexOf("/register") === 0) {
      return "register";
    }
    if (path.indexOf("/forgot-password") === 0) {
      return "forgot";
    }
    if (path.indexOf("/reset-password") === 0) {
      if (hasResetValid) return "reset-valid";
      if (hasResetInvalid) return "reset-invalid";
    }
    return "login";
  }

  function validateRegisterPayload(payload) {
    var errors = {};
    var name = payload && typeof payload.displayName === "string" ? payload.displayName.trim() : "";
    var email = payload && typeof payload.email === "string" ? payload.email.trim() : "";
    var password = payload && typeof payload.password === "string" ? payload.password : "";

    if (!name) {
      errors.displayName = "Tên hiển thị không được để trống.";
    } else if (name.length < 3 || name.length > 50) {
      errors.displayName = "Tên hiển thị phải từ 3 đến 50 ký tự.";
    }

    if (!email) {
      errors.email = "Email không được để trống.";
    } else if (!EMAIL_REGEX.test(email)) {
      errors.email = "Email không đúng định dạng.";
    }

    if (!password) {
      errors.password = "Mật khẩu không được để trống.";
    } else if (password.length < 8 || password.length > 64) {
      errors.password = "Mật khẩu phải từ 8 đến 64 ký tự.";
    } else if (!/[A-Z]/.test(password) || !/[a-z]/.test(password) || !/\d/.test(password)) {
      errors.password = "Mật khẩu phải gồm ít nhất 1 chữ hoa, 1 chữ thường và 1 chữ số.";
    }

    return {
      valid: Object.keys(errors).length === 0,
      errors: errors,
      normalized: {
        displayName: name,
        email: email,
        password: password
      }
    };
  }

  function resolveEffectiveAuthTheme(doc) {
    if (!doc || !doc.documentElement || typeof doc.documentElement.getAttribute !== "function") {
      return "light";
    }
    var localOverride = doc.documentElement.getAttribute("data-auth-theme");
    if (localOverride === "dark" || localOverride === "light") {
      return localOverride;
    }
    return doc.documentElement.getAttribute("data-theme") === "dark" ? "dark" : "light";
  }

  function syncThemeSwitcherUi(doc, theme) {
    if (!doc || typeof doc.querySelectorAll !== "function") {
      return;
    }
    var isDark = theme === "dark";
    var nextLabel = isDark ? "Chuyển sang chế độ sáng" : "Chuyển sang chế độ tối";
    var toggles = doc.querySelectorAll("[data-auth-theme-toggle]");
    for (var t = 0; t < toggles.length; t++) {
      if (typeof toggles[t].setAttribute === "function") {
        toggles[t].setAttribute("aria-pressed", String(isDark));
        toggles[t].setAttribute("aria-label", nextLabel);
        toggles[t].setAttribute("title", nextLabel);
        toggles[t].setAttribute("data-auth-theme-current", theme);
      }
    }
    var btns = doc.querySelectorAll("[data-auth-theme-set]");
    for (var i = 0; i < btns.length; i++) {
      var target = btns[i].getAttribute("data-auth-theme-set");
      var isActive = target === theme;
      if (btns[i].classList && typeof btns[i].classList.toggle === "function") {
        btns[i].classList.toggle("is-active", isActive);
      }
      if (typeof btns[i].setAttribute === "function") {
        btns[i].setAttribute("aria-pressed", String(isActive));
      }
    }
  }

  // Page-scoped Auth theme override ONLY: NEVER mutates html[data-theme], html[data-bs-theme],
  // localStorage["kiemlai-theme"], cookies, or global theme.js state.
  function setLocalAuthTheme(doc, nextTheme) {
    if (!doc || !doc.documentElement || (nextTheme !== "dark" && nextTheme !== "light")) {
      return resolveEffectiveAuthTheme(doc);
    }
    doc.documentElement.setAttribute("data-auth-theme", nextTheme);
    syncStaticArtworkForTheme(doc);
    syncThemeSwitcherUi(doc, nextTheme);
    return nextTheme;
  }

  function resolveIntendedAuthTheme(doc) {
    if (!doc || !doc.documentElement || typeof doc.documentElement.getAttribute !== "function") {
      return "light";
    }
    var pendingTarget = doc.documentElement.getAttribute("data-auth-theme-target");
    if (pendingTarget === "dark" || pendingTarget === "light") {
      return pendingTarget;
    }
    return resolveEffectiveAuthTheme(doc);
  }

  function toggleLocalAuthTheme(doc, win) {
    var current = resolveIntendedAuthTheme(doc);
    var next = current === "dark" ? "light" : "dark";
    var motionApi = win && win.KiemLai && win.KiemLai.AuthMotion;
    if (motionApi && typeof motionApi.requestThemeTransition === "function") {
      syncThemeSwitcherUi(doc, next);
      motionApi.requestThemeTransition(next);
      return next;
    }
    return setLocalAuthTheme(doc, next);
  }

  function syncStaticArtworkForTheme(doc) {
    if (!doc || !doc.documentElement || typeof doc.querySelectorAll !== "function") {
      return null;
    }
    var theme = resolveEffectiveAuthTheme(doc);
    var attr = theme === "dark" ? "data-dark-src" : "data-light-src";
    var plates = doc.querySelectorAll(".auth-static-plate");
    for (var i = 0; i < plates.length; i++) {
      var targetSrc = plates[i].getAttribute(attr);
      if (targetSrc && plates[i].getAttribute("src") !== targetSrc) {
        plates[i].setAttribute("src", targetSrc);
      }
    }
    syncThemeSwitcherUi(doc, theme);
    return theme;
  }

  function ensureAuthThemeToggleMounted(doc) {
    if (!doc || typeof doc.getElementById !== "function" || typeof doc.createElement !== "function") {
      return null;
    }
    var existing = doc.getElementById("authThemeToggle");
    if (existing) {
      return existing;
    }
    var topbarInner = doc.querySelector ? doc.querySelector(".auth-topbar-inner") : null;
    if (!topbarInner) {
      return null;
    }
    var staleSwitcher = doc.getElementById("authThemeSwitcher");
    if (staleSwitcher && staleSwitcher.parentNode) {
      staleSwitcher.parentNode.removeChild(staleSwitcher);
    }
    var rightWrap = topbarInner.querySelector ? topbarInner.querySelector(".topbar-right") : null;
    if (!rightWrap) {
      rightWrap = doc.createElement("div");
      rightWrap.className = "topbar-right";
      topbarInner.appendChild(rightWrap);
    }
    rightWrap.innerHTML =
      '<button type="button" class="kl-shell-btn kl-shell-theme-btn" id="authThemeToggle" data-auth-theme-toggle aria-label="Chuyển sang chế độ tối" aria-pressed="false" title="Chuyển sang chế độ tối">' +
        '<span class="kl-shell-btn-visual">' +
          '<svg class="kl-theme-icon-moon" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
            '<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"></path>' +
          '</svg>' +
          '<svg class="kl-theme-icon-sun" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
            '<circle cx="12" cy="12" r="4"></circle>' +
            '<path d="M12 2v2"></path>' +
            '<path d="M12 20v2"></path>' +
            '<path d="m4.93 4.93 1.41 1.41"></path>' +
            '<path d="m17.66 17.66 1.41 1.41"></path>' +
            '<path d="M2 12h2"></path>' +
            '<path d="M20 12h2"></path>' +
            '<path d="m6.34 17.66-1.41 1.41"></path>' +
            '<path d="m19.07 4.93-1.41 1.41"></path>' +
          '</svg>' +
        '</span>' +
      '</button>';
    return doc.getElementById("authThemeToggle");
  }

  function ensureBrandGroupedWithCard(doc) {
    if (!doc || typeof doc.getElementById !== "function" || typeof doc.querySelector !== "function" || typeof doc.createElement !== "function") {
      return null;
    }
    var workspacePane = doc.querySelector(".auth-workspace-pane");
    var workspaceInner = doc.querySelector(".auth-workspace-inner");
    var brand = doc.getElementById("authBrandHeader");
    if (!workspacePane || !workspaceInner || !brand) {
      return brand;
    }
    var existingSlot = workspacePane.querySelector(".auth-brand-slot");
    if (existingSlot && existingSlot.contains(brand)) {
      var staleGrid = doc.getElementById("authTopbarBrandGrid");
      if (staleGrid && staleGrid.parentNode) {
        staleGrid.parentNode.removeChild(staleGrid);
      }
      return brand;
    }
    var slot = existingSlot || doc.createElement("div");
    slot.className = "auth-brand-slot";
    if (!slot.parentNode) {
      workspacePane.insertBefore(slot, workspaceInner);
    }
    slot.appendChild(brand);
    var oldGrid = doc.getElementById("authTopbarBrandGrid");
    if (oldGrid && oldGrid.parentNode) {
      oldGrid.parentNode.removeChild(oldGrid);
    }
    return brand;
  }

  function resolveRegistrationSuccessRedirect(win) {
    if (win && typeof win.__KL_REGISTER_SUCCESS_URL === "function") {
      return win.__KL_REGISTER_SUCCESS_URL(win.location.search, win.location.origin);
    }
    var helper = (win && win.NavbarAuth) || (win && win.KiemLai && win.KiemLai.NavbarAuth);
    if (helper && typeof helper.computeRegistrationSuccessUrl === "function") {
      return helper.computeRegistrationSuccessUrl(win.location.search, win.location.origin);
    }
    var targetUrl = new URL("/login", win.location.origin);
    var currentParams = new URLSearchParams(win.location.search || "");
    var returnTo = currentParams.get("returnTo");
    if (returnTo && returnTo.trim().length > 0) {
      var params = new URLSearchParams();
      params.set("returnTo", returnTo.trim());
      targetUrl.search = "?registered&" + params.toString();
    } else {
      targetUrl.search = "?registered";
    }
    return targetUrl.toString();
  }

  function initAuthPage(doc, win) {
    if (!doc || !win) {
      return null;
    }
    var shell = doc.getElementById("authShell");
    if (!shell || shell.dataset.authFormBound === "true") {
      return null;
    }
    shell.dataset.authFormBound = "true";

    // 1. Active-Theme-Only Static Artwork Sync, Companion Brand Grouping, Navbar-Style Theme Toggle & Live Observation
    ensureBrandGroupedWithCard(doc);
    var toggleEl = ensureAuthThemeToggleMounted(doc);
    if (toggleEl && toggleEl.dataset.authThemeBound !== "true") {
      toggleEl.dataset.authThemeBound = "true";
      toggleEl.addEventListener("click", function () {
        toggleLocalAuthTheme(doc, win);
      });
    }

    syncStaticArtworkForTheme(doc);
    if (typeof win.addEventListener === "function") {
      win.addEventListener("kl:auth-theme-reconcile", function (event) {
        var detail = event && event.detail ? event.detail : null;
        var theme = detail && (detail.theme === "dark" || detail.theme === "light")
          ? detail.theme
          : resolveIntendedAuthTheme(doc);
        syncThemeSwitcherUi(doc, theme);
        if (!doc.documentElement || !doc.documentElement.getAttribute("data-auth-transition")) {
          syncStaticArtworkForTheme(doc);
        }
      });
    }
    var ObserverCtor = win.MutationObserver || (typeof MutationObserver === "function" ? MutationObserver : null);
    if (typeof ObserverCtor === "function") {
      var themeObserver = new ObserverCtor(function () {
        if (doc.documentElement && doc.documentElement.getAttribute("data-auth-transition")) {
          return;
        }
        syncStaticArtworkForTheme(doc);
      });
      themeObserver.observe(doc.documentElement, {
        attributes: true,
        attributeFilter: ["data-auth-theme", "data-theme"]
      });
    }

    // 2. Unified Canonical In-Place Mode Switching (/login <-> /register <-> /forgot-password [& reset-invalid -> forgot/login])
    // Preserves #authShell, #stillLifeStage, #authCardUnified, living canvases, active theme, and mid-flight transitions.
    var cardEl = doc.getElementById("authCardUnified");
    var pageHeadingEl = doc.getElementById("auth-page-heading");
    var tabsContainer = doc.getElementById("authEditorialTabs");
    var recoveryHeaderBar = doc.getElementById("authRecoveryHeaderBar");
    var recoveryTitleEl = doc.getElementById("authRecoveryTitle");
    var tabLogin = doc.getElementById("tabLogin");
    var tabRegister = doc.getElementById("tabRegister");
    var loginPanel = doc.getElementById("loginFormPanel");
    var registerPanel = doc.getElementById("registerFormPanel");
    var forgotPanel = doc.getElementById("forgotFormPanel");
    var resetValidPanel = doc.getElementById("resetValidPanel");
    var resetInvalidPanel = doc.getElementById("resetInvalidPanel");
    var loginEmailInput = doc.getElementById("username");
    var registerEmailInput = doc.getElementById("registerEmail");
    var forgotEmailInput = doc.getElementById("forgotEmail");
    var forgotPasswordLink = doc.getElementById("forgotPasswordLink");
    var forgotBackToLoginLink = doc.getElementById("forgotBackToLoginLink");
    var forgotConfirmationState = doc.getElementById("forgotConfirmationState");
    var forgotFormDesc = doc.getElementById("forgotFormDesc");
    var forgotFormFooter = doc.getElementById("forgotFormFooter");
    var forgotAcceptedBackToLoginBtn = doc.getElementById("forgotAcceptedBackToLoginBtn");
    var forgotFormEl = doc.getElementById("forgotForm");

    function resetForgotConfirmationState() {
      if (!forgotPanel) {
        return;
      }
      var wasAccepted = forgotPanel.getAttribute("data-forgot-state") === "accepted"
        || Boolean(forgotConfirmationState && !forgotConfirmationState.hidden);
      if (!wasAccepted) {
        return;
      }
      forgotPanel.setAttribute("data-forgot-state", "form");
      if (forgotConfirmationState) {
        forgotConfirmationState.hidden = true;
      }
      if (forgotFormDesc) {
        forgotFormDesc.hidden = false;
      }
      if (forgotFormEl) {
        forgotFormEl.hidden = false;
      }
      if (forgotFormFooter) {
        forgotFormFooter.hidden = false;
      }
    }

    var rawInitialMode = shell.getAttribute("data-initial-mode") || "login";
    var currentMode = MODE_META[rawInitialMode] ? rawInitialMode : "login";

    function canRenderModeInPlace(mode) {
      if (mode === "login") return Boolean(loginPanel);
      if (mode === "register") return Boolean(registerPanel);
      if (mode === "forgot") return Boolean(forgotPanel);
      if (mode === "reset-valid") return Boolean(resetValidPanel);
      if (mode === "reset-invalid") return Boolean(resetInvalidPanel);
      return false;
    }

    function getActivePanelEl(mode) {
      if (mode === "login") return loginPanel;
      if (mode === "register") return registerPanel;
      if (mode === "forgot") return forgotPanel;
      if (mode === "reset-valid") return resetValidPanel;
      if (mode === "reset-invalid") return resetInvalidPanel;
      return null;
    }

    function safeFocus(el) {
      if (!el || typeof el.focus !== "function") {
        return;
      }
      try {
        el.focus({ preventScroll: true });
      } catch (e) {
        el.focus();
      }
    }

    function prefersReducedMotion() {
      return Boolean(
        win &&
        typeof win.matchMedia === "function" &&
        win.matchMedia("(prefers-reduced-motion: reduce)").matches
      );
    }

    var cardHeightTimerId = null;
    var cardHeightEndHandler = null;

    function clearCardHeightTransition() {
      if (cardHeightTimerId !== null && typeof win.clearTimeout === "function") {
        win.clearTimeout(cardHeightTimerId);
        cardHeightTimerId = null;
      }
      if (cardEl && cardHeightEndHandler && typeof cardEl.removeEventListener === "function") {
        cardEl.removeEventListener("transitionend", cardHeightEndHandler);
        cardHeightEndHandler = null;
      }
      if (cardEl && cardEl.style) {
        cardEl.style.height = "";
        cardEl.style.transition = "";
      }
    }

    function canAnimateCardHeight() {
      if (!cardEl || !cardEl.style || typeof cardEl.getBoundingClientRect !== "function") {
        return false;
      }
      if (prefersReducedMotion()) {
        return false;
      }
      if (doc.documentElement && doc.documentElement.getAttribute("data-auth-transition")) {
        return false;
      }
      return true;
    }

    function animateCardHeightTransition(prevHeight) {
      if (!canAnimateCardHeight() || !(prevHeight > 0)) {
        return;
      }
      var nextHeight = cardEl.getBoundingClientRect().height;
      if (!(nextHeight > 0) || Math.abs(nextHeight - prevHeight) < 2) {
        return;
      }
      cardEl.style.transition = "none";
      cardEl.style.height = prevHeight + "px";
      if (typeof cardEl.offsetHeight === "number") {
        void cardEl.offsetHeight;
      }
      cardEl.style.transition = "height 180ms cubic-bezier(0.22, 1, 0.36, 1)";
      cardEl.style.height = nextHeight + "px";

      cardHeightEndHandler = function (ev) {
        if (!ev || !ev.propertyName || ev.propertyName === "height") {
          clearCardHeightTransition();
        }
      };
      if (typeof cardEl.addEventListener === "function") {
        cardEl.addEventListener("transitionend", cardHeightEndHandler);
      }
      if (typeof win.setTimeout === "function") {
        cardHeightTimerId = win.setTimeout(clearCardHeightTransition, 230);
      }
    }

    function triggerSubtlePanelReveal(panelEl) {
      if (!panelEl || !panelEl.classList || typeof panelEl.classList.add !== "function") {
        return;
      }
      panelEl.classList.remove("auth-panel-entering");
      // Opacity-only micro-transition (disabled in reduced-motion CSS)
      if (typeof panelEl.offsetWidth === "number") {
        void panelEl.offsetWidth;
      }
      panelEl.classList.add("auth-panel-entering");
    }

    function carryNonSecretEmail(prevMode, nextMode) {
      var sourceVal = "";
      if (prevMode === "login" && loginEmailInput && typeof loginEmailInput.value === "string") {
        sourceVal = loginEmailInput.value.trim();
      } else if (prevMode === "register" && registerEmailInput && typeof registerEmailInput.value === "string") {
        sourceVal = registerEmailInput.value.trim();
      } else if (
        prevMode === "forgot"
        && (!forgotPanel || forgotPanel.getAttribute("data-forgot-state") !== "accepted")
        && forgotEmailInput
        && typeof forgotEmailInput.value === "string"
      ) {
        sourceVal = forgotEmailInput.value.trim();
      }
      if (!sourceVal) {
        return;
      }
      if (nextMode === "register" && registerEmailInput && !registerEmailInput.value.trim()) {
        registerEmailInput.value = sourceVal;
      } else if (nextMode === "login" && loginEmailInput && !loginEmailInput.value.trim()) {
        loginEmailInput.value = sourceVal;
      } else if (nextMode === "forgot" && forgotEmailInput && !forgotEmailInput.value.trim()) {
        forgotEmailInput.value = sourceVal;
      }
    }

    function resolveCanonicalHrefForMode(mode) {
      if (mode === "register") {
        return (tabRegister && tabRegister.getAttribute("href")) || "/register";
      }
      if (mode === "forgot") {
        return (forgotPasswordLink && forgotPasswordLink.getAttribute("href")) || "/forgot-password";
      }
      if (mode === "login") {
        return (tabLogin && tabLogin.getAttribute("href"))
          || (forgotAcceptedBackToLoginBtn && forgotAcceptedBackToLoginBtn.getAttribute("href"))
          || (forgotBackToLoginLink && forgotBackToLoginLink.getAttribute("href"))
          || "/login";
      }
      return null;
    }

    function applyAuthMode(nextMode, options) {
      var opts = options || {};
      var mode = MODE_META[nextMode] ? nextMode : "login";
      if (!canRenderModeInPlace(mode)) {
        return currentMode;
      }

      var prevMode = currentMode;
      var prevCardHeight = (prevMode !== mode && canAnimateCardHeight())
        ? cardEl.getBoundingClientRect().height
        : 0;
      clearCardHeightTransition();

      carryNonSecretEmail(prevMode, mode);
      if (prevMode !== mode && (prevMode === "forgot" || mode === "forgot")) {
        resetForgotConfirmationState();
      }

      var isLogin = mode === "login";
      var isRegister = mode === "register";
      var isTabMode = isLogin || isRegister;
      var meta = MODE_META[mode];

      currentMode = mode;

      if (cardEl && typeof cardEl.setAttribute === "function") {
        cardEl.setAttribute("data-card-mode", mode);
      }
      if (pageHeadingEl) {
        pageHeadingEl.textContent = meta.srHeading;
      }

      if (tabsContainer) {
        tabsContainer.hidden = !isTabMode;
        if (isTabMode) {
          tabsContainer.setAttribute("data-active-tab", mode);
        }
      }
      if (recoveryHeaderBar) {
        recoveryHeaderBar.hidden = isTabMode;
      }
      if (recoveryTitleEl && !isTabMode) {
        recoveryTitleEl.textContent = meta.recoveryTitle;
      }

      if (tabLogin) {
        tabLogin.classList.toggle("is-active", isLogin);
        tabLogin.setAttribute("aria-selected", String(isLogin));
        tabLogin.setAttribute("tabindex", isLogin ? "0" : "-1");
      }
      if (tabRegister) {
        tabRegister.classList.toggle("is-active", isRegister);
        tabRegister.setAttribute("aria-selected", String(isRegister));
        tabRegister.setAttribute("tabindex", isRegister ? "0" : "-1");
      }

      if (loginPanel) loginPanel.hidden = !isLogin;
      if (registerPanel) registerPanel.hidden = !isRegister;
      if (forgotPanel) forgotPanel.hidden = mode !== "forgot";
      if (resetValidPanel) resetValidPanel.hidden = mode !== "reset-valid";
      if (resetInvalidPanel) resetInvalidPanel.hidden = mode !== "reset-invalid";

      if (prevMode !== mode) {
        animateCardHeightTransition(prevCardHeight);
        triggerSubtlePanelReveal(getActivePanelEl(mode));
      }

      doc.title = meta.title;

      if (opts.updateHistory && win.history && typeof win.history.pushState === "function") {
        var targetHref = opts.href || resolveCanonicalHrefForMode(mode);
        var currentUrl = (win.location && win.location.pathname ? win.location.pathname : "")
          + (win.location && win.location.search ? win.location.search : "");
        if (targetHref && targetHref.charAt(0) === "/" && targetHref.indexOf("//") !== 0 && currentUrl !== targetHref) {
          win.history.pushState({ authMode: mode }, "", targetHref);
        }
      }

      if (opts.focusTab) {
        safeFocus(isRegister ? tabRegister : tabLogin);
      } else if (opts.focusView) {
        if (mode === "forgot") {
          safeFocus(forgotEmailInput || recoveryTitleEl);
        } else if (mode === "login") {
          safeFocus(loginEmailInput || tabLogin);
        } else if (mode === "register") {
          safeFocus(doc.getElementById("displayName") || tabRegister);
        } else if (mode === "reset-invalid") {
          safeFocus(recoveryTitleEl);
        }
      }

      if (typeof win.dispatchEvent === "function" && typeof win.CustomEvent === "function") {
        win.dispatchEvent(new win.CustomEvent("kl:auth-mode-change", { detail: { mode: mode, previousMode: prevMode } }));
      }
      return mode;
    }

    function isUnmodifiedPrimaryClick(event) {
      return !(event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey);
    }

    function onTabClick(targetMode, event) {
      if (!isUnmodifiedPrimaryClick(event)) {
        return;
      }
      event.preventDefault();
      if (currentMode !== targetMode) {
        applyAuthMode(targetMode, { updateHistory: true, focusTab: false });
      }
    }

    function onTabKeydown(event) {
      if (event.key === "ArrowRight" || event.key === "ArrowLeft") {
        event.preventDefault();
        var next = currentMode === "login" ? "register" : "login";
        applyAuthMode(next, { updateHistory: true, focusTab: true });
      } else if (event.key === "Home") {
        event.preventDefault();
        applyAuthMode("login", { updateHistory: true, focusTab: true });
      } else if (event.key === "End") {
        event.preventDefault();
        applyAuthMode("register", { updateHistory: true, focusTab: true });
      }
    }

    if (tabLogin) {
      tabLogin.addEventListener("click", function (e) { onTabClick("login", e); });
      tabLogin.addEventListener("keydown", onTabKeydown);
    }
    if (tabRegister) {
      tabRegister.addEventListener("click", function (e) { onTabClick("register", e); });
      tabRegister.addEventListener("keydown", onTabKeydown);
    }

    // Intercept ONLY explicit same-origin Auth Card navigation links ([data-auth-nav])
    // NEVER intercepts Google OAuth anchors, Back button, or external links.
    var inPlaceNavLinks = doc.querySelectorAll ? doc.querySelectorAll("[data-auth-nav]") : [];
    for (var ni = 0; ni < inPlaceNavLinks.length; ni++) {
      (function (linkEl) {
        linkEl.addEventListener("click", function (event) {
          if (!isUnmodifiedPrimaryClick(event)) {
            return;
          }
          var targetMode = linkEl.getAttribute("data-auth-nav");
          if (!targetMode || !canRenderModeInPlace(targetMode)) {
            return;
          }
          event.preventDefault();
          var targetHref = targetMode === "login"
            ? resolveCanonicalHrefForMode("login")
            : linkEl.getAttribute("href");
          applyAuthMode(targetMode, {
            updateHistory: true,
            href: targetHref,
            focusView: true
          });
        });
      })(inPlaceNavLinks[ni]);
    }

    win.addEventListener("popstate", function (event) {
      var modeFromState = event && event.state && event.state.authMode;
      var modeFromPath = resolveModeFromLocation(
        win.location ? win.location.pathname : "",
        Boolean(resetValidPanel),
        Boolean(resetInvalidPanel)
      );
      var target = modeFromState && canRenderModeInPlace(modeFromState) ? modeFromState : modeFromPath;
      if (canRenderModeInPlace(target)) {
        applyAuthMode(target, { updateHistory: false, focusTab: false, focusView: false });
      }
    });

    // 3. Accessible Password Visibility Toggles
    var toggles = doc.querySelectorAll(".js-password-toggle");
    for (var t = 0; t < toggles.length; t++) {
      (function (btn) {
        btn.addEventListener("click", function () {
          var targetId = btn.getAttribute("data-target-input");
          var input = targetId ? doc.getElementById(targetId) : null;
          if (!input) return;
          var showing = input.type === "text";
          input.type = showing ? "password" : "text";
          btn.setAttribute("aria-pressed", String(!showing));
          btn.setAttribute("aria-label", showing ? "Hiện mật khẩu" : "Ẩn mật khẩu");
        });
      })(toggles[t]);
    }

    // 4. Real Registration Form Submission (POST /api/auth/register -> 201 Created -> /login?registered[&returnTo=...])
    var registerForm = doc.getElementById("registerForm");
    var displayNameInput = doc.getElementById("displayName");
    var registerPasswordInput = doc.getElementById("registerPassword");
    var displayNameWrap = doc.getElementById("registerDisplayNameWrap");
    var registerEmailWrap = doc.getElementById("registerEmailWrap");
    var registerPasswordWrap = doc.getElementById("registerPasswordWrap");
    var displayNameHint = doc.getElementById("displayNameHint");
    var registerEmailHint = doc.getElementById("registerEmailHint");
    var registerPasswordHint = doc.getElementById("registerPasswordHint");
    var registerFeedback = doc.getElementById("registerFeedback");
    var registerSubmitBtn = doc.getElementById("registerSubmitBtn");

    function setFieldError(wrap, hintEl, message) {
      if (wrap) {
        wrap.classList.toggle("is-invalid", Boolean(message));
      }
      if (hintEl) {
        hintEl.textContent = message || "";
        hintEl.classList.toggle("is-error", Boolean(message));
      }
    }

    function clearRegisterErrors() {
      setFieldError(displayNameWrap, displayNameHint, "");
      setFieldError(registerEmailWrap, registerEmailHint, "");
      setFieldError(registerPasswordWrap, registerPasswordHint, "");
      if (registerFeedback) {
        registerFeedback.hidden = true;
        registerFeedback.textContent = "";
        registerFeedback.className = "auth-feedback";
      }
    }

    function showRegisterFeedback(variant, message) {
      if (!registerFeedback) return;
      registerFeedback.className = "auth-feedback " + variant;
      registerFeedback.setAttribute("role", variant === "is-success" ? "status" : "alert");
      registerFeedback.textContent = message;
      registerFeedback.hidden = false;
    }

    if (displayNameInput) {
      displayNameInput.addEventListener("input", function () {
        setFieldError(displayNameWrap, displayNameHint, "");
      });
    }
    if (registerEmailInput) {
      registerEmailInput.addEventListener("input", function () {
        setFieldError(registerEmailWrap, registerEmailHint, "");
      });
    }
    if (registerPasswordInput) {
      registerPasswordInput.addEventListener("input", function () {
        setFieldError(registerPasswordWrap, registerPasswordHint, "");
      });
    }

    if (registerForm) {
      registerForm.addEventListener("submit", async function (event) {
        event.preventDefault();
        clearRegisterErrors();

        var check = validateRegisterPayload({
          displayName: displayNameInput ? displayNameInput.value : "",
          email: registerEmailInput ? registerEmailInput.value : "",
          password: registerPasswordInput ? registerPasswordInput.value : ""
        });

        if (!check.valid) {
          if (check.errors.displayName) setFieldError(displayNameWrap, displayNameHint, check.errors.displayName);
          if (check.errors.email) setFieldError(registerEmailWrap, registerEmailHint, check.errors.email);
          if (check.errors.password) setFieldError(registerPasswordWrap, registerPasswordHint, check.errors.password);
          var firstInvalid = check.errors.displayName
            ? displayNameInput
            : check.errors.email
              ? registerEmailInput
              : registerPasswordInput;
          if (firstInvalid && typeof firstInvalid.focus === "function") {
            firstInvalid.focus();
          }
          return;
        }

        if (registerSubmitBtn) {
          registerSubmitBtn.disabled = true;
          registerSubmitBtn.textContent = "Đang tạo tài khoản...";
        }

        try {
          var response = await win.fetch("/api/auth/register", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(check.normalized)
          });

          var body = {};
          try {
            body = await response.json();
          } catch (ignored) {
            body = {};
          }

          if (!response.ok) {
            if (Array.isArray(body.fieldErrors) && body.fieldErrors.length > 0) {
              for (var k = 0; k < body.fieldErrors.length; k++) {
                var fe = body.fieldErrors[k];
                if (fe.field === "displayName") setFieldError(displayNameWrap, displayNameHint, fe.message);
                else if (fe.field === "email") setFieldError(registerEmailWrap, registerEmailHint, fe.message);
                else if (fe.field === "password") setFieldError(registerPasswordWrap, registerPasswordHint, fe.message);
              }
            }
            var fallbackMsg = response.status === 409
              ? "Email này đã được sử dụng. Vui lòng đăng nhập hoặc dùng email khác."
              : "Không thể tạo tài khoản. Vui lòng kiểm tra lại thông tin.";
            showRegisterFeedback("is-error", body.message || fallbackMsg);
            if (registerSubmitBtn) {
              registerSubmitBtn.disabled = false;
              registerSubmitBtn.textContent = "Tạo tài khoản";
            }
            return;
          }

          showRegisterFeedback(
            "is-success",
            "Tạo tài khoản thành công! Đang chuyển đến trang đăng nhập..."
          );

          win.setTimeout(function () {
            win.location.href = resolveRegistrationSuccessRedirect(win);
          }, 1200);
        } catch (networkErr) {
          showRegisterFeedback(
            "is-error",
            "Không thể kết nối tới máy chủ. Vui lòng thử lại sau."
          );
          if (registerSubmitBtn) {
            registerSubmitBtn.disabled = false;
            registerSubmitBtn.textContent = "Tạo tài khoản";
          }
        }
      });
    }

    // 4b. Recovery Forms: Forgot Password & Reset Password (Real Native POST + Accessible Validation + Submit Guard)
    var forgotForm = doc.getElementById("forgotForm");
    var forgotEmailWrap = doc.getElementById("forgotEmailWrap");
    var forgotEmailHint = doc.getElementById("forgotEmailHint");
    var forgotSubmitBtn = doc.getElementById("forgotSubmitBtn");
    var forgotSubmitting = false;

    if (forgotEmailInput) {
      forgotEmailInput.addEventListener("input", function () {
        setFieldError(forgotEmailWrap, forgotEmailHint, "");
        if (typeof forgotEmailInput.removeAttribute === "function") {
          forgotEmailInput.removeAttribute("aria-invalid");
        }
      });
    }

    if (forgotForm) {
      forgotForm.addEventListener("submit", function (event) {
        if (forgotSubmitting) {
          event.preventDefault();
          return;
        }
        var check = validateForgotEmail(forgotEmailInput ? forgotEmailInput.value : "");
        if (!check.valid) {
          event.preventDefault();
          setFieldError(forgotEmailWrap, forgotEmailHint, check.error);
          if (forgotEmailInput && typeof forgotEmailInput.setAttribute === "function") {
            forgotEmailInput.setAttribute("aria-invalid", "true");
          }
          safeFocus(forgotEmailInput);
          return;
        }
        setFieldError(forgotEmailWrap, forgotEmailHint, "");
        if (forgotEmailInput) {
          forgotEmailInput.value = check.normalized;
          if (typeof forgotEmailInput.removeAttribute === "function") {
            forgotEmailInput.removeAttribute("aria-invalid");
          }
        }
        forgotSubmitting = true;
        saveEphemeralPrgTheme(doc, win);
        if (forgotSubmitBtn) {
          forgotSubmitBtn.disabled = true;
          forgotSubmitBtn.textContent = "Đang gửi liên kết...";
        }
      });
    }

    var resetForm = doc.getElementById("resetPasswordForm");
    var resetNewInput = doc.getElementById("resetNewPassword");
    var resetConfirmInput = doc.getElementById("resetConfirmPassword");
    var resetNewWrap = doc.getElementById("resetNewPasswordWrap");
    var resetConfirmWrap = doc.getElementById("resetConfirmPasswordWrap");
    var resetNewHint = doc.getElementById("resetNewPasswordHint");
    var resetConfirmHint = doc.getElementById("resetConfirmPasswordHint");
    var resetClientFeedback = doc.getElementById("resetClientFeedback");
    var resetAlertStack = doc.getElementById("resetAlertStack");
    var resetServerError = doc.getElementById("resetServerError");
    var resetSubmitBtn = doc.getElementById("resetSubmitBtn");
    var resetSubmitting = false;

    function clearResetClientErrors() {
      setFieldError(resetNewWrap, resetNewHint, "");
      setFieldError(resetConfirmWrap, resetConfirmHint, "");
      if (resetNewInput && typeof resetNewInput.removeAttribute === "function") {
        resetNewInput.removeAttribute("aria-invalid");
      }
      if (resetConfirmInput && typeof resetConfirmInput.removeAttribute === "function") {
        resetConfirmInput.removeAttribute("aria-invalid");
      }
      if (resetClientFeedback) {
        resetClientFeedback.hidden = true;
        resetClientFeedback.textContent = "";
      }
      if (resetAlertStack) {
        resetAlertStack.hidden = !Boolean(resetServerError);
      }
    }

    if (resetNewInput) {
      resetNewInput.addEventListener("input", function () {
        setFieldError(resetNewWrap, resetNewHint, "");
        if (typeof resetNewInput.removeAttribute === "function") {
          resetNewInput.removeAttribute("aria-invalid");
        }
      });
    }
    if (resetConfirmInput) {
      resetConfirmInput.addEventListener("input", function () {
        setFieldError(resetConfirmWrap, resetConfirmHint, "");
        if (typeof resetConfirmInput.removeAttribute === "function") {
          resetConfirmInput.removeAttribute("aria-invalid");
        }
      });
    }

    if (resetForm) {
      resetForm.addEventListener("submit", function (event) {
        if (resetSubmitting) {
          event.preventDefault();
          return;
        }
        clearResetClientErrors();
        var check = validateResetPasswordPayload({
          newPassword: resetNewInput ? resetNewInput.value : "",
          confirmPassword: resetConfirmInput ? resetConfirmInput.value : ""
        });
        if (!check.valid) {
          event.preventDefault();
          if (check.errors.newPassword) {
            setFieldError(resetNewWrap, resetNewHint, check.errors.newPassword);
            if (resetNewInput && typeof resetNewInput.setAttribute === "function") {
              resetNewInput.setAttribute("aria-invalid", "true");
            }
          }
          if (check.errors.confirmPassword) {
            setFieldError(resetConfirmWrap, resetConfirmHint, check.errors.confirmPassword);
            if (resetConfirmInput && typeof resetConfirmInput.setAttribute === "function") {
              resetConfirmInput.setAttribute("aria-invalid", "true");
            }
          }
          var summaryMsg = check.errors.newPassword || check.errors.confirmPassword || "";
          if (resetClientFeedback && summaryMsg) {
            resetClientFeedback.textContent = summaryMsg;
            resetClientFeedback.hidden = false;
            if (resetAlertStack) {
              resetAlertStack.hidden = false;
            }
          }
          safeFocus(check.errors.newPassword ? resetNewInput : resetConfirmInput);
          return;
        }
        resetSubmitting = true;
        saveEphemeralPrgTheme(doc, win);
        if (resetSubmitBtn) {
          resetSubmitBtn.disabled = true;
          resetSubmitBtn.textContent = "Đang đặt lại mật khẩu...";
        }
      });
    }

    if (typeof win.addEventListener === "function") {
      win.addEventListener("pageshow", function () {
        forgotSubmitting = false;
        resetSubmitting = false;
        if (forgotSubmitBtn) {
          forgotSubmitBtn.disabled = false;
          forgotSubmitBtn.textContent = "Gửi liên kết đặt lại mật khẩu";
        }
        if (resetSubmitBtn) {
          resetSubmitBtn.disabled = false;
          resetSubmitBtn.textContent = "Đặt lại mật khẩu";
        }
      });
    }

    // 5. Living Still-Life Motion Bootstrap (Idempotent — supports both fresh SSR script tag and cached live templates)
    if (win.KiemLai && win.KiemLai.AuthMotion && typeof win.KiemLai.AuthMotion.initAuthMotion === "function") {
      win.KiemLai.AuthMotion.initAuthMotion(doc, win);
    } else if (
      typeof doc.createElement === "function" &&
      doc.body &&
      doc.getElementById("stillLifeStage") &&
      !doc.getElementById("klAuthMotionScript")
    ) {
      var motionScript = doc.createElement("script");
      motionScript.id = "klAuthMotionScript";
      motionScript.src = "/js/identity/auth-motion.js";
      motionScript.defer = true;
      doc.body.appendChild(motionScript);
    }

    return {
      getMode: function () { return currentMode; },
      getEffectiveTheme: function () { return resolveEffectiveAuthTheme(doc); },
      setLocalAuthTheme: function (theme) { return setLocalAuthTheme(doc, theme); },
      toggleLocalAuthTheme: function () { return toggleLocalAuthTheme(doc, win); },
      applyAuthMode: applyAuthMode,
      syncStaticArtworkForTheme: function () { return syncStaticArtworkForTheme(doc); }
    };
  }

  return {
    validateRegisterPayload: validateRegisterPayload,
    validateForgotEmail: validateForgotEmail,
    validateResetPasswordPayload: validateResetPasswordPayload,
    saveEphemeralPrgTheme: saveEphemeralPrgTheme,
    resolveModeFromLocation: resolveModeFromLocation,
    resolveEffectiveAuthTheme: resolveEffectiveAuthTheme,
    resolveIntendedAuthTheme: resolveIntendedAuthTheme,
    syncThemeSwitcherUi: syncThemeSwitcherUi,
    setLocalAuthTheme: setLocalAuthTheme,
    toggleLocalAuthTheme: toggleLocalAuthTheme,
    syncStaticArtworkForTheme: syncStaticArtworkForTheme,
    ensureBrandGroupedWithCard: ensureBrandGroupedWithCard,
    resolveRegistrationSuccessRedirect: resolveRegistrationSuccessRedirect,
    initAuthPage: initAuthPage
  };
});
