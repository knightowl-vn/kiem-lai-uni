import test from 'node:test';
import assert from 'node:assert/strict';
import progressUi from '../../../main/resources/static/js/screen/screen-admin-hls-progress.js';
import incrementalUi from '../../../main/resources/static/js/screen/screen-admin-incremental-hls.js';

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
        checked: false,
        disabled: false,
        hidden: false,
        children: [],
        parentElement: null,
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c)
        },
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        removeAttribute: (k) => { delete attrs[k]; },
        appendChild(child) { child.parentElement = this; this.children.push(child); return child; },
        replaceChildren(...args) { this.children = []; args.forEach((a) => this.appendChild(a)); },
        addEventListener(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); },
        removeEventListener(ev, fn) {
            if (!listeners[ev]) return;
            listeners[ev] = listeners[ev].filter((x) => x !== fn);
        },
        dispatchEvent(ev) {
            const type = typeof ev === 'string' ? ev : ev.type;
            (listeners[type] || []).slice().forEach((fn) => fn(ev));
        },
        click() {
            if (!this.disabled) {
                (listeners.click || []).slice().forEach((fn) => fn({ type: 'click' }));
            }
        },
        focus() { this.focused = true; }
    };
}

function buildIncrementalDom({ featureEnabled = true } = {}) {
    const ids = [
        'hybridTracksSection', 'incrementalHlsSection', 'incHlsAlert', 'incHlsDisabledNotice',
        'incHlsAvailabilityBanner', 'incHlsAvailabilityTitle', 'incHlsAvailabilityMessage',
        'incHlsVerifyRemoteBtn', 'incHlsRefreshBtn', 'incHlsProfileBadge', 'incHlsLayoutBadge',
        'incHlsTiersBody', 'incHlsActiveJobCard', 'incHlsJobTitle', 'incHlsJobStatusBadge',
        'incHlsJobMeta', 'incHlsProgressMessage', 'incHlsProgressTrack', 'incHlsProgressBar',
        'incHlsProgressMetrics', 'incHlsProgressTiers', 'incHlsProgressStaleNote', 'incHlsPollingNote',
        'incHlsCancelJobBtn', 'incHlsAddPanel', 'incHlsAddCheckboxes', 'incHlsAddSummaryList',
        'incHlsAddSubmitBtn', 'incHlsStorageGrid', 'incHlsStorageBasisNote', 'incHlsStorageEmptyNote',
        'incHlsRecoveryPanel', 'incHlsRecoveryProfile', 'incHlsRecoverySubmitBtn',
        'incRecoveryTier2160p', 'incRecoveryTier1080p', 'incRecoveryTier720p',
        'incHlsRecoveryCompatNote', 'incHlsOpenRebuildBtn', 'incHlsRetryJobBtn',
        'incHlsJobErrorText', 'incHlsJobTechDetails', 'incHlsJobTechContent',
        'incHlsSourceFilename', 'incHlsSourceMeta', 'incHlsStoragePrimaryValue', 'incHlsStorageDetails',
        'incHlsRollbackPanel', 'incHlsRollbackList', 'incrementalRollbackDialog',
        'incRollbackDialogSummary', 'incRollbackConfirmBtn', 'incRollbackCancelBtn',
        'incHlsInitialPanel', 'incHlsInitialProfile', 'incInitialTier2160p',
        'incInitialTier1080p', 'incInitialTier720p', 'incHlsInitialCompatNote',
        'incHlsInitialSubmitBtn'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.incrementalRollbackDialog.hidden = true;
    byId.incHlsRecoveryProfile.value = 'efficient-h264-v1';
    byId.incRecoveryTier2160p.checked = true;
    byId.incRecoveryTier1080p.checked = true;
    byId.incRecoveryTier720p.checked = false;
    byId.incHlsInitialProfile.value = 'efficient-h264-v1';
    byId.incInitialTier2160p.checked = true;
    byId.incInitialTier1080p.checked = true;
    byId.incInitialTier720p.checked = false;
    byId.hybridTracksSection.setAttribute('data-incremental-renditions-enabled', featureEnabled ? 'true' : 'false');
    byId.hybridTracksSection.setAttribute('data-incremental-hls-api', '/admin/screen/titles/t1/entries/e1/hls/incremental');
    byId.hybridTracksSection.setAttribute('data-entry-status', 'PUBLISHED');
    byId.hybridTracksSection.setAttribute('data-title-status', 'PUBLISHED');

    const csrfMeta = createEl('meta');
    csrfMeta.setAttribute('content', 'tok-xyz');
    const csrfHdrMeta = createEl('meta');
    csrfHdrMeta.setAttribute('content', 'X-CSRF-TOKEN');
    const docListeners = {};

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (tag) => createEl(tag),
        querySelector: (sel) => {
            if (sel === 'meta[name="_csrf"]') return csrfMeta;
            if (sel === 'meta[name="_csrf_header"]') return csrfHdrMeta;
            return null;
        },
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); },
        removeEventListener: (ev, fn) => {
            if (docListeners[ev]) docListeners[ev] = docListeners[ev].filter((x) => x !== fn);
        },
        dispatchEvent: (ev) => {
            const type = typeof ev === 'string' ? ev : ev.type;
            (docListeners[type] || []).slice().forEach((fn) => fn(ev));
        }
    };
    return { doc, byId };
}

test('OPT05 Case A: recommended 2160p + 1080p initial selection, 4K-only mobile warning, FPS display, and profile-aware estimates', () => {
    const cb2160 = createEl('input');
    const cb1080 = createEl('input');
    const cb720 = createEl('input');
    const profileSel = createEl('select');
    profileSel.value = 'efficient-h264-v1';
    const compatNote = createEl('div');
    const sourceSummary = createEl('span');
    const estimateEl = createEl('div');
    const errorEl = createEl('div');

    const ctrl = progressUi.bindRenditionSelector({
        checkboxes: { '2160p': cb2160, '1080p': cb1080, '720p': cb720 },
        profileSelectEl: profileSel,
        compatNoticeEl: compatNote,
        sourceSummaryEl: sourceSummary,
        estimateEl: estimateEl,
        errorEl: errorEl
    }, { recommend4kPlus1080p: true });

    // Apply 4K 24fps probe -> recommends 2160p + 1080p (does NOT force 720p)
    ctrl.applyProbe({ displayWidth: 3840, displayHeight: 2160, durationSeconds: 1200, frameRate: 23.976, hasEmbeddedAudio: true });
    assert.deepEqual(ctrl.getSelectedTiers(), ['2160p', '1080p']);
    assert.match(sourceSummary.textContent, /23\.98 fps/);
    assert.equal(compatNote.style.display, 'none');

    // Deselect 1080p -> 4K-only allowed + shows explicit mobile compatibility warning
    cb1080.checked = false;
    cb1080.dispatchEvent({ type: 'change' });
    assert.deepEqual(ctrl.getSelectedTiers(), ['2160p']);
    assert.equal(compatNote.style.display, 'block');
    assert.match(compatNote.textContent, /4K \(2160p\)/);
    assert.match(compatNote.textContent, /điện thoại/);

    // Efficient profile produces smaller conservative estimate than compat profile
    const effEst = progressUi.estimateOutputSizeRangeBytes(1200, ['2160p', '1080p'], 'efficient-h264-v1');
    const compatEst = progressUi.estimateOutputSizeRangeBytes(1200, ['2160p', '1080p'], 'compat-h264-v1');
    assert.ok(effEst.highBytes < compatEst.highBytes);
});

test('OPT05 Cases B & C: Incremental add-1080p flow sends fencing + idempotency key, polls with backoff, and cleans timers on terminal SUCCEEDED', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    const fetchCalls = [];
    const scheduledTimers = [];
    let nextTimerId = 1;
    let statusCallCount = 0;

    const status4kVerified = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        sourceVersionId: 'sv-1',
        activeVideoPackageId: 'pkg-4k',
        activeVideoPackageVersion: 2,
        activeStorageLayout: 'SHARED_IMMUTABLE_RENDITIONS',
        encodingProfile: 'efficient-h264-v1',
        activeAudioTrackCount: 2,
        currentAvailableTiers: ['2160p'],
        missingStandardTiers: ['1080p', '720p'],
        tierEligibilities: [
            { qualityTier: '2160p', renditionId: 'r4k', dbStatus: 'VERIFIED_AVAILABLE', reusableCandidate: true, recordedBytes: 1_000_000_000, segmentCount: 250, actualH264Level: '5.1' }
        ],
        activeJob: null,
        estimatedAdditionalBytesByMissingTier: { '1080p': 350_000_000, '720p': 180_000_000 },
        recordedStorageReport: {
            totalUniqueRecordedNonPurgedBytes: 1_000_000_000,
            logicalPackageReferencedBytes: 1_000_000_000,
            deduplicatedSavedBytes: 0,
            rollbackOnlyUniqueRenditionBytes: 0,
            missingUnverifiedRenditionBytes: 0,
            containsUnknownStagingBytes: false
        },
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'VERIFIED_PRESENT',
            decision: 'SAFE_TO_REUSE_FOR_INCREMENTAL',
            safeForZeroCopyReuse: true,
            eligibleForExplicitDeliveryRebuild: false,
            sourceReplacementRequired: false,
            renditionDetails: [{ qualityTier: '2160p', physicalState: 'VERIFIED_PRESENT', missingObjectCount: 0 }]
        },
        rollbackCandidates: []
    };

    const statusActiveJob = {
        ...status4kVerified,
        activeJob: {
            jobId: 'job-add-1080',
            jobIntent: 'INCREMENTAL_ADD_RENDITIONS',
            status: 'LEASED',
            requestedRenditions: ['2160p', '1080p'],
            encodingProfile: 'efficient-h264-v1',
            attemptCount: 1,
            maxAttempts: 3,
            cancellable: true,
            progress: { phase: 'ENCODING_VIDEO', overallPercent: null, encodePercent: 45, updatedAtEpochMs: Date.now() }
        }
    };

    const statusCompleted = {
        ...status4kVerified,
        activeVideoPackageId: 'pkg-4k-1080',
        activeVideoPackageVersion: 3,
        currentAvailableTiers: ['2160p', '1080p'],
        missingStandardTiers: ['720p'],
        activeJob: {
            jobId: 'job-add-1080',
            jobIntent: 'INCREMENTAL_ADD_RENDITIONS',
            status: 'SUCCEEDED',
            requestedRenditions: ['2160p', '1080p'],
            encodingProfile: 'efficient-h264-v1',
            attemptCount: 1,
            maxAttempts: 3,
            cancellable: false,
            progress: { phase: 'COMPLETED', overallPercent: 100, encodePercent: 100, updatedAtEpochMs: Date.now() }
        },
        recordedStorageReport: {
            totalUniqueRecordedNonPurgedBytes: 1_350_000_000,
            logicalPackageReferencedBytes: 2_350_000_000,
            deduplicatedSavedBytes: 1_000_000_000,
            rollbackOnlyUniqueRenditionBytes: 0,
            missingUnverifiedRenditionBytes: 0,
            containsUnknownStagingBytes: false
        }
    };

    const fetchMock = async (url, init = {}) => {
        fetchCalls.push({ url, method: init.method || 'GET', body: init.body ? JSON.parse(init.body) : null, headers: init.headers || {} });
        if (url.includes('/status')) {
            statusCallCount += 1;
            const payload = statusCallCount === 1 ? status4kVerified : (statusCallCount === 2 ? statusActiveJob : statusCompleted);
            return { ok: true, status: 200, text: async () => JSON.stringify(payload) };
        }
        if (url.endsWith('/add-renditions')) {
            return {
                ok: true,
                status: 202,
                text: async () => JSON.stringify({
                    outcome: 'ENQUEUED',
                    jobId: 'job-add-1080',
                    encodeOnlyTiers: ['1080p'],
                    reuseTiers: ['2160p']
                })
            };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        setTimeout: (fn, ms) => {
            const id = nextTimerId++;
            scheduledTimers.push({ id, fn, ms, cleared: false });
            return id;
        },
        clearTimeout: (id) => {
            const found = scheduledTimers.find((t) => t.id === id);
            if (found) found.cleared = true;
        }
    });

    await new Promise((r) => setTimeout(r, 0));

    // Initial GET MUST use verifyRemote=false (zero remote R2 scan on page load)
    assert.equal(fetchCalls[0].url, '/admin/screen/titles/t1/entries/e1/hls/incremental/status?verifyRemote=false');
    assert.equal(byId.incHlsAddPanel.style.display, 'block');
    assert.equal(byId.incHlsAddSubmitBtn.disabled, true);

    // Select 1080p checkbox
    const cb1080 = byId.incHlsAddCheckboxes.children[0].children[0];
    cb1080.checked = true;
    cb1080.dispatchEvent({ type: 'change' });
    assert.equal(byId.incHlsAddSubmitBtn.disabled, false);

    // Submit "Bổ sung chất lượng"
    await ctrl.submitAddRenditions();
    const postCall = fetchCalls.find((c) => c.url.endsWith('/add-renditions'));
    assert.ok(postCall);
    assert.equal(postCall.headers['X-CSRF-TOKEN'], 'tok-xyz');
    assert.equal(postCall.body.expectedActiveVideoPackageId, 'pkg-4k');
    assert.equal(postCall.body.expectedActiveVideoPackageVersion, 2);
    assert.deepEqual(postCall.body.requestedAdditions, ['1080p']);
    assert.ok(postCall.body.idempotencyKey && postCall.body.idempotencyKey.startsWith('add-'));

    // Active job scheduled exactly ONE poll timer (no duplicate timers)
    const activeTimers = scheduledTimers.filter((t) => !t.cleared);
    assert.equal(activeTimers.length, 1);
    assert.equal(byId.incHlsCancelJobBtn.style.display, 'inline-flex');

    // Trigger poll -> transitions to terminal SUCCEEDED -> stops polling & displays deduplicated storage
    activeTimers[0].fn();
    await new Promise((r) => setTimeout(r, 0));
    assert.equal(ctrl.state.pollTimerId, null);
    assert.equal(byId.incHlsCancelJobBtn.style.display, 'none');
    assert.ok(byId.incHlsStorageGrid.children.some((c) => c.children[1].textContent === '1.26 GB'));
    ctrl.destroy();
});

test('OPT05 Case D: Protected rollback opens accessible confirmation dialog, rejects stale 409 honestly, and succeeds only after 200', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    let rollbackAttempts = 0;

    const statusWithRollback = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        activeVideoPackageId: 'pkg-2',
        activeVideoPackageVersion: 4,
        activeStorageLayout: 'SHARED_IMMUTABLE_RENDITIONS',
        encodingProfile: 'efficient-h264-v1',
        currentAvailableTiers: ['2160p', '1080p'],
        missingStandardTiers: ['720p'],
        tierEligibilities: [],
        activeJob: null,
        rollbackCandidates: [
            { packageId: 'pkg-1', renditions: ['2160p'], encodingProfile: 'efficient-h264-v1', segmentDurationSeconds: 6, retainedRenditionRefCount: 1 }
        ],
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'VERIFIED_PRESENT',
            decision: 'SAFE_TO_REUSE_FOR_INCREMENTAL',
            safeForZeroCopyReuse: true
        }
    };

    const fetchMock = async (url) => {
        if (url.includes('/status')) {
            return { ok: true, status: 200, text: async () => JSON.stringify(statusWithRollback) };
        }
        if (url.endsWith('/rollback')) {
            rollbackAttempts += 1;
            if (rollbackAttempts === 1) {
                return { ok: false, status: 409, text: async () => JSON.stringify({ code: 'STALE_PACKAGE_VERSION', message: 'Stale' }) };
            }
            return { ok: true, status: 200, text: async () => JSON.stringify({ restoredActivePackageId: 'pkg-1', restoredAudioBindingCount: 2 }) };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(byId.incHlsRollbackPanel.style.display, 'block');
    const rbBtn = byId.incHlsRollbackList.children[0].children[1];
    rbBtn.click();
    assert.equal(byId.incrementalRollbackDialog.hidden, false);
    assert.match(byId.incRollbackDialogSummary.textContent, /không mã hóa lại video/i);

    // 1. Stale 409 -> honest warning, NOT false success
    await ctrl.executeConfirmedRollback();
    assert.equal(byId.incrementalRollbackDialog.hidden, true);
    assert.match(byId.incHlsAlert.className, /hls-alert-warning/);

    // 2. Escape closes dialog cleanly
    rbBtn.click();
    assert.equal(byId.incrementalRollbackDialog.hidden, false);
    doc.dispatchEvent({ type: 'keydown', key: 'Escape' });
    assert.equal(byId.incrementalRollbackDialog.hidden, true);

    // 3. Confirmed 200 -> success message with rebound audio count
    rbBtn.click();
    await ctrl.executeConfirmedRollback();
    assert.match(byId.incHlsAlert.className, /hls-alert-success/);
    assert.match(byId.incHlsAlert.textContent, /liên kết lại 2 luồng âm thanh/);
    ctrl.destroy();
});

test('OPT05 Case E: Honest Empty-R2 / missing-object, unverified DB-only, unknown storage size, and missing local master states', () => {
    // 1. Historical READY metadata + unverified remote -> NEVER claims verified reuse
    const unverified = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localSourceAvailable: true,
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'NOT_CHECKED',
            decision: 'SAFE_TO_REUSE_FOR_INCREMENTAL',
            safeForZeroCopyReuse: false
        }
    });
    assert.equal(unverified.key, 'UNVERIFIED_METADATA_ONLY');
    assert.match(unverified.title, /chưa xác minh tệp thực tế trên R2/);

    // 2. Confirmed missing objects + local master available -> explicit rebuild eligible (not silent)
    const missingWithLocal = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localSourceAvailable: true,
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'MISSING_IN_REMOTE_STORAGE',
            decision: 'EXPLICIT_DELIVERY_REBUILD_REQUIRED',
            safeForZeroCopyReuse: false,
            eligibleForExplicitDeliveryRebuild: true,
            sourceReplacementRequired: false
        }
    });
    assert.equal(missingWithLocal.key, 'CONFIRMED_MISSING_OBJECTS');
    assert.equal(missingWithLocal.canExplicitRebuild, true);

    // 3. Confirmed missing objects + local master unavailable -> cannot rebuild locally, references OPTIMIZATION06
    const missingNoLocal = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localSourceAvailable: false,
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'MISSING_IN_REMOTE_STORAGE',
            decision: 'EXPLICIT_DELIVERY_REBUILD_REQUIRED',
            safeForZeroCopyReuse: false,
            eligibleForExplicitDeliveryRebuild: true,
            sourceReplacementRequired: false
        }
    });
    assert.equal(missingNoLocal.canExplicitRebuild, false);
    assert.match(missingNoLocal.message, /OPTIMIZATION06/);

    // 4. Unknown storage size -> exact mandated Vietnamese message
    const emptyStorage = incrementalUi.buildStorageMetrics({ recordedStorageReport: null });
    assert.equal(emptyStorage.available, false);
    assert.equal(emptyStorage.emptyMessage, 'Dung lượng thực tế sẽ được cập nhật sau khi xử lý.');
});

test('OPT05-FIX01: Initial immutable panel invokes POST /hls/incremental/initial with encodingProfile, 4K-only warning, and stable idempotencyKey retry', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    const postCalls = [];
    let attempt = 0;

    const statusNoPkg = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        sourceVersionId: 'sv-1',
        activeVideoPackageId: null,
        activeStorageLayout: null,
        encodingProfile: 'compat-h264-v1',
        recommendedEncodingProfile: 'efficient-h264-v1',
        currentAvailableTiers: [],
        missingStandardTiers: ['2160p', '1080p', '720p'],
        tierEligibilities: [],
        activeJob: null,
        rollbackCandidates: [],
        recoveryAssessment: {
            historicalMetadataState: 'NONE',
            physicalAvailabilityState: 'NOT_CHECKED',
            decision: 'NO_DELIVERY_MEDIA_YET',
            safeForZeroCopyReuse: false
        }
    };

    const fetchMock = async (url, init = {}) => {
        if (url.includes('/status')) {
            return { ok: true, status: 200, text: async () => JSON.stringify(statusNoPkg) };
        }
        if (url.endsWith('/initial')) {
            attempt += 1;
            postCalls.push({ url, body: JSON.parse(init.body), headers: init.headers });
            if (attempt === 1) {
                throw new Error('network drop');
            }
            return {
                ok: true,
                status: 202,
                text: async () => JSON.stringify({
                    outcome: 'ENQUEUED',
                    jobId: 'job-init-1',
                    jobIntent: 'INITIAL_OR_FULL',
                    targetRenditions: ['2160p']
                })
            };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(byId.incHlsInitialPanel.style.display, 'block');
    // Uncheck 1080p -> 4K-only warning appears
    byId.incInitialTier1080p.checked = false;
    byId.incInitialTier1080p.dispatchEvent({ type: 'change' });
    assert.equal(byId.incHlsInitialCompatNote.style.display, 'block');
    assert.match(byId.incHlsInitialCompatNote.textContent, /4K \(2160p\)/);

    // 1st click drops network; 2nd click retries with IDENTICAL idempotencyKey
    await ctrl.submitInitialImmutablePublication();
    await ctrl.submitInitialImmutablePublication();
    assert.equal(postCalls.length, 2);
    assert.equal(postCalls[0].url, '/admin/screen/titles/t1/entries/e1/hls/incremental/initial');
    assert.equal(postCalls[0].headers['X-CSRF-TOKEN'], 'tok-xyz');
    assert.deepEqual(postCalls[0].body.selectedRenditions, ['2160p']);
    assert.equal(postCalls[0].body.encodingProfile, 'efficient-h264-v1');
    assert.equal(postCalls[0].body.idempotencyKey, postCalls[1].body.idempotencyKey);
    assert.match(byId.incHlsAlert.textContent, /Đã bắt đầu xử lý \(4K, H\.264 — Tối ưu dung lượng\)/);
    ctrl.destroy();
});

test('OPT05B: Published episode with legacy HLS / missing R2 exposes explicit quality selection and submits 4K-only without inheriting 3 legacy tiers', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    const postCalls = [];
    let recoverAttempt = 0;

    const publishedLegacyMissing = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        localSourceFilename: 'kiem-lai-ep01-4k.mp4',
        localSourceSizeBytes: 2_200_000_000,
        entryDurationSeconds: 1320,
        publicWatchUrl: '/screen/kiem-lai/tap-1',
        sourceVersionId: 'sv-legacy-1',
        activeVideoPackageId: 'pkg-legacy-3tier',
        activeVideoPackageVersion: 1,
        activeStorageLayout: 'LEGACY_PREFIX_PACKAGE',
        encodingProfile: 'compat-h264-v1',
        recommendedEncodingProfile: 'efficient-h264-v1',
        currentAvailableTiers: ['2160p', '1080p', '720p'],
        missingStandardTiers: [],
        tierEligibilities: [],
        activeJob: {
            jobId: 'job-old-cancel',
            jobIntent: 'EXPLICIT_DELIVERY_RECOVERY',
            status: 'CANCELLED',
            requestedRenditions: ['2160p', '1080p', '720p'],
            encodingProfile: 'efficient-h264-v1',
            attemptCount: 1,
            maxAttempts: 3,
            cancellable: false,
            progress: { phase: 'CANCELLED', overallPercent: null, encodePercent: null, updatedAtEpochMs: Date.now() }
        },
        rollbackCandidates: [],
        recoveryAssessment: {
            historicalMetadataState: 'READY_LEGACY_PACKAGE',
            physicalAvailabilityState: 'MISSING_IN_REMOTE_STORAGE',
            decision: 'EXPLICIT_DELIVERY_REBUILD_REQUIRED',
            safeForZeroCopyReuse: false,
            eligibleForExplicitDeliveryRebuild: true,
            sourceReplacementRequired: false
        }
    };

    const fetchMock = async (url, init = {}) => {
        if (url.includes('/status')) {
            return { ok: true, status: 200, text: async () => JSON.stringify(publishedLegacyMissing) };
        }
        if (url.endsWith('/recover-delivery')) {
            recoverAttempt += 1;
            postCalls.push({ url, body: JSON.parse(init.body), headers: init.headers });
            if (recoverAttempt === 1) throw new Error('temporary drop');
            return {
                ok: true,
                status: 202,
                text: async () => JSON.stringify({
                    outcome: 'ENQUEUED',
                    jobId: 'job-recover-4k',
                    jobIntent: 'INITIAL_OR_FULL',
                    targetRenditions: ['2160p']
                })
            };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    // Published episode with legacy HLS shows recovery/rebuild panel with explicit quality controls
    assert.equal(byId.incHlsRecoveryPanel.style.display, 'block');
    assert.equal(byId.incHlsSourceFilename.textContent, 'kiem-lai-ep01-4k.mp4');
    assert.equal(byId.incHlsSourceMeta.textContent, '2.05 GB • Có tệp nguồn cục bộ');
    assert.equal(byId.incHlsRecoveryProfile.value, 'efficient-h264-v1');
    // Competing retry button inside CANCELLED job card is hidden when recovery panel is already open
    assert.equal(byId.incHlsRetryJobBtn.style.display, 'none');
    // Per-row redundant "Thiếu tệp trên R2." subtext is omitted (badge + banner already state it)
    const row4kNote = byId.incHlsTiersBody.children[0].children[1].children[1];
    assert.equal(row4kNote, undefined);

    // Owner explicitly deselects 1080p -> 4K-only (MUST NOT inherit historical [2160p, 1080p, 720p]!)
    byId.incRecoveryTier1080p.checked = false;
    byId.incRecoveryTier1080p.dispatchEvent({ type: 'change' });
    assert.equal(byId.incHlsRecoveryCompatNote.style.display, 'block');
    assert.match(byId.incHlsRecoveryCompatNote.textContent, /4K \(2160p\)/);

    // Retry after transient network drop preserves idempotencyKey and sends ONLY ["2160p"]
    await ctrl.submitExplicitRecovery();
    await ctrl.submitExplicitRecovery();
    assert.equal(postCalls.length, 2);
    assert.equal(postCalls[0].url, '/admin/screen/titles/t1/entries/e1/hls/incremental/recover-delivery');
    assert.equal(postCalls[0].body.expectedSourceVersionId, 'sv-legacy-1');
    assert.deepEqual(postCalls[0].body.targetRenditions, ['2160p']);
    assert.equal(postCalls[0].body.encodingProfile, 'efficient-h264-v1');
    assert.equal(postCalls[0].body.idempotencyKey, postCalls[1].body.idempotencyKey);
    ctrl.destroy();
});

test('OPT05B: Terminal CANCELLED and FAILED jobs never show active progress bar, display error + Retry; post-publication row actions work', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    let statusMode = 'CANCELLED';
    const postCalls = [];

    const baseStatus = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        localSourceFilename: 'kiem-lai-ep01-4k.mp4',
        publicWatchUrl: '/screen/kiem-lai/tap-1',
        sourceVersionId: 'sv-1',
        activeVideoPackageId: 'pkg-4k',
        activeVideoPackageVersion: 2,
        activeStorageLayout: 'SHARED_IMMUTABLE_RENDITIONS',
        encodingProfile: 'efficient-h264-v1',
        currentAvailableTiers: ['2160p'],
        missingStandardTiers: ['1080p', '720p'],
        tierEligibilities: [
            { qualityTier: '2160p', renditionId: 'r4k', dbStatus: 'VERIFIED_AVAILABLE', reusableCandidate: true, recordedBytes: 717_225_984, segmentCount: 220 }
        ],
        recordedStorageReport: {
            verifiedUniqueRenditionBytes: 717_225_984,
            totalUniqueRecordedNonPurgedBytes: 717_225_984,
            logicalPackageReferencedBytes: 717_225_984,
            deduplicatedSavedBytes: 0,
            rollbackOnlyUniqueRenditionBytes: 0,
            missingUnverifiedRenditionBytes: 0,
            containsUnknownStagingBytes: false
        },
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'VERIFIED_PRESENT',
            decision: 'SAFE_TO_REUSE_FOR_INCREMENTAL',
            safeForZeroCopyReuse: true,
            renditionDetails: [{ qualityTier: '2160p', physicalState: 'VERIFIED_PRESENT', missingObjectCount: 0 }]
        },
        rollbackCandidates: []
    };

    const fetchMock = async (url, init = {}) => {
        if (url.includes('/status')) {
            const job = statusMode === 'CANCELLED'
                ? { jobId: 'job-c1', jobIntent: 'INCREMENTAL_ADD_RENDITIONS', status: 'CANCELLED', requestedRenditions: ['2160p', '1080p'], encodingProfile: 'efficient-h264-v1', attemptCount: 1, maxAttempts: 3, cancellable: false, lastError: 'Cancelled by owner', progress: { phase: 'CANCELLED', overallPercent: null, encodePercent: 20, updatedAtEpochMs: Date.now() } }
                : statusMode === 'FAILED'
                    ? { jobId: 'job-f1', jobIntent: 'INITIAL_OR_FULL', status: 'FAILED', requestedRenditions: ['2160p'], encodingProfile: 'efficient-h264-v1', attemptCount: 3, maxAttempts: 3, cancellable: false, lastError: 'FFmpeg failed at C:\\secret\\x.mp4', progress: { phase: 'FAILED', overallPercent: null, encodePercent: 40, updatedAtEpochMs: Date.now() } }
                    : null;
            return { ok: true, status: 200, text: async () => JSON.stringify({ ...baseStatus, activeJob: job }) };
        }
        if (url.endsWith('/add-renditions')) {
            postCalls.push(JSON.parse(init.body));
            return { ok: true, status: 202, text: async () => JSON.stringify({ outcome: 'ENQUEUED', jobId: 'job-add-1080', encodeOnlyTiers: ['1080p'], reuseTiers: ['2160p'] }) };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    // 1. CANCELLED -> track hidden, bar marked stopped, retry button visible, compact primary storage shown
    assert.equal(byId.incHlsProgressTrack.style.display, 'none');
    assert.equal(byId.incHlsProgressBar.classList.contains('is-stopped'), true);
    assert.equal(byId.incHlsRetryJobBtn.style.display, 'inline-flex');
    assert.match(byId.incHlsStoragePrimaryValue.textContent, /684\.0 MB/);

    // 2. FAILED -> track hidden, error note sanitized (no host C:\ path), retry visible
    statusMode = 'FAILED';
    await ctrl.loadStatus(false);
    assert.equal(byId.incHlsProgressTrack.style.display, 'none');
    assert.equal(byId.incHlsProgressBar.classList.contains('is-stopped'), true);
    assert.equal(byId.incHlsJobErrorText.style.display, 'block');
    assert.doesNotMatch(byId.incHlsJobErrorText.textContent, /C:\\secret/);
    assert.equal(byId.incHlsRetryJobBtn.style.display, 'inline-flex');

    // 3. Ready state -> 4K row shows "Giữ nguyên" (no duplicate per-row "Phát thử" button), 1080p row has direct "Bổ sung" button
    statusMode = 'IDLE';
    await ctrl.loadStatus(false);
    const row4k = byId.incHlsTiersBody.children[0];
    const row1080 = byId.incHlsTiersBody.children[1];
    assert.equal(row4k.children[3].children[0].textContent, 'Giữ nguyên');
    const add1080Btn = row1080.children[3].children[0];
    assert.equal(add1080Btn.textContent, 'Bổ sung');
    add1080Btn.click();
    assert.deepEqual(ctrl.state.selectedAdditions, ['1080p']);
    assert.equal(byId.incHlsAddSubmitBtn.disabled, false);
    await ctrl.submitAddRenditions();
    assert.equal(postCalls.length, 1);
    assert.deepEqual(postCalls[0].requestedAdditions, ['1080p']);
    ctrl.destroy();
});

test('OPT05-FIX01: Rollback modal traps Tab/Shift+Tab focus, closes on backdrop click, and returns focus to trigger button', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    doc.activeElement = null;
    byId.incRollbackCancelBtn.focus = function () { doc.activeElement = this; this.focused = true; };
    byId.incRollbackConfirmBtn.focus = function () { doc.activeElement = this; this.focused = true; };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            text: async () => JSON.stringify({
                hasVideo: true, incrementalFeatureEnabled: true, activeVideoPackageId: 'pkg-2',
                currentAvailableTiers: ['2160p', '1080p'], missingStandardTiers: ['720p'],
                rollbackCandidates: [{ packageId: 'pkg-1', renditions: ['2160p'], encodingProfile: 'efficient-h264-v1', retainedRenditionRefCount: 1 }]
            })
        }),
        HlsProgressUi: progressUi
    });
    await new Promise((r) => setTimeout(r, 0));

    const trigger = byId.incHlsRollbackList.children[0].children[1];
    trigger.focus = function () { doc.activeElement = this; this.focused = true; };
    trigger.click();

    assert.equal(byId.incrementalRollbackDialog.hidden, false);
    assert.equal(doc.activeElement, byId.incRollbackConfirmBtn);

    // Tab from last button wraps to Cancel button
    let prevented = false;
    doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault: () => { prevented = true; } });
    assert.equal(prevented, true);
    assert.equal(doc.activeElement, byId.incRollbackCancelBtn);

    // Shift+Tab from first button wraps to Confirm button
    prevented = false;
    doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: true, preventDefault: () => { prevented = true; } });
    assert.equal(prevented, true);
    assert.equal(doc.activeElement, byId.incRollbackConfirmBtn);

    // Clicking backdrop closes modal & returns focus to trigger button
    byId.incrementalRollbackDialog.dispatchEvent({ type: 'click', target: byId.incrementalRollbackDialog });
    assert.equal(byId.incrementalRollbackDialog.hidden, true);
    assert.equal(doc.activeElement, trigger);
    ctrl.destroy();
});

test('AUDIT-FIX01 (Defects A/B/D/G + AUD-FIN-07): truthful active delivery, active vs historical storage, local path preservation, and out-of-order poll guard', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    byId.activeVideoEyebrow = createEl('span', 'activeVideoEyebrow');
    byId.videoCardFormatText = createEl('strong', 'videoCardFormatText');
    byId.simpleLocalSourcePathText = createEl('strong', 'simpleLocalSourcePathText');
    byId.incHlsSourceFilename.setAttribute('data-local-relative-path', 'ss1/tap-01.mp4');
    byId.incHlsSourceFilename.textContent = 'ss1/tap-01.mp4';

    // Defect D: when physical availability is MISSING_IN_REMOTE_STORAGE, active storage MUST be 0 B
    // and historical 2.55 GB MUST NOT appear as primary usable storage
    const missingStatus = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        localSourceFilename: 'tap-01.mp4',
        localSourceSizeBytes: 5_000_000_000,
        activeVideoPackageId: 'pkg-missing',
        currentAvailableTiers: ['2160p', '1080p', '720p'],
        missingStandardTiers: [],
        tierEligibilities: [
            { qualityTier: '2160p', dbStatus: 'MISSING_UNVERIFIED', reusableCandidate: false, recordedBytes: 1_500_000_000 },
            { qualityTier: '1080p', dbStatus: 'MISSING_UNVERIFIED', reusableCandidate: false, recordedBytes: 700_000_000 },
            { qualityTier: '720p', dbStatus: 'MISSING_UNVERIFIED', reusableCandidate: false, recordedBytes: 350_000_000 }
        ],
        activeJob: null,
        recordedStorageReport: {
            totalUniqueRecordedNonPurgedBytes: 2_550_000_000,
            verifiedUniqueRenditionBytes: 0,
            logicalPackageReferencedBytes: 2_550_000_000,
            deduplicatedSavedBytes: 0,
            rollbackOnlyUniqueRenditionBytes: 0,
            missingUnverifiedRenditionBytes: 2_550_000_000,
            containsUnknownStagingBytes: false
        },
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'MISSING_IN_REMOTE_STORAGE',
            decision: 'RECOVERY_REQUIRED_MISSING_OBJECTS',
            safeForZeroCopyReuse: false,
            eligibleForExplicitDeliveryRebuild: true,
            renditionDetails: [
                { qualityTier: '2160p', physicalState: 'MISSING_IN_REMOTE_STORAGE', missingObjectCount: 10 },
                { qualityTier: '1080p', physicalState: 'MISSING_IN_REMOTE_STORAGE', missingObjectCount: 10 },
                { qualityTier: '720p', physicalState: 'MISSING_IN_REMOTE_STORAGE', missingObjectCount: 10 }
            ]
        }
    };

    const storageMetrics = incrementalUi.buildStorageMetrics(missingStatus);
    assert.equal(storageMetrics.primaryBytes, 0);
    assert.doesNotMatch(storageMetrics.primaryText, /GB/);

    // Out-of-order stale response must NOT overwrite newer applied status
    let resolveFirst = null;
    let resolveSecond = null;
    let callIdx = 0;
    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, {
        fetch: () => {
            callIdx += 1;
            if (callIdx === 1) {
                return new Promise((r) => { resolveFirst = r; });
            }
            return new Promise((r) => { resolveSecond = r; });
        },
        HlsProgressUi: progressUi
    });
    const secondPromise = ctrl.loadStatus({ verifyRemote: false, isPoll: false });
    // Newer response arrives FIRST (with active missingStatus)
    resolveSecond({ ok: true, status: 200, text: async () => JSON.stringify(missingStatus) });
    await secondPromise;
    // Older response arrives LATE (pretending older active package exists)
    resolveFirst({
        ok: true,
        status: 200,
        text: async () => JSON.stringify({ ...missingStatus, activeVideoPackageId: 'pkg-stale-old' })
    });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(
        ctrl.state.status.activeVideoPackageId,
        'pkg-missing',
        'AUD-FIN-07: stale out-of-order response MUST NOT overwrite newer status'
    );
    // Defect A & B: all renditions missing -> eyebrow hidden & format must NOT say HLS (4K/1080p/720p)
    assert.equal(byId.activeVideoEyebrow.style.display, 'none');
    assert.doesNotMatch(byId.videoCardFormatText.textContent, /4K/);
    // Defect G: relative path preserved
    assert.equal(byId.incHlsSourceFilename.textContent, 'ss1/tap-01.mp4');
    ctrl.destroy();
});

test('LIVE-4K-RETRY-FIX01: hidden tab shows clear Vietnamese background-processing copy and resumes polling on visibilitychange', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    let fetchCount = 0;
    const activePayload = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        currentAvailableTiers: [],
        missingStandardTiers: ['2160p', '1080p', '720p'],
        tierEligibilities: [],
        activeJob: {
            jobId: 'job-bg-1',
            jobIntent: 'INITIAL_OR_FULL',
            status: 'LEASED',
            requestedRenditions: ['2160p'],
            encodingProfile: 'efficient-h264-v1',
            attemptCount: 1,
            maxAttempts: 3,
            cancellable: true,
            progress: { phase: 'ENCODING_VIDEO', overallPercent: null, encodePercent: 25, updatedAtEpochMs: Date.now() }
        },
        recoveryAssessment: {
            historicalMetadataState: 'NONE',
            physicalAvailabilityState: 'NONE',
            decision: 'NO_PACKAGE',
            safeForZeroCopyReuse: false,
            renditionDetails: []
        },
        rollbackCandidates: []
    };
    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, {
        fetch: async () => {
            fetchCount += 1;
            return { ok: true, status: 200, text: async () => JSON.stringify(activePayload) };
        },
        HlsProgressUi: progressUi
    });
    await ctrl.loadStatus({ verifyRemote: false });
    const countBeforeHide = fetchCount;

    doc.hidden = true;
    doc.dispatchEvent({ type: 'visibilitychange' });
    assert.match(byId.incHlsPollingNote.textContent, /Tab đang ẩn/);
    assert.match(byId.incHlsPollingNote.textContent, /vẫn tiếp tục xử lý nền/);

    doc.hidden = false;
    doc.dispatchEvent({ type: 'visibilitychange' });
    await new Promise((r) => setTimeout(r, 0));
    assert.ok(fetchCount > countBeforeHide, 'Polling MUST resume immediately when tab becomes visible again');
    ctrl.destroy();
});

test('FIX02 (F-03 & F-13): FAILED preserves checkpointRetained message, CANCELLED clears it, transient poll error reschedules polling, cancel warns about checkpoint deletion', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    let statusMode = 'FAILED_RETAINED';
    let pollErrOnce = true;
    let cancelConfirmMsg = null;
    let cancelPostCalls = 0;

    const baseStatus = {
        hasVideo: true,
        incrementalFeatureEnabled: true,
        localFirstEnabled: true,
        localSourceAvailable: true,
        currentAvailableTiers: [],
        missingStandardTiers: ['2160p', '1080p', '720p'],
        tierEligibilities: [],
        rollbackCandidates: [],
        recoveryAssessment: {
            historicalMetadataState: 'NONE',
            physicalAvailabilityState: 'NOT_CHECKED',
            decision: 'NO_DELIVERY_MEDIA_YET',
            safeForZeroCopyReuse: false
        }
    };

    const fetchMock = async (url) => {
        if (url.includes('/cancel')) {
            cancelPostCalls += 1;
            return { ok: true, status: 200, text: async () => JSON.stringify({ cancelled: true }) };
        }
        if (url.includes('/status')) {
            if (statusMode === 'TRANSIENT_POLL_ERR' && pollErrOnce) {
                pollErrOnce = false;
                throw new Error('brief wifi drop');
            }
            const activeJob = statusMode === 'FAILED_RETAINED'
                ? {
                    jobId: 'job-f03-1', jobIntent: 'INITIAL_OR_FULL', status: 'FAILED',
                    requestedRenditions: ['2160p'], encodingProfile: 'efficient-h264-v1',
                    attemptCount: 1, maxAttempts: 3, cancellable: false, lastError: 'R2 403 AccessDenied',
                    progress: {
                        phase: 'FAILED', overallPercent: null, encodePercent: 100,
                        detailStage: 'UPLOAD_FAILED_CHECKPOINT_RETAINED', checkpointRetained: true,
                        failedPhase: 'UPLOADING_VIDEO', updatedAtEpochMs: Date.now()
                    }
                }
                : statusMode === 'CANCELLED_STALE_CP'
                    ? {
                        jobId: 'job-f03-2', jobIntent: 'INITIAL_OR_FULL', status: 'CANCELLED',
                        requestedRenditions: ['2160p'], encodingProfile: 'efficient-h264-v1',
                        attemptCount: 1, maxAttempts: 3, cancellable: false,
                        progress: {
                            phase: 'CANCELLED', overallPercent: null, encodePercent: null,
                            detailStage: 'UPLOAD_FAILED_CHECKPOINT_RETAINED', checkpointRetained: true,
                            updatedAtEpochMs: Date.now()
                        }
                    }
                    : {
                        jobId: 'job-active-1', jobIntent: 'INITIAL_OR_FULL', status: 'LEASED',
                        requestedRenditions: ['2160p'], encodingProfile: 'efficient-h264-v1',
                        attemptCount: 1, maxAttempts: 3, cancellable: true,
                        progress: {
                            phase: 'UPLOADING_VIDEO', overallPercent: null, encodePercent: 100,
                            checkpointRetained: true, updatedAtEpochMs: Date.now()
                        }
                    };
            return { ok: true, status: 200, text: async () => JSON.stringify({ ...baseStatus, activeJob }) };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const origConfirm = globalThis.confirm;
    let allowConfirm = false;
    globalThis.confirm = (msg) => {
        cancelConfirmMsg = msg;
        return allowConfirm;
    };
    let ctrl = null;
    try {
        ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
        await new Promise((r) => setTimeout(r, 0));

        // F-03: FAILED with checkpointRetained=true MUST display retained checkpoint message (not stripped!)
        assert.match(byId.incHlsProgressMessage.textContent, /giữ tạm|bản mã hóa/i);

        // F-03: CANCELLED MUST NOT display retained checkpoint message
        statusMode = 'CANCELLED_STALE_CP';
        await ctrl.loadStatus({ verifyRemote: false });
        assert.doesNotMatch(byId.incHlsProgressMessage.textContent, /giữ tạm để thử lại/i);

        // F-13: Single transient poll error MUST keep polling scheduled (pollTimer != null)
        statusMode = 'TRANSIENT_POLL_ERR';
        await ctrl.loadStatus({ verifyRemote: false, isPoll: true });
        assert.equal(ctrl.state.consecutivePollErrors, 1);
        assert.ok(ctrl.state.pollTimer !== null, 'F-13: Single transient poll error must reschedule polling instead of stopping it');

        // F-13: Cancel warns explicitly about checkpoint deletion and respects cancel confirmation
        statusMode = 'ACTIVE';
        await ctrl.loadStatus({ verifyRemote: false });
        allowConfirm = false;
        await ctrl.cancelActiveJob();
        assert.equal(cancelPostCalls, 0, 'Declining confirmation must NOT cancel job');
        assert.match(cancelConfirmMsg || '', /checkpoint|bản mã hóa/i);

        allowConfirm = true;
        await ctrl.cancelActiveJob();
        assert.equal(cancelPostCalls, 1, 'Confirming warning must send cancel request');
    } finally {
        if (ctrl) ctrl.destroy();
        if (origConfirm === undefined) {
            delete globalThis.confirm;
        } else {
            globalThis.confirm = origConfirm;
        }
    }
});

test('NEXT01-04 Phase B/C: HLS-first refinements — terminal history collapse, no hidden-tab notice on terminal jobs, storage auth vs timeout distinction, offline source notice, and 4K preservation copy', async () => {
    const { doc, byId } = buildIncrementalDom({ featureEnabled: true });
    byId.incHlsJobHistorySummary = createEl('details', 'incHlsJobHistorySummary');
    byId.incHlsJobHistorySummaryText = createEl('summary', 'incHlsJobHistorySummaryText');
    byId.incHlsJobHistoryDetails = createEl('div', 'incHlsJobHistoryDetails');
    byId.incHlsAddPreserveNotice = createEl('div', 'incHlsAddPreserveNotice');
    byId.incHlsAddSourceUnavailableNote = createEl('div', 'incHlsAddSourceUnavailableNote');
    byId.incHlsSourceOfflineNote = createEl('div', 'incHlsSourceOfflineNote');

    // 1. Storage verification distinguishes NOT_CHECKED vs connectivity timeout vs 401/403 auth failure
    const notCheckedBanner = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        currentAvailableTiers: ['2160p'],
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'NOT_CHECKED',
            decision: 'REMOTE_CHECK_UNAVAILABLE',
            reasonCode: 'REMOTE_VERIFICATION_REQUIRED_FOR_REUSE'
        }
    });
    assert.equal(notCheckedBanner.key, 'UNVERIFIED_METADATA_ONLY');
    assert.doesNotMatch(notCheckedBanner.title, /Không kết nối được R2/);

    const authFailBanner = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        currentAvailableTiers: ['2160p'],
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'STORAGE_UNAVAILABLE',
            decision: 'REMOTE_CHECK_UNAVAILABLE',
            reasonCode: 'REMOTE_STORAGE_AUTHORIZATION_FAILED'
        }
    });
    assert.equal(authFailBanner.key, 'REMOTE_AUTH_FAILED');
    assert.match(authFailBanner.title, /401\/403/);

    const timeoutBanner = incrementalUi.resolveAvailabilityBanner({
        hasVideo: true,
        currentAvailableTiers: ['2160p'],
        recoveryAssessment: {
            historicalMetadataState: 'READY_SHARED_IMMUTABLE',
            physicalAvailabilityState: 'STORAGE_UNAVAILABLE',
            decision: 'REMOTE_CHECK_UNAVAILABLE',
            reasonCode: 'REMOTE_VERIFICATION_UNAVAILABLE'
        }
    });
    assert.equal(timeoutBanner.key, 'REMOTE_CHECK_UNAVAILABLE');
    assert.match(timeoutBanner.message, /không kết luận thiếu tệp/i);

    // 2. Completed SUCCEEDED job collapses into incHlsJobHistorySummary & hiding tab does NOT write hidden-tab copy
    let mode = 'SUCCEEDED_HEALTHY_4K';
    const postCalls = [];
    const fetchMock = async (url, init = {}) => {
        if (url.includes('/status')) {
            const base = {
                hasVideo: true,
                incrementalFeatureEnabled: true,
                localFirstEnabled: true,
                localSourceAvailable: mode !== 'OFFLINE_SOURCE',
                sourceVersionId: 'sv-1',
                activeVideoPackageId: 'pkg-4k',
                activeVideoPackageVersion: 1,
                activeStorageLayout: 'SHARED_IMMUTABLE_RENDITIONS',
                encodingProfile: 'efficient-h264-v1',
                currentAvailableTiers: ['2160p'],
                missingStandardTiers: ['1080p', '720p'],
                tierEligibilities: [
                    { qualityTier: '2160p', renditionId: 'r4k', dbStatus: 'VERIFIED_AVAILABLE', reusableCandidate: true, recordedBytes: 1_240_000_000, segmentCount: 263 }
                ],
                recoveryAssessment: {
                    historicalMetadataState: 'READY_SHARED_IMMUTABLE',
                    physicalAvailabilityState: 'VERIFIED_PRESENT',
                    decision: 'SAFE_TO_REUSE_FOR_INCREMENTAL',
                    safeForZeroCopyReuse: true,
                    renditionDetails: [{ qualityTier: '2160p', physicalState: 'VERIFIED_PRESENT', missingObjectCount: 0 }]
                },
                rollbackCandidates: []
            };
            if (mode === 'SUCCEEDED_HEALTHY_4K') {
                base.activeJob = {
                    jobId: 'job-ok-1',
                    jobIntent: 'INITIAL_OR_FULL',
                    status: 'SUCCEEDED',
                    requestedRenditions: ['2160p'],
                    encodingProfile: 'efficient-h264-v1',
                    attemptCount: 1,
                    maxAttempts: 3,
                    cancellable: false,
                    updatedAt: '2026-12-27T10:00:00Z'
                };
            } else if (mode === 'FAILED_RETAINED_ADD') {
                base.activeJob = {
                    jobId: 'job-f-add',
                    jobIntent: 'INCREMENTAL_ADD_RENDITIONS',
                    status: 'FAILED',
                    requestedRenditions: ['2160p', '1080p'],
                    encodingProfile: 'efficient-h264-v1',
                    attemptCount: 1,
                    maxAttempts: 3,
                    cancellable: false,
                    lastError: 'R2 403',
                    progress: { phase: 'FAILED', checkpointRetained: true, detailStage: 'UPLOAD_FAILED_CHECKPOINT_RETAINED' }
                };
            }
            return { ok: true, status: 200, text: async () => JSON.stringify(base) };
        }
        if (url.endsWith('/add-renditions')) {
            postCalls.push(JSON.parse(init.body));
            return { ok: true, status: 202, text: async () => JSON.stringify({ outcome: 'ENQUEUED', jobId: 'job-retry-add', encodeOnlyTiers: ['1080p'], reuseTiers: ['2160p'] }) };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = incrementalUi.initIncrementalHlsAdmin(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(byId.incHlsActiveJobCard.style.display, 'none');
    assert.equal(byId.incHlsJobHistorySummary.style.display, 'block');
    assert.match(byId.incHlsJobHistorySummaryText.textContent, /Hoàn thành/);

    // Hiding tab on terminal SUCCEEDED job MUST NOT stamp hidden-tab message
    doc.hidden = true;
    doc.dispatchEvent({ type: 'visibilitychange' });
    assert.equal(byId.incHlsPollingNote.textContent, '');
    doc.hidden = false;

    // Selecting both 1080p and 720p shows clear 4K preservation confirmation notice
    const cb1080 = byId.incHlsAddCheckboxes.children[0].children[0];
    const cb720 = byId.incHlsAddCheckboxes.children[1].children[0];
    cb1080.checked = true;
    cb1080.dispatchEvent({ type: 'change' });
    cb720.checked = true;
    cb720.dispatchEvent({ type: 'change' });
    assert.equal(byId.incHlsAddPreserveNotice.style.display, 'block');
    assert.equal(
        byId.incHlsAddPreserveNotice.textContent,
        'Bổ sung chất lượng đã chọn. Video 4K hiện tại vẫn được giữ nguyên, không cần mã hóa lại.'
    );

    // Offline local source while 4K HLS is healthy disables add submit & explains truthfully
    mode = 'OFFLINE_SOURCE';
    await ctrl.loadStatus({ verifyRemote: false });
    assert.equal(byId.incHlsAddSourceUnavailableNote.style.display, 'block');
    assert.equal(byId.incHlsSourceOfflineNote.style.display, 'block');
    assert.equal(byId.incHlsAddSubmitBtn.disabled, true);

    // FAILED incremental job with retained checkpoint shows "Thử tải lên lại (không mã hóa lại)" and submits /add-renditions directly
    mode = 'FAILED_RETAINED_ADD';
    await ctrl.loadStatus({ verifyRemote: false });
    assert.equal(byId.incHlsActiveJobCard.style.display, 'block');
    assert.equal(byId.incHlsRetryJobBtn.textContent, 'Thử tải lên lại (không mã hóa lại)');
    await ctrl.retryStoppedJob();
    assert.equal(postCalls.length, 1);
    assert.deepEqual(postCalls[0].requestedAdditions, ['1080p']);

    ctrl.destroy();
});
