import test from 'node:test';
import assert from 'node:assert/strict';
import progressUi from '../../../main/resources/static/js/screen/screen-admin-hls-progress.js';

function createFakeEl(tag = 'div') {
    const classes = new Set();
    const attrs = {};
    const listeners = {};
    return {
        tagName: tag.toUpperCase(),
        style: {},
        textContent: '',
        checked: true,
        disabled: false,
        children: [],
        parentElement: null,
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c)
        },
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => attrs[k] ?? null,
        removeAttribute: (k) => { delete attrs[k]; },
        appendChild: function (child) { child.parentElement = this; this.children.push(child); return child; },
        replaceChildren: function () { this.children = []; },
        addEventListener: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); },
        dispatchEvent: (ev) => { (listeners[ev.type] || []).forEach((fn) => fn(ev)); },
        click: function () { (listeners.click || []).forEach((fn) => fn({ type: 'click' })); }
    };
}

test('CP06-E2: computeSupportedTiersFromProbe handles 4K cinematic, 1080p, 720p, below-720p, and HDR sources without upscaling', () => {
    // 4K cinematic 3840x1608 -> all 3 tiers supported
    const k4 = progressUi.computeSupportedTiersFromProbe({
        displayWidth: 3840, displayHeight: 1608, durationSeconds: 1577, hasAudio: true, hdrOr10Bit: false
    });
    assert.deepEqual(k4.supported, ['2160p', '1080p', '720p']);
    assert.deepEqual(k4.defaultSelection, ['2160p', '1080p', '720p']);
    assert.equal(Object.keys(k4.disabledReasons).length, 0);
    assert.equal(k4.warnings.length, 0);
    assert.match(k4.sourceSummary, /3840×1608/);
    assert.match(k4.sourceSummary, /26:17/);

    // 1080p source -> 4K disabled with zero-upscaling explanation
    const fhd = progressUi.computeSupportedTiersFromProbe({
        displayWidth: 1920, displayHeight: 1080, durationSeconds: 600, hasAudio: true
    });
    assert.deepEqual(fhd.supported, ['1080p', '720p']);
    assert.ok(fhd.disabledReasons['2160p'].includes('không nâng cấp'));

    // 720p source -> 4K and 1080p disabled
    const hd = progressUi.computeSupportedTiersFromProbe({
        displayWidth: 1280, displayHeight: 720, durationSeconds: 300, hasAudio: false
    });
    assert.deepEqual(hd.supported, ['720p']);
    assert.ok(hd.disabledReasons['2160p']);
    assert.ok(hd.disabledReasons['1080p']);
    assert.match(hd.sourceSummary, /Không có âm thanh gốc/);

    // Below 720p + HDR -> zero tiers + explicit warnings
    const sdHdr = progressUi.computeSupportedTiersFromProbe({
        displayWidth: 854, displayHeight: 480, durationSeconds: 120, hdrOr10Bit: true
    });
    assert.deepEqual(sdHdr.supported, []);
    assert.equal(sdHdr.warnings.length, 2);
});

test('CP06-E2: bindRenditionSelector enforces empty validation, zero-upscaling disables, reset defaults, and size estimate', () => {
    const cb2160 = createFakeEl('input');
    const cb1080 = createFakeEl('input');
    const cb720 = createFakeEl('input');
    const wrap2160 = createFakeEl('label');
    wrap2160.appendChild(cb2160);
    const reason2160 = createFakeEl('span');
    const sourceSummary = createFakeEl('span');
    const resetBtn = createFakeEl('button');
    const estimateEl = createFakeEl('div');
    const warningEl = createFakeEl('div');
    const errorEl = createFakeEl('div');

    let lastSelected = null;
    const ctrl = progressUi.bindRenditionSelector({
        checkboxes: { '2160p': cb2160, '1080p': cb1080, '720p': cb720 },
        reasonEls: { '2160p': reason2160 },
        sourceSummaryEl: sourceSummary,
        resetBtn: resetBtn,
        estimateEl: estimateEl,
        warningEl: warningEl,
        errorEl: errorEl
    }, {
        onSelectionChange: (sel) => { lastSelected = sel; }
    });

    // Apply 1080p probe -> 2160p disabled & unchecked
    ctrl.applyProbe({ displayWidth: 1920, displayHeight: 1080, durationSeconds: 1200, hasAudio: true });
    assert.equal(cb2160.disabled, true);
    assert.equal(cb2160.checked, false);
    assert.equal(wrap2160.classList.contains('is-disabled'), true);
    assert.deepEqual(ctrl.getSelectedTiers(), ['1080p', '720p']);
    assert.match(estimateEl.textContent, /ước lượng sơ bộ/);
    assert.match(estimateEl.textContent, /ETA sẽ hiển thị sau khi worker bắt đầu/);

    // Uncheck remaining tiers -> empty error blocks submit
    cb1080.checked = false;
    cb1080.dispatchEvent({ type: 'change' });
    cb720.checked = false;
    cb720.dispatchEvent({ type: 'change' });
    assert.equal(ctrl.isValid(), false);
    assert.deepEqual(lastSelected, []);
    assert.equal(errorEl.style.display, 'block');
    assert.match(errorEl.textContent, /ít nhất 1 mức chất lượng/);

    // Reset defaults restores 1080p + 720p (keeping 2160p disabled)
    resetBtn.click();
    assert.equal(ctrl.isValid(), true);
    assert.deepEqual(ctrl.getSelectedTiers(), ['1080p', '720p']);
    assert.equal(errorEl.style.display, 'none');
});

test('CP06-E2 / Corrective01 R2: renderProgressTelemetry separates encodePercent from unknown overallPercent, labels encode-only ETA, handles unobserved batch tiers, and distinguishes heartbeat vs encode stagnation', () => {
    const prevDoc = globalThis.document;
    globalThis.document = { createElement: (tag) => createFakeEl(tag) };
    try {
        const refs = {
            messageEl: createFakeEl('div'),
            trackEl: createFakeEl('div'),
            barEl: createFakeEl('div'),
            metricsEl: createFakeEl('div'),
            tiersEl: createFakeEl('div'),
            staleEl: createFakeEl('div')
        };

        // 1. Indeterminate PROBING_SOURCE (overallPercent === null, encodePercent === null)
        progressUi.renderProgressTelemetry(refs, {
            phase: 'PROBING_SOURCE',
            overallPercent: null,
            encodePercent: null,
            updatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_005_000 });
        assert.equal(refs.barEl.classList.contains('is-determinate'), false);
        assert.equal(refs.trackEl.getAttribute('aria-valuenow'), null);
        assert.match(refs.messageEl.textContent, /Đang kiểm tra tệp nguồn/);
        assert.equal(refs.staleEl.style.display, 'none');

        // 2. ENCODING_VIDEO with overallPercent=null, measured encodePercent=50, warmup ETA=null, observed spool segments
        progressUi.renderProgressTelemetry(refs, {
            phase: 'ENCODING_VIDEO',
            overallPercent: null,
            encodePercent: 50,
            encodedSeconds: 788,
            totalDurationSeconds: 1577,
            encodeSpeed: 1.45,
            encodeFps: 35,
            etaSeconds: null,
            uploadedFiles: 25,
            uploadedBytes: 131072000,
            spoolPendingFiles: 3,
            inFlightUploads: 2,
            tiers: [
                { id: '2160p', completedSegments: 10, uploadedSegments: 8, state: 'ENCODING' },
                { id: '1080p', completedSegments: null, uploadedSegments: 0, state: 'ENCODING' }
            ],
            updatedAtEpochMs: 1_700_000_000_000,
            encodeProgressUpdatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_010_000 });
        assert.equal(refs.barEl.classList.contains('is-determinate'), true);
        assert.equal(refs.barEl.style.width, '50%');
        assert.equal(refs.trackEl.getAttribute('aria-valuenow'), '50');
        assert.equal(refs.trackEl.getAttribute('aria-label'), 'Tiến độ mã hóa video');
        assert.match(refs.messageEl.textContent, /Mã hóa video: 50%/);
        const metricTexts = refs.metricsEl.children.map((c) => c.textContent);
        assert.ok(metricTexts.some((t) => t.includes('13:08 / 26:17 (50%)')));
        assert.ok(metricTexts.some((t) => t.includes('1.45x (35 fps)')));
        assert.ok(metricTexts.some((t) => t.includes('Đang tính ước tính mã hóa video')));
        assert.ok(metricTexts.some((t) => t.includes('25 tệp (125.0 MB)')));
        assert.ok(metricTexts.some((t) => t.includes('Chờ tải (spool): 3 tệp')));
        assert.equal(refs.tiersEl.children.length, 2);
        assert.match(refs.tiersEl.children[0].textContent, /4K: 10 đoạn đã hoàn tất • 8 đã tải/);
        // Unobserved batch tier MUST NOT fabricate segment counts
        assert.equal(refs.tiersEl.children[1].textContent, '1080p: Đang mã hóa');

        // 3. Non-encoding phase (PROCESSING_AUDIO) with overallPercent=null stays indeterminate (no fabricated 95%)
        progressUi.renderProgressTelemetry(refs, {
            phase: 'PROCESSING_AUDIO',
            overallPercent: null,
            encodePercent: 100,
            updatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_010_000 });
        assert.equal(refs.barEl.classList.contains('is-determinate'), false);
        assert.equal(refs.trackEl.getAttribute('aria-valuenow'), null);
        assert.equal(refs.messageEl.textContent, 'Đang xử lý âm thanh...');

        // 4. Fresh heartbeat but stale encode progress (>30s) shows distinct encode stagnation notice and HIDES ETA chip (Defect E)
        progressUi.renderProgressTelemetry(refs, {
            phase: 'ENCODING_VIDEO',
            overallPercent: null,
            encodePercent: 60,
            etaSeconds: 420,
            updatedAtEpochMs: 1_700_000_050_000,
            encodeProgressUpdatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_055_000 });
        assert.equal(refs.staleEl.style.display, 'block');
        assert.match(refs.staleEl.textContent, /Worker vẫn gửi heartbeat bình thường/);
        assert.equal(
            refs.metricsEl.children.some((c) => c.textContent.includes('Ước tính')),
            false,
            'Defect E: ETA chip MUST be hidden whenever encodeStale warning says ETA is hidden'
        );

        // 5. Stale worker heartbeat (> 60s old) shows worker heartbeat notice + video-encode ETA label when present
        progressUi.renderProgressTelemetry(refs, {
            phase: 'ENCODING_VIDEO',
            overallPercent: null,
            encodePercent: 60,
            etaSeconds: 420,
            updatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_090_000 });
        assert.equal(refs.staleEl.style.display, 'block');
        assert.match(refs.staleEl.textContent, /tín hiệu heartbeat mới từ worker/);
        assert.ok(refs.metricsEl.children.some((c) => c.textContent.includes('Ước tính mã hóa video còn lại: ~7 phút')));

        // 6. Terminal COMPLETED with overallPercent=100 renders 100% determinate
        progressUi.renderProgressTelemetry(refs, {
            phase: 'COMPLETED',
            overallPercent: 100,
            encodePercent: 100,
            updatedAtEpochMs: 1_700_000_100_000
        }, { active: false, nowEpochMs: 1_700_000_105_000 });
        assert.equal(refs.barEl.classList.contains('is-determinate'), true);
        assert.equal(refs.barEl.style.width, '100%');
        assert.equal(refs.messageEl.textContent, 'Đã hoàn tất — 100%');
        assert.equal(refs.staleEl.style.display, 'none');
    } finally {
        globalThis.document = prevDoc;
    }
});

test('CP06-E2: safe storage prefix validator accepts canonical V1/V2 prefixes and rejects URLs/credentials/paths', () => {
    assert.equal(progressUi.isSafeStoragePrefix('hls/v/AAAAAAAAAAAAAAAAAAAAAQ/'), true);
    assert.equal(progressUi.isSafeStoragePrefix('hls/a/AAAAAAAAAAAAAAAAAAAAAQ/'), true);
    assert.equal(progressUi.isSafeStoragePrefix('objects/hls/video/11111111-1111-4111-8111-111111111111/v1/22222222-2222-4222-8222-222222222222/'), true);
    assert.equal(progressUi.isSafeStoragePrefix('https://bucket.r2.dev/secret'), false);
    assert.equal(progressUi.isSafeStoragePrefix('E:\\KiemLaiSS1\\movie.mp4'), false);
    assert.equal(progressUi.isSafeStoragePrefix('hls/v/noncanonical-token-00/'), false);
});

test('OPT05B: CANCELLED and FAILED hide progress bar without indeterminate animation; UPLOADING_VIDEO computes measured upload ratio', () => {
    const prevDoc = globalThis.document;
    globalThis.document = { createElement: (tag) => createFakeEl(tag) };
    try {
        const refs = {
            messageEl: createFakeEl('div'),
            trackEl: createFakeEl('div'),
            barEl: createFakeEl('div'),
            metricsEl: createFakeEl('div'),
            tiersEl: createFakeEl('div'),
            staleEl: createFakeEl('div')
        };

        // 1. UPLOADING_VIDEO with measured uploadedBytes + spoolPendingBytes -> determinate upload %
        progressUi.renderProgressTelemetry(refs, {
            phase: 'UPLOADING_VIDEO',
            overallPercent: null,
            encodePercent: 100,
            uploadedFiles: 62,
            uploadedBytes: 620_000_000,
            spoolPendingFiles: 38,
            spoolPendingBytes: 380_000_000,
            updatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_005_000 });
        assert.equal(refs.trackEl.style.display, '');
        assert.equal(refs.barEl.classList.contains('is-stopped'), false);
        assert.equal(refs.barEl.classList.contains('is-determinate'), true);
        assert.equal(refs.barEl.style.width, '62%');
        assert.equal(refs.trackEl.getAttribute('aria-valuenow'), '62');
        assert.match(refs.messageEl.textContent, /Đang tải dữ liệu lên — 62%/);
        const uploadMetrics = refs.metricsEl.children.map((c) => c.textContent);
        assert.ok(uploadMetrics.some((t) => t.includes('62/100 tệp')));

        // 2. CANCELLED MUST hide trackEl, add is-stopped, remove is-determinate, no trailing ellipsis
        progressUi.renderProgressTelemetry(refs, {
            phase: 'CANCELLED',
            overallPercent: null,
            encodePercent: 35,
            updatedAtEpochMs: 1_700_000_010_000
        }, { active: false, nowEpochMs: 1_700_000_015_000 });
        assert.equal(refs.trackEl.style.display, 'none');
        assert.equal(refs.barEl.classList.contains('is-stopped'), true);
        assert.equal(refs.barEl.classList.contains('is-determinate'), false);
        assert.equal(refs.trackEl.getAttribute('aria-valuenow'), null);
        assert.equal(refs.messageEl.textContent, 'Đã hủy');

        // 3. FAILED MUST hide trackEl, add is-stopped, never animate
        progressUi.renderProgressTelemetry(refs, {
            phase: 'FAILED',
            overallPercent: null,
            encodePercent: 40,
            updatedAtEpochMs: 1_700_000_020_000
        }, { active: false, nowEpochMs: 1_700_000_025_000 });
        assert.equal(refs.trackEl.style.display, 'none');
        assert.equal(refs.barEl.classList.contains('is-stopped'), true);
        assert.equal(refs.barEl.classList.contains('is-determinate'), false);
        assert.equal(refs.messageEl.textContent, 'Xử lý thất bại');

        // 4. Exported phase predicates
        assert.equal(progressUi.isTerminalStoppedPhase('CANCELLED'), true);
        assert.equal(progressUi.isTerminalStoppedPhase('FAILED'), true);
        assert.equal(progressUi.isTerminalStoppedPhase('ENCODING_VIDEO'), false);
        assert.equal(progressUi.isTerminalCompletedPhase('COMPLETED'), true);

        // 5. FIX02: Audio-stage retry (reusing verified 4K candidate, encodePercent=null) MUST show
        // truthful Vietnamese phase labels without fabricating 0% encode progress or premature "Sẵn sàng"
        progressUi.renderProgressTelemetry(refs, {
            phase: 'PROCESSING_AUDIO',
            overallPercent: null,
            encodePercent: null,
            updatedAtEpochMs: 1_700_000_030_000
        }, { active: true, nowEpochMs: 1_700_000_032_000 });
        assert.equal(refs.trackEl.style.display, '');
        assert.equal(refs.barEl.classList.contains('is-determinate'), false);
        assert.equal(refs.messageEl.textContent, 'Đang xử lý âm thanh...');
        assert.ok(!refs.messageEl.textContent.includes('0%'));
        assert.ok(!refs.messageEl.textContent.includes('Sẵn sàng'));

        progressUi.renderProgressTelemetry(refs, {
            phase: 'FINALIZING',
            overallPercent: null,
            encodePercent: null,
            updatedAtEpochMs: 1_700_000_035_000
        }, { active: true, nowEpochMs: 1_700_000_036_000 });
        assert.equal(refs.messageEl.textContent, 'Đang kích hoạt...');
        assert.ok(!refs.messageEl.textContent.includes('Sẵn sàng'));
    } finally {
        globalThis.document = prevDoc;
    }
});

test('LIVE-4K-RETRY-FIX01: renders detailStage labels, checkpointRetained chip, and failedPhase on stopped jobs without leaking live ETA', () => {
    const prevDoc = globalThis.document;
    globalThis.document = { createElement: (tag) => createFakeEl(tag) };
    try {
        const refs = {
            messageEl: createFakeEl('div'),
            trackEl: createFakeEl('div'),
            barEl: createFakeEl('div'),
            metricsEl: createFakeEl('div'),
            tiersEl: createFakeEl('div'),
            staleEl: createFakeEl('div')
        };

        // Checking storage preflight
        progressUi.renderProgressTelemetry(refs, {
            phase: 'PROBING_SOURCE',
            detailStage: 'CHECKING_STORAGE',
            checkpointRetained: false,
            updatedAtEpochMs: 1_700_000_000_000
        }, { active: true, nowEpochMs: 1_700_000_001_000 });
        assert.equal(refs.messageEl.textContent, 'Đang kiểm tra kết nối lưu trữ R2');

        // Retrying upload from checkpoint without re-encoding
        progressUi.renderProgressTelemetry(refs, {
            phase: 'UPLOADING_VIDEO',
            detailStage: 'RETRYING_UPLOAD_FROM_CHECKPOINT',
            checkpointRetained: true,
            uploadedFiles: 5,
            uploadedBytes: 50_000_000,
            spoolPendingFiles: 5,
            spoolPendingBytes: 50_000_000,
            updatedAtEpochMs: 1_700_000_010_000
        }, { active: true, nowEpochMs: 1_700_000_011_000 });
        assert.match(refs.messageEl.textContent, /Đang thử tải lại lên R2 \(không cần mã hóa lại\) — 50%/);
        assert.ok(refs.metricsEl.children.some((c) => c.textContent.includes('Đã giữ tạm bản mã hóa cục bộ')));

        // Stopped FAILED job retains checkpoint & failedPhase diagnostic chip without live ETA
        progressUi.renderProgressTelemetry(refs, {
            phase: 'FAILED',
            detailStage: 'UPLOAD_FAILED_CHECKPOINT_RETAINED',
            checkpointRetained: true,
            failedPhase: 'UPLOADING_VIDEO',
            etaSeconds: 999,
            updatedAtEpochMs: 1_700_000_020_000
        }, { active: false, nowEpochMs: 1_700_000_025_000 });
        assert.equal(refs.trackEl.style.display, 'none');
        assert.match(refs.messageEl.textContent, /bản mã hóa đã xác minh được giữ tạm để thử lại/);
        const stoppedChips = refs.metricsEl.children.map((c) => c.textContent);
        assert.ok(stoppedChips.some((t) => t.includes('Giai đoạn dừng: Đang tải dữ liệu lên')));
        assert.ok(stoppedChips.some((t) => t.includes('Đã giữ tạm bản mã hóa cục bộ')));
        assert.ok(!stoppedChips.some((t) => t.includes('ETA')));
    } finally {
        globalThis.document = prevDoc;
    }
});
