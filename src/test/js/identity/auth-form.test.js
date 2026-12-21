const { describe, test } = require('node:test');
const assert = require('node:assert');
const AuthForm = require('../../../main/resources/static/js/identity/auth-form.js');

describe('AUTH-PROD01 Production AuthForm Contract Tests', () => {
    test('1. validateRegisterPayload enforces production RegisterUserRequest & PasswordPolicy rules', () => {
        const empty = AuthForm.validateRegisterPayload({ displayName: '', email: '', password: '' });
        assert.strictEqual(empty.valid, false);
        assert.ok(empty.errors.displayName);
        assert.ok(empty.errors.email);
        assert.ok(empty.errors.password);

        const shortName = AuthForm.validateRegisterPayload({
            displayName: 'An',
            email: 'ban@example.com',
            password: 'Password1'
        });
        assert.strictEqual(shortName.valid, false);
        assert.ok(shortName.errors.displayName);
        assert.strictEqual(shortName.errors.email, undefined);
        assert.strictEqual(shortName.errors.password, undefined);

        const weakPass = AuthForm.validateRegisterPayload({
            displayName: 'Trần Bình An',
            email: 'ban@example.com',
            password: 'alllowercase1'
        });
        assert.strictEqual(weakPass.valid, false);
        assert.ok(weakPass.errors.password);

        const valid = AuthForm.validateRegisterPayload({
            displayName: '  Trần Bình An  ',
            email: '  ban@example.com  ',
            password: 'KiemLai2026'
        });
        assert.strictEqual(valid.valid, true);
        assert.strictEqual(valid.normalized.displayName, 'Trần Bình An');
        assert.strictEqual(valid.normalized.email, 'ban@example.com');
    });

    test('2. syncStaticArtworkForTheme hydrates ONLY active theme plates (Variant B for Light, FINAL-R1 for Dark)', () => {
        const makeImg = (darkSrc, lightSrc) => {
            const attrs = { 'data-dark-src': darkSrc, 'data-light-src': lightSrc };
            return {
                getAttribute: (k) => attrs[k] || null,
                setAttribute: (k, v) => { attrs[k] = v; }
            };
        };
        const lamp = makeImg('/images/auth/dark/light01r1-lamp-s1-awakening.png', '/images/auth/light/daylight-lamp-relight-b-ambient.png');
        const book = makeImg('/images/auth/dark/light01r1-book-s1-awakening.png', '/images/auth/light/daylight-book-ambient.png');

        let currentTheme = 'light';
        const fakeDoc = {
            documentElement: { getAttribute: (k) => (k === 'data-theme' ? currentTheme : null) },
            querySelectorAll: () => [lamp, book]
        };

        assert.strictEqual(AuthForm.syncStaticArtworkForTheme(fakeDoc), 'light');
        assert.strictEqual(lamp.getAttribute('src'), '/images/auth/light/daylight-lamp-relight-b-ambient.png');
        assert.strictEqual(book.getAttribute('src'), '/images/auth/light/daylight-book-ambient.png');

        currentTheme = 'dark';
        assert.strictEqual(AuthForm.syncStaticArtworkForTheme(fakeDoc), 'dark');
        assert.strictEqual(lamp.getAttribute('src'), '/images/auth/dark/light01r1-lamp-s1-awakening.png');
        assert.strictEqual(book.getAttribute('src'), '/images/auth/dark/light01r1-book-s1-awakening.png');
    });

    test('3. resolveRegistrationSuccessRedirect preserves returnTo cleanly via NavbarAuth fallback', () => {
        const NavbarAuth = require('../../../main/resources/static/js/navbar-auth.js');
        const url = AuthForm.resolveRegistrationSuccessRedirect({
            NavbarAuth,
            location: { search: '?returnTo=%2Fwiki%2Fnhan-vat%2Ftran-binh-an', origin: 'http://localhost:8080' }
        });
        assert.strictEqual(url, 'http://localhost:8080/login?registered&returnTo=%2Fwiki%2Fnhan-vat%2Ftran-binh-an');
    });

    test('4. toggleLocalAuthTheme switches Auth locally with Navbar polarity without mutating global data-theme, data-bs-theme, or localStorage', () => {
        const htmlAttrs = { 'data-theme': 'dark', 'data-bs-theme': 'dark' };
        const toggleAttrs = {
            'data-auth-theme-toggle': '',
            'aria-pressed': 'false',
            'aria-label': 'Chuyển sang chế độ tối'
        };
        const toggleBtn = {
            getAttribute: (k) => (k in toggleAttrs ? toggleAttrs[k] : null),
            setAttribute: (k, v) => { toggleAttrs[k] = String(v); }
        };
        const makeImg = (darkSrc, lightSrc) => {
            const attrs = { 'data-dark-src': darkSrc, 'data-light-src': lightSrc };
            return {
                getAttribute: (k) => (k in attrs ? attrs[k] : null),
                setAttribute: (k, v) => { attrs[k] = String(v); }
            };
        };

        const lamp = makeImg('/images/auth/dark/light01r1-lamp-s1-awakening.png', '/images/auth/light/daylight-lamp-relight-b-ambient.png');
        const book = makeImg('/images/auth/dark/light01r1-book-s1-awakening.png', '/images/auth/light/daylight-book-ambient.png');

        const fakeDoc = {
            documentElement: {
                getAttribute: (k) => (k in htmlAttrs ? htmlAttrs[k] : null),
                setAttribute: (k, v) => { htmlAttrs[k] = String(v); }
            },
            querySelectorAll: (sel) => {
                if (sel === '.auth-static-plate') return [lamp, book];
                if (sel === '[data-auth-theme-toggle]') return [toggleBtn];
                return [];
            }
        };

        // Initially inherits site Dark theme
        assert.strictEqual(AuthForm.resolveEffectiveAuthTheme(fakeDoc), 'dark');

        // Single click toggles locally to Light -> mutates ONLY data-auth-theme
        assert.strictEqual(AuthForm.toggleLocalAuthTheme(fakeDoc), 'light');
        assert.strictEqual(htmlAttrs['data-auth-theme'], 'light');
        assert.strictEqual(htmlAttrs['data-theme'], 'dark');
        assert.strictEqual(htmlAttrs['data-bs-theme'], 'dark');
        assert.strictEqual(AuthForm.resolveEffectiveAuthTheme(fakeDoc), 'light');
        assert.strictEqual(lamp.getAttribute('src'), '/images/auth/light/daylight-lamp-relight-b-ambient.png');
        assert.strictEqual(toggleBtn.getAttribute('aria-pressed'), 'false');
        assert.strictEqual(toggleBtn.getAttribute('aria-label'), 'Chuyển sang chế độ tối');
        assert.strictEqual(toggleBtn.getAttribute('data-auth-theme-current'), 'light');

        // Second click toggles back to Dark -> preserves site attribute untouched
        assert.strictEqual(AuthForm.toggleLocalAuthTheme(fakeDoc), 'dark');
        assert.strictEqual(htmlAttrs['data-auth-theme'], 'dark');
        assert.strictEqual(htmlAttrs['data-theme'], 'dark');
        assert.strictEqual(lamp.getAttribute('src'), '/images/auth/dark/light01r1-lamp-s1-awakening.png');
        assert.strictEqual(toggleBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(toggleBtn.getAttribute('aria-label'), 'Chuyển sang chế độ sáng');
        assert.strictEqual(toggleBtn.getAttribute('data-auth-theme-current'), 'dark');
    });

    test('4b. toggleLocalAuthTheme delegates to AuthMotion.requestThemeTransition when present, honors data-auth-theme-target on rapid clicks, and preserves global theme isolation', () => {
        const htmlAttrs = { 'data-theme': 'dark', 'data-bs-theme': 'dark' };
        const toggleAttrs = { 'data-auth-theme-toggle': '' };
        const toggleBtn = {
            getAttribute: (k) => (k in toggleAttrs ? toggleAttrs[k] : null),
            setAttribute: (k, v) => { toggleAttrs[k] = String(v); }
        };
        const fakeDoc = {
            documentElement: {
                getAttribute: (k) => (k in htmlAttrs ? htmlAttrs[k] : null),
                setAttribute: (k, v) => { htmlAttrs[k] = String(v); }
            },
            querySelectorAll: (sel) => (sel === '[data-auth-theme-toggle]' ? [toggleBtn] : [])
        };
        const delegatedCalls = [];
        const fakeWin = {
            KiemLai: {
                AuthMotion: {
                    requestThemeTransition(nextTheme) {
                        delegatedCalls.push(nextTheme);
                        htmlAttrs['data-auth-theme-target'] = nextTheme;
                    }
                }
            }
        };

        // First click: Dark -> Light delegated to AuthMotion (global data-theme untouched)
        assert.strictEqual(AuthForm.toggleLocalAuthTheme(fakeDoc, fakeWin), 'light');
        assert.deepStrictEqual(delegatedCalls, ['light']);
        assert.strictEqual(htmlAttrs['data-theme'], 'dark');
        assert.strictEqual(htmlAttrs['data-bs-theme'], 'dark');
        assert.strictEqual(htmlAttrs['data-auth-theme'], undefined, 'auth-form must let motion engine control data-auth-theme commit timing');
        assert.strictEqual(toggleBtn.getAttribute('aria-pressed'), 'false');
        assert.strictEqual(toggleBtn.getAttribute('data-auth-theme-current'), 'light');

        // Rapid second click BEFORE data-auth-theme flips: reads data-auth-theme-target="light" and requests "dark"
        assert.strictEqual(AuthForm.toggleLocalAuthTheme(fakeDoc, fakeWin), 'dark');
        assert.deepStrictEqual(delegatedCalls, ['light', 'dark']);
        assert.strictEqual(toggleBtn.getAttribute('aria-pressed'), 'true');
        assert.strictEqual(toggleBtn.getAttribute('data-auth-theme-current'), 'dark');
    });

    test('5. ensureBrandGroupedWithCard moves legacy header brand into .auth-brand-slot before .auth-workspace-inner and removes stale grid', () => {
        const makeNode = (id, className = '') => {
            const node = {
                id,
                className,
                parentNode: null,
                children: [],
                appendChild(child) {
                    if (child.parentNode) child.parentNode.removeChild(child);
                    child.parentNode = node;
                    node.children.push(child);
                    return child;
                },
                insertBefore(child, ref) {
                    if (child.parentNode) child.parentNode.removeChild(child);
                    child.parentNode = node;
                    const idx = node.children.indexOf(ref);
                    if (idx >= 0) node.children.splice(idx, 0, child);
                    else node.children.push(child);
                    return child;
                },
                removeChild(child) {
                    const idx = node.children.indexOf(child);
                    if (idx >= 0) node.children.splice(idx, 1);
                    child.parentNode = null;
                    return child;
                },
                contains(target) {
                    return node === target || node.children.some((c) => c.contains(target));
                },
                querySelector(sel) {
                    if (sel === '.auth-brand-slot') {
                        return node.children.find((c) => c.className === 'auth-brand-slot') || null;
                    }
                    return null;
                }
            };
            return node;
        };

        const header = makeNode('authTopbar');
        const oldGrid = makeNode('authTopbarBrandGrid');
        const brand = makeNode('authBrandHeader');
        oldGrid.appendChild(brand);
        header.appendChild(oldGrid);

        const workspacePane = makeNode('workspacePane', 'auth-workspace-pane');
        const workspaceInner = makeNode('workspaceInner', 'auth-workspace-inner');
        workspacePane.appendChild(workspaceInner);

        const fakeDoc = {
            getElementById: (id) => {
                if (id === 'authBrandHeader') return brand;
                if (id === 'authTopbarBrandGrid') return oldGrid.parentNode ? oldGrid : null;
                return null;
            },
            querySelector: (sel) => {
                if (sel === '.auth-workspace-pane') return workspacePane;
                if (sel === '.auth-workspace-inner') return workspaceInner;
                return null;
            },
            createElement: () => makeNode('')
        };

        const result = AuthForm.ensureBrandGroupedWithCard(fakeDoc);
        assert.strictEqual(result, brand);
        assert.strictEqual(header.children.length, 0, 'Stale #authTopbarBrandGrid must be removed from header');
        assert.strictEqual(workspacePane.children.length, 2);
        assert.strictEqual(workspacePane.children[0].className, 'auth-brand-slot');
        assert.strictEqual(workspacePane.children[0].children[0], brand);
        assert.strictEqual(workspacePane.children[1], workspaceInner);

        // Idempotent second call must preserve exact structure
        AuthForm.ensureBrandGroupedWithCard(fakeDoc);
        assert.strictEqual(workspacePane.children.length, 2);
        assert.strictEqual(workspacePane.children[0].children[0], brand);
    });
});
