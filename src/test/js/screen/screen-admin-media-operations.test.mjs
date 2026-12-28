import test from 'node:test';
import assert from 'node:assert/strict';
import progressUi from '../../../main/resources/static/js/screen/screen-admin-hls-progress.js';
import opsUi from '../../../main/resources/static/js/screen/screen-admin-media-operations.js';

function createEl(tag = 'div', id = '') {
    const classes = new Set();
    const attrs = {};
    const listeners = {};
    return {
        tagName: tag.toUpperCase(),
        id,
        style: {},
        textContent: '',
        className: '',
        value: '',
        disabled: false,
        children: [],
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c)
        },
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        appendChild(c) { this.children.push(c); return c; },
        replaceChildren(...args) { this.children = []; args.forEach((a) => this.appendChild(a)); },
        addEventListener(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); },
        removeEventListener(ev, fn) { if (listeners[ev]) listeners[ev] = listeners[ev].filter((x) => x !== fn); },
        dispatchEvent(ev) {
            const type = typeof ev === 'string' ? ev : ev.type;
            (listeners[type] || []).slice().forEach((fn) => fn(ev));
        }
    };
}

test('Phase D Queue UI: renders summary + jobs, polls while active, stops when idle, and attaches CSRF on cancel/retry', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsTableBody',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-ops-123');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const docListeners = {};
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); },
        removeEventListener: (ev, fn) => { if (docListeners[ev]) docListeners[ev] = docListeners[ev].filter((x) => x !== fn); },
        dispatchEvent: (ev) => { (docListeners[ev.type] || []).slice().forEach((fn) => fn(ev)); }
    };

    const timers = [];
    const calls = [];
    let pollPhase = 'ACTIVE';

    const fetchMock = async (url, init = {}) => {
        calls.push({ url, method: init.method || 'GET', headers: init.headers || {} });
        if (url.includes('/cancel')) {
            return { ok: true, status: 200, text: async () => JSON.stringify({ jobId: 'j1', cancelled: true }) };
        }
        if (url.includes('/retry')) {
            return { ok: true, status: 202, text: async () => JSON.stringify({ outcome: 'ENQUEUED', jobId: 'j3' }) };
        }
        const summary = pollPhase === 'ACTIVE'
            ? { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 1, waitingCount: 2, failedCount: 1, recentCompletedCount: 4, storageHealthState: 'HEALTHY' }
            : { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 0, recentCompletedCount: 5, storageHealthState: 'HEALTHY' };
        const items = pollPhase === 'ACTIVE'
            ? [
                { jobId: 'j1', assetId: 'a1', titleName: 'Kiếm Lai', entryTitle: 'Tập 1', episodeNumber: 1, episodeAdminUrl: '/admin/screen/titles/t1/entries/e1', sourceFilename: 'Kiem_Lai_Tap1.mp4', requestedRenditions: ['2160p'], operationKind: 'INITIAL_PUBLICATION', status: 'LEASED', encodingProfile: 'efficient-h264-v1', attemptCount: 1, maxAttempts: 3, cancellable: true, retryEligible: false, checkpointRetained: false, progress: { phase: 'ENCODING_VIDEO', encodePercent: 52 } },
                { jobId: 'j2', assetId: 'a2', titleName: 'Kiếm Lai', entryTitle: 'Tập 2', episodeNumber: 2, episodeAdminUrl: '/admin/screen/titles/t1/entries/e2', sourceFilename: 'Kiem_Lai_Tap2.mp4', requestedRenditions: ['2160p'], operationKind: 'INITIAL_PUBLICATION', status: 'FAILED', encodingProfile: 'efficient-h264-v1', attemptCount: 1, maxAttempts: 3, cancellable: false, retryEligible: true, checkpointRetained: true, lastError: 'R2 403' }
            ]
            : [];
        return { ok: true, status: 200, text: async () => JSON.stringify({ summary, items, page: 0, size: 20, totalElements: items.length, totalPages: items.length > 0 ? 1 : 0 }) };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        confirm: () => true,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(byId.opsActiveCount.textContent, '1');
    assert.equal(byId.opsWaitingCount.textContent, '2');
    assert.match(byId.opsWorkerBadge.textContent, /Đang hoạt động/);
    assert.equal(byId.opsTableBody.children.length, 2);
    assert.equal(timers.length, 1, 'Active queue must schedule consolidated poll');

    // Cancel & Retry attach CSRF headers
    await ctrl.cancelJob({ jobId: 'j1', checkpointRetained: false });
    await ctrl.retryJob({ jobId: 'j2', checkpointRetained: true });
    const cancelCall = calls.find((c) => c.url.includes('/j1/cancel'));
    const retryCall = calls.find((c) => c.url.includes('/j2/retry'));
    assert.equal(cancelCall.headers['X-CSRF-TOKEN'], 'csrf-ops-123');
    assert.equal(retryCall.headers['X-CSRF-TOKEN'], 'csrf-ops-123');

    // Transition to idle -> polling stops completely
    pollPhase = 'IDLE';
    const beforeCount = timers.length;
    await ctrl.loadPage({ isPoll: false });
    assert.equal(timers.length, beforeCount, 'Idle queue must NOT schedule new polls');
    assert.match(byId.opsPollingNote.textContent, /rảnh|dừng/i);
    ctrl.destroy();
});

test('HOTFIX01 Queue UI: ALREADY_SATISFIED retry response shows truthful informational message without claiming a new job was enqueued', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsTableBody',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-ops-456');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const fetchMock = async (url) => {
        if (url.includes('/retry')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    outcome: 'ALREADY_SATISFIED',
                    detail: 'Tất cả mức chất lượng yêu cầu đã sẵn sàng trên gói HLS hiện tại — không cần xử lý lại.'
                })
            };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 1, recentCompletedCount: 1, storageHealthState: 'HEALTHY' },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    await ctrl.retryJob({ jobId: 'j-noop', checkpointRetained: false });
    assert.match(byId.opsAlert.className, /hls-alert-info/);
    assert.match(byId.opsAlert.textContent, /đã sẵn sàng/i);
    ctrl.destroy();
});
