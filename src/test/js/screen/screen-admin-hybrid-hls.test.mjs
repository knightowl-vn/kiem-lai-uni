import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const adminHls = require('../../../main/resources/static/js/screen/screen-admin-hybrid-hls.js');

const VIDEO_ID = '11111111-1111-1111-1111-111111111111';
const AUDIO_ID = '22222222-2222-2222-2222-222222222222';
const AUDIO_ID_2 = '33333333-3333-3333-3333-333333333333';
const JOB_ID = '44444444-4444-4444-4444-444444444444';
const VIDEO_PKG_ID = '55555555-5555-5555-5555-555555555555';
const AUDIO_PKG_ID = '66666666-6666-6666-6666-666666666666';

function backendStatusPayload(overrides = {}) {
    return {
        videoMediaAssetId: VIDEO_ID,
        currentVideoVersionNumber: 1,
        videoOnlyReady: false,
        readyVideoPackageId: null,
        latestJobId: JOB_ID,
        latestJobStatus: 'NONE',
        latestJobAttemptCount: 0,
        latestJobMaxAttempts: 3,
        latestJobLastError: null,
        latestJobUpdatedAt: '2026-12-07T01:00:00Z',
        audioTracks: [
            {
                audioMediaAssetId: AUDIO_ID,
                accessMode: 'PUBLIC',
                expectedDestination: 'PUBLIC_HLS',
                currentAudioVersionNumber: 1,
                ready: false,
                compatibleWithReadyVideo: false,
                readyPackageId: null
            }
        ],
        hybridPlaybackArtifactsReady: false,
        ...overrides
    };
}

function createFakeDomHarness() {
    const elements = new Map();
    const docListeners = new Map();
    const winListeners = new Map();

    function makeElement(id, tag = 'div', attrs = {}) {
        const listeners = new Map();
        const el = {
            id,
            tagName: tag.toUpperCase(),
            attributes: { ...attrs },
            style: {},
            className: '',
            textContent: '',
            disabled: false,
            open: true,
            children: [],
            value: '',
            checked: false,
            getAttribute(name) {
                return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
            },
            setAttribute(name, val) {
                this.attributes[name] = String(val);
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
            querySelectorAll() {
                return [];
            },
            scrollIntoView() {}
        };
        if (id) elements.set(id, el);
        return el;
    }

    const section = makeElement('hybridTracksSection', 'details', {
        'data-tracks-api': '/admin/screen/titles/t1/entries/e1/tracks',
        'data-has-video': 'true'
    });
    const alertBox = makeElement('hybridTracksAlert');
    const refreshBtn = makeElement('refreshHybridHlsBtn', 'button');
    const requestBtn = makeElement('requestHybridPackagingBtn', 'button');
    const overallBadge = makeElement('hybridOverallBadge', 'span');
    const videoStatusText = makeElement('hybridVideoStatusText');
    const jobMetaText = makeElement('hybridJobMetaText');
    const lastErrorBox = makeElement('hybridLastErrorBox');
    const pollingHint = makeElement('hybridPollingHint', 'span');
    const audioTableBody = makeElement('hybridAudioTracksBody', 'tbody');
    const audioEmptyState = makeElement('hybridAudioEmptyState');
    const subtitleTableBody = makeElement('hybridSubtitlesBody', 'tbody');
    const subtitleEmptyState = makeElement('hybridSubtitlesEmptyState');

    const csrfTokenMeta = { getAttribute: (n) => (n === 'content' ? 'test-csrf-token' : null) };
    const csrfHeaderMeta = { getAttribute: (n) => (n === 'content' ? 'X-CSRF-TOKEN' : null) };

    const doc = {
        hidden: false,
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
        }
    };

    const win = {
        confirm() { return true; },
        addEventListener(type, fn) {
            if (!winListeners.has(type)) winListeners.set(type, []);
            winListeners.get(type).push(fn);
        },
        dispatch(type) {
            const list = winListeners.get(type) || [];
            for (const fn of list) fn({});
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
        for (let i = 0; i < 25; i++) {
            await Promise.resolve();
        }
    }

    return {
        doc,
        win,
        section,
        alertBox,
        refreshBtn,
        requestBtn,
        overallBadge,
        videoStatusText,
        jobMetaText,
        lastErrorBox,
        pollingHint,
        scheduledTimers,
        fakeSetTimeout,
        fakeClearTimeout,
        activeTimers,
        flushMicrotasks
    };
}

function makeJsonResponse(status, body) {
    return {
        ok: status >= 200 && status < 300,
        status,
        text: () => Promise.resolve(JSON.stringify(body))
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

test('bounded backoff schedule grows monotonically and caps at 30s', () => {
    assert.equal(adminHls.computePollDelayMs(0), 4000);
    assert.equal(adminHls.computePollDelayMs(1), 8000);
    assert.equal(adminHls.computePollDelayMs(2), 15000);
    assert.equal(adminHls.computePollDelayMs(3), 30000);
    assert.equal(adminHls.computePollDelayMs(25), 30000);
    assert.equal(adminHls.MAX_POLL_ATTEMPTS, 30);
});

test('isActiveJobStatus recognizes authoritative backend PENDING and LEASED states only', () => {
    assert.equal(adminHls.isActiveJobStatus('PENDING'), true);
    assert.equal(adminHls.isActiveJobStatus('LEASED'), true);
    assert.equal(adminHls.isActiveJobStatus('SUCCEEDED'), false);
    assert.equal(adminHls.isActiveJobStatus('FAILED'), false);
    assert.equal(adminHls.isActiveJobStatus('CANCELLED'), false);
    assert.equal(adminHls.isActiveJobStatus('NONE'), false);
    // Legacy/non-authoritative names must NOT be treated as active
    assert.equal(adminHls.isActiveJobStatus('QUEUED'), false);
    assert.equal(adminHls.isActiveJobStatus('RUNNING'), false);
    assert.equal(adminHls.isActiveJobStatus('READY'), false);
});

test('resolveOverallPackagingDisplay distinguishes durable job statuses from package readiness', () => {
    assert.equal(adminHls.resolveOverallPackagingDisplay(null, true).key, 'DISABLED');
    assert.equal(adminHls.resolveOverallPackagingDisplay(null, false).key, 'NONE');

    // Active backend job states
    const pending = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({ latestJobStatus: 'PENDING' }), false);
    assert.equal(pending.key, 'PENDING');
    assert.equal(pending.label, 'Đang chờ xử lý');

    const leased = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({ latestJobStatus: 'LEASED' }), false);
    assert.equal(leased.key, 'LEASED');
    assert.equal(leased.label, 'Đang xử lý');

    // Terminal failure & cancellation
    const failed = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({ latestJobStatus: 'FAILED' }), false);
    assert.equal(failed.key, 'FAILED');
    assert.equal(failed.label, 'Xử lý thất bại');

    const cancelled = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({ latestJobStatus: 'CANCELLED' }), false);
    assert.equal(cancelled.key, 'CANCELLED');
    assert.equal(cancelled.label, 'Đã hủy đóng gói');

    // SUCCEEDED + all compatible artifacts READY -> READY
    const ready = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        audioTracks: [{ audioMediaAssetId: AUDIO_ID, ready: true, compatibleWithReadyVideo: true }]
    }), false);
    assert.equal(ready.key, 'READY');
    assert.equal(ready.label, 'Sẵn sàng');

    // SUCCEEDED with missing VIDEO_ONLY artifact -> NEEDS_REPACKAGE (never READY!)
    const missingVideo = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: false,
        hybridPlaybackArtifactsReady: false
    }), false);
    assert.equal(missingVideo.key, 'NEEDS_REPACKAGE');
    assert.equal(missingVideo.label, 'Cần đóng gói lại');

    // SUCCEEDED with one ready audio track and one unready/incompatible new track -> NEEDS_REPACKAGE
    const partialAudio = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        audioTracks: [
            { audioMediaAssetId: AUDIO_ID, ready: true, compatibleWithReadyVideo: true },
            { audioMediaAssetId: AUDIO_ID_2, ready: false, compatibleWithReadyVideo: false }
        ]
    }), false);
    assert.equal(partialAudio.key, 'NEEDS_REPACKAGE');
    assert.equal(partialAudio.label, 'Cần đóng gói lại');

    // SUCCEEDED with VIDEO_ONLY ready but zero audio tracks -> NEEDS_REPACKAGE
    const noAudio = adminHls.resolveOverallPackagingDisplay(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: false,
        audioTracks: []
    }), false);
    assert.equal(noAudio.key, 'NEEDS_REPACKAGE');
    assert.match(noAudio.label, /chưa có âm thanh độc lập/);
});

test('full polling integration transitions PENDING -> LEASED -> retry PENDING -> LEASED -> SUCCEEDED and blocks duplicate clicks', async () => {
    const harness = createFakeDomHarness();
    const statusQueue = [
        // 1. Initial page load: NONE
        backendStatusPayload({ latestJobId: null, latestJobStatus: 'NONE' }),
        // 2. Poll 1: LEASED (attempt 1)
        backendStatusPayload({ latestJobStatus: 'LEASED', latestJobAttemptCount: 1 }),
        // 3. Poll 2: Transient failure -> retried back to PENDING with lastError
        backendStatusPayload({ latestJobStatus: 'PENDING', latestJobAttemptCount: 1, latestJobLastError: 'Transient R2 timeout' }),
        // 4. Poll 3: LEASED (attempt 2)
        backendStatusPayload({ latestJobStatus: 'LEASED', latestJobAttemptCount: 2 }),
        // 5. Poll 4: Terminal SUCCEEDED with compatible READY artifacts
        backendStatusPayload({
            latestJobStatus: 'SUCCEEDED',
            latestJobAttemptCount: 2,
            videoOnlyReady: true,
            readyVideoPackageId: VIDEO_PKG_ID,
            hybridPlaybackArtifactsReady: true,
            audioTracks: [
                {
                    audioMediaAssetId: AUDIO_ID,
                    accessMode: 'PUBLIC',
                    expectedDestination: 'PUBLIC_HLS',
                    currentAudioVersionNumber: 1,
                    ready: true,
                    compatibleWithReadyVideo: true,
                    readyPackageId: AUDIO_PKG_ID
                }
            ]
        })
    ];

    const calls = [];
    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        calls.push({ method, url });
        if (method === 'POST' && url.endsWith('/hybrid-packaging')) {
            return Promise.resolve(makeJsonResponse(202, {
                outcome: 'ENQUEUED',
                jobId: JOB_ID,
                jobStatus: 'PENDING',
                videoMediaAssetId: VIDEO_ID,
                videoSourceVersionNumber: 1,
                status: backendStatusPayload({ latestJobStatus: 'PENDING', latestJobAttemptCount: 0 })
            }));
        }
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, statusQueue.shift()));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // Initial NONE state: button enabled, no polling scheduled
        assert.equal(harness.overallBadge.textContent, 'Chưa đóng gói');
        assert.equal(harness.requestBtn.disabled, false);
        assert.equal(harness.activeTimers().length, 0);

        // Admin clicks "Đóng gói Hybrid HLS" -> POST returns ENQUEUED / PENDING
        harness.requestBtn.dispatch('click');
        await harness.flushMicrotasks();

        assert.equal(harness.overallBadge.textContent, 'Đang chờ xử lý');
        assert.equal(harness.requestBtn.disabled, true);
        assert.equal(harness.activeTimers().length, 1);
        assert.equal(harness.activeTimers()[0].delay, 4000);

        // Duplicate click while PENDING must be rejected without sending a second POST
        const postCountBeforeDup = calls.filter((c) => c.method === 'POST').length;
        harness.requestBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(calls.filter((c) => c.method === 'POST').length, postCountBeforeDup);

        // Fire Poll 1 -> LEASED, next poll backed off to 8000ms
        const poll1 = harness.activeTimers()[0];
        poll1.cleared = true;
        poll1.fn();
        await harness.flushMicrotasks();
        assert.equal(harness.overallBadge.textContent, 'Đang xử lý');
        assert.equal(harness.requestBtn.disabled, true);
        assert.equal(harness.activeTimers().length, 1);
        assert.equal(harness.activeTimers()[0].delay, 8000);

        // Fire Poll 2 -> retried back to PENDING with error text, next poll backed off to 15000ms
        const poll2 = harness.activeTimers()[0];
        poll2.cleared = true;
        poll2.fn();
        await harness.flushMicrotasks();
        assert.equal(harness.overallBadge.textContent, 'Đang chờ xử lý');
        assert.match(harness.lastErrorBox.textContent, /Transient R2 timeout/);
        assert.equal(harness.requestBtn.disabled, true);
        assert.equal(harness.activeTimers()[0].delay, 15000);

        // Fire Poll 3 -> LEASED again, next poll backed off to 30000ms
        const poll3 = harness.activeTimers()[0];
        poll3.cleared = true;
        poll3.fn();
        await harness.flushMicrotasks();
        assert.equal(harness.overallBadge.textContent, 'Đang xử lý');
        assert.equal(harness.activeTimers()[0].delay, 30000);

        // Fire Poll 4 -> terminal SUCCEEDED + READY -> polling terminates cleanly
        const poll4 = harness.activeTimers()[0];
        poll4.cleared = true;
        poll4.fn();
        await harness.flushMicrotasks();
        assert.equal(harness.overallBadge.textContent, 'Sẵn sàng');
        assert.equal(harness.requestBtn.disabled, false);
        assert.equal(harness.activeTimers().length, 0);
    });
});

test('polling integration handles FAILED, CANCELLED, incomplete SUCCEEDED, REUSED_ACTIVE_JOB, tab hide, and 503 disabled', async () => {
    // 1. FAILED, CANCELLED, and incomplete SUCCEEDED all stop polling and allow repackage
    for (const scenario of [
        {
            status: backendStatusPayload({ latestJobStatus: 'FAILED', latestJobAttemptCount: 3, latestJobLastError: 'FFmpeg failed' }),
            expectedBadge: 'Xử lý thất bại',
            expectedErrRegex: /FFmpeg failed/
        },
        {
            status: backendStatusPayload({ latestJobStatus: 'CANCELLED', latestJobAttemptCount: 1, latestJobLastError: 'Superseded by operator' }),
            expectedBadge: 'Đã hủy đóng gói',
            expectedErrRegex: /Superseded by operator/
        },
        {
            status: backendStatusPayload({ latestJobStatus: 'SUCCEEDED', videoOnlyReady: false, hybridPlaybackArtifactsReady: false }),
            expectedBadge: 'Cần đóng gói lại',
            expectedErrRegex: /^$/
        }
    ]) {
        const harness = createFakeDomHarness();
        const fetchImpl = (url) => {
            if (url.endsWith('/hybrid-packaging/status')) {
                return Promise.resolve(makeJsonResponse(200, scenario.status));
            }
            return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
        };
        await withDomEnvironment(harness, fetchImpl, async () => {
            adminHls.initHybridHlsAdmin();
            await harness.flushMicrotasks();
            assert.equal(harness.overallBadge.textContent, scenario.expectedBadge);
            assert.equal(harness.requestBtn.disabled, false);
            assert.equal(harness.requestBtn.textContent, 'Đóng gói lại Hybrid HLS');
            assert.equal(harness.activeTimers().length, 0);
            assert.match(harness.lastErrorBox.textContent, scenario.expectedErrRegex);
        });
    }

    // 2. REUSED_ACTIVE_JOB shows info alert, keeps polling active, and visibilitychange pauses polling
    {
        const harness = createFakeDomHarness();
        const fetchImpl = (url, opts = {}) => {
            if (opts.method === 'POST' && url.endsWith('/hybrid-packaging')) {
                return Promise.resolve(makeJsonResponse(202, {
                    outcome: 'REUSED_ACTIVE_JOB',
                    jobId: JOB_ID,
                    jobStatus: 'LEASED',
                    videoMediaAssetId: VIDEO_ID,
                    videoSourceVersionNumber: 1,
                    status: backendStatusPayload({ latestJobStatus: 'LEASED', latestJobAttemptCount: 1 })
                }));
            }
            if (url.endsWith('/hybrid-packaging/status')) {
                return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobId: null, latestJobStatus: 'NONE' })));
            }
            return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
        };
        await withDomEnvironment(harness, fetchImpl, async () => {
            adminHls.initHybridHlsAdmin();
            await harness.flushMicrotasks();

            harness.requestBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.match(harness.alertBox.textContent, /Đã có tác vụ đóng gói Hybrid HLS đang hoạt động/);
            assert.equal(harness.overallBadge.textContent, 'Đang xử lý');
            assert.equal(harness.activeTimers().length, 1);

            // Hiding tab pauses polling immediately with clear background-processing copy
            harness.doc.hidden = true;
            harness.doc.dispatch('visibilitychange');
            assert.equal(harness.activeTimers().length, 0);
            assert.match(harness.pollingHint.textContent, /Tab đang ẩn — hệ thống vẫn tiếp tục xử lý nền/);
        });
    }

    // 3. Disabled admission (503 HYBRID_PACKAGING_DISABLED) disables button and stops polling
    {
        const harness = createFakeDomHarness();
        const fetchImpl = (url, opts = {}) => {
            if (opts.method === 'POST' && url.endsWith('/hybrid-packaging')) {
                return Promise.resolve(makeJsonResponse(503, {
                    code: 'HYBRID_PACKAGING_DISABLED',
                    message: 'Hybrid HLS packaging request admission is disabled.'
                }));
            }
            if (url.endsWith('/hybrid-packaging/status')) {
                return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobId: null, latestJobStatus: 'NONE' })));
            }
            return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
        };
        await withDomEnvironment(harness, fetchImpl, async () => {
            adminHls.initHybridHlsAdmin();
            await harness.flushMicrotasks();
            harness.requestBtn.dispatch('click');
            await harness.flushMicrotasks();
            assert.equal(harness.overallBadge.textContent, 'Tính năng chưa được bật');
            assert.equal(harness.requestBtn.disabled, true);
            assert.equal(harness.activeTimers().length, 0);
        });
    }
});

test('formatPackagingActionError handles 503 disabled, 409 conflict, and 413 oversized cleanly', () => {
    const disabled = adminHls.formatPackagingActionError(503, { code: 'HYBRID_PACKAGING_DISABLED' });
    assert.equal(disabled.disabled, true);
    assert.match(disabled.message, /không khả dụng|kiểm tra cấu hình/i);

    const conflict = adminHls.formatPackagingActionError(409, { code: 'PACKAGING_MODE_CONFLICT' });
    assert.equal(conflict.disabled, false);
    assert.equal(conflict.level, 'warning');
    assert.match(conflict.message, /tác vụ xử lý HLS khác/i);

    const tooLarge = adminHls.formatPackagingActionError(413, { code: 'UPLOAD_TOO_LARGE' });
    assert.equal(tooLarge.level, 'error');
    assert.match(tooLarge.message, /giới hạn dung lượng/);
});

test('resolveAudioReadinessBadge classifies archived, ready, incompatible, and unready tracks', () => {
    assert.equal(adminHls.resolveAudioReadinessBadge({ publicationStatus: 'ARCHIVED' }, null).label, 'Đã lưu trữ');
    assert.equal(adminHls.resolveAudioReadinessBadge({ publicationStatus: 'PUBLISHED' }, null).label, 'Chưa đóng gói');
    assert.equal(
        adminHls.resolveAudioReadinessBadge({ publicationStatus: 'PUBLISHED' }, { ready: true, compatibleWithReadyVideo: true }).label,
        'Sẵn sàng'
    );
    assert.equal(
        adminHls.resolveAudioReadinessBadge({ publicationStatus: 'PUBLISHED' }, { ready: true, compatibleWithReadyVideo: false }).label,
        'Cần đóng gói lại'
    );
});

test('local-first helpers format 503 LOCAL_FIRST_DISABLED, file sizes, and 3-rendition probe summary cleanly', () => {
    const lfDisabled = adminHls.formatPackagingActionError(503, { code: 'LOCAL_FIRST_DISABLED' });
    assert.equal(lfDisabled.disabled, true);
    assert.match(lfDisabled.message, /Local-First chưa được bật/);

    assert.equal(adminHls.formatFileSizeBytes(512), '512 B');
    assert.equal(adminHls.formatFileSizeBytes(1024 * 1024 * 2), '2.0 MiB');
    assert.equal(adminHls.formatFileSizeBytes(1024 * 1024 * 1024 * 4), '4.00 GiB');

    const lines4k = adminHls.formatProbeSummaryLines({
        relativePath: 'movies/kiem-lai-4k.mp4',
        sizeBytes: 4 * 1024 * 1024 * 1024,
        displayWidth: 3840,
        displayHeight: 1608,
        videoCodec: 'h264',
        durationSeconds: 1320.5,
        hasEmbeddedAudio: true,
        embeddedAudioCodec: 'aac',
        embeddedAudioChannels: 2,
        embeddedAudioSampleRateHz: 48000,
        embeddedAudioLanguage: 'zh',
        eligibleForThreeRenditionPolicy: true,
        eligibleTiers: [
            { tierName: '720p', displayLabel: '720p — 1280x536', width: 1280, height: 536 },
            { tierName: '1080p', displayLabel: '1080p — 1920x804', width: 1920, height: 804 },
            { tierName: '2160p', displayLabel: '4K (2160p) — 3840x1608', width: 3840, height: 1608 }
        ]
    });
    assert.equal(lines4k.length, 4);
    assert.match(lines4k[0], /movies\/kiem-lai-4k\.mp4/);
    assert.match(lines4k[1], /3840x1608/);
    assert.match(lines4k[2], /Âm thanh gốc nhúng sẵn: Có/);
    assert.match(lines4k[3], /4K \(2160p\) — 3840x1608/);

    const lines480 = adminHls.formatProbeSummaryLines({
        relativePath: 'movies/small-480p.mp4',
        sizeBytes: 25 * 1024 * 1024,
        displayWidth: 854,
        displayHeight: 480,
        videoCodec: 'h264',
        durationSeconds: 60,
        hasEmbeddedAudio: false,
        eligibleForThreeRenditionPolicy: false,
        eligibleTiers: [],
        policyRejectionReason: 'Source below 720p rejected.'
    });
    assert.match(lines480[3], /Không đạt chính sách 3 mức chất lượng/);
    assert.match(lines480[3], /Source below 480|Source below 720p rejected/);
});

test('resolveSimpleProcessingState maps authoritative backend statuses to clear Vietnamese user-facing states without fake progress', () => {
    const noVideo = adminHls.resolveSimpleProcessingState(null, { hasVideo: false });
    assert.equal(noVideo.label, 'Chưa có video');
    assert.equal(noVideo.active, false);
    assert.equal(noVideo.showRetry, false);

    const checking = adminHls.resolveSimpleProcessingState(null, { hasVideo: false, checking: true });
    assert.equal(checking.label, 'Đang kiểm tra video');
    assert.equal(checking.active, true);

    const pending = adminHls.resolveSimpleProcessingState(backendStatusPayload({ latestJobStatus: 'PENDING' }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(pending.label, 'Đang chờ xử lý');
    assert.equal(pending.active, true);
    assert.equal(pending.showRetry, false);

    const processing = adminHls.resolveSimpleProcessingState(backendStatusPayload({ latestJobStatus: 'LEASED' }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(processing.label, 'Đang xử lý video và âm thanh');
    assert.equal(processing.key, 'PROCESSING');
    assert.equal(processing.active, true);
    assert.equal(processing.publicReady, false);

    const ready = adminHls.resolveSimpleProcessingState(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        publicPlaybackReady: true,
        publicReadinessReason: 'READY',
        hasPendingOrUnreadyOptionalPrivateAudio: false,
        audioTracks: [{ audioMediaAssetId: AUDIO_ID, accessMode: 'PUBLIC', expectedDestination: 'PUBLIC_HLS', ready: true, compatibleWithReadyVideo: true }]
    }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(ready.key, 'READY');
    assert.equal(ready.label, 'Sẵn sàng phát sóng');
    assert.equal(ready.publicReady, true);
    assert.equal(ready.active, false);
    assert.equal(ready.showRetry, false);

    // UX-02 exact reviewer reproduction: PRIVATE-only READY audio MUST NOT produce public-playback READY!
    const privateOnlyRepro = adminHls.resolveSimpleProcessingState(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        audioTracks: [{ audioMediaAssetId: AUDIO_ID, accessMode: 'PRIVATE', expectedDestination: 'PRIVATE_HLS', ready: true, compatibleWithReadyVideo: true }]
    }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(privateOnlyRepro.key, 'NEEDS_PUBLIC_AUDIO');
    assert.equal(privateOnlyRepro.label, 'Cần âm thanh công khai');
    assert.equal(privateOnlyRepro.publicReady, false);
    assert.match(privateOnlyRepro.subtext, /lồng tiếng riêng tư đơn lẻ không đủ điều kiện phát công khai/);

    // UX-02: Unpublished (DRAFT) PUBLIC audio MUST NOT produce public-playback READY!
    const unpublishedPublic = adminHls.resolveSimpleProcessingState(backendStatusPayload({
        latestJobStatus: 'SUCCEEDED',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        publicPlaybackReady: false,
        publicReadinessReason: 'PUBLIC_AUDIO_UNPUBLISHED',
        hasUnpublishedPublicAudio: true,
        audioTracks: [{ audioMediaAssetId: AUDIO_ID, accessMode: 'PUBLIC', expectedDestination: 'PUBLIC_HLS', ready: true, compatibleWithReadyVideo: true }]
    }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(unpublishedPublic.key, 'PUBLIC_AUDIO_UNPUBLISHED');
    assert.equal(unpublishedPublic.label, 'Chưa xuất bản âm thanh công khai');
    assert.equal(unpublishedPublic.publicReady, false);

    // UX-02: Pending or failed optional PRIVATE dub MUST NOT downgrade already-READY public playback!
    const readyWithPendingDub = adminHls.resolveSimpleProcessingState(backendStatusPayload({
        latestJobStatus: 'PENDING',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        publicPlaybackReady: true,
        publicReadinessReason: 'READY',
        hasPendingOrUnreadyOptionalPrivateAudio: true,
        audioTracks: [
            { audioMediaAssetId: AUDIO_ID, accessMode: 'PUBLIC', expectedDestination: 'PUBLIC_HLS', ready: true, compatibleWithReadyVideo: true },
            { audioMediaAssetId: AUDIO_ID_2, accessMode: 'PRIVATE', expectedDestination: 'PRIVATE_HLS', ready: false, compatibleWithReadyVideo: false }
        ]
    }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(readyWithPendingDub.key, 'READY');
    assert.equal(readyWithPendingDub.label, 'Sẵn sàng phát sóng');
    assert.equal(readyWithPendingDub.publicReady, true);
    assert.equal(readyWithPendingDub.active, true);
    assert.match(readyWithPendingDub.dubNotice, /lồng tiếng riêng tư.*Bản phát công khai vẫn sẵn sàng/);

    const readyWithFailedDub = adminHls.resolveSimpleProcessingState(backendStatusPayload({
        latestJobStatus: 'FAILED',
        latestJobLastError: 'Dub encode error',
        videoOnlyReady: true,
        readyVideoPackageId: VIDEO_PKG_ID,
        hybridPlaybackArtifactsReady: true,
        publicPlaybackReady: true,
        publicReadinessReason: 'READY',
        hasPendingOrUnreadyOptionalPrivateAudio: true
    }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(readyWithFailedDub.key, 'READY');
    assert.equal(readyWithFailedDub.label, 'Sẵn sàng phát sóng');
    assert.equal(readyWithFailedDub.publicReady, true);
    assert.equal(readyWithFailedDub.showRetry, true);
    assert.match(readyWithFailedDub.dubNotice, /Bản phát công khai vẫn sẵn sàng.*gặp sự cố/);

    const failed = adminHls.resolveSimpleProcessingState(backendStatusPayload({ latestJobStatus: 'FAILED', latestJobLastError: 'FFmpeg error', publicPlaybackReady: false, publicReadinessReason: 'VIDEO_NOT_READY' }), { hasVideo: true, videoIsLocalFirst: true, loadedOnce: true });
    assert.equal(failed.label, 'Xử lý thất bại');
    assert.equal(failed.active, false);
    assert.equal(failed.showRetry, true);

    const notPackaged = adminHls.resolveSimpleProcessingState(backendStatusPayload({ latestJobStatus: 'NONE', publicPlaybackReady: false, publicReadinessReason: 'VIDEO_NOT_READY' }), { hasVideo: true, videoIsLocalFirst: false, loadedOnce: true });
    assert.equal(notPackaged.key, 'NOT_PACKAGED');
    assert.equal(notPackaged.label, 'Chưa có gói HLS');
    assert.equal(notPackaged.publicReady, false);
    assert.equal(notPackaged.showRetry, false);
});

test('UX-01 & UX-03: lost network response and PARTIAL_INGEST_FAILURE reconcile authoritative backend state cleanly', async () => {
    const harness = createFakeDomHarness();
    harness.section.setAttribute('data-has-video', 'false');
    harness.section.setAttribute('data-current-video-asset-id', '');
    harness.section.setAttribute('data-video-is-local-first', 'false');
    harness.section.setAttribute('data-local-first-enabled', 'true');
    harness.section.setAttribute('data-local-first-api', '/admin/screen/titles/t1/entries/e1/local-first');
    harness.section.open = false;

    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const addEl = (id, tag = 'div') => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        extraElements.set(id, el);
        return el;
    };

    const simpleBadge = addEl('simpleProcessingBadge', 'span');
    const simpleAlert = addEl('simpleMediaAlert', 'div');
    const openVideoBtn = addEl('openSimpleVideoPickerBtn', 'button');
    const videoForm = addEl('simpleVideoIngestForm', 'form');
    const videoSelect = addEl('simpleVideoSelect', 'select');
    const saveVideoBtn = addEl('simpleSaveAndProcessBtn', 'button');
    const dubForm = addEl('simpleDubbedAudioForm', 'form');
    const dubSelect = addEl('simpleDubAudioSelect', 'select');

    let statusFetchCount = 0;
    let ingestAttempt = 0;
    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        if (method === 'POST' && url.endsWith('/local-first/ingest-video')) {
            ingestAttempt += 1;
            if (ingestAttempt === 1) {
                return Promise.reject(new Error('Network connection reset'));
            }
            return Promise.resolve(makeJsonResponse(500, {
                code: 'PARTIAL_INGEST_FAILURE',
                message: 'Video đã được lưu, nhưng chưa thể đưa vào hàng đợi xử lý nền.',
                failedStage: 'ENQUEUE_PACKAGING',
                videoAttached: true,
                videoMediaAssetId: VIDEO_ID,
                originalAudioAttached: true,
                dubbedAudioAttached: false,
                packagingEnqueued: false,
                recoverableByRetry: true
            }));
        }
        if (method === 'POST' && url.endsWith('/local-first/add-dubbed-audio')) {
            return Promise.resolve(makeJsonResponse(201, {
                audioTrack: { id: 'dub-1', displayLabel: 'Tập 01 - Lồng tiếng', accessMode: 'PRIVATE' },
                packagingOutcome: { outcome: 'REUSED_ACTIVE_JOB', jobId: JOB_ID, jobStatus: 'PENDING' },
                reconciledExisting: true
            }));
        }
        if (url.endsWith('/hybrid-packaging/status')) {
            statusFetchCount += 1;
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                latestJobStatus: 'NONE',
                videoMediaAssetId: VIDEO_ID,
                publicPlaybackReady: false,
                publicReadinessReason: 'VIDEO_NOT_READY'
            })));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // 1. Ambiguous network error triggers authoritative refreshAll() and reconciles attached video ID!
        videoSelect.value = 'ep01.mp4';
        videoForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();

        assert.equal(statusFetchCount, 1);
        assert.match(simpleAlert.textContent, /Mất kết nối.*tự động đồng bộ lại trạng thái mới nhất/);
        assert.equal(harness.section.getAttribute('data-current-video-asset-id'), VIDEO_ID);
        assert.equal(openVideoBtn.textContent, 'Thay video');

        // 2. Structured PARTIAL_INGEST_FAILURE refreshes authoritative status & surfaces truthful warning
        videoForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();
        assert.equal(statusFetchCount, 2);
        assert.match(simpleAlert.textContent, /Video đã được lưu, nhưng chưa thể đưa vào hàng đợi/);

        // 3. Reconciled dubbed-audio retry displays non-duplicate reuse confirmation
        dubSelect.value = 'ep01-dub.m4a';
        dubForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();
        assert.match(simpleAlert.textContent, /đã tồn tại với cùng nội dung.*không tạo trùng lặp/);
    });
});

test('simplified workflow lazy-loads sources on picker open, submits Lưu và xử lý with optional dub, and supports Thêm file lồng tiếng', async () => {
    const harness = createFakeDomHarness();
    // Configure as a brand-new episode with NO video and Local-First enabled
    harness.section.setAttribute('data-has-video', 'false');
    harness.section.setAttribute('data-current-video-asset-id', '');
    harness.section.setAttribute('data-video-is-local-first', 'false');
    harness.section.setAttribute('data-local-first-enabled', 'true');
    harness.section.setAttribute('data-local-first-api', '/admin/screen/titles/t1/entries/e1/local-first');
    harness.section.open = false;

    const addEl = (id, tag = 'div', attrs = {}) => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        el.attributes = { ...attrs };
        // Register in harness DOM map by wrapping getElementById
        extraElements.set(id, el);
        return el;
    };
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);

    const simpleBadge = addEl('simpleProcessingBadge', 'span');
    const simpleSubtext = addEl('simpleProcessingSubtext', 'div');
    const simpleProgressWrap = addEl('simpleProcessingProgressWrap', 'div');
    const simpleProgressMsg = addEl('simpleProgressMessage', 'div');
    const simpleAlert = addEl('simpleMediaAlert', 'div');
    const simpleEmptyVideo = addEl('simpleEmptyVideoState', 'div');
    const simpleAttachedBox = addEl('simpleAttachedVideoBox', 'div');
    const simpleLocalSummary = addEl('simpleLocalFirstSummaryBox', 'div');
    const simpleAudioBox = addEl('simpleAudioTracksBox', 'div');
    const simpleAudioList = addEl('simpleAudioSummaryList', 'div');
    const openVideoBtn = addEl('openSimpleVideoPickerBtn', 'button');
    const openDubBtn = addEl('openSimpleDubPickerBtn', 'button');
    const videoPanel = addEl('simpleVideoWorkflowPanel', 'div');
    videoPanel.style.display = 'none';
    const videoForm = addEl('simpleVideoIngestForm', 'form');
    const videoSelect = addEl('simpleVideoSelect', 'select');
    const optDubSelect = addEl('simpleOptionalDubSelect', 'select');
    const saveVideoBtn = addEl('simpleSaveAndProcessBtn', 'button');
    const dubPanel = addEl('simpleDubbedAudioPanel', 'div');
    dubPanel.style.display = 'none';
    const dubForm = addEl('simpleDubbedAudioForm', 'form');
    const dubSelect = addEl('simpleDubAudioSelect', 'select');
    const saveDubBtn = addEl('simpleSaveDubBtn', 'button');

    const calls = [];
    const fetchImpl = (url, opts = {}) => {
        const method = opts.method || 'GET';
        const parsedBody = opts.body && typeof opts.body === 'string' ? JSON.parse(opts.body) : null;
        calls.push({ method, url, body: parsedBody });

        if (url.includes('/local-first/sources')) {
            return Promise.resolve(makeJsonResponse(200, {
                sources: [
                    { relativePath: 'KiemLai_Tap01.mp4', filename: 'KiemLai_Tap01.mp4', mediaKind: 'VIDEO', sizeBytes: 1024 * 1024 * 500 },
                    { relativePath: 'KiemLai_Tap01_Dub.m4a', filename: 'KiemLai_Tap01_Dub.m4a', mediaKind: 'AUDIO', sizeBytes: 1024 * 1024 * 20 }
                ]
            }));
        }
        if (method === 'POST' && url.endsWith('/local-first/ingest-video')) {
            return Promise.resolve(makeJsonResponse(200, {
                videoMediaAssetId: VIDEO_ID,
                videoDisplayName: 'Tập 01 - Video',
                embeddedAudioMissing: false,
                dubbedAudioTrack: { id: 'dub-1', displayLabel: 'Tập 01 - Lồng tiếng', accessMode: 'PRIVATE' },
                packagingOutcome: { outcome: 'ENQUEUED', jobId: JOB_ID, jobStatus: 'PENDING' }
            }));
        }
        if (method === 'POST' && url.endsWith('/local-first/add-dubbed-audio')) {
            return Promise.resolve(makeJsonResponse(201, {
                audioTrack: { id: 'dub-2', displayLabel: 'Tập 01 - Lồng tiếng 2', accessMode: 'PRIVATE' },
                packagingOutcome: { outcome: 'ENQUEUED', jobId: JOB_ID, jobStatus: 'PENDING' }
            }));
        }
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                latestJobStatus: 'PENDING',
                audioTracks: [
                    { audioMediaAssetId: AUDIO_ID, accessMode: 'PUBLIC', expectedDestination: 'PUBLIC_HLS', ready: false, compatibleWithReadyVideo: false },
                    { audioMediaAssetId: AUDIO_ID_2, accessMode: 'PRIVATE', expectedDestination: 'PRIVATE_HLS', ready: false, compatibleWithReadyVideo: false }
                ]
            })));
        }
        return Promise.resolve(makeJsonResponse(200, {
            audioTracks: [
                { id: 't-orig', audioMediaAssetId: AUDIO_ID, trackKind: 'ORIGINAL', languageCode: 'zh', displayLabel: 'Tập 01 - Âm thanh gốc', accessMode: 'PUBLIC', publicationStatus: 'PUBLISHED', isDefault: true, displayOrder: 0, revocationEpoch: 1 },
                { id: 't-dub', audioMediaAssetId: AUDIO_ID_2, trackKind: 'DUBBED', languageCode: 'vi', displayLabel: 'Tập 01 - Lồng tiếng', accessMode: 'PRIVATE', publicationStatus: 'DRAFT', isDefault: false, displayOrder: 1, revocationEpoch: 1 }
            ],
            subtitles: []
        }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // 1. AUD-21: Page load with NO video calls ONLY /tracks (loads pre-attached dubs & subtitle badge),
        // making ZERO /hybrid-packaging/status and ZERO /local-first/sources requests!
        assert.equal(calls.length, 1);
        assert.equal(calls[0].url, '/admin/screen/titles/t1/entries/e1/tracks');
        assert.equal(calls.filter((c) => c.url.includes('/hybrid-packaging/status')).length, 0);
        assert.equal(calls.filter((c) => c.url.includes('/local-first/sources')).length, 0);
        assert.equal(simpleBadge.textContent, 'Chưa có video');
        assert.equal(simpleProgressWrap.style.display, 'none');

        // 2. Clicking "Chọn video mới" opens picker & lazy-loads sources ONCE
        openVideoBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(videoPanel.style.display, 'block');
        assert.equal(calls.filter((c) => c.url.includes('/local-first/sources')).length, 1);

        // Select original video + optional dubbed audio and submit "Lưu và xử lý"
        videoSelect.value = 'KiemLai_Tap01.mp4';
        optDubSelect.value = 'KiemLai_Tap01_Dub.m4a';
        videoForm.dispatch('submit', { preventDefault() {} });
        // Duplicate submit while in-flight is ignored
        videoForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();

        const ingestCalls = calls.filter((c) => c.url.endsWith('/local-first/ingest-video'));
        assert.equal(ingestCalls.length, 1);
        assert.equal(ingestCalls[0].body.relativePath, 'KiemLai_Tap01.mp4');
        assert.equal(ingestCalls[0].body.dubbedAudioRelativePath, 'KiemLai_Tap01_Dub.m4a');
        assert.equal(ingestCalls[0].body.extractEmbeddedOriginalAudio, true);
        assert.equal(ingestCalls[0].body.enqueueHybridPackaging, true);
        assert.equal(simpleBadge.textContent, 'Đang chờ xử lý');
        assert.equal(simpleProgressWrap.style.display, 'block');
        assert.equal(simpleAudioBox.style.display, 'block');
        assert.equal(simpleAudioList.children.length, 2);
        assert.equal(harness.activeTimers().length, 1);

        // 3. Clicking "Thêm file lồng tiếng" reuses cached sources (no redundant directory scan!) and submits add-dubbed-audio
        openDubBtn.dispatch('click');
        await harness.flushMicrotasks();
        assert.equal(dubPanel.style.display, 'block');
        assert.equal(calls.filter((c) => c.url.includes('/local-first/sources')).length, 1);

        dubSelect.value = 'KiemLai_Tap01_Dub.m4a';
        dubForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();

        const dubCalls = calls.filter((c) => c.url.endsWith('/local-first/add-dubbed-audio'));
        assert.equal(dubCalls.length, 1);
        assert.equal(dubCalls[0].body.relativePath, 'KiemLai_Tap01_Dub.m4a');
        assert.match(simpleAlert.textContent, /Tập 01 - Lồng tiếng 2/);

        // Clean up timer via pagehide
        harness.win.dispatch('pagehide');
        assert.equal(harness.activeTimers().length, 0);
    });
});

test('AUD-19 & AUD-26 prereq: Admin subtitle preview targets visible adminAttachedVideoPlayer via authenticated admin URL and handles load/error/Local-First truthfully', async () => {
    const harness = createFakeDomHarness();
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);

    const makeVideoEl = (id, srcUrl, hidden = false) => {
        const tracks = [];
        const textTracks = [];
        const sourceEl = { tagName: 'SOURCE', getAttribute: (k) => (k === 'src' ? srcUrl : null) };
        const el = {
            id,
            tagName: 'VIDEO',
            hidden,
            style: {},
            src: '',
            currentSrc: '',
            children: srcUrl ? [sourceEl] : [],
            textTracks,
            getAttribute: () => null,
            querySelectorAll(sel) {
                if (sel === 'source') return this.children.filter((c) => c.tagName === 'SOURCE');
                if (sel === 'track[data-admin-preview="true"]') {
                    return tracks.filter((t) => t.getAttribute('data-admin-preview') === 'true');
                }
                return [];
            },
            appendChild(child) {
                child.parentNode = el;
                child.remove = () => {
                    const idx = tracks.indexOf(child);
                    if (idx >= 0) tracks.splice(idx, 1);
                };
                const tt = { mode: 'disabled' };
                child.track = tt;
                tracks.push(child);
                textTracks.push(tt);
                return child;
            },
            removeChild(child) {
                const idx = tracks.indexOf(child);
                if (idx >= 0) tracks.splice(idx, 1);
            },
            scrollIntoView() { this.scrolled = true; },
            _tracks: tracks
        };
        extraElements.set(id, el);
        return el;
    };

    // Hidden completedVideoPlayer + visible adminAttachedVideoPlayer
    makeVideoEl('completedVideoPlayer', '/media/assets/old/content', true);
    const attachedPlayer = makeVideoEl('adminAttachedVideoPlayer', '/media/assets/vid-1/content', false);

    assert.equal(adminHls.findVisibleAdminVideoPlayer(harness.doc), attachedPlayer);
    assert.equal(
        adminHls.buildAdminSubtitlePreviewUrl('/admin/screen/titles/t1/entries/e1/tracks', 'sub-1', 12345),
        '/admin/screen/titles/t1/entries/e1/tracks/subtitles/sub-1/content?previewTs=12345'
    );

    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload()));
        }
        return Promise.resolve(makeJsonResponse(200, {
            audioTracks: [],
            subtitles: [
                {
                    id: 'sub-draft-1',
                    subtitleMediaAssetId: '99999999-9999-4999-8999-999999999999',
                    languageCode: 'vi',
                    displayLabel: 'Tiếng Việt (Nháp)',
                    accessMode: 'PRIVATE',
                    publicationStatus: 'DRAFT',
                    isDefault: false,
                    displayOrder: 0
                }
            ]
        }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        const tbody = harness.doc.getElementById('hybridSubtitlesBody');
        assert.equal(tbody.children.length, 1);
        const actionsWrap = tbody.children[0].children[3].children[0];
        const previewBtn = actionsWrap.children.find((c) => c.textContent === 'Xem thử');
        assert.ok(previewBtn, 'Preview button must render for DRAFT/PRIVATE subtitle when admin video player is visible');
        assert.equal(previewBtn.disabled, false);

        // First preview click attaches authenticated admin track (never /media/assets/...)
        previewBtn.dispatch('click');
        assert.equal(attachedPlayer._tracks.length, 1);
        const firstTrack = attachedPlayer._tracks[0];
        assert.match(
            firstTrack.getAttribute('src'),
            /^\/admin\/screen\/titles\/t1\/entries\/e1\/tracks\/subtitles\/sub-draft-1\/content\?previewTs=\d+$/
        );
        assert.doesNotMatch(firstTrack.getAttribute('src'), /\/media\/assets\//);
        assert.match(harness.alertBox.textContent, /Đang nạp phụ đề/);

        // Load event marks preview successful truthfully
        firstTrack.dispatch('load');
        assert.equal(firstTrack.track.mode, 'showing');
        assert.match(harness.alertBox.textContent, /Đã tải phụ đề/);

        // Second preview click replaces previous track without duplicates; error event cleans up and reports error
        previewBtn.dispatch('click');
        assert.equal(attachedPlayer._tracks.length, 1);
        const secondTrack = attachedPlayer._tracks[0];
        secondTrack.dispatch('error');
        assert.equal(attachedPlayer._tracks.length, 0);
        assert.match(harness.alertBox.textContent, /Không thể tải tệp phụ đề/);
    });

    // Local-First entry without formatter/video disables preview truthfully
    const lfHarness = createFakeDomHarness();
    lfHarness.section.setAttribute('data-video-is-local-first', 'true');
    assert.equal(adminHls.findVisibleAdminVideoPlayer(lfHarness.doc), null);

    await withDomEnvironment(lfHarness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await lfHarness.flushMicrotasks();
        const tbody = lfHarness.doc.getElementById('hybridSubtitlesBody');
        const actionsWrap = tbody.children[0].children[3].children[0];
        const previewBtn = actionsWrap.children.find((c) => c.textContent === 'Xem thử');
        assert.ok(previewBtn);
        assert.equal(previewBtn.disabled, true);
        assert.equal(previewBtn.getAttribute('aria-disabled'), 'true');
        assert.match(previewBtn.title, /Local-First/);
    });

    // IMP-01: Local-First entry WITH ScreenAdminSubtitleFormatter enables both "Xem thử" (HLS preview) and "Định dạng phụ đề"
    const hlsPreviewHarness = createFakeDomHarness();
    hlsPreviewHarness.section.setAttribute('data-has-video', 'true');
    hlsPreviewHarness.section.setAttribute('data-video-is-local-first', 'true');
    const openedCalls = [];
    const origFormatter = globalThis.ScreenAdminSubtitleFormatter;
    globalThis.ScreenAdminSubtitleFormatter = {
        initSubtitleFormatterModal() {
            return {
                openForSubtitle(sub, opts) {
                    openedCalls.push({ subId: sub.id, mode: opts.mode });
                }
            };
        }
    };
    try {
        await withDomEnvironment(hlsPreviewHarness, fetchImpl, async () => {
            adminHls.initHybridHlsAdmin();
            await hlsPreviewHarness.flushMicrotasks();
            const tbody = hlsPreviewHarness.doc.getElementById('hybridSubtitlesBody');
            const actionsWrap = tbody.children[0].children[3].children[0];
            const previewBtn = actionsWrap.children.find((c) => c.textContent === 'Xem thử');
            const formatBtn = actionsWrap.children.find((c) => c.textContent === 'Định dạng phụ đề');
            assert.ok(previewBtn);
            assert.ok(formatBtn);
            assert.equal(previewBtn.disabled, false);
            assert.equal(formatBtn.disabled, false);
            previewBtn.dispatch('click');
            formatBtn.dispatch('click');
            assert.deepEqual(openedCalls, [
                { subId: 'sub-draft-1', mode: 'preview' },
                { subId: 'sub-draft-1', mode: 'format' }
            ]);
        });
    } finally {
        globalThis.ScreenAdminSubtitleFormatter = origFormatter;
    }
});

test('AUD-20: ARCHIVED audio/subtitle rows never render Publish button and Advanced localFirstVideoForm uses unified ingest handler', async () => {
    const harness = createFakeDomHarness();
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const makeEl = (id, tag = 'DIV') => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        extraElements.set(id, el);
        return el;
    };

    harness.section.setAttribute('data-has-video', 'false');
    harness.section.setAttribute('data-video-is-local-first', 'false');
    harness.section.setAttribute('data-local-first-enabled', 'true');
    harness.section.setAttribute('data-entry-status', 'DRAFT');
    harness.section.setAttribute('data-title-status', 'DRAFT');
    harness.section.setAttribute('data-local-first-api', '/admin/screen/titles/t1/entries/e1/local-first');

    const advForm = makeEl('localFirstVideoForm', 'FORM');
    const pathInput = makeEl('localFirstVideoPathInput', 'INPUT');
    pathInput.value = 'movies/ep01.mp4';
    const extractCb = makeEl('localFirstExtractAudioCheckbox', 'INPUT');
    extractCb.checked = true;
    const enqueueCb = makeEl('localFirstAutoEnqueueCheckbox', 'INPUT');
    enqueueCb.checked = true;
    const ingestBtn = makeEl('ingestLocalVideoBtn', 'BUTTON');
    const durationEl = makeEl('entryDurationValue', 'TD');
    durationEl.textContent = 'Chưa thiết lập';

    const fetchImpl = (url, init = {}) => {
        if ((init.method || 'GET') === 'POST' && url.endsWith('/local-first/ingest-video')) {
            return Promise.resolve(makeJsonResponse(201, {
                entryId: 'e1',
                videoMediaAssetId: VIDEO_ID,
                relativePath: 'movies/ep01.mp4',
                updatedDurationSeconds: 1425,
                packagingOutcome: { outcome: 'ENQUEUED', jobId: JOB_ID, jobStatus: 'PENDING' }
            }));
        }
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobStatus: 'NONE' })));
        }
        return Promise.resolve(makeJsonResponse(200, {
            audioTracks: [
                { id: 'a-draft', audioMediaAssetId: AUDIO_ID, trackKind: 'ORIGINAL', languageCode: 'zh', displayLabel: 'Draft Audio', accessMode: 'PUBLIC', publicationStatus: 'DRAFT', isDefault: true, displayOrder: 0, revocationEpoch: 1 },
                { id: 'a-arch', audioMediaAssetId: AUDIO_ID_2, trackKind: 'DUBBED', languageCode: 'vi', displayLabel: 'Archived Audio', accessMode: 'PRIVATE', publicationStatus: 'ARCHIVED', isDefault: false, displayOrder: 1, revocationEpoch: 1 }
            ],
            subtitles: [
                { id: 's-draft', subtitleMediaAssetId: '99999999-9999-4999-8999-999999999991', languageCode: 'vi', displayLabel: 'Draft Sub', accessMode: 'PUBLIC', publicationStatus: 'DRAFT', isDefault: true, displayOrder: 0 },
                { id: 's-arch', subtitleMediaAssetId: '99999999-9999-4999-8999-999999999992', languageCode: 'en', displayLabel: 'Archived Sub', accessMode: 'PUBLIC', publicationStatus: 'ARCHIVED', isDefault: false, displayOrder: 1 }
            ]
        }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // Audio table: DRAFT has Xuất bản + Lưu trữ; ARCHIVED has NEITHER!
        const audioRows = harness.doc.getElementById('hybridAudioTracksBody').children;
        assert.equal(audioRows.length, 2);
        const draftAudioButtons = audioRows[0].children[4].children[0].children.map((c) => c.textContent);
        const archAudioButtons = audioRows[1].children[4].children[0].children.map((c) => c.textContent);
        assert.deepEqual(draftAudioButtons, ['Xuất bản', 'Lưu trữ']);
        assert.deepEqual(archAudioButtons, []);

        // Subtitle table: DRAFT has Thay tệp .vtt, Xem thử, Xuất bản, Lưu trữ; ARCHIVED has NO Xuất bản/Lưu trữ/Thay tệp!
        const subRows = harness.doc.getElementById('hybridSubtitlesBody').children;
        assert.equal(subRows.length, 2);
        const draftSubButtons = subRows[0].children[3].children[0].children.filter((c) => c.tagName === 'BUTTON').map((c) => c.textContent);
        const archSubButtons = subRows[1].children[3].children[0].children.filter((c) => c.tagName === 'BUTTON').map((c) => c.textContent);
        assert.ok(draftSubButtons.includes('Xuất bản'));
        assert.ok(!archSubButtons.includes('Xuất bản'));
        assert.ok(!archSubButtons.includes('Lưu trữ'));
        assert.ok(!archSubButtons.includes('Thay tệp .vtt'));

        // Submitting Advanced localFirstVideoForm sets videoIsLocalFirst=true & updates duration live
        advForm.dispatch('submit', { preventDefault() {} });
        await harness.flushMicrotasks();
        assert.equal(harness.section.getAttribute('data-video-is-local-first'), 'true');
        assert.equal(durationEl.textContent, '23 phút 45 giây');
        assert.equal(ingestBtn.disabled, false);
    });
});

test('AUD-21: Active polls use status-only endpoint, discard stale poll on overlapping mutation refresh, and show inline manual refresh button on cap', async () => {
    const harness = createFakeDomHarness();
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const makeEl = (id, tag = 'DIV') => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        extraElements.set(id, el);
        return el;
    };

    const simpleBadge = makeEl('simpleProcessingBadge', 'SPAN');
    const simpleManualRefreshBtn = makeEl('simpleManualRefreshBtn', 'BUTTON');
    simpleManualRefreshBtn.style.display = 'none';
    const simplePollingNote = makeEl('simplePollingNote', 'DIV');

    const calls = [];
    let deferredPollResolve = null;
    let pollNumber = 0;

    const fetchImpl = (url) => {
        calls.push(url);
        if (url.endsWith('/hybrid-packaging/status')) {
            pollNumber += 1;
            if (pollNumber === 1) {
                return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobStatus: 'PENDING' })));
            }
            if (pollNumber === 2) {
                // Slow in-flight poll that will be superseded by an overlapping manual refresh
                return new Promise((resolve) => {
                    deferredPollResolve = () => resolve(makeJsonResponse(200, backendStatusPayload({
                        latestJobStatus: 'PENDING',
                        latestJobLastError: 'STALE_POLL_PAYLOAD'
                    })));
                });
            }
            // Authoritative manual refresh returns terminal READY
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                latestJobStatus: 'SUCCEEDED',
                videoOnlyReady: true,
                hybridPlaybackArtifactsReady: true,
                publicPlaybackReady: true,
                publicReadinessReason: 'READY'
            })));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // Initial load fetched status + tracks once
        assert.equal(calls.filter((u) => u.endsWith('/hybrid-packaging/status')).length, 1);
        assert.equal(calls.filter((u) => u.endsWith('/tracks')).length, 1);

        // Trigger active poll #1 -> must fetch ONLY /hybrid-packaging/status (NO /tracks!)
        const pollTimer = harness.activeTimers()[0];
        pollTimer.cleared = true;
        pollTimer.fn();
        await harness.flushMicrotasks();
        assert.equal(calls.filter((u) => u.endsWith('/hybrid-packaging/status')).length, 2);
        assert.equal(calls.filter((u) => u.endsWith('/tracks')).length, 1);

        // While poll is in-flight, user clicks manual refresh -> queued full refresh, stale poll discarded!
        harness.refreshBtn.dispatch('click');
        deferredPollResolve();
        await harness.flushMicrotasks();

        assert.equal(simpleBadge.textContent, 'Sẵn sàng phát sóng');
        assert.equal(calls.filter((u) => u.endsWith('/hybrid-packaging/status')).length, 3);
        assert.equal(calls.filter((u) => u.endsWith('/tracks')).length, 2);
    });

    // Part 2: Poll cap reveals inline #simpleManualRefreshBtn in primary UI
    const capHarness = createFakeDomHarness();
    const capExtra = new Map();
    const capOrigGetById = capHarness.doc.getElementById.bind(capHarness.doc);
    capHarness.doc.getElementById = (id) => capExtra.get(id) || capOrigGetById(id);
    const capMakeEl = (id, tag = 'DIV') => {
        const el = capHarness.doc.createElement(tag);
        el.id = id;
        capExtra.set(id, el);
        return el;
    };
    capMakeEl('simpleProcessingBadge', 'SPAN');
    const capManualBtn = capMakeEl('simpleManualRefreshBtn', 'BUTTON');
    capManualBtn.style.display = 'none';
    const capNote = capMakeEl('simplePollingNote', 'DIV');

    const capCalls = [];
    const capFetch = (url) => {
        capCalls.push(url);
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobStatus: 'LEASED' })));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(capHarness, capFetch, async () => {
        adminHls.initHybridHlsAdmin();
        await capHarness.flushMicrotasks();

        for (let i = 0; i < adminHls.MAX_POLL_ATTEMPTS; i++) {
            const t = capHarness.activeTimers()[0];
            assert.ok(t, `Expected active timer on attempt ${i}`);
            t.cleared = true;
            t.fn();
            await capHarness.flushMicrotasks();
        }
        // Poll cap hit: inline manual refresh button MUST be visible; tracks was only fetched once!
        assert.equal(capHarness.activeTimers().length, 0);
        assert.equal(capManualBtn.style.display, 'inline-block');
        assert.match(capNote.textContent, /Kiểm tra lại trạng thái/);
        assert.equal(capCalls.filter((u) => u.endsWith('/tracks')).length, 1);

        // Clicking inline manual refresh button resets poll loop and refreshes cleanly
        capManualBtn.dispatch('click');
        await capHarness.flushMicrotasks();
        assert.equal(capHarness.activeTimers().length, 1);
        assert.equal(capManualBtn.style.display, 'none');
        capHarness.win.dispatch('pagehide');
    });
});

test('AUD-28: Entry publish button reflects authoritative publicReady (unblocked by optional private dub) and drawers sync aria-expanded + Escape', async () => {
    const harness = createFakeDomHarness();
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const makeEl = (id, tag = 'DIV') => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        extraElements.set(id, el);
        return el;
    };

    harness.section.setAttribute('data-video-is-local-first', 'true');
    harness.section.setAttribute('data-entry-status', 'DRAFT');
    harness.section.setAttribute('data-title-status', 'DRAFT');

    makeEl('simpleProcessingBadge', 'SPAN');
    const publishBtn = makeEl('entryPublishBtn', 'BUTTON');
    publishBtn.setAttribute('data-requires-public-hls-ready', 'true');
    const publishHint = makeEl('entryPublishReadinessHint', 'DIV');
    publishHint.style.display = 'none';

    const openVideoBtn = makeEl('openSimpleVideoPickerBtn', 'BUTTON');
    let focusedBtn = false;
    openVideoBtn.focus = () => { focusedBtn = true; };
    const videoPanel = makeEl('simpleVideoWorkflowPanel', 'DIV');
    videoPanel.style.display = 'none';

    const statusSeq = [
        backendStatusPayload({ latestJobStatus: 'LEASED', publicPlaybackReady: false, publicReadinessReason: 'VIDEO_NOT_READY' }),
        backendStatusPayload({
            latestJobStatus: 'PENDING',
            videoOnlyReady: true,
            publicPlaybackReady: true,
            publicReadinessReason: 'READY',
            hasPendingOrUnreadyOptionalPrivateAudio: true
        })
    ];

    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, statusSeq.shift()));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // While public playback is NOT ready -> Publish button disabled with Vietnamese hint
        assert.equal(publishBtn.disabled, true);
        assert.equal(publishHint.style.display, 'block');
        assert.match(publishHint.textContent, /Chưa thể xuất bản tập phim Local-First/);

        // When public playback IS ready (even while optional PRIVATE dub is still PENDING!) -> Publish button ENABLED!
        const t = harness.activeTimers()[0];
        t.cleared = true;
        t.fn();
        await harness.flushMicrotasks();
        assert.equal(publishBtn.disabled, false);
        assert.equal(publishHint.style.display, 'none');

        // Drawer aria-expanded + Escape focus restoration
        openVideoBtn.dispatch('click');
        assert.equal(videoPanel.style.display, 'block');
        assert.equal(openVideoBtn.getAttribute('aria-expanded'), 'true');

        harness.doc.dispatch('keydown', { key: 'Escape' });
        assert.equal(videoPanel.style.display, 'none');
        assert.equal(openVideoBtn.getAttribute('aria-expanded'), 'false');
        assert.equal(focusedBtn, true);

        harness.win.dispatch('pagehide');
    });
});

test('CP04-C2: subtitle publication statuses use truthful Vietnamese labels and cutover event refreshes Hybrid HLS state', async () => {
    assert.equal(adminHls.formatSubtitlePublicationStatus('DRAFT'), 'Nháp (chỉ Admin xem thử)');
    assert.equal(adminHls.formatSubtitlePublicationStatus('PUBLISHED'), 'Đã xuất bản công khai');
    assert.equal(adminHls.formatSubtitlePublicationStatus('ARCHIVED'), 'Đã lưu trữ (đã ẩn)');

    // Preserved incompatible audio track badge uses consistent "Cần đóng gói lại"
    const badge = adminHls.resolveAudioReadinessBadge(
        { publicationStatus: 'PUBLISHED' },
        { ready: true, compatibleWithReadyVideo: false }
    );
    assert.equal(badge.label, 'Cần đóng gói lại');

    // Cutover committed event triggers active video/tracks refresh without page reload
    const harness = createFakeDomHarness();
    let statusCalls = 0;
    const NEW_VIDEO_ID = '99999999-9999-9999-9999-999999999999';
    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            statusCalls++;
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                videoMediaAssetId: statusCalls === 1 ? VIDEO_ID : NEW_VIDEO_ID,
                latestJobStatus: 'SUCCEEDED',
                videoOnlyReady: true,
                hybridPlaybackArtifactsReady: true
            })));
        }
        return Promise.resolve(makeJsonResponse(200, {
            audioTracks: [],
            subtitles: [{
                id: 'sub-1',
                displayLabel: 'Tiếng Việt',
                languageCode: 'vi',
                displayOrder: 0,
                accessMode: 'PUBLIC',
                publicationStatus: 'DRAFT',
                isDefault: true
            }]
        }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();
        assert.equal(statusCalls, 1);

        harness.doc.dispatch('screen:replacement-cutover-committed', {
            detail: { activeVideoMediaAssetId: NEW_VIDEO_ID }
        });
        await harness.flushMicrotasks();
        assert.equal(statusCalls, 2);
        assert.equal(harness.section.getAttribute('data-current-video-asset-id'), NEW_VIDEO_ID);
    });
});

test('UX-FINAL01: unpublished DRAFT subtitles are never labeled publicly available and contextual subtitle drawer toggles cleanly', async () => {
    assert.equal(
        adminHls.formatSubtitleVisibilityLabel({ accessMode: 'PUBLIC', publicationStatus: 'DRAFT' }),
        'Công khai khi xuất bản'
    );
    assert.equal(
        adminHls.formatSubtitleVisibilityLabel({ accessMode: 'PRIVATE', publicationStatus: 'DRAFT' }),
        'Riêng tư (chưa xuất bản)'
    );
    assert.equal(
        adminHls.formatSubtitleVisibilityLabel({ accessMode: 'PUBLIC', publicationStatus: 'PUBLISHED' }),
        'Công khai'
    );
    assert.equal(
        adminHls.formatSubtitleVisibilityLabel({ accessMode: 'PRIVATE', publicationStatus: 'PUBLISHED' }),
        'Riêng tư (cần đăng nhập)'
    );
    assert.equal(
        adminHls.formatSubtitleVisibilityLabel({ accessMode: 'PUBLIC', publicationStatus: 'ARCHIVED' }),
        'Đã ẩn'
    );

    const harness = createFakeDomHarness();
    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const addEl = (id, tag = 'div', attrs = {}) => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        el.attributes = { ...attrs };
        extraElements.set(id, el);
        return el;
    };

    const openSubBtn = addEl('openSubtitleUploadBtn', 'button', { 'aria-expanded': 'false' });
    const subDrawer = addEl('subtitleUploadDrawer', 'div');
    subDrawer.style.display = 'none';
    const cancelSubBtn = addEl('cancelSubtitleUploadBtn', 'button');

    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload()));
        }
        return Promise.resolve(makeJsonResponse(200, {
            audioTracks: [],
            subtitles: [{
                id: 'sub-draft-1',
                displayLabel: 'Tiếng Việt (Nháp)',
                languageCode: 'vi',
                displayOrder: 0,
                accessMode: 'PUBLIC',
                publicationStatus: 'DRAFT',
                isDefault: false
            }]
        }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // Contextual drawer opens on button click and closes on cancel/Escape
        openSubBtn.dispatch('click');
        assert.equal(subDrawer.style.display, 'block');
        assert.equal(openSubBtn.getAttribute('aria-expanded'), 'true');

        cancelSubBtn.dispatch('click');
        assert.equal(subDrawer.style.display, 'none');
        assert.equal(openSubBtn.getAttribute('aria-expanded'), 'false');

        openSubBtn.dispatch('click');
        assert.equal(subDrawer.style.display, 'block');
        harness.doc.dispatch('keydown', { key: 'Escape' });
        assert.equal(subDrawer.style.display, 'none');

        // Rendered DRAFT subtitle row never labels it bare "PUBLIC" or "Công khai" as if live
        const subtitleRows = harness.doc.getElementById('hybridSubtitlesBody').children;
        assert.equal(subtitleRows.length, 1);
        const visibilityBadge = subtitleRows[0].children[1].children[0];
        assert.equal(visibilityBadge.textContent, 'Công khai khi xuất bản');
    });
});

test('WORKFLOW-ORG01: human duration formatter, consistent audio track-type defaults (preserving user edits), manual audio toggle, and empty table hiding', async () => {
    // 1. Human-readable Vietnamese duration formatter
    assert.equal(adminHls.formatDurationHuman(null), 'Chưa thiết lập');
    assert.equal(adminHls.formatDurationHuman(0), 'Chưa thiết lập');
    assert.equal(adminHls.formatDurationHuman(45), '45 giây');
    assert.equal(adminHls.formatDurationHuman(1200), '20 phút');
    assert.equal(adminHls.formatDurationHuman(1576), '26 phút 16 giây');
    assert.equal(adminHls.formatDurationHuman(3600), '1 giờ');
    assert.equal(adminHls.formatDurationHuman(3725), '1 giờ 2 phút 5 giây');

    // 2. Consistent track-type defaults
    assert.deepEqual(
        adminHls.resolveSuggestedAudioTrackDefaults('ORIGINAL', 'Tập 01 - Âm thanh gốc', 'Tập 01 - Lồng tiếng'),
        { languageCode: 'zh', displayLabelPlaceholder: 'Tập 01 - Âm thanh gốc' }
    );
    assert.deepEqual(
        adminHls.resolveSuggestedAudioTrackDefaults('DUBBED', 'Tập 01 - Âm thanh gốc', 'Tập 01 - Lồng tiếng'),
        { languageCode: 'vi', displayLabelPlaceholder: 'Tập 01 - Lồng tiếng' }
    );
    assert.deepEqual(
        adminHls.resolveSuggestedAudioTrackDefaults('VOICE_OVER', 'Tập 01 - Âm thanh gốc', 'Tập 01 - Lồng tiếng'),
        { languageCode: 'vi', displayLabelPlaceholder: 'Thuyết minh' }
    );

    // 3. DOM integration: track-type change updates placeholder & non-edited language, preserves user-edited language,
    //    hides empty audio/subtitle tables, and contextual openManualAudioBtn opens audioAdvancedOptionsGroup
    const harness = createFakeDomHarness();
    harness.section.setAttribute('data-default-original-audio-name', 'Tập 01 - Âm thanh gốc');
    harness.section.setAttribute('data-default-dubbed-audio-name', 'Tập 01 - Lồng tiếng');

    const extraElements = new Map();
    const origGetById = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
    const addEl = (id, tag = 'div', attrs = {}) => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        el.attributes = { ...attrs };
        extraElements.set(id, el);
        return el;
    };

    const audioTableWrap = addEl('hybridAudioTableWrap', 'div');
    const subTableWrap = addEl('hybridSubtitlesTableWrap', 'div');
    const trackKindSelect = addEl('hybridAudioTrackKind', 'select');
    trackKindSelect.value = 'ORIGINAL';
    const langInput = addEl('hybridAudioLanguageCode', 'input');
    langInput.value = 'zh';
    const labelInput = addEl('hybridAudioDisplayLabel', 'input');
    const openManualBtn = addEl('openManualAudioBtn', 'button', { 'aria-expanded': 'false' });
    const audioAdvGroup = addEl('audioAdvancedOptionsGroup', 'details');
    audioAdvGroup.open = false;

    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload()));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        // Empty lists hide redundant table headers
        assert.equal(audioTableWrap.style.display, 'none');
        assert.equal(subTableWrap.style.display, 'none');

        // Initial ORIGINAL suggestion matches original audio name (never contradictory Lồng tiếng)
        assert.equal(labelInput.placeholder, 'Tập 01 - Âm thanh gốc');
        assert.equal(langInput.value, 'zh');

        // Switching to DUBBED updates placeholder + language automatically when not manually edited
        trackKindSelect.value = 'DUBBED';
        trackKindSelect.dispatch('change');
        assert.equal(labelInput.placeholder, 'Tập 01 - Lồng tiếng');
        assert.equal(langInput.value, 'vi');

        // Manually editing language preserves user input when switching back to ORIGINAL
        langInput.value = 'en';
        langInput.dispatch('input');
        trackKindSelect.value = 'ORIGINAL';
        trackKindSelect.dispatch('change');
        assert.equal(labelInput.placeholder, 'Tập 01 - Âm thanh gốc');
        assert.equal(langInput.value, 'en');

        // Contextual button opens audioAdvancedOptionsGroup inside Audio card
        openManualBtn.dispatch('click');
        assert.equal(audioAdvGroup.open, true);
        assert.equal(openManualBtn.getAttribute('aria-expanded'), 'true');
    });
});

test('OPT05-FIX01: simpleVideoIngestForm sends encodingProfile, 4K-only renditions, and stable idempotencyKey when incremental mode is enabled, preserves legacy when disabled, and routes retry button to initial immutable panel', async () => {
    const progressMod = await import('../../../main/resources/static/js/screen/screen-admin-hls-progress.js');
    const prevProgress = globalThis.ScreenAdminHlsProgress;
    const prevIncInst = globalThis.ScreenAdminIncrementalHlsInstance;
    globalThis.ScreenAdminHlsProgress = progressMod.default || progressMod;

    try {
        // 1. Feature enabled: sends encodingProfile + 4K-only + stable idempotencyKey across network-drop retry
        const harness = createFakeDomHarness();
        harness.section.setAttribute('data-has-video', 'false');
        harness.section.setAttribute('data-current-video-asset-id', '');
        harness.section.setAttribute('data-video-is-local-first', 'false');
        harness.section.setAttribute('data-local-first-enabled', 'true');
        harness.section.setAttribute('data-incremental-renditions-enabled', 'true');
        harness.section.setAttribute('data-local-first-api', '/admin/screen/titles/t1/entries/e1/local-first');

        const extraElements = new Map();
        const origGetById = harness.doc.getElementById.bind(harness.doc);
        harness.doc.getElementById = (id) => extraElements.get(id) || origGetById(id);
        const addEl = (id, tag = 'div') => {
            const el = harness.doc.createElement(tag);
            el.id = id;
            extraElements.set(id, el);
            return el;
        };

        const simpleAlert = addEl('simpleMediaAlert', 'div');
        const videoForm = addEl('simpleVideoIngestForm', 'form');
        const videoSelect = addEl('simpleVideoSelect', 'select');
        const saveVideoBtn = addEl('simpleSaveAndProcessBtn', 'button');
        const profileSelect = addEl('simpleEncodingProfileSelect', 'select');
        profileSelect.value = 'efficient-h264-v1';
        const cb2160 = addEl('simpleTier2160p', 'input');
        cb2160.checked = true;
        const cb1080 = addEl('simpleTier1080p', 'input');
        cb1080.checked = false;
        const cb720 = addEl('simpleTier720p', 'input');
        cb720.checked = false;
        const retryBtn = addEl('simpleRetryPackagingBtn', 'button');

        let focusOrRetryInitialCalls = 0;
        globalThis.ScreenAdminIncrementalHlsInstance = {
            focusOrRetryInitial() {
                focusOrRetryInitialCalls += 1;
            }
        };

        const ingestBodies = [];
        let attempt = 0;
        const fetchImpl = (url, opts = {}) => {
            const method = opts.method || 'GET';
            if (method === 'POST' && url.endsWith('/local-first/ingest-video')) {
                attempt += 1;
                ingestBodies.push(JSON.parse(opts.body));
                if (attempt === 1) {
                    return Promise.reject(new Error('Simulated network reset'));
                }
                return Promise.resolve(makeJsonResponse(200, {
                    videoMediaAssetId: VIDEO_ID,
                    videoDisplayName: 'Tập 01 - Video',
                    embeddedAudioMissing: false,
                    packagingJobIntent: 'INITIAL_OR_FULL',
                    packagingStorageLayoutMode: 'SHARED_IMMUTABLE_RENDITIONS',
                    packagingOutcome: { outcome: 'ENQUEUED', jobId: JOB_ID, jobStatus: 'PENDING' }
                }));
            }
            if (url.endsWith('/hybrid-packaging/status')) {
                return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                    latestJobStatus: attempt >= 2 ? 'PENDING' : 'NONE',
                    videoOnlyReady: false
                })));
            }
            return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
        };

        await withDomEnvironment(harness, fetchImpl, async () => {
            adminHls.initHybridHlsAdmin();
            await harness.flushMicrotasks();

            videoSelect.value = 'KiemLai_Ep01_4K.mp4';
            videoForm.dispatch('submit', { preventDefault() {} });
            await harness.flushMicrotasks();

            // Retry same selection after simulated network reset
            videoForm.dispatch('submit', { preventDefault() {} });
            await harness.flushMicrotasks();

            assert.equal(ingestBodies.length, 2);
            assert.equal(ingestBodies[0].encodingProfile, 'efficient-h264-v1');
            assert.deepEqual(ingestBodies[0].requestedVideoRenditions, ['2160p']);
            assert.match(ingestBodies[0].idempotencyKey, /^init-/);
            assert.equal(ingestBodies[1].idempotencyKey, ingestBodies[0].idempotencyKey,
                'Retry of identical initial immutable intent must reuse the exact same idempotencyKey');
            assert.match(simpleAlert.textContent, /gói HLS bất biến/);

            // Clicking simpleRetryPackagingBtn while incremental mode enabled & no ready video delegates to incremental initial panel
            retryBtn.dispatch('click');
            assert.equal(focusOrRetryInitialCalls, 1);

            harness.win.dispatch('pagehide');
        });

        // 2. Feature disabled: preserves legacy payload without idempotencyKey
        const legacyHarness = createFakeDomHarness();
        legacyHarness.section.setAttribute('data-has-video', 'false');
        legacyHarness.section.setAttribute('data-current-video-asset-id', '');
        legacyHarness.section.setAttribute('data-video-is-local-first', 'false');
        legacyHarness.section.setAttribute('data-local-first-enabled', 'true');
        legacyHarness.section.setAttribute('data-incremental-renditions-enabled', 'false');
        legacyHarness.section.setAttribute('data-local-first-api', '/admin/screen/titles/t1/entries/e1/local-first');

        const legacyEls = new Map();
        const origLegacyGet = legacyHarness.doc.getElementById.bind(legacyHarness.doc);
        legacyHarness.doc.getElementById = (id) => legacyEls.get(id) || origLegacyGet(id);
        const addLegacyEl = (id, tag = 'div') => {
            const el = legacyHarness.doc.createElement(tag);
            el.id = id;
            legacyEls.set(id, el);
            return el;
        };
        const legacyForm = addLegacyEl('simpleVideoIngestForm', 'form');
        const legacySelect = addLegacyEl('simpleVideoSelect', 'select');
        const legacyBodies = [];
        const legacyFetch = (url, opts = {}) => {
            if ((opts.method || 'GET') === 'POST' && url.endsWith('/local-first/ingest-video')) {
                legacyBodies.push(JSON.parse(opts.body));
                return Promise.resolve(makeJsonResponse(200, {
                    videoMediaAssetId: VIDEO_ID,
                    packagingJobIntent: 'LEGACY_HYBRID',
                    packagingStorageLayoutMode: 'LEGACY_EXCLUSIVE_PACKAGE',
                    packagingOutcome: { outcome: 'ENQUEUED', jobId: JOB_ID, jobStatus: 'PENDING' }
                }));
            }
            if (url.endsWith('/hybrid-packaging/status')) {
                return Promise.resolve(makeJsonResponse(200, backendStatusPayload({ latestJobStatus: 'PENDING' })));
            }
            return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
        };

        await withDomEnvironment(legacyHarness, legacyFetch, async () => {
            adminHls.initHybridHlsAdmin();
            await legacyHarness.flushMicrotasks();
            legacySelect.value = 'Legacy_Ep01.mp4';
            legacyForm.dispatch('submit', { preventDefault() {} });
            await legacyHarness.flushMicrotasks();

            assert.equal(legacyBodies.length, 1);
            assert.equal(legacyBodies[0].idempotencyKey, undefined);
            legacyHarness.win.dispatch('pagehide');
        });
    } finally {
        globalThis.ScreenAdminHlsProgress = prevProgress;
        globalThis.ScreenAdminIncrementalHlsInstance = prevIncInst;
    }
});

test('AUDIT-FIX01 (Defects A/B/F + AUD-FIN-07): hides eyebrow/format without playable HLS, hides duplicate request button, and suppresses duplicate poll timer when incremental coordinator is mounted', async () => {
    const harness = createFakeDomHarness();
    const extraEls = new Map();
    const origGet = harness.doc.getElementById.bind(harness.doc);
    harness.doc.getElementById = (id) => extraEls.get(id) || origGet(id);
    const addEl = (id, tag = 'div') => {
        const el = harness.doc.createElement(tag);
        el.id = id;
        extraEls.set(id, el);
        return el;
    };
    harness.section.setAttribute('data-video-is-local-first', 'true');
    const incSection = addEl('incrementalHlsSection', 'section');
    const eyebrow = addEl('activeVideoEyebrow', 'span');
    const formatText = addEl('videoCardFormatText', 'strong');
    formatText.textContent = 'HLS';

    let statusCalls = 0;
    const fetchImpl = (url) => {
        if (url.endsWith('/hybrid-packaging/status')) {
            statusCalls += 1;
            return Promise.resolve(makeJsonResponse(200, backendStatusPayload({
                videoOnlyReady: false,
                readyVideoRenditions: [],
                latestJobRequestedRenditions: ['2160p', '1080p', '720p'],
                latestJobStatus: 'PENDING'
            })));
        }
        return Promise.resolve(makeJsonResponse(200, { audioTracks: [], subtitles: [] }));
    };

    await withDomEnvironment(harness, fetchImpl, async () => {
        adminHls.initHybridHlsAdmin();
        await harness.flushMicrotasks();

        assert.ok(incSection);
        // Defect A: no playable HLS -> eyebrow MUST be hidden
        assert.equal(eyebrow.style.display, 'none');
        // Defect B: MUST NOT fall back to latestJobRequestedRenditions (4K/1080p/720p)
        assert.doesNotMatch(formatText.textContent, /4K|2160|1080|720/);
        // Defect F: duplicate requestHybridPackagingBtn hidden when canonical #incrementalHlsSection exists
        assert.equal(harness.requestBtn.style.display, 'none');
        // AUD-FIN-07: MUST NOT schedule duplicate competing poll timer when #incrementalHlsSection owns polling
        assert.equal(harness.activeTimers().length, 0);
        assert.equal(statusCalls, 1);
        harness.win.dispatch('pagehide');
    });
});
