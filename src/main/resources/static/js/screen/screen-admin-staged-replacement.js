(function (root) {
    'use strict';

    var POLL_SCHEDULE_MS = [4000, 8000, 15000, 30000];
    var MAX_POLL_ATTEMPTS = 30;
    var MAX_CONSECUTIVE_POLL_ERRORS = 3;

    var WINDOWS_ABS_PATH_RE = /[A-Za-z]:\\[^\s"'<>|]+/g;
    var UNIX_ABS_PATH_RE = /(?<![A-Za-z0-9._-])\/(?:[A-Za-z0-9._-]+\/){2,}[^\s"'<>|]*/g;

    var STATE_META = {
        NONE: {
            key: 'NONE',
            label: 'Không có bản thay thế',
            badgeClass: 'hls-badge-muted',
            active: false,
            terminal: false,
            description: 'Chưa có bản video thay thế nào đang chờ xử lý.'
        },
        STAGED: {
            key: 'STAGED',
            label: 'Đang chuẩn bị bản mới',
            badgeClass: 'hls-badge-info',
            active: true,
            terminal: false,
            description: 'Hệ thống đang kiểm tra tệp nguồn, đăng ký âm thanh gốc và khởi tạo đóng gói bản video thay thế. Người xem vẫn xem bản hiện tại.'
        },
        PACKAGING: {
            key: 'PACKAGING',
            label: 'Đang xử lý bản thay thế',
            badgeClass: 'hls-badge-info',
            active: true,
            terminal: false,
            description: 'Đang mã hóa và đóng gói Hybrid HLS cho bản video thay thế. Người xem vẫn xem bản hiện tại.'
        },
        READY_FOR_CUTOVER: {
            key: 'READY_FOR_CUTOVER',
            label: 'Sẵn sàng chuyển sang video mới',
            badgeClass: 'hls-badge-success',
            active: false,
            terminal: false,
            description: 'Bản video thay thế đã sẵn sàng phát sóng. Người xem vẫn xem bản hiện tại cho đến khi bạn xác nhận chuyển sang video mới.'
        },
        CUTOVER_COMMITTED: {
            key: 'CUTOVER_COMMITTED',
            label: 'Đã chuyển sang video mới',
            badgeClass: 'hls-badge-success',
            active: false,
            terminal: true,
            description: 'Tập phim đã được chuyển sang phát bản video mới thành công. Tập phim, đường dẫn (slug), bình luận và phụ đề được giữ nguyên.'
        },
        FAILED: {
            key: 'FAILED',
            label: 'Xử lý thất bại',
            badgeClass: 'hls-badge-danger',
            active: false,
            terminal: true,
            description: 'Không thể hoàn tất bản video thay thế. Video đang phát hiện tại hoàn toàn không bị ảnh hưởng.'
        },
        CANCELLED: {
            key: 'CANCELLED',
            label: 'Đã hủy',
            badgeClass: 'hls-badge-muted',
            active: false,
            terminal: true,
            description: 'Bản video thay thế đã được hủy. Video đang phát hiện tại vẫn được giữ nguyên.'
        },
        SUPERSEDED: {
            key: 'SUPERSEDED',
            label: 'Đã thay bằng bản mới hơn',
            badgeClass: 'hls-badge-muted',
            active: false,
            terminal: true,
            description: 'Bản thay thế này đã được thay thế bởi một bản thử lại hoặc yêu cầu mới hơn.'
        }
    };

    function computePollDelayMs(attemptIndex) {
        var idx = Math.max(0, Math.min(attemptIndex, POLL_SCHEDULE_MS.length - 1));
        return POLL_SCHEDULE_MS[idx];
    }

    function sanitizeMessage(raw, fallback) {
        if (!raw) return fallback || '';
        var text = String(raw)
            .replace(WINDOWS_ABS_PATH_RE, '[local-media]')
            .replace(UNIX_ABS_PATH_RE, '[local-media]')
            .replace(/\s{2,}/g, ' ')
            .trim();
        if (!text) return fallback || '';
        if (text.length > 280) {
            return text.slice(0, 280) + '…';
        }
        return text;
    }

    function resolveReplacementStateMeta(detail) {
        if (!detail || !detail.status) {
            return STATE_META.NONE;
        }
        var key = String(detail.status).toUpperCase();
        return STATE_META[key] || {
            key: key,
            label: key,
            badgeClass: 'hls-badge-neutral',
            active: false,
            terminal: false,
            description: ''
        };
    }

    function resolveOptionalDubMeta(detail) {
        if (!detail || !detail.optionalDubStatus || detail.optionalDubStatus === 'NONE') {
            return null;
        }
        var status = String(detail.optionalDubStatus).toUpperCase();
        if (status === 'PENDING') {
            return {
                status: 'PENDING',
                level: 'info',
                blocksCutover: true,
                label: 'Lồng tiếng tùy chọn: Đang chờ xử lý',
                message: 'File lồng tiếng tùy chọn đang được đóng gói. Hệ thống sẽ hoàn tất kiểm tra trước khi cho phép chuyển sang video mới.'
            };
        }
        if (status === 'READY') {
            return {
                status: 'READY',
                level: 'success',
                blocksCutover: false,
                label: 'Lồng tiếng tùy chọn: Sẵn sàng',
                message: 'File lồng tiếng tùy chọn đã sẵn sàng và sẽ được áp dụng cùng bản video mới.'
            };
        }
        if (status === 'FAILED') {
            var reason = detail.dubFailureReason
                ? (' (' + sanitizeMessage(detail.dubFailureReason, '') + ')')
                : '';
            return {
                status: 'FAILED',
                level: 'warning',
                blocksCutover: false,
                label: 'Lồng tiếng tùy chọn: Thất bại (không chặn bản công khai)',
                message: 'Không thể xử lý file lồng tiếng tùy chọn' + reason + '. Bản video và âm thanh gốc công khai vẫn có thể chuyển sang video mới bình thường.'
            };
        }
        return null;
    }

    function shouldPollReplacement(detail) {
        if (!detail || !detail.status) return false;
        var st = String(detail.status).toUpperCase();
        if (st === 'STAGED' || st === 'PACKAGING') {
            return true;
        }
        if (st === 'READY_FOR_CUTOVER' && detail.optionalDubStatus === 'PENDING') {
            return true;
        }
        return false;
    }

    function canRecoverReplacement(detail) {
        if (!detail || !detail.status) return false;
        var st = String(detail.status).toUpperCase();
        return st === 'STAGED' || st === 'PACKAGING';
    }

    function canCancelReplacement(detail) {
        if (!detail || !detail.status) return false;
        var st = String(detail.status).toUpperCase();
        return st === 'STAGED' || st === 'PACKAGING' || st === 'READY_FOR_CUTOVER';
    }

    function canCommitCutover(detail) {
        if (!detail || !detail.status) return false;
        var st = String(detail.status).toUpperCase();
        if (st !== 'READY_FOR_CUTOVER') return false;
        if (detail.optionalDubStatus === 'PENDING') return false;
        return true;
    }

    function isStaleReplacementResponse(incomingDetail, currentDetail) {
        if (!incomingDetail || !currentDetail) return false;
        if (incomingDetail.replacementId && currentDetail.replacementId
                && incomingDetail.replacementId === currentDetail.replacementId) {
            var inVer = typeof incomingDetail.persistenceVersion === 'number' ? incomingDetail.persistenceVersion : null;
            var curVer = typeof currentDetail.persistenceVersion === 'number' ? currentDetail.persistenceVersion : null;
            if (inVer !== null && curVer !== null && inVer < curVer) {
                return true;
            }
            var curMeta = resolveReplacementStateMeta(currentDetail);
            var inMeta = resolveReplacementStateMeta(incomingDetail);
            if (curMeta.terminal && !inMeta.terminal) {
                return true;
            }
        }
        var inGen = typeof incomingDetail.candidateGeneration === 'number' ? incomingDetail.candidateGeneration : null;
        var curGen = typeof currentDetail.candidateGeneration === 'number' ? currentDetail.candidateGeneration : null;
        if (inGen !== null && curGen !== null && inGen < curGen) {
            return true;
        }
        return false;
    }

    function generateIdempotencyKey(prefix) {
        var base = prefix || 'staged-repl';
        if (typeof crypto !== 'undefined' && crypto && typeof crypto.randomUUID === 'function') {
            return base + '-' + crypto.randomUUID();
        }
        var rand = Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10);
        return base + '-' + Date.now().toString(36) + '-' + rand;
    }

    function buildStagePayload(options) {
        var opts = options || {};
        var payload = {
            idempotencyKey: opts.idempotencyKey,
            candidateVideoRelativePath: opts.candidateVideoRelativePath,
            originalAudioLanguage: opts.originalAudioLanguage || 'zh',
            originalAudioLabel: opts.originalAudioLabel || 'Âm thanh gốc',
            archiveSupersededOriginalAudio: opts.archiveSupersededOriginalAudio !== false,
            updateDurationOnCutover: false
        };
        if (opts.candidateDubbedAudioRelativePath) {
            payload.candidateDubbedAudioRelativePath = opts.candidateDubbedAudioRelativePath;
            payload.dubbedAudioLanguage = opts.dubbedAudioLanguage || 'vi';
            payload.dubbedAudioLabel = opts.dubbedAudioLabel || 'Lồng tiếng';
        }
        if (opts.supersedesReplacementId) {
            payload.supersedesReplacementId = opts.supersedesReplacementId;
        }
        if (Array.isArray(opts.requestedVideoRenditions) && opts.requestedVideoRenditions.length > 0) {
            payload.requestedVideoRenditions = opts.requestedVideoRenditions;
        }
        if (opts.encodingProfile && typeof opts.encodingProfile === 'string' && opts.encodingProfile.trim()) {
            payload.encodingProfile = opts.encodingProfile.trim();
        }
        return payload;
    }

    function buildCutoverPayload(detail, updateDurationOnCutover) {
        var payload = {
            updateDurationOnCutover: !!updateDurationOnCutover
        };
        if (detail && typeof detail.candidateGeneration === 'number') {
            payload.expectedGeneration = detail.candidateGeneration;
        }
        if (detail && typeof detail.persistenceVersion === 'number') {
            payload.expectedPersistenceVersion = detail.persistenceVersion;
        }
        return payload;
    }

    function formatReplacementApiError(httpStatus, payload) {
        var code = payload && payload.code ? String(payload.code) : '';
        var rawMsg = payload && payload.message ? String(payload.message) : '';

        if (httpStatus === 503 || code === 'STAGED_REPLACEMENT_DISABLED' || code === 'LOCAL_FIRST_DISABLED') {
            return {
                disabled: true,
                conflict: false,
                level: 'warning',
                code: code || 'STAGED_REPLACEMENT_DISABLED',
                message: sanitizeMessage(rawMsg, 'Tính năng thay thế video có kiểm soát hiện đang tắt trên máy chủ.')
            };
        }
        if (httpStatus === 401) {
            return {
                disabled: false,
                conflict: false,
                level: 'error',
                code: 'UNAUTHORIZED',
                message: 'Phiên đăng nhập quản trị đã hết hạn. Vui lòng tải lại trang và đăng nhập lại.'
            };
        }
        if (httpStatus === 403) {
            if (code === 'LOOPBACK_ORIGIN_REQUIRED') {
                return {
                    disabled: false,
                    conflict: false,
                    level: 'warning',
                    code: code,
                    message: sanitizeMessage(rawMsg, 'Thao tác thay thế video Local-First chỉ được phép thực thi từ máy cục bộ (loopback).')
                };
            }
            return {
                disabled: false,
                conflict: false,
                level: 'error',
                code: code || 'FORBIDDEN',
                message: sanitizeMessage(rawMsg, 'Không có quyền thực hiện thao tác hoặc mã bảo mật CSRF đã hết hạn. Vui lòng tải lại trang.')
            };
        }
        if (httpStatus === 404 || code === 'NOT_FOUND') {
            return {
                disabled: false,
                conflict: false,
                level: 'error',
                code: 'NOT_FOUND',
                message: sanitizeMessage(rawMsg, 'Không tìm thấy tập phim hoặc bản video thay thế tương ứng.')
            };
        }
        if (httpStatus === 409) {
            return {
                disabled: false,
                conflict: true,
                level: 'warning',
                code: code || 'CONFLICT',
                message: sanitizeMessage(rawMsg, 'Trạng thái bản thay thế đã thay đổi. Hệ thống đã đồng bộ lại dữ liệu mới nhất.')
            };
        }
        if (httpStatus === 400) {
            return {
                disabled: false,
                conflict: false,
                level: 'error',
                code: code || 'INVALID_REPLACEMENT_REQUEST',
                message: sanitizeMessage(rawMsg, 'Yêu cầu thay thế video không hợp lệ. Vui lòng kiểm tra lại tệp đã chọn.')
            };
        }
        return {
            disabled: false,
            conflict: false,
            level: 'error',
            code: code || ('HTTP_' + httpStatus),
            message: sanitizeMessage(rawMsg, 'Thao tác thay thế video thất bại (HTTP ' + httpStatus + ').')
        };
    }

    function partitionLocalSources(data) {
        if (!data || typeof data !== 'object' || Array.isArray(data)) {
            return { valid: false, enabled: true, videos: [], audios: [] };
        }
        if (data.enabled === false) {
            return { valid: true, enabled: false, videos: [], audios: [] };
        }
        if (!Array.isArray(data.sources)) {
            return { valid: false, enabled: true, videos: [], audios: [] };
        }
        var videos = [];
        var audios = [];
        data.sources.forEach(function (item) {
            if (!item || typeof item !== 'object') return;
            if (typeof item.relativePath !== 'string' || !item.relativePath.trim()) return;
            if (item.mediaKind === 'VIDEO') {
                videos.push(item);
            } else if (item.mediaKind === 'AUDIO') {
                audios.push(item);
            }
        });
        return { valid: true, enabled: true, videos: videos, audios: audios };
    }

    function formatFileSizeBytes(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MiB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GiB';
    }

    function formatDurationSeconds(sec) {
        if (typeof sec !== 'number' || !isFinite(sec) || sec <= 0) return 'Chưa có';
        var rounded = Math.round(sec);
        var mins = Math.floor(rounded / 60);
        var rem = rounded % 60;
        var mm = mins < 10 ? ('0' + mins) : String(mins);
        var ss = rem < 10 ? ('0' + rem) : String(rem);
        return rounded + ' giây (' + mm + ':' + ss + ')';
    }

    function shortId(uuid) {
        if (!uuid) return '—';
        var str = String(uuid);
        return str.length > 12 ? (str.slice(0, 8) + '…') : str;
    }

    function getCsrfHeaders() {
        var headers = {};
        if (typeof document === 'undefined' || !document.querySelector) return headers;
        var tokenMeta = document.querySelector('meta[name="_csrf"]');
        var headerMeta = document.querySelector('meta[name="_csrf_header"]');
        if (tokenMeta && headerMeta) {
            var token = tokenMeta.getAttribute('content');
            var header = headerMeta.getAttribute('content');
            if (token && header) {
                headers[header] = token;
            }
        }
        return headers;
    }

    function parseJsonSafely(resp) {
        return resp.text().then(function (txt) {
            if (!txt) return null;
            try {
                return JSON.parse(txt);
            } catch (e) {
                return { message: '' };
            }
        });
    }

    function isNonRetryablePollError(httpStatus, formattedErr) {
        if (formattedErr && formattedErr.disabled) return true;
        return httpStatus === 401 || httpStatus === 403 || httpStatus === 404 || httpStatus === 503;
    }

    function matchesPinnedCutoverTarget(detail, pinned) {
        if (!detail || !pinned) return false;
        if (!canCommitCutover(detail)) return false;
        return detail.replacementId === pinned.replacementId
                && detail.candidateGeneration === pinned.candidateGeneration
                && detail.persistenceVersion === pinned.persistenceVersion;
    }

    function initStagedReplacementAdmin(initOptions) {
        if (typeof document === 'undefined') return null;
        var section = document.getElementById('stagedReplacementSection');
        if (!section) return null;

        var replacementApi = section.getAttribute('data-replacement-api');
        if (!replacementApi) return null;

        initOptions = initOptions || {};
        var reloadPageFn = typeof initOptions.reloadPage === 'function'
            ? initOptions.reloadPage
            : function () {
                if (typeof window !== 'undefined' && window.location && typeof window.location.reload === 'function') {
                    window.location.reload();
                }
            };

        var localFirstApi = section.getAttribute('data-local-first-api') || '';
        var defaultOriginalAudioName = section.getAttribute('data-default-original-audio-name') || 'Âm thanh gốc';
        var defaultDubbedAudioName = section.getAttribute('data-default-dubbed-audio-name') || 'Lồng tiếng';
        var initialActiveVideoId = section.getAttribute('data-active-video-asset-id') || null;
        var initialSsrActiveVideoId = initialActiveVideoId;
        var initialActiveDurationAttr = section.getAttribute('data-active-duration-seconds');
        var initialActiveDuration = initialActiveDurationAttr && !isNaN(Number(initialActiveDurationAttr))
            ? Number(initialActiveDurationAttr)
            : null;

        var openBtn = document.getElementById('openStagedReplacementBtn');
        var manualRefreshBtn = document.getElementById('stagedReplManualRefreshBtn');
        var statusBadge = document.getElementById('stagedReplStatusBadge');
        var alertBox = document.getElementById('stagedReplAlert');
        var errorBanner = document.getElementById('stagedReplErrorBanner');

        var drawer = document.getElementById('stagedReplacementDrawer');
        var refreshSourcesBtn = document.getElementById('stagedReplRefreshSourcesBtn');
        var sourcesStatusText = document.getElementById('stagedReplSourcesStatusText');
        var form = document.getElementById('stagedReplacementForm');
        var videoSelect = document.getElementById('stagedReplVideoSelect');
        var selectedVideoMeta = document.getElementById('stagedReplSelectedVideoMeta');
        var encodingProfileSelect = document.getElementById('stagedReplEncodingProfile');
        var dubSelect = document.getElementById('stagedReplDubSelect');
        var selectedDubMeta = document.getElementById('stagedReplSelectedDubMeta');
        var startBtn = document.getElementById('stagedReplStartBtn');
        var cancelDrawerBtn = document.getElementById('stagedReplCancelDrawerBtn');

        var statusCard = document.getElementById('stagedReplStatusCard');
        var candidateFileEl = document.getElementById('stagedReplCandidateFile');
        var stateDescEl = document.getElementById('stagedReplStateDescription');
        var candidateMetaEl = document.getElementById('stagedReplCandidateMeta');
        var progressWrap = document.getElementById('stagedReplProgressWrap');
        var progressMessage = document.getElementById('stagedReplProgressMessage');
        var progressTrack = document.getElementById('stagedReplProgressTrack');
        var progressBar = document.getElementById('stagedReplProgressBar');
        var progressMetrics = document.getElementById('stagedReplProgressMetrics');
        var progressTiers = document.getElementById('stagedReplProgressTiers');
        var progressStaleNote = document.getElementById('stagedReplProgressStaleNote');
        var pollingNote = document.getElementById('stagedReplPollingNote');
        var HlsProgressUi = (typeof window !== 'undefined' && window.ScreenAdminHlsProgress)
            || (typeof globalThis !== 'undefined' && globalThis.ScreenAdminHlsProgress)
            || null;
        var probeCache = {};
        var probeSeq = 0;
        var renditionController = null;
        if (HlsProgressUi && typeof HlsProgressUi.bindRenditionSelector === 'function' && document.getElementById('stagedReplTier1080p')) {
            renditionController = HlsProgressUi.bindRenditionSelector({
                checkboxes: {
                    '2160p': document.getElementById('stagedReplTier2160p'),
                    '1080p': document.getElementById('stagedReplTier1080p'),
                    '720p': document.getElementById('stagedReplTier720p')
                },
                reasonEls: {
                    '2160p': document.getElementById('stagedReplTier2160pReason'),
                    '1080p': document.getElementById('stagedReplTier1080pReason'),
                    '720p': document.getElementById('stagedReplTier720pReason')
                },
                sourceSummaryEl: document.getElementById('stagedReplRenditionSourceSummary'),
                profileSelectEl: encodingProfileSelect,
                compatNoticeEl: document.getElementById('stagedReplRenditionCompatNote'),
                resetBtn: document.getElementById('stagedReplRenditionResetBtn'),
                estimateEl: document.getElementById('stagedReplRenditionEstimate'),
                warningEl: document.getElementById('stagedReplRenditionWarning'),
                errorEl: document.getElementById('stagedReplRenditionError')
            }, {
                recommend4kPlus1080p: true,
                onSelectionChange: function (selected) {
                    if (typeof state !== 'undefined' && state) {
                        resetStageIdempotencyKey();
                        if (startBtn && !state.mutating && !state.featureDisabled && !state.reloadTriggered) {
                            startBtn.disabled = selected.length === 0;
                        }
                    }
                }
            });
        }
        var dubNotice = document.getElementById('stagedReplDubNotice');
        var warningsBox = document.getElementById('stagedReplWarningsBox');
        var warningsList = document.getElementById('stagedReplWarningsList');
        var cutoverBtn = document.getElementById('stagedReplCutoverBtn');
        var recoverBtn = document.getElementById('stagedReplRecoverBtn');
        var retryBtn = document.getElementById('stagedReplRetryBtn');
        var cancelBtn = document.getElementById('stagedReplCancelBtn');
        var techDetails = document.getElementById('stagedReplTechnicalDetails');
        var techGrid = document.getElementById('stagedReplTechGrid');
        var historySummary = document.getElementById('stagedReplHistorySummary');
        var historySummaryText = document.getElementById('stagedReplHistorySummaryText');
        var historyExpanded = false;
        if (historySummary && typeof historySummary.addEventListener === 'function') {
            historySummary.addEventListener('toggle', function () {
                historyExpanded = !!historySummary.open;
                renderState();
            });
        }

        var cutoverDialog = document.getElementById('stagedReplCutoverDialog');
        var cutoverSummary = document.getElementById('stagedReplCutoverSummary');
        var cutoverWarningsWrap = document.getElementById('stagedReplCutoverWarningsWrap');
        var cutoverWarnings = document.getElementById('stagedReplCutoverWarnings');
        var updateDurationCheckbox = document.getElementById('stagedReplUpdateDurationCheckbox');
        var durationComparison = document.getElementById('stagedReplDurationComparison');
        var cancelCutoverBtn = document.getElementById('stagedReplCancelCutoverBtn');
        var confirmCutoverBtn = document.getElementById('stagedReplConfirmCutoverBtn');
        var entryDurationValue = document.getElementById('entryDurationValue');

        var state = {
            featureDisabled: false,
            tornDown: false,
            reloadTriggered: false,
            mutating: false,
            statusRequestInFlight: false,
            statusAbortController: null,
            pendingStatusRefresh: false,
            pollTimerId: null,
            pollAttempts: 0,
            consecutivePollErrors: 0,
            requestSeq: 0,
            latestAppliedSeq: 0,
            activeVideoAssetId: initialActiveVideoId,
            activeDurationSeconds: initialActiveDuration,
            currentReplacement: null,
            recentReplacements: [],
            sourcesLoaded: false,
            sourcesLoading: false,
            localFilesByPath: {},
            pendingStageSelectionSig: null,
            pendingStageIdempotencyKey: null,
            pendingRetryFailedReplacementId: null,
            pendingRetryIdempotencyKey: null,
            dialogOpen: false,
            pinnedCutoverTarget: null,
            lastFocusedBeforeDialog: null,
            inProgressAccepted: false
        };

        function showAlert(level, message) {
            if (!alertBox) return;
            if (!message) {
                alertBox.style.display = 'none';
                alertBox.textContent = '';
                alertBox.className = '';
                return;
            }
            var cls = level === 'success'
                ? 'hls-alert hls-alert-success'
                : (level === 'warning' ? 'hls-alert hls-alert-warning' : 'hls-alert hls-alert-info');
            alertBox.className = cls;
            alertBox.textContent = message;
            alertBox.style.display = 'block';
        }

        function showError(message) {
            if (!errorBanner) return;
            if (!message) {
                errorBanner.style.display = 'none';
                errorBanner.textContent = '';
                return;
            }
            errorBanner.textContent = message;
            errorBanner.style.display = 'block';
        }

        function clearMessages() {
            showAlert('', '');
            showError('');
        }

        function setManualRefreshVisible(visible) {
            if (manualRefreshBtn) {
                manualRefreshBtn.style.display = visible ? 'inline-block' : 'none';
            }
        }

        function syncSectionVisibility() {
            if (!section) return;
            var drawerOpen = !!(drawer && drawer.style.display !== 'none');
            var hasDetail = !!(state.currentReplacement);
            var hasAlert = !!(alertBox && alertBox.style.display !== 'none' && alertBox.textContent);
            var hasError = !!(errorBanner && errorBanner.style.display !== 'none' && errorBanner.textContent);
            section.style.display = (drawerOpen || hasDetail || hasAlert || hasError) ? '' : 'none';
        }

        function setDrawerOpen(open) {
            if (drawer) {
                drawer.style.display = open ? 'block' : 'none';
            }
            if (openBtn) {
                openBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
            syncSectionVisibility();
            if (open && !state.sourcesLoaded && !state.sourcesLoading) {
                loadLocalSources({ force: false });
            }
        }

        function abortInFlightStatusRequest() {
            if (state.statusAbortController) {
                try {
                    state.statusAbortController.abort();
                } catch (e) {
                    // ignore abort errors in older/mock environments
                }
                state.statusAbortController = null;
            }
        }

        function stopPolling(noteText, showManualBtn) {
            if (state.pollTimerId !== null) {
                clearTimeout(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (pollingNote && typeof noteText === 'string') {
                pollingNote.textContent = noteText;
            }
            if (typeof showManualBtn === 'boolean') {
                setManualRefreshVisible(showManualBtn);
            }
        }

        function scheduleNextPoll(customNotePrefix) {
            stopPolling('', false);
            if (state.featureDisabled || state.tornDown || state.reloadTriggered) return;
            if (typeof document !== 'undefined' && document.hidden) {
                if (pollingNote) {
                    pollingNote.textContent = 'Tạm dừng tự động cập nhật khi tab đang ẩn.';
                }
                return;
            }
            if (state.pollAttempts >= MAX_POLL_ATTEMPTS) {
                stopPolling(
                    'Đã đạt giới hạn tự động cập nhật trạng thái. Quá trình xử lý vẫn tiếp tục ở nền — nhấn "Kiểm tra lại trạng thái" để cập nhật.',
                    true
                );
                return;
            }
            var delay = computePollDelayMs(state.pollAttempts);
            state.pollAttempts += 1;
            if (pollingNote) {
                var secText = Math.round(delay / 1000) + ' giây';
                pollingNote.textContent = customNotePrefix
                    ? (customNotePrefix + ' Tự động thử lại sau ' + secText + '.')
                    : ('Tự động kiểm tra trạng thái sau ' + secText + ' (chỉ đọc).');
            }
            state.pollTimerId = setTimeout(function () {
                state.pollTimerId = null;
                if (state.tornDown || state.reloadTriggered || state.featureDisabled) return;
                fetchStatus({ isPoll: true });
            }, delay);
        }

        function getOrCreateStageIdempotencyKey(videoPath, dubPath, supersedesId) {
            var sig = String(videoPath || '') + '|' + String(dubPath || '') + '|' + String(supersedesId || '');
            if (state.pendingStageSelectionSig !== sig || !state.pendingStageIdempotencyKey) {
                state.pendingStageSelectionSig = sig;
                state.pendingStageIdempotencyKey = generateIdempotencyKey('stage');
            }
            return state.pendingStageIdempotencyKey;
        }

        function resetStageIdempotencyKey() {
            state.pendingStageSelectionSig = null;
            state.pendingStageIdempotencyKey = null;
        }

        function getOrCreateRetryIdempotencyKey(failedReplacementId) {
            var idKey = String(failedReplacementId || '');
            if (state.pendingRetryFailedReplacementId !== idKey || !state.pendingRetryIdempotencyKey) {
                state.pendingRetryFailedReplacementId = idKey;
                state.pendingRetryIdempotencyKey = generateIdempotencyKey('retry');
            }
            return state.pendingRetryIdempotencyKey;
        }

        function resetRetryIdempotencyKey() {
            state.pendingRetryFailedReplacementId = null;
            state.pendingRetryIdempotencyKey = null;
        }

        function disableLegacyStaleControlsBeforeReload() {
            var ids = [
                'openStagedReplacementBtn',
                'openSimpleVideoPickerBtn',
                'openSimpleDubPickerBtn',
                'simpleRetryPackagingBtn',
                'stagedReplStartBtn',
                'stagedReplCutoverBtn',
                'stagedReplRecoverBtn',
                'stagedReplRetryBtn',
                'stagedReplCancelBtn',
                'stagedReplConfirmCutoverBtn',
                'stagedReplCancelCutoverBtn'
            ];
            ids.forEach(function (id) {
                var el = document.getElementById(id);
                if (el) el.disabled = true;
            });
        }

        function triggerAuthoritativeReloadOnce(newActiveVideoId, committedDetail) {
            if (state.reloadTriggered || state.tornDown) {
                return false;
            }
            state.reloadTriggered = true;
            state.tornDown = true;
            state.pendingStatusRefresh = false;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            closeCutoverDialog();
            disableLegacyStaleControlsBeforeReload();

            if (typeof document !== 'undefined' && typeof document.dispatchEvent === 'function') {
                var evt;
                var detailPayload = {
                    replacement: committedDetail || null,
                    activeVideoMediaAssetId: newActiveVideoId || state.activeVideoAssetId,
                    activeDurationSeconds: state.activeDurationSeconds,
                    reloadingPage: true
                };
                if (typeof CustomEvent === 'function') {
                    evt = new CustomEvent('screen:replacement-cutover-committed', { detail: detailPayload });
                } else {
                    evt = { type: 'screen:replacement-cutover-committed', detail: detailPayload };
                }
                document.dispatchEvent(evt);
            }

            reloadPageFn();
            return true;
        }

        function updateSelectedFileMeta(selectEl, metaEl) {
            if (!selectEl || !metaEl) return;
            var path = selectEl.value;
            if (!path) {
                metaEl.style.display = 'none';
                metaEl.textContent = '';
                return;
            }
            var file = state.localFilesByPath[path];
            if (file) {
                metaEl.textContent = 'Tệp đã chọn: ' + (file.relativePath || file.filename || path)
                    + ' (' + formatFileSizeBytes(file.sizeBytes) + ')';
            } else {
                metaEl.textContent = 'Tệp đã chọn: ' + path;
            }
            metaEl.style.display = 'block';
        }

        function populateSelectOptions(selectEl, files, placeholderLabel) {
            if (!selectEl) return;
            var prev = selectEl.value;
            selectEl.replaceChildren();
            var placeholder = document.createElement('option');
            placeholder.value = '';
            placeholder.textContent = placeholderLabel;
            selectEl.appendChild(placeholder);

            files.forEach(function (f) {
                var opt = document.createElement('option');
                opt.value = f.relativePath || '';
                opt.textContent = (f.relativePath || f.filename || '') + ' (' + formatFileSizeBytes(f.sizeBytes) + ')';
                selectEl.appendChild(opt);
            });

            if (prev && files.some(function (f) { return f.relativePath === prev; })) {
                selectEl.value = prev;
            }
        }

        function loadLocalSources(options) {
            options = options || {};
            if (!localFirstApi || state.sourcesLoading) return Promise.resolve();
            state.sourcesLoading = true;
            if (refreshSourcesBtn) refreshSourcesBtn.disabled = true;
            if (sourcesStatusText) {
                sourcesStatusText.textContent = 'Đang quét thư mục nguồn Local-First...';
            }

            return fetch(localFirstApi + '/sources', {
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (sourcesStatusText) {
                            sourcesStatusText.textContent = err.message;
                        }
                        if (!options.silent) {
                            showError(err.message);
                        }
                        return;
                    }
                    var parsedSources = partitionLocalSources(data);
                    state.localFilesByPath = {};
                    if (!parsedSources.valid) {
                        state.sourcesLoaded = false;
                        populateSelectOptions(
                            videoSelect,
                            [],
                            '-- Không tìm thấy tệp .mp4 trong thư mục nguồn --'
                        );
                        populateSelectOptions(
                            dubSelect,
                            [],
                            'Không thêm file lồng tiếng lúc này'
                        );
                        updateSelectedFileMeta(videoSelect, selectedVideoMeta);
                        updateSelectedFileMeta(dubSelect, selectedDubMeta);
                        var invalidMsg = 'Dữ liệu danh sách tệp Local-First từ máy chủ không hợp lệ.';
                        if (sourcesStatusText) {
                            sourcesStatusText.textContent = invalidMsg;
                        }
                        if (!options.silent) {
                            showError(invalidMsg);
                        }
                        return;
                    }
                    if (!parsedSources.enabled) {
                        state.sourcesLoaded = false;
                        populateSelectOptions(
                            videoSelect,
                            [],
                            '-- Không tìm thấy tệp .mp4 trong thư mục nguồn --'
                        );
                        populateSelectOptions(
                            dubSelect,
                            [],
                            'Không thêm file lồng tiếng lúc này'
                        );
                        updateSelectedFileMeta(videoSelect, selectedVideoMeta);
                        updateSelectedFileMeta(dubSelect, selectedDubMeta);
                        if (sourcesStatusText) {
                            sourcesStatusText.textContent = 'Chế độ nguồn Local-First hiện đang tắt trên máy chủ.';
                        }
                        return;
                    }
                    state.sourcesLoaded = true;
                    var videos = parsedSources.videos;
                    var audios = parsedSources.audios;
                    videos.concat(audios).forEach(function (f) {
                        if (f && f.relativePath) {
                            state.localFilesByPath[f.relativePath] = f;
                        }
                    });
                    populateSelectOptions(
                        videoSelect,
                        videos,
                        videos.length > 0 ? '-- Chọn video thay thế (.mp4) --' : '-- Không tìm thấy tệp .mp4 trong thư mục nguồn --'
                    );
                    populateSelectOptions(
                        dubSelect,
                        audios,
                        'Không thêm file lồng tiếng lúc này'
                    );
                    updateSelectedFileMeta(videoSelect, selectedVideoMeta);
                    updateSelectedFileMeta(dubSelect, selectedDubMeta);
                    if (sourcesStatusText) {
                        sourcesStatusText.textContent = 'Tìm thấy ' + videos.length + ' tệp video và ' + audios.length + ' tệp âm thanh trong thư mục nguồn cục bộ.';
                    }
                });
            }).catch(function () {
                if (sourcesStatusText) {
                    sourcesStatusText.textContent = 'Không thể kết nối máy chủ để tải danh sách tệp Local-First.';
                }
            }).finally(function () {
                state.sourcesLoading = false;
                if (refreshSourcesBtn) refreshSourcesBtn.disabled = false;
            });
        }

        function resolveDisplayedReplacement() {
            if (state.currentReplacement) {
                return state.currentReplacement;
            }
            if (Array.isArray(state.recentReplacements) && state.recentReplacements.length > 0) {
                return state.recentReplacements[0];
            }
            return null;
        }

        function renderWarningsList(listEl, wrapEl, warnings) {
            if (!listEl || !wrapEl) return;
            listEl.replaceChildren();
            var list = Array.isArray(warnings) ? warnings.filter(Boolean) : [];
            if (list.length === 0) {
                wrapEl.style.display = 'none';
                return;
            }
            list.forEach(function (item) {
                var li = document.createElement('li');
                li.textContent = sanitizeMessage(item, '');
                listEl.appendChild(li);
            });
            wrapEl.style.display = 'block';
        }

        function renderTechnicalDetails(detail) {
            if (!techGrid || !techDetails) return;
            techGrid.replaceChildren();
            if (!detail) {
                techDetails.style.display = 'none';
                return;
            }
            techDetails.style.display = 'block';
            var pairs = [
                ['Mã bản thay thế', shortId(detail.replacementId)],
                ['Thế hệ ứng viên', 'Gen #' + (detail.candidateGeneration != null ? detail.candidateGeneration : '—')],
                ['Trạng thái backend', detail.status || 'NONE'],
                ['Phiên bản lưu trữ', String(detail.persistenceVersion != null ? detail.persistenceVersion : '—')],
                ['Trạng thái đóng gói', detail.packagingJobStatus || '—'],
                ['Lượt đóng gói', (detail.packagingJobAttemptCount || 0) + '/' + (detail.packagingJobMaxAttempts || 0)],
                ['Candidate Video Asset', shortId(detail.candidateVideoMediaAssetId)],
                ['Candidate Original Audio', shortId(detail.candidateOriginalAudioMediaAssetId)]
            ];
            if (Array.isArray(detail.requestedVideoRenditions) && detail.requestedVideoRenditions.length > 0) {
                pairs.push(['Mức chất lượng yêu cầu', detail.requestedVideoRenditions.join(', ')]);
            }
            pairs.forEach(function (pair) {
                var item = document.createElement('div');
                item.className = 'staged-repl-tech-item';
                var label = document.createElement('div');
                label.style.fontWeight = '600';
                label.textContent = pair[0];
                var val = document.createElement('div');
                val.textContent = pair[1];
                item.appendChild(label);
                item.appendChild(val);
                techGrid.appendChild(item);
            });
            if (detail.candidateVideoBasePrefix && HlsProgressUi && typeof HlsProgressUi.createCopyPrefixElement === 'function') {
                var copyRow = HlsProgressUi.createCopyPrefixElement(detail.candidateVideoBasePrefix);
                if (copyRow) {
                    var pfxItem = document.createElement('div');
                    pfxItem.className = 'staged-repl-tech-item';
                    var pfxLabel = document.createElement('div');
                    pfxLabel.style.fontWeight = '600';
                    pfxLabel.textContent = 'Prefix lưu trữ HLS';
                    pfxItem.appendChild(pfxLabel);
                    pfxItem.appendChild(copyRow);
                    techGrid.appendChild(pfxItem);
                }
            }
        }

        function renderState() {
            var detail = resolveDisplayedReplacement();
            var meta = resolveReplacementStateMeta(detail);
            var hasActiveCurrent = !!(state.currentReplacement && !resolveReplacementStateMeta(state.currentReplacement).terminal);

            if (statusBadge) {
                if (state.featureDisabled) {
                    statusBadge.className = 'hls-badge hls-badge-muted';
                    statusBadge.textContent = 'Chưa bật tính năng';
                } else {
                    statusBadge.className = 'hls-badge ' + meta.badgeClass;
                    statusBadge.textContent = meta.label;
                }
            }

            if (openBtn) {
                openBtn.disabled = state.mutating || state.featureDisabled || state.reloadTriggered || hasActiveCurrent;
                openBtn.title = hasActiveCurrent
                    ? 'Đang có bản video thay thế chưa hoàn tất. Hãy chuyển, hủy hoặc hoàn tất bản hiện tại trước.'
                    : '';
            }
            if (startBtn) {
                startBtn.disabled = state.mutating || state.featureDisabled || state.reloadTriggered;
            }

            if (!detail || state.featureDisabled) {
                if (historySummary) historySummary.style.display = 'none';
                if (statusCard) statusCard.style.display = 'none';
                if (progressWrap) progressWrap.style.display = 'none';
                if (dubNotice) dubNotice.style.display = 'none';
                if (warningsBox) warningsBox.style.display = 'none';
                if (cutoverBtn) cutoverBtn.style.display = 'none';
                if (recoverBtn) recoverBtn.style.display = 'none';
                if (retryBtn) retryBtn.style.display = 'none';
                if (cancelBtn) cancelBtn.style.display = 'none';
                syncSectionVisibility();
                return;
            }

            var isCompactHistorical = !state.currentReplacement
                && (detail.status === 'CANCELLED' || detail.status === 'CUTOVER_COMMITTED' || detail.status === 'SUPERSEDED');
            if (section && section.classList) {
                if (isCompactHistorical) {
                    section.classList.add('staged-repl-panel--compact');
                } else {
                    section.classList.remove('staged-repl-panel--compact');
                }
            }
            var headEl = section && typeof section.querySelector === 'function' ? section.querySelector('.staged-repl-head') : null;
            if (headEl) {
                var drawerOpenNow = !!(drawer && drawer.style.display !== 'none');
                headEl.style.display = (isCompactHistorical && !drawerOpenNow) ? 'none' : '';
            }
            if (historySummary) {
                if (isCompactHistorical) {
                    historySummary.style.display = 'block';
                    var summaryTarget = historySummaryText || historySummary;
                    summaryTarget.textContent = 'Lịch sử thay thế gần nhất: ' + meta.label
                        + (detail.candidateVideoRelativePath ? (' • ' + detail.candidateVideoRelativePath) : '')
                        + (historyExpanded ? ' (ẩn chi tiết)' : ' (xem chi tiết)');
                } else {
                    historySummary.style.display = 'none';
                    historySummary.open = false;
                    historyExpanded = false;
                }
            }
            if (statusCard) {
                statusCard.style.display = (isCompactHistorical && !historyExpanded) ? 'none' : 'block';
            }
            syncSectionVisibility();

            if (candidateFileEl) {
                var fileText = detail.candidateVideoRelativePath
                    ? ('Video ứng viên: ' + detail.candidateVideoRelativePath)
                    : 'Bản video thay thế';
                candidateFileEl.textContent = fileText;
            }

            if (stateDescEl) {
                var desc = meta.description;
                if (detail.status === 'FAILED' && detail.failureReason) {
                    desc = desc + ' Lý do: ' + sanitizeMessage(detail.failureReason, 'Lỗi xử lý không xác định.');
                } else if (state.inProgressAccepted && detail.status === 'STAGED') {
                    desc = 'Yêu cầu chuẩn bị đang được xử lý ở phiên trước đó. Hệ thống đang theo dõi tiến trình — người xem vẫn xem bản hiện tại.';
                }
                stateDescEl.textContent = desc;
            }

            if (candidateMetaEl) {
                var parts = [];
                if (typeof detail.candidateVideoDurationSeconds === 'number' && detail.candidateVideoDurationSeconds > 0) {
                    parts.push('Thời lượng video mới: ' + formatDurationSeconds(detail.candidateVideoDurationSeconds));
                }
                if (detail.candidateDubbedAudioRelativePath) {
                    parts.push('Lồng tiếng kèm theo: ' + detail.candidateDubbedAudioRelativePath);
                }
                candidateMetaEl.textContent = parts.join(' • ');
            }

            // Live or indeterminate progress indicator (STAGED / PACKAGING / pending dub / FAILED with retained checkpoint)
            var isPollingState = shouldPollReplacement(detail);
            var failedRetainedCp = !isPollingState
                && detail.status === 'FAILED'
                && detail.packagingProgress
                && detail.packagingProgress.checkpointRetained === true;
            if (progressWrap) {
                progressWrap.style.display = (isPollingState || failedRetainedCp) ? 'block' : 'none';
            }
            if (isPollingState || failedRetainedCp) {
                var fallbackMsg = failedRetainedCp
                    ? 'Tải lên thất bại — bản mã hóa đã xác minh được giữ tạm để thử lại (không cần mã hóa lại).'
                    : (detail.status === 'STAGED'
                        ? 'Đang chuẩn bị và đăng ký tệp video thay thế...'
                        : 'Đang đóng gói Hybrid HLS cho bản thay thế...');
                var progPayload = failedRetainedCp
                    ? {
                        phase: 'FAILED',
                        overallPercent: null,
                        encodePercent: null,
                        detailStage: detail.packagingProgress.detailStage || 'UPLOAD_FAILED_CHECKPOINT_RETAINED',
                        checkpointRetained: true,
                        failedPhase: detail.packagingProgress.failedPhase || null
                    }
                    : (detail.packagingProgress || null);
                if (HlsProgressUi && typeof HlsProgressUi.renderProgressTelemetry === 'function') {
                    HlsProgressUi.renderProgressTelemetry({
                        messageEl: progressMessage,
                        trackEl: progressTrack,
                        barEl: progressBar,
                        metricsEl: progressMetrics,
                        tiersEl: progressTiers,
                        staleEl: progressStaleNote
                    }, progPayload, {
                        active: isPollingState,
                        fallbackMessage: fallbackMsg,
                        heartbeatAt: detail.packagingJobHeartbeatAt || null
                    });
                } else if (progressMessage) {
                    progressMessage.textContent = fallbackMsg;
                }
            }

            // Optional dub status notice
            var dubMeta = resolveOptionalDubMeta(detail);
            if (dubNotice) {
                if (dubMeta) {
                    var cls = dubMeta.level === 'success'
                        ? 'hls-alert hls-alert-success'
                        : (dubMeta.level === 'warning' ? 'hls-alert hls-alert-warning' : 'hls-alert hls-alert-info');
                    dubNotice.className = cls;
                    dubNotice.textContent = dubMeta.label + ' — ' + dubMeta.message;
                    dubNotice.style.display = 'block';
                } else {
                    dubNotice.style.display = 'none';
                    dubNotice.textContent = '';
                }
            }

            // Review warnings (only relevant on READY_FOR_CUTOVER)
            if (detail.status === 'READY_FOR_CUTOVER') {
                renderWarningsList(warningsList, warningsBox, detail.reviewWarnings);
            } else if (warningsBox) {
                warningsBox.style.display = 'none';
            }

            // Action buttons visibility & disabled state
            if (cutoverBtn) {
                var showCutover = canCommitCutover(detail);
                cutoverBtn.style.display = showCutover ? 'inline-block' : 'none';
                cutoverBtn.disabled = state.mutating || state.reloadTriggered || !showCutover;
            }
            if (recoverBtn) {
                var showRecover = canRecoverReplacement(detail);
                recoverBtn.style.display = showRecover ? 'inline-block' : 'none';
                recoverBtn.disabled = state.mutating || state.reloadTriggered || !showRecover;
            }
            if (retryBtn) {
                var showRetry = detail.status === 'FAILED';
                retryBtn.style.display = showRetry ? 'inline-block' : 'none';
                retryBtn.disabled = state.mutating || state.reloadTriggered || !showRetry;
            }
            if (cancelBtn) {
                var showCancel = canCancelReplacement(detail);
                cancelBtn.style.display = showCancel ? 'inline-block' : 'none';
                cancelBtn.disabled = state.mutating || state.reloadTriggered || !showCancel;
            }

            renderTechnicalDetails(detail);
        }

        function invalidateDialogIfPinnedChanged() {
            if (!state.dialogOpen) return;
            if (!matchesPinnedCutoverTarget(state.currentReplacement, state.pinnedCutoverTarget)) {
                closeCutoverDialog();
                showError('Bản video thay thế đã thay đổi trong lúc hộp thoại xác nhận đang mở. Vui lòng kiểm tra trạng thái mới nhất và xác nhận lại.');
            }
        }

        function applyStatusSummary(summary, reqSeq) {
            if (state.tornDown || state.reloadTriggered) {
                return false;
            }
            if (reqSeq < state.latestAppliedSeq) {
                return false;
            }
            if (!summary) return false;

            var incomingCurrent = summary.currentReplacement || null;
            var currentDisplayed = resolveDisplayedReplacement();

            if (incomingCurrent && currentDisplayed && isStaleReplacementResponse(incomingCurrent, currentDisplayed)) {
                return false;
            }
            if (!incomingCurrent && Array.isArray(summary.recentReplacements) && summary.recentReplacements.length > 0 && currentDisplayed) {
                if (isStaleReplacementResponse(summary.recentReplacements[0], currentDisplayed)) {
                    return false;
                }
            }

            state.latestAppliedSeq = reqSeq;
            state.featureDisabled = summary.stagedReplacementEnabled === false;

            var incomingActiveVideoId = summary.activeVideoMediaAssetId || null;
            var activeVideoIdentityChanged = !!(incomingActiveVideoId
                    && initialSsrActiveVideoId
                    && incomingActiveVideoId !== initialSsrActiveVideoId);

            if (incomingActiveVideoId) {
                state.activeVideoAssetId = incomingActiveVideoId;
                section.setAttribute('data-active-video-asset-id', incomingActiveVideoId);
            }
            if (typeof summary.activeDurationSeconds === 'number') {
                state.activeDurationSeconds = summary.activeDurationSeconds;
                section.setAttribute('data-active-duration-seconds', String(summary.activeDurationSeconds));
            }
            state.currentReplacement = incomingCurrent;
            state.recentReplacements = Array.isArray(summary.recentReplacements) ? summary.recentReplacements : [];
            if (!incomingCurrent || incomingCurrent.status !== 'STAGED') {
                state.inProgressAccepted = false;
            }

            // Clear pending retry key once authoritative state reflects resolution or a different failed target
            if (state.pendingRetryFailedReplacementId) {
                var displayedAfter = resolveDisplayedReplacement();
                if ((incomingCurrent && incomingCurrent.supersedesReplacementId === state.pendingRetryFailedReplacementId)
                        || !displayedAfter
                        || displayedAfter.status !== 'FAILED'
                        || displayedAfter.replacementId !== state.pendingRetryFailedReplacementId) {
                    resetRetryIdempotencyKey();
                }
            }

            invalidateDialogIfPinnedChanged();
            renderState();

            if (activeVideoIdentityChanged) {
                var committedRecent = (state.recentReplacements.length > 0 && state.recentReplacements[0] && state.recentReplacements[0].status === 'CUTOVER_COMMITTED')
                    ? state.recentReplacements[0]
                    : null;
                showAlert('success', 'Video đang phát đã được cập nhật. Đang tải lại trang để đồng bộ đầy đủ thông tin tập phim...');
                triggerAuthoritativeReloadOnce(incomingActiveVideoId, committedRecent);
                return true;
            }

            if (!state.featureDisabled && shouldPollReplacement(state.currentReplacement)) {
                scheduleNextPoll();
            } else {
                stopPolling('', false);
                state.pollAttempts = 0;
            }
            return true;
        }

        function applyMutationResult(detail, options) {
            options = options || {};
            var seq = ++state.requestSeq;
            state.latestAppliedSeq = seq;
            state.consecutivePollErrors = 0;
            state.pollAttempts = 0;
            state.inProgressAccepted = !!options.inProgressAccepted;

            if (detail) {
                var meta = resolveReplacementStateMeta(detail);
                if (meta.terminal) {
                    state.currentReplacement = null;
                    var rest = state.recentReplacements.filter(function (r) {
                        return r && r.replacementId !== detail.replacementId;
                    });
                    state.recentReplacements = [detail].concat(rest);
                } else {
                    state.currentReplacement = detail;
                }
            }

            invalidateDialogIfPinnedChanged();
            renderState();

            if (state.tornDown || state.reloadTriggered) {
                stopPolling('', false);
                return;
            }

            if (!state.featureDisabled && shouldPollReplacement(state.currentReplacement)) {
                scheduleNextPoll();
            } else {
                stopPolling('', false);
            }
        }

        function handleTransientStatusFailure(isPoll, message) {
            if (state.tornDown || state.reloadTriggered) return;
            state.consecutivePollErrors += 1;
            var activeNeedsPoll = !state.featureDisabled && shouldPollReplacement(state.currentReplacement);

            if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                stopPolling(
                    'Tạm dừng tự động cập nhật sau ' + MAX_CONSECUTIVE_POLL_ERRORS
                        + ' lần lỗi kết nối liên tiếp. Quá trình xử lý vẫn tiếp tục ở nền — nhấn "Kiểm tra lại trạng thái" để thử lại.',
                    true
                );
                if (!isPoll && message) {
                    showError(message);
                }
                return;
            }

            if (activeNeedsPoll) {
                scheduleNextPoll('Lỗi tạm thời lần ' + state.consecutivePollErrors + '/' + MAX_CONSECUTIVE_POLL_ERRORS + '.');
                if (!isPoll && message) {
                    showError(message);
                    setManualRefreshVisible(true);
                }
            } else if (!isPoll) {
                if (message) showError(message);
                setManualRefreshVisible(true);
            }
        }

        function fetchStatus(options) {
            options = options || {};
            if (state.tornDown || state.reloadTriggered) {
                return Promise.resolve();
            }
            var isPoll = !!options.isPoll;
            var isForced = !!options.force;

            if (isPoll && (state.statusRequestInFlight || state.mutating)) {
                return Promise.resolve();
            }
            if (state.statusRequestInFlight) {
                if (isForced || !isPoll) {
                    // Coalesce into one follow-up authoritative read without overlapping HTTP calls
                    state.pendingStatusRefresh = true;
                    state.latestAppliedSeq = ++state.requestSeq;
                }
                return Promise.resolve();
            }

            var mySeq = ++state.requestSeq;
            state.statusRequestInFlight = true;
            if (manualRefreshBtn) manualRefreshBtn.disabled = true;

            var fetchOpts = {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            };
            var localAbortController = null;
            if (typeof AbortController === 'function') {
                localAbortController = new AbortController();
                state.statusAbortController = localAbortController;
                fetchOpts.signal = localAbortController.signal;
            }

            return fetch(replacementApi, fetchOpts).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (state.tornDown || state.reloadTriggered || mySeq < state.latestAppliedSeq) {
                        return;
                    }
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) {
                            state.featureDisabled = true;
                            stopPolling('', false);
                            showError(err.message);
                            renderState();
                            return;
                        }
                        if (isNonRetryablePollError(resp.status, err)) {
                            stopPolling('', true);
                            showError(err.message);
                            return;
                        }
                        handleTransientStatusFailure(isPoll, err.message);
                        return;
                    }
                    state.consecutivePollErrors = 0;
                    applyStatusSummary(data, mySeq);
                });
            }).catch(function () {
                if (state.tornDown || state.reloadTriggered || mySeq < state.latestAppliedSeq) {
                    return;
                }
                handleTransientStatusFailure(isPoll, 'Không thể kết nối máy chủ để tải trạng thái thay thế video.');
            }).finally(function () {
                if (state.statusAbortController === localAbortController) {
                    state.statusAbortController = null;
                }
                state.statusRequestInFlight = false;
                if (manualRefreshBtn) manualRefreshBtn.disabled = state.mutating || state.reloadTriggered;

                if (state.pendingStatusRefresh && !state.tornDown && !state.reloadTriggered && !state.mutating) {
                    state.pendingStatusRefresh = false;
                    fetchStatus({ force: false });
                }
            });
        }

        function submitStageReplacement(event) {
            if (event && typeof event.preventDefault === 'function') {
                event.preventDefault();
            }
            if (state.mutating || state.featureDisabled) return;

            var videoPath = videoSelect ? String(videoSelect.value || '').trim() : '';
            var dubPath = dubSelect ? String(dubSelect.value || '').trim() : '';
            if (!videoPath) {
                showError('Vui lòng chọn tệp video thay thế (.mp4) trước khi bắt đầu.');
                return;
            }
            var selectedRenditions = null;
            if (renditionController) {
                selectedRenditions = renditionController.getSelectedTiers();
                if (!selectedRenditions || selectedRenditions.length === 0) {
                    showError('Vui lòng chọn ít nhất 1 mức chất lượng video.');
                    return;
                }
            }

            clearMessages();
            state.mutating = true;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            resetRetryIdempotencyKey();
            renderState();

            var renditionSig = Array.isArray(selectedRenditions) ? selectedRenditions.join(',') : '';
            var selectedEncodingProfile = (encodingProfileSelect && encodingProfileSelect.value)
                ? encodingProfileSelect.value
                : null;
            var idempotencyKey = getOrCreateStageIdempotencyKey(
                videoPath,
                dubPath + '|' + renditionSig + '|' + (selectedEncodingProfile || ''),
                null
            );
            var payload = buildStagePayload({
                idempotencyKey: idempotencyKey,
                candidateVideoRelativePath: videoPath,
                originalAudioLanguage: 'zh',
                originalAudioLabel: defaultOriginalAudioName,
                candidateDubbedAudioRelativePath: dubPath || null,
                dubbedAudioLanguage: 'vi',
                dubbedAudioLabel: defaultDubbedAudioName,
                archiveSupersededOriginalAudio: true,
                requestedVideoRenditions: selectedRenditions,
                encodingProfile: selectedEncodingProfile
            });

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';

            return fetch(replacementApi, {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify(payload)
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) {
                            state.featureDisabled = true;
                        }
                        showError(err.message);
                        if (err.conflict) {
                            return fetchStatus({ force: true });
                        }
                        return;
                    }
                    var accepted = resp.status === 202 || !!(data && data.inProgressAccepted);
                    var detail = data && data.replacement ? data.replacement : null;
                    if (!accepted) {
                        resetStageIdempotencyKey();
                    }
                    setDrawerOpen(false);
                    if (accepted) {
                        showAlert('info', 'Yêu cầu chuẩn bị bản video thay thế đang được xử lý. Hệ thống sẽ tiếp tục theo dõi — người xem vẫn xem bản hiện tại.');
                    } else {
                        showAlert('success', 'Đã bắt đầu xử lý bản video thay thế. Người xem vẫn xem bản hiện tại cho đến khi bạn xác nhận chuyển.');
                    }
                    applyMutationResult(detail, { inProgressAccepted: accepted });
                });
            }).catch(function () {
                showError('Lỗi kết nối khi gửi yêu cầu thay thế video. Bạn có thể kiểm tra lại trạng thái hoặc nhấn lại để thử tiếp một cách an toàn (không tạo bản trùng lặp).');
                setManualRefreshVisible(true);
            }).finally(function () {
                state.mutating = false;
                renderState();
            });
        }

        function handleRecoverClick() {
            var detail = state.currentReplacement;
            if (!detail || !detail.replacementId || state.mutating || state.featureDisabled || state.tornDown) return;

            clearMessages();
            state.mutating = true;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            renderState();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';

            return fetch(replacementApi + '/' + encodeURIComponent(detail.replacementId) + '/recover', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) state.featureDisabled = true;
                        showError(err.message);
                        if (err.conflict) {
                            return fetchStatus({ force: true });
                        }
                        return;
                    }
                    showAlert('info', 'Đã gửi yêu cầu khôi phục quá trình xử lý bản thay thế.');
                    applyMutationResult(data && data.replacement ? data.replacement : null, {
                        inProgressAccepted: !!(data && data.inProgressAccepted)
                    });
                });
            }).catch(function () {
                showError('Lỗi mạng khi khôi phục xử lý bản thay thế. Nhấn "Kiểm tra lại trạng thái" để đồng bộ kết quả từ máy chủ.');
                setManualRefreshVisible(true);
            }).finally(function () {
                state.mutating = false;
                renderState();
            });
        }

        function handleRetryClick() {
            var detail = resolveDisplayedReplacement();
            if (!detail || !detail.replacementId || detail.status !== 'FAILED' || state.mutating || state.featureDisabled || state.tornDown) return;

            clearMessages();
            state.mutating = true;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            resetStageIdempotencyKey();
            renderState();

            var retryKey = getOrCreateRetryIdempotencyKey(detail.replacementId);
            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';

            return fetch(replacementApi + '/' + encodeURIComponent(detail.replacementId) + '/retry', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({ idempotencyKey: retryKey })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) state.featureDisabled = true;
                        resetRetryIdempotencyKey();
                        showError(err.message);
                        if (err.conflict) {
                            return fetchStatus({ force: true });
                        }
                        return;
                    }
                    var accepted = resp.status === 202 || !!(data && data.inProgressAccepted);
                    if (!accepted) {
                        resetRetryIdempotencyKey();
                    }
                    showAlert('success', 'Đã tạo bản thay thế mới từ bản thất bại trước đó (bản lỗi cũ được giữ lại làm lịch sử).');
                    applyMutationResult(data && data.replacement ? data.replacement : null, {
                        inProgressAccepted: accepted
                    });
                });
            }).catch(function () {
                // Keep pendingRetryIdempotencyKey so an equivalent retry reuses the same key safely
                showError('Lỗi kết nối khi thử lại bản video thay thế. Bạn có thể nhấn "Kiểm tra lại trạng thái" để đối chiếu hoặc nhấn "Thử lại với bản mới" lần nữa một cách an toàn (không tạo bản trùng lặp).');
                setManualRefreshVisible(true);
            }).finally(function () {
                state.mutating = false;
                renderState();
            });
        }

        function handleCancelClick() {
            var detail = state.currentReplacement;
            if (!detail || !detail.replacementId || state.mutating || state.featureDisabled || state.tornDown) return;
            if (typeof window !== 'undefined' && typeof window.confirm === 'function') {
                var ok = window.confirm('Hủy bản video thay thế đang chờ? Video đang phát hiện tại sẽ không bị ảnh hưởng.');
                if (!ok) return;
            }

            clearMessages();
            state.mutating = true;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            resetStageIdempotencyKey();
            resetRetryIdempotencyKey();
            renderState();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';

            return fetch(replacementApi + '/' + encodeURIComponent(detail.replacementId) + '/cancel', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({ reason: 'Quản trị viên hủy bản video thay thế.' })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) state.featureDisabled = true;
                        showError(err.message);
                        if (err.conflict) {
                            return fetchStatus({ force: true });
                        }
                        return;
                    }
                    showAlert('info', 'Đã hủy bản video thay thế. Video đang phát hiện tại vẫn được giữ nguyên.');
                    applyMutationResult(data && data.replacement ? data.replacement : null);
                });
            }).catch(function () {
                showError('Lỗi mạng khi hủy bản video thay thế. Nhấn "Kiểm tra lại trạng thái" để xác minh trạng thái hiện tại.');
                setManualRefreshVisible(true);
            }).finally(function () {
                state.mutating = false;
                renderState();
            });
        }

        function openCutoverDialog() {
            var detail = state.currentReplacement;
            if (!detail || !canCommitCutover(detail) || !cutoverDialog || state.tornDown || state.reloadTriggered) return;

            state.dialogOpen = true;
            state.pinnedCutoverTarget = {
                replacementId: detail.replacementId,
                candidateGeneration: detail.candidateGeneration,
                persistenceVersion: detail.persistenceVersion
            };
            var activeEl = (typeof document !== 'undefined' && document.activeElement && document.activeElement !== document.body)
                ? document.activeElement
                : cutoverBtn;
            state.lastFocusedBeforeDialog = activeEl;

            if (cutoverSummary) {
                var summaryLines = [];
                summaryLines.push('Video mới: ' + (detail.candidateVideoRelativePath || '—'));
                summaryLines.push('Thời lượng hiện tại: ' + formatDurationSeconds(state.activeDurationSeconds)
                    + ' • Thời lượng video mới: ' + formatDurationSeconds(detail.candidateVideoDurationSeconds));
                cutoverSummary.textContent = summaryLines.join(' | ');
            }

            if (durationComparison) {
                durationComparison.textContent = 'Mặc định giữ nguyên thời lượng hiện tại ('
                    + formatDurationSeconds(state.activeDurationSeconds)
                    + '). Chỉ đánh dấu nếu bạn muốn cập nhật sang '
                    + formatDurationSeconds(detail.candidateVideoDurationSeconds) + '.';
            }

            if (updateDurationCheckbox) {
                // Always default UNCHECKED (explicit opt-in required)
                updateDurationCheckbox.checked = false;
                updateDurationCheckbox.disabled = false;
            }

            renderWarningsList(cutoverWarnings, cutoverWarningsWrap, detail.reviewWarnings);

            cutoverDialog.hidden = false;
            if (typeof cutoverDialog.removeAttribute === 'function') {
                cutoverDialog.removeAttribute('hidden');
            }
            if (cancelCutoverBtn && typeof cancelCutoverBtn.focus === 'function') {
                cancelCutoverBtn.focus();
            }
        }

        function closeCutoverDialog() {
            if (!cutoverDialog) return;
            state.dialogOpen = false;
            state.pinnedCutoverTarget = null;
            cutoverDialog.hidden = true;
            if (typeof cutoverDialog.setAttribute === 'function') {
                cutoverDialog.setAttribute('hidden', '');
            }
            if (state.lastFocusedBeforeDialog && typeof state.lastFocusedBeforeDialog.focus === 'function') {
                state.lastFocusedBeforeDialog.focus();
            }
            state.lastFocusedBeforeDialog = null;
        }

        function handleConfirmCutover() {
            if (state.mutating || state.featureDisabled || state.tornDown || state.reloadTriggered) {
                return;
            }
            var pinned = state.pinnedCutoverTarget;
            var current = state.currentReplacement;
            if (!pinned || !matchesPinnedCutoverTarget(current, pinned)) {
                closeCutoverDialog();
                showError('Bản video thay thế đã thay đổi kể từ khi mở hộp thoại xác nhận. Không gửi yêu cầu chuyển — đang đồng bộ lại trạng thái mới nhất.');
                fetchStatus({ force: true });
                return;
            }

            var updateDuration = !!(updateDurationCheckbox && updateDurationCheckbox.checked);
            var payload = buildCutoverPayload(pinned, updateDuration);

            clearMessages();
            state.mutating = true;
            state.latestAppliedSeq = ++state.requestSeq;
            stopPolling('', false);
            abortInFlightStatusRequest();
            if (confirmCutoverBtn) confirmCutoverBtn.disabled = true;
            if (cancelCutoverBtn) cancelCutoverBtn.disabled = true;
            renderState();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';

            var shouldReconcileAfterLostCutover = false;

            return fetch(replacementApi + '/' + encodeURIComponent(pinned.replacementId) + '/cutover', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify(payload)
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    closeCutoverDialog();
                    if (!resp.ok) {
                        var err = formatReplacementApiError(resp.status, data);
                        if (err.disabled) state.featureDisabled = true;
                        showError(err.message);
                        // NEVER auto-retry cutover on conflict — strictly re-sync authoritative status
                        if (err.conflict) {
                            return fetchStatus({ force: true });
                        }
                        return;
                    }
                    var committed = data && data.replacement ? data.replacement : null;
                    if (committed && committed.candidateVideoMediaAssetId) {
                        state.activeVideoAssetId = committed.candidateVideoMediaAssetId;
                        section.setAttribute('data-active-video-asset-id', committed.candidateVideoMediaAssetId);
                    }
                    if (updateDuration && committed && typeof committed.candidateVideoDurationSeconds === 'number' && committed.candidateVideoDurationSeconds > 0) {
                        state.activeDurationSeconds = committed.candidateVideoDurationSeconds;
                        section.setAttribute('data-active-duration-seconds', String(committed.candidateVideoDurationSeconds));
                        if (entryDurationValue) {
                            entryDurationValue.textContent = Math.round(committed.candidateVideoDurationSeconds) + ' giây';
                        }
                    }
                    resetStageIdempotencyKey();
                    resetRetryIdempotencyKey();
                    showAlert('success', 'Đã chuyển sang video mới thành công. Đang tải lại trang quản trị để đồng bộ đầy đủ thông tin phát sóng...');
                    applyMutationResult(committed);

                    // Bounded single authoritative full Admin page reload after confirmed cutover
                    triggerAuthoritativeReloadOnce(state.activeVideoAssetId, committed);
                });
            }).catch(function () {
                closeCutoverDialog();
                showError('Lỗi kết nối khi xác nhận chuyển sang video mới. Hệ thống không tự động gửi lại — đang kiểm tra trạng thái thực tế từ máy chủ.');
                setManualRefreshVisible(true);
                shouldReconcileAfterLostCutover = true;
            }).finally(function () {
                state.mutating = false;
                if (confirmCutoverBtn) confirmCutoverBtn.disabled = state.reloadTriggered;
                if (cancelCutoverBtn) cancelCutoverBtn.disabled = state.reloadTriggered;
                renderState();
                if (shouldReconcileAfterLostCutover && !state.tornDown && !state.reloadTriggered) {
                    fetchStatus({ force: true });
                }
            });
        }

        if (openBtn) {
            openBtn.addEventListener('click', function () {
                var isOpen = drawer && drawer.style.display !== 'none';
                setDrawerOpen(!isOpen);
            });
        }
        if (cancelDrawerBtn) {
            cancelDrawerBtn.addEventListener('click', function () {
                setDrawerOpen(false);
            });
        }
        if (refreshSourcesBtn) {
            refreshSourcesBtn.addEventListener('click', function () {
                loadLocalSources({ force: true, silent: false });
            });
        }
        function probeCandidateVideoForRenditions(relPath) {
            if (!renditionController || !localFirstApi) return;
            if (!relPath) {
                renditionController.applyProbe(null);
                return;
            }
            if (probeCache[relPath]) {
                renditionController.applyProbe(probeCache[relPath]);
                return;
            }
            var seq = ++probeSeq;
            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';
            fetch(localFirstApi + '/probe-video', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({ relativePath: relPath })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (seq !== probeSeq) return;
                    if (resp.ok && data) {
                        probeCache[relPath] = data;
                        renditionController.applyProbe(data);
                    }
                });
            }).catch(function () {
                // Keep selector usable; backend enforces authoritative source-tier validation
            });
        }

        if (videoSelect) {
            videoSelect.addEventListener('change', function () {
                updateSelectedFileMeta(videoSelect, selectedVideoMeta);
                resetStageIdempotencyKey();
                probeCandidateVideoForRenditions(videoSelect.value ? String(videoSelect.value).trim() : '');
            });
        }
        if (dubSelect) {
            dubSelect.addEventListener('change', function () {
                updateSelectedFileMeta(dubSelect, selectedDubMeta);
                resetStageIdempotencyKey();
            });
        }
        if (form) {
            form.addEventListener('submit', submitStageReplacement);
        }
        if (manualRefreshBtn) {
            manualRefreshBtn.addEventListener('click', function () {
                clearMessages();
                state.pollAttempts = 0;
                state.consecutivePollErrors = 0;
                stopPolling('', false);
                fetchStatus({ force: true });
            });
        }
        if (recoverBtn) {
            recoverBtn.addEventListener('click', handleRecoverClick);
        }
        if (retryBtn) {
            retryBtn.addEventListener('click', handleRetryClick);
        }
        if (cancelBtn) {
            cancelBtn.addEventListener('click', handleCancelClick);
        }
        if (cutoverBtn) {
            cutoverBtn.addEventListener('click', openCutoverDialog);
        }
        if (cancelCutoverBtn) {
            cancelCutoverBtn.addEventListener('click', function () {
                if (!state.mutating) closeCutoverDialog();
            });
        }
        if (confirmCutoverBtn) {
            confirmCutoverBtn.addEventListener('click', handleConfirmCutover);
        }
        if (cutoverDialog) {
            cutoverDialog.addEventListener('click', function (e) {
                if (e && e.target === cutoverDialog && !state.mutating) {
                    closeCutoverDialog();
                }
            });
        }

        document.addEventListener('keydown', function (e) {
            if (state.dialogOpen && !state.mutating && e && e.key === 'Escape') {
                closeCutoverDialog();
            }
        });

        document.addEventListener('visibilitychange', function () {
            if (state.tornDown || state.reloadTriggered) return;
            var needsPoll = !state.featureDisabled && !state.mutating && shouldPollReplacement(state.currentReplacement);
            if (document.hidden) {
                stopPolling(needsPoll ? 'Tạm dừng tự động cập nhật khi tab đang ẩn.' : '', false);
            } else if (needsPoll) {
                state.consecutivePollErrors = 0;
                fetchStatus({ isPoll: true });
            }
        });

        if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
            window.addEventListener('pagehide', function () {
                state.tornDown = true;
                state.pendingStatusRefresh = false;
                state.latestAppliedSeq = ++state.requestSeq;
                stopPolling('', false);
                abortInFlightStatusRequest();
            });
            window.addEventListener('pageshow', function (ev) {
                if (ev && ev.persisted) {
                    state.tornDown = false;
                    state.reloadTriggered = false;
                    state.consecutivePollErrors = 0;
                    state.pollAttempts = 0;
                    if (!state.mutating && !state.featureDisabled) {
                        fetchStatus({ force: true });
                    }
                }
            });
        }

        renderState();
        fetchStatus({ force: true });

        return {
            getState: function () { return state; },
            fetchStatus: fetchStatus,
            openCutoverDialog: openCutoverDialog,
            closeCutoverDialog: closeCutoverDialog
        };
    }

    var exported = {
        POLL_SCHEDULE_MS: POLL_SCHEDULE_MS,
        MAX_POLL_ATTEMPTS: MAX_POLL_ATTEMPTS,
        MAX_CONSECUTIVE_POLL_ERRORS: MAX_CONSECUTIVE_POLL_ERRORS,
        computePollDelayMs: computePollDelayMs,
        sanitizeMessage: sanitizeMessage,
        resolveReplacementStateMeta: resolveReplacementStateMeta,
        resolveOptionalDubMeta: resolveOptionalDubMeta,
        shouldPollReplacement: shouldPollReplacement,
        canRecoverReplacement: canRecoverReplacement,
        canCancelReplacement: canCancelReplacement,
        canCommitCutover: canCommitCutover,
        isStaleReplacementResponse: isStaleReplacementResponse,
        isNonRetryablePollError: isNonRetryablePollError,
        matchesPinnedCutoverTarget: matchesPinnedCutoverTarget,
        generateIdempotencyKey: generateIdempotencyKey,
        buildStagePayload: buildStagePayload,
        buildCutoverPayload: buildCutoverPayload,
        formatReplacementApiError: formatReplacementApiError,
        partitionLocalSources: partitionLocalSources,
        formatFileSizeBytes: formatFileSizeBytes,
        formatDurationSeconds: formatDurationSeconds,
        initStagedReplacementAdmin: initStagedReplacementAdmin
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminStagedReplacement = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', initStagedReplacementAdmin);
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
