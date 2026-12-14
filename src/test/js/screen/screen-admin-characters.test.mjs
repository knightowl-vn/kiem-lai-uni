import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const adminCharacters = require('../../../main/resources/static/js/screen/screen-admin-characters.js');

function createFakeDom(options = {}) {
    const byId = new Map();
    const docListeners = new Map();

    function makeEl(tagName, id = null, attrs = {}) {
        const listeners = new Map();
        const children = [];
        const node = {
            tagName: tagName.toUpperCase(),
            id,
            className: attrs.class || '',
            attributes: { ...attrs },
            style: {},
            hidden: attrs.hidden === '' || attrs.hidden === true,
            disabled: Boolean(attrs.disabled),
            value: attrs.value || '',
            src: '',
            alt: '',
            href: '',
            target: '',
            rel: '',
            type: '',
            loading: '',
            decoding: '',
            focused: false,
            _textContent: '',
            children,
            get firstChild() {
                return children.length > 0 ? children[0] : null;
            },
            get textContent() {
                if (children.length === 0) return this._textContent;
                return this._textContent + children.map((c) => c.textContent).join(' ');
            },
            set textContent(v) {
                this._textContent = v == null ? '' : String(v);
                children.length = 0;
            },
            get innerHTML() {
                throw new Error('innerHTML should never be read/written for untrusted Wiki data');
            },
            set innerHTML(_v) {
                throw new Error('innerHTML must never be used to render Wiki metadata');
            },
            appendChild(child) {
                children.push(child);
                return child;
            },
            removeChild(child) {
                const idx = children.indexOf(child);
                if (idx >= 0) children.splice(idx, 1);
                return child;
            },
            getAttribute(name) {
                return Object.prototype.hasOwnProperty.call(this.attributes, name)
                    ? this.attributes[name]
                    : null;
            },
            setAttribute(name, val) {
                this.attributes[name] = String(val);
            },
            removeAttribute(name) {
                delete this.attributes[name];
            },
            addEventListener(type, fn) {
                if (!listeners.has(type)) listeners.set(type, []);
                listeners.get(type).push(fn);
            },
            dispatch(type, ev = {}) {
                const list = listeners.get(type) || [];
                for (const fn of list) fn(ev);
            },
            focus() {
                this.focused = true;
            },
            querySelectorAll(predicateFn) {
                const found = [];
                function walk(n) {
                    for (const ch of n.children) {
                        if (predicateFn(ch)) found.push(ch);
                        walk(ch);
                    }
                }
                walk(this);
                return found;
            }
        };
        if (id) byId.set(id, node);
        return node;
    }

    const apiBase = options.apiBase || '/admin/screen/titles/11111111-1111-1111-1111-111111111111/entries/22222222-2222-2222-2222-222222222222/characters';
    const rootEl = makeEl('div', 'hybridTracksSection', { 'data-characters-api': apiBase });
    const panelEl = makeEl('section', 'tabPanelCharacters', options.panelInitiallyVisible ? {} : { hidden: '' });

    const ids = [
        'charactersTabCountBadge',
        'charactersCountBadge',
        'charactersUnsavedBadge',
        'charactersReloadBtn',
        'charactersResetBtn',
        'charactersSaveBtn',
        'charactersArchivedNotice',
        'charactersAlertBox',
        'charactersConflictBox',
        'charactersConflictText',
        'charactersConflictReloadBtn',
        'charactersWikiUnavailableNotice',
        'charactersLoadingState',
        'charactersLoadErrorState',
        'charactersLoadErrorText',
        'charactersRetryBtn',
        'charactersWorkspace',
        'charactersPickerCard',
        'characterSearchForm',
        'characterSearchInput',
        'characterSearchBtn',
        'characterSearchClearBtn',
        'characterSearchStatus',
        'characterSearchResults',
        'charactersEmptyState',
        'charactersSelectedList'
    ];
    for (const id of ids) {
        makeEl('div', id);
    }

    const csrfTokenMeta = makeEl('meta', null, { name: '_csrf', content: 'csrf-token-xyz' });
    const csrfHeaderMeta = makeEl('meta', null, { name: '_csrf_header', content: 'X-CSRF-TOKEN' });

    const doc = {
        getElementById(id) {
            return byId.get(id) || null;
        },
        querySelector(sel) {
            if (sel === 'meta[name="_csrf"]') return csrfTokenMeta;
            if (sel === 'meta[name="_csrf_header"]') return csrfHeaderMeta;
            return null;
        },
        createElement(tag) {
            return makeEl(tag);
        },
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            const list = docListeners.get(type) || [];
            const idx = list.indexOf(fn);
            if (idx >= 0) list.splice(idx, 1);
        },
        dispatchEvent(ev) {
            const list = docListeners.get(ev.type) || [];
            for (const fn of list) fn(ev);
        }
    };

    return { doc, byId, rootEl, panelEl, apiBase };
}

function jsonResponse(status, body) {
    return {
        ok: status >= 200 && status < 300,
        status,
        json: async () => body
    };
}

function deferred() {
    let resolve;
    let reject;
    const promise = new Promise((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

const ENTRY_ID = '22222222-2222-2222-2222-222222222222';
const WIKI_A = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const WIKI_B = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const WIKI_C = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
const WIKI_STALE = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
const WIKI_MISSING = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee';

test('Lazy loading: zero requests on init, single-flight on first activation, cached across tab switches preserving unsaved edits', async () => {
    const dom = createFakeDom();
    const calls = [];
    const firstGet = deferred();

    const fetchFn = (url, opts) => {
        calls.push({ url, method: opts.method });
        return firstGet.promise;
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });

    // Zero network requests before tab activation
    assert.equal(calls.length, 0);

    // Concurrent activation triggers only ONE in-flight GET
    const p1 = ctrl.ensureLoadedOnce();
    const p2 = ctrl.ensureLoadedOnce();
    dom.doc.dispatchEvent({ type: 'screen:admin-tab-changed', detail: { tabKey: 'characters' } });
    assert.equal(calls.length, 1);
    assert.equal(calls[0].method, 'GET');

    firstGet.resolve(jsonResponse(200, {
        titleId: '11111111-1111-1111-1111-111111111111',
        entryId: ENTRY_ID,
        entryStatus: 'DRAFT',
        editable: true,
        characterRevision: 1,
        stateToken: `v1:${ENTRY_ID}:1`,
        maxCharactersPerEntry: 250,
        staleCount: 0,
        wikiDiagnosticsUnavailable: false,
        portraitEnrichmentUnavailable: false,
        items: [{
            associationId: 'a1',
            screenEntryId: ENTRY_ID,
            wikiArticleId: WIKI_A,
            displayOrder: 0,
            diagnosticState: 'ELIGIBLE',
            eligible: true,
            stale: false,
            unavailable: false,
            title: 'Trần Bình An',
            canonicalUrl: '/wiki/character/tran-binh-an',
            displayCoverImageUrl: 'https://cdn.example/tba.webp',
            coverObjectPosition: '50% 30%'
        }]
    }));
    await Promise.all([p1, p2]);

    assert.equal(dom.byId.get('charactersTabCountBadge').textContent, '1');
    assert.equal(ctrl.getState().dirty, false);

    // Make unsaved local edit (add WIKI_B), switch away and back -> zero extra GET, edit preserved!
    ctrl.addCharacterFromSearch({
        character: { wikiArticleId: WIKI_B, title: 'Ninh Diêu', canonicalUrl: '/wiki/character/ninh-dieu' },
        matchedAlias: null
    });
    assert.equal(ctrl.isDirty(), true);

    dom.doc.dispatchEvent({ type: 'screen:admin-tab-changed', detail: { tabKey: 'video' } });
    dom.doc.dispatchEvent({ type: 'screen:admin-tab-changed', detail: { tabKey: 'characters' } });

    assert.equal(calls.length, 1);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_A, WIKI_B]);
    ctrl.destroy();
});

test('Failed initial load exposes retry action and recovers cleanly on retry', async () => {
    const dom = createFakeDom();
    let attempt = 0;
    const fetchFn = async () => {
        attempt++;
        if (attempt === 1) {
            return jsonResponse(503, { code: 'UNAVAILABLE', message: 'Máy chủ tạm bận.' });
        }
        return jsonResponse(200, {
            titleId: '11111111-1111-1111-1111-111111111111',
            entryId: ENTRY_ID,
            entryStatus: 'DRAFT',
            editable: true,
            characterRevision: 0,
            stateToken: `v1:${ENTRY_ID}:0`,
            maxCharactersPerEntry: 250,
            staleCount: 0,
            wikiDiagnosticsUnavailable: false,
            portraitEnrichmentUnavailable: false,
            items: []
        });
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });

    await ctrl.ensureLoadedOnce();
    assert.equal(dom.byId.get('charactersLoadErrorState').hidden, false);
    assert.equal(dom.byId.get('charactersLoadErrorText').textContent, 'Máy chủ tạm bận.');
    assert.equal(dom.byId.get('charactersWorkspace').hidden, true);

    // Retry succeeds -> renders empty state
    dom.byId.get('charactersRetryBtn').dispatch('click');
    await new Promise((r) => setTimeout(r, 0));
    assert.equal(attempt, 2);
    assert.equal(dom.byId.get('charactersLoadErrorState').hidden, true);
    assert.equal(dom.byId.get('charactersWorkspace').hidden, false);
    assert.equal(dom.byId.get('charactersEmptyState').hidden, false);
    ctrl.destroy();
});

test('Bounded search skips blank/unchanged queries, ignores stale out-of-order responses, and escapes Wiki XSS via textContent', async () => {
    const dom = createFakeDom();
    const searchDeferreds = [];
    const fetchCalls = [];

    const fetchFn = (url) => {
        fetchCalls.push(url);
        if (!url.includes('/search')) {
            return Promise.resolve(jsonResponse(200, {
                titleId: '11111111-1111-1111-1111-111111111111',
                entryId: ENTRY_ID,
                entryStatus: 'DRAFT',
                editable: true,
                characterRevision: 0,
                stateToken: `v1:${ENTRY_ID}:0`,
                maxCharactersPerEntry: 250,
                staleCount: 0,
                wikiDiagnosticsUnavailable: false,
                portraitEnrichmentUnavailable: false,
                items: []
            }));
        }
        const d = deferred();
        searchDeferreds.push(d);
        return d.promise;
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });
    await ctrl.ensureLoadedOnce();

    // Blank query -> zero search requests
    await ctrl.performSearch('   ', false);
    assert.equal(searchDeferreds.length, 0);

    // Start slow search #1 ("A") then newer search #2 ("B"); resolve #2 first, then #1 -> #1 ignored!
    const pSlow = ctrl.performSearch('Trần', false);
    const pFast = ctrl.performSearch('Ninh', false);
    assert.equal(searchDeferreds.length, 2);
    assert.ok(fetchCalls[1].includes('limit=20'));

    searchDeferreds[1].resolve(jsonResponse(200, {
        query: 'Ninh',
        maxLimit: 20,
        items: [{
            character: {
                wikiArticleId: WIKI_B,
                title: '<img src=x onerror=alert(1)> Ninh Diêu',
                canonicalUrl: '/wiki/character/ninh-dieu'
            },
            matchedAlias: '<b>Kiếm Tiên</b>'
        }]
    }));
    await pFast;

    searchDeferreds[0].resolve(jsonResponse(200, {
        query: 'Trần',
        maxLimit: 20,
        items: [{
            character: {
                wikiArticleId: WIKI_A,
                title: 'Trần Bình An',
                canonicalUrl: '/wiki/character/tran-binh-an'
            },
            matchedAlias: null
        }]
    }));
    await pSlow;

    // Only newer search #2 ("Ninh") remains displayed; unchanged re-query skips fetch
    assert.equal(ctrl.getState().searchResults.length, 1);
    assert.equal(ctrl.getState().searchResults[0].character.wikiArticleId, WIKI_B);
    assert.ok(dom.byId.get('characterSearchResults').textContent.includes('<img src=x onerror=alert(1)> Ninh Diêu'));

    await ctrl.performSearch('Ninh', false);
    assert.equal(searchDeferreds.length, 2);
    ctrl.destroy();
});

test('Local editing: duplicate prevention, 250-cap enforcement, reorder with keyboard focus, stale retention, UNAVAILABLE vs MISSING, and zero mutation requests before Save', async () => {
    const dom = createFakeDom();
    const putCalls = [];

    const fetchFn = async (url, opts) => {
        if (opts.method === 'PUT') {
            putCalls.push(JSON.parse(opts.body));
            return jsonResponse(200, {});
        }
        return jsonResponse(200, {
            titleId: '11111111-1111-1111-1111-111111111111',
            entryId: ENTRY_ID,
            entryStatus: 'PUBLISHED',
            editable: true,
            characterRevision: 4,
            stateToken: `v1:${ENTRY_ID}:4`,
            maxCharactersPerEntry: 3, // Small bound in test to prove cap enforcement without silent truncation
            staleCount: 2,
            wikiDiagnosticsUnavailable: false,
            portraitEnrichmentUnavailable: false,
            items: [
                {
                    associationId: 'a-stale',
                    screenEntryId: ENTRY_ID,
                    wikiArticleId: WIKI_STALE,
                    displayOrder: 0,
                    diagnosticState: 'DRAFT_CHARACTER',
                    eligible: false,
                    stale: true,
                    unavailable: false,
                    title: 'Nhân Vật Nháp',
                    articleType: 'CHARACTER',
                    wikiStatus: 'DRAFT'
                },
                {
                    associationId: 'a-missing',
                    screenEntryId: ENTRY_ID,
                    wikiArticleId: WIKI_MISSING,
                    displayOrder: 1,
                    diagnosticState: 'MISSING',
                    eligible: false,
                    stale: true,
                    unavailable: false,
                    title: null
                }
            ]
        });
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });
    await ctrl.ensureLoadedOnce();

    // Missing row does NOT fabricate a portrait or character title
    const selectedText = dom.byId.get('charactersSelectedList').textContent;
    assert.ok(selectedText.includes('Bản nháp Wiki'));
    assert.ok(selectedText.includes('Không tìm thấy trên Wiki'));
    assert.ok(selectedText.includes('Bài viết Wiki không còn tồn tại'));

    // Duplicate prevention by stable UUID
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_STALE, title: 'Dup' } }), false);

    // Add 3rd character (hits max=3)
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_A, title: 'Trần Bình An' } }), true);

    // Adding 4th exceeds cap=3 -> rejected without silent truncation
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_B, title: 'Ninh Diêu' } }), false);
    assert.equal(ctrl.getState().editableItems.length, 3);

    // Reorder WIKI_A up (index 2 -> 1) preserves stale WIKI_STALE & WIKI_MISSING and focuses moved control
    assert.equal(ctrl.moveCharacter(2, -1), true);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_STALE, WIKI_A, WIKI_MISSING]);

    // Zero PUT requests during all local edits
    assert.equal(putCalls.length, 0);

    // Reset restores original persisted stale items
    assert.equal(ctrl.resetEdits(), true);
    assert.equal(ctrl.isDirty(), false);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_STALE, WIKI_MISSING]);
    ctrl.destroy();
});

test('Explicit Save: sends CSRF + opaque expectedStateToken, prevents duplicate in-flight saves, adopts authoritative token, handles empty list, and preserves edits on 409 conflict', async () => {
    const dom = createFakeDom();
    const putPayloads = [];
    const putHeaders = [];
    let mode = 'save-success';
    let inFlightSave = null;

    const fetchFn = (url, opts) => {
        if (opts.method === 'GET') {
            return Promise.resolve(jsonResponse(200, {
                titleId: '11111111-1111-1111-1111-111111111111',
                entryId: ENTRY_ID,
                entryStatus: 'DRAFT',
                editable: true,
                characterRevision: mode === 'reloaded-after-conflict' ? 5 : 1,
                stateToken: mode === 'reloaded-after-conflict' ? `v1:${ENTRY_ID}:5` : `v1:${ENTRY_ID}:1`,
                maxCharactersPerEntry: 250,
                staleCount: 0,
                wikiDiagnosticsUnavailable: false,
                portraitEnrichmentUnavailable: false,
                items: [{
                    associationId: 'a1',
                    screenEntryId: ENTRY_ID,
                    wikiArticleId: WIKI_A,
                    displayOrder: 0,
                    diagnosticState: 'ELIGIBLE',
                    eligible: true,
                    stale: false,
                    unavailable: false,
                    title: 'Trần Bình An'
                }]
            }));
        }

        putPayloads.push(JSON.parse(opts.body));
        putHeaders.push(opts.headers);

        if (mode === 'save-success') {
            inFlightSave = deferred();
            return inFlightSave.promise;
        }
        if (mode === 'save-empty') {
            return Promise.resolve(jsonResponse(200, {
                titleId: '11111111-1111-1111-1111-111111111111',
                entryId: ENTRY_ID,
                entryStatus: 'DRAFT',
                characterRevision: 3,
                stateToken: `v1:${ENTRY_ID}:3`,
                mutated: true,
                maxCharactersPerEntry: 250,
                items: []
            }));
        }
        if (mode === 'conflict-409') {
            return Promise.resolve(jsonResponse(409, {
                code: 'SCREEN_ENTRY_CHARACTER_CONFLICT',
                conflictReason: 'STALE_STATE_TOKEN',
                expectedRevision: 3,
                actualRevision: 5,
                message: 'Danh sách nhân vật đã thay đổi.'
            }));
        }
        return Promise.resolve(jsonResponse(500, { message: 'Unexpected' }));
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });
    await ctrl.ensureLoadedOnce();

    // Add WIKI_B locally and trigger two concurrent save calls -> single PUT in flight!
    ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_B, title: 'Ninh Diêu' } });
    const s1 = ctrl.saveChanges();
    const s2 = ctrl.saveChanges();
    assert.equal(putPayloads.length, 1);
    assert.equal(putHeaders[0]['X-CSRF-TOKEN'], 'csrf-token-xyz');
    assert.equal(putPayloads[0].expectedStateToken, `v1:${ENTRY_ID}:1`);
    assert.deepEqual(putPayloads[0].orderedWikiArticleIds, [WIKI_A, WIKI_B]);

    inFlightSave.resolve(jsonResponse(200, {
        titleId: '11111111-1111-1111-1111-111111111111',
        entryId: ENTRY_ID,
        entryStatus: 'DRAFT',
        characterRevision: 2,
        stateToken: `v1:${ENTRY_ID}:2`,
        mutated: true,
        maxCharactersPerEntry: 250,
        items: [
            { associationId: 'a1', screenEntryId: ENTRY_ID, wikiArticleId: WIKI_A, displayOrder: 0 },
            { associationId: 'b1', screenEntryId: ENTRY_ID, wikiArticleId: WIKI_B, displayOrder: 1 }
        ]
    }));
    assert.equal(await s1, true);
    assert.equal(await s2, false);
    assert.equal(ctrl.getState().persisted.stateToken, `v1:${ENTRY_ID}:2`);
    assert.equal(ctrl.isDirty(), false);

    // Clear all -> empty-list save adopts rev=3 token
    mode = 'save-empty';
    ctrl.removeCharacter(1);
    ctrl.removeCharacter(0);
    assert.equal(await ctrl.saveChanges(), true);
    assert.deepEqual(putPayloads[1].orderedWikiArticleIds, []);
    assert.equal(putPayloads[1].expectedStateToken, `v1:${ENTRY_ID}:2`);
    assert.equal(ctrl.getState().persisted.stateToken, `v1:${ENTRY_ID}:3`);

    // 409 Conflict preserves unsaved local edits and shows manual reload button (never auto-resubmits!)
    mode = 'conflict-409';
    ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_C, title: 'Tề Tĩnh Xuân' } });
    assert.equal(await ctrl.saveChanges(), false);
    assert.equal(putPayloads.length, 3);
    assert.equal(dom.byId.get('charactersConflictBox').hidden, false);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_C]);

    // Explicit manual conflict reload fetches latest server state (rev=5)
    mode = 'reloaded-after-conflict';
    dom.byId.get('charactersConflictReloadBtn').dispatch('click');
    await new Promise((r) => setTimeout(r, 0));
    assert.equal(ctrl.getState().persisted.stateToken, `v1:${ENTRY_ID}:5`);
    assert.equal(dom.byId.get('charactersConflictBox').hidden, true);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_A]);
    ctrl.destroy();
});

test('Wiki diagnostics outage shows UNAVAILABLE notice (distinct from MISSING) and ARCHIVED entry renders read-only', async () => {
    const dom = createFakeDom();
    const fetchFn = async () => jsonResponse(200, {
        titleId: '11111111-1111-1111-1111-111111111111',
        entryId: ENTRY_ID,
        entryStatus: 'ARCHIVED',
        editable: false,
        characterRevision: 2,
        stateToken: `v1:${ENTRY_ID}:2`,
        maxCharactersPerEntry: 250,
        staleCount: 0,
        wikiDiagnosticsUnavailable: true,
        portraitEnrichmentUnavailable: false,
        items: [{
            associationId: 'a1',
            screenEntryId: ENTRY_ID,
            wikiArticleId: WIKI_A,
            displayOrder: 0,
            diagnosticState: 'UNAVAILABLE',
            eligible: false,
            stale: false,
            unavailable: true,
            title: null
        }]
    });

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 0
    });
    await ctrl.ensureLoadedOnce();

    assert.equal(dom.byId.get('charactersArchivedNotice').hidden, false);
    assert.equal(dom.byId.get('charactersPickerCard').hidden, true);
    assert.equal(dom.byId.get('charactersSaveBtn').disabled, true);
    assert.equal(dom.byId.get('charactersWikiUnavailableNotice').hidden, false);
    assert.ok(dom.byId.get('charactersSelectedList').textContent.includes('Tạm không kiểm tra được'));
    assert.ok(!dom.byId.get('charactersSelectedList').textContent.includes('Không tìm thấy trên Wiki'));
    ctrl.destroy();
});

test('P1 Reload safety: blocks local add/remove/reorder/reset/save during in-flight reload, blocks overlapping reload during save, preserves edits on failed reload, and restores controls after completion', async () => {
    const dom = createFakeDom();
    let getCount = 0;
    let putCount = 0;
    let pendingReload = null;
    let pendingSave = null;

    const makeListBody = (rev, items, editable = true) => ({
        titleId: '11111111-1111-1111-1111-111111111111',
        entryId: ENTRY_ID,
        entryStatus: editable ? 'DRAFT' : 'ARCHIVED',
        editable,
        characterRevision: rev,
        stateToken: `v1:${ENTRY_ID}:${rev}`,
        maxCharactersPerEntry: 250,
        staleCount: 0,
        wikiDiagnosticsUnavailable: false,
        portraitEnrichmentUnavailable: false,
        items
    });

    const itemA = {
        associationId: 'a1',
        screenEntryId: ENTRY_ID,
        wikiArticleId: WIKI_A,
        displayOrder: 0,
        diagnosticState: 'ELIGIBLE',
        eligible: true,
        stale: false,
        unavailable: false,
        title: 'Trần Bình An'
    };

    const fetchFn = (url, opts) => {
        if (opts.method === 'PUT') {
            putCount++;
            pendingSave = deferred();
            return pendingSave.promise;
        }
        getCount++;
        if (getCount === 1) {
            return Promise.resolve(jsonResponse(200, makeListBody(1, [itemA])));
        }
        pendingReload = deferred();
        return pendingReload.promise;
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 25
    });
    await ctrl.ensureLoadedOnce();
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_A]);

    // Make an unsaved local edit [A, B], then trigger a force reload that stays pending
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_B, title: 'Ninh Diêu' } }), true);
    assert.equal(ctrl.isDirty(), true);

    const reloadFailPromise = ctrl.loadCharacters(true);
    assert.equal(getCount, 2);

    // While reload is pending: controls disabled and ALL local mutations & save must be rejected
    assert.equal(dom.byId.get('characterSearchInput').disabled, true);
    assert.equal(dom.byId.get('characterSearchBtn').disabled, true);
    assert.equal(dom.byId.get('charactersSaveBtn').disabled, true);
    assert.equal(dom.byId.get('charactersResetBtn').disabled, true);
    assert.equal(dom.byId.get('charactersReloadBtn').disabled, true);

    const rowButtonsDuringReload = dom.byId.get('charactersSelectedList')
        .querySelectorAll((n) => n.tagName === 'BUTTON');
    assert.ok(rowButtonsDuringReload.length > 0);
    assert.ok(rowButtonsDuringReload.every((btn) => btn.disabled === true));

    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_C, title: 'Tề Tĩnh Xuân' } }), false);
    assert.equal(ctrl.removeCharacter(0), false);
    assert.equal(ctrl.moveCharacter(1, -1), false);
    assert.equal(ctrl.resetEdits(), false);
    assert.equal(await ctrl.saveChanges(), false);
    assert.equal(putCount, 0);

    // Existing unsaved edits [A, B] remain intact during pending reload
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_A, WIKI_B]);

    // Failed reload preserves prior persisted snapshot, token, AND unsaved edits [A, B], and restores controls
    pendingReload.resolve(jsonResponse(503, { message: 'Lỗi tải lại tạm thời.' }));
    await reloadFailPromise;
    assert.equal(ctrl.getState().persisted.stateToken, `v1:${ENTRY_ID}:1`);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_A, WIKI_B]);
    assert.equal(ctrl.isDirty(), true);
    assert.equal(dom.byId.get('characterSearchInput').disabled, false);
    assert.equal(dom.byId.get('charactersSaveBtn').disabled, false);

    // Reload cannot overlap an active save
    const savePromise = ctrl.saveChanges();
    assert.equal(putCount, 1);
    assert.equal(await ctrl.loadCharacters(true), null);
    assert.equal(getCount, 2); // No overlapping GET started while save is in flight

    pendingSave.resolve(jsonResponse(200, {
        titleId: '11111111-1111-1111-1111-111111111111',
        entryId: ENTRY_ID,
        entryStatus: 'DRAFT',
        characterRevision: 2,
        stateToken: `v1:${ENTRY_ID}:2`,
        mutated: true,
        maxCharactersPerEntry: 250,
        items: [
            { associationId: 'a1', screenEntryId: ENTRY_ID, wikiArticleId: WIKI_A, displayOrder: 0 },
            { associationId: 'b1', screenEntryId: ENTRY_ID, wikiArticleId: WIKI_B, displayOrder: 1 }
        ]
    }));
    assert.equal(await savePromise, true);

    // Successful reload adopts authoritative server snapshot and re-enables editing
    const reloadSuccessPromise = ctrl.loadCharacters(true);
    assert.equal(getCount, 3);
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_C, title: 'Tề Tĩnh Xuân' } }), false);

    pendingReload.resolve(jsonResponse(200, makeListBody(3, [])));
    await reloadSuccessPromise;
    assert.equal(ctrl.getState().persisted.stateToken, `v1:${ENTRY_ID}:3`);
    assert.deepEqual(ctrl.getState().editableItems, []);
    assert.equal(ctrl.addCharacterFromSearch({ character: { wikiArticleId: WIKI_C, title: 'Tề Tĩnh Xuân' } }), true);
    assert.deepEqual(ctrl.getState().editableItems.map((i) => i.wikiArticleId), [WIKI_C]);

    ctrl.destroy();
});

test('P2 Search lifecycle: input change immediately invalidates in-flight/previous results during debounce, prevents obsolete selection, handles A->B->A, unchanged query, empty input, and retry', async () => {
    const dom = createFakeDom();
    const searchCalls = [];

    const fetchFn = (url) => {
        if (!url.includes('/search')) {
            return Promise.resolve(jsonResponse(200, {
                titleId: '11111111-1111-1111-1111-111111111111',
                entryId: ENTRY_ID,
                entryStatus: 'DRAFT',
                editable: true,
                characterRevision: 0,
                stateToken: `v1:${ENTRY_ID}:0`,
                maxCharactersPerEntry: 250,
                staleCount: 0,
                wikiDiagnosticsUnavailable: false,
                portraitEnrichmentUnavailable: false,
                items: []
            }));
        }
        const match = url.match(/[?&]q=([^&]+)/);
        const q = match ? decodeURIComponent(match[1]) : '';
        const d = deferred();
        searchCalls.push({ q, deferred: d });
        return d.promise;
    };

    const ctrl = adminCharacters.initScreenAdminCharacters({
        document: dom.doc,
        fetch: fetchFn,
        debounceMs: 40
    });
    await ctrl.ensureLoadedOnce();

    const searchInput = dom.byId.get('characterSearchInput');
    const searchForm = dom.byId.get('characterSearchForm');

    // 1. Start deferred search for query "Trần" via explicit form submit
    searchInput.value = 'Trần';
    searchForm.dispatch('submit', { preventDefault() {} });
    assert.equal(searchCalls.length, 1);
    assert.equal(searchCalls[0].q, 'Trần');

    // 2. Change input to "Ninh" via real input event BEFORE debounce fires
    searchInput.value = 'Ninh';
    searchInput.dispatch('input');

    // Resolve old query "Trần" DURING the 40ms debounce window -> MUST be ignored!
    searchCalls[0].deferred.resolve(jsonResponse(200, {
        query: 'Trần',
        maxLimit: 20,
        items: [{ character: { wikiArticleId: WIKI_A, title: 'Trần Bình An' }, matchedAlias: null }]
    }));
    await new Promise((r) => setTimeout(r, 5));

    assert.equal(ctrl.getState().searchResults.length, 0);
    assert.equal(dom.byId.get('characterSearchResults').children.length, 0);

    // 3. Wait for debounce to fire for "Ninh", then resolve "Ninh"
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(searchCalls.length, 2);
    assert.equal(searchCalls[1].q, 'Ninh');

    searchCalls[1].deferred.resolve(jsonResponse(200, {
        query: 'Ninh',
        maxLimit: 20,
        items: [{ character: { wikiArticleId: WIKI_B, title: 'Ninh Diêu' }, matchedAlias: null }]
    }));
    await new Promise((r) => setTimeout(r, 5));
    assert.equal(ctrl.getState().searchResults.length, 1);
    assert.equal(dom.byId.get('characterSearchResults').children.length, 1);

    // Grab previously rendered add button for "Ninh" before changing input to "Tề"
    const staleAddBtn = dom.byId.get('characterSearchResults')
        .querySelectorAll((n) => n.tagName === 'BUTTON')[0];
    assert.ok(staleAddBtn);

    // 4. Unchanged normalized query ("  Ninh  ") does NOT clear results or trigger another request
    searchInput.value = '  Ninh  ';
    searchInput.dispatch('input');
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(searchCalls.length, 2);
    assert.equal(ctrl.getState().searchResults.length, 1);

    // 5. Change input to "Tề" -> previously rendered "Ninh" results clear immediately and stale button cannot add!
    searchInput.value = 'Tề';
    searchInput.dispatch('input');
    assert.equal(ctrl.getState().searchResults.length, 0);
    assert.equal(dom.byId.get('characterSearchResults').children.length, 0);
    staleAddBtn.dispatch('click');
    assert.equal(ctrl.getState().editableItems.length, 0);

    // 6. A -> B -> A transition: switch back to "Ninh" before "Tề" debounce fires -> fetches "Ninh" cleanly
    searchInput.value = 'Ninh';
    searchInput.dispatch('input');
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(searchCalls.length, 3);
    assert.equal(searchCalls[2].q, 'Ninh');

    // 7. Old failure cannot overwrite newer query state; explicit retry after failure works
    searchInput.value = 'Tề';
    searchInput.dispatch('input');
    searchCalls[2].deferred.reject(new Error('old network error'));
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(searchCalls.length, 4);
    assert.equal(searchCalls[3].q, 'Tề');
    assert.ok(!dom.byId.get('characterSearchStatus').textContent.includes('Lỗi kết nối'));

    // Fail "Tề", then retry via explicit submit -> issues new request and succeeds
    searchCalls[3].deferred.resolve(jsonResponse(503, { message: 'Wiki bận' }));
    await new Promise((r) => setTimeout(r, 5));
    assert.equal(dom.byId.get('characterSearchStatus').textContent, 'Wiki bận');

    searchForm.dispatch('submit', { preventDefault() {} });
    assert.equal(searchCalls.length, 5);
    assert.equal(searchCalls[4].q, 'Tề');
    searchCalls[4].deferred.resolve(jsonResponse(200, {
        query: 'Tề',
        maxLimit: 20,
        items: [{ character: { wikiArticleId: WIKI_C, title: 'Tề Tĩnh Xuân' }, matchedAlias: null }]
    }));
    await new Promise((r) => setTimeout(r, 5));
    assert.equal(ctrl.getState().searchResults.length, 1);

    // 8. Empty input invalidates pending/rendered results immediately
    searchInput.value = '   ';
    searchInput.dispatch('input');
    assert.equal(ctrl.getState().searchResults.length, 0);
    assert.equal(dom.byId.get('characterSearchResults').children.length, 0);

    ctrl.destroy();
});
