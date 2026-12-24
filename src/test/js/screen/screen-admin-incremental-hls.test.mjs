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
    assert.match(byId.incRollbackDialogSummary.textContent, /không mã hóa lại video/);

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
    assert.match(byId.incHlsAlert.textContent, /tạo gói HLS bất biến/);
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
