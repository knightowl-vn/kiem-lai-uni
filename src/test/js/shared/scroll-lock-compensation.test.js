const { describe, test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

const Theme = require('../../../main/resources/static/js/theme.js');

function createScrollLockMock({
    innerWidth = 1440,
    scrollbarWidth = 8,
    initialBodyPaddingRight = '',
    coarsePointer = false,
    lockClassesHideOverflow = new Set(Theme.SCROLL_LOCK_CLASSES),
} = {}) {
    let currentInnerWidth = innerWidth;
    let currentScrollbarWidth = scrollbarWidth;
    let currentCoarse = coarsePointer;

    const rootStyleMap = new Map();
    const bodyAttrs = new Map();
    const bodyClasses = new Set();
    const observers = [];
    const winListeners = new Map();
    const docListeners = new Map();

    const body = {
        style: {
            paddingRight: initialBodyPaddingRight,
        },
        classList: {
            add(...names) {
                names.forEach(n => bodyClasses.add(n));
                notifyObservers();
            },
            remove(...names) {
                names.forEach(n => bodyClasses.delete(n));
                notifyObservers();
            },
            contains(name) {
                return bodyClasses.has(name);
            },
        },
        setAttribute(name, val) {
            bodyAttrs.set(name, String(val));
        },
        getAttribute(name) {
            return bodyAttrs.has(name) ? bodyAttrs.get(name) : null;
        },
        removeAttribute(name) {
            bodyAttrs.delete(name);
        },
    };

    const documentElement = {
        get clientWidth() {
            const overflowHidden = isOverflowHidden();
            return overflowHidden ? currentInnerWidth : currentInnerWidth - currentScrollbarWidth;
        },
        style: {
            setProperty(prop, val) {
                rootStyleMap.set(prop, String(val));
            },
            getPropertyValue(prop) {
                return rootStyleMap.has(prop) ? rootStyleMap.get(prop) : '';
            },
            removeProperty(prop) {
                rootStyleMap.delete(prop);
            },
        },
    };

    function isOverflowHidden() {
        for (const cls of bodyClasses) {
            if (lockClassesHideOverflow.has(cls)) {
                return true;
            }
        }
        return false;
    }

    function notifyObservers() {
        observers.forEach(cb => cb([{ type: 'attributes', attributeName: 'class' }]));
    }

    class MockMutationObserver {
        constructor(cb) {
            this.cb = cb;
        }
        observe() {
            observers.push(this.cb);
        }
        disconnect() {
            const idx = observers.indexOf(this.cb);
            if (idx >= 0) observers.splice(idx, 1);
        }
    }

    const doc = {
        readyState: 'complete',
        documentElement,
        body,
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        dispatchEvent(type) {
            (docListeners.get(type) || []).forEach(fn => fn());
        },
    };

    const win = {
        get innerWidth() {
            return currentInnerWidth;
        },
        document: doc,
        MutationObserver: MockMutationObserver,
        getComputedStyle(el) {
            if (el === body) {
                return { overflowY: isOverflowHidden() ? 'hidden' : 'visible' };
            }
            return { overflowY: 'visible' };
        },
        matchMedia(query) {
            if (query.includes('pointer: coarse')) {
                return { matches: currentCoarse };
            }
            return { matches: false };
        },
        addEventListener(type, fn) {
            if (!winListeners.has(type)) winListeners.set(type, []);
            winListeners.get(type).push(fn);
        },
        dispatchResize(nextWidth, nextScrollbarWidth, nextCoarse = currentCoarse) {
            currentInnerWidth = nextWidth;
            currentScrollbarWidth = nextScrollbarWidth;
            currentCoarse = nextCoarse;
            (winListeners.get('resize') || []).forEach(fn => fn());
        },
    };

    return {
        win,
        doc,
        body,
        documentElement,
        rootStyleMap,
        bodyAttrs,
        setScrollbarWidth(w) {
            currentScrollbarWidth = w;
        },
    };
}

describe('UIUX-POLISH03-P01C — S2 Measured Scroll-Lock Compensation & Seamless Scrollbar Contract', () => {
    test('1. Applies exact measured scrollbar compensation when a desktop scroll-locking overlay opens and cleans up completely on close', () => {
        const env = createScrollLockMock({ innerWidth: 1440, scrollbarWidth: 8 });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getLastKnownScrollbarWidth(), 8);

        env.body.classList.add('has-toc-open');
        assert.strictEqual(ctrl.isCompensated(), true);
        assert.strictEqual(ctrl.getCompensationPx(), 8);
        assert.strictEqual(env.documentElement.style.getPropertyValue('--kl-scrollbar-comp'), '8px');
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), 'true');

        env.body.classList.remove('has-toc-open');
        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getCompensationPx(), 0);
        assert.strictEqual(env.documentElement.style.getPropertyValue('--kl-scrollbar-comp'), '');
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), null);
    });

    test('2. Nested scroll-locking overlays keep single compensation active until ALL owners release (zero double compensation)', () => {
        const env = createScrollLockMock({ innerWidth: 1440, scrollbarWidth: 8 });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        env.body.classList.add('has-toc-open');
        assert.strictEqual(ctrl.getCompensationPx(), 8);

        // Second overlay opens while first is active -> must not double or zero out
        env.body.classList.add('has-block-discussion-open');
        assert.strictEqual(ctrl.isCompensated(), true);
        assert.strictEqual(ctrl.getCompensationPx(), 8);
        assert.strictEqual(env.documentElement.style.getPropertyValue('--kl-scrollbar-comp'), '8px');

        // Closing one overlay must keep compensation active
        env.body.classList.remove('has-block-discussion-open');
        assert.strictEqual(ctrl.isCompensated(), true);
        assert.strictEqual(ctrl.getCompensationPx(), 8);

        // Closing final overlay releases cleanly
        env.body.classList.remove('has-toc-open');
        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getCompensationPx(), 0);
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), null);
    });

    test('3. Repeated open/close cycles never accumulate padding and restore pre-existing inline body paddingRight', () => {
        const env = createScrollLockMock({
            innerWidth: 1440,
            scrollbarWidth: 8,
            initialBodyPaddingRight: '12px',
        });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        for (let i = 0; i < 4; i++) {
            env.body.classList.add('has-wiki-contributors-modal-open');
            assert.strictEqual(env.body.style.paddingRight, 'calc(12px + 8px)');
            assert.strictEqual(ctrl.getCompensationPx(), 8);

            env.body.classList.remove('has-wiki-contributors-modal-open');
            assert.strictEqual(env.body.style.paddingRight, '12px');
            assert.strictEqual(ctrl.isCompensated(), false);
        }
    });

    test('4. Short pages and mobile touch viewports (0px scrollbar) apply zero compensation and zero permanent gutter', () => {
        const env = createScrollLockMock({ innerWidth: 390, scrollbarWidth: 0, coarsePointer: true });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        env.body.classList.add('kl-mobile-nav-open');
        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getCompensationPx(), 0);
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), null);
    });

    test('5. Desktop class that does NOT hide overflow (e.g. desktop notifications-panel-open on non-Home) applies zero compensation', () => {
        const lockClassesHideOverflow = new Set(Theme.SCROLL_LOCK_CLASSES);
        lockClassesHideOverflow.delete('notifications-panel-open');
        const env = createScrollLockMock({
            innerWidth: 1440,
            scrollbarWidth: 8,
            lockClassesHideOverflow,
        });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        env.body.classList.add('notifications-panel-open');
        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getCompensationPx(), 0);
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), null);
    });

    test('6. Resizing while locked to coarse-pointer mobile clears desktop compensation cleanly', () => {
        const env = createScrollLockMock({ innerWidth: 1440, scrollbarWidth: 8, coarsePointer: false });
        const ctrl = Theme.initScrollLockCompensation(env.win, env.doc);

        env.body.classList.add('has-community-modal-open');
        assert.strictEqual(ctrl.isCompensated(), true);
        assert.strictEqual(ctrl.getCompensationPx(), 8);

        env.win.dispatchResize(390, 0, true);
        assert.strictEqual(ctrl.isCompensated(), false);
        assert.strictEqual(ctrl.getCompensationPx(), 0);
        assert.strictEqual(env.body.getAttribute('data-kl-scroll-locked'), null);
    });

    test('7. CSS foundation isolates Firefox standards fallback behind @supports not selector(::-webkit-scrollbar) and avoids scrollbar-gutter: stable', () => {
        const foundationPath = path.resolve(__dirname, '../../../main/resources/static/css/kl-ds-foundation.css');
        const tokensPath = path.resolve(__dirname, '../../../main/resources/static/css/kl-ds-tokens.css');
        const foundationCss = fs.readFileSync(foundationPath, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
        const tokensCss = fs.readFileSync(tokensPath, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');

        assert.ok(tokensCss.includes('--kl-scrollbar-size: 8px;'), 'tokens must define 8px viewport scrollbar size');
        assert.ok(tokensCss.includes('--kl-scrollbar-nested-size: 6px;'), 'tokens must define 6px nested scrollbar size');
        assert.ok(tokensCss.includes('--kl-scrollbar-track: transparent;'), 'tokens must default track to transparent');
        assert.ok(foundationCss.includes('html[data-theme]::-webkit-scrollbar-button'), 'foundation must remove webkit stepper buttons');
        assert.ok(foundationCss.includes('@supports not selector(::-webkit-scrollbar)'), 'Firefox fallback must be isolated from Chromium 121+ precedence');
        assert.ok(foundationCss.includes('@media (forced-colors: active)'), 'foundation must preserve Windows High Contrast accessibility');
        assert.ok(!foundationCss.includes('scrollbar-gutter: stable'), 'S1 permanent scrollbar-gutter: stable must NOT be used');
        assert.ok(!foundationCss.includes('!important'), 'kl-ds-foundation.css must remain !important-free');
    });
});
