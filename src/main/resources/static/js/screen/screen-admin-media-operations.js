/**
 * Central Media Operations Queue ("Hàng đợi xử lý media") UI Controller (PROTOTYPE03 + Stage B/D).
 *
 * Performance & Security Invariants:
 * - Strict textContent/createElement rendering (zero innerHTML).
 * - Consolidated polling strictly for the visible page when activeCount > 0 || waitingCount > 0.
 * - Automatically pauses on document.hidden and STOPS polling completely when queue is idle.
 * - CSRF token attached on cancel / retry POST actions.
 * - Accurate time semantics: separates "Đã chờ" (queue wait) from "Đã xử lý" (attemptStartedAt).
 * - Accurate terminology: "Đóng gói HLS" (never "Xuất bản mới"), deduplicated episode identity.
 */
(function (root) {
    'use strict';

    var POLL_SCHEDULE_MS = [5000, 8000, 12000, 15000];
    var MAX_CONSECUTIVE_ERRORS = 4;

    var WORKER_LABELS = {
        ONLINE: { text: 'Đang hoạt động', dot: 'success' },
        ONLINE_IDLE: { text: 'Đang hoạt động (rảnh)', dot: 'success' },
        ONLINE_BUSY: { text: 'Đang hoạt động (đang xử lý)', dot: 'success' },
        STALE: { text: 'Tín hiệu chậm', dot: 'warning' },
        STORAGE_LOW: { text: 'Dung lượng đĩa thấp', dot: 'warning' },
        INCOMPATIBLE_VERSION: { text: 'Phiên bản không tương thích', dot: 'danger' },
        OFFLINE: { text: 'Ngoại tuyến', dot: 'danger' },
        NO_WORKER: { text: 'Chưa có máy xử lý đăng ký', dot: 'neutral' },
        HALTED: { text: 'Đã dừng an toàn', dot: 'danger' },
        UNKNOWN: { text: 'Chưa xác minh', dot: 'neutral' }
    };

    var STORAGE_LABELS = {
        HEALTHY: { text: 'Bình thường', dot: 'success' },
        DEGRADED_OPEN: { text: 'Tạm ngắt bảo vệ R2', dot: 'danger' },
        UNKNOWN: { text: 'Chưa kiểm tra', dot: 'neutral' }
    };

    function formatGiB(bytes, decimals) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return null;
        var d = typeof decimals === 'number' ? decimals : 1;
        return (bytes / 1073741824).toFixed(d);
    }

    function resolveQueueSummaryWorkerMeta(summary) {
        if (!summary || !summary.workerHealthState) {
            return WORKER_LABELS.UNKNOWN;
        }
        var rawState = String(summary.workerHealthState);
        if (rawState === 'OFFLINE' && !summary.workerId) {
            return WORKER_LABELS.NO_WORKER;
        }
        return WORKER_LABELS[rawState] || WORKER_LABELS.UNKNOWN;
    }

    var SOURCE_ACTION_LABELS = {
        INITIAL_ATTACH: 'Đóng gói HLS',
        RELOCATE_SAME_SOURCE: 'Liên kết lại',
        REPLACE_DIFFERENT_SOURCE: 'Thay thế',
        INCREMENTAL_ADD: 'Bổ sung',
        DELIVERY_RECOVERY: 'Đóng gói lại',
        STAGED_REPLACEMENT: 'Thay thế'
    };

    function formatBytesHuman(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return null;
        if (bytes >= 1073741824) return (bytes / 1073741824).toFixed(2) + ' GB';
        if (bytes >= 1048576) return (bytes / 1048576).toFixed(1) + ' MB';
        if (bytes >= 1024) return Math.round(bytes / 1024) + ' KB';
        return bytes + ' B';
    }

    function isWorkerStateStaleOrOffline(worker) {
        if (!worker || typeof worker !== 'object') return true;
        var st = worker.observedState ? String(worker.observedState) : 'UNKNOWN';
        return !worker.workerId || st === 'OFFLINE' || st === 'STALE' || st === 'UNKNOWN' || st === 'HALTED';
    }

    function resolveWorkerHealthPresentation(worker) {
        if (!worker || typeof worker !== 'object') {
            return {
                label: WORKER_LABELS.UNKNOWN.text,
                dot: WORKER_LABELS.UNKNOWN.dot,
                severity: 'warning',
                hasIssue: true,
                staleOrOffline: true,
                workloadText: 'Chưa có dữ liệu tải',
                diskText: 'Đĩa trống: Chưa có dữ liệu',
                storageMeta: STORAGE_LABELS.UNKNOWN,
                storageReason: '',
                notice: 'Không thể đọc dữ liệu trạng thái máy xử lý từ cơ sở dữ liệu lúc này.'
            };
        }
        var rawState = worker.observedState ? String(worker.observedState) : 'UNKNOWN';
        var isUnregistered = !worker.workerId && rawState === 'OFFLINE';
        var staleOrOffline = isWorkerStateStaleOrOffline(worker);
        var meta = isUnregistered
            ? WORKER_LABELS.NO_WORKER
            : (WORKER_LABELS[rawState] || WORKER_LABELS.UNKNOWN);

        var r2State = worker.r2HealthState ? String(worker.r2HealthState) : 'UNKNOWN';
        var storageMeta = STORAGE_LABELS[r2State] || STORAGE_LABELS.UNKNOWN;
        var storageReason = worker.r2HealthReason ? sanitizeText(worker.r2HealthReason) : '';

        var workloadText = worker.workerId
            ? ((staleOrOffline ? 'Ghi nhận lần cuối · ' : '')
                + 'Mã hóa: ' + (Number(worker.activePackagingJobs) || 0)
                + '/' + (Number(worker.maxPackagingConcurrency) || 1)
                + ' · Tải lên: ' + (Number(worker.activeSourceTransfers) || 0)
                + ' · Xác minh: ' + (Number(worker.activeSourceValidations) || 0))
            : ('Chờ đóng gói: ' + (Number(worker.pendingPackagingJobs) || 0));

        var srcFree = formatGiB(worker.sourceFreeBytes, 1);
        var srcTotal = formatGiB(worker.sourceTotalBytes, 1);
        var diskText = (srcFree !== null && srcTotal !== null)
            ? ((staleOrOffline ? 'Đĩa (lần cuối): ' : 'Đĩa trống: ') + srcFree + ' / ' + srcTotal + ' GB')
            : 'Đĩa trống: Chưa có dữ liệu';

        var notice = worker.actionableNotice ? sanitizeText(worker.actionableNotice) : '';
        if (!notice) {
            if (isUnregistered) {
                notice = 'Chưa ghi nhận tín hiệu từ máy xử lý media. Phát video HLS công khai vẫn hoạt động bình thường.';
            } else if (rawState === 'UNKNOWN') {
                notice = 'Chưa thể xác minh trạng thái máy xử lý từ dữ liệu hiện có.';
            } else if (r2State === 'DEGRADED_OPEN') {
                notice = 'Cổng bảo vệ lưu trữ R2 đang tạm ngắt' + (storageReason ? (': ' + storageReason) : '.');
            }
        }

        var isHealthyState = rawState === 'ONLINE_IDLE' || rawState === 'ONLINE_BUSY';
        var hasIssue = !isHealthyState || r2State === 'DEGRADED_OPEN' || !!worker.storageAlertActive;
        var severity = (rawState === 'OFFLINE' && !isUnregistered)
                || rawState === 'INCOMPATIBLE_VERSION'
                || rawState === 'HALTED'
                || r2State === 'DEGRADED_OPEN'
            ? 'danger'
            : (hasIssue ? 'warning' : 'none');

        return {
            label: meta.text,
            dot: meta.dot,
            severity: severity,
            hasIssue: hasIssue,
            staleOrOffline: staleOrOffline,
            workloadText: workloadText,
            diskText: diskText,
            storageMeta: storageMeta,
            storageReason: storageReason,
            notice: notice
        };
    }

    var STATUS_META = {
        LEASED: { label: 'Đang chạy', dot: 'active' },
        PENDING: { label: 'Đang chờ', dot: 'neutral' },
        SUCCEEDED: { label: 'Hoàn tất', dot: 'success' },
        FAILED: { label: 'Lỗi', dot: 'danger' },
        CANCELLED: { label: 'Đã hủy', dot: 'neutral' }
    };

    var OPERATION_KIND_LABELS = {
        INITIAL_PUBLICATION: 'Đóng gói HLS',
        INCREMENTAL_ADD: 'Bổ sung chất lượng',
        DELIVERY_RECOVERY: 'Đóng gói lại',
        STAGED_REPLACEMENT: 'Thay thế video'
    };

    var INTAKE_STATUS_LABELS = {
        REQUEST_ACCEPTED: 'Đã tiếp nhận',
        WAITING_FOR_TRANSFER: 'Chờ truyền tệp',
        WAITING_FOR_SOURCE_TRANSFER: 'Chờ truyền tệp',
        RECEIVING_SOURCE: 'Đang chuyển tệp',
        SOURCE_RECEIVED: 'Đã nhận tệp',
        VALIDATING_SOURCE: 'Đang kiểm tra nguồn',
        SOURCE_VERIFIED: 'Đã xác minh',
        READY_FOR_PACKAGING: 'Đang chờ đóng gói',
        PACKAGING_JOB_CREATED: 'Đã vào hàng đợi',
        INTAKE_FAILED: 'Lỗi nguồn',
        CANCELLED: 'Đã hủy'
    };

    function formatTiers(tiers) {
        if (!Array.isArray(tiers) || tiers.length === 0) return '—';
        return tiers.map(function (t) { return t === '2160p' ? '4K' : t; }).join(' · ');
    }

    function formatEpisodeIdentity(episodeNumber, entryTitle, assetId) {
        var cleanTitle = (entryTitle || '').trim();
        if (typeof episodeNumber === 'number' && episodeNumber > 0) {
            if (!cleanTitle || cleanTitle.toLowerCase() === ('tập ' + episodeNumber)) {
                return 'Tập ' + episodeNumber;
            }
            if (cleanTitle.toLowerCase().indexOf('tập ' + episodeNumber) === 0) {
                return cleanTitle;
            }
            return 'Tập ' + episodeNumber + ' · ' + cleanTitle;
        }
        return cleanTitle || ('Asset ' + String(assetId || '').slice(0, 8) + '…');
    }

    function formatElapsed(startIso, endIso, nowMs) {
        if (!startIso) return '—';
        var start = Date.parse(startIso);
        var end = endIso ? Date.parse(endIso) : (typeof nowMs === 'number' ? nowMs : Date.now());
        if (!isFinite(start) || !isFinite(end) || end < start) return '—';
        var sec = Math.floor((end - start) / 1000);
        if (sec < 60) return sec + ' giây';
        var mins = Math.floor(sec / 60);
        var remSec = sec % 60;
        if (mins < 60) return mins + ' phút' + (remSec > 0 ? (' ' + remSec + 's') : '');
        var hrs = Math.floor(mins / 60);
        return hrs + ' giờ ' + (mins % 60) + ' phút';
    }

    function formatTime(iso) {
        if (!iso) return '—';
        var d = new Date(iso);
        if (isNaN(d.getTime())) return '—';
        var pad = function (n) { return n < 10 ? '0' + n : String(n); };
        return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ' ' + pad(d.getDate()) + '/' + pad(d.getMonth() + 1);
    }

    var ACTIVE_INTAKE_STATUSES = {
        REQUEST_ACCEPTED: true,
        WAITING_FOR_TRANSFER: true,
        WAITING_FOR_SOURCE_TRANSFER: true,
        RECEIVING_SOURCE: true,
        SOURCE_RECEIVED: true,
        VALIDATING_SOURCE: true,
        SOURCE_VERIFIED: true,
        READY_FOR_PACKAGING: true
    };

    var INTAKE_ERROR_COPY = {
        SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED: 'Tập phim đã có video gắn sẵn — không thể tự ghi đè. Tệp gốc đã lưu an toàn trên máy xử lý.',
        RELOCATION_HASH_MISMATCH: 'Tệp nguồn mới không trùng mã SHA-256 với video đang gắn — hãy chọn thao tác thay thế nếu muốn đổi video khác.',
        CONTENT_IDENTITY_MISMATCH: 'Tệp nhận được không khớp mã SHA-256 toàn phần — vui lòng thử tải lên lại.',
        MISSING_CONTENT_IDENTITY: 'Phiên tải lên thiếu mã xác thực SHA-256 toàn phần.',
        UNSUPPORTED_MEDIA_SOURCE: 'Tệp nguồn không đáp ứng chính sách đóng gói HLS (cần độ phân giải từ 720p trở lên, SDR).',
        SOURCE_SIZE_MISMATCH: 'Kích thước tệp trên máy xử lý không khớp dữ liệu khai báo.',
        SOURCE_NOT_FOUND: 'Không tìm thấy tệp MP4 nguồn trên máy xử lý.',
        ACTIVE_INTAKE_ALREADY_EXISTS: 'Tập phim đang có một phiên tiếp nhận nguồn khác đang chạy.'
    };

    function sanitizeText(raw) {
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

    function formatIntakeErrorSummary(item) {
        if (!item) return '';
        if (item.failureCode && INTAKE_ERROR_COPY[item.failureCode]) {
            return INTAKE_ERROR_COPY[item.failureCode];
        }
        if (item.failureReason && item.failureReason.indexOf('đã có video media asset') >= 0) {
            return INTAKE_ERROR_COPY.SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED;
        }
        return sanitizeText(item.failureReason || '');
    }

    function isResolvedOrTerminalIntake(item) {
        if (!item || !item.status) return true;
        if (item.resolved === true) return true;
        return item.status === 'PACKAGING_JOB_CREATED' || item.status === 'CANCELLED';
    }

    function formatHistoryStatusMeta(item) {
        if (!item) return { label: 'Đã xử lý', dot: 'neutral' };
        if (item.status === 'PACKAGING_JOB_CREATED') {
            return { label: 'Đã chuyển sang đóng gói', dot: 'success' };
        }
        if ((item.status === 'INTAKE_FAILED' && item.resolved === true)
                || item.failureCode === 'RESOLVED_BY_NEWER_INTAKE') {
            return { label: 'Đã xử lý bởi phiên mới', dot: 'neutral' };
        }
        if (item.failureCode === 'ARCHIVED_BY_ADMIN') {
            return { label: 'Đã lưu trữ', dot: 'neutral' };
        }
        return { label: 'Đã hủy', dot: 'neutral' };
    }

    function summarizeIntakeCounts(intakes) {
        var active = 0;
        var waiting = 0;
        var failed = 0;
        (Array.isArray(intakes) ? intakes : []).forEach(function (it) {
            if (!it || !it.status || isResolvedOrTerminalIntake(it)) return;
            if (it.status === 'INTAKE_FAILED') {
                failed += 1;
            } else if (it.status === 'RECEIVING_SOURCE' || it.status === 'VALIDATING_SOURCE') {
                active += 1;
            } else if (ACTIVE_INTAKE_STATUSES[it.status]) {
                waiting += 1;
            }
        });
        return { active: active, waiting: waiting, failed: failed };
    }

    function shouldKeepPolling(summary, intakes) {
        if (summary && ((Number(summary.activeCount) || 0) > 0 || (Number(summary.waitingCount) || 0) > 0)) {
            return true;
        }
        var intakeCounts = summarizeIntakeCounts(intakes);
        return intakeCounts.active > 0 || intakeCounts.waiting > 0;
    }

    function initMediaOperationsQueue(customDoc, customDeps) {
        var doc = customDoc || (typeof document !== 'undefined' ? document : null);
        if (!doc) return null;
        var deps = customDeps || {};
        var fetchFn = deps.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var setTimeoutFn = deps.setTimeout || setTimeout;
        var clearTimeoutFn = deps.clearTimeout || clearTimeout;
        var progressUi = deps.HlsProgressUi || (root && root.ScreenAdminHlsProgress) || null;

        var host = doc.getElementById('mediaOperationsRoot');
        if (!host || !fetchFn) return null;

        var workspaceApi = host.getAttribute('data-workspace-api') || '';
        var apiBase = host.getAttribute('data-api-base') || '/admin/screen/media-operations/api/jobs';
        var intakesApi = host.getAttribute('data-intakes-api') || '';
        var workerHealthApi = host.getAttribute('data-worker-health-api') || '';
        var initialSsrWorkerState = host.getAttribute('data-initial-worker-state') || '';
        var alertBox = doc.getElementById('opsAlert');
        var workerBadge = doc.getElementById('opsWorkerBadge');
        var workerMeta = doc.getElementById('opsWorkerMeta');
        var workerDisk = doc.getElementById('opsWorkerDisk');
        var workerObserved = doc.getElementById('opsWorkerObserved');
        var workerNotice = doc.getElementById('opsWorkerNotice');
        var workerDetails = doc.getElementById('opsWorkerDetails');
        var whLoadState = doc.getElementById('opsWhLoadState');
        var whIdentity = doc.getElementById('opsWhIdentity');
        var whHeartbeat = doc.getElementById('opsWhHeartbeat');
        var whVersion = doc.getElementById('opsWhVersion');
        var whWorkload = doc.getElementById('opsWhWorkload');
        var whStorage = doc.getElementById('opsWhStorage');
        var whReadiness = doc.getElementById('opsWhReadiness');
        var activeCountEl = doc.getElementById('opsActiveCount');
        var waitingCountEl = doc.getElementById('opsWaitingCount');
        var failedCountEl = doc.getElementById('opsFailedCount');
        var completedCountEl = doc.getElementById('opsCompletedCount');
        var storageBadge = doc.getElementById('opsStorageBadge');
        var storageMeta = doc.getElementById('opsStorageMeta');
        var pollingNote = doc.getElementById('opsPollingNote');
        var scopeNoticeEl = doc.getElementById('opsScopeNotice');
        var unifiedListEl = doc.getElementById('opsUnifiedList');
        var historySectionEl = doc.getElementById('opsHistorySection');
        var historySummaryEl = doc.getElementById('opsHistorySummary');
        var historyListEl = doc.getElementById('opsHistoryList');
        var initialWorkspaceScriptEl = doc.getElementById('opsInitialWorkspace');
        var intakesSection = doc.getElementById('opsIntakesSection');
        var intakesBody = doc.getElementById('opsIntakesBody');
        var intakeHistorySection = doc.getElementById('opsIntakeHistorySection');
        var intakeHistorySummary = doc.getElementById('opsIntakeHistorySummary');
        var intakeHistoryBody = doc.getElementById('opsIntakeHistoryBody');
        var tableBody = doc.getElementById('opsTableBody');
        var isUnifiedMode = !!(workspaceApi && unifiedListEl);
        var pageSummary = doc.getElementById('opsPageSummary');
        var prevPageBtn = doc.getElementById('opsPrevPageBtn');
        var nextPageBtn = doc.getElementById('opsNextPageBtn');
        var refreshBtn = doc.getElementById('opsRefreshBtn');
        var searchForm = doc.getElementById('opsSearchForm');
        var searchInput = doc.getElementById('opsSearchInput');
        var filterButtons = typeof doc.querySelectorAll === 'function'
            ? Array.prototype.slice.call(doc.querySelectorAll('[data-status-filter]'))
            : [];

        var state = {
            statusFilter: host.getAttribute('data-initial-status') || 'ALL',
            query: host.getAttribute('data-initial-query') || '',
            page: 0,
            size: 20,
            data: null,
            intakes: [],
            loading: false,
            mutating: false,
            pollTimerId: null,
            pollAttempts: 0,
            consecutiveErrors: 0,
            requestSeq: 0,
            latestAppliedSeq: 0,
            intakesRequestSeq: 0,
            latestIntakesAppliedSeq: 0,
            workerHealth: null,
            workerHealthSeq: 0,
            latestWorkerHealthAppliedSeq: 0,
            workerHealthLoading: false,
            workspace: null,
            historyLoaded: true,
            destroyed: false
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

        function stopPolling(note) {
            if (state.pollTimerId !== null) {
                clearTimeoutFn(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (pollingNote) {
                pollingNote.textContent = note || '';
                if (isUnifiedMode) {
                    var isActionableNote = !!(note && (note.indexOf('Tạm dừng') >= 0 || note.indexOf('Tab đang ẩn') >= 0));
                    pollingNote.hidden = !isActionableNote;
                }
            }
        }

        function scheduleNextPoll() {
            if (state.destroyed || state.pollTimerId !== null) return;
            if (doc.hidden) {
                stopPolling('Tab đang ẩn — tạm dừng tự động làm mới.');
                return;
            }
            var idx = Math.min(state.pollAttempts, POLL_SCHEDULE_MS.length - 1);
            var delay = POLL_SCHEDULE_MS[idx];
            if (pollingNote) {
                pollingNote.textContent = 'Đang theo dõi hàng đợi · cập nhật sau ' + Math.round(delay / 1000) + ' giây.';
                if (isUnifiedMode) {
                    pollingNote.hidden = true;
                }
            }
            state.pollTimerId = setTimeoutFn(function () {
                state.pollTimerId = null;
                state.pollAttempts += 1;
                loadPage({ isPoll: true });
            }, delay);
        }

        function renderInlineStatus(el, text, dotType) {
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

        function syncCombinedSummaryCounters() {
            var summary = state.data && state.data.summary ? state.data.summary : null;
            if (!summary) return;
            var ic = summarizeIntakeCounts(state.intakes);
            var totalActive = (Number(summary.activeCount) || 0) + ic.active;
            var totalWaiting = (Number(summary.waitingCount) || 0) + ic.waiting;
            var totalFailed = (Number(summary.failedCount) || 0) + ic.failed;
            if (activeCountEl) {
                activeCountEl.textContent = String(totalActive);
                if (typeof activeCountEl.setAttribute === 'function') {
                    activeCountEl.setAttribute('title', 'Đóng gói: ' + (summary.activeCount || 0) + ' · Nguồn: ' + ic.active);
                }
            }
            if (waitingCountEl) {
                waitingCountEl.textContent = String(totalWaiting);
                if (typeof waitingCountEl.setAttribute === 'function') {
                    waitingCountEl.setAttribute('title', 'Đóng gói: ' + (summary.waitingCount || 0) + ' · Nguồn: ' + ic.waiting);
                }
            }
            if (failedCountEl) {
                failedCountEl.textContent = String(totalFailed);
                if (typeof failedCountEl.setAttribute === 'function') {
                    failedCountEl.setAttribute('title', 'Lỗi đóng gói: ' + (summary.failedCount || 0) + ' · Lỗi nguồn: ' + ic.failed);
                }
            }
            if (completedCountEl) completedCountEl.textContent = String(summary.recentCompletedCount || 0);
        }

        function renderWorkerHealthPanel(worker) {
            var pres = resolveWorkerHealthPresentation(worker);
            renderInlineStatus(workerBadge, pres.label, pres.dot);
            if (workerMeta) {
                workerMeta.textContent = pres.workloadText;
                if (isUnifiedMode) {
                    workerMeta.hidden = true;
                }
            }
            if (workerDisk) {
                workerDisk.textContent = pres.diskText;
                if (isUnifiedMode) {
                    var diskHealthy = !!(worker && worker.workerId && !worker.storageAlertActive && typeof worker.sourceFreeBytes === 'number');
                    workerDisk.hidden = diskHealthy;
                }
            }
            if (workerObserved) {
                workerObserved.textContent = (worker && worker.lastHeartbeatAt)
                    ? ('Tín hiệu: ' + formatTime(worker.lastHeartbeatAt))
                    : '';
                if (isUnifiedMode) {
                    workerObserved.hidden = true;
                }
            }
            renderInlineStatus(storageBadge, pres.storageMeta.text, pres.storageMeta.dot);
            if (storageBadge && isUnifiedMode) {
                storageBadge.hidden = pres.storageMeta.dot !== 'danger';
            }
            if (storageMeta) {
                storageMeta.textContent = pres.storageReason;
                if (isUnifiedMode) {
                    storageMeta.hidden = pres.storageMeta.dot !== 'danger' || !pres.storageReason;
                }
            }
            if (workerNotice) {
                if (pres.notice) {
                    workerNotice.className = 'kl-alert-line' + (pres.severity === 'danger' ? ' is-danger' : ' is-warning');
                    workerNotice.textContent = pres.notice;
                    workerNotice.hidden = false;
                } else {
                    workerNotice.textContent = '';
                    workerNotice.hidden = true;
                }
            }
            if (!worker) {
                if (whIdentity) whIdentity.textContent = 'Chưa xác minh';
                if (whHeartbeat) whHeartbeat.textContent = 'Chưa có dữ liệu';
                if (whVersion) whVersion.textContent = 'Chưa xác minh';
                if (whWorkload) whWorkload.textContent = 'Chưa có dữ liệu';
                if (whStorage) whStorage.textContent = 'Chưa có dữ liệu';
                if (whReadiness) whReadiness.textContent = 'Chưa có dữ liệu';
                return pres;
            }
            if (whIdentity) {
                whIdentity.textContent = worker.workerId
                    ? ((worker.displayName || worker.workerId) + ' (' + worker.workerId + ') · ' + (worker.runtimeRole || 'UNKNOWN'))
                    : 'Chưa có máy xử lý đăng ký';
            }
            if (whHeartbeat) {
                whHeartbeat.textContent = worker.lastHeartbeatAt ? formatTime(worker.lastHeartbeatAt) : 'Chưa có tín hiệu';
            }
            if (whVersion) {
                whVersion.textContent = worker.workerId
                    ? ((worker.softwareVersion || 'UNKNOWN') + ' · giao thức v' + (worker.protocolVersion || 0)
                        + (worker.versionCompatible ? ' (tương thích)' : ' (không tương thích)'))
                    : 'Chưa xác minh';
            }
            if (whWorkload) {
                var wlPrefix = pres.staleOrOffline ? '(Ghi nhận lần cuối) ' : '';
                whWorkload.textContent = worker.workerId
                    ? (wlPrefix + 'Mã hóa: ' + (Number(worker.activePackagingJobs) || 0) + '/' + (Number(worker.maxPackagingConcurrency) || 1)
                        + ' · Chờ đóng gói: ' + (Number(worker.pendingPackagingJobs) || 0)
                        + ' · Nhận tệp: ' + (Number(worker.activeSourceTransfers) || 0)
                        + ' · Xác minh: ' + (Number(worker.activeSourceValidations) || 0))
                    : 'Chưa có dữ liệu';
            }
            if (whStorage) {
                if (!worker.workerId) {
                    whStorage.textContent = 'Chưa có dữ liệu';
                } else {
                    var stPrefix = pres.staleOrOffline ? '(Ghi nhận lần cuối) ' : '';
                    var srcFree = formatGiB(worker.sourceFreeBytes, 1);
                    var srcTotal = formatGiB(worker.sourceTotalBytes, 1);
                    var scrFree = formatGiB(worker.scratchFreeBytes, 1);
                    var scrTotal = formatGiB(worker.scratchTotalBytes, 1);
                    var chkUsed = formatGiB(worker.checkpointUsedBytes, 2);
                    whStorage.textContent = stPrefix
                        + 'Kho nguồn: ' + (srcFree !== null && srcTotal !== null ? (srcFree + '/' + srcTotal + ' GB trống') : 'Chưa có dữ liệu')
                        + ' · Vùng tạm: ' + (scrFree !== null && scrTotal !== null ? (scrFree + '/' + scrTotal + ' GB trống') : 'Chưa có dữ liệu')
                        + ' · Bản tạm: ' + (Number(worker.checkpointCount) || 0) + ' bản'
                        + (chkUsed !== null ? (' (' + chkUsed + ' GB)') : '');
                }
            }
            if (whReadiness) {
                if (!worker.workerId) {
                    whReadiness.textContent = 'Chưa có dữ liệu';
                } else {
                    var dbTxt = worker.dbHealthState === 'HEALTHY'
                        ? 'Bình thường'
                        : (worker.dbHealthState && worker.dbHealthState !== 'UNKNOWN' ? sanitizeText(worker.dbHealthState) : 'Chưa kiểm tra');
                    whReadiness.textContent = 'CSDL: ' + dbTxt
                        + ' · R2: ' + pres.storageMeta.text
                        + ' · FFmpeg: ' + (worker.ffmpegReady ? 'Sẵn sàng' : 'Chưa kích hoạt')
                        + ' · Nhận tải lên: ' + (worker.acceptingUploads ? 'Sẵn sàng' : 'Tạm ngưng');
                }
            }
            return pres;
        }

        function loadWorkerHealthOnDemand() {
            if (!workerHealthApi || state.destroyed) return Promise.resolve(null);
            if (state.workerHealthLoading) return Promise.resolve(state.workerHealth);
            state.workerHealthLoading = true;
            var myWhSeq = ++state.workerHealthSeq;
            if (whLoadState) {
                whLoadState.textContent = 'Đang cập nhật thông số máy xử lý…';
            }
            return fetchFn(workerHealthApi, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return (typeof resp.text === 'function' ? resp.text() : Promise.resolve('')).then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (state.destroyed || myWhSeq < state.latestWorkerHealthAppliedSeq) return state.workerHealth;
                    if (!resp.ok || !parsed || !parsed.primary) {
                        if (whLoadState) {
                            whLoadState.textContent = 'Không thể cập nhật thông số máy xử lý lúc này.';
                        }
                        if (!state.workerHealth) {
                            renderWorkerHealthPanel(null);
                        }
                        return null;
                    }
                    state.latestWorkerHealthAppliedSeq = myWhSeq;
                    state.workerHealth = parsed.primary;
                    renderWorkerHealthPanel(parsed.primary);
                    if (whLoadState) {
                        whLoadState.textContent = '';
                    }
                    return parsed.primary;
                });
            }).catch(function () {
                if (state.destroyed || myWhSeq < state.latestWorkerHealthAppliedSeq) return null;
                if (whLoadState) {
                    whLoadState.textContent = 'Lỗi mạng khi đọc thông số máy xử lý.';
                }
                if (!state.workerHealth) {
                    renderWorkerHealthPanel(null);
                }
                return null;
            }).finally(function () {
                state.workerHealthLoading = false;
            });
        }

        function renderSummary(summary) {
            if (!summary) return;
            var wMeta = resolveQueueSummaryWorkerMeta(summary);
            if (state.workerHealth && state.workerHealth.observedState) {
                var detailPres = resolveWorkerHealthPresentation(state.workerHealth);
                var queueOnline = summary.workerHealthState === 'ONLINE';
                var detailOnline = state.workerHealth.observedState === 'ONLINE_IDLE'
                    || state.workerHealth.observedState === 'ONLINE_BUSY'
                    || state.workerHealth.observedState === 'STORAGE_LOW'
                    || state.workerHealth.observedState === 'INCOMPATIBLE_VERSION';
                if (queueOnline && detailOnline) {
                    renderInlineStatus(workerBadge, detailPres.label, detailPres.dot);
                } else {
                    renderInlineStatus(workerBadge, wMeta.text, wMeta.dot);
                }
            } else if (initialSsrWorkerState
                    && summary.workerHealthState === 'ONLINE'
                    && (initialSsrWorkerState === 'ONLINE_IDLE'
                        || initialSsrWorkerState === 'ONLINE_BUSY'
                        || initialSsrWorkerState === 'STORAGE_LOW'
                        || initialSsrWorkerState === 'INCOMPATIBLE_VERSION')) {
                var ssrMeta = WORKER_LABELS[initialSsrWorkerState];
                if (ssrMeta) {
                    renderInlineStatus(workerBadge, ssrMeta.text, ssrMeta.dot);
                }
            } else {
                renderInlineStatus(workerBadge, wMeta.text, wMeta.dot);
                if (workerMeta && !workerDisk) {
                    var wParts = ['Đồng thời: ' + (summary.workerConcurrency || 1)];
                    if (summary.lastWorkerHeartbeatAt) {
                        wParts.push('Tín hiệu: ' + formatTime(summary.lastWorkerHeartbeatAt));
                    }
                    workerMeta.textContent = wParts.join(' · ');
                }
            }
            syncCombinedSummaryCounters();

            var sMeta = STORAGE_LABELS[summary.storageHealthState] || STORAGE_LABELS.UNKNOWN;
            renderInlineStatus(storageBadge, sMeta.text, sMeta.dot);
            if (storageMeta) {
                storageMeta.textContent = summary.storageHealthReason
                    ? sanitizeText(summary.storageHealthReason)
                    : '';
            }
        }

        function buildIntakeIdentityCell(it) {
            var td1 = doc.createElement('td');
            var epLabel = (typeof it.episodeNumber === 'number' && it.episodeNumber > 0) || (it.targetLabel && String(it.targetLabel).trim())
                ? formatEpisodeIdentity(it.episodeNumber, it.targetLabel, '')
                : '';
            if (epLabel) {
                var epDiv = doc.createElement('div');
                epDiv.style.fontWeight = '600';
                epDiv.textContent = epLabel;
                td1.appendChild(epDiv);
            }
            var fn = doc.createElement('span');
            fn.className = epLabel ? 'kl-filename-truncate hls-subtext' : 'kl-filename-truncate';
            fn.setAttribute('title', it.originalFilename || it.sourceRelativePath || '');
            fn.textContent = it.originalFilename || it.sourceRelativePath || '—';
            td1.appendChild(fn);
            return td1;
        }

        function renderIntakeHistory(historyList) {
            if (!intakeHistorySection || !intakeHistoryBody) return;
            if (!Array.isArray(historyList) || historyList.length === 0) {
                intakeHistorySection.hidden = true;
                intakeHistoryBody.replaceChildren();
                if (intakeHistorySummary) {
                    intakeHistorySummary.textContent = 'Lịch sử tiếp nhận nguồn (0)';
                }
                return;
            }
            intakeHistorySection.hidden = false;
            if (intakeHistorySummary) {
                intakeHistorySummary.textContent = 'Lịch sử tiếp nhận nguồn (' + historyList.length + ')';
            }
            intakeHistoryBody.replaceChildren();
            historyList.forEach(function (it) {
                var tr = doc.createElement('tr');
                tr.appendChild(buildIntakeIdentityCell(it));

                var td2 = doc.createElement('td');
                var effectiveMode = it.sourceMode || it.mode;
                td2.textContent = effectiveMode === 'REMOTE_UPLOAD' ? 'Tải từ thiết bị' : 'Kho nguồn';

                var td3 = doc.createElement('td');
                var hMeta = formatHistoryStatusMeta(it);
                var st = doc.createElement('span');
                st.className = 'kl-status';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot is-' + hMeta.dot;
                var lbl = doc.createElement('span');
                lbl.textContent = hMeta.label;
                st.appendChild(dot);
                st.appendChild(lbl);
                td3.appendChild(st);

                var td4 = doc.createElement('td');
                td4.style.textAlign = 'right';
                td4.className = 'kl-tabular hls-subtext';
                td4.textContent = formatTime(it.completedAt || it.updatedAt || it.createdAt);

                tr.appendChild(td2);
                tr.appendChild(td3);
                tr.appendChild(td4);
                intakeHistoryBody.appendChild(tr);
            });
        }

        function renderIntakes(list) {
            var all = Array.isArray(list) ? list : [];
            var relevant = [];
            var history = [];
            all.forEach(function (it) {
                if (!it || !it.status) return;
                if (isResolvedOrTerminalIntake(it)) {
                    history.push(it);
                } else {
                    relevant.push(it);
                }
            });

            renderIntakeHistory(history);

            if (!intakesSection || !intakesBody) return;
            if (relevant.length === 0) {
                intakesSection.hidden = true;
                intakesBody.replaceChildren();
                return;
            }
            intakesSection.hidden = false;
            intakesBody.replaceChildren();
            relevant.forEach(function (it) {
                var tr = doc.createElement('tr');
                var td1 = buildIntakeIdentityCell(it);

                var td2 = doc.createElement('td');
                var effectiveMode = it.sourceMode || it.mode;
                td2.textContent = effectiveMode === 'REMOTE_UPLOAD' ? 'Tải từ thiết bị' : 'Kho nguồn';

                var td3 = doc.createElement('td');
                var st = doc.createElement('span');
                st.className = 'kl-status';
                var dot = doc.createElement('span');
                dot.className = 'kl-dot is-' + (it.status === 'INTAKE_FAILED' ? 'danger' : 'active');
                var lbl = doc.createElement('span');
                lbl.textContent = INTAKE_STATUS_LABELS[it.status] || it.status;
                st.appendChild(dot);
                st.appendChild(lbl);
                td3.appendChild(st);
                if (it.failureReason || it.failureCode) {
                    var err = doc.createElement('div');
                    err.className = 'hls-subtext';
                    err.style.color = '#9f1239';
                    err.textContent = formatIntakeErrorSummary(it);
                    td3.appendChild(err);
                    if (it.failureCode || it.failureReason) {
                        var diag = doc.createElement('details');
                        diag.className = 'kl-disclosure';
                        diag.style.marginTop = '3px';
                        var diagSum = doc.createElement('summary');
                        diagSum.style.fontSize = '11px';
                        diagSum.textContent = 'Chi tiết kỹ thuật';
                        var diagBody = doc.createElement('div');
                        diagBody.className = 'hls-subtext';
                        diagBody.textContent = (it.failureCode ? ('Mã: ' + it.failureCode + ' · ') : '')
                            + (it.failureReason ? sanitizeText(it.failureReason) : '');
                        diag.appendChild(diagSum);
                        diag.appendChild(diagBody);
                        td3.appendChild(diag);
                    }
                }

                var td4 = doc.createElement('td');
                td4.style.textAlign = 'right';
                var canRecoverRelocation = it.status === 'INTAKE_FAILED'
                        && !!it.sourceRelativePath
                        && !!it.verifiedSha256
                        && (it.failureCode === 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED'
                            || (it.failureReason && it.failureReason.indexOf('đã có video media asset') >= 0));
                if (canRecoverRelocation) {
                    var recoverBtn = doc.createElement('button');
                    recoverBtn.type = 'button';
                    recoverBtn.className = 'kl-text-action';
                    recoverBtn.textContent = 'Dùng lại cùng tệp';
                    recoverBtn.addEventListener('click', function () { mutateIntake(it.intakeId, 'recover-relocation'); });
                    td4.appendChild(recoverBtn);
                } else if (it.status === 'INTAKE_FAILED' && it.retryEligible) {
                    var retryBtn = doc.createElement('button');
                    retryBtn.type = 'button';
                    retryBtn.className = 'kl-text-action';
                    retryBtn.textContent = effectiveMode === 'REMOTE_UPLOAD' ? 'Tiếp tục / Thử lại' : 'Thử xác minh lại';
                    retryBtn.addEventListener('click', function () { mutateIntake(it.intakeId, 'retry'); });
                    td4.appendChild(retryBtn);
                }
                if (it.status === 'INTAKE_FAILED') {
                    var archiveBtn = doc.createElement('button');
                    archiveBtn.type = 'button';
                    archiveBtn.className = 'kl-text-action is-muted';
                    archiveBtn.textContent = 'Lưu trữ';
                    archiveBtn.addEventListener('click', function () { archiveIntake(it); });
                    td4.appendChild(archiveBtn);
                } else {
                    var cancelBtn = doc.createElement('button');
                    cancelBtn.type = 'button';
                    cancelBtn.className = 'kl-text-action is-danger';
                    cancelBtn.textContent = 'Hủy';
                    cancelBtn.addEventListener('click', function () { mutateIntake(it.intakeId, 'cancel'); });
                    td4.appendChild(cancelBtn);
                }

                tr.appendChild(td1);
                tr.appendChild(td2);
                tr.appendChild(td3);
                tr.appendChild(td4);
                intakesBody.appendChild(tr);
            });
        }

        function archiveIntake(item) {
            if (!item || !item.intakeId) return;
            var confirmFn = deps.confirm || (typeof window !== 'undefined' && window.confirm ? window.confirm.bind(window) : null);
            if (typeof confirmFn === 'function') {
                var ok = confirmFn('Lưu trữ bản ghi lỗi này vào lịch sử? Tệp gốc, video và gói HLS hiện có hoàn toàn không bị xóa.');
                if (!ok) return;
            }
            return mutateIntake(item.intakeId, 'archive');
        }

        function mutateIntake(intakeId, action) {
            if (!intakesApi || !intakeId || state.mutating) return Promise.resolve(null);
            state.mutating = true;
            showAlert('', '');
            return fetchFn(intakesApi + '/' + encodeURIComponent(intakeId) + '/' + action, {
                method: 'POST',
                credentials: 'same-origin',
                headers: getCsrfHeaders()
            }).then(function (resp) {
                return (typeof resp.text === 'function' ? resp.text() : Promise.resolve('')).then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (!resp.ok) {
                        showAlert('error', (parsed && parsed.message) || 'Không thể thực hiện thao tác trên phiên tiếp nhận nguồn.');
                    } else if (action === 'archive') {
                        showAlert('info', 'Đã lưu trữ bản ghi lỗi vào lịch sử. Tệp gốc và dữ liệu media không bị xóa.');
                    } else if (action === 'recover-relocation') {
                        if (parsed && (parsed.status === 'CANCELLED' || parsed.resolved === true)) {
                            showAlert('info', 'Tập phim đã có phiên tiếp nhận thành công mới hơn — bản ghi lỗi cũ đã chuyển vào lịch sử.');
                        } else {
                            showAlert('success', 'Đã đưa yêu cầu dùng lại cùng tệp vào hàng đợi kiểm tra.');
                        }
                    } else if (action === 'retry') {
                        showAlert('success', 'Đã mở lại phiên tiếp nhận nguồn để tiếp tục xử lý.');
                    } else if (action === 'cancel') {
                        showAlert('info', 'Đã hủy phiên tiếp nhận nguồn.');
                    }
                    return loadPage({ isPoll: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi cập nhật phiên tiếp nhận nguồn.');
                return null;
            }).finally(function () {
                state.mutating = false;
            });
        }

        function renderTable(data) {
            if (!tableBody) return;
            tableBody.replaceChildren();
            var items = (data && Array.isArray(data.items)) ? data.items : [];
            if (items.length === 0) {
                var emptyTr = doc.createElement('tr');
                var emptyTd = doc.createElement('td');
                emptyTd.setAttribute('colspan', '5');
                emptyTd.className = 'hls-subtext';
                emptyTd.style.padding = '20px 0';
                emptyTd.style.textAlign = 'center';
                emptyTd.textContent = 'Không có tác vụ xử lý media nào phù hợp bộ lọc hiện tại.';
                emptyTr.appendChild(emptyTd);
                tableBody.appendChild(emptyTr);
            } else {
                var nowMs = Date.now();
                items.forEach(function (item) {
                    var tr = doc.createElement('tr');
                    tr.setAttribute('data-job-id', item.jobId || '');

                    // Col 1: Episode Identity (deduplicated) + Title
                    var tdEp = doc.createElement('td');
                    var epStrong = doc.createElement('div');
                    epStrong.style.fontWeight = '600';
                    epStrong.textContent = formatEpisodeIdentity(item.episodeNumber, item.entryTitle, item.assetId);
                    tdEp.appendChild(epStrong);
                    var titleDiv = doc.createElement('div');
                    titleDiv.className = 'hls-subtext';
                    titleDiv.textContent = item.titleName || 'Tài nguyên media';
                    tdEp.appendChild(titleDiv);
                    tr.appendChild(tdEp);

                    // Col 2: Request (qualities + operation kind, filename truncated)
                    var tdSrc = doc.createElement('td');
                    var qualDiv = doc.createElement('div');
                    qualDiv.style.fontWeight = '600';
                    qualDiv.textContent = formatTiers(item.requestedRenditions)
                        + ' · ' + (OPERATION_KIND_LABELS[item.operationKind] || 'Đóng gói HLS');
                    tdSrc.appendChild(qualDiv);
                    if (item.sourceFilename) {
                        var fnSpan = doc.createElement('span');
                        fnSpan.className = 'kl-filename-truncate hls-subtext';
                        fnSpan.setAttribute('title', item.sourceFilename);
                        fnSpan.textContent = item.sourceFilename;
                        tdSrc.appendChild(fnSpan);
                    }
                    tr.appendChild(tdSrc);

                    // Col 3: Status & Progress (static 6px dot, 1 compact progress bar for active)
                    var tdState = doc.createElement('td');
                    var stMeta = STATUS_META[item.status] || { label: item.status, dot: 'neutral' };
                    var stSpan = doc.createElement('span');
                    stSpan.className = 'kl-status';
                    var dot = doc.createElement('span');
                    dot.className = 'kl-dot is-' + stMeta.dot;
                    var stTxt = doc.createElement('span');
                    stTxt.textContent = stMeta.label;
                    stSpan.appendChild(dot);
                    stSpan.appendChild(stTxt);
                    tdState.appendChild(stSpan);

                    var prog = item.progress || null;
                    var phaseDiv = doc.createElement('div');
                    phaseDiv.className = 'hls-subtext';
                    if (item.status === 'LEASED' && prog) {
                        var phaseLabel = progressUi ? progressUi.formatPhaseLabel(prog.phase) : (prog.phase || 'Đang xử lý');
                        var pct = typeof prog.encodePercent === 'number' ? Math.round(prog.encodePercent)
                            : (typeof prog.overallPercent === 'number' ? Math.round(prog.overallPercent) : null);
                        phaseDiv.textContent = pct !== null ? (phaseLabel + ' (' + pct + '%)') : phaseLabel;
                        if (pct !== null) {
                            var miniTrack = doc.createElement('div');
                            miniTrack.className = 'kl-progress-track';
                            miniTrack.style.width = '132px';
                            miniTrack.style.marginTop = '4px';
                            var miniFill = doc.createElement('div');
                            miniFill.className = 'kl-progress-fill';
                            miniFill.style.width = Math.max(0, Math.min(100, pct)) + '%';
                            miniTrack.appendChild(miniFill);
                            tdState.appendChild(miniTrack);
                        }
                        if (typeof prog.etaSeconds === 'number' && isFinite(prog.etaSeconds) && progressUi) {
                            var etaDiv = doc.createElement('div');
                            etaDiv.className = 'hls-subtext';
                            etaDiv.textContent = progressUi.formatEtaVietnamese(prog.etaSeconds);
                            tdState.appendChild(etaDiv);
                        }
                    } else if (item.status === 'PENDING') {
                        var isRetryBackoff = (item.attemptCount || 0) > 0 && item.nextAttemptAt;
                        phaseDiv.textContent = isRetryBackoff
                            ? ('Đủ điều kiện thử lại sau ' + formatTime(item.nextAttemptAt))
                            : 'Đang chờ lượt xử lý';
                    } else if (item.status === 'FAILED') {
                        phaseDiv.textContent = item.checkpointRetained
                            ? 'Đã giữ bản mã hóa cục bộ (thử tải lên lại không cần mã hóa lại)'
                            : '';
                    } else if (item.completedAt) {
                        phaseDiv.textContent = 'Hoàn tất ' + formatTime(item.completedAt);
                    }
                    if (phaseDiv.textContent) tdState.appendChild(phaseDiv);

                    if (item.status === 'FAILED' && item.lastError) {
                        var errDiv = doc.createElement('div');
                        errDiv.style.color = '#9f1239';
                        errDiv.style.fontSize = '12px';
                        errDiv.style.marginTop = '3px';
                        errDiv.textContent = sanitizeText(item.lastError);
                        tdState.appendChild(errDiv);
                    }
                    tr.appendChild(tdState);

                    // Col 4: Accurate Time Semantics + Progressive Details
                    var tdTime = doc.createElement('td');
                    tdTime.className = 'kl-tabular';
                    var durDiv = doc.createElement('div');
                    if (item.status === 'LEASED') {
                        durDiv.textContent = 'Đã xử lý: ' + formatElapsed(item.attemptStartedAt || item.updatedAt || item.createdAt, null, nowMs);
                    } else if (item.status === 'PENDING') {
                        durDiv.textContent = 'Đã chờ: ' + formatElapsed(item.createdAt, null, nowMs);
                    } else {
                        durDiv.textContent = 'Thời gian xử lý: ' + formatElapsed(item.attemptStartedAt || item.createdAt, item.completedAt || item.updatedAt, nowMs);
                    }
                    tdTime.appendChild(durDiv);

                    var attDiv = doc.createElement('div');
                    attDiv.className = 'hls-subtext';
                    attDiv.textContent = 'Lần ' + (item.attemptCount || 0) + '/' + (item.maxAttempts || 0) + ' · Tạo ' + formatTime(item.createdAt);
                    tdTime.appendChild(attDiv);
                    tr.appendChild(tdTime);

                    // Col 5: Contextual Actions
                    var tdAct = doc.createElement('td');
                    tdAct.style.textAlign = 'right';
                    var actWrap = doc.createElement('div');
                    actWrap.style.display = 'inline-flex';
                    actWrap.style.gap = '6px';
                    actWrap.style.flexWrap = 'wrap';
                    actWrap.style.justifyContent = 'flex-end';

                    if (item.episodeAdminUrl) {
                        var openLink = doc.createElement('a');
                        openLink.className = 'kl-text-action is-muted';
                        openLink.setAttribute('href', item.episodeAdminUrl);
                        openLink.textContent = 'Mở tập';
                        actWrap.appendChild(openLink);
                    }
                    if (item.cancellable) {
                        var cancelBtn = doc.createElement('button');
                        cancelBtn.type = 'button';
                        cancelBtn.className = 'kl-text-action is-danger';
                        cancelBtn.textContent = 'Hủy';
                        cancelBtn.disabled = state.mutating;
                        cancelBtn.addEventListener('click', function () { cancelJob(item); });
                        actWrap.appendChild(cancelBtn);
                    }
                    if (item.retryEligible) {
                        var retryBtn = doc.createElement('button');
                        retryBtn.type = 'button';
                        retryBtn.className = 'kl-text-action';
                        retryBtn.textContent = item.checkpointRetained ? 'Thử tải lên lại' : 'Thử lại';
                        retryBtn.disabled = state.mutating;
                        retryBtn.addEventListener('click', function () { retryJob(item); });
                        actWrap.appendChild(retryBtn);
                    }
                    tdAct.appendChild(actWrap);
                    tr.appendChild(tdAct);

                    tableBody.appendChild(tr);
                });
            }

            var total = (data && typeof data.totalElements === 'number') ? data.totalElements : 0;
            var totalPages = (data && typeof data.totalPages === 'number') ? data.totalPages : 0;
            if (pageSummary) {
                pageSummary.textContent = total === 0
                    ? '0 tác vụ'
                    : ('Trang ' + (state.page + 1) + '/' + Math.max(1, totalPages) + ' · Tổng ' + total + ' tác vụ');
            }
            if (prevPageBtn) prevPageBtn.disabled = state.loading || state.page <= 0;
            if (nextPageBtn) nextPageBtn.disabled = state.loading || (state.page + 1) >= totalPages;
        }

        function loadIntakesIfConfigured() {
            if (!intakesApi || !intakesSection) return Promise.resolve([]);
            var myIntakeSeq = ++state.intakesRequestSeq;
            return fetchFn(intakesApi, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (r) { return r.ok ? r.json() : []; })
                .then(function (list) {
                    if (myIntakeSeq < state.latestIntakesAppliedSeq) {
                        return state.intakes;
                    }
                    state.latestIntakesAppliedSeq = myIntakeSeq;
                    state.intakes = Array.isArray(list) ? list : [];
                    renderIntakes(state.intakes);
                    syncCombinedSummaryCounters();
                    if (state.data && shouldKeepPolling(state.data.summary, state.intakes) && state.pollTimerId === null && !doc.hidden) {
                        scheduleNextPoll();
                    }
                    return state.intakes;
                })
                .catch(function () { return []; });
        }

        function buildDetailField(label, value) {
            var wrap = doc.createElement('div');
            wrap.className = 'kl-op-detail-field';
            var l = doc.createElement('span');
            l.className = 'kl-op-detail-label';
            l.textContent = label;
            var v = doc.createElement('span');
            v.className = 'kl-op-detail-val kl-tabular';
            v.textContent = value;
            wrap.appendChild(l);
            wrap.appendChild(v);
            return wrap;
        }

        function buildUnifiedOperationNode(op, isHistory, nowMs) {
            var article = doc.createElement('article');
            article.className = 'kl-op-item'
                + (!isHistory && op.operatorStatusCode === 'NEEDS_ATTENTION' ? ' is-attention' : '')
                + (!isHistory && op.awaitingCutoverConfirmation ? ' is-cutover' : '');
            article.setAttribute('role', 'listitem');
            article.setAttribute('data-operation-id', op.operationId || '');
            article.setAttribute('data-operation-type', op.operationType || '');

            var grid = doc.createElement('div');
            grid.className = 'kl-op-grid';

            // Col 1: Episode & Title + separate Publication pill
            var colEp = doc.createElement('div');
            colEp.className = 'kl-op-col';
            var epRow = doc.createElement('div');
            epRow.className = 'kl-op-episode-row';
            var epTitle = doc.createElement('span');
            epTitle.className = 'kl-op-episode-title';
            epTitle.textContent = formatEpisodeIdentity(op.episodeNumber, op.entryTitle, op.mediaAssetId || op.operationId);
            epRow.appendChild(epTitle);
            if (op.episodePublicationLabel) {
                var pubPill = doc.createElement('span');
                pubPill.className = 'kl-pub-pill'
                    + (op.episodePublicationStatus === 'PUBLISHED' ? ' is-published'
                        : (op.episodePublicationStatus === 'ARCHIVED' ? ' is-archived' : ''));
                pubPill.textContent = op.episodePublicationLabel;
                epRow.appendChild(pubPill);
            }
            colEp.appendChild(epRow);
            var titleDiv = doc.createElement('div');
            titleDiv.className = 'hls-subtext';
            titleDiv.textContent = op.titleName || 'Tài nguyên media';
            colEp.appendChild(titleDiv);
            grid.appendChild(colEp);

            // Col 2: Quality + concise secondary action label (filename moved into Chi tiết kỹ thuật)
            var colReq = doc.createElement('div');
            colReq.className = 'kl-op-col';
            var reqTitle = doc.createElement('div');
            reqTitle.className = 'kl-op-req-title kl-tabular';
            var tiersStr = formatTiers(op.requestedRenditions);
            reqTitle.textContent = tiersStr;
            colReq.appendChild(reqTitle);
            if (op.sourceAction && op.sourceAction !== 'INITIAL_ATTACH') {
                var actKind = doc.createElement('div');
                actKind.className = 'hls-subtext';
                actKind.textContent = SOURCE_ACTION_LABELS[op.sourceAction] || op.sourceAction;
                colReq.appendChild(actKind);
            }
            grid.appendChild(colReq);

            // Col 3: Simplified Status + Progress + Essential Actionable Explanation Only
            var colSt = doc.createElement('div');
            colSt.className = 'kl-op-col';
            var stBadge = doc.createElement('span');
            stBadge.className = 'kl-status';
            var dot = doc.createElement('span');
            dot.className = 'kl-dot is-' + (op.statusTone || 'neutral');
            var stLbl = doc.createElement('span');
            stLbl.textContent = op.operatorStatusLabel || op.operatorStatusCode || 'Chờ xử lý';
            stBadge.appendChild(dot);
            stBadge.appendChild(stLbl);
            colSt.appendChild(stBadge);

            if (!isHistory && typeof op.progressPercent === 'number' && isFinite(op.progressPercent)) {
                var progWrap = doc.createElement('div');
                progWrap.className = 'kl-op-progress-wrap';
                var track = doc.createElement('div');
                track.className = 'kl-progress-track';
                var fill = doc.createElement('div');
                fill.className = 'kl-progress-fill';
                fill.style.width = Math.max(0, Math.min(100, Math.round(op.progressPercent))) + '%';
                track.appendChild(fill);
                progWrap.appendChild(track);
                var pctNote = doc.createElement('div');
                pctNote.className = 'hls-subtext kl-tabular';
                if (typeof op.uploadedOffsetBytes === 'number' && typeof op.declaredSizeBytes === 'number' && op.declaredSizeBytes > 0) {
                    pctNote.textContent = Math.round(op.progressPercent) + '% đã lưu';
                } else if (op.activityUnconfirmed) {
                    pctNote.textContent = Math.round(op.progressPercent) + '% (ghi nhận lần cuối)';
                } else {
                    var etaPart = (typeof op.etaSeconds === 'number' && isFinite(op.etaSeconds) && progressUi)
                        ? (' · ' + progressUi.formatEtaVietnamese(op.etaSeconds))
                        : '';
                    pctNote.textContent = Math.round(op.progressPercent) + '%' + etaPart;
                }
                progWrap.appendChild(pctNote);
                colSt.appendChild(progWrap);
            }

            var conciseExplain = '';
            if (!isHistory) {
                if (op.awaitingCutoverConfirmation) {
                    conciseExplain = 'Chờ xác nhận chuyển đổi';
                } else if (op.awaitingFileReselection) {
                    conciseExplain = 'Chọn lại video để tiếp tục';
                } else if (op.activityUnconfirmed) {
                    conciseExplain = 'Chưa thể xác nhận đang chạy';
                } else if ((op.operatorStatusCode === 'NEEDS_ATTENTION' || op.statusTone === 'danger') && op.statusExplanation) {
                    conciseExplain = sanitizeText(op.statusExplanation);
                }
            }
            if (conciseExplain) {
                var expDiv = doc.createElement('div');
                expDiv.className = 'kl-op-status-explain'
                    + (op.statusTone === 'danger' ? ' is-danger' : (op.awaitingCutoverConfirmation ? ' is-success' : ''));
                expDiv.textContent = conciseExplain;
                colSt.appendChild(expDiv);
            }
            grid.appendChild(colSt);

            // Col 4: Authoritative Contextual Actions (NEVER inferred from UI labels, NEVER on history)
            var colAct = doc.createElement('div');
            colAct.className = 'kl-op-col kl-op-actions';
            var acts = op.actions || {};
            if (!isHistory) {
                if (acts.primaryAction === 'OPEN_CUTOVER' && acts.cutoverUrl) {
                    var cutLink = doc.createElement('a');
                    cutLink.className = 'kl-op-action-primary';
                    cutLink.setAttribute('href', acts.cutoverUrl);
                    cutLink.textContent = 'Mở chuyển đổi';
                    colAct.appendChild(cutLink);
                } else if (acts.primaryAction === 'RESUME_UPLOAD' && acts.bulkIntakeUrl) {
                    var resLink = doc.createElement('a');
                    resLink.className = 'kl-op-action-primary';
                    resLink.setAttribute('href', acts.bulkIntakeUrl);
                    resLink.textContent = 'Chọn lại video';
                    colAct.appendChild(resLink);
                } else if (acts.canRecoverRelocation && op.intakeId) {
                    var recBtn = doc.createElement('button');
                    recBtn.type = 'button';
                    recBtn.className = 'kl-op-action-primary';
                    recBtn.textContent = 'Dùng lại cùng tệp';
                    recBtn.disabled = state.mutating;
                    recBtn.addEventListener('click', function () { mutateIntake(op.intakeId, 'recover-relocation'); });
                    colAct.appendChild(recBtn);
                } else if (acts.canRetryIntake && op.intakeId) {
                    var retIntBtn = doc.createElement('button');
                    retIntBtn.type = 'button';
                    retIntBtn.className = 'kl-op-action-primary';
                    retIntBtn.textContent = 'Thử lại';
                    retIntBtn.disabled = state.mutating;
                    retIntBtn.addEventListener('click', function () { mutateIntake(op.intakeId, 'retry'); });
                    colAct.appendChild(retIntBtn);
                } else if (acts.canRetryJob && op.packagingJobId) {
                    var retJobBtn = doc.createElement('button');
                    retJobBtn.type = 'button';
                    retJobBtn.className = 'kl-op-action-primary';
                    retJobBtn.textContent = op.checkpointRetained ? 'Thử tải lên lại' : 'Thử lại';
                    retJobBtn.disabled = state.mutating;
                    retJobBtn.addEventListener('click', function () {
                        retryJob({ jobId: op.packagingJobId, checkpointRetained: !!op.checkpointRetained });
                    });
                    colAct.appendChild(retJobBtn);
                }

                if (acts.episodeAdminUrl && acts.primaryAction !== 'OPEN_CUTOVER') {
                    var openEp = doc.createElement('a');
                    openEp.className = 'kl-text-action is-muted';
                    openEp.setAttribute('href', acts.episodeAdminUrl);
                    openEp.textContent = 'Mở tập';
                    colAct.appendChild(openEp);
                }
                if (acts.canCancelJob && op.packagingJobId) {
                    var cJobBtn = doc.createElement('button');
                    cJobBtn.type = 'button';
                    cJobBtn.className = 'kl-text-action is-danger';
                    cJobBtn.textContent = 'Hủy';
                    cJobBtn.disabled = state.mutating;
                    cJobBtn.addEventListener('click', function () {
                        cancelJob({ jobId: op.packagingJobId, checkpointRetained: !!op.checkpointRetained });
                    });
                    colAct.appendChild(cJobBtn);
                }
                if (acts.canCancelIntake && op.intakeId) {
                    var cIntBtn = doc.createElement('button');
                    cIntBtn.type = 'button';
                    cIntBtn.className = 'kl-text-action is-danger';
                    cIntBtn.textContent = 'Hủy';
                    cIntBtn.disabled = state.mutating;
                    cIntBtn.addEventListener('click', function () { mutateIntake(op.intakeId, 'cancel'); });
                    colAct.appendChild(cIntBtn);
                }
                if (acts.canArchiveIntake && op.intakeId) {
                    var archBtn = doc.createElement('button');
                    archBtn.type = 'button';
                    archBtn.className = 'kl-text-action is-muted';
                    archBtn.textContent = 'Lưu trữ';
                    archBtn.disabled = state.mutating;
                    archBtn.addEventListener('click', function () { archiveIntake({ intakeId: op.intakeId }); });
                    colAct.appendChild(archBtn);
                }
            } else if (acts.episodeAdminUrl) {
                var histLink = doc.createElement('a');
                histLink.className = 'kl-text-action is-muted';
                histLink.setAttribute('href', acts.episodeAdminUrl);
                histLink.textContent = 'Mở tập';
                colAct.appendChild(histLink);
            }
            grid.appendChild(colAct);
            article.appendChild(grid);

            // Expandable Technical Details ("Chi tiết kỹ thuật") — strictly sanitized
            var diag = op.diagnostics || null;
            if (diag) {
                var det = doc.createElement('details');
                det.className = 'kl-disclosure kl-op-details';
                var sum = doc.createElement('summary');
                sum.textContent = 'Chi tiết kỹ thuật';
                det.appendChild(sum);

                var dGrid = doc.createElement('div');
                dGrid.className = 'kl-op-details-grid';
                if (op.originalFilename) {
                    dGrid.appendChild(buildDetailField('Tệp nguồn', op.originalFilename));
                }
                dGrid.appendChild(buildDetailField('Loại & Mã thao tác', (op.operationType || '—') + ' · ' + (op.operationId || '—')));
                var statesParts = [];
                if (diag.rawIntakeStatus) statesParts.push('Intake: ' + diag.rawIntakeStatus);
                if (diag.rawJobStatus) statesParts.push('Job: ' + diag.rawJobStatus);
                if (diag.rawReplacementStatus) statesParts.push('Replacement: ' + diag.rawReplacementStatus);
                dGrid.appendChild(buildDetailField('Trạng thái nội bộ', statesParts.length > 0 ? statesParts.join(' · ') : '—'));
                if (diag.progressPhase) {
                    dGrid.appendChild(buildDetailField('Giai đoạn xử lý', diag.progressPhase));
                }
                if (typeof diag.attemptCount === 'number' && typeof diag.maxAttempts === 'number' && diag.maxAttempts > 0) {
                    dGrid.appendChild(buildDetailField('Lượt thử', 'Lần ' + diag.attemptCount + '/' + diag.maxAttempts));
                }
                if (typeof op.uploadedOffsetBytes === 'number' && typeof op.declaredSizeBytes === 'number' && op.declaredSizeBytes > 0) {
                    dGrid.appendChild(buildDetailField('Dữ liệu đã lưu', formatBytesHuman(op.uploadedOffsetBytes) + ' / ' + formatBytesHuman(op.declaredSizeBytes)));
                }
                if (diag.encodingProfile || diag.intakeSourceMode) {
                    var profParts = [];
                    if (diag.encodingProfile) profParts.push(diag.encodingProfile);
                    if (diag.intakeSourceMode) profParts.push(diag.intakeSourceMode);
                    dGrid.appendChild(buildDetailField('Hồ sơ / Chế độ nguồn', profParts.join(' · ')));
                }
                if (diag.failureCode || diag.sanitizedFailureReason) {
                    var fTxt = (diag.failureCode ? ('[' + diag.failureCode + '] ') : '')
                        + (diag.sanitizedFailureReason ? sanitizeText(diag.sanitizedFailureReason) : '');
                    dGrid.appendChild(buildDetailField('Chẩn đoán lỗi', fTxt.trim() || '—'));
                }
                if (diag.linkageNote) {
                    dGrid.appendChild(buildDetailField('Liên kết nguồn / lịch sử', diag.linkageNote));
                }
                if (op.activityUnconfirmed) {
                    dGrid.appendChild(buildDetailField('Xác nhận tiến trình', 'Chưa thể xác nhận đang chạy (tín hiệu máy xử lý chậm/ngoại tuyến)'));
                }
                if (op.checkpointRetained) {
                    dGrid.appendChild(buildDetailField('Bản tạm cục bộ', 'Đang giữ bản mã hóa đã xác minh'));
                }
                var tsParts = [
                    op.activityUnconfirmed
                        ? ('Ghi nhận gần nhất: ' + formatTime(op.updatedAt || diag.updatedAt || op.createdAt))
                        : ('Tạo: ' + formatTime(diag.createdAt || op.createdAt))
                ];
                if (!op.activityUnconfirmed && (diag.updatedAt || op.updatedAt)) {
                    tsParts.push('Cập nhật: ' + formatTime(diag.updatedAt || op.updatedAt));
                }
                if (diag.heartbeatAt) tsParts.push('Tín hiệu: ' + formatTime(diag.heartbeatAt));
                if (diag.completedAt) tsParts.push('Kết thúc: ' + formatTime(diag.completedAt));
                dGrid.appendChild(buildDetailField('Mốc thời gian', tsParts.join(' · ')));

                det.appendChild(dGrid);
                article.appendChild(det);
            }
            return article;
        }

        function applyWorkspaceSnapshot(ws) {
            if (!ws || typeof ws !== 'object') return;
            state.workspace = ws;

            // 1. Atomic Worker Health update (single consistent snapshot — zero SSR/poll drift!)
            var whPanel = ws.workerHealth || null;
            if (whPanel && whPanel.telemetryAvailable && whPanel.primary) {
                state.workerHealth = whPanel.primary;
                renderWorkerHealthPanel(whPanel.primary);
                if (whLoadState) whLoadState.textContent = '';
            } else {
                state.workerHealth = null;
                renderWorkerHealthPanel(null);
                if (whLoadState) whLoadState.textContent = 'Không thể đọc thông số máy xử lý trong lần làm mới gần nhất.';
            }

            // 2. Combined accurate summary counters
            var sum = ws.summary || {};
            if (activeCountEl) activeCountEl.textContent = String(Number(sum.activeCount) || 0);
            if (waitingCountEl) waitingCountEl.textContent = String(Number(sum.waitingCount) || 0);
            if (failedCountEl) failedCountEl.textContent = String(Number(sum.needsAttentionCount) || 0);
            if (completedCountEl) completedCountEl.textContent = String(Number(sum.recentCompletedCount) || 0);

            // 3. Truthful bounded scope / refinement notice
            if (scopeNoticeEl) {
                var noticeText = ws.scopeNotice ? sanitizeText(ws.scopeNotice) : '';
                if (noticeText) {
                    scopeNoticeEl.textContent = noticeText;
                    scopeNoticeEl.hidden = false;
                } else {
                    scopeNoticeEl.textContent = '';
                    scopeNoticeEl.hidden = true;
                }
            }

            // 4. Single unified operation list
            var nowMs = Date.now();
            if (unifiedListEl) {
                unifiedListEl.replaceChildren();
                var items = Array.isArray(ws.items) ? ws.items : [];
                if (items.length === 0) {
                    var emptyDiv = doc.createElement('div');
                    emptyDiv.className = 'kl-ops-empty hls-subtext';
                    emptyDiv.textContent = 'Không có thao tác xử lý video nào phù hợp bộ lọc hiện tại.';
                    unifiedListEl.appendChild(emptyDiv);
                } else {
                    items.forEach(function (op) {
                        unifiedListEl.appendChild(buildUnifiedOperationNode(op, false, nowMs));
                    });
                }
            }

            // 5. Truthful pagination metadata (never advertises unreachable pages as navigable)
            var total = typeof ws.totalElements === 'number' ? ws.totalElements : 0;
            var totalPages = typeof ws.totalPages === 'number' ? ws.totalPages : 0;
            var reachableElements = typeof ws.reachableElements === 'number' ? ws.reachableElements : total;
            var reachablePages = typeof ws.reachablePages === 'number' ? ws.reachablePages : totalPages;
            var navPageCap = ws.paginationBounded ? Math.max(1, reachablePages) : Math.max(1, totalPages);
            if (pageSummary) {
                if (total === 0) {
                    pageSummary.textContent = '0 tác vụ';
                } else if (ws.paginationBounded) {
                    pageSummary.textContent = 'Trang ' + (state.page + 1) + '/' + navPageCap
                        + ' · ' + reachableElements + '/' + total + ' tác vụ';
                } else if (ws.searchBounded) {
                    pageSummary.textContent = 'Trang ' + (state.page + 1) + '/' + navPageCap
                        + ' · ' + total + ' kết quả (có giới hạn)';
                } else {
                    pageSummary.textContent = 'Trang ' + (state.page + 1) + '/' + navPageCap
                        + ' · ' + total + ' tác vụ';
                }
            }
            if (prevPageBtn) prevPageBtn.disabled = state.loading || state.page <= 0;
            if (nextPageBtn) nextPageBtn.disabled = state.loading || (state.page + 1) >= (ws.paginationBounded ? reachablePages : totalPages);

            // 6. Collapsed operational history (supports on-demand loading when skipped on collapsed poll ticks)
            var historyLoaded = ws.historyLoaded !== false;
            state.historyLoaded = historyLoaded;
            var history = Array.isArray(ws.history) ? ws.history : [];
            if (historySectionEl && historyListEl) {
                var totalHistoryCount = typeof sum.historyCount === 'number' ? sum.historyCount : history.length;
                if (!historyLoaded) {
                    if (totalHistoryCount <= 0) {
                        historySectionEl.hidden = true;
                        historyListEl.replaceChildren();
                        if (historySummaryEl) historySummaryEl.textContent = 'Lịch sử gần đây (0)';
                    } else {
                        historySectionEl.hidden = false;
                        if (historySummaryEl) historySummaryEl.textContent = 'Lịch sử gần đây (' + totalHistoryCount + ')';
                    }
                } else if (history.length === 0) {
                    historySectionEl.hidden = true;
                    historyListEl.replaceChildren();
                    if (historySummaryEl) historySummaryEl.textContent = 'Lịch sử gần đây (0)';
                } else {
                    historySectionEl.hidden = false;
                    if (historySummaryEl) {
                        var hTotal = totalHistoryCount > history.length
                            ? (history.length + '/' + totalHistoryCount)
                            : String(history.length);
                        historySummaryEl.textContent = 'Lịch sử gần đây (' + hTotal + ')';
                    }
                    historyListEl.replaceChildren();
                    history.forEach(function (op) {
                        historyListEl.appendChild(buildUnifiedOperationNode(op, true, nowMs));
                    });
                }
            }

            // 6. Adaptive polling gate (ONE request per poll tick, stops when idle)
            var keepPolling = !!sum.hasActiveWork || (Number(sum.activeCount) || 0) > 0 || (Number(sum.waitingCount) || 0) > 0;
            if (keepPolling) {
                scheduleNextPoll();
            } else {
                stopPolling('Hàng đợi đang rảnh — đã dừng tự động cập nhật.');
                state.pollAttempts = 0;
            }
        }

        function loadWorkspace(opts) {
            opts = opts || {};
            var isPoll = !!opts.isPoll;
            if (isPoll && (state.loading || state.mutating)) return Promise.resolve(state.workspace);
            var mySeq = ++state.requestSeq;
            if (!isPoll) state.loading = true;

            var includeHistory = typeof opts.includeHistory === 'boolean'
                ? opts.includeHistory
                : (!isPoll || !!(historySectionEl && historySectionEl.open));

            var qs = '?status=' + encodeURIComponent(state.statusFilter)
                + '&q=' + encodeURIComponent(state.query || '')
                + '&page=' + encodeURIComponent(String(state.page))
                + '&size=' + encodeURIComponent(String(state.size))
                + (includeHistory ? '' : '&includeHistory=false');

            return fetchFn(workspaceApi + qs, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return (typeof resp.text === 'function' ? resp.text() : Promise.resolve('')).then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (state.destroyed || mySeq < state.latestAppliedSeq) return state.workspace;
                    if (!resp.ok || !parsed) {
                        state.consecutiveErrors += 1;
                        if (state.consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                            stopPolling('Tạm dừng tự động cập nhật do lỗi kết nối. Nhấn "Làm mới" để thử lại.');
                        } else if (isPoll) {
                            scheduleNextPoll();
                        }
                        if (!isPoll) showAlert('error', (parsed && parsed.message) || 'Không thể tải hàng đợi xử lý media.');
                        return null;
                    }
                    state.latestAppliedSeq = mySeq;
                    state.consecutiveErrors = 0;
                    if (!isPoll) state.loading = false;
                    applyWorkspaceSnapshot(parsed);
                    return parsed;
                });
            }).catch(function () {
                if (state.destroyed || mySeq < state.latestAppliedSeq) return null;
                state.consecutiveErrors += 1;
                if (state.consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    stopPolling('Tạm dừng tự động cập nhật do lỗi mạng.');
                } else if (isPoll) {
                    scheduleNextPoll();
                } else {
                    showAlert('error', 'Lỗi mạng khi tải hàng đợi xử lý media.');
                }
                return null;
            }).finally(function () {
                if (!isPoll) state.loading = false;
            });
        }

        function loadPage(opts) {
            if (isUnifiedMode) {
                return loadWorkspace(opts);
            }
            opts = opts || {};
            var isPoll = !!opts.isPoll;
            if (isPoll && (state.loading || state.mutating)) return Promise.resolve(state.data);
            var mySeq = ++state.requestSeq;
            if (!isPoll) state.loading = true;

            var includeHistory = typeof opts.includeHistory === 'boolean'
                ? opts.includeHistory
                : (!isPoll || !!(historySectionEl && historySectionEl.open));

            var qs = '?status=' + encodeURIComponent(state.statusFilter)
                + '&q=' + encodeURIComponent(state.query || '')
                + '&page=' + encodeURIComponent(String(state.page))
                + '&size=' + encodeURIComponent(String(state.size))
                + (includeHistory ? '' : '&includeHistory=false');

            loadIntakesIfConfigured();

            return fetchFn(apiBase + qs, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return resp.text().then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (state.destroyed || mySeq < state.latestAppliedSeq) return state.data;
                    if (!resp.ok || !parsed) {
                        state.consecutiveErrors += 1;
                        if (state.consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                            stopPolling('Tạm dừng tự động cập nhật do lỗi kết nối. Nhấn "Làm mới" để thử lại.');
                        } else if (isPoll) {
                            scheduleNextPoll();
                        }
                        if (!isPoll) showAlert('error', (parsed && parsed.message) || 'Không thể tải hàng đợi xử lý media.');
                        return null;
                    }
                    state.latestAppliedSeq = mySeq;
                    state.consecutiveErrors = 0;
                    if (!isPoll) state.loading = false;
                    state.data = parsed;
                    renderSummary(parsed.summary);
                    renderTable(parsed);
                    if (shouldKeepPolling(parsed.summary, state.intakes)) {
                        scheduleNextPoll();
                    } else {
                        stopPolling('Hàng đợi đang rảnh — đã dừng tự động cập nhật.');
                        state.pollAttempts = 0;
                    }
                    return parsed;
                });
            }).catch(function () {
                if (state.destroyed || mySeq < state.latestAppliedSeq) return null;
                state.consecutiveErrors += 1;
                if (state.consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    stopPolling('Tạm dừng tự động cập nhật do lỗi mạng.');
                } else if (isPoll) {
                    scheduleNextPoll();
                } else {
                    showAlert('error', 'Lỗi mạng khi tải hàng đợi xử lý media.');
                }
                return null;
            }).finally(function () {
                if (!isPoll) state.loading = false;
            });
        }

        function cancelJob(item) {
            if (state.mutating || !item || !item.jobId) return;
            var confirmFn = deps.confirm || (typeof window !== 'undefined' && window.confirm ? window.confirm.bind(window) : null);
            if (typeof confirmFn === 'function') {
                var msg = item.checkpointRetained
                    ? 'Hủy tác vụ này sẽ dừng xử lý và xóa bản mã hóa cục bộ đang lưu tạm. Gói đang phát (nếu có) không bị ảnh hưởng. Tiếp tục?'
                    : 'Bạn có chắc chắn muốn hủy tác vụ này? Các tập phim khác trong hàng đợi sẽ không bị ảnh hưởng.';
                if (!confirmFn(msg)) return;
            }
            state.mutating = true;
            showAlert('', '');
            return fetchFn(apiBase + '/' + encodeURIComponent(item.jobId) + '/cancel', {
                method: 'POST',
                credentials: 'same-origin',
                headers: getCsrfHeaders(),
                body: JSON.stringify({ reason: 'Hủy bởi quản trị viên từ Hàng đợi xử lý media.' })
            }).then(function (resp) {
                return resp.text().then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (!resp.ok) {
                        showAlert('error', (parsed && parsed.message) || 'Không thể hủy tác vụ.');
                    } else {
                        showAlert('info', 'Đã hủy tác vụ đã chọn. Các tập phim khác vẫn tiếp tục bình thường.');
                    }
                    return loadPage({ isPoll: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi hủy tác vụ.');
            }).finally(function () {
                state.mutating = false;
            });
        }

        function retryJob(item) {
            if (state.mutating || !item || !item.jobId) return;
            state.mutating = true;
            showAlert('', '');
            var key = 'ops-retry-' + item.jobId + '-' + Date.now().toString(36);
            return fetchFn(apiBase + '/' + encodeURIComponent(item.jobId) + '/retry', {
                method: 'POST',
                credentials: 'same-origin',
                headers: getCsrfHeaders(),
                body: JSON.stringify({ idempotencyKey: key })
            }).then(function (resp) {
                return resp.text().then(function (txt) {
                    var parsed = null;
                    try { parsed = txt ? JSON.parse(txt) : null; } catch (_) {}
                    if (!resp.ok) {
                        showAlert('error', (parsed && parsed.message) || 'Không thể đưa tác vụ vào hàng đợi lại.');
                    } else if (parsed && parsed.outcome === 'ALREADY_SATISFIED') {
                        showAlert('info', sanitizeText(parsed.detail) || 'Tất cả chất lượng yêu cầu đã sẵn sàng trên gói HLS hiện tại — không cần xử lý lại.');
                    } else {
                        showAlert('success', item.checkpointRetained
                            ? 'Đã đưa vào hàng đợi thử tải lên lại (sẽ tự dùng bản mã hóa cục bộ nếu còn hợp lệ).'
                            : 'Đã đưa tác vụ vào hàng đợi xử lý lại.');
                    }
                    state.pollAttempts = 0;
                    return loadPage({ isPoll: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi thử lại tác vụ.');
            }).finally(function () {
                state.mutating = false;
            });
        }

        filterButtons.forEach(function (btn) {
            btn.addEventListener('click', function () {
                state.statusFilter = btn.getAttribute('data-status-filter') || 'ALL';
                state.page = 0;
                filterButtons.forEach(function (b) {
                    if (b === btn) b.classList.add('is-active');
                    else b.classList.remove('is-active');
                });
                stopPolling('');
                loadPage({ isPoll: false });
            });
        });

        if (searchForm) {
            searchForm.addEventListener('submit', function (e) {
                if (e && typeof e.preventDefault === 'function') e.preventDefault();
                state.query = searchInput ? String(searchInput.value || '').trim() : '';
                state.page = 0;
                stopPolling('');
                loadPage({ isPoll: false });
            });
        }
        if (workerDetails && typeof workerDetails.addEventListener === 'function' && !isUnifiedMode) {
            workerDetails.addEventListener('toggle', function () {
                if (workerDetails.open) {
                    loadWorkerHealthOnDemand();
                }
            });
        }
        if (historySectionEl && typeof historySectionEl.addEventListener === 'function' && isUnifiedMode) {
            historySectionEl.addEventListener('toggle', function () {
                if (historySectionEl.open && !state.historyLoaded) {
                    loadWorkspace({ isPoll: false, includeHistory: true });
                }
            });
        }
        if (refreshBtn) {
            refreshBtn.addEventListener('click', function () {
                state.pollAttempts = 0;
                state.consecutiveErrors = 0;
                stopPolling('');
                loadPage({ isPoll: false });
                if (!isUnifiedMode) {
                    loadWorkerHealthOnDemand();
                }
            });
        }
        if (prevPageBtn) {
            prevPageBtn.addEventListener('click', function () {
                if (state.page > 0) {
                    state.page -= 1;
                    stopPolling('');
                    loadPage({ isPoll: false });
                }
            });
        }
        if (nextPageBtn) {
            nextPageBtn.addEventListener('click', function () {
                state.page += 1;
                stopPolling('');
                loadPage({ isPoll: false });
            });
        }

        var hasActiveWorkNow = function () {
            if (isUnifiedMode) {
                var s = state.workspace && state.workspace.summary ? state.workspace.summary : null;
                return !!(s && (s.hasActiveWork || (Number(s.activeCount) || 0) > 0 || (Number(s.waitingCount) || 0) > 0));
            }
            return !!(state.data && shouldKeepPolling(state.data.summary, state.intakes));
        };

        var onVisibility = function () {
            if (doc.hidden) {
                if (hasActiveWorkNow()) {
                    stopPolling('Tab đang ẩn — tạm dừng tự động làm mới.');
                } else {
                    stopPolling('');
                }
            } else if (hasActiveWorkNow()) {
                state.consecutiveErrors = 0;
                loadPage({ isPoll: true });
            }
        };
        if (typeof doc.addEventListener === 'function') {
            doc.addEventListener('visibilitychange', onVisibility);
        }
        var destroy = function () {
            state.destroyed = true;
            stopPolling('');
            if (typeof doc.removeEventListener === 'function') {
                doc.removeEventListener('visibilitychange', onVisibility);
            }
        };
        if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
            window.addEventListener('pagehide', destroy);
        }

        // Hydrate from SSR snapshot in unified mode to avoid redundant immediate fetch on page load!
        var hydratedFromSsr = false;
        if (isUnifiedMode && initialWorkspaceScriptEl && initialWorkspaceScriptEl.textContent) {
            try {
                var initialWs = JSON.parse(initialWorkspaceScriptEl.textContent);
                if (initialWs && typeof initialWs === 'object' && initialWs.summary) {
                    applyWorkspaceSnapshot(initialWs);
                    hydratedFromSsr = true;
                }
            } catch (_) {
                hydratedFromSsr = false;
            }
        }
        if (!hydratedFromSsr) {
            loadPage({ isPoll: false });
        }

        return {
            state: state,
            loadPage: loadPage,
            loadWorkspace: loadWorkspace,
            applyWorkspaceSnapshot: applyWorkspaceSnapshot,
            loadWorkerHealthOnDemand: loadWorkerHealthOnDemand,
            renderWorkerHealthPanel: renderWorkerHealthPanel,
            cancelJob: cancelJob,
            retryJob: retryJob,
            archiveIntake: archiveIntake,
            destroy: destroy
        };
    }

    var exported = {
        isResolvedOrTerminalIntake: isResolvedOrTerminalIntake,
        summarizeIntakeCounts: summarizeIntakeCounts,
        shouldKeepPolling: shouldKeepPolling,
        resolveQueueSummaryWorkerMeta: resolveQueueSummaryWorkerMeta,
        resolveWorkerHealthPresentation: resolveWorkerHealthPresentation,
        formatTiers: formatTiers,
        formatEpisodeIdentity: formatEpisodeIdentity,
        sanitizeText: sanitizeText,
        initMediaOperationsQueue: initMediaOperationsQueue
    };
    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminMediaOperations = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', function () {
                initMediaOperationsQueue(document);
            });
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
