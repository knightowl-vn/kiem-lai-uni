import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const stagedRepl = require('../../../main/resources/static/js/screen/screen-admin-staged-replacement.js');

const ENTRY_ID = '22222222-2222-2222-2222-222222222222';
const ACTIVE_VIDEO_ID = '11111111-1111-1111-1111-111111111111';
const CANDIDATE_VIDEO_ID = '33333333-3333-3333-3333-333333333333';
const CANDIDATE_ORIG_AUDIO_ID = '44444444-4444-4444-4444-444444444444';
const CANDIDATE_DUB_AUDIO_ID = '55555555-5555-5555-5555-555555555555';
const REPL_ID_1 = '66666666-6666-6666-6666-666666666666';
const REPL_ID_2 = '77777777-7777-7777-7777-777777777777';
const JOB_ID = '88888888-8888-8888-8888-888888888888';

function sampleReplacement(overrides = {}) {
    return {
        replacementId: REPL_ID_1,
        screenEntryId: ENTRY_ID,
        idempotencyKey: 'stage-key-1',
        supersedesReplacementId: null,
        candidateGeneration: 1,
        status: 'STAGED',
        baseLiveVideoMediaAssetId: ACTIVE_VIDEO_ID,
        baseLiveVideoVersionNumber: 1,
        candidateVideoMediaAssetId: CANDIDATE_VIDEO_ID,
        candidateVideoVersionNumber: 1,
        candidateVideoRelativePath: 'ep01-remaster.mp4',
        candidateVideoDurationSeconds: 1215,
        candidateOriginalAudioMediaAssetId: CANDIDATE_ORIG_AUDIO_ID,
        candidateOriginalAudioLanguage: 'zh',
        candidateOriginalAudioLabel: 'Tập 01 - Âm thanh gốc',
        candidateDubbedAudioMediaAssetId: null,
        candidateDubbedAudioRelativePath: null,
        optionalDubStatus: 'NONE',
        dubFailureReason: null,
        archiveSupersededOriginalAudio: true,
        updateDurationOnCutover: false,
        packagingJobId: JOB_ID,
        packagingJobCreatedAt: '2026-12-08T12:00:00Z',
        packagingJobStatus: 'PENDING',
        packagingJobAttemptCount: 0,
        packagingJobMaxAttempts: 3,
        failureCode: null,
        failureReason: null,
        createdAt: '2026-12-08T12:00:00Z',
        updatedAt: '2026-12-08T12:00:00Z',
        readyAt: null,
        cutoverAt: null,
        cancelledAt: null,
        failedAt: null,
        supersededAt: null,
        persistenceVersion: 1,
        reviewWarnings: [],
        ...overrides
    };
}

function sampleSummary(overrides = {}) {
    return {
        stagedReplacementEnabled: true,
        titleId: '11111111-1111-1111-1111-000000000001',
        entryId: ENTRY_ID,
        entryStatus: 'PUBLISHED',
        activeVideoMediaAssetId: ACTIVE_VIDEO_ID,
        activeDurationSeconds: 1200,
        currentReplacement: null,
        recentReplacements: [],
        ...overrides
    };
}

function makeJsonResponse(status, body) {
    return {
        ok: status >= 200 && status < 300,
        status,
        text: () => Promise.resolve(body == null ? '' : (typeof body === 'string' ? body : JSON.stringify(body)))
    };
}

function createFakeDomHarness() {
    const elements = new Map();
    const docListeners = new Map();
    const winListeners = new Map();
    const dispatchedDocEvents = [];

    function makeElement(id, tag = 'div', attrs = {}) {
        const listeners = new Map();
        const el = {
            id,
            tagName: tag.toUpperCase(),
            attributes: { ...attrs },
            style: {},
            className: '',
            textContent: '',
            title: '',
            disabled: false,
            hidden: false,
            checked: false,
            value: '',
            children: [],
            focused: false,
            getAttribute(name) {
                return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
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
            dispatch(type, event = {}) {
                const list = listeners.get(type) || [];
                for (const fn of list) fn(event);
            },
            replaceChildren() {
                this.children = [];
            },
            appendChild(child) {
                this.children.push(child);
                return child;
            },
            focus() {
                this.focused = true;
            }
        };
        if (id) elements.set(id, el);
        return el;
    }

    const section = makeElement('stagedReplacementSection', 'section', {
        'data-replacement-api': '/admin/screen/titles/t1/entries/e1/video-replacements',
        'data-local-first-api': '/admin/screen/titles/t1/entries/e1/local-first',
        'data-staged-replacement-enabled': 'true',
        'data-local-first-enabled': 'true',
        'data-entry-status': 'PUBLISHED',
        'data-title-status': 'PUBLISHED',
        'data-active-video-asset-id': ACTIVE_VIDEO_ID,
        'data-active-duration-seconds': '1200',
        'data-default-original-audio-name': 'Tập 01 - Âm thanh gốc',
        'data-default-dubbed-audio-name': 'Tập 01 - Lồng tiếng'
    });

    const openBtn = makeElement('openStagedReplacementBtn', 'button', { 'aria-expanded': 'false' });
    const manualRefreshBtn = makeElement('stagedReplManualRefreshBtn', 'button');
    const statusBadge = makeElement('stagedReplStatusBadge', 'span');
    const alertBox = makeElement('stagedReplAlert', 'div');
    const errorBanner = makeElement('stagedReplErrorBanner', 'div');

    const drawer = makeElement('stagedReplacementDrawer', 'div');
    drawer.style.display = 'none';
    const refreshSourcesBtn = makeElement('stagedReplRefreshSourcesBtn', 'button');
    const sourcesStatusText = makeElement('stagedReplSourcesStatusText', 'div');
    const form = makeElement('stagedReplacementForm', 'form');
    const videoSelect = makeElement('stagedReplVideoSelect', 'select');
    const selectedVideoMeta = makeElement('stagedReplSelectedVideoMeta', 'div');
    const dubSelect = makeElement('stagedReplDubSelect', 'select');
    const selectedDubMeta = makeElement('stagedReplSelectedDubMeta', 'div');
    const startBtn = makeElement('stagedReplStartBtn', 'button');
    const cancelDrawerBtn = makeElement('stagedReplCancelDrawerBtn', 'button');

    const statusCard = makeElement('stagedReplStatusCard', 'div');
    const candidateFileEl = makeElement('stagedReplCandidateFile', 'div');
    const stateDescEl = makeElement('stagedReplStateDescription', 'div');
    const candidateMetaEl = makeElement('stagedReplCandidateMeta', 'div');
    const progressWrap = makeElement('stagedReplProgressWrap', 'div');
    const progressMessage = makeElement('stagedReplProgressMessage', 'div');
    const pollingNote = makeElement('stagedReplPollingNote', 'div');
    const dubNotice = makeElement('stagedReplDubNotice', 'div');
    const warningsBox = makeElement('stagedReplWarningsBox', 'div');
    const warningsList = makeElement('stagedReplWarningsList', 'ul');
    const cutoverBtn = makeElement('stagedReplCutoverBtn', 'button');
    const recoverBtn = makeElement('stagedReplRecoverBtn', 'button');
    const retryBtn = makeElement('stagedReplRetryBtn', 'button');
    const cancelBtn = makeElement('stagedReplCancelBtn', 'button');
    const techDetails = makeElement('stagedReplTechnicalDetails', 'details');
    const techGrid = makeElement('stagedReplTechGrid', 'div');

    const cutoverDialog = makeElement('stagedReplCutoverDialog', 'div');
    cutoverDialog.hidden = true;
    const cutoverSummary = makeElement('stagedReplCutoverSummary', 'div');
    const cutoverWarningsWrap = makeElement('stagedReplCutoverWarningsWrap', 'div');
    const cutoverWarnings = makeElement('stagedReplCutoverWarnings', 'ul');
    const updateDurationCheckbox = makeElement('stagedReplUpdateDurationCheckbox', 'input');
    const durationComparison = makeElement('stagedReplDurationComparison', 'span');
    const cancelCutoverBtn = makeElement('stagedReplCancelCutoverBtn', 'button');
    const confirmCutoverBtn = makeElement('stagedReplConfirmCutoverBtn', 'button');
    const entryDurationValue = makeElement('entryDurationValue', 'span');
    entryDurationValue.textContent = '1200 giây';

    const csrfTokenMeta = { getAttribute: (n) => (n === 'content' ? 'test-csrf-token' : null) };
    const csrfHeaderMeta = { getAttribute: (n) => (n === 'content' ? 'X-CSRF-TOKEN' : null) };

    const doc = {
        hidden: false,
        activeElement: openBtn,
        getElementById(id) {
            return elements.get(id) || null;
        },
        querySelector(sel) {
            if (sel === 'meta[name="_csrf"]') return csrfTokenMeta;
            if (sel === 'meta[name="_csrf_header"]') return csrfHeaderMeta;
            return null;
        },
        createElement(tag) {
            return makeElement(null, tag);
        },
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        dispatch(type, event = {}) {
            const list = docListeners.get(type) || [];
            for (const fn of list) fn(event);
        },
        dispatchEvent(ev) {
            dispatchedDocEvents.push(ev);
            const list = docListeners.get(ev.type) || [];
            for (const fn of list) fn(ev);
            return true;
        }
    };

    const win = {
        confirmResult: true,
        reloadCount: 0,
        location: {
            reload() {
                win.reloadCount += 1;
            }
        },
        confirm() {
            return this.confirmResult;
        },
        addEventListener(type, fn) {
            if (!winListeners.has(type)) winListeners.set(type, []);
            winListeners.get(type).push(fn);
        },
        dispatch(type, event = {}) {
            const list = winListeners.get(type) || [];
            for (const fn of list) fn(event);
        }
    };

    const scheduledTimers = [];
    let nextTimerId = 1;
    function fakeSetTimeout(fn, delay) {
        const id = nextTimerId++;
        scheduledTimers.push({ id, fn, delay, cleared: false });
        return id;
    }
    function fakeClearTimeout(id) {
        for (const t of scheduledTimers) {
            if (t.id === id) t.cleared = true;
        }
    }
    function activeTimers() {
        return scheduledTimers.filter((t) => !t.cleared);
    }

    async function flushMicrotasks() {
        for (let i = 0; i < 30; i++) {
            await Promise.resolve();
        }
    }

    return {
        doc,
        win,
        dispatchedDocEvents,
        section,
        openBtn,
        manualRefreshBtn,
        statusBadge,
        alertBox,
        errorBanner,
        drawer,
        sourcesStatusText,
        form,
        videoSelect,
        selectedVideoMeta,
        dubSelect,
        selectedDubMeta,
        startBtn,
        statusCard,
        candidateFileEl,
        stateDescEl,
        progressWrap,
        pollingNote,
        dubNotice,
        warningsBox,
        warningsList,
        cutoverBtn,
        recoverBtn,
        retryBtn,
        cancelBtn,
        cutoverDialog,
        cutoverWarningsWrap,
        cutoverWarnings,
        updateDurationCheckbox,
        cancelCutoverBtn,
        confirmCutoverBtn,
        entryDurationValue,
        scheduledTimers,
        fakeSetTimeout,
        fakeClearTimeout,
        activeTimers,
        flushMicrotasks
    };
}

async function withDomEnvironment(harness, fetchImpl, testFn) {
    const prevDocument = globalThis.document;
    const prevWindow = globalThis.window;
    const prevFetch = globalThis.fetch;
    const prevSetTimeout = globalThis.setTimeout;
    const prevClearTimeout = globalThis.clearTimeout;
    globalThis.document = harness.doc;
    globalThis.window = harness.win;
    globalThis.fetch = fetchImpl;
    globalThis.setTimeout = harness.fakeSetTimeout;
    globalThis.clearTimeout = harness.fakeClearTimeout;
    try {
        await testFn();
    } finally {
        globalThis.document = prevDocument;
        globalThis.window = prevWindow;
        globalThis.fetch = prevFetch;
        globalThis.setTimeout = prevSetTimeout;
        globalThis.clearTimeout = prevClearTimeout;
    }
}

test('pure helpers cover all 8 states, optional dub semantics, poll schedule, payloads, and path sanitization', () => {
    assert.equal(stagedRepl.computePollDelayMs(0), 4000);
    assert.equal(stagedRepl.computePollDelayMs(1), 8000);
    assert.equal(stagedRepl.computePollDelayMs(2), 15000);
    assert.equal(stagedRepl.computePollDelayMs(3), 30000);
    assert.equal(stagedRepl.computePollDelayMs(20), 30000);
    assert.equal(stagedRepl.MAX_POLL_ATTEMPTS, 30);

    for (const st of ['STAGED', 'PACKAGING', 'READY_FOR_CUTOVER', 'CUTOVER_COMMITTED', 'FAILED', 'CANCELLED', 'SUPERSEDED']) {
        const meta = stagedRepl.resolveReplacementStateMeta({ status: st });
        assert.equal(meta.key, st);
        assert.ok(meta.label.length > 0);
    }
    assert.equal(stagedRepl.resolveReplacementStateMeta(null).key, 'NONE');

    // Optional dub states
    assert.equal(stagedRepl.resolveOptionalDubMeta({ optionalDubStatus: 'NONE' }), null);
    assert.equal(stagedRepl.resolveOptionalDubMeta({ optionalDubStatus: 'PENDING' }).blocksCutover, true);
    assert.equal(stagedRepl.resolveOptionalDubMeta({ optionalDubStatus: 'READY' }).blocksCutover, false);
    assert.equal(stagedRepl.resolveOptionalDubMeta({ optionalDubStatus: 'FAILED', dubFailureReason: 'Bad codec' }).blocksCutover, false);

    // Cutover gating when optional dub is PENDING vs FAILED
    assert.equal(stagedRepl.canCommitCutover(sampleReplacement({ status: 'READY_FOR_CUTOVER', optionalDubStatus: 'PENDING' })), false);
    assert.equal(stagedRepl.canCommitCutover(sampleReplacement({ status: 'READY_FOR_CUTOVER', optionalDubStatus: 'FAILED' })), true);
    assert.equal(stagedRepl.shouldPollReplacement(sampleReplacement({ status: 'READY_FOR_CUTOVER', optionalDubStatus: 'PENDING' })), true);
    assert.equal(stagedRepl.shouldPollReplacement(sampleReplacement({ status: 'READY_FOR_CUTOVER', optionalDubStatus: 'READY' })), false);

    // Payload builders
    const stagePayload = stagedRepl.buildStagePayload({
        idempotencyKey: 'k-1',
        candidateVideoRelativePath: 'ep01-v2.mp4',
        candidateDubbedAudioRelativePath: 'audio/dub-vi.m4a',
        originalAudioLabel: 'Tập 01 - Âm thanh gốc',
        dubbedAudioLabel: 'Tập 01 - Lồng tiếng'
    });
    assert.equal(stagePayload.idempotencyKey, 'k-1');
    assert.equal(stagePayload.candidateVideoRelativePath, 'ep01-v2.mp4');
    assert.equal(stagePayload.candidateDubbedAudioRelativePath, 'audio/dub-vi.m4a');
    assert.equal(stagePayload.updateDurationOnCutover, false);

    const cutoverPayload = stagedRepl.buildCutoverPayload(
        sampleReplacement({ candidateGeneration: 3, persistenceVersion: 7 }),
        false
    );
    assert.deepEqual(cutoverPayload, {
        expectedGeneration: 3,
        expectedPersistenceVersion: 7,
        updateDurationOnCutover: false
    });

    // Safe error formatting sanitizes Windows & Unix absolute paths
    const errWin = stagedRepl.formatReplacementApiError(400, {
        code: 'INVALID_REPLACEMENT_REQUEST',
        message: 'Cannot read C:\\secret\\media\\ep01.mp4 or /var/private/media/ep01.mp4'
    });
    assert.equal(errWin.message.includes('C:\\secret'), false);
    assert.equal(errWin.message.includes('/var/private'), false);
    assert.match(errWin.message, /\[local-media\]/);
});

test('stage submission reuses stable idempotency key across uncertain network error and handles 202 Accepted', async () => {
    const harness = createFakeDomHarness();
    const postedKeys = [];
    let stageAttempt = 0;

    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        if (method === 'GET' && url.endsWith('/video-replacements')) {
            return Promise.resolve(makeJsonResponse(200, sampleSummary()));
        }
        if (method === 'GET' && url.endsWith('/local-first/sources')) {
            return Promise.resolve(makeJsonResponse(200, {
                enabled: true,
                sources: [
                    { relativePath: 'ep01-v2.mp4', filename: 'ep01-v2.mp4', sizeBytes: 1048576, mediaKind: 'VIDEO' },
                    { relativePath: 'dub-vi.m4a', filename: 'dub-vi.m4a', sizeBytes: 512000, mediaKind: 'AUDIO' }
                ]
            }));
        }
        if (method === 'POST' && url.endsWith('/video-replacements')) {
            const parsed = JSON.parse(opts.body);
            postedKeys.push(parsed.idempotencyKey);
            stageAttempt++;
            if (stageAttempt === 1) {
                return Promise.reject(new Error('Network timeout'));
            }
            // Attempt 2 returns 202 Accepted (inProgressAccepted=true)
            return Promise.resolve(makeJsonResponse(202, {
                inProgressAccepted: true,
                replacement: sampleReplacement({
                    status: 'STAGED',
                    packagingJobStatus: 'RESERVED',
                    candidateVideoRelativePath: 'ep01-v2.mp4',
                    candidateDubbedAudioRelativePath: 'dub-vi.m4a',
                    optionalDubStatus: 'PENDING'
                })
            }));
        }
        return Promise.resolve(makeJsonResponse(404, {}));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        stagedRepl.initStagedReplacementAdmin();
        await harness.flushMicrotasks();

        // Open drawer -> loads local sources
        harness.openBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(harness.drawer.style.display, 'block');
        assert.equal(harness.openBtn.getAttribute('aria-expanded'), 'true');

        harness.videoSelect.value = 'ep01-v2.mp4';
        harness.dubSelect.value = 'dub-vi.m4a';

        // Submit #1 fails with network error -> key preserved
        harness.form.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();
        assert.equal(postedKeys.length, 1);
        assert.match(harness.errorBanner.textContent, /không tạo bản trùng lặp/);

        // Submit #2 reuses exact same idempotency key and receives 202 Accepted
        harness.form.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();
        assert.equal(postedKeys.length, 2);
        assert.equal(postedKeys[1], postedKeys[0]);

        // 202 Accepted keeps STAGED, schedules polling, does NOT enable cutover
        assert.equal(harness.statusBadge.textContent, 'Đang chuẩn bị bản mới');
        assert.equal(harness.progressWrap.style.display, 'block');
        assert.equal(harness.cutoverBtn.style.display, 'none');
        assert.equal(harness.activeTimers().length, 1);
        assert.equal(harness.activeTimers()[0].delay, 4000);

        // Changing selection resets idempotency key for next explicit stage action
        harness.videoSelect.value = 'ep01-v3.mp4';
        harness.videoSelect.dispatch('change');
        harness.win.dispatch('pagehide');
    });
});

test('polling transitions STAGED -> PACKAGING -> READY_FOR_CUTOVER, enforces poll cap without false failure, and fences stale responses', async () => {
    const harness = createFakeDomHarness();
    let resolveDelayedPoll;
    let pollCounter = 0;

    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        if (method === 'GET' && url.endsWith('/video-replacements')) {
            pollCounter++;
            if (pollCounter === 1) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'STAGED', persistenceVersion: 1 })
                })));
            }
            if (pollCounter === 2) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 2, packagingJobStatus: 'LEASED' })
                })));
            }
            if (pollCounter === 3) {
                // Delayed poll response that resolves AFTER user cancels!
                return new Promise((resolve) => {
                    resolveDelayedPoll = () => resolve(makeJsonResponse(200, sampleSummary({
                        currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 2 })
                    })));
                });
            }
            return Promise.resolve(makeJsonResponse(200, sampleSummary()));
        }
        if (method === 'POST' && url.endsWith('/cancel')) {
            return Promise.resolve(makeJsonResponse(200, {
                inProgressAccepted: false,
                replacement: sampleReplacement({ status: 'CANCELLED', persistenceVersion: 3 })
            }));
        }
        return Promise.resolve(makeJsonResponse(404, {}));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        stagedRepl.initStagedReplacementAdmin();
        await harness.flushMicrotasks();

        assert.equal(harness.statusBadge.textContent, 'Đang chuẩn bị bản mới');
        assert.equal(harness.activeTimers().length, 1);
        assert.equal(harness.activeTimers()[0].delay, 4000);

        // Poll 1 -> PACKAGING (backoff 8000ms)
        const t1 = harness.activeTimers()[0];
        t1.cleared = true;
        t1.fn();
        await harness.flushMicrotasks();
        assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');
        assert.equal(harness.activeTimers()[0].delay, 8000);

        // Start Poll 2 (delayed in-flight GET)
        const t2 = harness.activeTimers()[0];
        t2.cleared = true;
        t2.fn();
        await harness.flushMicrotasks();

        // While Poll 2 is still in flight, user clicks Cancel -> transitions to CANCELLED
        harness.cancelBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(harness.statusBadge.textContent, 'Đã hủy');
        assert.equal(harness.activeTimers().length, 0);

        // Now delayed Poll 2 (stale PACKAGING) resolves -> MUST BE IGNORED!
        resolveDelayedPoll();
        await harness.flushMicrotasks();
        assert.equal(harness.statusBadge.textContent, 'Đã hủy');
        assert.equal(harness.activeTimers().length, 0);
    });

    // Separate check: Poll cap stops polling cleanly and exposes manual refresh without marking FAILED
    const capHarness = createFakeDomHarness();
    const capFetch = () => Promise.resolve(makeJsonResponse(200, sampleSummary({
        currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
    })));
    await withDomEnvironment(capHarness, capFetch, async () => {
        stagedRepl.initStagedReplacementAdmin();
        await capHarness.flushMicrotasks();
        for (let i = 0; i < stagedRepl.MAX_POLL_ATTEMPTS; i++) {
            const timers = capHarness.activeTimers();
            if (timers.length === 0) break;
            timers[0].cleared = true;
            timers[0].fn();
            await capHarness.flushMicrotasks();
        }
        assert.equal(capHarness.activeTimers().length, 0);
        assert.equal(capHarness.manualRefreshBtn.style.display, 'inline-block');
        assert.equal(capHarness.statusBadge.textContent, 'Đang xử lý bản thay thế');
        assert.match(capHarness.pollingNote.textContent, /Kiểm tra lại trạng thái/);
    });
});

test('cutover dialog defaults updateDurationOnCutover unchecked, blocks duplicate clicks, dispatches event, and never auto-retries on 409', async () => {
    // 1. Successful cutover with default unchecked duration opt-in + duplicate click coalescing
    {
        const harness = createFakeDomHarness();
        let resolveCutover;
        const cutoverRequests = [];

        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({
                        status: 'READY_FOR_CUTOVER',
                        candidateGeneration: 2,
                        persistenceVersion: 5,
                        candidateVideoDurationSeconds: 1230,
                        optionalDubStatus: 'FAILED',
                        dubFailureReason: 'Unsupported audio stream',
                        reviewWarnings: ['Chênh lệch thời lượng vượt quá 2 giây (1200s -> 1230s).']
                    })
                })));
            }
            if (method === 'POST' && url.endsWith('/cutover')) {
                cutoverRequests.push(JSON.parse(opts.body));
                return new Promise((resolve) => {
                    resolveCutover = () => resolve(makeJsonResponse(200, {
                        inProgressAccepted: false,
                        replacement: sampleReplacement({
                            status: 'CUTOVER_COMMITTED',
                            candidateGeneration: 2,
                            persistenceVersion: 6,
                            candidateVideoDurationSeconds: 1230
                        })
                    }));
                });
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            // Optional dub FAILED shows warning but does NOT block READY_FOR_CUTOVER
            assert.equal(harness.statusBadge.textContent, 'Sẵn sàng chuyển sang video mới');
            assert.equal(harness.cutoverBtn.style.display, 'inline-block');
            assert.equal(harness.cutoverBtn.disabled, false);
            assert.equal(harness.dubNotice.style.display, 'block');
            assert.match(harness.dubNotice.textContent, /Thất bại/);
            assert.equal(harness.warningsList.children.length, 1);

            // Open confirmation dialog -> checkbox defaults UNCHECKED
            harness.cutoverBtn.dispatch('click');
            assert.equal(harness.cutoverDialog.hidden, false);
            assert.equal(harness.updateDurationCheckbox.checked, false);
            assert.equal(harness.cutoverWarnings.children.length, 1);

            // Double-click Confirm -> only ONE POST sent
            harness.confirmCutoverBtn.dispatch('click');
            harness.confirmCutoverBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(cutoverRequests.length, 1);
            assert.deepEqual(cutoverRequests[0], {
                expectedGeneration: 2,
                expectedPersistenceVersion: 5,
                updateDurationOnCutover: false
            });

            resolveCutover();
            await harness.flushMicrotasks();

            assert.equal(harness.cutoverDialog.hidden, true);
            assert.equal(harness.statusBadge.textContent, 'Đã chuyển sang video mới');
            // Duration NOT changed because checkbox stayed unchecked
            assert.equal(harness.entryDurationValue.textContent, '1200 giây');
            // Cutover committed event dispatched for Hybrid HLS refresh
            assert.equal(harness.dispatchedDocEvents.length, 1);
            assert.equal(harness.dispatchedDocEvents[0].type, 'screen:replacement-cutover-committed');
        });
    }

    // 2. Cutover 409 conflict: NEVER auto-retries, re-syncs status via GET
    {
        const harness = createFakeDomHarness();
        let cutoverCalls = 0;
        let getCalls = 0;

        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                getCalls++;
                if (getCalls === 1) {
                    return Promise.resolve(makeJsonResponse(200, sampleSummary({
                        currentReplacement: sampleReplacement({ status: 'READY_FOR_CUTOVER', persistenceVersion: 4 })
                    })));
                }
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: null,
                    recentReplacements: [sampleReplacement({ status: 'CANCELLED', persistenceVersion: 5 })]
                })));
            }
            if (method === 'POST' && url.endsWith('/cutover')) {
                cutoverCalls++;
                return Promise.resolve(makeJsonResponse(409, {
                    code: 'STALE_PERSISTENCE_VERSION',
                    message: 'Bản thay thế đã bị thay đổi bởi phiên khác.'
                }));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.cutoverBtn.dispatch('click');
            harness.confirmCutoverBtn.dispatch('click');
            await harness.flushMicrotasks();

            assert.equal(cutoverCalls, 1);
            assert.equal(getCalls, 2);
            assert.equal(harness.cutoverDialog.hidden, true);
            assert.match(harness.errorBanner.textContent, /thay đổi bởi phiên khác/);
            assert.equal(harness.statusBadge.textContent, 'Đã hủy');
        });
    }
});

test('recover vs retry on FAILED and feature-disabled 503 handling', async () => {
    // 1. Recover on interrupted STAGED vs Retry on terminal FAILED
    {
        const harness = createFakeDomHarness();
        const postUrls = [];

        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'STAGED', persistenceVersion: 1 })
                })));
            }
            if (method === 'POST' && url.endsWith('/recover')) {
                postUrls.push(url);
                return Promise.resolve(makeJsonResponse(200, {
                    inProgressAccepted: false,
                    replacement: sampleReplacement({
                        status: 'FAILED',
                        persistenceVersion: 2,
                        failureReason: 'FFprobe failed'
                    })
                }));
            }
            if (method === 'POST' && url.endsWith('/retry')) {
                postUrls.push(url);
                const body = JSON.parse(opts.body);
                assert.ok(body.idempotencyKey && body.idempotencyKey.startsWith('retry-'));
                return Promise.resolve(makeJsonResponse(201, {
                    inProgressAccepted: false,
                    replacement: sampleReplacement({
                        replacementId: REPL_ID_2,
                        supersedesReplacementId: REPL_ID_1,
                        candidateGeneration: 2,
                        status: 'PACKAGING',
                        persistenceVersion: 1
                    })
                }));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            assert.equal(harness.recoverBtn.style.display, 'inline-block');
            assert.equal(harness.retryBtn.style.display, 'none');

            // Recover resolves to FAILED
            harness.recoverBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(harness.statusBadge.textContent, 'Xử lý thất bại');
            assert.equal(harness.retryBtn.style.display, 'inline-block');
            assert.equal(harness.recoverBtn.style.display, 'none');
            assert.match(harness.stateDescEl.textContent, /FFprobe failed/);

            // Retry creates a brand-new replacement (preserving failed record)
            harness.retryBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(postUrls.length, 2);
            assert.match(postUrls[0], /\/recover$/);
            assert.match(postUrls[1], /\/retry$/);
            assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');

            harness.win.dispatch('pagehide');
        });
    }

    // 2. Feature disabled (503 or stagedReplacementEnabled: false) disables controls & stops polling
    {
        const harness = createFakeDomHarness();
        const fetchImpl = () => Promise.resolve(makeJsonResponse(200, sampleSummary({
            stagedReplacementEnabled: false
        })));
        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            assert.equal(harness.statusBadge.textContent, 'Chưa bật tính năng');
            assert.equal(harness.openBtn.disabled, true);
            assert.equal(harness.startBtn.disabled, true);
            assert.equal(harness.activeTimers().length, 0);
        });
    }
});

test('C-R1: transient poll errors retry with bounded backoff and recover, 3 consecutive errors stop with manual refresh, non-retryable 401/403 stop immediately, no overlapping GETs, and pagehide/bfcache lifecycle is fenced', async () => {
    // 1. Transient failure #1 (502) and #2 (network error) reschedule bounded backoff -> #3 recovers cleanly to READY_FOR_CUTOVER
    {
        const harness = createFakeDomHarness();
        let getCount = 0;
        const fetchImpl = () => {
            getCount++;
            if (getCount === 1) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
                })));
            }
            if (getCount === 2) {
                return Promise.resolve(makeJsonResponse(502, { message: 'Bad gateway' }));
            }
            if (getCount === 3) {
                return Promise.reject(new Error('Transient socket reset'));
            }
            return Promise.resolve(makeJsonResponse(200, sampleSummary({
                currentReplacement: sampleReplacement({ status: 'READY_FOR_CUTOVER', persistenceVersion: 2 })
            })));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            assert.equal(harness.activeTimers().length, 1);
            assert.equal(harness.activeTimers()[0].delay, 4000);

            // Poll 1 -> 502 transient error -> schedules retry with 8000ms backoff, NOT marked FAILED
            const t1 = harness.activeTimers()[0];
            t1.cleared = true;
            t1.fn();
            await harness.flushMicrotasks();
            assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');
            assert.equal(harness.activeTimers().length, 1);
            assert.equal(harness.activeTimers()[0].delay, 8000);
            assert.match(harness.pollingNote.textContent, /1\/3/);

            // Poll 2 -> network error -> schedules retry with 15000ms backoff, NOT marked FAILED
            const t2 = harness.activeTimers()[0];
            t2.cleared = true;
            t2.fn();
            await harness.flushMicrotasks();
            assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');
            assert.equal(harness.activeTimers().length, 1);
            assert.equal(harness.activeTimers()[0].delay, 15000);
            assert.match(harness.pollingNote.textContent, /2\/3/);

            // Poll 3 -> 200 OK READY_FOR_CUTOVER -> recovers and stops polling cleanly
            const t3 = harness.activeTimers()[0];
            t3.cleared = true;
            t3.fn();
            await harness.flushMicrotasks();
            assert.equal(harness.statusBadge.textContent, 'Sẵn sàng chuyển sang video mới');
            assert.equal(harness.activeTimers().length, 0);
            assert.equal(harness.win.reloadCount, 0);
        });
    }

    // 2. Three consecutive retryable errors stop polling and expose visible manual refresh without false FAILED state
    {
        const harness = createFakeDomHarness();
        let getCount = 0;
        const fetchImpl = () => {
            getCount++;
            if (getCount === 1) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
                })));
            }
            return Promise.reject(new Error('Network offline'));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            for (let i = 0; i < 3; i++) {
                const timers = harness.activeTimers();
                assert.equal(timers.length, 1);
                timers[0].cleared = true;
                timers[0].fn();
                await harness.flushMicrotasks();
            }
            assert.equal(harness.activeTimers().length, 0);
            assert.equal(harness.manualRefreshBtn.style.display, 'inline-block');
            assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');
            assert.match(harness.pollingNote.textContent, /3 lần lỗi kết nối liên tiếp/);
        });
    }

    // 3. Non-retryable 401 auth failure stops polling immediately without retrying
    {
        const harness = createFakeDomHarness();
        let getCount = 0;
        const fetchImpl = () => {
            getCount++;
            if (getCount === 1) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
                })));
            }
            return Promise.resolve(makeJsonResponse(401, { code: 'UNAUTHORIZED', message: 'Expired' }));
        };
        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            const t1 = harness.activeTimers()[0];
            t1.cleared = true;
            t1.fn();
            await harness.flushMicrotasks();
            assert.equal(harness.activeTimers().length, 0);
            assert.equal(harness.manualRefreshBtn.style.display, 'inline-block');
            assert.match(harness.errorBanner.textContent, /Phiên đăng nhập quản trị đã hết hạn/);
        });
    }

    // 4. Simultaneous status requests coalesced (manual refresh during in-flight poll) + pagehide teardown + bfcache pageshow restore
    {
        const harness = createFakeDomHarness();
        let inFlightNow = 0;
        let maxConcurrentGets = 0;
        let getCount = 0;
        let resolveSlowPoll;

        const fetchImpl = () => {
            getCount++;
            inFlightNow++;
            maxConcurrentGets = Math.max(maxConcurrentGets, inFlightNow);
            if (getCount === 1) {
                inFlightNow--;
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
                })));
            }
            if (getCount === 2) {
                return new Promise((resolve) => {
                    resolveSlowPoll = () => {
                        inFlightNow--;
                        resolve(makeJsonResponse(200, sampleSummary({
                            currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 1 })
                        })));
                    };
                });
            }
            inFlightNow--;
            return Promise.resolve(makeJsonResponse(200, sampleSummary({
                currentReplacement: sampleReplacement({ status: 'PACKAGING', persistenceVersion: 2 })
            })));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            // Start Poll 1 (slow in-flight GET #2)
            const t1 = harness.activeTimers()[0];
            t1.cleared = true;
            t1.fn();
            await harness.flushMicrotasks();
            assert.equal(getCount, 2);

            // User clicks manual refresh while GET #2 is still in flight -> MUST NOT overlap!
            harness.manualRefreshBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(getCount, 2);
            assert.equal(maxConcurrentGets, 1);

            // Slow poll finishes -> coalesced single follow-up GET #3 runs cleanly
            resolveSlowPoll();
            await harness.flushMicrotasks();
            assert.equal(getCount, 3);
            assert.equal(maxConcurrentGets, 1);

            // pagehide tears down timers and prevents visibilitychange from restarting polling
            harness.win.dispatch('pagehide');
            assert.equal(harness.activeTimers().length, 0);
            harness.doc.hidden = false;
            harness.doc.dispatch('visibilitychange');
            await harness.flushMicrotasks();
            assert.equal(getCount, 3);
            assert.equal(harness.activeTimers().length, 0);

            // bfcache pageshow (persisted=true) safely restores lifecycle and performs authoritative refresh
            harness.win.dispatch('pageshow', { persisted: true });
            await harness.flushMicrotasks();
            assert.equal(getCount, 4);
            assert.equal(harness.activeTimers().length, 1);
            harness.win.dispatch('pagehide');
        });
    }
});

test('C-R2: cutover confirmation pins replacementId/generation/persistenceVersion and blocks commit if candidate drifts while dialog is open', async () => {
    const harness = createFakeDomHarness();
    let cutoverPostCount = 0;
    let getCount = 0;

    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        if (method === 'GET' && url.endsWith('/video-replacements')) {
            getCount++;
            if (getCount === 1) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({
                        replacementId: REPL_ID_1,
                        candidateGeneration: 1,
                        persistenceVersion: 4,
                        status: 'READY_FOR_CUTOVER'
                    })
                })));
            }
            return Promise.resolve(makeJsonResponse(200, sampleSummary({
                currentReplacement: sampleReplacement({
                    replacementId: REPL_ID_2,
                    candidateGeneration: 2,
                    persistenceVersion: 1,
                    status: 'READY_FOR_CUTOVER',
                    candidateVideoRelativePath: 'different-video.mp4'
                })
            })));
        }
        if (method === 'POST' && url.endsWith('/cutover')) {
            cutoverPostCount++;
            return Promise.resolve(makeJsonResponse(200, { inProgressAccepted: false, replacement: sampleReplacement({ status: 'CUTOVER_COMMITTED' }) }));
        }
        return Promise.resolve(makeJsonResponse(404, {}));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        const api = stagedRepl.initStagedReplacementAdmin();
        await harness.flushMicrotasks();

        // Open dialog for REPL_ID_1 (gen 1, ver 4)
        harness.cutoverBtn.dispatch('click');
        assert.equal(harness.cutoverDialog.hidden, false);
        assert.deepEqual(api.getState().pinnedCutoverTarget, {
            replacementId: REPL_ID_1,
            candidateGeneration: 1,
            persistenceVersion: 4
        });

        // Simulate candidate drift in state before user clicks confirm (e.g. different version or replacement)
        api.getState().currentReplacement = sampleReplacement({
            replacementId: REPL_ID_2,
            candidateGeneration: 2,
            persistenceVersion: 1,
            status: 'READY_FOR_CUTOVER'
        });

        // Clicking confirm MUST invalidate dialog, send ZERO POST /cutover, and refresh authoritative status
        harness.confirmCutoverBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(cutoverPostCount, 0);
        assert.equal(harness.cutoverDialog.hidden, true);
        assert.match(harness.errorBanner.textContent, /đã thay đổi/);
        assert.equal(getCount, 2);
        assert.equal(api.getState().pinnedCutoverTarget, null);
    });
});

test('C-R3: retry reuses stable idempotencyKey across lost network response, reconciles accepted retry without duplicate mutation, and uses fresh key for genuinely new retry', async () => {
    // 1. Lost retry response -> equivalent retry click reuses exact same key -> server returns created replacement
    {
        const harness = createFakeDomHarness();
        const retryKeys = [];
        let retryAttempt = 0;

        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: null,
                    recentReplacements: [sampleReplacement({ replacementId: REPL_ID_1, status: 'FAILED', failureReason: 'FFmpeg exit 1' })]
                })));
            }
            if (method === 'POST' && url.endsWith('/retry')) {
                retryKeys.push(JSON.parse(opts.body).idempotencyKey);
                retryAttempt++;
                if (retryAttempt === 1) {
                    return Promise.reject(new Error('Response lost after server accepted'));
                }
                if (retryAttempt === 2) {
                    return Promise.resolve(makeJsonResponse(201, {
                        inProgressAccepted: false,
                        replacement: sampleReplacement({
                            replacementId: REPL_ID_2,
                            supersedesReplacementId: REPL_ID_1,
                            candidateGeneration: 2,
                            status: 'FAILED',
                            failureReason: 'Transient failure on gen 2'
                        })
                    }));
                }
                return Promise.resolve(makeJsonResponse(201, {
                    inProgressAccepted: false,
                    replacement: sampleReplacement({
                        replacementId: '99999999-9999-9999-9999-999999999999',
                        supersedesReplacementId: REPL_ID_2,
                        candidateGeneration: 3,
                        status: 'PACKAGING'
                    })
                }));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            const api = stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            // Retry #1 on REPL_ID_1 fails with lost response -> key preserved, manual refresh exposed
            harness.retryBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(retryKeys.length, 1);
            assert.equal(harness.manualRefreshBtn.style.display, 'inline-block');

            // Equivalent Retry #2 on REPL_ID_1 MUST reuse exact same key!
            harness.retryBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(retryKeys.length, 2);
            assert.equal(retryKeys[1], retryKeys[0]);
            // Previous failed REPL_ID_1 remains in recentReplacements history
            assert.equal(api.getState().recentReplacements.some((r) => r.replacementId === REPL_ID_1), true);

            // Deliberate NEW retry on REPL_ID_2 (a genuinely new failed replacement) MUST use a NEW key!
            harness.retryBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(retryKeys.length, 3);
            assert.notEqual(retryKeys[2], retryKeys[1]);
            harness.win.dispatch('pagehide');
        });
    }

    // 2. Lost retry response where server actually accepted -> manual status check reconciles cleanly without blind retry
    {
        const harness = createFakeDomHarness();
        let getCount = 0;
        let retryPosts = 0;

        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                getCount++;
                if (getCount === 1) {
                    return Promise.resolve(makeJsonResponse(200, sampleSummary({
                        currentReplacement: null,
                        recentReplacements: [sampleReplacement({ replacementId: REPL_ID_1, status: 'FAILED' })]
                    })));
                }
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({
                        replacementId: REPL_ID_2,
                        supersedesReplacementId: REPL_ID_1,
                        candidateGeneration: 2,
                        status: 'PACKAGING'
                    }),
                    recentReplacements: [sampleReplacement({ replacementId: REPL_ID_1, status: 'FAILED' })]
                })));
            }
            if (method === 'POST' && url.endsWith('/retry')) {
                retryPosts++;
                return Promise.reject(new Error('Connection dropped after commit'));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            const api = stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.retryBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(retryPosts, 1);

            // Admin clicks manual refresh -> reconciles to PACKAGING REPL_ID_2, clears pending retry key, keeps REPL_ID_1 historical
            harness.manualRefreshBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(retryPosts, 1);
            assert.equal(harness.statusBadge.textContent, 'Đang xử lý bản thay thế');
            assert.equal(api.getState().pendingRetryIdempotencyKey, null);
            assert.equal(api.getState().recentReplacements[0].replacementId, REPL_ID_1);
            harness.win.dispatch('pagehide');
        });
    }
});

test('C-R4: bounded single authoritative page reload after cutover or confirmed active-video change, zero optimistic reload, zero reload loop', async () => {
    // 1. Successful cutover triggers reloadPage exactly once and disables stale controls
    {
        const harness = createFakeDomHarness();
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    currentReplacement: sampleReplacement({ status: 'READY_FOR_CUTOVER', persistenceVersion: 4 })
                })));
            }
            if (method === 'POST' && url.endsWith('/cutover')) {
                return Promise.resolve(makeJsonResponse(200, {
                    inProgressAccepted: false,
                    replacement: sampleReplacement({
                        status: 'CUTOVER_COMMITTED',
                        candidateVideoMediaAssetId: CANDIDATE_VIDEO_ID,
                        persistenceVersion: 5
                    })
                }));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            assert.equal(harness.win.reloadCount, 0);

            harness.cutoverBtn.dispatch('click');
            harness.confirmCutoverBtn.dispatch('click');
            await harness.flushMicrotasks();

            assert.equal(harness.win.reloadCount, 1);
            assert.equal(harness.openBtn.disabled, true);
            assert.equal(harness.activeTimers().length, 0);
        });
    }

    // 2. Lost cutover response -> zero optimistic reload, zero repeat POST /cutover -> reconciles via GET -> reloads once when active video changed
    {
        const harness = createFakeDomHarness();
        let cutoverPosts = 0;
        let getCount = 0;
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                getCount++;
                if (getCount === 1) {
                    return Promise.resolve(makeJsonResponse(200, sampleSummary({
                        activeVideoMediaAssetId: ACTIVE_VIDEO_ID,
                        currentReplacement: sampleReplacement({ status: 'READY_FOR_CUTOVER', persistenceVersion: 4 })
                    })));
                }
                // Authoritative GET confirms cutover actually succeeded on server!
                return Promise.resolve(makeJsonResponse(200, sampleSummary({
                    activeVideoMediaAssetId: CANDIDATE_VIDEO_ID,
                    currentReplacement: null,
                    recentReplacements: [sampleReplacement({ status: 'CUTOVER_COMMITTED', persistenceVersion: 5 })]
                })));
            }
            if (method === 'POST' && url.endsWith('/cutover')) {
                cutoverPosts++;
                return Promise.reject(new Error('Lost HTTP response after server cutover'));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.cutoverBtn.dispatch('click');
            harness.confirmCutoverBtn.dispatch('click');
            await harness.flushMicrotasks();

            assert.equal(cutoverPosts, 1);
            assert.equal(getCount, 2);
            assert.equal(harness.win.reloadCount, 1);
        });
    }

    // 3. Reloaded SSR document already has data-active-video-asset-id = CANDIDATE_VIDEO_ID -> ZERO reload loop
    {
        const harness = createFakeDomHarness();
        harness.section.setAttribute('data-active-video-asset-id', CANDIDATE_VIDEO_ID);
        const fetchImpl = () => Promise.resolve(makeJsonResponse(200, sampleSummary({
            activeVideoMediaAssetId: CANDIDATE_VIDEO_ID,
            currentReplacement: null,
            recentReplacements: [sampleReplacement({ status: 'CUTOVER_COMMITTED', persistenceVersion: 5 })]
        })));

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();
            assert.equal(harness.win.reloadCount, 0);
            assert.equal(harness.statusBadge.textContent, 'Đã chuyển sang video mới');
        });
    }
});

test('local-first sources contract: populates 4 MP4 videos, handles empty sources, optional dubbed audio, and malformed payloads safely', async () => {
    // Pure helper contract checks
    assert.deepEqual(stagedRepl.partitionLocalSources(null), { valid: false, enabled: true, videos: [], audios: [] });
    assert.deepEqual(stagedRepl.partitionLocalSources({}), { valid: false, enabled: true, videos: [], audios: [] });
    assert.deepEqual(stagedRepl.partitionLocalSources({ enabled: true, sources: 'invalid' }), { valid: false, enabled: true, videos: [], audios: [] });
    assert.deepEqual(stagedRepl.partitionLocalSources({ enabled: false, sources: [] }), { valid: true, enabled: false, videos: [], audios: [] });

    // 1. Four valid VIDEO MP4 entries + optional AUDIO entries populate dropdowns and preserve metadata
    {
        const harness = createFakeDomHarness();
        const fourVideosAndAudio = {
            enabled: true,
            sources: [
                { relativePath: 'Kiem_Lai_Phan1_Tap1_4K.mp4', filename: 'Kiem_Lai_Phan1_Tap1_4K.mp4', sizeBytes: 1825810177, mediaKind: 'VIDEO' },
                { relativePath: 'Kiem_Lai_Phan1_Tap2_4K.mp4', filename: 'Kiem_Lai_Phan1_Tap2_4K.mp4', sizeBytes: 1900123456, mediaKind: 'VIDEO' },
                { relativePath: 'Kiem_Lai_Phan1_Tap3_4K.mp4', filename: 'Kiem_Lai_Phan1_Tap3_4K.mp4', sizeBytes: 1750000000, mediaKind: 'VIDEO' },
                { relativePath: 'Kiem_Lai_Phan1_Tap4_4K.mp4', filename: 'Kiem_Lai_Phan1_Tap4_4K.mp4', sizeBytes: 2147483648, mediaKind: 'VIDEO' },
                { relativePath: 'audio/Kiem_Lai_Tap1_Dub_VI.m4a', filename: 'Kiem_Lai_Tap1_Dub_VI.m4a', sizeBytes: 41943040, mediaKind: 'AUDIO' },
                { relativePath: 'ignored/sub.vtt', filename: 'sub.vtt', sizeBytes: 12000, mediaKind: 'SUBTITLE' },
                { relativePath: '   ', filename: 'blank.mp4', sizeBytes: 100, mediaKind: 'VIDEO' }
            ]
        };
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary()));
            }
            if (method === 'GET' && url.endsWith('/local-first/sources')) {
                return Promise.resolve(makeJsonResponse(200, fourVideosAndAudio));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.openBtn.dispatch('click');
            await harness.flushMicrotasks();

            // Placeholder + 4 valid VIDEO options (blank path and SUBTITLE ignored)
            assert.equal(harness.videoSelect.children.length, 5);
            assert.equal(harness.videoSelect.children[0].value, '');
            assert.equal(harness.videoSelect.children[0].textContent, '-- Chọn video thay thế (.mp4) --');
            assert.equal(harness.videoSelect.children[1].value, 'Kiem_Lai_Phan1_Tap1_4K.mp4');
            assert.match(harness.videoSelect.children[1].textContent, /Kiem_Lai_Phan1_Tap1_4K\.mp4 \(1\.70 GiB\)/);
            assert.equal(harness.videoSelect.children[4].value, 'Kiem_Lai_Phan1_Tap4_4K.mp4');
            assert.match(harness.videoSelect.children[4].textContent, /2\.00 GiB/);

            // Placeholder + 1 valid AUDIO option
            assert.equal(harness.dubSelect.children.length, 2);
            assert.equal(harness.dubSelect.children[0].value, '');
            assert.equal(harness.dubSelect.children[0].textContent, 'Không thêm file lồng tiếng lúc này');
            assert.equal(harness.dubSelect.children[1].value, 'audio/Kiem_Lai_Tap1_Dub_VI.m4a');
            assert.match(harness.dubSelect.children[1].textContent, /40\.0 MiB/);

            assert.equal(
                harness.sourcesStatusText.textContent,
                'Tìm thấy 4 tệp video và 1 tệp âm thanh trong thư mục nguồn cục bộ.'
            );

            // Selecting video & optional dub populates file metadata using sizeBytes
            harness.videoSelect.value = 'Kiem_Lai_Phan1_Tap1_4K.mp4';
            harness.videoSelect.dispatch('change');
            assert.equal(harness.selectedVideoMeta.style.display, 'block');
            assert.match(harness.selectedVideoMeta.textContent, /Kiem_Lai_Phan1_Tap1_4K\.mp4 \(1\.70 GiB\)/);

            harness.dubSelect.value = 'audio/Kiem_Lai_Tap1_Dub_VI.m4a';
            harness.dubSelect.dispatch('change');
            assert.equal(harness.selectedDubMeta.style.display, 'block');
            assert.match(harness.selectedDubMeta.textContent, /audio\/Kiem_Lai_Tap1_Dub_VI\.m4a \(40\.0 MiB\)/);

            // Clearing optional dub hides dub meta cleanly
            harness.dubSelect.value = '';
            harness.dubSelect.dispatch('change');
            assert.equal(harness.selectedDubMeta.style.display, 'none');

            harness.win.dispatch('pagehide');
        });
    }

    // 2. Empty sources array displays empty placeholder cleanly
    {
        const harness = createFakeDomHarness();
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary()));
            }
            if (method === 'GET' && url.endsWith('/local-first/sources')) {
                return Promise.resolve(makeJsonResponse(200, { enabled: true, sources: [] }));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.openBtn.dispatch('click');
            await harness.flushMicrotasks();

            assert.equal(harness.videoSelect.children.length, 1);
            assert.equal(harness.videoSelect.children[0].value, '');
            assert.equal(harness.videoSelect.children[0].textContent, '-- Không tìm thấy tệp .mp4 trong thư mục nguồn --');
            assert.equal(harness.dubSelect.children.length, 1);
            assert.equal(harness.dubSelect.children[0].textContent, 'Không thêm file lồng tiếng lúc này');
            assert.equal(
                harness.sourcesStatusText.textContent,
                'Tìm thấy 0 tệp video và 0 tệp âm thanh trong thư mục nguồn cục bộ.'
            );
            assert.notEqual(harness.errorBanner.style.display, 'block');
            assert.equal(harness.errorBanner.textContent, '');

            harness.win.dispatch('pagehide');
        });
    }

    // 3. Malformed API payloads (missing sources, non-array sources, null body) fail safely without throwing
    for (const malformedPayload of [null, {}, { enabled: true, sources: 'corrupt' }, { videoFiles: [] }]) {
        const harness = createFakeDomHarness();
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'GET' && url.endsWith('/video-replacements')) {
                return Promise.resolve(makeJsonResponse(200, sampleSummary()));
            }
            if (method === 'GET' && url.endsWith('/local-first/sources')) {
                return Promise.resolve(makeJsonResponse(200, malformedPayload));
            }
            return Promise.resolve(makeJsonResponse(404, {}));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            const controller = stagedRepl.initStagedReplacementAdmin();
            await harness.flushMicrotasks();

            harness.openBtn.dispatch('click');
            await harness.flushMicrotasks();

            assert.equal(controller.getState().sourcesLoaded, false);
            assert.equal(harness.videoSelect.children.length, 1);
            assert.equal(harness.videoSelect.children[0].textContent, '-- Không tìm thấy tệp .mp4 trong thư mục nguồn --');
            assert.equal(harness.dubSelect.children.length, 1);
            assert.match(harness.sourcesStatusText.textContent, /không hợp lệ/);
            assert.equal(harness.errorBanner.style.display, 'block');

            harness.win.dispatch('pagehide');
        });
    }
});

test('OPT05B: buildStagePayload forwards explicit encodingProfile and requestedVideoRenditions (including 4K-only)', () => {
    const withProfile = stagedRepl.buildStagePayload({
        idempotencyKey: 'stage-opt05b-1',
        candidateVideoRelativePath: 'kiem-lai/ep01-4k.mp4',
        originalAudioLabel: 'Âm thanh gốc',
        requestedVideoRenditions: ['2160p'],
        encodingProfile: 'efficient-h264-v1'
    });
    assert.deepEqual(withProfile.requestedVideoRenditions, ['2160p']);
    assert.equal(withProfile.encodingProfile, 'efficient-h264-v1');

    const withoutProfile = stagedRepl.buildStagePayload({
        idempotencyKey: 'stage-opt05b-2',
        candidateVideoRelativePath: 'kiem-lai/ep01-4k.mp4',
        originalAudioLabel: 'Âm thanh gốc',
        requestedVideoRenditions: ['2160p', '1080p'],
        encodingProfile: '   '
    });
    assert.equal('encodingProfile' in withoutProfile, false);
});

test('AUDIT-FIX01 (Defect C): cancelled historical replacement collapses into compact summary by default', async () => {
    const harness = createFakeDomHarness();
    const historySummary = harness.doc.createElement('details');
    historySummary.id = 'stagedReplHistorySummary';
    historySummary.style = {};
    const origGet = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => (id === 'stagedReplHistorySummary' ? historySummary : origGet(id));

    const cancelledRepl = sampleReplacement({
        status: 'CANCELLED',
        cancelledAt: '2026-12-20T12:00:00Z',
        candidateVideoRelativePath: 'ep01-old-cancelled.mp4'
    });
    const fetchImpl = (url) => {
        if (url.endsWith('/video-replacements')) {
            return Promise.resolve(makeJsonResponse(200, sampleSummary({
                currentReplacement: null,
                recentReplacements: [cancelledRepl]
            })));
        }
        return Promise.resolve(makeJsonResponse(404, {}));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        stagedRepl.initStagedReplacementAdmin();
        await harness.flushMicrotasks();

        assert.equal(historySummary.style.display, 'block',
            'Defect C: cancelled historical replacement must show compact collapsed summary');
        assert.equal(harness.statusCard.style.display, 'none',
            'Defect C: expanded status card must stay hidden by default for cancelled history');
        harness.win.dispatch('pagehide');
    });
});
