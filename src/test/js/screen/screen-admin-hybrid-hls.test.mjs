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
        dispatch(type) {
            const list = docListeners.get(type) || [];
            for (const fn of list) fn({});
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
        for (let i = 0; i < 10; i++) {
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

            // Hiding tab pauses polling immediately
            harness.doc.hidden = true;
            harness.doc.dispatch('visibilitychange');
            assert.equal(harness.activeTimers().length, 0);
            assert.match(harness.pollingHint.textContent, /Tạm dừng/);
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
    assert.match(disabled.message, /Tính năng chưa được bật/);

    const conflict = adminHls.formatPackagingActionError(409, { code: 'PACKAGING_MODE_CONFLICT' });
    assert.equal(conflict.disabled, false);
    assert.equal(conflict.level, 'warning');
    assert.match(conflict.message, /LEGACY\/HYBRID/);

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
    assert.match(lines480[3], /Source below 720p rejected/);
});
