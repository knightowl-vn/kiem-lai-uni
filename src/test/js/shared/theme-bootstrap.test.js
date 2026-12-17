const { describe, test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const Theme = require('../../../main/resources/static/js/theme.js');

const HEAD_THEME_FRAGMENT_PATH = path.resolve(
    __dirname,
    '../../../main/resources/templates/fragments/head-theme.html'
);

function extractInlineBootstrapScript() {
    const html = fs.readFileSync(HEAD_THEME_FRAGMENT_PATH, 'utf8');
    const match = html.match(/<script>([\s\S]*?)<\/script>/);
    assert.ok(match, 'head-theme.html must contain an inline pre-paint <script>');
    return match[1];
}

function createMockEnvironment({
    storedValue = null,
    throwOnRead = false,
    throwOnWrite = false,
    prefersDark = false,
    matchMediaMode = 'normal', // 'normal' | 'missing' | 'throws'
    readyState = 'complete',
    preSetDataTheme = null,
    preSetDataBsTheme = null,
} = {}) {
    const storageMap = new Map();
    if (storedValue !== null) {
        storageMap.set('kiemlai-theme', storedValue);
    }

    let writeCalls = 0;
    const localStorage = {
        getItem(key) {
            if (throwOnRead) {
                throw new Error('SecurityError: storage read blocked');
            }
            return storageMap.has(key) ? storageMap.get(key) : null;
        },
        setItem(key, val) {
            writeCalls += 1;
            if (throwOnWrite) {
                throw new Error('QuotaExceededError: storage write blocked');
            }
            storageMap.set(key, String(val));
        },
        removeItem(key) {
            storageMap.delete(key);
        },
    };

    const attrs = new Map();
    if (preSetDataTheme !== null) attrs.set('data-theme', preSetDataTheme);
    if (preSetDataBsTheme !== null) attrs.set('data-bs-theme', preSetDataBsTheme);
    const setAttrLog = [];

    const dataset = new Proxy({}, {
        get(_t, prop) {
            const attrName = prop === 'theme' ? 'data-theme' : prop === 'bsTheme' ? 'data-bs-theme' : `data-${String(prop)}`;
            return attrs.get(attrName);
        },
        set(_t, prop, value) {
            const attrName = prop === 'theme' ? 'data-theme' : prop === 'bsTheme' ? 'data-bs-theme' : `data-${String(prop)}`;
            attrs.set(attrName, String(value));
            setAttrLog.push({ attrName, value: String(value), via: 'dataset' });
            return true;
        },
    });

    const documentElement = {
        dataset,
        getAttribute(name) {
            return attrs.has(name) ? attrs.get(name) : null;
        },
        setAttribute(name, value) {
            attrs.set(name, String(value));
            setAttrLog.push({ attrName: name, value: String(value), via: 'setAttribute' });
        },
    };

    const checkboxListeners = [];
    const checkbox = {
        checked: false,
        addEventListener(type, fn) {
            checkboxListeners.push({ type, fn });
        },
        dispatchChange(checkedValue) {
            checkbox.checked = checkedValue;
            checkboxListeners.filter(l => l.type === 'change').forEach(l => l.fn({ target: checkbox }));
        },
    };

    function createThemeButton(themeValue) {
        const classes = new Set();
        const btnAttrs = new Map([['data-theme-set', themeValue]]);
        const btn = {
            getAttribute(name) {
                return btnAttrs.has(name) ? btnAttrs.get(name) : null;
            },
            setAttribute(name, val) {
                btnAttrs.set(name, String(val));
            },
            classList: {
                toggle(cls, force) {
                    if (force) classes.add(cls);
                    else classes.delete(cls);
                },
                contains(cls) {
                    return classes.has(cls);
                },
            },
            closest(selector) {
                return selector === '[data-theme-set]' ? btn : null;
            },
        };
        return btn;
    }

    const lightBtn = createThemeButton('light');
    const darkBtn = createThemeButton('dark');

    const docListeners = [];
    const doc = {
        readyState,
        documentElement,
        getElementById(id) {
            return id === 'themeToggleCheckbox' ? checkbox : null;
        },
        querySelectorAll(sel) {
            return sel === '[data-theme-set]' ? [lightBtn, darkBtn] : [];
        },
        addEventListener(type, fn) {
            docListeners.push({ type, fn });
        },
        dispatchClick(target) {
            docListeners.filter(l => l.type === 'click').forEach(l => l.fn({ target }));
        },
        dispatchDomContentLoaded() {
            doc.readyState = 'interactive';
            docListeners.filter(l => l.type === 'DOMContentLoaded').forEach(l => l.fn());
        },
    };

    const sessionStorageMap = new Map();
    const sessionStorage = {
        getItem(key) {
            return sessionStorageMap.has(key) ? sessionStorageMap.get(key) : null;
        },
        setItem(key, val) {
            sessionStorageMap.set(key, String(val));
        },
        removeItem(key) {
            sessionStorageMap.delete(key);
        },
        clear() {
            sessionStorageMap.clear();
        },
    };

    const winListeners = [];
    const win = {
        localStorage,
        sessionStorage,
        document: doc,
        addEventListener(type, fn) {
            winListeners.push({ type, fn });
        },
        dispatchStorage(event) {
            winListeners.filter(l => l.type === 'storage').forEach(l => l.fn(event));
        },
    };

    if (matchMediaMode === 'normal') {
        win.matchMedia = () => ({ matches: prefersDark });
    } else if (matchMediaMode === 'throws') {
        win.matchMedia = () => {
            throw new Error('matchMedia unavailable');
        };
    }

    return {
        win,
        doc,
        checkbox,
        lightBtn,
        darkBtn,
        storageMap,
        setAttrLog,
        docListeners,
        winListeners,
        checkboxListeners,
        getWriteCalls: () => writeCalls,
    };
}

function runInlineBootstrap(env) {
    const code = extractInlineBootstrapScript();
    vm.runInNewContext(code, { window: env.win, document: env.doc });
}

describe('UIUX-STAGE04.1B Pre-Paint Theme Bootstrap & Runtime Controller Tests', () => {

    test('1. Pre-paint bootstrap & runtime agree across all 8 theme resolution matrices without mutating storage', () => {
        const cases = [
            { name: 'stored light + dark system', opts: { storedValue: 'light', prefersDark: true }, expected: 'light' },
            { name: 'stored dark + light system', opts: { storedValue: 'dark', prefersDark: false }, expected: 'dark' },
            { name: 'no stored + light system', opts: { storedValue: null, prefersDark: false }, expected: 'light' },
            { name: 'no stored + dark system', opts: { storedValue: null, prefersDark: true }, expected: 'dark' },
            { name: 'invalid stored + dark system', opts: { storedValue: 'sepia', prefersDark: true }, expected: 'dark' },
            { name: 'localStorage read throws + dark system', opts: { throwOnRead: true, prefersDark: true }, expected: 'dark' },
            { name: 'matchMedia missing + no stored', opts: { matchMediaMode: 'missing' }, expected: 'light' },
            { name: 'matchMedia throws + no stored', opts: { matchMediaMode: 'throws' }, expected: 'light' },
        ];

        for (const c of cases) {
            const env = createMockEnvironment(c.opts);
            runInlineBootstrap(env);

            assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), c.expected, `${c.name}: bootstrap data-theme`);
            assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), c.expected, `${c.name}: bootstrap data-bs-theme`);
            assert.strictEqual(env.getWriteCalls(), 0, `${c.name}: bootstrap must never write localStorage`);

            const resolvedByRuntime = Theme.resolveTheme(env.win);
            assert.strictEqual(resolvedByRuntime, c.expected, `${c.name}: runtime resolveTheme agrees with bootstrap`);
        }
    });

    test('2. Runtime hydration preserves pre-paint theme without redundant attribute rewrites', () => {
        const env = createMockEnvironment({ storedValue: 'dark', prefersDark: false, readyState: 'loading' });
        runInlineBootstrap(env);

        const attrWritesBeforeHydration = env.setAttrLog.length;
        assert.strictEqual(attrWritesBeforeHydration, 2); // dataset.theme + dataset.bsTheme from bootstrap

        Theme.initThemeController(env.win, env.doc);
        env.doc.dispatchDomContentLoaded();

        assert.strictEqual(env.setAttrLog.length, attrWritesBeforeHydration, 'hydration must not rewrite already-matching root attributes');
        assert.strictEqual(env.checkbox.checked, true);
        assert.strictEqual(env.darkBtn.classList.contains('is-active'), true);
        assert.strictEqual(env.darkBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(env.lightBtn.classList.contains('is-active'), false);
        assert.strictEqual(env.lightBtn.getAttribute('aria-pressed'), 'false');
    });

    test('3. Checkbox toggle and [data-theme-set] buttons synchronize attributes, aria-pressed, and persistence', () => {
        const env = createMockEnvironment({ storedValue: 'light', prefersDark: false });
        runInlineBootstrap(env);
        Theme.initThemeController(env.win, env.doc);

        // Toggle checkbox to dark
        env.checkbox.dispatchChange(true);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'dark');
        assert.strictEqual(env.storageMap.get('kiemlai-theme'), 'dark');
        assert.strictEqual(env.darkBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(env.darkBtn.classList.contains('is-active'), true);

        // Click [data-theme-set="light"] button
        env.doc.dispatchClick(env.lightBtn);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'light');
        assert.strictEqual(env.storageMap.get('kiemlai-theme'), 'light');
        assert.strictEqual(env.checkbox.checked, false);
        assert.strictEqual(env.lightBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(env.darkBtn.getAttribute('aria-pressed'), 'false');
    });

    test('4. localStorage write failures are caught cleanly while still applying theme in UI', () => {
        const env = createMockEnvironment({ storedValue: 'light', throwOnWrite: true });
        runInlineBootstrap(env);
        Theme.initThemeController(env.win, env.doc);

        assert.doesNotThrow(() => env.doc.dispatchClick(env.darkBtn));
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'dark');
        assert.strictEqual(env.checkbox.checked, true);
    });

    test('5. Cross-tab localStorage events handle dark/light updates, key removal, invalid values, clear(), and unrelated keys without write-back', () => {
        const env = createMockEnvironment({ storedValue: 'light', prefersDark: true });
        runInlineBootstrap(env);
        Theme.initThemeController(env.win, env.doc);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');

        const writesBefore = env.getWriteCalls();
        const ls = env.win.localStorage;

        // Unrelated storage key must be ignored
        env.win.dispatchStorage({ storageArea: ls, key: 'unrelated-key', newValue: 'dark' });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');

        // Valid dark update from another tab
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: 'dark' });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'dark');
        assert.strictEqual(env.checkbox.checked, true);

        // Valid light update from another tab
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: 'light' });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');
        assert.strictEqual(env.checkbox.checked, false);

        // Storage key removed (newValue === null) -> falls back to system preference (dark)
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: null });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'dark');

        // Reset to light, then send invalid storage value -> falls back to system preference (dark)
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: 'light' });
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: 'invalid-theme' });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');

        // Reset to light, then simulate genuine localStorage.clear() (key === null) -> falls back to system preference (dark)
        env.win.dispatchStorage({ storageArea: ls, key: 'kiemlai-theme', newValue: 'light' });
        env.win.dispatchStorage({ storageArea: ls, key: null, newValue: null });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');

        // Storage events must never write back to localStorage
        assert.strictEqual(env.getWriteCalls(), writesBefore, 'storage events must never write back to localStorage');
    });

    test('6. Repeated initThemeController calls are idempotent and register zero duplicate listeners', () => {
        const env = createMockEnvironment({ storedValue: 'light', readyState: 'complete' });
        runInlineBootstrap(env);

        const c1 = Theme.initThemeController(env.win, env.doc);
        const c2 = Theme.initThemeController(env.win, env.doc);
        const c3 = Theme.initThemeController(env.win, env.doc);

        assert.strictEqual(c1, c2);
        assert.strictEqual(c2, c3);
        assert.strictEqual(env.checkboxListeners.length, 1);
        assert.strictEqual(env.docListeners.filter(l => l.type === 'click').length, 1);
        assert.strictEqual(env.winListeners.filter(l => l.type === 'storage').length, 1);
    });

    test('7. sessionStorage events (clear and matching key) are ignored and preserve current theme', () => {
        const env = createMockEnvironment({ storedValue: 'light', prefersDark: true });
        runInlineBootstrap(env);
        Theme.initThemeController(env.win, env.doc);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');

        const ss = env.win.sessionStorage;

        // sessionStorage.clear() (key === null, storageArea === sessionStorage) must be ignored
        assert.strictEqual(Theme.resolveStorageEventTheme(env.win, { storageArea: ss, key: null, newValue: null }), null);
        env.win.dispatchStorage({ storageArea: ss, key: null, newValue: null });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'light');

        // sessionStorage with coincidentally matching key 'kiemlai-theme' must be ignored
        assert.strictEqual(Theme.resolveStorageEventTheme(env.win, { storageArea: ss, key: 'kiemlai-theme', newValue: 'dark' }), null);
        env.win.dispatchStorage({ storageArea: ss, key: 'kiemlai-theme', newValue: 'dark' });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'light');

        // Unattributed storage event (missing/null storageArea) must also be ignored
        assert.strictEqual(Theme.resolveStorageEventTheme(env.win, { storageArea: null, key: 'kiemlai-theme', newValue: 'dark' }), null);
        assert.strictEqual(env.getWriteCalls(), 0, 'ignored sessionStorage events must not write back to storage');
    });

    test('8. Restricted or throwing localStorage getter does not throw during storage event handling', () => {
        const env = createMockEnvironment({ storedValue: null, prefersDark: true });
        const restrictedWin = {
            get localStorage() {
                throw new Error('SecurityError: localStorage blocked');
            },
            sessionStorage: env.win.sessionStorage,
            matchMedia: env.win.matchMedia,
            document: env.doc,
            addEventListener: env.win.addEventListener,
            dispatchStorage: env.win.dispatchStorage,
        };

        Theme.initThemeController(restrictedWin, env.doc);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');

        assert.doesNotThrow(() => {
            const resolved = Theme.resolveStorageEventTheme(restrictedWin, {
                storageArea: env.win.sessionStorage,
                key: null,
                newValue: null,
            });
            assert.strictEqual(resolved, null);
            restrictedWin.dispatchStorage({ storageArea: env.win.sessionStorage, key: 'kiemlai-theme', newValue: 'light' });
        });
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
    });

    test('9. Direct [data-theme-toggle] shell buttons toggle Light/Dark, sync checkbox/aria-pressed/aria-label, and persist safely', () => {
        const env = createMockEnvironment({ storedValue: 'light', readyState: 'complete' });
        const toggleAttrs = {};
        const toggleBtn = {
            setAttribute(k, v) { toggleAttrs[k] = String(v); },
            getAttribute(k) { return Object.prototype.hasOwnProperty.call(toggleAttrs, k) ? toggleAttrs[k] : null; },
            closest(sel) { return sel === '[data-theme-toggle]' ? toggleBtn : null; }
        };
        const origQueryAll = env.doc.querySelectorAll;
        env.doc.querySelectorAll = (sel) => {
            if (sel === '[data-theme-toggle]') return [toggleBtn];
            return origQueryAll(sel);
        };

        runInlineBootstrap(env);
        Theme.initThemeController(env.win, env.doc);

        assert.strictEqual(toggleAttrs['aria-pressed'], 'false');
        assert.strictEqual(toggleAttrs['aria-label'], 'Chuyển sang chế độ tối');
        assert.strictEqual(toggleAttrs['data-theme-current'], 'light');

        // Click toggle button -> dark
        env.doc.dispatchClick(toggleBtn);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'dark');
        assert.strictEqual(env.doc.documentElement.getAttribute('data-bs-theme'), 'dark');
        assert.strictEqual(env.checkbox.checked, true);
        assert.strictEqual(env.win.localStorage.getItem('kiemlai-theme'), 'dark');
        assert.strictEqual(toggleAttrs['aria-pressed'], 'true');
        assert.strictEqual(toggleAttrs['aria-label'], 'Chuyển sang chế độ sáng');
        assert.strictEqual(toggleAttrs['data-theme-current'], 'dark');

        // Click toggle button again -> light
        env.doc.dispatchClick(toggleBtn);
        assert.strictEqual(env.doc.documentElement.getAttribute('data-theme'), 'light');
        assert.strictEqual(env.checkbox.checked, false);
        assert.strictEqual(env.win.localStorage.getItem('kiemlai-theme'), 'light');
        assert.strictEqual(toggleAttrs['aria-pressed'], 'false');
        assert.strictEqual(toggleAttrs['aria-label'], 'Chuyển sang chế độ tối');
    });
});
