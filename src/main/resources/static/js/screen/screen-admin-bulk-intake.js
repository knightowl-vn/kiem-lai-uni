/**
 * Admin Screen Bulk Episode Intake & Source Mapping UI Controller (PROTOTYPE03-BULK-FINAL + Stage E).
 *
 * Security & UX Invariants:
 * - Zero innerHTML injection (strict textContent / createElement rendering).
 * - Filename parsing is advisory only; human preview & explicit confirmation are mandatory.
 * - Never triggers FFmpeg encoding during discovery or preview.
 * - Attaches CSRF header and stable per-batch idempotency key on submission.
 * - Supports both Kho nguồn (Worker library) and Từ thiết bị này (direct resumable tus v1.0.0 upload).
 * - Separates original MP4 byte transfer progress strictly from background validation & FFmpeg encoding.
 */
(function (root) {
    'use strict';

    var MAX_CONCURRENT_CLIENT_UPLOADS = 2;
    var INTAKE_POLL_SCHEDULE_MS = [4000, 6000, 10000, 15000];
    var MAX_INTAKE_POLL_ERRORS = 4;
    var PROGRESS_RENDER_THROTTLE_MS = 120;

    var INTAKE_ERROR_COPY = {
        SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED: 'Tập phim đã có video gắn sẵn — không thể tự ghi đè. Tệp gốc đã lưu an toàn trên máy xử lý.',
        RELOCATION_HASH_MISMATCH: 'Tệp nguồn mới không trùng mã SHA-256 với video đang gắn — hãy chọn thay thế nếu muốn đổi video khác.',
        CONTENT_IDENTITY_MISMATCH: 'Nội dung tệp nhận được không khớp mã SHA-256 toàn phần.',
        UNSUPPORTED_MEDIA_SOURCE: 'Tệp nguồn không đạt chính sách đóng gói HLS (yêu cầu từ 720p trở lên, SDR).',
        ACTIVE_INTAKE_ALREADY_EXISTS: 'Tập phim đang có phiên tiếp nhận nguồn khác đang chạy.'
    };

    function sanitizeErrorText(raw) {
        if (!raw || typeof raw !== 'string') return '';
        var clean = raw
            .replace(/[A-Za-z]:\\[^\s"'<>|]+/g, '[local-media]')
            .replace(/(?<![A-Za-z0-9._-])\/(?:[A-Za-z0-9._-]+\/){2,}[^\s"'<>|]*/g, '[local-media]')
            .replace(/\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/gi, '')
            .replace(/\[\s*\]/g, '')
            .replace(/\s+/g, ' ')
            .trim();
        return clean.length > 200 ? (clean.slice(0, 197) + '...') : clean;
    }

    function formatHumanIntakeError(code, rawMessage) {
        if (code && INTAKE_ERROR_COPY[code]) {
            return INTAKE_ERROR_COPY[code];
        }
        if (rawMessage && rawMessage.indexOf('đã có video media asset') >= 0) {
            return INTAKE_ERROR_COPY.SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED;
        }
        return sanitizeErrorText(rawMessage || 'Không thể tiếp nhận tệp nguồn.');
    }

    var INTAKE_STATUS_META = {
        REQUEST_ACCEPTED: { text: 'Đang chuẩn bị', dot: 'neutral' },
        WAITING_FOR_TRANSFER: { text: 'Chưa gửi video', dot: 'neutral' },
        WAITING_FOR_SOURCE_TRANSFER: { text: 'Chưa gửi video', dot: 'neutral' },
        RECEIVING_SOURCE: { text: 'Đang gửi', dot: 'active' },
        SOURCE_RECEIVED: { text: 'Đã tiếp nhận', dot: 'active' },
        VALIDATING_SOURCE: { text: 'Đã tiếp nhận', dot: 'active' },
        SOURCE_VERIFIED: { text: 'Đã tiếp nhận', dot: 'success' },
        READY_FOR_PACKAGING: { text: 'Chờ máy xử lý', dot: 'neutral' },
        PACKAGING_JOB_CREATED: { text: 'Đã vào hàng đợi', dot: 'success' },
        INTAKE_FAILED: { text: 'Cần xử lý', dot: 'danger' },
        CANCELLED: { text: 'Đã hủy', dot: 'neutral' }
    };

    var WORKER_AVAILABILITY_LABELS = {
        ONLINE_IDLE: { text: 'Hoạt động', dot: 'success' },
        ONLINE_BUSY: { text: 'Hoạt động', dot: 'success' },
        ONLINE: { text: 'Hoạt động', dot: 'success' },
        STALE: { text: 'Tín hiệu chậm', dot: 'warning' },
        STORAGE_LOW: { text: 'Đĩa đầy', dot: 'warning' },
        INCOMPATIBLE_VERSION: { text: 'Lệch phiên bản', dot: 'danger' },
        OFFLINE: { text: 'Ngoại tuyến', dot: 'danger' },
        NO_WORKER: { text: 'Chưa đăng ký', dot: 'neutral' },
        UNKNOWN: { text: 'Chưa xác minh', dot: 'neutral' }
    };

    var DURABLY_RECEIVED_STATUSES = {
        SOURCE_RECEIVED: true,
        VALIDATING_SOURCE: true,
        SOURCE_VERIFIED: true,
        READY_FOR_PACKAGING: true,
        PACKAGING_JOB_CREATED: true
    };

    function formatBytes(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
    }

    function formatSpeed(bps) {
        if (typeof bps !== 'number' || !isFinite(bps) || bps <= 0) return '';
        return formatBytes(bps) + '/s';
    }

    function formatTiers(tiers) {
        if (!Array.isArray(tiers) || tiers.length === 0) return '—';
        return tiers.map(function (t) { return t === '2160p' ? '4K' : t; }).join(' · ');
    }

    function formatEpisodeIdentity(num, title) {
        var cleanTitle = (title || '').trim();
        if (typeof num === 'number' && num > 0) {
            if (!cleanTitle || cleanTitle.toLowerCase() === ('tập ' + num)) {
                return 'Tập ' + num;
            }
            if (cleanTitle.toLowerCase().indexOf('tập ' + num) === 0) {
                return cleanTitle;
            }
            return 'Tập ' + num + ' · ' + cleanTitle;
        }
        return cleanTitle || '—';
    }

    function parseFilenameEpisodeHint(filename) {
        if (!filename) return { episodeNumber: null, confidence: 'NONE' };
        var cn = filename.match(/第\s*0*(\d{1,4})\s*[集话話]/);
        if (cn) return { episodeNumber: parseInt(cn[1], 10), confidence: 'HIGH' };
        var vi = filename.match(/(?:tập|tap|ep|episode)[\s._-]*0*(\d{1,4})(?!\d)/i);
        if (vi) return { episodeNumber: parseInt(vi[1], 10), confidence: 'HIGH' };
        var bracket = filename.match(/[\[\(\s_-]0*(\d{1,3})[\]\)\s._-]/);
        if (bracket) {
            var n = parseInt(bracket[1], 10);
            if (n !== 2160 && n !== 1080 && n !== 720 && n !== 264 && n !== 265 && n > 0 && n < 500) {
                return { episodeNumber: n, confidence: 'LOW' };
            }
        }
        return { episodeNumber: null, confidence: 'NONE' };
    }

    function generateIdempotencyKey() {
        if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
            return 'bulk-' + crypto.randomUUID();
        }
        return 'bulk-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
    }

    function buildBatchPayload(rows, defaultProfile, defaultRenditions, batchKey) {
        var selectedItems = rows
            .filter(function (r) { return r.selected; })
            .map(function (r) {
                return {
                    rowKey: r.rowKey,
                    relativePath: r.relativePath,
                    targetMode: r.targetMode,
                    targetEntryId: r.targetMode === 'EXISTING_ENTRY' ? (r.targetEntryId || null) : null,
                    createEpisodeNumber: r.targetMode === 'CREATE_EPISODE' ? (r.createEpisodeNumber || null) : null,
                    createEpisodeTitle: r.targetMode === 'CREATE_EPISODE' ? (r.createEpisodeTitle || null) : null,
                    confirmStagedReplacement: !!r.confirmStagedReplacement,
                    sourceAction: r.sourceAction || (r.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH'),
                    requestedRenditions: Array.isArray(r.overrideRenditions) && r.overrideRenditions.length > 0
                        ? r.overrideRenditions.slice()
                        : null,
                    encodingProfile: r.overrideProfile || null
                };
            });
        return {
            batchIdempotencyKey: batchKey || generateIdempotencyKey(),
            defaultEncodingProfile: defaultProfile || 'efficient-h264-v1',
            defaultRequestedRenditions: Array.isArray(defaultRenditions) && defaultRenditions.length > 0
                ? defaultRenditions.slice()
                : ['2160p'],
            items: selectedItems
        };
    }

    function buildRemoteBatchPayload(rows, defaultProfile, defaultRenditions, batchKey) {
        var selectedItems = rows
            .filter(function (r) { return r.selected && r.file; })
            .map(function (r) {
                return {
                    rowKey: r.rowKey,
                    filename: r.filename,
                    sizeBytes: r.sizeBytes,
                    targetMode: r.targetMode,
                    targetEntryId: r.targetMode === 'EXISTING_ENTRY' ? (r.targetEntryId || null) : null,
                    createEpisodeNumber: r.targetMode === 'CREATE_EPISODE' ? (r.createEpisodeNumber || null) : null,
                    createEpisodeTitle: r.targetMode === 'CREATE_EPISODE' ? (r.createEpisodeTitle || null) : null,
                    confirmStagedReplacement: !!r.confirmStagedReplacement,
                    sourceAction: r.sourceAction || (r.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH'),
                    requestedRenditions: Array.isArray(r.overrideRenditions) && r.overrideRenditions.length > 0
                        ? r.overrideRenditions.slice()
                        : null,
                    encodingProfile: r.overrideProfile || null
                };
            });
        return {
            batchIdempotencyKey: batchKey || generateIdempotencyKey(),
            defaultEncodingProfile: defaultProfile || 'efficient-h264-v1',
            defaultRequestedRenditions: Array.isArray(defaultRenditions) && defaultRenditions.length > 0
                ? defaultRenditions.slice()
                : ['2160p'],
            items: selectedItems
        };
    }

    function initBulkIntakeAdmin(customDoc, customDeps) {
        var doc = customDoc || (typeof document !== 'undefined' ? document : null);
        if (!doc) return null;
        var deps = customDeps || {};
        var fetchFn = deps.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var setTimeoutFn = deps.setTimeout || setTimeout;
        var clearTimeoutFn = deps.clearTimeout || clearTimeout;
        var tusUploaderMod = deps.TusUploader || deps.tusUploader || (root && root.ScreenAdminTusUploader) || null;

        var host = doc.getElementById('bulkIntakeRoot');
        if (!host || !fetchFn) return null;

        var apiBase = host.getAttribute('data-api-base') || '';
        var opsUrl = host.getAttribute('data-ops-url') || '/admin/screen/media-operations';
        var workerHealthApi = host.getAttribute('data-worker-health-api') || '';
        var uploadEndpointUrl = (host.getAttribute('data-upload-endpoint') || '').trim();
        var asyncIntakeEnabled = host.getAttribute('data-async-intake') === 'true';
        var localFirstAttr = host.getAttribute('data-local-first-enabled');
        var currentActor = (host.getAttribute('data-current-actor') || '').trim();
        var remoteUploadEnabled = host.getAttribute('data-remote-upload-enabled') === 'true';
        var initialMode = (localFirstAttr === 'false' && remoteUploadEnabled) ? 'REMOTE_UPLOAD' : 'WORKER_LIBRARY';
        var chunkSizeBytes = parseInt(host.getAttribute('data-chunk-bytes') || '', 10) || (16 * 1024 * 1024);
        var initialWorkerState = (host.getAttribute('data-initial-worker-state') || 'UNKNOWN').trim();
        var initialWorkerId = (host.getAttribute('data-initial-worker-id') || '').trim();

        var alertBox = doc.getElementById('bulkAlert');
        var workerBar = doc.getElementById('bulkWorkerBar');
        var workerBadge = doc.getElementById('bulkWorkerBadge');
        var connectivityBadge = doc.getElementById('bulkConnectivityBadge');
        var probeConnectivityBtn = doc.getElementById('bulkProbeConnectivityBtn');
        var reloadBtn = doc.getElementById('bulkReloadSourcesBtn');
        var helpToggle = doc.getElementById('bulkHelpToggle');
        var helpBody = doc.getElementById('bulkHelpBody');
        var modeWorkerRadio = doc.getElementById('bulkModeWorker');
        var modeDeviceRadio = doc.getElementById('bulkModeDevice');
        var deviceFileInput = doc.getElementById('bulkDeviceFileInput');
        var pickDeviceFilesBtn = doc.getElementById('bulkPickDeviceFilesBtn');
        var defaultProfileSel = doc.getElementById('bulkDefaultProfile');
        var tier2160 = doc.getElementById('bulkTier2160p');
        var tier1080 = doc.getElementById('bulkTier1080p');
        var tier720 = doc.getElementById('bulkTier720p');
        var filterInput = doc.getElementById('bulkSourceFilterInput');
        var selectMatchedBtn = doc.getElementById('bulkSelectMatchedBtn');
        var clearSelectionBtn = doc.getElementById('bulkClearSelectionBtn');
        var selectionSummary = doc.getElementById('bulkSelectionSummary');
        var mappingSection = doc.getElementById('bulkMappingSection');
        var mappingBody = doc.getElementById('bulkMappingBody');
        var previewBtn = doc.getElementById('bulkPreviewBtn');
        var stepperEl = doc.getElementById('bulkStepper');

        var previewSection = doc.getElementById('bulkPreviewSection');
        var previewSummaryGrid = doc.getElementById('bulkPreviewSummaryGrid');
        var previewBody = doc.getElementById('bulkPreviewBody');
        var cancelPreviewBtn = doc.getElementById('bulkCancelPreviewBtn');
        var confirmSubmitBtn = doc.getElementById('bulkConfirmSubmitBtn');

        var resultSection = doc.getElementById('bulkResultSection');
        var detachedBanner = doc.getElementById('bulkDetachedConfirmBanner');
        var workerRuntimeNote = doc.getElementById('bulkLocalWorkerRuntimeNote');
        var resultBody = doc.getElementById('bulkResultBody');

        var state = {
            sourceMode: initialMode,
            discovery: null,
            workerRows: [],
            deviceRows: [],
            rows: [],
            editingRowKey: null,
            filterText: '',
            lastPreview: null,
            pendingBatchKey: null,
            reviewedPayload: null,
            reviewedMappingVersion: null,
            mappingVersion: 0,
            previewSeq: 0,
            loading: false,
            submitting: false,
            activeBatchId: null,
            intakeItems: [],
            uploadControllers: {},
            abortedIntakes: {},
            uploadProgressByIntakeId: {},
            cachedSha256ByIntakeId: {},
            intakeRowDomById: {},
            lastProgressRenderMsByIntakeId: {},
            uploadQueue: [],
            activeUploadCount: 0,
            hashLockPromise: Promise.resolve(),
            workerObservedState: initialWorkerState,
            workerId: initialWorkerId,
            workerHealthSeq: 0,
            latestWorkerHealthSeq: 0,
            inFlightWorkerHealthPromise: null,
            lastConnectivityProbe: null,
            probingConnectivity: false,
            probeSeq: 0,
            latestProbeSeq: 0,
            inFlightProbePromise: null,
            intakePollTimer: null,
            intakePollAttempts: 0,
            intakePollErrors: 0,
            intakePollSeq: 0,
            latestIntakePollSeq: 0,
            lastPollIsRemote: false
        };

        function getCsrfHeaders() {
            var headers = { 'Accept': 'application/json', 'Content-Type': 'application/json' };
            var tok = doc.querySelector('meta[name="_csrf"]');
            var hdr = doc.querySelector('meta[name="_csrf_header"]');
            if (tok && tok.getAttribute('content')) {
                headers[(hdr && hdr.getAttribute('content')) || 'X-CSRF-TOKEN'] = tok.getAttribute('content');
            }
            return headers;
        }

        function showAlert(level, msg) {
            if (!alertBox) return;
            if (!msg) {
                alertBox.hidden = true;
                alertBox.style.display = 'none';
                alertBox.textContent = '';
                return;
            }
            alertBox.className = 'hls-alert hls-alert-' + (level || 'info');
            alertBox.textContent = msg;
            alertBox.hidden = false;
            alertBox.style.display = 'block';
        }

        function setStep(stepNum) {
            if (!stepperEl || typeof stepperEl.querySelectorAll !== 'function') return;
            var items = stepperEl.querySelectorAll('[data-step]');
            Array.prototype.forEach.call(items, function (el) {
                var s = parseInt(el.getAttribute('data-step'), 10);
                if (!el.classList) return;
                el.classList.toggle('is-active', s === stepNum);
                el.classList.toggle('is-done', s < stepNum);
            });
        }

        function getDefaultRenditions() {
            var out = [];
            if (tier2160 && tier2160.checked) out.push('2160p');
            if (tier1080 && tier1080.checked) out.push('1080p');
            if (tier720 && tier720.checked) out.push('720p');
            return out;
        }

        function invalidatePreview() {
            state.mappingVersion += 1;
            state.lastPreview = null;
            state.pendingBatchKey = null;
            state.reviewedPayload = null;
            state.reviewedMappingVersion = null;
            if (previewSection) previewSection.style.display = 'none';
            if (mappingSection) mappingSection.style.display = '';
            if (confirmSubmitBtn) confirmSubmitBtn.disabled = true;
            setStep(state.rows.some(function (r) { return r.selected; }) ? 2 : 1);
            syncPreviewButton();
        }

        function renderInlineBadge(el, text, dotType) {
            if (!el) return;
            el.className = 'kl-status';
            if (typeof el.replaceChildren === 'function') {
                el.replaceChildren();
                var dot = doc.createElement('span');
                dot.className = 'kl-dot is-' + (dotType || 'neutral');
                var lbl = doc.createElement('span');
                lbl.textContent = text;
                el.appendChild(dot);
                el.appendChild(lbl);
                if (typeof el.nodeType !== 'number') {
                    el.textContent = text;
                }
            } else {
                el.textContent = text;
            }
        }

        function renderWorkerAvailability(observedState, workerId) {
            state.workerObservedState = observedState || 'UNKNOWN';
            state.workerId = workerId || '';
            var isUnregistered = !state.workerId && state.workerObservedState === 'OFFLINE';
            var meta = isUnregistered
                ? WORKER_AVAILABILITY_LABELS.NO_WORKER
                : (WORKER_AVAILABILITY_LABELS[state.workerObservedState] || WORKER_AVAILABILITY_LABELS.UNKNOWN);
            renderInlineBadge(workerBadge, meta.text, meta.dot);
        }

        function isProbeReadyForUpload(res) {
            if (!res || typeof res !== 'object') return false;
            if (res.readinessState === 'READY') return true;
            if (typeof res.canProceed === 'boolean') {
                return res.canProceed
                    && res.reachable === true
                    && res.validHealthPayload !== false
                    && res.acceptingUploads !== false
                    && res.protocolCompatible !== false;
            }
            return false;
        }

        function renderConnectivityProbeResult(res) {
            state.lastConnectivityProbe = res || null;
            if (!connectivityBadge) return;
            if (!res) {
                connectivityBadge.hidden = true;
                connectivityBadge.textContent = '';
                return;
            }
            connectivityBadge.hidden = false;
            if (isProbeReadyForUpload(res)) {
                renderInlineBadge(connectivityBadge, res.shortLabel || 'Cổng kiểm tra: OK', 'success');
                return;
            }
            if (res.readinessState === 'BUSY' || res.observedHttpStatus === 429) {
                var busyLabel = (res.shortLabel || 'Máy xử lý đang bận')
                    + (res.observedHttpStatus ? (' (HTTP ' + res.observedHttpStatus + ')') : '');
                renderInlineBadge(connectivityBadge, busyLabel, 'warning');
                return;
            }
            if (res.classification === 'HEALTH_ROUTE_UNAVAILABLE' || res.classification === 'UNCONFIGURED') {
                renderInlineBadge(connectivityBadge, res.shortLabel || 'Chưa xác minh cổng tải lên', 'neutral');
                return;
            }
            var label = res.shortLabel || 'Không kết nối được máy xử lý';
            if (res.observedHttpStatus) {
                label = label + ' (HTTP ' + res.observedHttpStatus + ')';
            }
            renderInlineBadge(connectivityBadge, label, 'danger');
        }

        function refreshWorkerHealthOnDemand(timeoutMs) {
            if (!workerHealthApi) return Promise.resolve(null);
            if (state.inFlightWorkerHealthPromise) {
                return state.inFlightWorkerHealthPromise;
            }
            var mySeq = ++state.workerHealthSeq;
            var controller = typeof AbortController === 'function' ? new AbortController() : null;
            var effectiveTimeout = typeof timeoutMs === 'number' && timeoutMs > 0 ? timeoutMs : 6000;
            var timerId = null;
            if (controller) {
                timerId = setTimeoutFn(function () {
                    try { controller.abort(); } catch (_) {}
                }, effectiveTimeout);
            }
            var init = {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            };
            if (controller) init.signal = controller.signal;

            var req = Promise.resolve().then(function () {
                return fetchFn(workerHealthApi, init);
            }).then(function (r) {
                return r && r.ok && typeof r.json === 'function' ? r.json() : null;
            }).then(function (parsed) {
                if (mySeq < state.latestWorkerHealthSeq) {
                    return null;
                }
                if (parsed && parsed.primary) {
                    state.latestWorkerHealthSeq = mySeq;
                    renderWorkerAvailability(parsed.primary.observedState, parsed.primary.workerId);
                }
                return parsed;
            }).catch(function () {
                return null;
            }).finally(function () {
                if (timerId !== null) clearTimeoutFn(timerId);
                if (state.inFlightWorkerHealthPromise === req) {
                    state.inFlightWorkerHealthPromise = null;
                }
            });
            state.inFlightWorkerHealthPromise = req;
            return req;
        }

        function announceConnectivityProbe(probeRes) {
            if (!probeRes) return;
            if (isProbeReadyForUpload(probeRes)) {
                showAlert('', '');
                return;
            }
            if (probeRes.classification === 'HEALTH_ROUTE_UNAVAILABLE') {
                showAlert('info', 'Cổng kiểm tra sức khỏe công khai chưa mở (HTTP ' + (probeRes.observedHttpStatus || 404) + '). Vẫn có thể thử gửi video.');
                return;
            }
            var msg = (probeRes.shortLabel || 'Không kết nối được máy xử lý')
                + (probeRes.observedHttpStatus ? (' (HTTP ' + probeRes.observedHttpStatus + ')') : '')
                + '. Vẫn có thể chọn và ánh xạ tập trước.';
            showAlert('warning', msg);
        }

        function probeConnectivity(opts) {
            opts = opts || {};
            if (state.inFlightProbePromise) {
                var sharedHealth = opts.refreshWorkerHealth ? refreshWorkerHealthOnDemand(opts.timeoutMs) : Promise.resolve(null);
                return Promise.all([sharedHealth, state.inFlightProbePromise]).then(function (results) {
                    var res = results[1];
                    if (opts.announce) announceConnectivityProbe(res);
                    return res;
                });
            }
            var probeFn = typeof deps.probeUploadConnectivity === 'function'
                ? deps.probeUploadConnectivity
                : (tusUploaderMod && typeof tusUploaderMod.probeUploadConnectivity === 'function'
                    ? tusUploaderMod.probeUploadConnectivity
                    : null);
            if (!probeFn) {
                if (opts.refreshWorkerHealth) {
                    return refreshWorkerHealthOnDemand(opts.timeoutMs).then(function () { return null; });
                }
                return Promise.resolve(null);
            }

            var myProbeSeq = ++state.probeSeq;
            state.probingConnectivity = true;
            if (probeConnectivityBtn) {
                probeConnectivityBtn.disabled = true;
                probeConnectivityBtn.textContent = 'Đang kiểm tra…';
            }
            var healthPromise = opts.refreshWorkerHealth ? refreshWorkerHealthOnDemand(opts.timeoutMs) : Promise.resolve(null);
            var probeCallPromise;
            try {
                probeCallPromise = Promise.resolve(probeFn(uploadEndpointUrl, {
                    fetch: fetchFn,
                    timeoutMs: opts.timeoutMs || 6000,
                    isOffline: typeof deps.isOnline === 'function' ? !deps.isOnline() : undefined
                })).catch(function () {
                    return null;
                });
            } catch (_) {
                probeCallPromise = Promise.resolve(null);
            }
            var probeRun = Promise.all([
                healthPromise,
                probeCallPromise
            ]).then(function (results) {
                var probeRes = results[1];
                if (myProbeSeq >= state.latestProbeSeq) {
                    state.latestProbeSeq = myProbeSeq;
                    renderConnectivityProbeResult(probeRes);
                }
                if (opts.announce) {
                    announceConnectivityProbe(probeRes);
                }
                return probeRes;
            }).finally(function () {
                if (state.inFlightProbePromise === probeRun) {
                    state.inFlightProbePromise = null;
                }
                state.probingConnectivity = false;
                if (probeConnectivityBtn) {
                    probeConnectivityBtn.disabled = false;
                    probeConnectivityBtn.textContent = 'Kiểm tra kết nối';
                }
            });
            state.inFlightProbePromise = probeRun;
            return probeRun;
        }

        function syncPreviewButton() {
            var selectedCount = state.rows.filter(function (r) { return r.selected; }).length;
            if (selectionSummary) {
                selectionSummary.textContent = selectedCount + ' video đã chọn';
            }
            if (!previewBtn) return;
            var hasTiers = getDefaultRenditions().length > 0;
            previewBtn.disabled = state.loading || state.submitting || selectedCount === 0 || !hasTiers;
            previewBtn.textContent = selectedCount > 0
                ? ('Kiểm tra (' + selectedCount + ' video)')
                : 'Kiểm tra ánh xạ';
        }

        function findEntryById(entryId) {
            if (!state.discovery || !Array.isArray(state.discovery.existingEntries)) return null;
            return state.discovery.existingEntries.find(function (e) { return e.entryId === entryId; }) || null;
        }

        function rowNeedsAttention(row) {
            if (row.targetMode === 'CREATE_EPISODE') {
                return !(row.createEpisodeNumber && row.createEpisodeNumber > 0);
            }
            if (!row.targetEntryId) return true;
            var matched = findEntryById(row.targetEntryId);
            if (matched && matched.hasActiveIntake) {
                return true;
            }
            if (matched && matched.hasAttachedVideo) {
                var act = row.sourceAction || (row.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH');
                if (act === 'RELOCATE_SAME_SOURCE') {
                    return false;
                }
                if (act === 'REPLACE_DIFFERENT_SOURCE' && row.confirmStagedReplacement) {
                    return false;
                }
                return true;
            }
            return row.confidence === 'AMBIGUOUS';
        }

        function describeRowTarget(row) {
            if (row.targetMode === 'CREATE_EPISODE') {
                return row.createEpisodeNumber
                    ? (formatEpisodeIdentity(row.createEpisodeNumber, row.createEpisodeTitle) + ' (tạo mới)')
                    : 'Chưa nhập số tập';
            }
            var matched = row.targetEntryId ? findEntryById(row.targetEntryId) : null;
            if (!matched) return 'Chưa chọn tập';
            return formatEpisodeIdentity(matched.episodeNumber, matched.title);
        }

        function renderRowEditDrawer(row, existingEntries) {
            var detailTr = doc.createElement('tr');
            detailTr.className = 'kl-detail-row';
            var td = doc.createElement('td');
            td.setAttribute('colspan', '5');

            var grid = doc.createElement('div');
            grid.className = 'kl-edit-grid';

            // Target mode
            var modeField = doc.createElement('div');
            modeField.className = 'kl-edit-field';
            var modeLbl = doc.createElement('span');
            modeLbl.textContent = 'Đích ánh xạ';
            var modeSelect = doc.createElement('select');
            modeSelect.className = 'kl-select';
            modeSelect.setAttribute('aria-label', 'Chế độ ánh xạ cho ' + row.filename);
            var optExisting = doc.createElement('option');
            optExisting.value = 'EXISTING_ENTRY';
            optExisting.textContent = 'Gán vào tập hiện có';
            var optCreate = doc.createElement('option');
            optCreate.value = 'CREATE_EPISODE';
            optCreate.textContent = 'Tạo tập mới';
            modeSelect.appendChild(optExisting);
            modeSelect.appendChild(optCreate);
            modeSelect.value = row.targetMode === 'CREATE_EPISODE' ? 'CREATE_EPISODE' : 'EXISTING_ENTRY';
            modeSelect.addEventListener('change', function () {
                row.targetMode = modeSelect.value;
                row.selected = true;
                invalidatePreview();
                renderMappingTable();
            });
            modeField.appendChild(modeLbl);
            modeField.appendChild(modeSelect);
            grid.appendChild(modeField);

            if (row.targetMode === 'CREATE_EPISODE') {
                var numField = doc.createElement('div');
                numField.className = 'kl-edit-field';
                var numLbl = doc.createElement('span');
                numLbl.textContent = 'Số tập';
                var numInput = doc.createElement('input');
                numInput.type = 'number';
                numInput.className = 'kl-input';
                numInput.min = '1';
                numInput.style.width = '90px';
                numInput.value = row.createEpisodeNumber != null ? String(row.createEpisodeNumber) : '';
                numInput.addEventListener('input', function () {
                    var v = parseInt(numInput.value, 10);
                    row.createEpisodeNumber = isFinite(v) && v > 0 ? v : null;
                    if (row.createEpisodeNumber && !row.createEpisodeTitleEdited) {
                        row.createEpisodeTitle = 'Tập ' + row.createEpisodeNumber;
                        titleInput.value = row.createEpisodeTitle;
                    }
                    invalidatePreview();
                });
                numField.appendChild(numLbl);
                numField.appendChild(numInput);
                grid.appendChild(numField);

                var titleField = doc.createElement('div');
                titleField.className = 'kl-edit-field';
                var titleLbl = doc.createElement('span');
                titleLbl.textContent = 'Tên tập';
                var titleInput = doc.createElement('input');
                titleInput.type = 'text';
                titleInput.className = 'kl-input';
                titleInput.style.width = '180px';
                titleInput.placeholder = 'VD: Tập 2';
                titleInput.value = row.createEpisodeTitle || '';
                titleInput.addEventListener('input', function () {
                    row.createEpisodeTitleEdited = true;
                    row.createEpisodeTitle = titleInput.value;
                    invalidatePreview();
                });
                titleField.appendChild(titleLbl);
                titleField.appendChild(titleInput);
                grid.appendChild(titleField);
            } else {
                var entryField = doc.createElement('div');
                entryField.className = 'kl-edit-field';
                var entryLbl = doc.createElement('span');
                entryLbl.textContent = 'Tập hiện có';
                var entrySel = doc.createElement('select');
                entrySel.className = 'kl-select';
                var ph = doc.createElement('option');
                ph.value = '';
                ph.textContent = '-- Chọn tập phim --';
                entrySel.appendChild(ph);
                existingEntries.forEach(function (e) {
                    var opt = doc.createElement('option');
                    opt.value = e.entryId;
                    var lbl = formatEpisodeIdentity(e.episodeNumber, e.title);
                    if (e.status === 'PUBLISHED' && e.hasAttachedVideo) lbl += ' [Công khai]';
                    else if (e.status === 'ARCHIVED') lbl += ' [Lưu trữ]';
                    else if (e.hasAttachedVideo) lbl += ' [Đã có video]';
                    opt.textContent = lbl;
                    entrySel.appendChild(opt);
                });
                entrySel.value = row.targetEntryId || '';
                entrySel.addEventListener('change', function () {
                    row.targetEntryId = entrySel.value || null;
                    row.confirmStagedReplacement = false;
                    row.selected = !!row.targetEntryId;
                    invalidatePreview();
                    renderMappingTable();
                });
                entryField.appendChild(entryLbl);
                entryField.appendChild(entrySel);
                grid.appendChild(entryField);
            }

            // Per-row quality override
            var ovField = doc.createElement('div');
            ovField.className = 'kl-edit-field';
            var ovLbl = doc.createElement('span');
            ovLbl.textContent = 'Chất lượng riêng';
            var ovSel = doc.createElement('select');
            ovSel.className = 'kl-select';
            ovSel.setAttribute('aria-label', 'Ghi đè chất lượng cho ' + row.filename);
            [
                { v: '', l: 'Theo mặc định đợt' },
                { v: '2160p', l: 'Chỉ 4K' },
                { v: '2160p,1080p', l: '4K · 1080p' },
                { v: '2160p,1080p,720p', l: '4K · 1080p · 720p' },
                { v: '1080p', l: 'Chỉ 1080p' }
            ].forEach(function (o) {
                var opt = doc.createElement('option');
                opt.value = o.v;
                opt.textContent = o.l;
                ovSel.appendChild(opt);
            });
            ovSel.value = Array.isArray(row.overrideRenditions) ? row.overrideRenditions.join(',') : '';
            ovSel.addEventListener('change', function () {
                row.overrideRenditions = ovSel.value ? ovSel.value.split(',') : null;
                invalidatePreview();
                renderMappingTable();
            });
            ovField.appendChild(ovLbl);
            ovField.appendChild(ovSel);
            grid.appendChild(ovField);

            var doneBtn = doc.createElement('button');
            doneBtn.type = 'button';
            doneBtn.className = 'kl-text-action';
            doneBtn.textContent = 'Xong';
            doneBtn.addEventListener('click', function () {
                state.editingRowKey = null;
                renderMappingTable();
            });
            grid.appendChild(doneBtn);

            td.appendChild(grid);

            var matched = row.targetMode === 'EXISTING_ENTRY' && row.targetEntryId ? findEntryById(row.targetEntryId) : null;
            if (matched && matched.hasAttachedVideo) {
                var actionWrap = doc.createElement('div');
                actionWrap.style.marginTop = '10px';
                actionWrap.style.display = 'flex';
                actionWrap.style.flexDirection = 'column';
                actionWrap.style.gap = '6px';

                var actionHint = doc.createElement('div');
                actionHint.className = 'hls-subtext';
                actionHint.style.color = '#9a3412';
                actionHint.textContent = matched.status === 'PUBLISHED'
                    ? 'Tập đang công khai video — chọn cách xử lý:'
                    : 'Tập đã có video — chọn cách xử lý:';
                actionWrap.appendChild(actionHint);

                var actionSel = doc.createElement('select');
                actionSel.className = 'kl-select';
                actionSel.setAttribute('aria-label', 'Cách xử lý video đã gắn cho ' + row.filename);
                [
                    { v: 'INITIAL_ATTACH', l: '-- Chọn cách xử lý --' },
                    { v: 'RELOCATE_SAME_SOURCE', l: 'Dùng lại nguồn gốc nếu cùng tệp (giữ HLS hiện có, chỉ đóng gói mức thiếu)' },
                    { v: 'REPLACE_DIFFERENT_SOURCE', l: matched.status === 'PUBLISHED'
                        ? 'Thay thế bằng video khác (giữ video đang phát trong lúc xử lý)'
                        : 'Thay thế bằng video khác' }
                ].forEach(function (o) {
                    var opt = doc.createElement('option');
                    opt.value = o.v;
                    opt.textContent = o.l;
                    actionSel.appendChild(opt);
                });
                actionSel.value = row.sourceAction || (row.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH');
                actionSel.addEventListener('change', function () {
                    row.sourceAction = actionSel.value;
                    row.confirmStagedReplacement = (actionSel.value === 'REPLACE_DIFFERENT_SOURCE');
                    invalidatePreview();
                    renderMappingTable();
                });
                actionWrap.appendChild(actionSel);
                td.appendChild(actionWrap);
            }

            detailTr.appendChild(td);
            return detailTr;
        }

        function renderMappingTable() {
            if (!mappingBody) return;
            mappingBody.replaceChildren();
            var filter = (state.filterText || '').trim().toLowerCase();
            var visibleRows = state.rows.filter(function (r) {
                var hay = ((r.relativePath || r.filename || '') + ' ' + (r.filename || '')).toLowerCase();
                return !filter || hay.indexOf(filter) >= 0;
            });

            if (visibleRows.length === 0) {
                var emptyTr = doc.createElement('tr');
                var emptyTd = doc.createElement('td');
                emptyTd.setAttribute('colspan', '5');
                emptyTd.className = 'hls-subtext';
                emptyTd.style.padding = '20px 0';
                emptyTd.style.textAlign = 'center';
                emptyTd.textContent = state.sourceMode === 'REMOTE_UPLOAD'
                    ? 'Nhấn "+ Chọn tệp MP4" để chọn một hoặc nhiều video từ máy tính này.'
                    : (state.rows.length === 0
                        ? 'Chưa có tệp MP4 nào trong kho nguồn.'
                        : 'Không có tệp nguồn nào khớp bộ lọc.');
                emptyTr.appendChild(emptyTd);
                mappingBody.appendChild(emptyTr);
                syncPreviewButton();
                return;
            }

            var existingEntries = (state.discovery && Array.isArray(state.discovery.existingEntries))
                ? state.discovery.existingEntries
                : [];
            var defaultTiersText = formatTiers(getDefaultRenditions());

            visibleRows.forEach(function (row) {
                var needsAttn = rowNeedsAttention(row);
                var tr = doc.createElement('tr');
                tr.setAttribute('data-row-key', row.rowKey);
                if (row.selected && needsAttn) {
                    tr.className = 'is-invalid';
                }

                // Col 1: Selection
                var tdSel = doc.createElement('td');
                var cb = doc.createElement('input');
                cb.type = 'checkbox';
                cb.checked = !!row.selected;
                cb.setAttribute('aria-label', 'Chọn tệp ' + row.filename);
                cb.addEventListener('change', function () {
                    row.selected = cb.checked;
                    invalidatePreview();
                    renderMappingTable();
                });
                tdSel.appendChild(cb);
                tr.appendChild(tdSel);

                // Col 2: Source filename + size
                var tdFile = doc.createElement('td');
                var fnSpan = doc.createElement('span');
                fnSpan.className = 'kl-filename-truncate';
                fnSpan.setAttribute('title', row.relativePath || row.filename);
                fnSpan.textContent = row.filename;
                tdFile.appendChild(fnSpan);
                var metaDiv = doc.createElement('div');
                metaDiv.className = 'hls-subtext kl-tabular';
                metaDiv.textContent = formatBytes(row.sizeBytes);
                tdFile.appendChild(metaDiv);
                tr.appendChild(tdFile);

                // Col 3: Target episode (merged read-first presentation)
                var tdTarget = doc.createElement('td');
                var tgtStrong = doc.createElement('div');
                tgtStrong.style.fontWeight = '600';
                tgtStrong.textContent = describeRowTarget(row);
                tdTarget.appendChild(tgtStrong);
                var matchedRowEntry = row.targetMode === 'EXISTING_ENTRY' && row.targetEntryId ? findEntryById(row.targetEntryId) : null;
                if (matchedRowEntry && matchedRowEntry.hasActiveIntake) {
                    var activeHint = doc.createElement('div');
                    activeHint.className = 'hls-subtext';
                    activeHint.style.color = '#9f1239';
                    activeHint.textContent = 'Đang có phiên tiếp nhận nguồn đang chạy';
                    tdTarget.appendChild(activeHint);
                } else if (matchedRowEntry && matchedRowEntry.hasAttachedVideo) {
                    var existingHint = doc.createElement('div');
                    existingHint.className = 'hls-subtext';
                    var rowAct = row.sourceAction || (row.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH');
                    if (rowAct === 'RELOCATE_SAME_SOURCE') {
                        existingHint.textContent = 'Đã có video · dùng lại nguồn nếu cùng tệp (giữ HLS hiện có)';
                    } else if (rowAct === 'REPLACE_DIFFERENT_SOURCE' && row.confirmStagedReplacement) {
                        existingHint.textContent = 'Đã có video · đã xác nhận thay thế bằng video khác';
                    } else {
                        existingHint.style.color = '#9a3412';
                        existingHint.textContent = 'Đã có video · nhấn Sửa để chọn cách xử lý';
                    }
                    tdTarget.appendChild(existingHint);
                } else if (row.confidence === 'AMBIGUOUS' || row.confidence === 'LOW' || row.confidence === 'NONE') {
                    var hintDiv = doc.createElement('div');
                    hintDiv.className = 'hls-subtext';
                    hintDiv.textContent = row.confidence === 'AMBIGUOUS' ? 'Mơ hồ — cần chọn tay' : (row.diagnosticNote || 'Cần kiểm tra ánh xạ');
                    tdTarget.appendChild(hintDiv);
                }
                tr.appendChild(tdTarget);

                // Col 4: Quality (plain text, restrained)
                var tdQual = doc.createElement('td');
                tdQual.textContent = Array.isArray(row.overrideRenditions) && row.overrideRenditions.length > 0
                    ? formatTiers(row.overrideRenditions)
                    : defaultTiersText;
                tr.appendChild(tdQual);

                // Col 5: Check status + on-demand Edit
                var tdChk = doc.createElement('td');
                tdChk.style.textAlign = 'right';
                var chkWrap = doc.createElement('div');
                chkWrap.style.display = 'inline-flex';
                chkWrap.style.alignItems = 'center';
                chkWrap.style.gap = '10px';

                var statusSpan = doc.createElement('span');
                statusSpan.className = 'kl-status';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot ' + (needsAttn ? 'is-warning' : 'is-success');
                var lbl = doc.createElement('span');
                lbl.textContent = needsAttn ? 'Cần sửa' : 'Khớp';
                statusSpan.appendChild(dot);
                statusSpan.appendChild(lbl);
                chkWrap.appendChild(statusSpan);

                var editBtn = doc.createElement('button');
                editBtn.type = 'button';
                editBtn.className = 'kl-text-action';
                editBtn.textContent = state.editingRowKey === row.rowKey ? 'Đóng' : 'Sửa';
                editBtn.addEventListener('click', function () {
                    state.editingRowKey = state.editingRowKey === row.rowKey ? null : row.rowKey;
                    renderMappingTable();
                });
                chkWrap.appendChild(editBtn);
                tdChk.appendChild(chkWrap);
                tr.appendChild(tdChk);

                mappingBody.appendChild(tr);

                if (state.editingRowKey === row.rowKey) {
                    mappingBody.appendChild(renderRowEditDrawer(row, existingEntries));
                }
            });

            syncPreviewButton();
        }

        function switchSourceMode(mode) {
            state.sourceMode = mode === 'REMOTE_UPLOAD' ? 'REMOTE_UPLOAD' : 'WORKER_LIBRARY';
            state.rows = state.sourceMode === 'REMOTE_UPLOAD' ? state.deviceRows : state.workerRows;
            state.editingRowKey = null;
            if (modeWorkerRadio) modeWorkerRadio.checked = state.sourceMode === 'WORKER_LIBRARY';
            if (modeDeviceRadio) modeDeviceRadio.checked = state.sourceMode === 'REMOTE_UPLOAD';
            if (pickDeviceFilesBtn) {
                pickDeviceFilesBtn.hidden = state.sourceMode !== 'REMOTE_UPLOAD';
            }
            if (reloadBtn) {
                reloadBtn.hidden = state.sourceMode === 'REMOTE_UPLOAD';
            }
            if (state.sourceMode === 'WORKER_LIBRARY' && state.discovery && !state.discovery.localFirstEnabled) {
                showAlert('warning', 'Kho nguồn cục bộ hiện chưa bật trên máy chủ này.');
            } else {
                showAlert('', '');
            }
            invalidatePreview();
            renderMappingTable();
        }

        function handleDeviceFilesSelected(fileList) {
            if (!fileList || fileList.length === 0) return;
            var existingEntries = (state.discovery && Array.isArray(state.discovery.existingEntries))
                ? state.discovery.existingEntries
                : [];
            var byNum = {};
            existingEntries.forEach(function (e) {
                if (typeof e.episodeNumber === 'number') byNum[e.episodeNumber] = e;
            });

            Array.prototype.forEach.call(fileList, function (file) {
                var hint = parseFilenameEpisodeHint(file.name);
                var matched = hint.episodeNumber ? byNum[hint.episodeNumber] : null;
                state.deviceRows.push({
                    rowKey: 'dev-' + (state.deviceRows.length + 1) + '-' + Date.now().toString(36),
                    selected: true,
                    file: file,
                    relativePath: file.name,
                    filename: file.name,
                    sizeBytes: typeof file.size === 'number' ? file.size : 0,
                    confidence: hint.confidence,
                    diagnosticNote: matched ? '' : (hint.episodeNumber ? 'Gợi ý tạo Tập ' + hint.episodeNumber : 'Chưa nhận diện số tập'),
                    targetMode: matched ? 'EXISTING_ENTRY' : (hint.episodeNumber ? 'CREATE_EPISODE' : 'EXISTING_ENTRY'),
                    targetEntryId: matched ? matched.entryId : null,
                    createEpisodeNumber: matched ? null : hint.episodeNumber,
                    createEpisodeTitle: matched ? '' : (hint.episodeNumber ? ('Tập ' + hint.episodeNumber) : ''),
                    createEpisodeTitleEdited: false,
                    confirmStagedReplacement: false,
                    overrideRenditions: null,
                    overrideProfile: null
                });
            });
            state.rows = state.deviceRows;
            invalidatePreview();
            renderMappingTable();
        }

        function loadSources() {
            state.loading = true;
            showAlert('', '');
            invalidatePreview();
            return fetchFn(apiBase + '/sources', {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return resp.text().then(function (txt) {
                    var data = null;
                    try { data = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (!resp.ok || !data) {
                        showAlert('error', (data && data.message) || 'Không thể tải danh sách tệp nguồn.');
                        return null;
                    }
                    state.discovery = data;
                    if (!data.localFirstEnabled && state.sourceMode === 'WORKER_LIBRARY') {
                        if (remoteUploadEnabled) {
                            state.sourceMode = 'REMOTE_UPLOAD';
                            if (modeWorkerRadio) modeWorkerRadio.checked = false;
                            if (modeDeviceRadio) modeDeviceRadio.checked = true;
                            if (pickDeviceFilesBtn) pickDeviceFilesBtn.hidden = false;
                            if (reloadBtn) reloadBtn.hidden = true;
                        } else {
                            showAlert('warning', 'Kho nguồn cục bộ hiện chưa bật trên máy chủ này.');
                        }
                    }
                    if (defaultProfileSel && data.defaultEncodingProfile) {
                        defaultProfileSel.value = data.defaultEncodingProfile;
                    }
                    state.workerRows = (Array.isArray(data.sources) ? data.sources : []).map(function (s, idx) {
                        return {
                            rowKey: 'row-' + (idx + 1),
                            selected: false,
                            relativePath: s.relativePath,
                            filename: s.filename,
                            sizeBytes: s.sizeBytes,
                            confidence: s.confidence,
                            diagnosticNote: s.diagnosticNote,
                            targetMode: s.suggestedTargetMode === 'CREATE_EPISODE' ? 'CREATE_EPISODE' : 'EXISTING_ENTRY',
                            targetEntryId: s.suggestedEntryId || null,
                            createEpisodeNumber: s.suggestedEpisodeNumber || null,
                            createEpisodeTitle: s.suggestedNewEpisodeTitle || (s.suggestedEpisodeNumber ? ('Tập ' + s.suggestedEpisodeNumber) : ''),
                            createEpisodeTitleEdited: false,
                            confirmStagedReplacement: false,
                            overrideRenditions: null,
                            overrideProfile: null
                        };
                    });
                    if (state.sourceMode === 'WORKER_LIBRARY') {
                        state.rows = state.workerRows;
                    }
                    renderMappingTable();
                    return data;
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi tải danh sách tệp nguồn.');
                return null;
            }).finally(function () {
                state.loading = false;
                syncPreviewButton();
            });
        }

        function runLocalDevicePreview(payload) {
            var rows = [];
            var seenTargets = {};
            var validCount = 0;
            var invalidCount = 0;
            var dupCount = 0;
            var createCount = 0;
            var totalBytes = 0;

            payload.items.forEach(function (it) {
                var fname = it.filename || it.originalFilename || '';
                var fsize = typeof it.sizeBytes === 'number' ? it.sizeBytes : (it.sourceSizeBytes || 0);
                totalBytes += fsize;
                var valid = true;
                var msg = 'Sẵn sàng tải lên và đóng gói HLS.';
                var epNum = it.createEpisodeNumber || null;
                var epTitle = it.createEpisodeTitle || '';
                var targetKey = '';

                if (!fname || !fname.toLowerCase().endsWith('.mp4')) {
                    valid = false;
                    msg = 'Chỉ hỗ trợ tệp định dạng .mp4.';
                } else if (fsize <= 0) {
                    valid = false;
                    msg = 'Tệp nguồn rỗng.';
                } else if (it.targetMode === 'CREATE_EPISODE') {
                    if (!epNum || epNum <= 0) {
                        valid = false;
                        msg = 'Cần nhập số tập dương.';
                    } else {
                        targetKey = 'CREATE:' + epNum;
                        createCount += 1;
                        msg = 'Sẽ tạo tập mới và tải lên máy xử lý.';
                    }
                } else {
                    var matched = it.targetEntryId ? findEntryById(it.targetEntryId) : null;
                    if (!matched) {
                        valid = false;
                        msg = 'Cần chọn tập phim đích.';
                    } else if (matched.status === 'ARCHIVED') {
                        valid = false;
                        msg = 'Tập phim đã lưu trữ.';
                    } else if (matched.hasActiveIntake) {
                        valid = false;
                        msg = 'Tập phim đang có một phiên tiếp nhận nguồn đang chạy.';
                    } else if (matched.hasAttachedVideo) {
                        var act = it.sourceAction || (it.confirmStagedReplacement ? 'REPLACE_DIFFERENT_SOURCE' : 'INITIAL_ATTACH');
                        if (act === 'RELOCATE_SAME_SOURCE') {
                            epNum = matched.episodeNumber;
                            epTitle = matched.title;
                            targetKey = 'ENTRY:' + matched.entryId;
                            msg = 'Dùng lại nguồn gốc nếu cùng tệp (xác minh SHA-256, giữ nguyên HLS hiện có).';
                        } else if (act === 'REPLACE_DIFFERENT_SOURCE' && it.confirmStagedReplacement) {
                            epNum = matched.episodeNumber;
                            epTitle = matched.title;
                            targetKey = 'ENTRY:' + matched.entryId;
                            msg = matched.status === 'PUBLISHED'
                                ? 'Thay thế bằng video khác (video đang phát vẫn giữ nguyên trong lúc xử lý).'
                                : 'Thay thế bằng video khác theo xác nhận.';
                        } else {
                            valid = false;
                            msg = matched.status === 'PUBLISHED'
                                ? 'Tập đang công khai video — chọn Dùng lại cùng tệp hoặc xác nhận Thay thế video khác.'
                                : 'Tập nháp đã có video — chọn Dùng lại cùng tệp hoặc xác nhận Thay thế video khác.';
                        }
                    } else {
                        epNum = matched.episodeNumber;
                        epTitle = matched.title;
                        targetKey = 'ENTRY:' + matched.entryId;
                    }
                }

                if (valid && targetKey) {
                    if (seenTargets[targetKey]) {
                        valid = false;
                        dupCount += 1;
                        msg = 'Trùng tập đích với tệp khác trong cùng đợt.';
                    } else {
                        seenTargets[targetKey] = true;
                    }
                }

                if (valid) validCount += 1;
                else invalidCount += 1;

                rows.push({
                    relativePath: fname,
                    episodeNumber: epNum,
                    episodeTitle: epTitle,
                    effectiveRenditions: it.requestedRenditions || payload.defaultRequestedRenditions,
                    effectiveEncodingProfile: it.encodingProfile || payload.defaultEncodingProfile,
                    valid: valid,
                    message: msg
                });
            });

            return {
                totalSelected: payload.items.length,
                validCount: validCount,
                invalidOrAmbiguousCount: invalidCount,
                duplicateCount: dupCount,
                episodesToCreateCount: createCount,
                totalEstimatedSourceBytes: totalBytes,
                rows: rows
            };
        }

        function runPreview() {
            var defaultProfile = defaultProfileSel ? defaultProfileSel.value : 'efficient-h264-v1';
            var defaultRenditions = getDefaultRenditions();
            if (defaultRenditions.length === 0) {
                showAlert('error', 'Vui lòng chọn ít nhất 1 mức chất lượng mặc định.');
                return Promise.resolve(null);
            }
            var batchKey = generateIdempotencyKey();

            if (state.sourceMode === 'REMOTE_UPLOAD') {
                var remotePayload = buildRemoteBatchPayload(state.rows, defaultProfile, defaultRenditions, batchKey);
                if (remotePayload.items.length === 0) {
                    showAlert('error', 'Vui lòng chọn ít nhất 1 tệp MP4 từ thiết bị.');
                    return Promise.resolve(null);
                }
                var localPreview = runLocalDevicePreview(remotePayload);
                var reqSeqRemote = ++state.previewSeq;
                var reqMappingVerRemote = state.mappingVersion;
                state.loading = true;
                showAlert('', '');
                syncPreviewButton();
                return fetchFn(apiBase + '/preview-remote', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: getCsrfHeaders(),
                    body: JSON.stringify(remotePayload)
                }).then(function (resp) {
                    if (resp && resp.ok) {
                        return resp.json().catch(function () { return localPreview; });
                    }
                    return localPreview;
                }).catch(function () {
                    return localPreview;
                }).then(function (previewData) {
                    if (reqSeqRemote !== state.previewSeq || reqMappingVerRemote !== state.mappingVersion) {
                        return null;
                    }
                    var effectivePreview = (previewData && Array.isArray(previewData.rows)) ? previewData : localPreview;
                    state.lastPreview = effectivePreview;
                    state.pendingBatchKey = batchKey;
                    state.reviewedPayload = JSON.parse(JSON.stringify(remotePayload));
                    state.reviewedMappingVersion = state.mappingVersion;
                    renderPreview(effectivePreview);
                    return effectivePreview;
                }).finally(function () {
                    if (reqSeqRemote === state.previewSeq) {
                        state.loading = false;
                        syncPreviewButton();
                    }
                });
            }

            var payload = buildBatchPayload(state.rows, defaultProfile, defaultRenditions, batchKey);
            if (payload.items.length === 0) {
                showAlert('error', 'Vui lòng chọn ít nhất 1 tệp nguồn.');
                return Promise.resolve(null);
            }
            var frozenPayload = JSON.parse(JSON.stringify(payload));
            var reqSeq = ++state.previewSeq;
            var reqMappingVersion = state.mappingVersion;

            state.loading = true;
            showAlert('', '');
            syncPreviewButton();
            return fetchFn(apiBase + '/preview', {
                method: 'POST',
                credentials: 'same-origin',
                headers: getCsrfHeaders(),
                body: JSON.stringify(frozenPayload)
            }).then(function (resp) {
                return resp.text().then(function (txt) {
                    if (reqSeq !== state.previewSeq || reqMappingVersion !== state.mappingVersion) {
                        return null;
                    }
                    var data = null;
                    try { data = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (!resp.ok || !data) {
                        showAlert('error', (data && data.message) || 'Không thể kiểm tra bản xem trước.');
                        return null;
                    }
                    state.lastPreview = data;
                    state.pendingBatchKey = batchKey;
                    state.reviewedPayload = frozenPayload;
                    state.reviewedMappingVersion = reqMappingVersion;
                    renderPreview(data);
                    return data;
                });
            }).catch(function () {
                if (reqSeq === state.previewSeq && reqMappingVersion === state.mappingVersion) {
                    showAlert('error', 'Lỗi mạng khi kiểm tra ánh xạ.');
                }
                return null;
            }).finally(function () {
                if (reqSeq === state.previewSeq) {
                    state.loading = false;
                }
                syncPreviewButton();
            });
        }

        function renderPreview(data) {
            if (!previewSection || !previewSummaryGrid || !previewBody) return;
            setStep(3);
            if (mappingSection) mappingSection.style.display = 'none';
            previewSection.style.display = 'block';
            previewSummaryGrid.replaceChildren();
            [
                { l: 'Chọn', v: String(data.totalSelected || 0) },
                { l: 'Hợp lệ', v: String(data.validCount || 0) },
                { l: 'Lỗi / Trùng', v: String((data.invalidOrAmbiguousCount || 0) + (data.duplicateCount || 0)) },
                { l: 'Tạo mới', v: String(data.episodesToCreateCount || 0) },
                { l: 'Dung lượng', v: formatBytes(data.totalEstimatedSourceBytes || 0) }
            ].forEach(function (card) {
                var box = doc.createElement('div');
                box.className = 'kl-summary-metric';
                var lbl = doc.createElement('span');
                lbl.className = 'kl-summary-label';
                lbl.textContent = card.l;
                var val = doc.createElement('strong');
                val.className = 'kl-summary-val kl-tabular';
                val.textContent = card.v;
                box.appendChild(lbl);
                box.appendChild(val);
                previewSummaryGrid.appendChild(box);
            });

            previewBody.replaceChildren();
            (Array.isArray(data.rows) ? data.rows : []).forEach(function (r) {
                var tr = doc.createElement('tr');
                if (!r.valid) tr.className = 'is-invalid';
                var td1 = doc.createElement('td');
                var fn = doc.createElement('span');
                fn.className = 'kl-filename-truncate';
                fn.setAttribute('title', r.relativePath || '');
                fn.textContent = r.relativePath || '—';
                td1.appendChild(fn);

                var td2 = doc.createElement('td');
                td2.textContent = formatEpisodeIdentity(r.episodeNumber, r.episodeTitle);

                var td3 = doc.createElement('td');
                td3.textContent = formatTiers(r.effectiveRenditions);

                var td4 = doc.createElement('td');
                var st = doc.createElement('span');
                st.className = 'kl-status';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot ' + (r.valid ? 'is-success' : 'is-danger');
                var txt = doc.createElement('span');
                txt.textContent = r.valid ? 'Hợp lệ' : 'Cần sửa';
                st.appendChild(dot);
                st.appendChild(txt);
                td4.appendChild(st);
                if (r.message) {
                    var msgDiv = doc.createElement('div');
                    msgDiv.className = 'hls-subtext';
                    msgDiv.textContent = r.message;
                    td4.appendChild(msgDiv);
                }

                tr.appendChild(td1);
                tr.appendChild(td2);
                tr.appendChild(td3);
                tr.appendChild(td4);
                previewBody.appendChild(tr);
            });

            if (confirmSubmitBtn) {
                confirmSubmitBtn.disabled = state.submitting || (data.validCount || 0) === 0;
                confirmSubmitBtn.textContent = state.sourceMode === 'REMOTE_UPLOAD'
                    ? ('Gửi ' + (data.validCount || 0) + ' video')
                    : ('Thêm ' + (data.validCount || 0) + ' tập vào hàng đợi');
            }
        }

        function checkPreUploadAvailability() {
            var browserOnline = typeof deps.isOnline === 'function'
                ? !!deps.isOnline()
                : (typeof navigator === 'undefined' || navigator.onLine !== false);
            if (!browserOnline) {
                var offRes = {
                    reachable: false,
                    validHealthPayload: false,
                    acceptingUploads: null,
                    protocolCompatible: null,
                    readinessState: 'UNAVAILABLE',
                    canProceed: false,
                    classification: 'BROWSER_OFFLINE',
                    shortLabel: 'Thiết bị đang ngoại tuyến',
                    observedHttpStatus: null
                };
                renderConnectivityProbeResult(offRes);
                return Promise.resolve({ ok: false, message: 'Thiết bị đang ngoại tuyến. Kiểm tra mạng rồi thử lại.' });
            }

            // Never reject solely on stale cached STORAGE_LOW / INCOMPATIBLE_VERSION — refresh on demand first!
            var needsFreshWorkerCheck = (state.workerObservedState === 'STORAGE_LOW'
                || state.workerObservedState === 'INCOMPATIBLE_VERSION')
                && !!workerHealthApi;
            var freshWorkerStep = needsFreshWorkerCheck
                ? refreshWorkerHealthOnDemand()
                : Promise.resolve(null);

            return freshWorkerStep.then(function () {
                if (state.workerObservedState === 'STORAGE_LOW') {
                    return { ok: false, message: 'Máy xử lý đang đầy đĩa — chưa thể nhận thêm video.' };
                }
                if (state.workerObservedState === 'INCOMPATIBLE_VERSION') {
                    return { ok: false, message: 'Phiên bản máy xử lý không tương thích — chưa thể gửi video.' };
                }
                var hasProbeFn = typeof deps.probeUploadConnectivity === 'function'
                    || (tusUploaderMod && typeof tusUploaderMod.probeUploadConnectivity === 'function');
                if (!uploadEndpointUrl && typeof deps.probeUploadConnectivity !== 'function') {
                    return { ok: true };
                }
                if (!hasProbeFn) {
                    return { ok: true };
                }
                return probeConnectivity({ refreshWorkerHealth: false }).then(function (probeRes) {
                    if (!probeRes) {
                        return {
                            ok: false,
                            message: 'Chưa xác minh được kết nối máy xử lý — chưa tạo phiên gửi. Vui lòng thử lại.'
                        };
                    }
                    var allowed = (typeof probeRes.canProceed === 'boolean')
                        ? probeRes.canProceed
                        : isProbeReadyForUpload(probeRes);
                    if (allowed) {
                        return { ok: true };
                    }
                    var detailSuffix = probeRes.observedHttpStatus ? (' (HTTP ' + probeRes.observedHttpStatus + ')') : '';
                    return {
                        ok: false,
                        message: (probeRes.shortLabel || 'Không kết nối được máy xử lý') + detailSuffix
                            + ' — chưa tạo phiên gửi.'
                    };
                });
            });
        }

        function submitConfirmedBatch() {
            if (state.submitting
                    || !state.lastPreview
                    || !state.reviewedPayload
                    || state.reviewedMappingVersion !== state.mappingVersion
                    || (state.lastPreview.validCount || 0) === 0) {
                return Promise.resolve(null);
            }
            var payload = JSON.parse(JSON.stringify(state.reviewedPayload));
            var isRemote = state.sourceMode === 'REMOTE_UPLOAD';
            var endpoint = isRemote
                ? (apiBase + '/upload-sessions')
                : (asyncIntakeEnabled ? (apiBase + '/submit-async') : (apiBase + '/submit'));

            state.submitting = true;
            if (confirmSubmitBtn) confirmSubmitBtn.disabled = true;
            showAlert('', '');

            var preflight = isRemote ? checkPreUploadAvailability() : Promise.resolve({ ok: true });
            return preflight.then(function (check) {
                if (!check || !check.ok) {
                    showAlert('error', (check && check.message) || 'Không kết nối được máy xử lý.');
                    return null;
                }
                return fetchFn(endpoint, {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: getCsrfHeaders(),
                    body: JSON.stringify(payload)
                }).then(function (resp) {
                    return resp.text().then(function (txt) {
                        var data = null;
                        try { data = txt ? JSON.parse(txt) : null; } catch (_) {}
                        if (!resp.ok || !data) {
                            showAlert('error', (data && data.message) || 'Không thể gửi danh sách vào hàng đợi.');
                            return null;
                        }
                        // Consume reviewed payload once accepted so the same confirmed batch cannot be submitted twice
                        state.reviewedPayload = null;
                        state.lastPreview = null;
                        if (isRemote || asyncIntakeEnabled) {
                            renderAsyncIntakeResult(data, isRemote);
                        } else {
                            renderSubmitResult(data);
                        }
                        return data;
                    });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi đợt xử lý. Bạn có thể nhấn gửi lại an toàn (không tạo trùng tác vụ).');
                return null;
            }).finally(function () {
                state.submitting = false;
                if (confirmSubmitBtn && state.lastPreview && state.reviewedPayload && state.reviewedMappingVersion === state.mappingVersion) {
                    confirmSubmitBtn.disabled = (state.lastPreview.validCount || 0) === 0;
                }
            });
        }

        function renderAsyncIntakeResult(data, isRemote) {
            if (!resultSection || !resultBody) return;
            if (previewSection) previewSection.style.display = 'none';
            resultSection.style.display = 'block';
            state.activeBatchId = data.batchId || null;
            state.intakeRowDomById = {};
            state.lastProgressRenderMsByIntakeId = {};
            state.uploadQueue = [];
            state.activeUploadCount = 0;
            state.intakeItems = (Array.isArray(data.items) ? data.items : []).map(function (raw) {
                var nested = raw && raw.intake ? raw.intake : null;
                return Object.assign({}, raw, {
                    intakeId: raw.intakeId || (nested && nested.intakeId) || null,
                    intakeStatus: raw.intakeStatus || (nested && nested.status) || null,
                    failureCode: raw.failureCode || (nested && nested.failureCode) || null,
                    originalFilename: raw.originalFilename || raw.sourceLabel || (nested && nested.originalFilename) || null,
                    relativePath: raw.relativePath || raw.sourceLabel || (nested && nested.sourceRelativePath) || null,
                    declaredSizeBytes: raw.declaredSizeBytes || (nested && nested.declaredSizeBytes) || 0,
                    sourceAction: raw.sourceAction || (nested && nested.sourceAction) || 'INITIAL_ATTACH'
                });
            });

            renderIntakeRows(isRemote, true);

            if (isRemote) {
                var fileByRowKey = {};
                state.deviceRows.forEach(function (r) {
                    if (r.file) fileByRowKey[r.rowKey] = r.file;
                });
                state.intakeItems.forEach(function (item) {
                    var file = fileByRowKey[item.rowKey];
                    if (item.intakeId && item.uploadCapability && file) {
                        enqueueBoundedTusUpload(item, file);
                    }
                });
            }
            scheduleIntakePoll(isRemote);
        }

        function hasActiveLocalTransfers() {
            return state.intakeItems.some(function (it) {
                if (!it || !it.intakeId) return false;
                if (DURABLY_RECEIVED_STATUSES[it.intakeStatus] || it.intakeStatus === 'CANCELLED' || it.intakeStatus === 'INTAKE_FAILED') {
                    return false;
                }
                var up = state.uploadProgressByIntakeId[it.intakeId];
                return !!(up && (up.state === 'QUEUED' || up.state === 'HASHING' || up.state === 'UPLOADING' || up.state === 'RETRYING'));
            });
        }

        function getCachedSha256ForFile(intakeId, file) {
            var entry = intakeId ? state.cachedSha256ByIntakeId[intakeId] : null;
            if (!entry || !file) return null;
            if (entry.fileName === file.name && entry.fileSize === file.size && entry.fileLastModified === file.lastModified) {
                return entry.sha256Hex;
            }
            return null;
        }

        function storeCachedSha256ForFile(intakeId, file, sha256Hex) {
            if (!intakeId || !file || !sha256Hex) return;
            state.cachedSha256ByIntakeId[intakeId] = {
                sha256Hex: sha256Hex,
                fileName: file.name,
                fileSize: file.size,
                fileLastModified: file.lastModified
            };
        }

        function fetchFreshUploadToken(intakeId) {
            return fetchFn(apiBase + '/upload-sessions/' + encodeURIComponent(intakeId) + '/refresh-token', {
                method: 'POST',
                credentials: 'same-origin',
                headers: getCsrfHeaders()
            }).then(function (r) {
                var ct = (r.headers && typeof r.headers.get === 'function') ? String(r.headers.get('content-type') || '') : 'application/json';
                return r.text().then(function (txt) {
                    var parsed = null;
                    if (txt && (ct.indexOf('json') >= 0 || txt.trim().charAt(0) === '{')) {
                        try { parsed = JSON.parse(txt); } catch (_) {}
                    }
                    if (r.status === 401 || r.status === 403 || (r.ok && !parsed)) {
                        var sessErr = new Error('Phiên đăng nhập quản trị đã hết hạn. Đăng nhập lại ở tab mới rồi bấm "Tiếp tục" (không cần chọn lại tệp).');
                        sessErr.fatal = true;
                        sessErr.code = 'SESSION_EXPIRED';
                        throw sessErr;
                    }
                    if (!r.ok || !parsed || !parsed.bearerToken) {
                        var apiErr = new Error((parsed && parsed.message) || ('Không thể làm mới mã xác thực tải lên (HTTP ' + r.status + ').'));
                        apiErr.fatal = r.status >= 400 && r.status < 500 && r.status !== 429;
                        throw apiErr;
                    }
                    return parsed;
                });
            });
        }

        function enqueueBoundedTusUpload(item, file) {
            if (!item || !item.intakeId || !file) return;
            state.uploadProgressByIntakeId[item.intakeId] = {
                state: 'QUEUED',
                uploadedBytes: (item.uploadCapability && item.uploadCapability.currentOffsetBytes) || 0,
                totalBytes: file.size,
                percent: 0,
                file: file
            };
            updateSingleIntakeRowInPlace(item, true);
            state.uploadQueue.push({ item: item, file: file });
            drainUploadQueue();
        }

        function drainUploadQueue() {
            while (state.activeUploadCount < MAX_CONCURRENT_CLIENT_UPLOADS && state.uploadQueue.length > 0) {
                var next = state.uploadQueue.shift();
                state.activeUploadCount += 1;
                runBoundedTusUploadItem(next.item, next.file).finally(function () {
                    state.activeUploadCount = Math.max(0, state.activeUploadCount - 1);
                    drainUploadQueue();
                });
            }
        }

        function acquireSequentialHashSlot(workFn) {
            var run = state.hashLockPromise.then(workFn, workFn);
            state.hashLockPromise = run.then(function () {}, function () {});
            return run;
        }

        function runBoundedTusUploadItem(item, file) {
            if (!item || !item.intakeId || state.abortedIntakes[item.intakeId]) {
                return Promise.resolve(null);
            }
            var existingCached = getCachedSha256ForFile(item.intakeId, file);
            if (existingCached) {
                return startTusUploadForItem(item, file, existingCached);
            }
            // Enforce maximum 1 concurrent client-side SHA-256 hashing operation via Web Worker when supported,
            // releasing the hash lock BEFORE network transfer so up to 2 uploads transfer concurrently.
            var hasWorkerHasher = tusUploaderMod && typeof tusUploaderMod.computeSha256WithOptionalWebWorker === 'function';
            var hasMainHasher = tusUploaderMod && typeof tusUploaderMod.computeStreamingFullFileSha256Hex === 'function';
            if (!hasWorkerHasher && !hasMainHasher) {
                return startTusUploadForItem(item, file, null);
            }
            var isAbortedFn = function () { return !!state.abortedIntakes[item.intakeId]; };
            return acquireSequentialHashSlot(function () {
                if (isAbortedFn()) {
                    return Promise.resolve(null);
                }
                var rechecked = getCachedSha256ForFile(item.intakeId, file);
                if (rechecked) {
                    return Promise.resolve(rechecked);
                }
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'HASHING',
                    hashedBytes: 0,
                    totalBytes: file.size,
                    percent: 0,
                    file: file
                };
                updateSingleIntakeRowInPlace(item, true, false);
                var onHashProgress = function (hashedBytes, totalBytes) {
                    if (isAbortedFn()) return;
                    var hashPct = totalBytes > 0 ? Math.min(100, Math.round((hashedBytes * 100) / totalBytes)) : 100;
                    state.uploadProgressByIntakeId[item.intakeId] = {
                        state: 'HASHING',
                        hashedBytes: hashedBytes,
                        totalBytes: totalBytes,
                        percent: hashPct,
                        file: file
                    };
                    updateSingleIntakeRowInPlace(item, true, true);
                };
                var hashPromise = hasWorkerHasher
                    ? tusUploaderMod.computeSha256WithOptionalWebWorker(file, onHashProgress, isAbortedFn, true, deps.Worker)
                    : tusUploaderMod.computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn);
                return hashPromise.then(function (sha256Hex) {
                    if (sha256Hex && !isAbortedFn()) {
                        storeCachedSha256ForFile(item.intakeId, file, sha256Hex);
                    }
                    return isAbortedFn() ? null : sha256Hex;
                });
            }).then(function (sha256Hex) {
                if (!sha256Hex || isAbortedFn()) {
                    return null;
                }
                return startTusUploadForItem(item, file, sha256Hex);
            }).catch(function (err) {
                if (isAbortedFn()) {
                    return null;
                }
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'INTERRUPTED',
                    shortLabel: 'Không thể kiểm tra tệp',
                    error: sanitizeErrorText((err && err.message) || 'Không thể tính mã SHA-256 tệp gốc.'),
                    file: file
                };
                updateSingleIntakeRowInPlace(item, true, false);
                return null;
            });
        }

        function startTusUploadForItem(item, file, cachedSha256Hex) {
            if (!item || !item.intakeId || state.abortedIntakes[item.intakeId]) {
                return Promise.resolve(null);
            }
            if (!tusUploaderMod || typeof tusUploaderMod.createTusUploadTask !== 'function') {
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'INTERRUPTED',
                    shortLabel: 'Trình gửi chưa sẵn sàng',
                    error: 'Trình tải lên resumable chưa sẵn sàng.',
                    file: file
                };
                updateSingleIntakeRowInPlace(item, true);
                return Promise.resolve(null);
            }
            var uploader = tusUploaderMod.createTusUploadTask({
                file: file,
                cachedSha256Hex: cachedSha256Hex || getCachedSha256ForFile(item.intakeId, file),
                Worker: deps.Worker,
                capability: {
                    intakeId: item.intakeId,
                    uploadEndpointUrl: item.uploadCapability.uploadEndpointUrl || item.uploadCapability.uploadEndpointBaseUrl,
                    bearerToken: item.uploadCapability.bearerToken || item.uploadCapability.uploadToken || item.uploadCapability.token,
                    tokenExpiresAt: item.uploadCapability.tokenExpiresAt || null,
                    chunkSizeBytes: item.uploadCapability.chunkSizeBytes || chunkSizeBytes,
                    currentOffsetBytes: item.uploadCapability.currentOffsetBytes || 0
                },
                fetch: fetchFn,
                onRefreshToken: function () {
                    return fetchFreshUploadToken(item.intakeId).then(function (cap) {
                        item.uploadCapability = cap;
                        return cap;
                    });
                },
                onProgress: function (p) {
                    if (state.abortedIntakes[item.intakeId]) return;
                    if (p.contentSha256) {
                        storeCachedSha256ForFile(item.intakeId, file, p.contentSha256);
                    }
                    if (p.state === 'HASHING_SOURCE') {
                        state.uploadProgressByIntakeId[item.intakeId] = {
                            state: 'HASHING',
                            hashedBytes: p.hashedBytes || 0,
                            totalBytes: p.totalBytes || file.size,
                            percent: p.percent || 0,
                            file: file
                        };
                        updateSingleIntakeRowInPlace(item, true, true);
                        return;
                    }
                    if (p.state === 'WAITING_RETRY') {
                        state.uploadProgressByIntakeId[item.intakeId] = {
                            state: 'RETRYING',
                            uploadedBytes: p.uploadedBytes || 0,
                            totalBytes: p.totalBytes || file.size,
                            percent: p.percent || 0,
                            retryAttempt: p.retryAttempt || 1,
                            maxRetries: p.maxRetries || 8,
                            retryReason: p.retryReason || 'Đang kết nối lại',
                            retryCode: p.retryCode || null,
                            retryDetail: p.retryDetail || null,
                            observedHttpStatus: typeof p.observedHttpStatus === 'number' ? p.observedHttpStatus : null,
                            file: file
                        };
                        updateSingleIntakeRowInPlace(item, true, false);
                        return;
                    }
                    state.uploadProgressByIntakeId[item.intakeId] = {
                        state: p.state === 'SOURCE_RECEIVED' ? 'COMPLETED' : 'UPLOADING',
                        uploadedBytes: p.uploadedBytes,
                        totalBytes: p.totalBytes,
                        percent: p.percent,
                        bytesPerSecond: p.speedBytesPerSec,
                        file: file
                    };
                    if (p.state === 'SOURCE_RECEIVED') {
                        item.intakeStatus = 'SOURCE_RECEIVED';
                    }
                    updateSingleIntakeRowInPlace(item, true, p.state !== 'SOURCE_RECEIVED');
                }
            });
            state.uploadControllers[item.intakeId] = uploader;
            return uploader.start().then(function (res) {
                if (state.abortedIntakes[item.intakeId]) return res;
                if (res && res.contentSha256) {
                    storeCachedSha256ForFile(item.intakeId, file, res.contentSha256);
                }
                if (res && res.completed) {
                    state.uploadProgressByIntakeId[item.intakeId] = {
                        state: 'COMPLETED',
                        uploadedBytes: file.size,
                        totalBytes: file.size,
                        percent: 100,
                        file: file
                    };
                    item.intakeStatus = 'SOURCE_RECEIVED';
                    updateSingleIntakeRowInPlace(item, true, false);
                }
                return res;
            }).catch(function (err) {
                if (state.abortedIntakes[item.intakeId]) return null;
                var classified = (tusUploaderMod && typeof tusUploaderMod.classifyUploadError === 'function')
                    ? tusUploaderMod.classifyUploadError(err, err && err.status, err && err.message)
                    : null;
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'INTERRUPTED',
                    shortLabel: classified ? classified.shortLabel : 'Gián đoạn khi gửi',
                    error: sanitizeErrorText((err && err.message) || (classified && classified.detail) || 'Gián đoạn kết nối khi gửi video.'),
                    code: (classified && classified.code) || (err && err.code) || null,
                    detail: classified ? classified.detail : null,
                    observedHttpStatus: classified ? classified.observedHttpStatus : (err && err.status ? err.status : null),
                    file: file
                };
                updateSingleIntakeRowInPlace(item, true, false);
                return null;
            });
        }

        function cancelRemoteIntake(item) {
            if (!item || !item.intakeId) return Promise.resolve(null);
            var id = item.intakeId;
            state.abortedIntakes[id] = true;
            state.uploadQueue = state.uploadQueue.filter(function (entry) {
                return !entry || !entry.item || entry.item.intakeId !== id;
            });
            var ctrl = state.uploadControllers[id];
            var deletePromise = (ctrl && typeof ctrl.cancelAndDelete === 'function')
                ? Promise.resolve(ctrl.cancelAndDelete()).catch(function () {})
                : Promise.resolve();
            delete state.uploadControllers[id];
            item.intakeStatus = 'CANCELLED';
            state.uploadProgressByIntakeId[id] = { state: 'CANCELLED' };
            updateSingleIntakeRowInPlace(item, true, false);

            return deletePromise.then(function () {
                return fetchFn(apiBase + '/intakes/' + encodeURIComponent(id) + '/cancel', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: getCsrfHeaders()
                }).catch(function () { return null; });
            });
        }

        function updateUploadBanners(isRemote) {
            var acceptedItems = state.intakeItems.filter(function (it) {
                return (it.status === 'ACCEPTED' || it.status === 'ALREADY_QUEUED' || !!it.intakeId)
                    && it.intakeStatus !== 'CANCELLED';
            });
            var allDurablyReceived = acceptedItems.length > 0 && acceptedItems.every(function (it) {
                if (!isRemote) return true;
                var up = state.uploadProgressByIntakeId[it.intakeId];
                return (up && up.state === 'COMPLETED') || !!DURABLY_RECEIVED_STATUSES[it.intakeStatus];
            });

            if (detachedBanner) {
                if (allDurablyReceived) {
                    detachedBanner.style.display = 'block';
                    detachedBanner.textContent = isRemote
                        ? 'Máy xử lý đã nhận đủ video. Bạn có thể đóng trang; đóng gói HLS sẽ tiếp tục ở nền.'
                        : 'Đã thêm các tập vào hàng đợi. Bạn có thể đóng trình duyệt. Hệ thống sẽ tiếp tục xử lý tự động.';
                } else {
                    detachedBanner.style.display = 'none';
                }
            }
            if (workerRuntimeNote) {
                workerRuntimeNote.textContent = isRemote
                    ? (allDurablyReceived
                        ? 'Video đã lưu an toàn trên máy xử lý. Mở Hàng đợi để theo dõi tiến độ HLS.'
                        : 'Có thể dùng tab khác. Không đóng trang này trong lúc gửi video.')
                    : 'Đóng trình duyệt không hủy tác vụ; máy chạy Worker cần mở nguồn để xử lý HLS.';
            }
        }

        function appendTechDetails(parent, summaryLines) {
            var valid = (Array.isArray(summaryLines) ? summaryLines : []).filter(Boolean);
            if (valid.length === 0) return;
            var diag = doc.createElement('details');
            diag.className = 'kl-disclosure kl-op-details';
            diag.style.marginTop = '4px';
            var sum = doc.createElement('summary');
            sum.style.fontSize = '11px';
            sum.textContent = 'Chi tiết kỹ thuật';
            var body = doc.createElement('div');
            body.className = 'hls-subtext kl-tabular';
            body.style.paddingTop = '3px';
            body.textContent = valid.join(' · ');
            diag.appendChild(sum);
            diag.appendChild(body);
            parent.appendChild(diag);
        }

        function populateIntakeRowCells(rowDom, it, isRemote) {
            var up = it.intakeId ? state.uploadProgressByIntakeId[it.intakeId] : null;
            var meta = INTAKE_STATUS_META[it.intakeStatus] || (
                (it.status === 'ACCEPTED' || it.status === 'ALREADY_QUEUED')
                    ? { text: 'Đang chuẩn bị', dot: 'neutral' }
                    : { text: 'Cần xử lý', dot: 'danger' }
            );
            if (it.intakeStatus === 'CANCELLED' || (up && up.state === 'CANCELLED')) {
                meta = { text: 'Đã hủy', dot: 'neutral' };
            } else if (it.intakeStatus === 'INTAKE_FAILED') {
                meta = { text: 'Cần xử lý', dot: 'danger' };
            } else if (it.intakeStatus === 'PACKAGING_JOB_CREATED') {
                meta = { text: 'Đã vào hàng đợi', dot: 'success' };
            } else if (it.intakeStatus === 'SOURCE_RECEIVED'
                    || it.intakeStatus === 'VALIDATING_SOURCE'
                    || it.intakeStatus === 'SOURCE_VERIFIED') {
                meta = { text: 'Đã tiếp nhận', dot: 'active' };
            } else if (it.intakeStatus === 'READY_FOR_PACKAGING') {
                meta = { text: 'Chờ máy xử lý', dot: 'neutral' };
            } else if (isRemote && up) {
                if (up.state === 'QUEUED') meta = { text: 'Chờ lượt', dot: 'neutral' };
                else if (up.state === 'HASHING') meta = { text: 'Đang chuẩn bị', dot: 'active' };
                else if (up.state === 'UPLOADING') meta = { text: 'Đang gửi', dot: 'active' };
                else if (up.state === 'RETRYING') meta = { text: 'Đang kết nối lại', dot: 'warning' };
                else if (up.state === 'INTERRUPTED') meta = { text: 'Cần xử lý', dot: 'danger' };
                else if (up.state === 'NEEDS_FILE_RESELECT') meta = { text: 'Chọn lại video', dot: 'warning' };
                else if (up.state === 'COMPLETED') meta = { text: 'Đã tiếp nhận', dot: 'active' };
            }
            rowDom.dot.className = 'kl-dot is-' + meta.dot;
            rowDom.statusTxt.textContent = meta.text;

            var tdProg = rowDom.tdProg;
            var tdAct = rowDom.tdAct;
            tdProg.replaceChildren();
            tdAct.replaceChildren();

            if (it.intakeStatus === 'CANCELLED' || (up && up.state === 'CANCELLED')) {
                tdProg.textContent = 'Đã hủy';
                return;
            }
            if (it.intakeStatus === 'INTAKE_FAILED') {
                var failSpan = doc.createElement('div');
                failSpan.style.color = '#9f1239';
                failSpan.textContent = formatHumanIntakeError(it.failureCode, it.message);
                tdProg.appendChild(failSpan);
                appendTechDetails(tdProg, [
                    it.failureCode ? ('Mã: ' + it.failureCode) : '',
                    it.message ? sanitizeErrorText(it.message) : ''
                ]);
                if (it.episodeAdminUrl) {
                    var epLinkFail = doc.createElement('a');
                    epLinkFail.className = 'kl-text-action is-muted';
                    epLinkFail.setAttribute('href', it.episodeAdminUrl);
                    epLinkFail.textContent = 'Mở tập';
                    tdAct.appendChild(epLinkFail);
                }
                return;
            }
            if (it.intakeStatus === 'PACKAGING_JOB_CREATED') {
                tdProg.textContent = it.packagingJobId
                    ? 'Đóng gói HLS đang chạy ở nền'
                    : 'Đã liên kết lại cùng tệp nguồn';
                var qLinkDone = doc.createElement('a');
                qLinkDone.className = 'kl-text-action';
                qLinkDone.setAttribute('href', opsUrl);
                qLinkDone.setAttribute('target', '_blank');
                qLinkDone.setAttribute('rel', 'noopener');
                qLinkDone.textContent = 'Hàng đợi ↗';
                tdAct.appendChild(qLinkDone);
                return;
            }
            if (isRemote && up) {
                if (up.state === 'QUEUED') {
                    tdProg.textContent = 'Chờ lượt gửi';
                } else if (up.state === 'HASHING') {
                    var hashLine = doc.createElement('div');
                    hashLine.className = 'kl-tabular';
                    hashLine.textContent = 'Kiểm tra tệp · ' + up.percent + '%';
                    tdProg.appendChild(hashLine);
                    var hashTrack = doc.createElement('div');
                    hashTrack.className = 'kl-progress-track';
                    hashTrack.style.marginTop = '4px';
                    var hashFill = doc.createElement('div');
                    hashFill.className = 'kl-progress-fill is-neutral';
                    hashFill.style.width = Math.max(0, Math.min(100, up.percent)) + '%';
                    hashTrack.appendChild(hashFill);
                    tdProg.appendChild(hashTrack);
                } else if (up.state === 'UPLOADING') {
                    var line = doc.createElement('div');
                    line.className = 'kl-tabular';
                    var spd = formatSpeed(up.bytesPerSecond);
                    line.textContent = up.percent + '% · ' + formatBytes(up.uploadedBytes) + ' / ' + formatBytes(up.totalBytes) + (spd ? (' · ' + spd) : '');
                    tdProg.appendChild(line);
                    var track = doc.createElement('div');
                    track.className = 'kl-progress-track';
                    track.style.marginTop = '4px';
                    var fill = doc.createElement('div');
                    fill.className = 'kl-progress-fill';
                    fill.style.width = Math.max(0, Math.min(100, up.percent)) + '%';
                    track.appendChild(fill);
                    tdProg.appendChild(track);
                } else if (up.state === 'RETRYING') {
                    var retryLine = doc.createElement('div');
                    retryLine.className = 'kl-tabular';
                    retryLine.style.color = '#9a3412';
                    retryLine.textContent = (up.retryReason || 'Đang kết nối lại') + ' · ' + (up.percent || 0) + '% đã lưu';
                    tdProg.appendChild(retryLine);
                    appendTechDetails(tdProg, [
                        'Lần thử ' + (up.retryAttempt || 1) + '/' + (up.maxRetries || 8),
                        up.observedHttpStatus ? ('HTTP ' + up.observedHttpStatus) : '',
                        up.retryCode ? ('Mã: ' + up.retryCode) : '',
                        up.retryDetail ? sanitizeErrorText(up.retryDetail) : ''
                    ]);
                } else if (up.state === 'COMPLETED') {
                    tdProg.textContent = 'Đã gửi 100% (' + formatBytes(up.totalBytes) + ') · Đang xác minh ở nền';
                    var qLinkRecv = doc.createElement('a');
                    qLinkRecv.className = 'kl-text-action';
                    qLinkRecv.setAttribute('href', opsUrl);
                    qLinkRecv.setAttribute('target', '_blank');
                    qLinkRecv.setAttribute('rel', 'noopener');
                    qLinkRecv.textContent = 'Hàng đợi ↗';
                    tdAct.appendChild(qLinkRecv);
                    return;
                } else if (up.state === 'INTERRUPTED') {
                    var errDiv = doc.createElement('div');
                    errDiv.style.color = '#9f1239';
                    errDiv.textContent = up.shortLabel || sanitizeErrorText(up.error) || 'Gián đoạn khi gửi';
                    tdProg.appendChild(errDiv);
                    appendTechDetails(tdProg, [
                        up.observedHttpStatus ? ('HTTP ' + up.observedHttpStatus) : '',
                        up.code ? ('Mã: ' + up.code) : '',
                        up.detail && up.detail !== up.shortLabel ? sanitizeErrorText(up.detail) : (up.error && up.error !== up.shortLabel ? sanitizeErrorText(up.error) : '')
                    ]);
                    var resumeBtn = doc.createElement('button');
                    resumeBtn.type = 'button';
                    resumeBtn.className = 'kl-op-action-primary';
                    resumeBtn.textContent = up.file ? 'Thử lại' : 'Chọn lại video';
                    resumeBtn.addEventListener('click', function () {
                        if (up.file) {
                            resumeIntakeWithFile(it, up.file);
                        } else {
                            promptReselectFileForResume(it);
                        }
                    });
                    tdAct.appendChild(resumeBtn);
                } else if (up.state === 'NEEDS_FILE_RESELECT') {
                    var resumeInfo = doc.createElement('div');
                    resumeInfo.className = 'kl-tabular';
                    resumeInfo.textContent = (up.percent || 0) + '% đã lưu (' + formatBytes(up.uploadedBytes || 0)
                        + ' / ' + formatBytes(up.totalBytes || 0) + ')';
                    tdProg.appendChild(resumeInfo);
                    var pickBtn = doc.createElement('button');
                    pickBtn.type = 'button';
                    pickBtn.className = 'kl-op-action-primary';
                    pickBtn.textContent = 'Chọn lại video';
                    pickBtn.addEventListener('click', function () {
                        promptReselectFileForResume(it);
                    });
                    tdAct.appendChild(pickBtn);
                } else {
                    tdProg.textContent = sanitizeErrorText(up.error || it.message || '');
                }

                if (it.intakeId && up.state !== 'COMPLETED') {
                    var cancelBtn = doc.createElement('button');
                    cancelBtn.type = 'button';
                    cancelBtn.className = 'kl-text-action is-danger';
                    cancelBtn.textContent = 'Hủy';
                    cancelBtn.addEventListener('click', function () {
                        cancelRemoteIntake(it);
                    });
                    tdAct.appendChild(cancelBtn);
                }
            } else {
                tdProg.textContent = sanitizeErrorText(it.message || '');
                if (it.episodeAdminUrl) {
                    var epLink = doc.createElement('a');
                    epLink.className = 'kl-text-action is-muted';
                    epLink.setAttribute('href', it.episodeAdminUrl);
                    epLink.textContent = 'Mở tập';
                    tdAct.appendChild(epLink);
                }
            }
        }

        function updateSingleIntakeRowInPlace(it, isRemote, throttle) {
            if (!resultBody || !it) return;
            var key = it.intakeId || it.rowKey || it.relativePath;
            var rowDom = key ? state.intakeRowDomById[key] : null;
            if (!rowDom) {
                renderIntakeRows(isRemote, true);
                return;
            }
            if (throttle) {
                var nowMs = Date.now();
                var prevMs = state.lastProgressRenderMsByIntakeId[key] || 0;
                if ((nowMs - prevMs) < PROGRESS_RENDER_THROTTLE_MS) {
                    return;
                }
                state.lastProgressRenderMsByIntakeId[key] = nowMs;
            }
            populateIntakeRowCells(rowDom, it, isRemote);
            updateUploadBanners(isRemote);
        }

        function renderIntakeRows(isRemote, forceRebuild) {
            if (!resultBody) return;
            updateUploadBanners(isRemote);

            var needsRebuild = !!forceRebuild || Object.keys(state.intakeRowDomById).length !== state.intakeItems.length;
            if (!needsRebuild) {
                state.intakeItems.forEach(function (it, idx) {
                    var key = it.intakeId || it.rowKey || ('idx-' + idx);
                    var rowDom = state.intakeRowDomById[key];
                    if (rowDom) {
                        populateIntakeRowCells(rowDom, it, isRemote);
                    }
                });
                return;
            }

            resultBody.replaceChildren();
            state.intakeRowDomById = {};
            state.intakeItems.forEach(function (it, idx) {
                var key = it.intakeId || it.rowKey || ('idx-' + idx);
                var tr = doc.createElement('tr');
                if (typeof tr.setAttribute === 'function') {
                    tr.setAttribute('data-intake-row', key);
                }

                // Col 1: Episode + subtle filename
                var tdEp = doc.createElement('td');
                var epDiv = doc.createElement('div');
                epDiv.style.fontWeight = '600';
                if (it.episodeAdminUrl) {
                    var a = doc.createElement('a');
                    a.setAttribute('href', it.episodeAdminUrl);
                    a.textContent = it.entryTitle || 'Mở tập';
                    epDiv.appendChild(a);
                } else {
                    epDiv.textContent = it.entryTitle || '—';
                }
                tdEp.appendChild(epDiv);
                var fn = doc.createElement('span');
                fn.className = 'kl-filename-truncate hls-subtext';
                fn.setAttribute('title', it.relativePath || it.originalFilename || '');
                fn.textContent = it.relativePath || it.originalFilename || '—';
                tdEp.appendChild(fn);

                // Col 2: Status
                var tdStatus = doc.createElement('td');
                var st = doc.createElement('span');
                st.className = 'kl-status';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot is-neutral';
                var txt = doc.createElement('span');
                st.appendChild(dot);
                st.appendChild(txt);
                tdStatus.appendChild(st);

                // Col 3: Progress / Details
                var tdProg = doc.createElement('td');

                // Col 4: Actions
                var tdAct = doc.createElement('td');
                tdAct.style.textAlign = 'right';
                var actWrap = doc.createElement('div');
                actWrap.style.display = 'inline-flex';
                actWrap.style.alignItems = 'center';
                actWrap.style.justifyContent = 'flex-end';
                actWrap.style.gap = '8px';
                actWrap.style.flexWrap = 'wrap';
                tdAct.appendChild(actWrap);

                tr.appendChild(tdEp);
                tr.appendChild(tdStatus);
                tr.appendChild(tdProg);
                tr.appendChild(tdAct);
                resultBody.appendChild(tr);

                var rowDom = { tr: tr, dot: dot, statusTxt: txt, tdProg: tdProg, tdAct: actWrap };
                state.intakeRowDomById[key] = rowDom;
                populateIntakeRowCells(rowDom, it, isRemote);
            });
        }

        function promptReselectFileForResume(item) {
            var input = doc.createElement('input');
            input.type = 'file';
            input.accept = 'video/mp4,.mp4';
            input.addEventListener('change', function () {
                var selected = input.files && input.files[0];
                if (selected) {
                    resumeIntakeWithFile(item, selected);
                }
            });
            if (typeof input.click === 'function') {
                input.click();
            }
        }

        function resumeIntakeWithFile(item, file) {
            if (!item || !item.intakeId || !file) {
                return Promise.resolve(null);
            }
            if (item.declaredSizeBytes && Number(file.size) !== Number(item.declaredSizeBytes)) {
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'INTERRUPTED',
                    error: 'Dung lượng tệp vừa chọn (' + formatBytes(file.size) + ') không khớp tệp gốc (' + formatBytes(item.declaredSizeBytes) + ').'
                };
                updateSingleIntakeRowInPlace(item, true, false);
                return Promise.resolve(null);
            }
            return fetchFreshUploadToken(item.intakeId).then(function (cap) {
                item.uploadCapability = cap;
                enqueueBoundedTusUpload(item, file);
                scheduleIntakePoll(true);
                return cap;
            }).catch(function (err) {
                state.uploadProgressByIntakeId[item.intakeId] = {
                    state: 'INTERRUPTED',
                    error: sanitizeErrorText((err && err.message) || 'Lỗi mạng khi làm mới phiên tải lên.'),
                    file: file
                };
                updateSingleIntakeRowInPlace(item, true, false);
                return null;
            });
        }

        function loadResumableIntakes() {
            if (!remoteUploadEnabled || !resultSection || !resultBody) {
                return Promise.resolve([]);
            }
            return fetchFn(apiBase + '/intakes', {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                if (!resp.ok) return [];
                return resp.json();
            }).then(function (list) {
                if (!Array.isArray(list) || list.length === 0) return [];
                var resumable = list.filter(function (row) {
                    var actorMatches = !currentActor
                        || !row.actorPrincipal
                        || String(row.actorPrincipal).trim() === currentActor;
                    return row
                        && actorMatches
                        && row.sourceMode === 'REMOTE_UPLOAD'
                        && (row.status === 'WAITING_FOR_TRANSFER' || row.status === 'RECEIVING_SOURCE');
                });
                if (resumable.length === 0) return [];
                state.activeBatchId = resumable[0].batchId || null;
                state.intakeItems = resumable.map(function (row) {
                    var pct = row.declaredSizeBytes > 0
                        ? Math.min(100, Math.round(((row.uploadedOffsetBytes || 0) * 100) / row.declaredSizeBytes))
                        : 0;
                    state.uploadProgressByIntakeId[row.intakeId] = {
                        state: 'NEEDS_FILE_RESELECT',
                        uploadedBytes: row.uploadedOffsetBytes || 0,
                        totalBytes: row.declaredSizeBytes || 0,
                        percent: pct
                    };
                    return {
                        intakeId: row.intakeId,
                        batchId: row.batchId,
                        originalFilename: row.originalFilename,
                        relativePath: row.originalFilename,
                        entryTitle: row.targetLabel || (row.episodeNumber ? ('Tập ' + row.episodeNumber) : '—'),
                        declaredSizeBytes: row.declaredSizeBytes || 0,
                        intakeStatus: row.status,
                        status: 'ACCEPTED',
                        message: 'Trình duyệt cần chọn lại đúng tệp MP4 gốc để tiếp tục từ vị trí đã lưu.'
                    };
                });
                resultSection.style.display = 'block';
                renderIntakeRows(true);
                return resumable;
            }).catch(function () {
                return [];
            });
        }

        function stopIntakePoll() {
            if (state.intakePollTimer) {
                clearTimeoutFn(state.intakePollTimer);
                state.intakePollTimer = null;
            }
        }

        function scheduleIntakePoll(isRemote) {
            stopIntakePoll();
            state.lastPollIsRemote = !!isRemote;
            if (!state.activeBatchId) return;
            if (doc.hidden) return; // Pause status polling when hidden (uploads continue uninterrupted!)
            if (state.intakePollErrors >= MAX_INTAKE_POLL_ERRORS) return;
            var hasPending = state.intakeItems.some(function (it) {
                return it.intakeId && it.intakeStatus !== 'PACKAGING_JOB_CREATED'
                    && it.intakeStatus !== 'INTAKE_FAILED'
                    && it.intakeStatus !== 'CANCELLED';
            });
            if (!hasPending) return;
            var delayMs = INTAKE_POLL_SCHEDULE_MS[Math.min(state.intakePollAttempts, INTAKE_POLL_SCHEDULE_MS.length - 1)];
            state.intakePollTimer = setTimeoutFn(function () {
                state.intakePollTimer = null;
                state.intakePollAttempts += 1;
                var mySeq = ++state.intakePollSeq;
                fetchFn(apiBase + '/intakes?batchId=' + encodeURIComponent(state.activeBatchId), {
                    method: 'GET',
                    credentials: 'same-origin',
                    headers: { 'Accept': 'application/json' }
                }).then(function (r) { return r.ok ? r.json() : null; }).then(function (list) {
                    if (mySeq < state.latestIntakePollSeq) return;
                    state.latestIntakePollSeq = mySeq;
                    if (Array.isArray(list)) {
                        state.intakePollErrors = 0;
                        var byId = {};
                        list.forEach(function (row) { byId[row.intakeId] = row; });
                        state.intakeItems.forEach(function (it) {
                            var live = it.intakeId ? byId[it.intakeId] : null;
                            if (live) {
                                it.intakeStatus = live.status;
                                it.failureCode = live.failureCode || it.failureCode;
                                it.packagingJobId = live.packagingJobId || it.packagingJobId;
                                if (live.failureReason) it.message = live.failureReason;
                            }
                        });
                        renderIntakeRows(isRemote, false);
                    } else {
                        state.intakePollErrors += 1;
                    }
                    scheduleIntakePoll(isRemote);
                }).catch(function () {
                    state.intakePollErrors += 1;
                    scheduleIntakePoll(isRemote);
                });
            }, delayMs);
        }

        function renderSubmitResult(data) {
            if (!resultSection || !resultBody) return;
            resultSection.style.display = 'block';
            var queuedTotal = (data.acceptedCount || 0) + (data.alreadyQueuedCount || 0);
            if (detachedBanner) {
                if (queuedTotal > 0) {
                    detachedBanner.style.display = 'block';
                    detachedBanner.textContent = 'Đã thêm các tập vào hàng đợi. Bạn có thể đóng trình duyệt. Hệ thống sẽ tiếp tục xử lý tự động.';
                } else {
                    detachedBanner.style.display = 'none';
                }
            }
            if (workerRuntimeNote) {
                workerRuntimeNote.textContent = 'Lưu ý vận hành cục bộ: đóng trình duyệt hoặc đăng xuất không hủy tác vụ, nhưng máy tính đang chạy ứng dụng/Worker cục bộ vẫn cần mở nguồn để tiếp tục mã hóa và tải lên R2.';
            }
            resultBody.replaceChildren();
            (Array.isArray(data.items) ? data.items : []).forEach(function (it) {
                var tr = doc.createElement('tr');
                var tdEp = doc.createElement('td');
                var epDiv = doc.createElement('div');
                epDiv.style.fontWeight = '600';
                epDiv.textContent = it.entryTitle || '—';
                tdEp.appendChild(epDiv);
                var fnSpan = doc.createElement('span');
                fnSpan.className = 'kl-filename-truncate hls-subtext';
                fnSpan.textContent = it.relativePath || '—';
                tdEp.appendChild(fnSpan);

                var tdStatus = doc.createElement('td');
                var st = doc.createElement('span');
                st.className = 'kl-status';
                var ok = it.status === 'ACCEPTED' || it.status === 'ALREADY_QUEUED';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot ' + (ok ? 'is-success' : 'is-danger');
                var statusLabels = {
                    ACCEPTED: 'Đã vào hàng đợi',
                    ALREADY_QUEUED: 'Đã trong hàng đợi',
                    REPLACEMENT_CONFIRMATION_REQUIRED: 'Cần xác nhận',
                    VALIDATION_FAILED: 'Không hợp lệ',
                    SOURCE_UNAVAILABLE: 'Không có nguồn',
                    CONFLICTING_ACTIVE_JOB: 'Đang xử lý',
                    FAILED: 'Cần xử lý'
                };
                var txt = doc.createElement('span');
                txt.textContent = statusLabels[it.status] || it.status;
                st.appendChild(dot);
                st.appendChild(txt);
                tdStatus.appendChild(st);

                var tdProg = doc.createElement('td');
                tdProg.textContent = it.message || '';

                var tdAct = doc.createElement('td');
                tdAct.style.textAlign = 'right';
                if (it.episodeAdminUrl) {
                    var a = doc.createElement('a');
                    a.className = 'kl-text-action is-muted';
                    a.setAttribute('href', it.episodeAdminUrl);
                    a.textContent = 'Mở tập';
                    tdAct.appendChild(a);
                }

                tr.appendChild(tdEp);
                tr.appendChild(tdStatus);
                tr.appendChild(tdProg);
                tr.appendChild(tdAct);
                resultBody.appendChild(tr);
            });
        }

        if (helpToggle && helpBody) {
            helpToggle.addEventListener('click', function () {
                var willShow = helpBody.hidden;
                helpBody.hidden = !willShow;
                helpToggle.setAttribute('aria-expanded', willShow ? 'true' : 'false');
            });
        }
        if (modeWorkerRadio) {
            modeWorkerRadio.addEventListener('change', function () {
                if (modeWorkerRadio.checked) switchSourceMode('WORKER_LIBRARY');
            });
        }
        if (modeDeviceRadio) {
            modeDeviceRadio.addEventListener('change', function () {
                if (modeDeviceRadio.checked) switchSourceMode('REMOTE_UPLOAD');
            });
        }
        if (pickDeviceFilesBtn && deviceFileInput) {
            pickDeviceFilesBtn.addEventListener('click', function () {
                if (typeof deviceFileInput.click === 'function') deviceFileInput.click();
            });
            deviceFileInput.addEventListener('change', function () {
                handleDeviceFilesSelected(deviceFileInput.files);
                deviceFileInput.value = '';
            });
        }
        if (reloadBtn) reloadBtn.addEventListener('click', loadSources);
        if (probeConnectivityBtn) {
            probeConnectivityBtn.addEventListener('click', function () {
                probeConnectivity({ refreshWorkerHealth: true, announce: true });
            });
        }
        if (filterInput) {
            filterInput.addEventListener('input', function () {
                state.filterText = filterInput.value || '';
                renderMappingTable();
            });
        }
        [defaultProfileSel, tier2160, tier1080, tier720].forEach(function (el) {
            if (el) {
                el.addEventListener('change', function () {
                    invalidatePreview();
                    renderMappingTable();
                });
            }
        });
        if (selectMatchedBtn) {
            selectMatchedBtn.addEventListener('click', function () {
                state.rows.forEach(function (r) {
                    if (r.confidence === 'HIGH' && (r.targetEntryId || r.targetMode === 'CREATE_EPISODE')) {
                        r.selected = true;
                    }
                });
                invalidatePreview();
                renderMappingTable();
            });
        }
        if (clearSelectionBtn) {
            clearSelectionBtn.addEventListener('click', function () {
                state.rows.forEach(function (r) { r.selected = false; });
                invalidatePreview();
                renderMappingTable();
            });
        }
        if (previewBtn) previewBtn.addEventListener('click', runPreview);
        if (cancelPreviewBtn) cancelPreviewBtn.addEventListener('click', invalidatePreview);
        if (confirmSubmitBtn) confirmSubmitBtn.addEventListener('click', submitConfirmedBatch);

        if (typeof doc.addEventListener === 'function') {
            doc.addEventListener('visibilitychange', function () {
                if (doc.hidden) {
                    stopIntakePoll();
                } else if (state.activeBatchId) {
                    state.intakePollAttempts = 0;
                    state.intakePollErrors = 0;
                    scheduleIntakePoll(state.lastPollIsRemote);
                }
            });
        }
        if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
            window.addEventListener('beforeunload', function (ev) {
                if (hasActiveLocalTransfers()) {
                    ev.preventDefault();
                    ev.returnValue = 'Đang chuyển tệp video tới máy xử lý. Đóng hoặc tải lại trang sẽ gián đoạn truy cập tệp trên máy của bạn.';
                    return ev.returnValue;
                }
            });
            window.addEventListener('pagehide', function () {
                stopIntakePoll();
            });
        }

        if (initialMode === 'REMOTE_UPLOAD') {
            if (pickDeviceFilesBtn) pickDeviceFilesBtn.hidden = false;
            if (reloadBtn) reloadBtn.hidden = true;
        }
        loadSources();
        loadResumableIntakes();

        return {
            state: state,
            loadSources: loadSources,
            loadResumableIntakes: loadResumableIntakes,
            resumeIntakeWithFile: resumeIntakeWithFile,
            cancelRemoteIntake: cancelRemoteIntake,
            probeConnectivity: probeConnectivity,
            runPreview: runPreview,
            submitConfirmedBatch: submitConfirmedBatch,
            switchSourceMode: switchSourceMode,
            handleDeviceFilesSelected: handleDeviceFilesSelected
        };
    }

    var exported = {
        formatBytes: formatBytes,
        formatTiers: formatTiers,
        formatEpisodeIdentity: formatEpisodeIdentity,
        parseFilenameEpisodeHint: parseFilenameEpisodeHint,
        buildBatchPayload: buildBatchPayload,
        buildRemoteBatchPayload: buildRemoteBatchPayload,
        initBulkIntakeAdmin: initBulkIntakeAdmin
    };
    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminBulkIntake = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', function () {
                initBulkIntakeAdmin(document);
            });
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
