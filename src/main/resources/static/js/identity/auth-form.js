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

    // 2. Unified Canonical Route Tab Switching (Preserves returnTo, Zero Artwork Movement, Real History)
    var tabsContainer = doc.getElementById("authEditorialTabs");
    var tabLogin = doc.getElementById("tabLogin");
    var tabRegister = doc.getElementById("tabRegister");
    var loginPanel = doc.getElementById("loginFormPanel");
    var registerPanel = doc.getElementById("registerFormPanel");
    var loginEmailInput = doc.getElementById("username");
    var registerEmailInput = doc.getElementById("registerEmail");

    var currentMode = shell.getAttribute("data-initial-mode") === "register" ? "register" : "login";

    function applyAuthMode(nextMode, options) {
      var opts = options || {};
      var mode = nextMode === "register" ? "register" : "login";
      var isRegister = mode === "register";

      // Carry over non-secret typed Email if target field is empty (NEVER copy passwords)
      if (isRegister && loginEmailInput && registerEmailInput) {
        if (!registerEmailInput.value.trim() && loginEmailInput.value.trim()) {
          registerEmailInput.value = loginEmailInput.value.trim();
        }
      } else if (!isRegister && loginEmailInput && registerEmailInput) {
        if (!loginEmailInput.value.trim() && registerEmailInput.value.trim()) {
          loginEmailInput.value = registerEmailInput.value.trim();
        }
      }

      currentMode = mode;
      if (tabsContainer) {
        tabsContainer.setAttribute("data-active-tab", mode);
      }

      if (tabLogin) {
        tabLogin.classList.toggle("is-active", !isRegister);
        tabLogin.setAttribute("aria-selected", String(!isRegister));
        tabLogin.setAttribute("tabindex", isRegister ? "-1" : "0");
      }
      if (tabRegister) {
        tabRegister.classList.toggle("is-active", isRegister);
        tabRegister.setAttribute("aria-selected", String(isRegister));
        tabRegister.setAttribute("tabindex", isRegister ? "0" : "-1");
      }
      if (loginPanel) {
        loginPanel.hidden = isRegister;
      }
      if (registerPanel) {
        registerPanel.hidden = !isRegister;
      }

      doc.title = isRegister ? "Tạo tài khoản — KiemLaiUni" : "Đăng nhập — KiemLaiUni";

      if (opts.updateHistory && win.history && typeof win.history.pushState === "function") {
        var targetTab = isRegister ? tabRegister : tabLogin;
        var targetHref = targetTab && targetTab.getAttribute("href");
        if (targetHref && win.location.pathname + win.location.search !== targetHref) {
          win.history.pushState({ authMode: mode }, "", targetHref);
        }
      }

      if (opts.focusTab) {
        var focusTarget = isRegister ? tabRegister : tabLogin;
        if (focusTarget && typeof focusTarget.focus === "function") {
          focusTarget.focus();
        }
      }

      if (typeof win.dispatchEvent === "function" && typeof win.CustomEvent === "function") {
        win.dispatchEvent(new win.CustomEvent("kl:auth-mode-change", { detail: { mode: mode } }));
      }
    }

    function onTabClick(targetMode, event) {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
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

    win.addEventListener("popstate", function (event) {
      var modeFromState = event && event.state && event.state.authMode;
      var modeFromPath = win.location && win.location.pathname && win.location.pathname.indexOf("/register") === 0 ? "register" : "login";
      applyAuthMode(modeFromState || modeFromPath, { updateHistory: false, focusTab: false });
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
