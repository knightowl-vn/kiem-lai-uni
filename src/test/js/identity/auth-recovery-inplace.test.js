const { describe, test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

const AuthForm = require('../../../main/resources/static/js/identity/auth-form.js');
const AuthMotion = require('../../../main/resources/static/js/identity/auth-motion.js');

const REPO_ROOT = path.resolve(__dirname, '../../../..');

function createIntegratedAuthEnv(opts = {}) {
    const initialMode = opts.initialMode || 'login';
    const initialTheme = opts.initialTheme || 'dark';
    const initialPath = opts.initialPath || (
        initialMode === 'forgot' ? '/forgot-password'
            : initialMode === 'register' ? '/register'
                : (initialMode === 'reset-valid' || initialMode === 'reset-invalid') ? '/reset-password'
                    : '/login'
    );
    const initialSearch = opts.initialSearch || '';
    const returnToQuery = opts.returnTo ? `?returnTo=${encodeURIComponent(opts.returnTo)}` : '';

    let reducedMotion = Boolean(opts.reducedMotion);
    let nowMs = 0;
    let nextRafId = 1;
    let maxConcurrentRaf = 0;
    const rafQueue = new Map();
    const timers = new Map();
    let nextTimerId = 1;
    const imageRequests = [];
    const passwordListeners = [];
    const docListeners = new Map();
    const winListeners = new Map();
    const historyEntries = [{ state: null, url: initialPath + initialSearch }];
    let historyIndex = 0;
    let storageWrites = 0;
    const localStorageMap = new Map([['kiemlai-theme', initialTheme]]);
    const sessionStorageMap = new Map();

    const makeStyle = () => {
        const props = new Map();
        return new Proxy(
            {
                setProperty(k, v) { props.set(k, String(v)); },
                removeProperty(k) { props.delete(k); },
                getPropertyValue(k) { return props.get(k) || ''; }
            },
            {
                get(t, p) { return p in t ? t[p] : (props.get(String(p)) || ''); },
                set(t, p, v) { if (p in t) t[p] = v; else props.set(String(p), String(v)); return true; }
            }
        );
    };

    const makeCtx = () => {
        const noop = () => {};
        const grad = { addColorStop: noop };
        return {
            save: noop, restore: noop, clearRect: noop, fillRect: noop, strokeRect: noop,
            beginPath: noop, closePath: noop, moveTo: noop, lineTo: noop, bezierCurveTo: noop, quadraticCurveTo: noop,
            arc: noop, ellipse: noop, clip: noop, fill: noop, stroke: noop, translate: noop,
            rotate: noop, scale: noop, transform: noop, drawImage: noop, setLineDash: noop,
            createLinearGradient: () => grad, createRadialGradient: () => grad,
            globalAlpha: 1, globalCompositeOperation: 'source-over', fillStyle: '', strokeStyle: '',
            lineWidth: 1, lineCap: 'butt', lineJoin: 'miter', shadowColor: '', shadowBlur: 0
        };
    };

    const byId = Object.create(null);
    const allElements = [];

    const makeElement = (tag, id = '', className = '') => {
        const attrs = new Map();
        const classes = new Set(className ? className.split(/\s+/).filter(Boolean) : []);
        const listeners = new Map();
        const el = {
            tagName: tag.toUpperCase(),
            id,
            className,
            dataset: {},
            style: makeStyle(),
            parentNode: null,
            children: [],
            value: '',
            type: tag === 'input' ? 'text' : '',
            textContent: '',
            disabled: false,
            hidden: false,
            width: 0,
            height: 0,
            offsetWidth: 416,
            complete: false,
            naturalWidth: 0,
            decoding: 'async',
            classList: {
                add(c) { classes.add(c); },
                remove(c) { classes.delete(c); },
                contains(c) { return classes.has(c); },
                toggle(c, f) { if (f === undefined ? !classes.has(c) : f) classes.add(c); else classes.delete(c); }
            },
            getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
            setAttribute(k, v) { attrs.set(k, String(v)); },
            removeAttribute(k) { attrs.delete(k); },
            hasAttribute(k) { return attrs.has(k); },
            addEventListener(type, fn) {
                if (!listeners.has(type)) listeners.set(type, []);
                listeners.get(type).push(fn);
                if (id === 'resetNewPassword' || id === 'resetConfirmPassword') {
                    passwordListeners.push({ id, type });
                }
            },
            removeEventListener(type, fn) {
                if (!listeners.has(type)) return;
                listeners.set(type, listeners.get(type).filter((f) => f !== fn));
            },
            dispatch(type, evt = {}) {
                const eventObj = Object.assign({
                    type,
                    button: 0,
                    metaKey: false,
                    ctrlKey: false,
                    shiftKey: false,
                    altKey: false,
                    defaultPrevented: false,
                    preventDefault() { this.defaultPrevented = true; }
                }, evt);
                (listeners.get(type) || []).slice().forEach((fn) => fn(eventObj));
                return eventObj;
            },
            focus() { doc.activeElement = el; },
            appendChild(child) {
                if (child.parentNode) child.parentNode.removeChild(child);
                child.parentNode = el;
                el.children.push(child);
                return child;
            },
            insertBefore(child, ref) {
                if (child.parentNode) child.parentNode.removeChild(child);
                child.parentNode = el;
                const idx = el.children.indexOf(ref);
                if (idx >= 0) el.children.splice(idx, 0, child);
                else el.children.push(child);
                return child;
            },
            removeChild(child) {
                const idx = el.children.indexOf(child);
                if (idx >= 0) el.children.splice(idx, 1);
                child.parentNode = null;
                return child;
            },
            contains(target) {
                return el === target || el.children.some((c) => c.contains(target));
            },
            get nextSibling() {
                if (!el.parentNode) return null;
                const i = el.parentNode.children.indexOf(el);
                return i >= 0 && i + 1 < el.parentNode.children.length ? el.parentNode.children[i + 1] : null;
            },
            get firstChild() { return el.children[0] || null; },
            querySelector(sel) { return el.querySelectorAll(sel)[0] || null; },
            querySelectorAll(sel) {
                const out = [];
                const walk = (node) => {
                    for (const c of node.children) {
                        if (matchesSel(c, sel)) out.push(c);
                        walk(c);
                    }
                };
                walk(el);
                return out;
            },
            getContext: tag === 'canvas' ? () => makeCtx() : undefined
        };

        if (tag === 'img') {
            let _src = '';
            Object.defineProperty(el, 'src', {
                get() { return _src; },
                set(v) {
                    _src = String(v);
                    attrs.set('src', _src);
                    imageRequests.push(_src);
                    el.complete = true;
                    el.naturalWidth = 512;
                    el.width = 512;
                    el.height = 362;
                    if (typeof el.onload === 'function') el.onload();
                    el.dispatch('load');
                }
            });
            el.decode = () => Promise.resolve();
        }

        if (id) byId[id] = el;
        allElements.push(el);
        return el;
    };

    function matchesSel(node, sel) {
        if (sel.startsWith('.')) {
            const cls = sel.slice(1);
            return node.classList.contains(cls) || (node.className || '').split(/\s+/).includes(cls);
        }
        if (sel.startsWith('[') && sel.endsWith(']')) {
            const attr = sel.slice(1, -1);
            return node.hasAttribute(attr);
        }
        return false;
    }

    const rootEl = makeElement('html');
    rootEl.setAttribute('data-theme', initialTheme);
    rootEl.setAttribute('data-bs-theme', initialTheme);
    const bodyEl = makeElement('body');

    const shell = makeElement('div', 'authShell', 'auth-shell');
    shell.setAttribute('data-initial-mode', initialMode);
    const shellAtmo = makeElement('div', 'shellAtmosphere', 'shell-atmosphere');
    const topbar = makeElement('header', 'authTopbar', 'auth-topbar');
    const topbarInner = makeElement('div', '', 'auth-topbar-inner');
    const backBtn = makeElement('a', 'headerBackBtn', 'kl-shell-btn kl-back-btn');
    backBtn.setAttribute('href', opts.returnTo || '/home');
    const themeToggle = makeElement('button', 'authThemeToggle', 'kl-shell-btn kl-shell-theme-btn');
    themeToggle.setAttribute('data-auth-theme-toggle', '');
    topbarInner.appendChild(backBtn);
    topbarInner.appendChild(themeToggle);
    topbar.appendChild(topbarInner);

    const stage = makeElement('div', 'stillLifeStage', 'still-life-stage');
    const lampStack = makeElement('div', 'lampStack', 'layer-lamp-stack');
    const bookStack = makeElement('div', 'bookStack', 'layer-book-stack');
    const bookCastGroup = makeElement('g', 'bookCastGroup');
    const staticLamp = makeElement('img', 'authLampPlate', 'art-plate auth-static-plate');
    staticLamp.setAttribute('data-dark-src', AuthMotion.ASSET_PATHS.dark.lampS1);
    staticLamp.setAttribute('data-light-src', AuthMotion.ASSET_PATHS.light.lampAmbient);
    const staticBook = makeElement('img', 'authBookPlate', 'art-plate auth-static-plate');
    staticBook.setAttribute('data-dark-src', AuthMotion.ASSET_PATHS.dark.bookS1);
    staticBook.setAttribute('data-light-src', AuthMotion.ASSET_PATHS.light.bookAmbient);
    lampStack.appendChild(staticLamp);
    bookStack.appendChild(staticBook);
    [
        'layer-morning-wash', 'layer-morning-sun', 'layer-tabletop-emergence',
        'layer-tabletop-rear', 'layer-radiance', 'layer-pool-outer', 'layer-pool-beam',
        'layer-lamp-shadows', 'layer-lamp-shadows-day', 'layer-edge-dissolve-mobile'
    ].forEach((c) => stage.appendChild(makeElement('div', '', c)));
    stage.appendChild(lampStack);
    stage.appendChild(bookStack);

    const workspacePane = makeElement('section', '', 'auth-workspace-pane');
    const pageHeading = makeElement('h1', 'auth-page-heading', 'sr-only');
    const brandSlot = makeElement('div', '', 'auth-brand-slot');
    const brandHeader = makeElement('div', 'authBrandHeader', 'auth-brand-header');
    const brandMark = makeElement('span', 'authBrandMark', 'auth-brand-mark');
    const brandName = makeElement('span', 'authBrandName', 'auth-brand-name');
    brandHeader.appendChild(brandMark);
    brandHeader.appendChild(brandName);
    brandSlot.appendChild(brandHeader);

    const workspaceInner = makeElement('div', '', 'auth-workspace-inner');
    const card = makeElement('div', 'authCardUnified', 'auth-card-unified');
    card.setAttribute('data-card-mode', initialMode);

    const recoveryHeaderBar = makeElement('div', 'authRecoveryHeaderBar', 'auth-recovery-header');
    recoveryHeaderBar.hidden = (initialMode === 'login' || initialMode === 'register');
    const recoveryTitle = makeElement('h2', 'authRecoveryTitle', 'auth-recovery-title');
    recoveryHeaderBar.appendChild(recoveryTitle);

    let tabs = null, tabLogin = null, tabRegister = null;
    let loginPanel = null, registerPanel = null, forgotPanel = null;
    let loginEmail = null, registerEmail = null, forgotEmail = null;
    let forgotLink = null, forgotBackLink = null, googleLoginLink = null;
    let forgotForm = null, forgotSubmitBtn = null, forgotEmailWrap = null, forgotEmailHint = null;
    let forgotConfirmationState = null, forgotFormDesc = null, forgotFormFooter = null, forgotAcceptedBackToLoginBtn = null;
    let resetValidPanel = null, resetInvalidPanel = null;
    let resetForm = null, resetNewInput = null, resetConfirmInput = null, resetSubmitBtn = null;
    let resetNewWrap = null, resetConfirmWrap = null, resetNewHint = null, resetConfirmHint = null;
    let resetClientFeedback = null, resetAlertStack = null;
    let resetInvalidRequestNewLink = null, resetInvalidBackToLoginLink = null;

    if (initialMode !== 'reset-valid') {
        tabs = makeElement('div', 'authEditorialTabs', 'auth-editorial-tabs');
        tabs.setAttribute('data-active-tab', initialMode === 'register' ? 'register' : 'login');
        tabs.hidden = (initialMode !== 'login' && initialMode !== 'register');
        tabLogin = makeElement('a', 'tabLogin', 'editorial-tab');
        tabLogin.setAttribute('href', '/login' + returnToQuery);
        tabRegister = makeElement('a', 'tabRegister', 'editorial-tab');
        tabRegister.setAttribute('href', '/register' + returnToQuery);
        tabs.appendChild(tabLogin);
        tabs.appendChild(tabRegister);
        card.appendChild(tabs);
    }

    card.appendChild(recoveryHeaderBar);

    if (initialMode !== 'reset-valid') {
        loginPanel = makeElement('div', 'loginFormPanel');
        loginPanel.hidden = initialMode !== 'login';
        loginEmail = makeElement('input', 'username', 'field-input');
        const loginPw = makeElement('input', 'loginPassword', 'field-input');
        loginPw.type = 'password';
        forgotLink = makeElement('a', 'forgotPasswordLink', 'forgot-link');
        forgotLink.setAttribute('href', '/forgot-password');
        forgotLink.setAttribute('data-auth-nav', 'forgot');
        googleLoginLink = makeElement('a', 'googleLoginLink', 'oauth-btn');
        googleLoginLink.setAttribute('href', '/oauth2/authorization/google' + returnToQuery);
        loginPanel.appendChild(loginEmail);
        loginPanel.appendChild(loginPw);
        loginPanel.appendChild(forgotLink);
        loginPanel.appendChild(googleLoginLink);

        registerPanel = makeElement('div', 'registerFormPanel');
        registerPanel.hidden = initialMode !== 'register';
        const displayName = makeElement('input', 'displayName', 'field-input');
        registerEmail = makeElement('input', 'registerEmail', 'field-input');
        const registerPw = makeElement('input', 'registerPassword', 'field-input');
        registerPw.type = 'password';
        registerPanel.appendChild(displayName);
        registerPanel.appendChild(registerEmail);
        registerPanel.appendChild(registerPw);

        forgotPanel = makeElement('div', 'forgotFormPanel', 'auth-recovery-panel');
        const forgotAccepted = Boolean(initialMode === 'forgot' && opts.forgotAccepted);
        forgotPanel.setAttribute('data-forgot-state', forgotAccepted ? 'accepted' : 'form');
        forgotPanel.hidden = initialMode !== 'forgot';
        if (forgotAccepted) {
            recoveryTitle.textContent = 'Kiểm tra hộp thư của bạn';
            forgotConfirmationState = makeElement('div', 'forgotConfirmationState', 'auth-recovery-confirmation');
            forgotAcceptedBackToLoginBtn = makeElement('a', 'forgotAcceptedBackToLoginBtn', 'primary-cta auth-cta-link');
            forgotAcceptedBackToLoginBtn.setAttribute('href', '/login' + returnToQuery);
            forgotAcceptedBackToLoginBtn.setAttribute('data-auth-nav', 'login');
            forgotAcceptedBackToLoginBtn.textContent = 'Về trang đăng nhập';
            forgotConfirmationState.appendChild(forgotAcceptedBackToLoginBtn);
            forgotPanel.appendChild(forgotConfirmationState);
        }
        forgotFormDesc = makeElement('p', 'forgotFormDesc', 'auth-recovery-desc');
        forgotFormDesc.hidden = forgotAccepted;
        forgotForm = makeElement('form', 'forgotForm', 'auth-form');
        forgotForm.hidden = forgotAccepted;
        forgotEmailWrap = makeElement('div', 'forgotEmailWrap', 'input-wrap');
        forgotEmail = makeElement('input', 'forgotEmail', 'field-input');
        forgotEmailWrap.appendChild(forgotEmail);
        forgotEmailHint = makeElement('p', 'forgotEmailHint', 'field-hint');
        forgotSubmitBtn = makeElement('button', 'forgotSubmitBtn', 'primary-cta');
        forgotSubmitBtn.textContent = 'Gửi liên kết đặt lại mật khẩu';
        forgotForm.appendChild(forgotEmailWrap);
        forgotForm.appendChild(forgotEmailHint);
        forgotForm.appendChild(forgotSubmitBtn);
        forgotFormFooter = makeElement('div', 'forgotFormFooter', 'auth-recovery-footer');
        forgotFormFooter.hidden = forgotAccepted;
        forgotBackLink = makeElement('a', 'forgotBackToLoginLink', 'auth-recovery-back-link');
        forgotBackLink.setAttribute('href', '/login' + returnToQuery);
        forgotBackLink.setAttribute('data-auth-nav', 'login');
        forgotFormFooter.appendChild(forgotBackLink);
        forgotPanel.appendChild(forgotFormDesc);
        forgotPanel.appendChild(forgotForm);
        forgotPanel.appendChild(forgotFormFooter);

        card.appendChild(loginPanel);
        card.appendChild(registerPanel);
        card.appendChild(forgotPanel);
    }

    if (initialMode === 'reset-valid') {
        resetValidPanel = makeElement('div', 'resetValidPanel', 'auth-recovery-panel');
        resetAlertStack = makeElement('div', 'resetAlertStack', 'auth-alert-stack');
        resetAlertStack.hidden = true;
        resetClientFeedback = makeElement('div', 'resetClientFeedback', 'auth-feedback is-error');
        resetClientFeedback.hidden = true;
        resetAlertStack.appendChild(resetClientFeedback);
        resetForm = makeElement('form', 'resetPasswordForm', 'auth-form');
        resetNewWrap = makeElement('div', 'resetNewPasswordWrap', 'input-wrap');
        resetNewInput = makeElement('input', 'resetNewPassword', 'field-input');
        resetNewInput.type = 'password';
        resetNewWrap.appendChild(resetNewInput);
        resetNewHint = makeElement('p', 'resetNewPasswordHint', 'field-hint');
        resetConfirmWrap = makeElement('div', 'resetConfirmPasswordWrap', 'input-wrap');
        resetConfirmInput = makeElement('input', 'resetConfirmPassword', 'field-input');
        resetConfirmInput.type = 'password';
        resetConfirmWrap.appendChild(resetConfirmInput);
        resetConfirmHint = makeElement('p', 'resetConfirmPasswordHint', 'field-hint');
        resetSubmitBtn = makeElement('button', 'resetSubmitBtn', 'primary-cta');
        resetSubmitBtn.textContent = 'Đặt lại mật khẩu';
        resetForm.appendChild(resetNewWrap);
        resetForm.appendChild(resetNewHint);
        resetForm.appendChild(resetConfirmWrap);
        resetForm.appendChild(resetConfirmHint);
        resetForm.appendChild(resetSubmitBtn);
        resetValidPanel.appendChild(resetAlertStack);
        resetValidPanel.appendChild(resetForm);
        card.appendChild(resetValidPanel);
    }

    if (initialMode === 'reset-invalid') {
        resetInvalidPanel = makeElement('div', 'resetInvalidPanel', 'auth-recovery-panel');
        resetInvalidRequestNewLink = makeElement('a', 'resetInvalidRequestNewLink', 'primary-cta auth-cta-link');
        resetInvalidRequestNewLink.setAttribute('href', '/forgot-password');
        resetInvalidRequestNewLink.setAttribute('data-auth-nav', 'forgot');
        resetInvalidBackToLoginLink = makeElement('a', 'resetInvalidBackToLoginLink', 'auth-recovery-back-link');
        resetInvalidBackToLoginLink.setAttribute('href', '/login');
        resetInvalidBackToLoginLink.setAttribute('data-auth-nav', 'login');
        resetInvalidPanel.appendChild(resetInvalidRequestNewLink);
        resetInvalidPanel.appendChild(resetInvalidBackToLoginLink);
        card.appendChild(resetInvalidPanel);
    }

    workspaceInner.appendChild(card);
    workspacePane.appendChild(pageHeading);
    workspacePane.appendChild(brandSlot);
    workspacePane.appendChild(workspaceInner);

    shell.appendChild(shellAtmo);
    shell.appendChild(topbar);
    shell.appendChild(stage);
    shell.appendChild(workspacePane);
    bodyEl.appendChild(shell);

    const doc = {
        title: 'Đăng nhập — KiemLaiUni',
        documentElement: rootEl,
        body: bodyEl,
        visibilityState: 'visible',
        activeElement: null,
        getElementById: (id) => byId[id] || null,
        createElement: (tag) => makeElement(tag),
        querySelector: (sel) => bodyEl.querySelector(sel),
        querySelectorAll: (sel) => allElements.filter((el) => matchesSel(el, sel)),
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            if (!docListeners.has(type)) return;
            docListeners.set(type, docListeners.get(type).filter((f) => f !== fn));
        }
    };

    function parseUrl(u) {
        const parsed = new URL(u, 'http://localhost:8080');
        return { pathname: parsed.pathname, search: parsed.search };
    }

    const win = {
        innerWidth: 1440,
        innerHeight: 900,
        navigator: { connection: { saveData: false } },
        Image: function MockImage() { return makeElement('img'); },
        KiemLai: { AuthMotion },
        CustomEvent: function CustomEvent(type, init) {
            this.type = type;
            this.detail = init ? init.detail : null;
        },
        location: {
            origin: 'http://localhost:8080',
            get pathname() { return parseUrl(historyEntries[historyIndex].url).pathname; },
            get search() { return parseUrl(historyEntries[historyIndex].url).search; }
        },
        history: {
            pushState(state, _title, url) {
                historyEntries.splice(historyIndex + 1);
                historyEntries.push({ state, url });
                historyIndex = historyEntries.length - 1;
            },
            back() {
                if (historyIndex > 0) {
                    historyIndex -= 1;
                    win.dispatchEvent({ type: 'popstate', state: historyEntries[historyIndex].state });
                }
            },
            forward() {
                if (historyIndex + 1 < historyEntries.length) {
                    historyIndex += 1;
                    win.dispatchEvent({ type: 'popstate', state: historyEntries[historyIndex].state });
                }
            }
        },
        localStorage: {
            getItem: (k) => (localStorageMap.has(k) ? localStorageMap.get(k) : null),
            setItem: (k, v) => { storageWrites += 1; localStorageMap.set(k, String(v)); }
        },
        sessionStorage: {
            getItem: (k) => (sessionStorageMap.has(k) ? sessionStorageMap.get(k) : null),
            setItem: (k, v) => { sessionStorageMap.set(k, String(v)); },
            removeItem: (k) => { sessionStorageMap.delete(k); }
        },
        matchMedia: () => ({
            get matches() { return reducedMotion; },
            addEventListener() {},
            removeEventListener() {}
        }),
        requestAnimationFrame(cb) {
            const id = nextRafId++;
            rafQueue.set(id, cb);
            if (rafQueue.size > maxConcurrentRaf) maxConcurrentRaf = rafQueue.size;
            return id;
        },
        cancelAnimationFrame(id) { rafQueue.delete(id); },
        setTimeout(fn, ms) {
            const id = nextTimerId++;
            timers.set(id, { fn, at: nowMs + (ms || 0) });
            return id;
        },
        clearTimeout(id) { timers.delete(id); },
        addEventListener(type, fn) {
            if (!winListeners.has(type)) winListeners.set(type, []);
            winListeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            if (!winListeners.has(type)) return;
            winListeners.set(type, winListeners.get(type).filter((f) => f !== fn));
        },
        dispatchEvent(evt) {
            (winListeners.get(evt.type) || []).slice().forEach((fn) => fn(evt));
        }
    };

    function stepFrames(count, stepMs = 40) {
        for (let i = 0; i < count; i++) {
            nowMs += stepMs;
            for (const [tid, t] of Array.from(timers.entries())) {
                if (t.at <= nowMs) {
                    timers.delete(tid);
                    t.fn();
                }
            }
            const pending = Array.from(rafQueue.entries());
            rafQueue.clear();
            for (const [, cb] of pending) cb(nowMs);
        }
    }

    function flushMicrotasks() {
        return new Promise((resolve) => setImmediate(resolve));
    }

    const motionCtrl = AuthMotion.initAuthMotion(doc, win);
    win.KiemLai.AuthMotion = Object.assign({}, AuthMotion, {
        initAuthMotion: () => motionCtrl,
        requestThemeTransition: (next) => motionCtrl.requestThemeTransition(next)
    });
    const formCtrl = AuthForm.initAuthPage(doc, win);

    return {
        doc, win, rootEl, shell, stage, lampStack, bookStack, card,
        tabs, tabLogin, tabRegister, recoveryHeaderBar, recoveryTitle,
        loginPanel, registerPanel, forgotPanel, resetValidPanel, resetInvalidPanel,
        loginEmail, registerEmail, forgotEmail, forgotLink, forgotBackLink, googleLoginLink,
        forgotForm, forgotSubmitBtn, forgotEmailHint,
        forgotConfirmationState, forgotFormDesc, forgotFormFooter, forgotAcceptedBackToLoginBtn,
        resetForm, resetNewInput, resetConfirmInput, resetSubmitBtn, resetNewHint, resetConfirmHint, resetClientFeedback,
        resetInvalidRequestNewLink, resetInvalidBackToLoginLink,
        motionCtrl, formCtrl,
        historyEntries,
        getHistoryIndex: () => historyIndex,
        getMaxConcurrentRaf: () => maxConcurrentRaf,
        getStorageWrites: () => storageWrites,
        localStorageMap,
        sessionStorageMap,
        imageRequests,
        passwordListeners,
        stepFrames,
        flushMicrotasks
    };
}

describe('AUTH-RECOVERY-INPLACE01 In-Place Recovery Navigation, Continuity & Validation Tests', () => {
    test('1. Login -> Forgot -> Login switches Card & URL in-place with identical DOM nodes, persistent motion, single rAF, focus management, and zero theme reset', () => {
        const env = createIntegratedAuthEnv({ initialMode: 'login', initialTheme: 'dark', returnTo: '/wiki/tran-binh-an' });
        env.stepFrames(80, 40); // Settle Dark ignition to lit S1

        const beforeShell = env.shell;
        const beforeStage = env.stage;
        const beforeLamp = env.lampStack;
        const beforeBook = env.bookStack;
        const beforeCard = env.card;
        const beforeCanvases = env.stage.querySelectorAll('canvas');
        const beforeSnap = env.motionCtrl.getSnapshot();
        const beforeImgReqCount = env.imageRequests.length;

        // Type non-secret email on Login before clicking Forgot Password
        env.loginEmail.value = 'tranbinhan@kiemlai.vn';

        // Click "Quên mật khẩu?"
        const clickToForgot = env.forgotLink.dispatch('click');
        assert.strictEqual(clickToForgot.defaultPrevented, true, 'Unmodified left-click on Forgot link must switch in-place');
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.doc.title, 'Quên mật khẩu — KiemLaiUni');
        assert.strictEqual(env.formCtrl.getMode(), 'forgot');
        assert.strictEqual(env.card.getAttribute('data-card-mode'), 'forgot');
        assert.strictEqual(env.tabs.hidden, true, 'Editorial Login/Register tabs must hide in Forgot mode');
        assert.strictEqual(env.recoveryHeaderBar.hidden, false);
        assert.strictEqual(env.recoveryTitle.textContent, 'Quên mật khẩu');
        assert.strictEqual(env.loginPanel.hidden, true);
        assert.strictEqual(env.forgotPanel.hidden, false);
        assert.strictEqual(env.forgotEmail.value, 'tranbinhan@kiemlai.vn', 'Non-secret email carries over cleanly');
        assert.strictEqual(env.doc.activeElement, env.forgotEmail, 'Focus must move to Forgot Email input');

        // Zero theme reset & zero global localStorage writes
        assert.strictEqual(env.rootEl.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.rootEl.getAttribute('data-bs-theme'), 'dark');
        assert.strictEqual(env.getStorageWrites(), 0);
        assert.strictEqual(env.imageRequests.length, beforeImgReqCount, 'Switching card mode must NOT refetch scene artwork');

        // Exact DOM node identity & uninterrupted flame/motion lifecycle
        assert.strictEqual(env.doc.getElementById('authShell'), beforeShell);
        assert.strictEqual(env.doc.getElementById('stillLifeStage'), beforeStage);
        assert.strictEqual(env.doc.getElementById('lampStack'), beforeLamp);
        assert.strictEqual(env.doc.getElementById('bookStack'), beforeBook);
        assert.strictEqual(env.doc.getElementById('authCardUnified'), beforeCard);
        assert.deepStrictEqual(env.stage.querySelectorAll('canvas'), beforeCanvases);
        const afterForgotSnap = env.motionCtrl.getSnapshot();
        assert.strictEqual(afterForgotSnap.wickPhase, 'lit', 'Flame ignition must NOT restart');
        assert.strictEqual(afterForgotSnap.flameBirth, beforeSnap.flameBirth);
        assert.strictEqual(env.getMaxConcurrentRaf(), 1, 'Single-rAF invariant preserved');

        // Click "Quay lại đăng nhập" -> restores Login + preserves returnTo without reload
        const clickBackToLogin = env.forgotBackLink.dispatch('click');
        assert.strictEqual(clickBackToLogin.defaultPrevented, true);
        assert.strictEqual(env.win.location.pathname, '/login');
        assert.strictEqual(env.win.location.search, '?returnTo=%2Fwiki%2Ftran-binh-an');
        assert.strictEqual(env.doc.title, 'Đăng nhập — KiemLaiUni');
        assert.strictEqual(env.tabs.hidden, false);
        assert.strictEqual(env.recoveryHeaderBar.hidden, true);
        assert.strictEqual(env.loginPanel.hidden, false);
        assert.strictEqual(env.forgotPanel.hidden, true);
        assert.strictEqual(env.doc.activeElement, env.loginEmail);
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);

        // Browser Back -> restores Forgot without pushing duplicate history
        const histCountBeforePop = env.historyEntries.length;
        env.win.history.back();
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.formCtrl.getMode(), 'forgot');
        assert.strictEqual(env.historyEntries.length, histCountBeforePop);

        // Browser Back again -> restores original Login
        env.win.history.back();
        assert.strictEqual(env.win.location.pathname, '/login');
        assert.strictEqual(env.formCtrl.getMode(), 'login');

        // Browser Forward -> restores Forgot
        env.win.history.forward();
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.formCtrl.getMode(), 'forgot');

        // Modified clicks (Ctrl/Meta/middle-click) and Google OAuth must NEVER be intercepted
        const ctrlClick = env.forgotBackLink.dispatch('click', { ctrlKey: true });
        assert.strictEqual(ctrlClick.defaultPrevented, false);
        const oauthClick = env.googleLoginLink.dispatch('click');
        assert.strictEqual(oauthClick.defaultPrevented, false);

        env.motionCtrl.destroy();
    });

    test('2. Mid-flight Dark -> Light AND Light -> Dark cinematic transitions continue uninterrupted when switching to Forgot Password', async () => {
        const env = createIntegratedAuthEnv({ initialMode: 'login', initialTheme: 'dark' });
        env.stepFrames(80, 40); // Settle Dark

        // Start Dark -> Light cinematic transition
        env.formCtrl.toggleLocalAuthTheme();
        await env.flushMicrotasks();
        assert.strictEqual(env.motionCtrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');

        // Advance ~35% into transition, then click "Quên mật khẩu?" mid-flight
        env.stepFrames(20, 40);
        assert.strictEqual(env.motionCtrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');
        env.forgotLink.dispatch('click');

        assert.strictEqual(env.formCtrl.getMode(), 'forgot');
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.motionCtrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT', 'Mid-flight Dark->Light transition must NOT reset');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), 'dark-to-light');

        // Finish transition -> settles naturally to Light with lead leaf + ripples
        env.stepFrames(70, 40);
        const lightSnap = env.motionCtrl.getSnapshot();
        assert.strictEqual(lightSnap.transitionState, 'STABLE_LIGHT');
        assert.strictEqual(lightSnap.theme, 'light');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-theme'), 'light');
        assert.strictEqual(env.rootEl.getAttribute('data-theme'), 'dark', 'Global theme must remain untouched');
        assert.ok(lightSnap.oilLeafTouchCount >= 1, 'Lead bamboo leaf must still land cleanly');
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);

        // Now start Light -> Dark while on Forgot, then return to Login mid-flight
        env.formCtrl.toggleLocalAuthTheme();
        assert.strictEqual(env.motionCtrl.getSnapshot().transitionState, 'TRANSITION_LIGHT_TO_DARK');
        env.stepFrames(18, 40);
        env.forgotBackLink.dispatch('click');
        assert.strictEqual(env.formCtrl.getMode(), 'login');
        assert.strictEqual(env.motionCtrl.getSnapshot().transitionState, 'TRANSITION_LIGHT_TO_DARK', 'Mid-flight Light->Dark transition must NOT reset');

        env.stepFrames(70, 40);
        const darkSnap = env.motionCtrl.getSnapshot();
        assert.strictEqual(darkSnap.transitionState, 'STABLE_DARK');
        assert.strictEqual(darkSnap.wickPhase, 'lit');
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);
        assert.strictEqual(env.getStorageWrites(), 0);

        env.motionCtrl.destroy();
    });

    test('3. Direct /reset-password valid mode enforces PasswordPolicy, double-submit guard, ephemeral PRG theme handoff, and ZERO password motion listeners', () => {
        const env = createIntegratedAuthEnv({ initialMode: 'reset-valid', initialTheme: 'dark' });
        env.stepFrames(40, 40);

        // AuthMotion MUST NOT attach any listener to resetNewPassword or resetConfirmPassword
        // (Only auth-form's own input clear listener is attached — never AuthMotion!)
        const motionOnlyEnv = createIntegratedAuthEnv({ initialMode: 'reset-valid', initialTheme: 'dark' });
        // Confirm typing in reset password inputs never alters emailNonSpaceLen or interactionBrightness
        motionOnlyEnv.resetNewInput.value = 'SuperSecret123';
        motionOnlyEnv.resetConfirmInput.value = 'SuperSecret123';
        motionOnlyEnv.resetNewInput.dispatch('input');
        motionOnlyEnv.stepFrames(10, 40);
        assert.strictEqual(motionOnlyEnv.motionCtrl.getSnapshot().emailNonSpaceLen, 0, 'Reset password must NEVER feed email motion');
        motionOnlyEnv.motionCtrl.destroy();

        // Pure validation checks matching PasswordPolicy.java
        assert.strictEqual(AuthForm.validateResetPasswordPayload({ newPassword: 'short', confirmPassword: 'short' }).valid, false);
        assert.strictEqual(AuthForm.validateResetPasswordPayload({ newPassword: 'alllowercase1', confirmPassword: 'alllowercase1' }).valid, false);
        const mismatch = AuthForm.validateResetPasswordPayload({ newPassword: 'ValidPass1', confirmPassword: 'ValidPass2' });
        assert.strictEqual(mismatch.valid, false);
        assert.strictEqual(mismatch.errors.confirmPassword, 'Xác nhận mật khẩu không khớp.');
        assert.strictEqual(AuthForm.validateResetPasswordPayload({ newPassword: 'ValidPass1', confirmPassword: 'ValidPass1' }).valid, true);

        // Form client mismatch blocks submit, shows alert, focuses confirm field
        env.resetNewInput.value = 'ValidPass1';
        env.resetConfirmInput.value = 'Different2';
        const badSubmit = env.resetForm.dispatch('submit');
        assert.strictEqual(badSubmit.defaultPrevented, true);
        assert.strictEqual(env.resetConfirmHint.textContent, 'Xác nhận mật khẩu không khớp.');
        assert.strictEqual(env.resetClientFeedback.hidden, false);
        assert.strictEqual(env.doc.activeElement, env.resetConfirmInput);

        // Toggle local theme override to Light, then submit valid password -> saves ONLY ephemeral PRG theme in sessionStorage, NEVER localStorage or password/token
        env.rootEl.setAttribute('data-auth-theme', 'light');
        env.resetNewInput.value = 'ValidPass1';
        env.resetConfirmInput.value = 'ValidPass1';
        const goodSubmit = env.resetForm.dispatch('submit');
        assert.strictEqual(goodSubmit.defaultPrevented, false, 'Valid submit must allow native POST /reset-password');
        assert.strictEqual(env.resetSubmitBtn.disabled, true, 'Double-submit guard disables submit CTA');
        assert.strictEqual(env.getStorageWrites(), 0, 'Global localStorage must NEVER mutate');

        const rawPrg = env.sessionStorageMap.get('kl_auth_prg_theme');
        assert.ok(rawPrg, 'Ephemeral tab-scoped PRG theme must be saved when page-scoped override is active');
        const parsedPrg = JSON.parse(rawPrg);
        assert.strictEqual(parsedPrg.theme, 'light');
        assert.ok(!rawPrg.includes('ValidPass1'), 'Passwords must NEVER appear in storage');

        // Second rapid submit is blocked by double-submit guard
        const secondSubmit = env.resetForm.dispatch('submit');
        assert.strictEqual(secondSubmit.defaultPrevented, true);

        // pageshow resets submit button state safely
        env.win.dispatchEvent({ type: 'pageshow', persisted: true });
        assert.strictEqual(env.resetSubmitBtn.disabled, false);

        env.motionCtrl.destroy();
    });

    test('4. Reset-invalid view navigates in-place to Forgot and Login and restores cleanly via Browser Back, and Reduced Motion keeps 0 rAF', () => {
        const env = createIntegratedAuthEnv({ initialMode: 'reset-invalid', initialTheme: 'light', reducedMotion: true });
        assert.strictEqual(env.getMaxConcurrentRaf(), 0, 'Reduced motion must schedule 0 rAF');

        // Click "Yêu cầu liên kết mới" -> in-place switch to /forgot-password
        const toForgot = env.resetInvalidRequestNewLink.dispatch('click');
        assert.strictEqual(toForgot.defaultPrevented, true);
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.formCtrl.getMode(), 'forgot');
        assert.strictEqual(env.resetInvalidPanel.hidden, true);
        assert.strictEqual(env.forgotPanel.hidden, false);

        // Browser Back restores reset-invalid cleanly
        env.win.history.back();
        assert.strictEqual(env.win.location.pathname, '/reset-password');
        assert.strictEqual(env.formCtrl.getMode(), 'reset-invalid');
        assert.strictEqual(env.resetInvalidPanel.hidden, false);

        // Click "Quay lại đăng nhập" -> in-place switch to /login
        const toLogin = env.resetInvalidBackToLoginLink.dispatch('click');
        assert.strictEqual(toLogin.defaultPrevented, true);
        assert.strictEqual(env.win.location.pathname, '/login');
        assert.strictEqual(env.formCtrl.getMode(), 'login');
        assert.strictEqual(env.getMaxConcurrentRaf(), 0);

        env.motionCtrl.destroy();
    });

    test('5. Recovery templates & unified auth-shell.html contain canonical field names, viewport meta, and ZERO external CDNs', () => {
        const files = [
            'src/main/resources/templates/identity/forgot-password.html',
            'src/main/resources/templates/identity/reset-password.html',
            'src/main/resources/templates/identity/reset-password-invalid.html',
            'src/main/resources/templates/identity/fragments/auth-shell.html'
        ];
        for (const rel of files) {
            const content = fs.readFileSync(path.join(REPO_ROOT, rel), 'utf8');
            assert.ok(!content.includes('bootstrap@5.3.2'), `${rel} must not load Bootstrap CDN`);
            assert.ok(!content.includes('font-awesome'), `${rel} must not load Font Awesome CDN`);
            assert.ok(!content.includes('images.unsplash.com'), `${rel} must not load Unsplash CDN`);
        }

        for (const pageRel of files.slice(0, 3)) {
            const html = fs.readFileSync(path.join(REPO_ROOT, pageRel), 'utf8');
            assert.ok(html.includes('name="viewport"'), `${pageRel} must declare viewport meta`);
            assert.ok(html.includes('fragments/head-theme :: themeBootstrap'), `${pageRel} must include pre-paint theme bootstrap`);
            assert.ok(html.includes('identity/fragments/auth-shell :: authShell'), `${pageRel} must reuse unified auth-shell`);
        }

        const shellHtml = fs.readFileSync(path.join(REPO_ROOT, files[3]), 'utf8');
        assert.ok(shellHtml.includes('id="forgotForm"'));
        assert.ok(shellHtml.includes('th:action="@{/forgot-password}"'));
        assert.ok(shellHtml.includes('id="resetPasswordForm"'));
        assert.ok(shellHtml.includes('th:action="@{/reset-password}"'));
        assert.ok(shellHtml.includes('name="newPassword"'));
        assert.ok(shellHtml.includes('name="confirmPassword"'));
        assert.ok(shellHtml.includes('id="resetInvalidPanel"'));
        assert.ok(shellHtml.includes('data-auth-nav="forgot"'));
        assert.ok(shellHtml.includes('data-auth-nav="login"'));
    });

    test('6. UX02 Recovery Card composition contract: content-sized body, prominent integrated heading, hidden panels excluded, and reduced-motion / theme-safe height transition', () => {
        const shellHtml = fs.readFileSync(
            path.join(REPO_ROOT, 'src/main/resources/templates/identity/fragments/auth-shell.html'),
            'utf8'
        );
        const authCss = fs.readFileSync(
            path.join(REPO_ROOT, 'src/main/resources/static/css/identity/auth.css'),
            'utf8'
        );

        // #authRecoveryHeaderBar sits inside .auth-card-body (not detached above it), with prominent .auth-recovery-title
        const bodyIdx = shellHtml.indexOf('<div class="auth-card-body">');
        const headerIdx = shellHtml.indexOf('id="authRecoveryHeaderBar"');
        const loginPanelIdx = shellHtml.indexOf('id="loginFormPanel"');
        assert.ok(bodyIdx > 0 && headerIdx > bodyIdx && loginPanelIdx > headerIdx,
            'Recovery header must be integrated inside .auth-card-body directly above panels');
        assert.ok(shellHtml.includes('class="auth-recovery-title"'), 'Must use prominent .auth-recovery-title');
        assert.ok(!shellHtml.includes('auth-recovery-header-bar'), 'Old detached tab-style header bar must be removed');

        // Login/Register preserves its locked min-height while Recovery modes explicitly collapse min-height to 0
        assert.ok(authCss.includes('min-height: clamp(440px, 296px + 10vw, 624px);'), 'Login/Register body min-height must remain intact');
        assert.ok(
            authCss.includes('.auth-card-unified:is([data-card-mode="forgot"], [data-card-mode="reset-valid"], [data-card-mode="reset-invalid"]) .auth-card-body {\n  min-height: 0;'),
            'Recovery modes must remove Login/Register min-height so Card sizes strictly to visible content'
        );
        assert.ok(authCss.includes('#loginFormPanel[hidden]') && authCss.includes('#registerFormPanel[hidden]') && authCss.includes('.auth-recovery-panel[hidden]'),
            'Inactive panels must explicitly declare display: none when [hidden]');
        assert.ok(authCss.includes('text-wrap: balance;'), 'Recovery description must use balanced wrapping');

        // Card height transition runs cleanly on Login->Forgot and self-cleans inline styles
        const env = createIntegratedAuthEnv({ initialMode: 'login', initialTheme: 'dark' });
        env.card.getBoundingClientRect = () => ({
            height: env.card.getAttribute('data-card-mode') === 'forgot' ? 332 : 490
        });
        env.card.offsetHeight = 490;
        env.forgotLink.dispatch('click');
        assert.strictEqual(env.card.style.height, '332px', 'Card animates smoothly to compact Forgot height');
        assert.ok(env.card.style.transition.includes('height 180ms'), 'Transition targets height only over 180ms');

        // Fallback cleanup releases inline height/transition cleanly so zoom/resizing stay unconstrained
        env.stepFrames(8, 40);
        assert.strictEqual(env.card.style.height, '', 'Inline height must clear automatically after transition');
        assert.strictEqual(env.card.style.transition, '', 'Inline transition must clear automatically after transition');
        env.motionCtrl.destroy();

        // Reduced-motion mode must skip inline Card height animation entirely
        const rmEnv = createIntegratedAuthEnv({ initialMode: 'login', initialTheme: 'dark', reducedMotion: true });
        rmEnv.card.getBoundingClientRect = () => ({
            height: rmEnv.card.getAttribute('data-card-mode') === 'forgot' ? 332 : 490
        });
        rmEnv.forgotLink.dispatch('click');
        assert.strictEqual(rmEnv.card.style.height, '', 'Reduced motion must not animate Card height');
        assert.strictEqual(rmEnv.card.style.transition, '', 'Reduced motion must not set inline transition');
        rmEnv.motionCtrl.destroy();

        // Active cinematic Dark<->Light transition must not be clobbered by inline Card height transition
        const trEnv = createIntegratedAuthEnv({ initialMode: 'login', initialTheme: 'dark' });
        trEnv.card.getBoundingClientRect = () => ({
            height: trEnv.card.getAttribute('data-card-mode') === 'forgot' ? 332 : 490
        });
        trEnv.rootEl.setAttribute('data-auth-transition', 'dark-to-light');
        trEnv.forgotLink.dispatch('click');
        assert.strictEqual(trEnv.card.style.transition, '', 'Must not override cinematic 900ms card surface transition');
        trEnv.motionCtrl.destroy();
    });

    test('7. UX03 Forgot Password accepted confirmation-only state hides form, navigates in-place via Về trang đăng nhập, and restores editable form on re-entry', () => {
        const shellHtml = fs.readFileSync(
            path.join(REPO_ROOT, 'src/main/resources/templates/identity/fragments/auth-shell.html'),
            'utf8'
        );
        const authCss = fs.readFileSync(
            path.join(REPO_ROOT, 'src/main/resources/static/css/identity/auth.css'),
            'utf8'
        );

        assert.ok(shellHtml.includes('id="forgotConfirmationState"'), 'Template must render confirmation-only container');
        assert.ok(shellHtml.includes('id="forgotAcceptedBackToLoginBtn"'), 'Template must render primary CTA back to Login');
        assert.ok(shellHtml.includes('Về trang đăng nhập'), 'Primary confirmation CTA must use Vietnamese label Về trang đăng nhập');
        assert.ok(shellHtml.includes('Kiểm tra hộp thư của bạn'), 'Accepted heading must present clear check-inbox guidance');
        assert.ok(authCss.includes('#forgotForm[hidden]') && authCss.includes('.auth-recovery-confirmation[hidden]'),
            'CSS must explicitly hide hidden confirmation and form blocks with display: none');

        const env = createIntegratedAuthEnv({
            initialMode: 'forgot',
            initialTheme: 'dark',
            forgotAccepted: true,
            returnTo: '/novel/chuong-1'
        });
        env.stepFrames(60, 40);

        // Initial accepted state: confirmation visible, editable form & form footer hidden
        assert.strictEqual(env.forgotPanel.getAttribute('data-forgot-state'), 'accepted');
        assert.strictEqual(env.forgotConfirmationState.hidden, false);
        assert.strictEqual(env.forgotForm.hidden, true);
        assert.strictEqual(env.forgotFormDesc.hidden, true);
        assert.strictEqual(env.forgotFormFooter.hidden, true);
        assert.strictEqual(env.recoveryTitle.textContent, 'Kiểm tra hộp thư của bạn');

        // Click primary CTA "Về trang đăng nhập" -> in-place switch to /login preserving returnTo
        const toLogin = env.forgotAcceptedBackToLoginBtn.dispatch('click');
        assert.strictEqual(toLogin.defaultPrevented, true, 'Primary confirmation CTA must navigate in-place on unmodified left-click');
        assert.strictEqual(env.formCtrl.getMode(), 'login');
        assert.strictEqual(env.win.location.pathname, '/login');
        assert.strictEqual(env.win.location.search, '?returnTo=%2Fnovel%2Fchuong-1');
        assert.strictEqual(env.doc.activeElement, env.loginEmail);
        assert.strictEqual(env.forgotPanel.getAttribute('data-forgot-state'), 'form', 'Leaving accepted state must reset Forgot panel back to form state');
        assert.strictEqual(env.forgotConfirmationState.hidden, true);
        assert.strictEqual(env.forgotForm.hidden, false);

        // Clicking "Quên mật khẩu?" again from Login shows clean editable Forgot form (NOT stale confirmation)
        env.forgotLink.dispatch('click');
        assert.strictEqual(env.formCtrl.getMode(), 'forgot');
        assert.strictEqual(env.win.location.pathname, '/forgot-password');
        assert.strictEqual(env.recoveryTitle.textContent, 'Quên mật khẩu');
        assert.strictEqual(env.forgotConfirmationState.hidden, true);
        assert.strictEqual(env.forgotForm.hidden, false);
        assert.strictEqual(env.forgotFormDesc.hidden, false);
        assert.strictEqual(env.forgotFormFooter.hidden, false);
        assert.strictEqual(env.doc.activeElement, env.forgotEmail);

        env.motionCtrl.destroy();
    });
});
