import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const ScreenPublicCharacters = require('../../../main/resources/static/js/screen/screen-public-characters.js');

function createClassList(initial = []) {
    const set = new Set(initial);
    return {
        add: (...names) => names.forEach((n) => set.add(n)),
        remove: (...names) => names.forEach((n) => set.delete(n)),
        contains: (name) => set.has(name),
        toString: () => Array.from(set).join(' ')
    };
}

function createFakeElement(tagName, id = null, initialClasses = []) {
    const attrs = new Map();
    if (id) attrs.set('id', id);
    const listeners = new Map();
    const el = {
        tagName: tagName.toUpperCase(),
        id: id || '',
        className: initialClasses.join(' '),
        classList: createClassList(initialClasses),
        style: {},
        children: [],
        parentNode: null,
        textContent: '',
        focused: false,
        get firstChild() {
            return this.children.length > 0 ? this.children[0] : null;
        },
        setAttribute(name, value) {
            attrs.set(name, String(value));
            if (name === 'class') {
                this.className = String(value);
            }
        },
        getAttribute(name) {
            return attrs.has(name) ? attrs.get(name) : null;
        },
        removeAttribute(name) {
            attrs.delete(name);
        },
        hasAttribute(name) {
            return attrs.has(name);
        },
        appendChild(child) {
            child.parentNode = this;
            this.children.push(child);
            return child;
        },
        removeChild(child) {
            const idx = this.children.indexOf(child);
            if (idx >= 0) {
                this.children.splice(idx, 1);
                child.parentNode = null;
            }
            return child;
        },
        addEventListener(type, fn) {
            if (!listeners.has(type)) listeners.set(type, new Set());
            listeners.get(type).add(fn);
        },
        removeEventListener(type, fn) {
            if (listeners.has(type)) listeners.get(type).delete(fn);
        },
        dispatchEvent(event) {
            const set = listeners.get(event.type);
            if (!set) return;
            for (const fn of Array.from(set)) {
                fn(event);
            }
        },
        click() {
            this.dispatchEvent({ type: 'click', preventDefault() {} });
        },
        focus() {
            this.focused = true;
        },
        listenerCount(type) {
            return listeners.has(type) ? listeners.get(type).size : 0;
        }
    };
    return el;
}

function createFakeDocument(charactersUrl = '/api/screen/titles/kiem-lai-1/characters') {
    const tabEpisodes = createFakeElement('button', 'tab-episodes', ['screen-tab-btn', 'is-active']);
    tabEpisodes.setAttribute('aria-selected', 'true');
    tabEpisodes.setAttribute('tabindex', '0');

    const tabCharacters = createFakeElement('button', 'tab-characters', ['screen-tab-btn']);
    tabCharacters.setAttribute('aria-selected', 'false');
    tabCharacters.setAttribute('tabindex', '-1');

    const panelEpisodes = createFakeElement('div', 'panel-episodes', ['screen-tab-panel', 'is-active']);

    const panelCharacters = createFakeElement('div', 'panel-characters', ['screen-tab-panel']);
    panelCharacters.setAttribute('hidden', '');
    panelCharacters.setAttribute('aria-busy', 'false');
    panelCharacters.setAttribute('data-characters-url', charactersUrl);

    const statusEl = createFakeElement('div', 'screenTitleCharactersStatus');
    const contentEl = createFakeElement('div', 'screenTitleCharactersContent');
    panelCharacters.appendChild(statusEl);
    panelCharacters.appendChild(contentEl);

    const byId = new Map([
        ['tab-episodes', tabEpisodes],
        ['tab-characters', tabCharacters],
        ['panel-episodes', panelEpisodes],
        ['panel-characters', panelCharacters],
        ['screenTitleCharactersStatus', statusEl],
        ['screenTitleCharactersContent', contentEl]
    ]);

    return {
        getElementById: (id) => byId.get(id) || null,
        createElement: (tag) => createFakeElement(tag),
        elements: { tabEpisodes, tabCharacters, panelEpisodes, panelCharacters, statusEl, contentEl }
    };
}

function findAll(node, predicate, acc = []) {
    if (!node) return acc;
    if (predicate(node)) acc.push(node);
    for (const child of node.children || []) {
        findAll(child, predicate, acc);
    }
    return acc;
}

function createDeferred() {
    let resolve;
    let reject;
    const promise = new Promise((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

test('K3 JS: zero network requests during initial render before Characters tab is first activated', () => {
    const doc = createFakeDocument();
    let fetchCalls = 0;
    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: async () => {
            fetchCalls++;
            return { ok: true, json: async () => ({ items: [] }) };
        }
    });

    assert.equal(fetchCalls, 0);
    assert.equal(ctrl.getState().activeTab, 'episodes');
    assert.equal(ctrl.getState().hasLoadedSuccess, false);
    ctrl.destroy();
});

test('K3 JS: single-flight first load + page-local cache reuse across tab switches', async () => {
    const doc = createFakeDocument('/api/screen/titles/kiem-lai-1/characters');
    const deferred = createDeferred();
    const fetchedUrls = [];

    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: (url) => {
            fetchedUrls.push(url);
            return deferred.promise;
        }
    });

    // Rapid clicks while in-flight trigger only ONE GET request
    doc.elements.tabCharacters.click();
    doc.elements.tabCharacters.click();
    ctrl.loadCharacters(false);

    assert.equal(fetchedUrls.length, 1);
    assert.equal(fetchedUrls[0], '/api/screen/titles/kiem-lai-1/characters');
    assert.equal(doc.elements.panelCharacters.getAttribute('aria-busy'), 'true');
    assert.equal(ctrl.getState().inFlight, true);

    deferred.resolve({
        ok: true,
        json: async () => ({
            items: [
                {
                    wikiArticleId: '11111111-1111-1111-1111-111111111111',
                    title: 'Trần Bình An',
                    canonicalUrl: '/wiki/character/tran-binh-an',
                    displayCoverImageUrl: 'https://cdn.example.com/tba.webp',
                    fallbackCoverImageUrl: '/media/assets/a1/content',
                    coverObjectPosition: '40% 20%'
                },
                {
                    wikiArticleId: '22222222-2222-2222-2222-222222222222',
                    title: 'Ninh Diêu',
                    canonicalUrl: '/wiki/character/ninh-dieu',
                    displayCoverImageUrl: null,
                    fallbackCoverImageUrl: null,
                    coverObjectPosition: '50% 50%'
                }
            ]
        })
    });

    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(ctrl.getState().hasLoadedSuccess, true);
    assert.equal(ctrl.getState().cachedCount, 2);
    assert.equal(doc.elements.panelCharacters.getAttribute('aria-busy'), 'false');

    const cards = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-card');
    assert.equal(cards.length, 2);
    assert.equal(cards[0].href, '/wiki/character/tran-binh-an');
    assert.equal(cards[1].href, '/wiki/character/ninh-dieu');

    // Switch back to Episodes and return to Characters -> ZERO extra network requests!
    doc.elements.tabEpisodes.click();
    assert.equal(doc.elements.panelCharacters.hasAttribute('hidden'), true);
    doc.elements.tabCharacters.click();
    assert.equal(doc.elements.panelCharacters.hasAttribute('hidden'), false);
    assert.equal(fetchedUrls.length, 1);

    ctrl.destroy();
    assert.equal(doc.elements.tabCharacters.listenerCount('click'), 0);
});

test('K3 JS: keyboard navigation (ArrowRight/ArrowLeft/Home/End) switches tabs and lazily loads once', async () => {
    const doc = createFakeDocument();
    let fetchCalls = 0;
    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: async () => {
            fetchCalls++;
            return { ok: true, json: async () => ({ items: [] }) };
        }
    });

    let prevented = false;
    doc.elements.tabEpisodes.dispatchEvent({
        type: 'keydown',
        key: 'ArrowRight',
        preventDefault() { prevented = true; }
    });
    assert.equal(prevented, true);
    assert.equal(doc.elements.tabCharacters.focused, true);
    assert.equal(ctrl.getState().activeTab, 'characters');

    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(fetchCalls, 1);
    const emptyTitles = findAll(doc.elements.contentEl, (el) => el.className === 'screen-empty-title');
    assert.equal(emptyTitles.length, 1);
    assert.match(emptyTitles[0].textContent, /Chưa có nhân vật/);

    // No retry button on confirmed empty state
    const retryBtns = findAll(doc.elements.contentEl, (el) => el.className.includes('screen-character-retry-btn'));
    assert.equal(retryBtns.length, 0);

    // ArrowLeft returns to Episodes
    doc.elements.tabCharacters.dispatchEvent({
        type: 'keydown',
        key: 'ArrowLeft',
        preventDefault() {}
    });
    assert.equal(doc.elements.tabEpisodes.focused, true);
    assert.equal(ctrl.getState().activeTab, 'episodes');
    ctrl.destroy();
});

test('K3 JS: HTTP 503 and malformed JSON render honest unavailable state with Retry and recover cleanly', async () => {
    const doc = createFakeDocument();
    let attempt = 0;
    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: async () => {
            attempt++;
            if (attempt === 1) {
                return {
                    ok: false,
                    status: 503,
                    json: async () => ({ code: 'WIKI_CHARACTER_LOOKUP_UNAVAILABLE', message: 'Wiki tạm ngưng' })
                };
            }
            if (attempt === 2) {
                return { ok: true, status: 200, json: async () => ({ unexpected: true }) };
            }
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    items: [{ wikiArticleId: 'id-1', title: 'Tề Tĩnh Xuân', canonicalUrl: '/wiki/character/te-tinh-xuan' }]
                })
            };
        }
    });

    // Attempt 1 -> 503 unavailable
    doc.elements.tabCharacters.click();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(ctrl.getState().hasLoadedSuccess, false);
    let alerts = findAll(doc.elements.contentEl, (el) => el.getAttribute('role') === 'alert');
    assert.equal(alerts.length, 1);
    let retryBtns = findAll(doc.elements.contentEl, (el) => el.className.includes('screen-character-retry-btn'));
    assert.equal(retryBtns.length, 1);

    // Attempt 2 -> malformed payload -> still unavailable (never fabricates empty!)
    retryBtns[0].click();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(ctrl.getState().hasLoadedSuccess, false);
    retryBtns = findAll(doc.elements.contentEl, (el) => el.className.includes('screen-character-retry-btn'));
    assert.equal(retryBtns.length, 1);

    // Attempt 3 -> recovers cleanly!
    retryBtns[0].click();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(attempt, 3);
    assert.equal(ctrl.getState().hasLoadedSuccess, true);
    const names = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-card-name');
    assert.equal(names.length, 1);
    assert.equal(names[0].textContent, 'Tề Tĩnh Xuân');
    ctrl.destroy();
});

test('K3 JS: stale async response fencing ignores response settling after destroy()', async () => {
    const doc = createFakeDocument();
    const slowDeferred = createDeferred();
    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: () => slowDeferred.promise
    });

    doc.elements.tabCharacters.click();
    ctrl.destroy();

    slowDeferred.resolve({
        ok: true,
        json: async () => ({
            items: [{ wikiArticleId: 'stale-1', title: 'Stale Character', canonicalUrl: '/wiki/character/stale' }]
        })
    });

    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    const cards = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-card');
    assert.equal(cards.length, 0);
    assert.equal(ctrl.getState().hasLoadedSuccess, false);
});

test('K3 JS: XSS-safe textContent rendering, unsafe URL rejection, and portrait primary -> fallback -> initials chain', async () => {
    const doc = createFakeDocument();
    const ctrl = ScreenPublicCharacters.init({
        document: doc,
        fetch: async () => ({
            ok: true,
            json: async () => ({
                items: [
                    {
                        wikiArticleId: 'xss-1',
                        title: '<img src=x onerror=alert(1)>',
                        canonicalUrl: 'javascript:alert(1)',
                        displayCoverImageUrl: 'https://cdn.example.com/primary.webp',
                        fallbackCoverImageUrl: '/media/assets/fallback/content',
                        coverObjectPosition: '25% 75%'
                    }
                ]
            })
        })
    });

    doc.elements.tabCharacters.click();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    // Unsafe javascript: URL must NOT produce an <a> tag!
    const cards = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-card');
    assert.equal(cards.length, 1);
    assert.equal(cards[0].tagName, 'DIV');
    assert.equal(cards[0].href, undefined);

    // Title stored safely as textContent without HTML parsing
    const names = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-card-name');
    assert.equal(names[0].textContent, '<img src=x onerror=alert(1)>');

    // Portrait fallback chain: primary -> fallback -> initials placeholder
    const imgs = findAll(doc.elements.contentEl, (el) => el.tagName === 'IMG');
    assert.equal(imgs.length, 1);
    assert.equal(imgs[0].src, 'https://cdn.example.com/primary.webp');
    assert.equal(imgs[0].style.objectPosition, '25% 75%');

    // First error switches to fallbackCoverImageUrl
    imgs[0].dispatchEvent({ type: 'error' });
    assert.equal(imgs[0].src, '/media/assets/fallback/content');

    // Second error hides image and reveals initials fallback span
    imgs[0].dispatchEvent({ type: 'error' });
    assert.equal(imgs[0].style.display, 'none');
    const fallbacks = findAll(doc.elements.contentEl, (el) => el.className === 'screen-character-avatar-fallback');
    assert.equal(fallbacks.length, 1);
    assert.equal(fallbacks[0].style.display, 'flex');

    ctrl.destroy();
});
