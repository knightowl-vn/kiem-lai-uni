/**
 * Admin Screen UI Controller for Unified HLS Video & Incremental Rendition Management
 * (MS08-VIDEO-OPTIMIZATION05 / 05B):
 * - Unified Vietnamese workflow supporting Draft, Published Legacy, Missing-R2, and Healthy Immutable episodes
 * - Explicit quality selection (4K / 1080p / 720p, including 4K-only) for initial creation & explicit rebuild
 * - Never silently inherits historical 3-tier selection or silently falls back to full re-encoding
 * - Authoritative per-tier availability states with explicit bounded remote verification (?verifyRemote=true)
 * - Zero-copy incremental addition ("Bổ sung") with idempotency key & expected-active-package/version fencing
 * - Truthful current-operation progress card: real encode & upload telemetry, zero active/animated bar on
 *   CANCELLED, FAILED, or terminal SUCCEEDED states
 * - Compact storage summary (primary unique physical bytes + collapsed breakdown) & accessible rollback dialog
 *
 * Security & Accessibility Invariants:
 * - Strict textContent / createElement rendering (zero innerHTML)
 * - Never exposes absolute host paths, credentials, bucket secrets, or raw stack traces
 * - Never communicates status by color alone (symbol + text + ARIA labels)
 */
(function (root) {
    'use strict';

    var TIER_META = [
        { id: '2160p', label: '4K — Chất lượng cao nhất', shortLabel: '4K' },
        { id: '1080p', label: '1080p — Phù hợp với điện thoại', shortLabel: '1080p' },
        { id: '720p', label: '720p — Dành cho mạng yếu', shortLabel: '720p' }
    ];

    var POLL_SCHEDULE_MS = [4000, 6000, 10000, 15000, 20000];
    var MAX_POLL_ATTEMPTS = 120;
    var MAX_CONSECUTIVE_POLL_ERRORS = 4;
    var UNKNOWN_SIZE_TEXT = 'Dung lượng thực tế sẽ được cập nhật sau khi xử lý.';

    var PROFILE_LABELS = {
        'efficient-h264-v1': 'H.264 — Tối ưu dung lượng',
        'compat-h264-v1': 'H.264 — Tiêu chuẩn'
    };

    var JOB_STATUS_LABELS = {
        PENDING: 'Đang chờ',
        LEASED: 'Đang xử lý',
        SUCCEEDED: 'Hoàn thành',
        FAILED: 'Thất bại',
        CANCELLED: 'Đã hủy'
    };

    var JOB_INTENT_LABELS = {
        INITIAL_OR_FULL: 'Tạo gói HLS',
        INCREMENTAL_ADD_RENDITIONS: 'Bổ sung chất lượng',
        EXPLICIT_DELIVERY_RECOVERY: 'Tạo lại gói HLS'
    };

    function isActiveJobStatus(status) {
        return status === 'PENDING' || status === 'LEASED';
    }

    function computePollDelayMs(attempt) {
        var idx = Math.max(0, Math.min(attempt || 0, POLL_SCHEDULE_MS.length - 1));
        return POLL_SCHEDULE_MS[idx];
    }

    function formatProfileLabel(profileId) {
        if (!profileId || typeof profileId !== 'string') return PROFILE_LABELS['compat-h264-v1'];
        return PROFILE_LABELS[profileId.trim().toLowerCase()] || profileId;
    }

    function formatTierShortLabel(tierId) {
        if (tierId === '2160p') return '4K';
        return tierId || '—';
    }

    function formatTierList(tiers) {
        if (!Array.isArray(tiers) || tiers.length === 0) return 'Chưa có';
        return tiers.map(formatTierShortLabel).join(' + ');
    }

    function formatBytes(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return Math.round(bytes) + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
    }

    function formatDurationShort(seconds) {
        if (typeof seconds !== 'number' || !isFinite(seconds) || seconds <= 0) return '';
        var total = Math.round(seconds);
        var hrs = Math.floor(total / 3600);
        var mins = Math.floor((total % 3600) / 60);
        var secs = total % 60;
        var pad = function (n) { return n < 10 ? '0' + n : String(n); };
        return hrs > 0 ? (hrs + ':' + pad(mins) + ':' + pad(secs)) : (pad(mins) + ':' + pad(secs));
    }

    function formatElapsed(createdIso, updatedIso, nowMs) {
        if (!createdIso) return '';
        var start = Date.parse(createdIso);
        var end = updatedIso ? Date.parse(updatedIso) : (typeof nowMs === 'number' ? nowMs : Date.now());
        if (!isFinite(start) || !isFinite(end) || end < start) return '';
        var sec = Math.floor((end - start) / 1000);
        if (sec < 60) return sec + ' giây';
        var mins = Math.floor(sec / 60);
        var remSec = sec % 60;
        if (mins < 60) return mins + ' phút ' + (remSec > 0 ? (remSec + ' giây') : '');
        var hrs = Math.floor(mins / 60);
        var remMin = mins % 60;
        return hrs + ' giờ ' + remMin + ' phút';
    }

    function formatTimestamp(iso) {
        if (!iso) return '—';
        try {
            var d = new Date(iso);
            if (isNaN(d.getTime())) return '—';
            var pad = function (n) { return n < 10 ? '0' + n : String(n); };
            return pad(d.getDate()) + '/' + pad(d.getMonth() + 1) + '/' + d.getFullYear()
                + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
        } catch (_) {
            return '—';
        }
    }

    function sanitizeErrorText(raw, fallback) {
        var fb = fallback || 'Không thể hoàn tất thao tác lúc này. Vui lòng thử lại.';
        if (!raw || typeof raw !== 'string') return fb;
        var clean = raw
            .replace(/[A-Za-z]:\\[^\s"'<>|]+/g, '[local-media]')
            .replace(/(?<![A-Za-z0-9._-])\/(?:[A-Za-z0-9._-]+\/){2,}[^\s"'<>|]*/g, '[local-media]')
            .replace(/\s+/g, ' ')
            .trim();
        if (!clean || clean.length > 260) {
            return clean ? clean.slice(0, 257) + '...' : fb;
        }
        return clean;
    }

    function generateIdempotencyKey(prefix) {
        var p = prefix || 'inc';
        if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
            return p + '-' + crypto.randomUUID();
        }
        return p + '-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
    }

    /**
     * Resolves truthful per-tier display state combining active package metadata,
     * remote verification assessment, active job progress, and source support.
     */
    function resolveTierRows(status, unsupportedTierReasons) {
        var current = (status && Array.isArray(status.currentAvailableTiers)) ? status.currentAvailableTiers : [];
        var eligList = (status && Array.isArray(status.tierEligibilities)) ? status.tierEligibilities : [];
        var assessment = (status && status.recoveryAssessment) ? status.recoveryAssessment : null;
        var detailsList = (assessment && Array.isArray(assessment.renditionDetails)) ? assessment.renditionDetails : [];
        var activeJob = (status && status.activeJob) ? status.activeJob : null;
        var jobActive = !!(activeJob && isActiveJobStatus(activeJob.status));
        var jobFailed = !!(activeJob && activeJob.status === 'FAILED');
        var jobRequested = (activeJob && Array.isArray(activeJob.requestedRenditions)) ? activeJob.requestedRenditions : [];
        var estimates = (status && status.estimatedAdditionalBytesByMissingTier) ? status.estimatedAdditionalBytesByMissingTier : {};
        var unsupportedMap = unsupportedTierReasons || {};

        var eligByTier = {};
        eligList.forEach(function (e) {
            if (e && e.qualityTier) eligByTier[e.qualityTier] = e;
        });
        var availByTier = {};
        detailsList.forEach(function (d) {
            if (d && d.qualityTier) availByTier[d.qualityTier] = d;
        });

        var physicalGlobal = assessment ? assessment.physicalAvailabilityState : 'NOT_CHECKED';
        var isSharedLayout = !!(status && status.activeStorageLayout === 'SHARED_IMMUTABLE_RENDITIONS');
        var missingGlobal = physicalGlobal === 'MISSING_IN_REMOTE_STORAGE' || physicalGlobal === 'PARTIALLY_MISSING';

        return TIER_META.map(function (meta) {
            var id = meta.id;
            var inCurrent = current.indexOf(id) >= 0;
            var elig = eligByTier[id] || null;
            var avail = availByTier[id] || null;
            var unsupportedReason = unsupportedMap[id] || null;
            var inActiveJob = jobActive && jobRequested.indexOf(id) >= 0 && !inCurrent;
            var failedInJob = jobFailed && jobRequested.indexOf(id) >= 0 && !inCurrent;

            var stateKey = 'ELIGIBLE_TO_ADD';
            var symbol = '○';
            var badgeText = 'Chưa có';
            var badgeClass = 'inc-badge inc-badge-muted';
            var note = '';
            var canSelectToAdd = false;
            var playable = false;

            if (unsupportedReason && !inCurrent) {
                stateKey = 'UNSUPPORTED_SOURCE';
                symbol = '—';
                badgeText = 'Không hỗ trợ';
                badgeClass = 'inc-badge inc-badge-muted';
                note = unsupportedReason;
            } else if (inActiveJob) {
                stateKey = 'PROCESSING';
                symbol = '↻';
                badgeText = 'Đang xử lý';
                badgeClass = 'inc-badge inc-badge-info';
                note = '';
            } else if (inCurrent) {
                var tierPhysical = avail ? avail.physicalState : physicalGlobal;
                if (tierPhysical === 'MISSING_IN_REMOTE_STORAGE' || tierPhysical === 'PARTIALLY_MISSING') {
                    stateKey = 'MISSING_REMOTE';
                    symbol = '✕';
                    badgeText = 'Thiếu tệp';
                    badgeClass = 'inc-badge inc-badge-danger';
                    note = (avail && avail.missingObjectCount > 0)
                        ? ('Thiếu ' + avail.missingObjectCount + ' tệp')
                        : '';
                } else if (tierPhysical === 'VERIFIED_PRESENT' && elig && elig.reusableCandidate) {
                    stateKey = 'AVAILABLE_VERIFIED';
                    symbol = '✓';
                    badgeText = 'Sẵn sàng';
                    badgeClass = 'inc-badge inc-badge-success';
                    note = '';
                    playable = true;
                } else if (tierPhysical === 'VERIFIED_PRESENT') {
                    stateKey = 'AVAILABLE_VERIFIED';
                    symbol = '✓';
                    badgeText = 'Sẵn sàng';
                    badgeClass = 'inc-badge inc-badge-success';
                    note = status && status.activeStorageLayout === 'LEGACY_EXCLUSIVE_PACKAGE'
                        ? 'Gói cũ'
                        : '';
                    playable = true;
                } else {
                    stateKey = 'RECORDED_UNVERIFIED';
                    symbol = '◌';
                    badgeText = 'Chưa xác minh';
                    badgeClass = 'inc-badge inc-badge-warning';
                    note = '';
                    playable = true;
                }
            } else if (failedInJob) {
                stateKey = 'FAILED';
                symbol = '!';
                badgeText = 'Thất bại';
                badgeClass = 'inc-badge inc-badge-danger';
                note = '';
                canSelectToAdd = !!(status && status.activeVideoPackageId && status.incrementalFeatureEnabled && isSharedLayout && !missingGlobal);
            } else if (!status || !status.hasVideo || !status.activeVideoPackageId) {
                stateKey = 'NOT_CREATED';
                symbol = '○';
                badgeText = 'Chưa có';
                badgeClass = 'inc-badge inc-badge-muted';
                note = '';
            } else {
                stateKey = 'ELIGIBLE_TO_ADD';
                symbol = '○';
                badgeText = 'Chưa có';
                badgeClass = 'inc-badge inc-badge-muted';
                var estBytes = estimates[id];
                note = (typeof estBytes === 'number' && isFinite(estBytes) && estBytes > 0)
                    ? ('Ước tính ~' + formatBytes(estBytes))
                    : '';
                canSelectToAdd = !!(status.incrementalFeatureEnabled && !jobActive && isSharedLayout && !missingGlobal);
            }

            return {
                id: id,
                label: meta.label,
                shortLabel: meta.shortLabel,
                stateKey: stateKey,
                symbol: symbol,
                badgeText: badgeText,
                badgeClass: badgeClass,
                recordedBytes: (elig && typeof elig.recordedBytes === 'number' && stateKey !== 'MISSING_REMOTE') ? elig.recordedBytes : null,
                segmentCount: elig && typeof elig.segmentCount === 'number' ? elig.segmentCount : null,
                codec: elig && elig.actualCodecString ? elig.actualCodecString : null,
                level: elig && elig.actualH264Level ? elig.actualH264Level : null,
                note: note,
                canSelectToAdd: canSelectToAdd,
                playable: playable
            };
        });
    }

    /**
     * Classifies honest availability & missing-object / rebuild status concisely in Vietnamese.
     */
    function resolveAvailabilityBanner(status) {
        if (!status || !status.hasVideo) {
            return {
                key: 'NO_VIDEO',
                level: 'neutral',
                symbol: '○',
                title: 'Chưa có video',
                message: 'Chọn tệp video gốc tại máy để xử lý và tải lên R2.',
                canExplicitRebuild: false
            };
        }
        var a = status.recoveryAssessment;
        if (!a || a.historicalMetadataState === 'NONE' || a.decision === 'NO_DELIVERY_MEDIA_YET') {
            return {
                key: 'NO_PACKAGE_YET',
                level: 'neutral',
                symbol: '○',
                title: 'Chưa có gói HLS',
                message: status.localSourceAvailable
                    ? 'Chọn chất lượng bên dưới và nhấn "Xử lý & tải lên R2".'
                    : 'Không tìm thấy tệp gốc trên máy chủ này.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE' || a.physicalAvailabilityState === 'PARTIALLY_MISSING') {
            var localNote = status.localSourceAvailable
                ? 'Chọn chất lượng bên dưới để xử lý lại từ tệp gốc tại máy.'
                : 'Không có tệp gốc tại máy chủ này (cần xử lý trên máy chứa nguồn hoặc quy trình khôi phục OPTIMIZATION06).';
            return {
                key: 'CONFIRMED_MISSING_OBJECTS',
                level: 'danger',
                symbol: '✕',
                title: 'Thiếu tệp phát sóng trên R2',
                message: 'Dữ liệu cũ trên R2 không còn đầy đủ. ' + localNote,
                canExplicitRebuild: !!(a.eligibleForExplicitDeliveryRebuild && status.incrementalFeatureEnabled && status.localSourceAvailable && !a.sourceReplacementRequired)
            };
        }
        if (a.sourceReplacementRequired || a.decision === 'SOURCE_REPLACEMENT_REQUIRED') {
            return {
                key: 'SOURCE_REPLACEMENT_REQUIRED',
                level: 'danger',
                symbol: '!',
                title: 'Cần chọn lại tệp nguồn',
                message: 'Không xác minh được tệp nguồn hiện tại. Hãy chọn tệp video thay thế.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'STORAGE_UNAVAILABLE') {
            if (a.reasonCode === 'REMOTE_STORAGE_AUTHORIZATION_FAILED') {
                return {
                    key: 'REMOTE_AUTH_FAILED',
                    level: 'danger',
                    symbol: '!',
                    title: 'Lỗi xác thực quyền truy cập R2 (401/403)',
                    message: 'Không có quyền đọc/kiểm tra kho lưu trữ R2. Kiểm tra lại khóa API R2; hệ thống không kết luận thiếu tệp phát sóng.',
                    canExplicitRebuild: false
                };
            }
            return {
                key: 'REMOTE_CHECK_UNAVAILABLE',
                level: 'warning',
                symbol: '!',
                title: 'Không kết nối được R2 tạm thời',
                message: 'Chưa kiểm tra được tệp trên R2 do lỗi kết nối hoặc hết thời gian chờ. Hệ thống không kết luận thiếu tệp — vui lòng thử lại sau.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'VERIFIED_PRESENT' && a.safeForZeroCopyReuse) {
            return {
                key: 'VERIFIED_REUSABLE',
                level: 'success',
                symbol: '✓',
                title: 'Đã xác minh lưu trữ R2 (' + formatTierList(status.currentAvailableTiers) + ')',
                message: 'Tệp phát sóng trên R2 đầy đủ và hợp lệ. Có thể bổ sung chất lượng còn thiếu mà không mã hóa lại bản hiện có.',
                canExplicitRebuild: false
            };
        }
        if (a.historicalMetadataState === 'READY_LEGACY_EXCLUSIVE') {
            return {
                key: 'LEGACY_PACKAGE',
                level: 'warning',
                symbol: '◌',
                title: 'Gói HLS cũ (chưa hỗ trợ bổ sung từng chất lượng)',
                message: status.localSourceAvailable
                    ? 'Chọn chất lượng muốn tạo bên dưới và nhấn "Xử lý & tải lên R2" để tạo gói mới.'
                    : 'Gói hiện tại thuộc định dạng cũ và không có tệp gốc trên máy này.',
                canExplicitRebuild: !!(a.eligibleForExplicitDeliveryRebuild && status.incrementalFeatureEnabled && status.localSourceAvailable)
            };
        }
        return {
            key: 'UNVERIFIED_METADATA_ONLY',
            level: 'neutral',
            symbol: '○',
            title: (status.currentAvailableTiers && status.currentAvailableTiers.length > 0)
                ? ('Đã ghi nhận (' + formatTierList(status.currentAvailableTiers) + ') — chưa xác minh tệp thực tế trên R2')
                : 'Đã ghi nhận — chưa xác minh tệp thực tế trên R2',
            message: 'Gói HLS đã sẵn sàng theo bản ghi hệ thống. Nhấn "Kiểm tra lưu trữ" khi cần xác minh tệp thực tế trên R2.',
            canExplicitRebuild: false
        };
    }

    /**
     * Builds concise Vietnamese operation summary for "Bổ sung".
     */
    function buildAddOperationSummary(status, selectedAdditions) {
        var additions = Array.isArray(selectedAdditions) ? selectedAdditions : [];
        var current = (status && Array.isArray(status.currentAvailableTiers)) ? status.currentAvailableTiers : [];
        var assessment = (status && status.recoveryAssessment) ? status.recoveryAssessment : null;
        var verifiedReuse = !!(assessment && assessment.safeForZeroCopyReuse);
        var audioCount = (status && typeof status.activeAudioTrackCount === 'number') ? status.activeAudioTrackCount : 0;

        var lines = [];
        lines.push({
            label: 'Giữ nguyên:',
            value: verifiedReuse
                ? (formatTierList(current) + ' (không mã hóa lại)')
                : (formatTierList(current) + ' (sẽ kiểm tra tệp R2 trước khi xử lý)')
        });
        lines.push({
            label: 'Mã hóa mới:',
            value: additions.length > 0 ? formatTierList(additions) : 'Chưa chọn'
        });
        lines.push({
            label: 'Âm thanh:',
            value: audioCount > 0
                ? ('Giữ nguyên ' + audioCount + ' luồng hiện có')
                : 'Không có âm thanh cần liên kết lại'
        });
        if (!verifiedReuse) {
            var reasonText = (assessment && assessment.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE')
                ? 'Thiếu tệp cũ trên R2 — cần tạo lại gói từ tệp nguồn.'
                : 'Nếu tệp cũ không hợp lệ, hệ thống sẽ báo lỗi an toàn (không tự mã hóa lại toàn bộ).';
            lines.push({
                label: 'Lưu ý:',
                value: reasonText
            });
        }
        return lines;
    }

    /**
     * Summarizes bounded database-recorded storage accounting for UI presentation.
     */
    function buildStorageMetrics(status) {
        var rep = (status && status.recordedStorageReport) ? status.recordedStorageReport : null;
        if (!rep) {
            return {
                available: false,
                primaryBytes: null,
                primaryText: UNKNOWN_SIZE_TEXT,
                emptyMessage: UNKNOWN_SIZE_TEXT,
                items: []
            };
        }
        var uniqueStored = rep.totalUniqueRecordedNonPurgedBytes || 0;
        var verifiedUnique = rep.verifiedUniqueRenditionBytes || 0;
        var logicalTotal = rep.logicalPackageReferencedBytes || 0;
        var savedBytes = rep.deduplicatedSavedBytes || 0;
        var rollbackOnly = rep.rollbackOnlyUniqueRenditionBytes || 0;
        var missingBytes = rep.missingUnverifiedRenditionBytes || 0;
        var unknownStaging = !!rep.containsUnknownStagingBytes;

        var assessment = (status && status.recoveryAssessment) ? status.recoveryAssessment : null;
        var missingRemote = !!(assessment && (
            assessment.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE'
            || assessment.physicalAvailabilityState === 'PARTIALLY_MISSING'
        ));
        var isUnverifiedLegacy = !!(assessment && assessment.historicalMetadataState === 'READY_LEGACY_EXCLUSIVE'
            && assessment.physicalAvailabilityState !== 'VERIFIED_PRESENT');
        var hasPlayableActive = !!(status && status.activeVideoPackageId && !missingRemote && verifiedUnique > 0);
        var hasNoActivePackage = !(status && status.activeVideoPackageId);

        if (uniqueStored <= 0 && logicalTotal <= 0 && missingBytes <= 0) {
            return {
                available: false,
                primaryBytes: null,
                primaryText: UNKNOWN_SIZE_TEXT,
                emptyMessage: UNKNOWN_SIZE_TEXT,
                items: []
            };
        }

        var displayPrimary = (missingRemote || hasNoActivePackage)
            ? 0
            : (verifiedUnique > 0 ? verifiedUnique : uniqueStored);
        var primaryText = missingRemote
            ? '0 B đã xác minh trên R2'
            : (hasNoActivePackage
                ? '0 B (chưa có gói phát sóng đang hoạt động)'
                : (isUnverifiedLegacy ? (formatBytes(uniqueStored) + ' (chưa xác minh R2)') : formatBytes(displayPrimary)));

        var items = [];
        if (missingRemote || hasNoActivePackage) {
            items.push({
                label: 'Dung lượng đang phát',
                value: '0 B',
                hint: 'Không có gói phát sóng khả dụng hiện tại.'
            });
        }
        items.push(
            {
                label: 'Dung lượng lịch sử đã ghi nhận (CSDL)',
                value: formatBytes(uniqueStored),
                hint: 'Bản ghi siêu dữ liệu không trùng lặp; không phải dung lượng đang phát.'
            },
            {
                label: 'Tổng dung lượng logic',
                value: logicalTotal > 0 ? formatBytes(logicalTotal) : '—',
                hint: 'Nếu mỗi gói lưu bản sao riêng.'
            },
            {
                label: 'Tiết kiệm nhờ tái sử dụng',
                value: savedBytes > 0 ? formatBytes(savedBytes) : '0 B',
                hint: 'Không sao chép hoặc tải lên lại.'
            }
        );
        if (rollbackOnly > 0) {
            items.push({
                label: 'Giữ cho khôi phục gói trước',
                value: formatBytes(rollbackOnly),
                hint: 'Đã tính trong tổng duy nhất.'
            });
        }
        if (missingBytes > 0) {
            items.push({
                label: 'Bản ghi thiếu / chưa xác minh',
                value: formatBytes(missingBytes),
                hint: 'Tách riêng khỏi dung lượng đã xác minh.'
            });
        }
        if (unknownStaging) {
            items.push({
                label: 'Đang xử lý',
                value: UNKNOWN_SIZE_TEXT,
                hint: 'Cập nhật sau khi hoàn tất.'
            });
        }
        var basisNoteText = (missingRemote || hasNoActivePackage)
            ? 'Chỉ phản ánh bản ghi siêu dữ liệu lịch sử trong CSDL, không phải dung lượng phát sóng hiện tại hoặc thống kê trực tiếp từ R2.'
            : 'Số liệu theo bản ghi hệ thống (không phải hóa đơn trực tiếp từ R2).';
        return {
            available: true,
            primaryBytes: displayPrimary,
            primaryText: primaryText,
            hasPlayableActive: hasPlayableActive,
            basisNote: basisNoteText,
            items: items
        };
    }

    function formatApiError(httpStatus, data) {
        var code = data && data.code ? String(data.code) : '';
        var rawMsg = data && data.message ? String(data.message) : '';
        if (httpStatus === 503 || code === 'INCREMENTAL_HLS_DISABLED') {
            return {
                level: 'warning',
                disabled: true,
                message: 'Tính năng quản lý chất lượng HLS hiện đang tắt trên máy chủ.'
            };
        }
        if (httpStatus === 409) {
            if (code === 'STALE_PACKAGE_VERSION') {
                return {
                    level: 'warning',
                    stale: true,
                    message: 'Trạng thái gói HLS đã thay đổi. Hệ thống đã tải lại dữ liệu mới nhất.'
                };
            }
            if (code === 'ACTIVE_JOB_CONFLICT') {
                return {
                    level: 'warning',
                    stale: true,
                    message: 'Đang có tác vụ xử lý khác cho tập phim này. Chờ hoàn tất hoặc hủy tác vụ hiện tại.'
                };
            }
            if (code === 'REMOTE_OBJECTS_MISSING') {
                return {
                    level: 'error',
                    stale: true,
                    message: 'Tệp phát sóng trên R2 bị thiếu hoặc chưa xác minh hợp lệ.'
                };
            }
            return {
                level: 'warning',
                stale: true,
                message: sanitizeErrorText(rawMsg, 'Trạng thái đã thay đổi. Vui lòng thử lại.')
            };
        }
        if (httpStatus === 403) {
            return {
                level: 'error',
                message: 'Không có quyền thực hiện hoặc phiên đăng nhập đã hết hạn.'
            };
        }
        if (httpStatus === 400) {
            return {
                level: 'error',
                message: sanitizeErrorText(rawMsg, 'Dữ liệu yêu cầu không hợp lệ.')
            };
        }
        return {
            level: 'error',
            message: sanitizeErrorText(rawMsg, 'Không thể hoàn tất thao tác (mã ' + (httpStatus || 'mạng') + ').')
        };
    }

    function initIncrementalHlsAdmin(customRoot, customDeps) {
        var doc = customRoot || (typeof document !== 'undefined' ? document : null);
        if (!doc) return null;
        var deps = customDeps || {};
        var fetchFn = deps.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var setTimeoutFn = deps.setTimeout || setTimeout;
        var clearTimeoutFn = deps.clearTimeout || clearTimeout;
        var HlsProgressUi = deps.HlsProgressUi || (root && root.ScreenAdminHlsProgress) || null;

        var host = doc.getElementById('hybridTracksSection');
        var section = doc.getElementById('incrementalHlsSection');
        if (!host || !section || !fetchFn) return null;

        var apiBase = host.getAttribute('data-incremental-hls-api')
            || section.getAttribute('data-incremental-hls-api')
            || '';
        if (!apiBase) return null;

        var isArchivedReadOnly = host.getAttribute('data-entry-status') === 'ARCHIVED'
            || host.getAttribute('data-title-status') === 'ARCHIVED';
        var ssrFeatureEnabled = host.getAttribute('data-incremental-renditions-enabled') === 'true';

        // DOM references
        var alertBox = doc.getElementById('incHlsAlert');
        var featureDisabledNote = doc.getElementById('incHlsDisabledNotice');
        var availabilityBanner = doc.getElementById('incHlsAvailabilityBanner');
        var availabilityTitle = doc.getElementById('incHlsAvailabilityTitle');
        var availabilityMsg = doc.getElementById('incHlsAvailabilityMessage');
        var verifyRemoteBtn = doc.getElementById('incHlsVerifyRemoteBtn');
        var refreshBtn = doc.getElementById('incHlsRefreshBtn');
        var openRebuildBtn = doc.getElementById('incHlsOpenRebuildBtn');
        var profileBadge = doc.getElementById('incHlsProfileBadge');
        var layoutBadge = doc.getElementById('incHlsLayoutBadge');
        var tiersBody = doc.getElementById('incHlsTiersBody');
        var tiersTableWrap = doc.getElementById('incHlsTiersTableWrap');

        // Source metadata strip (collapsed inside "Nguồn mã hóa" disclosure)
        var sourceFilenameEl = doc.getElementById('incHlsSourceFilename');
        var sourceMetaEl = doc.getElementById('incHlsSourceMeta');
        var sourceOfflineNoteEl = doc.getElementById('incHlsSourceOfflineNote');

        // Active / recent job card + compact terminal history disclosure
        var jobHistorySummary = doc.getElementById('incHlsJobHistorySummary');
        var jobHistorySummaryText = doc.getElementById('incHlsJobHistorySummaryText');
        var jobHistoryDetails = doc.getElementById('incHlsJobHistoryDetails');
        var jobCard = doc.getElementById('incHlsActiveJobCard');
        var jobHeaderTitle = doc.getElementById('incHlsJobTitle');
        var jobStatusBadge = doc.getElementById('incHlsJobStatusBadge');
        var jobMetaEl = doc.getElementById('incHlsJobMeta');
        var jobMsgEl = doc.getElementById('incHlsProgressMessage');
        var jobTrackEl = doc.getElementById('incHlsProgressTrack');
        var jobBarEl = doc.getElementById('incHlsProgressBar');
        var jobMetricsEl = doc.getElementById('incHlsProgressMetrics');
        var jobTiersEl = doc.getElementById('incHlsProgressTiers');
        var jobStaleEl = doc.getElementById('incHlsProgressStaleNote');
        var jobErrorEl = doc.getElementById('incHlsJobErrorText');
        var jobPollingNote = doc.getElementById('incHlsPollingNote');
        var jobTechDetails = doc.getElementById('incHlsJobTechDetails');
        var jobTechContent = doc.getElementById('incHlsJobTechContent');
        var cancelJobBtn = doc.getElementById('incHlsCancelJobBtn');
        var retryJobBtn = doc.getElementById('incHlsRetryJobBtn');

        // Initial immutable publication panel (when video attached without active package yet)
        var initialPanel = doc.getElementById('incHlsInitialPanel');
        var initialProfileSelect = doc.getElementById('incHlsInitialProfile');
        var initialTier2160 = doc.getElementById('incInitialTier2160p');
        var initialTier1080 = doc.getElementById('incInitialTier1080p');
        var initialTier720 = doc.getElementById('incInitialTier720p');
        var initialCompatNote = doc.getElementById('incHlsInitialCompatNote');
        var initialSubmitBtn = doc.getElementById('incHlsInitialSubmitBtn');

        // Add missing renditions panel
        var addPanel = doc.getElementById('incHlsAddPanel');
        var addCheckboxesWrap = doc.getElementById('incHlsAddCheckboxes');
        var addSummaryList = doc.getElementById('incHlsAddSummaryList');
        var addPreserveNotice = doc.getElementById('incHlsAddPreserveNotice');
        var addSourceUnavailableNote = doc.getElementById('incHlsAddSourceUnavailableNote');
        var addSubmitBtn = doc.getElementById('incHlsAddSubmitBtn');
        var advancedRebuildCard = doc.getElementById('incHlsAdvancedRebuildCard');

        // Storage panel
        var storagePrimaryValue = doc.getElementById('incHlsStoragePrimaryValue');
        var storageDetails = doc.getElementById('incHlsStorageDetails');
        var storageGrid = doc.getElementById('incHlsStorageGrid');
        var storageBasisNote = doc.getElementById('incHlsStorageBasisNote');
        var storageEmptyNote = doc.getElementById('incHlsStorageEmptyNote');

        // Explicit recovery / rebuild panel (supports published legacy, missing R2, or explicit rebuild with custom qualities!)
        var recoveryPanel = doc.getElementById('incHlsRecoveryPanel');
        var recoveryHeading = doc.getElementById('incHlsRecoveryHeading');
        var recoveryProfileSelect = doc.getElementById('incHlsRecoveryProfile');
        var recoveryTier2160 = doc.getElementById('incRecoveryTier2160p');
        var recoveryTier1080 = doc.getElementById('incRecoveryTier1080p');
        var recoveryTier720 = doc.getElementById('incRecoveryTier720p');
        var recoveryCompatNote = doc.getElementById('incHlsRecoveryCompatNote');
        var recoveryErrorNote = doc.getElementById('incHlsRecoveryErrorNote');
        var recoverySubmitBtn = doc.getElementById('incHlsRecoverySubmitBtn');

        // Rollback panel & modal
        var rollbackPanel = doc.getElementById('incHlsRollbackPanel');
        var rollbackList = doc.getElementById('incHlsRollbackList');
        var rollbackDialog = doc.getElementById('incrementalRollbackDialog');
        var rollbackDialogSummary = doc.getElementById('incRollbackDialogSummary');
        var rollbackConfirmBtn = doc.getElementById('incRollbackConfirmBtn');
        var rollbackCancelBtn = doc.getElementById('incRollbackCancelBtn');

        // Duplicate progress suppression reference (top video card)
        var simpleProgressWrap = doc.getElementById('simpleProcessingProgressWrap');

        var state = {
            status: null,
            loading: false,
            backgroundRefreshing: false,
            verifyingRemote: false,
            mutating: false,
            featureEnabled: ssrFeatureEnabled,
            manualRebuildOpen: false,
            selectedAdditions: [],
            currentAddIdempotencyKey: null,
            currentAddSignature: '',
            currentInitialIdempotencyKey: null,
            currentInitialSignature: '',
            currentRecoveryIdempotencyKey: null,
            currentRecoverySignature: '',
            pendingRollbackCandidate: null,
            rollbackTriggerEl: null,
            pollTimerId: null,
            pollAttempts: 0,
            consecutivePollErrors: 0,
            requestSeq: 0,
            latestAppliedSeq: 0,
            destroyed: false
        };

        function getCsrfHeaders() {
            var tokenMeta = doc.querySelector('meta[name="_csrf"]');
            var headerMeta = doc.querySelector('meta[name="_csrf_header"]');
            var token = tokenMeta ? tokenMeta.getAttribute('content') : null;
            var header = headerMeta ? headerMeta.getAttribute('content') : 'X-CSRF-TOKEN';
            var headers = { 'Accept': 'application/json' };
            if (token) {
                headers[header || 'X-CSRF-TOKEN'] = token;
            }
            return headers;
        }

        function parseJsonSafely(resp) {
            if (!resp || typeof resp.text !== 'function') {
                return resp && typeof resp.json === 'function' ? resp.json().catch(function () { return null; }) : Promise.resolve(null);
            }
            return resp.text().then(function (txt) {
                if (!txt) return null;
                try { return JSON.parse(txt); } catch (_) { return null; }
            });
        }

        function showAlert(level, msg) {
            if (!alertBox) return;
            alertBox.style.display = 'block';
            alertBox.className = 'hls-alert hls-alert-' + (level || 'info');
            alertBox.textContent = msg;
        }

        function hideAlert() {
            if (!alertBox) return;
            alertBox.style.display = 'none';
            alertBox.textContent = '';
        }

        function stopPolling(noteText) {
            if (state.pollTimerId !== null) {
                clearTimeoutFn(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (jobPollingNote) {
                jobPollingNote.textContent = noteText || '';
            }
        }

        function scheduleNextPoll() {
            if (state.destroyed || state.pollTimerId !== null) return;
            if (doc.hidden) {
                stopPolling('Tab đang ẩn — hệ thống vẫn tiếp tục xử lý nền; giao diện sẽ tự cập nhật lại khi bạn quay lại tab này.');
                return;
            }
            if (state.pollAttempts >= MAX_POLL_ATTEMPTS) {
                stopPolling('Đã dừng tự động cập nhật. Nhấn "Làm mới" để kiểm tra lại.');
                return;
            }
            var delay = computePollDelayMs(state.pollAttempts);
            if (jobPollingNote) {
                jobPollingNote.textContent = 'Tự động cập nhật sau ' + Math.round(delay / 1000) + ' giây...';
            }
            state.pollTimerId = setTimeoutFn(function () {
                state.pollTimerId = null;
                state.pollAttempts += 1;
                loadStatus({ verifyRemote: false, isPoll: true });
            }, delay);
        }

        function getAddSelectionSignature(additions) {
            var pkgId = state.status && state.status.activeVideoPackageId ? state.status.activeVideoPackageId : '';
            var pkgVer = state.status && state.status.activeVideoPackageVersion != null ? String(state.status.activeVideoPackageVersion) : '';
            return pkgId + ':' + pkgVer + ':' + additions.slice().sort().join(',');
        }

        function syncPillVisualState(cb) {
            if (!cb || !cb.parentElement || !cb.parentElement.classList) return;
            if (cb.checked && !cb.disabled) {
                cb.parentElement.classList.add('is-selected');
            } else {
                cb.parentElement.classList.remove('is-selected');
            }
            if (cb.disabled) {
                cb.parentElement.classList.add('is-disabled');
            } else {
                cb.parentElement.classList.remove('is-disabled');
            }
        }

        function renderSourceStrip() {
            var st = state.status;
            if (!st) return;
            var existingRelPath = sourceFilenameEl && typeof sourceFilenameEl.getAttribute === 'function'
                ? sourceFilenameEl.getAttribute('data-local-relative-path')
                : null;
            var displaySourcePath = st.localSourceRelativePath || existingRelPath || st.localSourceFilename || null;
            if (sourceFilenameEl && displaySourcePath) {
                sourceFilenameEl.textContent = displaySourcePath;
            }
            var localSourcePathEl = doc.getElementById('simpleLocalSourcePathText');
            if (localSourcePathEl && displaySourcePath) {
                localSourcePathEl.textContent = displaySourcePath;
            }
            if (sourceMetaEl) {
                var parts = [];
                if (typeof st.localSourceSizeBytes === 'number' && st.localSourceSizeBytes > 0) {
                    parts.push(formatBytes(st.localSourceSizeBytes));
                }
                if (st.hasVideo) {
                    parts.push(st.localSourceAvailable ? 'Có tệp nguồn cục bộ' : 'Không tìm thấy tệp gốc trên máy này');
                }
                sourceMetaEl.textContent = parts.join(' • ');
            }
            if (sourceOfflineNoteEl) {
                if (st.hasVideo && !st.localSourceAvailable && st.activeVideoPackageId) {
                    sourceOfflineNoteEl.style.display = 'block';
                    sourceOfflineNoteEl.textContent = 'Ổ đĩa hoặc thư mục chứa tệp gốc hiện chưa kết nối. Video HLS đã xuất bản vẫn phát bình thường; cần kết nối lại tệp gốc nếu muốn mã hóa thêm chất lượng.';
                } else {
                    sourceOfflineNoteEl.style.display = 'none';
                    sourceOfflineNoteEl.textContent = '';
                }
            }
            // Truthfully sync top Video card published HLS summary (Phase B1 — no duplicate badges/filenames)
            var activeEyebrowEl = doc.getElementById('activeVideoEyebrow');
            var formatEl = doc.getElementById('videoCardFormatText');
            var profileFactEl = doc.getElementById('videoCardProfileFact');
            var profileTextEl = doc.getElementById('videoCardProfileText');
            var sizeFactEl = doc.getElementById('videoCardSizeFact');
            var sizeTextEl = doc.getElementById('videoCardSizeText');
            var assessment = st.recoveryAssessment || null;
            var allMissing = !!(assessment && assessment.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE');
            var playableTiers = (!allMissing && st.activeVideoPackageId && Array.isArray(st.tierEligibilities) && st.tierEligibilities.length > 0)
                ? st.tierEligibilities
                    .filter(function (t) {
                        if (!t || !t.qualityTier) return false;
                        if (t.dbStatus === 'MISSING_UNVERIFIED' || t.dbStatus === 'FAILED_ABANDONED') return false;
                        if (assessment && Array.isArray(assessment.renditionDetails)) {
                            var match = assessment.renditionDetails.find(function (rd) { return rd && rd.qualityTier === t.qualityTier; });
                            if (match && match.physicalState === 'MISSING_IN_REMOTE_STORAGE') return false;
                        }
                        return true;
                    })
                    .map(function (t) { return t.qualityTier; })
                : ((!allMissing && st.activeVideoPackageId && Array.isArray(st.currentAvailableTiers)) ? st.currentAvailableTiers : []);
            var hasPlayableActive = playableTiers.length > 0;
            if (activeEyebrowEl) {
                activeEyebrowEl.style.display = 'none';
            }
            if (formatEl) {
                var activeJob = st.activeJob && isActiveJobStatus(st.activeJob.status);
                if (hasPlayableActive) {
                    formatEl.textContent = 'HLS (' + formatTierList(playableTiers) + ')';
                } else if (activeJob) {
                    formatEl.textContent = 'Chưa sẵn sàng (đang đóng gói)';
                } else {
                    formatEl.textContent = 'Chưa có bản phát sóng';
                }
            }
            if (profileFactEl && profileTextEl) {
                if (hasPlayableActive && st.encodingProfile) {
                    profileFactEl.style.display = 'inline-flex';
                    profileTextEl.textContent = formatProfileLabel(st.encodingProfile);
                } else {
                    profileFactEl.style.display = 'none';
                }
            }
            if (sizeFactEl && sizeTextEl) {
                var storageMetrics = buildStorageMetrics(st);
                if (hasPlayableActive && storageMetrics.available && storageMetrics.primaryBytes > 0) {
                    sizeFactEl.style.display = 'inline-flex';
                    sizeTextEl.textContent = formatBytes(storageMetrics.primaryBytes);
                } else {
                    sizeFactEl.style.display = 'none';
                }
            }
            // Keep top Video card free of competing duplicate retry button / stale subtext when incremental panel is authoritative
            if (state.featureEnabled && st && st.hasVideo) {
                var topRetryBtn = doc.getElementById('simpleRetryPackagingBtn');
                if (topRetryBtn) {
                    topRetryBtn.style.display = 'none';
                }
                var topSubtext = doc.getElementById('simpleProcessingSubtext');
                if (topSubtext && (st.activeJob || st.activeVideoPackageId)) {
                    topSubtext.textContent = '';
                }
            }
        }

        function renderAddSummary() {
            if (!addSummaryList) return;
            addSummaryList.replaceChildren();
            var lines = buildAddOperationSummary(state.status, state.selectedAdditions);
            lines.forEach(function (line) {
                var li = doc.createElement('li');
                var strong = doc.createElement('strong');
                strong.textContent = line.label + ' ';
                li.appendChild(strong);
                var span = doc.createElement('span');
                span.textContent = line.value;
                li.appendChild(span);
                addSummaryList.appendChild(li);
            });
            var sourceAvailable = !!(state.status && state.status.localSourceAvailable !== false);
            if (addSourceUnavailableNote) {
                addSourceUnavailableNote.style.display = !sourceAvailable ? 'block' : 'none';
            }
            if (addPreserveNotice) {
                var currentTiers = (state.status && Array.isArray(state.status.currentAvailableTiers)) ? state.status.currentAvailableTiers : [];
                if (sourceAvailable && state.selectedAdditions.length > 0 && currentTiers.length > 0) {
                    addPreserveNotice.style.display = 'block';
                    var existingLabel = currentTiers.indexOf('2160p') >= 0 && currentTiers.length === 1
                        ? 'Video 4K hiện tại'
                        : ('Video ' + formatTierList(currentTiers) + ' hiện tại');
                    addPreserveNotice.textContent = 'Bổ sung chất lượng đã chọn. ' + existingLabel + ' vẫn được giữ nguyên, không cần mã hóa lại.';
                } else {
                    addPreserveNotice.style.display = 'none';
                    addPreserveNotice.textContent = '';
                }
            }
            if (addSubmitBtn) {
                var jobActive = !!(state.status && state.status.activeJob && isActiveJobStatus(state.status.activeJob.status));
                addSubmitBtn.disabled = state.mutating
                    || state.loading
                    || !state.featureEnabled
                    || !sourceAvailable
                    || isArchivedReadOnly
                    || jobActive
                    || state.selectedAdditions.length === 0;
            }
        }

        function selectTierForQuickAdd(tierId) {
            if (!tierId) return;
            if (state.selectedAdditions.indexOf(tierId) < 0) {
                state.selectedAdditions.push(tierId);
            }
            renderTiersAndAddForm();
            if (addPanel && typeof addPanel.scrollIntoView === 'function') {
                addPanel.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
            }
            if (addSubmitBtn && !addSubmitBtn.disabled && typeof addSubmitBtn.focus === 'function') {
                addSubmitBtn.focus();
            }
        }

        function renderTiersAndAddForm() {
            var st = state.status;
            var rows = resolveTierRows(st, null);
            var hasActivePkg = !!(st && st.activeVideoPackageId);
            var watchUrl = (st && st.publicWatchUrl) ? st.publicWatchUrl : null;
            if (!watchUrl) {
                var existingWatchLink = doc.getElementById('simplePublicWatchLink');
                if (existingWatchLink && typeof existingWatchLink.getAttribute === 'function') {
                    watchUrl = existingWatchLink.getAttribute('href');
                }
            }

            if (tiersTableWrap) {
                tiersTableWrap.style.display = (st && st.hasVideo) ? 'block' : 'none';
            }

            if (tiersBody) {
                tiersBody.replaceChildren();
                rows.forEach(function (r) {
                    var tr = doc.createElement('tr');
                    tr.setAttribute('data-tier-row', r.id);

                    var tdName = doc.createElement('td');
                    var nameStrong = doc.createElement('strong');
                    nameStrong.className = 'inc-tier-name';
                    nameStrong.textContent = r.shortLabel;
                    tdName.appendChild(nameStrong);
                    tr.appendChild(tdName);

                    var tdStatus = doc.createElement('td');
                    var badge = doc.createElement('span');
                    badge.className = r.badgeClass;
                    badge.setAttribute('data-tier-state', r.stateKey);
                    badge.textContent = r.symbol + ' ' + r.badgeText;
                    tdStatus.appendChild(badge);
                    if (r.note) {
                        var noteDiv = doc.createElement('div');
                        noteDiv.className = 'hls-subtext inc-tier-note';
                        noteDiv.textContent = r.note;
                        tdStatus.appendChild(noteDiv);
                    }
                    tr.appendChild(tdStatus);

                    var tdMeta = doc.createElement('td');
                    tdMeta.className = 'inc-tier-size';
                    tdMeta.textContent = r.recordedBytes != null ? formatBytes(r.recordedBytes) : '—';
                    tr.appendChild(tdMeta);

                    var tdAction = doc.createElement('td');
                    tdAction.className = 'inc-tier-action';
                    if (r.playable) {
                        var keepTag = doc.createElement('span');
                        keepTag.className = 'hls-subtext';
                        keepTag.textContent = 'Giữ nguyên';
                        tdAction.appendChild(keepTag);
                    } else if (r.canSelectToAdd && !isArchivedReadOnly) {
                        var quickAddBtn = doc.createElement('button');
                        quickAddBtn.type = 'button';
                        quickAddBtn.className = 'admin-secondary-button hls-btn-sm';
                        quickAddBtn.setAttribute('data-quick-add-tier', r.id);
                        quickAddBtn.disabled = state.mutating || state.loading || (st && st.localSourceAvailable === false);
                        quickAddBtn.textContent = 'Bổ sung';
                        quickAddBtn.addEventListener('click', function () {
                            selectTierForQuickAdd(r.id);
                        });
                        tdAction.appendChild(quickAddBtn);
                    } else {
                        var dash = doc.createElement('span');
                        dash.className = 'hls-subtext';
                        dash.textContent = '—';
                        tdAction.appendChild(dash);
                    }
                    tr.appendChild(tdAction);

                    tiersBody.appendChild(tr);
                });
            }

            if (addPanel && addCheckboxesWrap) {
                var addable = rows.filter(function (r) { return r.canSelectToAdd; });
                var assessment = st && st.recoveryAssessment;
                var missingRemote = !!(assessment && (
                    assessment.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE'
                    || assessment.physicalAvailabilityState === 'PARTIALLY_MISSING'
                ));
                var legacyPkg = !!(assessment && assessment.historicalMetadataState === 'READY_LEGACY_EXCLUSIVE');

                if (!state.featureEnabled || !hasActivePkg || addable.length === 0 || isArchivedReadOnly || missingRemote || legacyPkg) {
                    addPanel.style.display = 'none';
                    state.selectedAdditions = [];
                } else {
                    addPanel.style.display = 'block';
                    addCheckboxesWrap.replaceChildren();
                    var stillValid = [];
                    addable.forEach(function (r) {
                        var isChecked = state.selectedAdditions.indexOf(r.id) >= 0;
                        if (isChecked) stillValid.push(r.id);

                        var lbl = doc.createElement('label');
                        lbl.className = 'inc-add-tier-option' + (isChecked ? ' is-selected' : '');
                        var cb = doc.createElement('input');
                        cb.type = 'checkbox';
                        cb.value = r.id;
                        cb.checked = isChecked;
                        cb.disabled = state.mutating;
                        cb.setAttribute('data-inc-add-tier', r.id);
                        cb.addEventListener('change', function () {
                            if (cb.checked) {
                                if (state.selectedAdditions.indexOf(r.id) < 0) {
                                    state.selectedAdditions.push(r.id);
                                }
                            } else {
                                state.selectedAdditions = state.selectedAdditions.filter(function (x) { return x !== r.id; });
                            }
                            syncPillVisualState(cb);
                            renderAddSummary();
                        });
                        lbl.appendChild(cb);
                        var txt = doc.createElement('span');
                        txt.textContent = r.shortLabel;
                        lbl.appendChild(txt);
                        addCheckboxesWrap.appendChild(lbl);
                    });
                    state.selectedAdditions = stillValid;
                    renderAddSummary();
                }
            }
        }

        function renderActiveJob() {
            if (!jobCard) return;
            var job = state.status && state.status.activeJob;
            if (!job) {
                jobCard.style.display = 'none';
                if (jobHistorySummary) jobHistorySummary.style.display = 'none';
                return;
            }
            var active = isActiveJobStatus(job.status);
            var isFailed = job.status === 'FAILED';
            var isCancelled = job.status === 'CANCELLED';
            var isSucceeded = job.status === 'SUCCEEDED';
            var isTerminalStopped = isFailed || isCancelled;
            if (!active && !isTerminalStopped && !isSucceeded) {
                jobCard.style.display = 'none';
                if (jobHistorySummary) jobHistorySummary.style.display = 'none';
                return;
            }

            // Phase B4: Compact history summary for terminal SUCCEEDED/CANCELLED jobs (no large progress card or stale polling notes)
            if ((isSucceeded || isCancelled) && jobHistorySummary) {
                jobCard.style.display = 'none';
                if (jobPollingNote) jobPollingNote.textContent = '';
                jobHistorySummary.style.display = 'block';
                var statusLabel = JOB_STATUS_LABELS[job.status] || job.status;
                var intentLabel = JOB_INTENT_LABELS[job.jobIntent] || 'Xử lý video HLS';
                var summaryParts = [intentLabel + ': ' + statusLabel];
                if (Array.isArray(job.requestedRenditions) && job.requestedRenditions.length > 0) {
                    summaryParts.push(formatTierList(job.requestedRenditions));
                }
                if (job.updatedAt) {
                    summaryParts.push(formatTimestamp(job.updatedAt));
                }
                if (jobHistorySummaryText) {
                    jobHistorySummaryText.textContent = 'Lịch sử xử lý gần nhất — ' + summaryParts.join(' • ');
                }
                if (jobHistoryDetails) {
                    var histParts = [];
                    if (job.jobId) histParts.push('Mã tác vụ: ' + String(job.jobId).slice(0, 8) + '…');
                    if (job.encodingProfile) histParts.push('Hồ sơ: ' + formatProfileLabel(job.encodingProfile));
                    var histElapsed = formatElapsed(job.createdAt, job.updatedAt, Date.now());
                    if (histElapsed) histParts.push('Thời gian: ' + histElapsed);
                    histParts.push('Lần thử: ' + (job.attemptCount || 0) + '/' + (job.maxAttempts || 0));
                    jobHistoryDetails.textContent = histParts.join(' • ');
                }
                return;
            }
            if (jobHistorySummary) {
                jobHistorySummary.style.display = 'none';
            }

            // Avoid showing two overlapping progress bars when top card also has a progress block
            if (simpleProgressWrap && active) {
                simpleProgressWrap.style.display = 'none';
            }

            jobCard.style.display = 'block';
            jobCard.setAttribute('data-job-status', job.status);

            if (jobHeaderTitle) {
                jobHeaderTitle.textContent = JOB_INTENT_LABELS[job.jobIntent] || 'Xử lý video HLS';
            }
            if (jobStatusBadge) {
                var cls = active ? 'inc-badge inc-badge-info'
                    : (isSucceeded ? 'inc-badge inc-badge-success'
                        : (isFailed ? 'inc-badge inc-badge-danger' : 'inc-badge inc-badge-muted'));
                var sym = active ? '↻ ' : (isSucceeded ? '✓ ' : (isFailed ? '! ' : '— '));
                jobStatusBadge.className = cls;
                jobStatusBadge.textContent = sym + (JOB_STATUS_LABELS[job.status] || job.status);
            }
            if (jobMetaEl) {
                var parts = [];
                if (Array.isArray(job.requestedRenditions) && job.requestedRenditions.length > 0) {
                    parts.push(formatTierList(job.requestedRenditions));
                }
                var elapsed = formatElapsed(job.createdAt, active ? null : job.updatedAt, Date.now());
                if (elapsed) {
                    parts.push('Thời gian: ' + elapsed);
                }
                if (job.updatedAt) {
                    parts.push('Cập nhật: ' + formatTimestamp(job.updatedAt));
                }
                jobMetaEl.textContent = parts.join(' • ');
            }

            if (!active && jobPollingNote) {
                jobPollingNote.textContent = '';
            }

            // Build truthful progress payload:
            // - FAILED preserves detailStage, checkpointRetained, failedPhase, uploadedFiles/Bytes (never fabricates percent)
            // - CANCELLED never claims checkpointRetained=true after cleanup (F-03)
            var hasRetainedCp = !!(isFailed && job.progress && job.progress.checkpointRetained === true);
            var effectiveProgress;
            if (isTerminalStopped) {
                var rawProg = job.progress || {};
                effectiveProgress = {
                    phase: job.status,
                    overallPercent: null,
                    encodePercent: null,
                    detailStage: isFailed ? (rawProg.detailStage || null) : null,
                    checkpointRetained: hasRetainedCp,
                    failedPhase: isFailed ? (rawProg.failedPhase || null) : null,
                    uploadedFiles: isFailed ? (rawProg.uploadedFiles || 0) : 0,
                    uploadedBytes: isFailed ? (rawProg.uploadedBytes || 0) : 0
                };
            } else if (isSucceeded) {
                effectiveProgress = { phase: 'COMPLETED', overallPercent: 100, encodePercent: 100 };
            } else {
                effectiveProgress = job.progress || { phase: job.status === 'PENDING' ? 'QUEUED' : 'PROBING_SOURCE' };
            }

            if (HlsProgressUi && typeof HlsProgressUi.renderProgressTelemetry === 'function') {
                HlsProgressUi.renderProgressTelemetry({
                    messageEl: jobMsgEl,
                    trackEl: jobTrackEl,
                    barEl: jobBarEl,
                    metricsEl: jobMetricsEl,
                    tiersEl: jobTiersEl,
                    staleEl: jobStaleEl
                }, effectiveProgress, {
                    doc: doc,
                    active: active,
                    heartbeatAt: job.heartbeatAt || job.updatedAt || null,
                    fallbackMessage: JOB_STATUS_LABELS[job.status] || 'Đang xử lý...'
                });
            } else if (jobMsgEl) {
                jobMsgEl.textContent = JOB_STATUS_LABELS[job.status] || job.status;
            }

            // Completed/Cancelled/Failed MUST NOT show an active animated bar
            if (jobTrackEl) {
                if (isTerminalStopped || isSucceeded) {
                    jobTrackEl.style.display = 'none';
                } else {
                    jobTrackEl.style.display = '';
                }
            }
            if (jobBarEl && (isTerminalStopped || isSucceeded)) {
                jobBarEl.classList.add('is-stopped');
            }

            if (jobErrorEl) {
                if (isFailed && job.lastError) {
                    jobErrorEl.style.display = 'block';
                    jobErrorEl.textContent = sanitizeErrorText(job.lastError, 'Xử lý gặp sự cố.');
                } else {
                    jobErrorEl.style.display = 'none';
                    jobErrorEl.textContent = '';
                }
            }

            if (jobTechDetails && jobTechContent) {
                var techParts = [];
                if (job.jobId) techParts.push('Mã tác vụ: ' + String(job.jobId).slice(0, 8) + '…');
                if (job.encodingProfile) techParts.push('Hồ sơ: ' + formatProfileLabel(job.encodingProfile));
                if (job.effectiveSegmentDurationSeconds) techParts.push('Phân đoạn: ' + job.effectiveSegmentDurationSeconds + 's');
                if (job.effectiveX264Preset) techParts.push('Preset: ' + job.effectiveX264Preset);
                techParts.push('Lần thử: ' + (job.attemptCount || 0) + '/' + (job.maxAttempts || 0));
                jobTechContent.textContent = techParts.join(' • ');
            }

            if (cancelJobBtn) {
                var canCancel = !!(active && job.cancellable && state.featureEnabled && !isArchivedReadOnly);
                cancelJobBtn.style.display = canCancel ? 'inline-flex' : 'none';
                cancelJobBtn.disabled = state.mutating;
            }
            if (retryJobBtn) {
                var primaryActionPanelOpen = !!(
                    (recoveryPanel && recoveryPanel.style.display === 'block')
                    || (initialPanel && initialPanel.style.display === 'block')
                );
                var canRetry = !!(
                    isTerminalStopped
                    && (hasRetainedCp || !primaryActionPanelOpen)
                    && state.featureEnabled
                    && !isArchivedReadOnly
                    && state.status
                    && (hasRetainedCp || state.status.localSourceAvailable)
                );
                retryJobBtn.style.display = canRetry ? 'inline-flex' : 'none';
                retryJobBtn.textContent = hasRetainedCp ? 'Thử tải lên lại (không mã hóa lại)' : 'Thử xử lý lại';
                retryJobBtn.disabled = state.mutating || state.loading;
            }
        }

        function renderStorage() {
            var summary = buildStorageMetrics(state.status);
            if (storagePrimaryValue) {
                storagePrimaryValue.textContent = summary.available ? summary.primaryText : summary.emptyMessage;
            }
            if (!storageGrid) return;
            storageGrid.replaceChildren();
            if (!summary.available) {
                storageGrid.style.display = 'none';
                if (storageDetails) storageDetails.style.display = 'none';
                if (storageEmptyNote) {
                    if (storagePrimaryValue) {
                        storageEmptyNote.style.display = 'none';
                    } else {
                        storageEmptyNote.style.display = 'block';
                        storageEmptyNote.textContent = summary.emptyMessage;
                    }
                }
                if (storageBasisNote) {
                    storageBasisNote.style.display = 'none';
                }
                return;
            }
            if (storageDetails) storageDetails.style.display = 'block';
            storageGrid.style.display = 'grid';
            if (storageEmptyNote) storageEmptyNote.style.display = 'none';
            summary.items.forEach(function (it) {
                var card = doc.createElement('div');
                card.className = 'inc-storage-card';
                var lbl = doc.createElement('div');
                lbl.className = 'inc-storage-label';
                lbl.textContent = it.label;
                var val = doc.createElement('div');
                val.className = 'inc-storage-value';
                val.textContent = it.value;
                var hint = doc.createElement('div');
                hint.className = 'inc-storage-hint';
                hint.textContent = it.hint;
                card.appendChild(lbl);
                card.appendChild(val);
                card.appendChild(hint);
                storageGrid.appendChild(card);
            });
            if (storageBasisNote) {
                storageBasisNote.style.display = 'block';
                storageBasisNote.textContent = summary.basisNote;
            }
        }

        function closeRollbackDialog() {
            if (rollbackDialog) {
                rollbackDialog.hidden = true;
            }
            var trigger = state.rollbackTriggerEl;
            state.pendingRollbackCandidate = null;
            state.rollbackTriggerEl = null;
            if (trigger && typeof trigger.focus === 'function') {
                trigger.focus();
            }
        }

        function openRollbackDialog(candidate, triggerEl) {
            if (!rollbackDialog || !candidate) return;
            state.pendingRollbackCandidate = candidate;
            state.rollbackTriggerEl = triggerEl || null;
            if (rollbackDialogSummary) {
                var curTiers = formatTierList(state.status && state.status.currentAvailableTiers);
                var prevTiers = formatTierList(candidate.renditions);
                rollbackDialogSummary.textContent = 'Chuyển gói phát sóng từ ' + curTiers + ' về ' + prevTiers
                    + ' (' + formatProfileLabel(candidate.encodingProfile) + '). '
                    + 'Không mã hóa lại video, không sao chép hay xóa tệp R2 và giữ nguyên âm thanh tương thích.';
            }
            rollbackDialog.hidden = false;
            if (rollbackConfirmBtn && typeof rollbackConfirmBtn.focus === 'function') {
                rollbackConfirmBtn.focus();
            }
        }

        function renderRollback() {
            if (!rollbackPanel || !rollbackList) return;
            var candidates = (state.status && Array.isArray(state.status.rollbackCandidates))
                ? state.status.rollbackCandidates
                : [];
            var activeJob = state.status && state.status.activeJob;
            var jobActive = !!(activeJob && isActiveJobStatus(activeJob.status));

            if (!state.featureEnabled || candidates.length === 0 || !state.status || !state.status.activeVideoPackageId || isArchivedReadOnly) {
                rollbackPanel.style.display = 'none';
                rollbackList.replaceChildren();
                return;
            }
            rollbackPanel.style.display = 'block';
            rollbackList.replaceChildren();

            candidates.forEach(function (c) {
                var row = doc.createElement('div');
                row.className = 'inc-rollback-item';

                var info = doc.createElement('div');
                info.className = 'inc-rollback-info';
                var title = doc.createElement('div');
                title.className = 'inc-rollback-title';
                title.textContent = 'Gói trước: ' + formatTierList(c.renditions);
                var meta = doc.createElement('div');
                meta.className = 'hls-subtext';
                meta.textContent = formatProfileLabel(c.encodingProfile)
                    + (c.readyAt ? (' • ' + formatTimestamp(c.readyAt)) : '');
                info.appendChild(title);
                info.appendChild(meta);

                var btn = doc.createElement('button');
                btn.type = 'button';
                btn.className = 'admin-secondary-button hls-btn-sm hls-btn-warn';
                btn.textContent = 'Khôi phục gói trước';
                btn.disabled = state.mutating || jobActive;
                btn.setAttribute('data-rollback-pkg-id', c.packageId || '');
                btn.addEventListener('click', function () {
                    openRollbackDialog(c, btn);
                });

                row.appendChild(info);
                row.appendChild(btn);
                rollbackList.appendChild(row);
            });
        }

        function getSelectedInitialTiers() {
            var tiers = [];
            if (initialTier2160 && initialTier2160.checked && !initialTier2160.disabled) tiers.push('2160p');
            if (initialTier1080 && initialTier1080.checked && !initialTier1080.disabled) tiers.push('1080p');
            if (initialTier720 && initialTier720.checked && !initialTier720.disabled) tiers.push('720p');
            return tiers;
        }

        function getSelectedRecoveryTiers() {
            if (!recoveryTier2160 && !recoveryTier1080 && !recoveryTier720) {
                // Backward-compatible fallback for minimal unit-test DOMs without explicit recovery checkboxes
                return ['2160p', '1080p'];
            }
            var tiers = [];
            if (recoveryTier2160 && recoveryTier2160.checked && !recoveryTier2160.disabled) tiers.push('2160p');
            if (recoveryTier1080 && recoveryTier1080.checked && !recoveryTier1080.disabled) tiers.push('1080p');
            if (recoveryTier720 && recoveryTier720.checked && !recoveryTier720.disabled) tiers.push('720p');
            return tiers;
        }

        function renderInitialPanel() {
            if (!initialPanel) return;
            var st = state.status;
            var jobActive = !!(st && st.activeJob && isActiveJobStatus(st.activeJob.status));
            var shouldShow = !!(state.featureEnabled && st && st.hasVideo && !st.activeVideoPackageId && !jobActive && !isArchivedReadOnly);
            initialPanel.style.display = shouldShow ? 'block' : 'none';
            if (!shouldShow) return;

            [initialTier2160, initialTier1080, initialTier720].forEach(syncPillVisualState);
            var selected = getSelectedInitialTiers();
            if (initialCompatNote) {
                var is4kOnly = selected.length === 1 && selected[0] === '2160p';
                if (is4kOnly) {
                    initialCompatNote.style.display = 'block';
                    initialCompatNote.textContent = (HlsProgressUi && HlsProgressUi.FOUR_K_ONLY_COMPAT_WARNING)
                        ? HlsProgressUi.FOUR_K_ONLY_COMPAT_WARNING
                        : 'Chỉ chọn 4K (2160p) có thể không phát được trên một số điện thoại.';
                } else {
                    initialCompatNote.style.display = 'none';
                    initialCompatNote.textContent = '';
                }
            }
            if (initialSubmitBtn) {
                initialSubmitBtn.disabled = state.mutating || state.loading || selected.length === 0;
            }
        }

        function renderRecoveryPanel(banner) {
            if (!recoveryPanel) return;
            var st = state.status;
            var jobActive = !!(st && st.activeJob && isActiveJobStatus(st.activeJob.status));
            var hasActivePkg = !!(st && st.activeVideoPackageId);
            var canOpenManualRebuild = !!(state.featureEnabled && hasActivePkg && st.localSourceAvailable && !isArchivedReadOnly && !jobActive && !banner.canExplicitRebuild);

            if (advancedRebuildCard) {
                advancedRebuildCard.style.display = canOpenManualRebuild ? 'block' : 'none';
            }
            if (openRebuildBtn) {
                openRebuildBtn.style.display = canOpenManualRebuild ? 'inline-flex' : 'none';
                openRebuildBtn.textContent = state.manualRebuildOpen ? 'Ẩn đóng gói lại' : 'Đóng gói lại';
                openRebuildBtn.setAttribute('aria-expanded', state.manualRebuildOpen ? 'true' : 'false');
            }

            var shouldShow = !!(
                state.featureEnabled
                && !jobActive
                && !isArchivedReadOnly
                && st && st.hasVideo && st.sourceVersionId && st.localSourceAvailable
                && (banner.canExplicitRebuild || (state.manualRebuildOpen && hasActivePkg))
            );
            recoveryPanel.style.display = shouldShow ? 'block' : 'none';
            if (!shouldShow) return;

            if (recoveryHeading) {
                recoveryHeading.textContent = banner.key === 'CONFIRMED_MISSING_OBJECTS'
                    ? 'Tạo lại gói HLS từ tệp gốc hiện tại'
                    : (banner.key === 'LEGACY_PACKAGE' ? 'Tạo gói HLS mới từ tệp gốc hiện tại' : 'Đóng gói lại từ tệp gốc hiện tại');
            }

            [recoveryTier2160, recoveryTier1080, recoveryTier720].forEach(syncPillVisualState);
            var selected = getSelectedRecoveryTiers();

            if (recoveryCompatNote) {
                var is4kOnly = selected.length === 1 && selected[0] === '2160p';
                if (is4kOnly) {
                    recoveryCompatNote.style.display = 'block';
                    recoveryCompatNote.textContent = 'Lưu ý: Gói chỉ có 4K (2160p) có thể không phát được trên một số điện thoại.';
                } else {
                    recoveryCompatNote.style.display = 'none';
                    recoveryCompatNote.textContent = '';
                }
            }
            if (recoveryErrorNote) {
                if (selected.length === 0) {
                    recoveryErrorNote.style.display = 'block';
                    recoveryErrorNote.textContent = 'Chọn ít nhất 1 chất lượng.';
                } else {
                    recoveryErrorNote.style.display = 'none';
                    recoveryErrorNote.textContent = '';
                }
            }
            if (recoverySubmitBtn) {
                recoverySubmitBtn.disabled = state.mutating || state.loading || selected.length === 0;
            }
        }

        function renderAll() {
            var st = state.status;
            state.featureEnabled = st ? !!st.incrementalFeatureEnabled : ssrFeatureEnabled;

            if (featureDisabledNote) {
                featureDisabledNote.style.display = state.featureEnabled ? 'none' : 'block';
            }

            if (profileBadge) {
                profileBadge.textContent = formatProfileLabel(st && st.encodingProfile);
                profileBadge.style.display = (st && st.activeVideoPackageId) ? 'inline-flex' : 'none';
            }
            if (layoutBadge) {
                if (st && st.activeStorageLayout === 'SHARED_IMMUTABLE_RENDITIONS') {
                    layoutBadge.textContent = 'Hỗ trợ bổ sung chất lượng';
                    layoutBadge.style.display = 'inline-flex';
                } else if (st && st.activeStorageLayout === 'LEGACY_EXCLUSIVE_PACKAGE') {
                    layoutBadge.textContent = 'Gói cũ';
                    layoutBadge.style.display = 'inline-flex';
                } else {
                    layoutBadge.textContent = 'Chưa có gói';
                    layoutBadge.style.display = 'none';
                }
            }

            var banner = resolveAvailabilityBanner(st);
            if (availabilityBanner) {
                availabilityBanner.className = 'inc-availability-banner inc-availability-' + (state.verifyingRemote ? 'neutral' : banner.level);
            }
            if (availabilityTitle) {
                availabilityTitle.textContent = state.verifyingRemote
                    ? '↻ Đang kiểm tra lưu trữ R2...'
                    : (banner.symbol + ' ' + banner.title);
            }
            if (availabilityMsg) {
                availabilityMsg.textContent = state.verifyingRemote
                    ? 'Đang xác minh danh sách tệp phát sóng hiện có trên R2...'
                    : banner.message;
            }

            if (verifyRemoteBtn) {
                var canVerify = !!(state.featureEnabled && st && st.hasVideo && st.activeVideoPackageId);
                verifyRemoteBtn.style.display = canVerify ? 'inline-flex' : 'none';
                verifyRemoteBtn.disabled = state.loading || state.verifyingRemote || state.mutating;
                verifyRemoteBtn.textContent = state.verifyingRemote ? 'Đang kiểm tra...' : 'Kiểm tra lưu trữ';
            }
            if (refreshBtn) {
                refreshBtn.disabled = state.loading || state.verifyingRemote || state.mutating;
            }

            renderSourceStrip();
            renderInitialPanel();
            renderRecoveryPanel(banner);
            renderTiersAndAddForm();
            renderActiveJob();
            renderStorage();
            renderRollback();
        }

        function loadStatus(opts) {
            opts = opts || {};
            var verifyRemote = !!opts.verifyRemote;
            var isPoll = !!opts.isPoll;
            if (isPoll && (state.backgroundRefreshing || state.loading || state.mutating)) {
                return Promise.resolve(state.status);
            }

            var mySeq = ++state.requestSeq;
            if (isPoll) {
                state.backgroundRefreshing = true;
            } else {
                state.loading = true;
                if (verifyRemote) state.verifyingRemote = true;
                renderAll();
            }

            var url = apiBase + '/status?verifyRemote=' + (verifyRemote ? 'true' : 'false');
            return fetchFn(url, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (state.destroyed || mySeq < state.latestAppliedSeq) {
                        return state.status;
                    }
                    if (!resp.ok) {
                        state.consecutivePollErrors += 1;
                        if (!isPoll) {
                            var err = formatApiError(resp.status, data);
                            showAlert(err.level, err.message);
                        }
                        if (isPoll) {
                            if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                                stopPolling('Tạm dừng cập nhật do lỗi kết nối. Nhấn "Làm mới" để thử lại.');
                            } else {
                                scheduleNextPoll();
                            }
                        }
                        return null;
                    }
                    state.latestAppliedSeq = mySeq;
                    state.status = data;
                    state.consecutivePollErrors = 0;
                    if (verifyRemote) {
                        var banner = resolveAvailabilityBanner(data);
                        showAlert(banner.level === 'danger' ? 'error' : (banner.level === 'warning' ? 'warning' : 'success'), banner.title);
                    }
                    var job = data && data.activeJob;
                    if (job && isActiveJobStatus(job.status) && data.incrementalFeatureEnabled) {
                        scheduleNextPoll();
                    } else {
                        stopPolling('');
                        state.pollAttempts = 0;
                    }
                    if (typeof doc.dispatchEvent === 'function' && typeof CustomEvent === 'function') {
                        doc.dispatchEvent(new CustomEvent('screen:incremental-hls-status-updated', {
                            detail: { status: data }
                        }));
                    }
                    return data;
                });
            }).catch(function () {
                if (state.destroyed || mySeq < state.latestAppliedSeq) {
                    return null;
                }
                state.consecutivePollErrors += 1;
                if (isPoll) {
                    if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                        stopPolling('Đã dừng tự động cập nhật do lỗi mạng. Nhấn "Làm mới" để thử lại.');
                    } else {
                        scheduleNextPoll();
                    }
                } else {
                    showAlert('error', 'Lỗi kết nối khi tải trạng thái video HLS.');
                }
                return null;
            }).finally(function () {
                if (isPoll) {
                    state.backgroundRefreshing = false;
                } else if (mySeq >= state.latestAppliedSeq) {
                    state.loading = false;
                    state.verifyingRemote = false;
                }
                if (!state.destroyed) {
                    renderAll();
                }
            });
        }

        function submitInitialImmutablePublication() {
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.hasVideo || state.status.activeVideoPackageId) return;
            var selected = getSelectedInitialTiers();
            if (selected.length === 0) {
                showAlert('error', 'Chọn ít nhất 1 chất lượng video.');
                return;
            }
            var profile = (initialProfileSelect && initialProfileSelect.value)
                ? initialProfileSelect.value
                : (state.status.recommendedEncodingProfile || 'efficient-h264-v1');
            var sig = (state.status.sourceVersionId || '') + ':' + profile + ':' + selected.join(',');
            if (!state.currentInitialIdempotencyKey || state.currentInitialSignature !== sig) {
                state.currentInitialSignature = sig;
                state.currentInitialIdempotencyKey = generateIdempotencyKey('init');
            }

            state.mutating = true;
            hideAlert();
            renderAll();

            var headers = getCsrfHeaders();
            headers['Content-Type'] = 'application/json';

            return fetchFn(apiBase + '/initial', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({
                    selectedRenditions: selected,
                    encodingProfile: profile,
                    idempotencyKey: state.currentInitialIdempotencyKey
                })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        if (err.stale) {
                            state.currentInitialIdempotencyKey = null;
                            return loadStatus({ verifyRemote: false });
                        }
                        return null;
                    }
                    state.currentInitialIdempotencyKey = null;
                    state.currentInitialSignature = '';
                    var outcome = data && data.outcome;
                    if (outcome === 'REUSED_ACTIVE_JOB' || outcome === 'REPLAYED_BY_IDEMPOTENCY_KEY') {
                        showAlert('info', 'Yêu cầu đang được xử lý.');
                    } else {
                        showAlert('success', 'Đã bắt đầu xử lý (' + formatTierList(selected) + ', ' + formatProfileLabel(profile) + ').');
                    }
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu. Vui lòng thử lại.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
        }

        function focusOrRetryInitial() {
            if (initialPanel && initialPanel.style.display !== 'none') {
                if (typeof initialPanel.scrollIntoView === 'function') {
                    initialPanel.scrollIntoView({ behavior: 'smooth', block: 'center' });
                }
                if (initialSubmitBtn && typeof initialSubmitBtn.focus === 'function') {
                    initialSubmitBtn.focus();
                }
                return true;
            }
            if (recoveryPanel && recoveryPanel.style.display !== 'none') {
                if (typeof recoveryPanel.scrollIntoView === 'function') {
                    recoveryPanel.scrollIntoView({ behavior: 'smooth', block: 'center' });
                }
                if (recoverySubmitBtn && typeof recoverySubmitBtn.focus === 'function') {
                    recoverySubmitBtn.focus();
                }
                return true;
            }
            loadStatus({ verifyRemote: false }).then(function () {
                if (initialPanel && initialPanel.style.display !== 'none' && initialSubmitBtn && typeof initialSubmitBtn.focus === 'function') {
                    initialSubmitBtn.focus();
                } else if (recoveryPanel && recoveryPanel.style.display !== 'none' && recoverySubmitBtn && typeof recoverySubmitBtn.focus === 'function') {
                    recoverySubmitBtn.focus();
                }
            });
            return true;
        }

        function submitAddRenditions() {
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.activeVideoPackageId) return;
            if (state.selectedAdditions.length === 0) {
                showAlert('error', 'Chọn ít nhất 1 chất lượng cần bổ sung.');
                return;
            }
            var sig = getAddSelectionSignature(state.selectedAdditions);
            if (!state.currentAddIdempotencyKey || state.currentAddSignature !== sig) {
                state.currentAddSignature = sig;
                state.currentAddIdempotencyKey = generateIdempotencyKey('add');
            }

            state.mutating = true;
            hideAlert();
            renderAll();

            var headers = getCsrfHeaders();
            headers['Content-Type'] = 'application/json';

            return fetchFn(apiBase + '/add-renditions', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({
                    expectedActiveVideoPackageId: state.status.activeVideoPackageId,
                    expectedActiveVideoPackageVersion: state.status.activeVideoPackageVersion,
                    requestedAdditions: state.selectedAdditions.slice(),
                    idempotencyKey: state.currentAddIdempotencyKey
                })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        if (err.stale) {
                            state.currentAddIdempotencyKey = null;
                            return loadStatus({ verifyRemote: false });
                        }
                        return null;
                    }
                    state.currentAddIdempotencyKey = null;
                    state.currentAddSignature = '';
                    var outcome = data && data.outcome;
                    if (outcome === 'RECOVERY_REQUIRED') {
                        showAlert('warning', 'Không thể tái sử dụng tệp cũ: ' + sanitizeErrorText(data.detail, 'Cần tạo lại gói từ tệp nguồn.'));
                    } else if (outcome === 'ALREADY_SATISFIED') {
                        showAlert('info', 'Chất lượng bạn chọn đã có sẵn.');
                    } else if (outcome === 'REUSED_ACTIVE_JOB' || outcome === 'REPLAYED_BY_IDEMPOTENCY_KEY') {
                        showAlert('info', 'Yêu cầu bổ sung đang được xử lý.');
                    } else {
                        var enc = formatTierList(data && data.encodeOnlyTiers);
                        var reused = formatTierList(data && data.reuseTiers);
                        showAlert('success', 'Đã đưa vào hàng đợi: mã hóa mới ' + enc + ', giữ nguyên ' + reused + '.');
                    }
                    state.selectedAdditions = [];
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu bổ sung. Gói hiện tại vẫn được giữ nguyên.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
        }

        function submitExplicitRecovery(opts) {
            opts = opts || {};
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.sourceVersionId) return;
            var tiers = getSelectedRecoveryTiers();
            if (tiers.length === 0) {
                showAlert('error', 'Chọn ít nhất 1 chất lượng video.');
                return;
            }
            var profile = recoveryProfileSelect && recoveryProfileSelect.value
                ? recoveryProfileSelect.value
                : (state.status.recommendedEncodingProfile || 'efficient-h264-v1');

            var sig = (state.status.sourceVersionId || '') + ':' + profile + ':' + tiers.join(',');
            if (!state.currentRecoveryIdempotencyKey || state.currentRecoverySignature !== sig) {
                state.currentRecoverySignature = sig;
                state.currentRecoveryIdempotencyKey = generateIdempotencyKey('rec');
            }

            if (!opts.skipRebuildConfirm) {
                var confirmFn = deps.confirm
                        || (typeof globalThis !== 'undefined' && typeof globalThis.confirm === 'function' ? globalThis.confirm : null)
                        || (typeof window !== 'undefined' && typeof window.confirm === 'function' ? window.confirm.bind(window) : null);
                var bannerNow = resolveAvailabilityBanner(state.status);
                if (state.status.activeVideoPackageId
                        && bannerNow.key !== 'CONFIRMED_MISSING_OBJECTS'
                        && bannerNow.key !== 'LEGACY_PACKAGE'
                        && typeof confirmFn === 'function') {
                    if (!confirmFn('Bạn có chắc chắn muốn đóng gói lại toàn bộ gói HLS từ tệp gốc (' + formatTierList(tiers) + ')? Quá trình này sẽ mã hóa lại từ đầu. Nếu chỉ muốn thêm chất lượng còn thiếu (ví dụ 1080p/720p), hãy hủy và dùng mục "Bổ sung chất lượng".')) {
                        return;
                    }
                }
            }

            state.mutating = true;
            hideAlert();
            renderAll();

            var headers = getCsrfHeaders();
            headers['Content-Type'] = 'application/json';

            return fetchFn(apiBase + '/recover-delivery', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({
                    expectedSourceVersionId: state.status.sourceVersionId,
                    targetRenditions: tiers,
                    encodingProfile: profile,
                    idempotencyKey: state.currentRecoveryIdempotencyKey
                })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        if (err.stale) {
                            state.currentRecoveryIdempotencyKey = null;
                        }
                        return loadStatus({ verifyRemote: false });
                    }
                    state.currentRecoveryIdempotencyKey = null;
                    state.currentRecoverySignature = '';
                    state.manualRebuildOpen = false;
                    showAlert('success', 'Đã bắt đầu xử lý & tải lên R2 (' + formatTierList(tiers) + ', ' + formatProfileLabel(profile) + ').');
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu xử lý video HLS.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
        }

        function executeConfirmedRollback() {
            var candidate = state.pendingRollbackCandidate;
            if (state.mutating || !candidate || !state.status || !state.status.activeVideoPackageId) return;

            state.mutating = true;
            if (rollbackConfirmBtn) rollbackConfirmBtn.disabled = true;
            hideAlert();

            var headers = getCsrfHeaders();
            headers['Content-Type'] = 'application/json';

            return fetchFn(apiBase + '/rollback', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({
                    targetRollbackPackageId: candidate.packageId,
                    expectedCurrentActivePackageId: state.status.activeVideoPackageId
                })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    closeRollbackDialog();
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        return loadStatus({ verifyRemote: false });
                    }
                    var audioCount = (data && typeof data.restoredAudioBindingCount === 'number')
                        ? data.restoredAudioBindingCount
                        : 0;
                    showAlert('success', 'Đã khôi phục gói trước (' + formatTierList(candidate.renditions)
                        + ', liên kết lại ' + audioCount + ' luồng âm thanh).');
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                closeRollbackDialog();
                showAlert('error', 'Lỗi mạng khi khôi phục gói trước. Gói hiện tại chưa thay đổi.');
            }).finally(function () {
                state.mutating = false;
                if (rollbackConfirmBtn) rollbackConfirmBtn.disabled = false;
                renderAll();
            });
        }

        function cancelActiveJob() {
            var job = state.status && state.status.activeJob;
            if (state.mutating || !job || !job.jobId || !job.cancellable) return;

            var hasRetainedCp = !!(job.progress && job.progress.checkpointRetained === true);
            var confirmFn = deps.confirm
                    || (typeof globalThis !== 'undefined' && typeof globalThis.confirm === 'function' ? globalThis.confirm : null)
                    || (typeof window !== 'undefined' && typeof window.confirm === 'function' ? window.confirm.bind(window) : null);
            if (typeof confirmFn === 'function') {
                var confirmMsg = hasRetainedCp
                        ? 'Hủy tác vụ này sẽ DỪNG xử lý và XÓA bản mã hóa cục bộ (checkpoint) đang được lưu tạm trên máy xử lý. Gói đang phát hiện tại (nếu có) không bị ảnh hưởng. Bạn có chắc chắn muốn hủy?'
                        : 'Bạn có chắc chắn muốn hủy tác vụ xử lý HLS hiện tại? Nếu đã có bản mã hóa tạm cục bộ, dữ liệu tạm đó sẽ bị xóa. Gói đang phát hiện tại không bị ảnh hưởng.';
                if (!confirmFn(confirmMsg)) {
                    return;
                }
            }

            state.mutating = true;
            hideAlert();
            renderAll();

            var headers = getCsrfHeaders();
            headers['Content-Type'] = 'application/json';

            return fetchFn(apiBase + '/jobs/' + encodeURIComponent(job.jobId) + '/cancel', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify({ reason: 'Hủy bởi quản trị viên từ giao diện Screen Admin.' })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        return loadStatus({ verifyRemote: false });
                    }
                    if (data && data.cancelled) {
                        showAlert('info', 'Đã hủy tác vụ. Gói đang phát hiện tại vẫn được giữ nguyên.');
                    } else {
                        showAlert('info', 'Tác vụ đã kết thúc trước khi hủy.');
                    }
                    stopPolling('');
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi hủy tác vụ.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
        }

        function retryStoppedJob() {
            var st = state.status;
            if (!st) return;
            var job = st.activeJob;
            var hasRetainedCp = !!(job && job.status === 'FAILED' && job.progress && job.progress.checkpointRetained === true);
            if (hasRetainedCp && !state.mutating && state.featureEnabled && !isArchivedReadOnly) {
                var jobTiers = Array.isArray(job.requestedRenditions) && job.requestedRenditions.length > 0
                    ? job.requestedRenditions.slice()
                    : ['2160p'];
                var jobProfile = job.encodingProfile || st.recommendedEncodingProfile || 'efficient-h264-v1';
                var currentTiers = Array.isArray(st.currentAvailableTiers) ? st.currentAvailableTiers : [];
                if (job.jobIntent === 'INCREMENTAL_ADD_RENDITIONS' && st.activeVideoPackageId) {
                    var missingOnly = jobTiers.filter(function (t) { return currentTiers.indexOf(t) < 0; });
                    if (missingOnly.length > 0) {
                        state.selectedAdditions = missingOnly;
                        return submitAddRenditions();
                    }
                } else if (!st.activeVideoPackageId) {
                    if (initialProfileSelect) initialProfileSelect.value = jobProfile;
                    if (initialTier2160) initialTier2160.checked = jobTiers.indexOf('2160p') >= 0;
                    if (initialTier1080) initialTier1080.checked = jobTiers.indexOf('1080p') >= 0;
                    if (initialTier720) initialTier720.checked = jobTiers.indexOf('720p') >= 0;
                    return submitInitialImmutablePublication();
                } else if (st.sourceVersionId) {
                    if (recoveryProfileSelect) recoveryProfileSelect.value = jobProfile;
                    if (recoveryTier2160) recoveryTier2160.checked = jobTiers.indexOf('2160p') >= 0;
                    if (recoveryTier1080) recoveryTier1080.checked = jobTiers.indexOf('1080p') >= 0;
                    if (recoveryTier720) recoveryTier720.checked = jobTiers.indexOf('720p') >= 0;
                    return submitExplicitRecovery({ skipRebuildConfirm: true });
                }
            }
            if (!st.activeVideoPackageId) {
                focusOrRetryInitial();
                return;
            }
            var banner = resolveAvailabilityBanner(st);
            if (!banner.canExplicitRebuild) {
                state.manualRebuildOpen = true;
                renderAll();
            }
            if (recoveryPanel && typeof recoveryPanel.scrollIntoView === 'function') {
                recoveryPanel.scrollIntoView({ behavior: 'smooth', block: 'center' });
            }
            if (recoverySubmitBtn && !recoverySubmitBtn.disabled && typeof recoverySubmitBtn.focus === 'function') {
                recoverySubmitBtn.focus();
            }
        }

        if (verifyRemoteBtn) {
            verifyRemoteBtn.addEventListener('click', function () {
                hideAlert();
                loadStatus({ verifyRemote: true });
            });
        }
        if (refreshBtn) {
            refreshBtn.addEventListener('click', function () {
                hideAlert();
                state.pollAttempts = 0;
                state.consecutivePollErrors = 0;
                stopPolling('');
                loadStatus({ verifyRemote: false });
            });
        }
        if (openRebuildBtn) {
            openRebuildBtn.addEventListener('click', function () {
                state.manualRebuildOpen = !state.manualRebuildOpen;
                renderAll();
            });
        }
        [initialTier2160, initialTier1080, initialTier720, initialProfileSelect].forEach(function (el) {
            if (el && typeof el.addEventListener === 'function') {
                el.addEventListener('change', renderInitialPanel);
            }
        });
        [recoveryTier2160, recoveryTier1080, recoveryTier720, recoveryProfileSelect].forEach(function (el) {
            if (el && typeof el.addEventListener === 'function') {
                el.addEventListener('change', function () {
                    renderRecoveryPanel(resolveAvailabilityBanner(state.status));
                });
            }
        });
        if (initialSubmitBtn) {
            initialSubmitBtn.addEventListener('click', submitInitialImmutablePublication);
        }
        if (addSubmitBtn) {
            addSubmitBtn.addEventListener('click', submitAddRenditions);
        }
        if (recoverySubmitBtn) {
            recoverySubmitBtn.addEventListener('click', submitExplicitRecovery);
        }
        if (cancelJobBtn) {
            cancelJobBtn.addEventListener('click', cancelActiveJob);
        }
        if (retryJobBtn) {
            retryJobBtn.addEventListener('click', retryStoppedJob);
        }
        if (rollbackConfirmBtn) {
            rollbackConfirmBtn.addEventListener('click', executeConfirmedRollback);
        }
        if (rollbackCancelBtn) {
            rollbackCancelBtn.addEventListener('click', function () {
                if (!state.mutating) closeRollbackDialog();
            });
        }
        if (rollbackDialog && typeof rollbackDialog.addEventListener === 'function') {
            rollbackDialog.addEventListener('click', function (e) {
                if (!state.mutating && e && e.target === rollbackDialog) {
                    closeRollbackDialog();
                }
            });
        }

        var onKeydown = function (e) {
            if (!e || !rollbackDialog || rollbackDialog.hidden) return;
            if (e.key === 'Escape') {
                if (!state.mutating) {
                    if (typeof e.preventDefault === 'function') e.preventDefault();
                    closeRollbackDialog();
                }
                return;
            }
            if (e.key === 'Tab') {
                var focusables = [];
                if (rollbackCancelBtn && !rollbackCancelBtn.disabled) focusables.push(rollbackCancelBtn);
                if (rollbackConfirmBtn && !rollbackConfirmBtn.disabled) focusables.push(rollbackConfirmBtn);
                if (focusables.length === 0) return;
                var first = focusables[0];
                var last = focusables[focusables.length - 1];
                var activeEl = doc.activeElement;
                if (e.shiftKey) {
                    if (activeEl === first || focusables.indexOf(activeEl) < 0) {
                        if (typeof e.preventDefault === 'function') e.preventDefault();
                        if (typeof last.focus === 'function') last.focus();
                    }
                } else if (activeEl === last || focusables.indexOf(activeEl) < 0) {
                    if (typeof e.preventDefault === 'function') e.preventDefault();
                    if (typeof first.focus === 'function') first.focus();
                }
            }
        };
        var onVisibility = function () {
            var hasActive = !!(state.status && state.status.activeJob && isActiveJobStatus(state.status.activeJob.status) && state.featureEnabled);
            if (doc.hidden) {
                if (hasActive) {
                    stopPolling('Tab đang ẩn — hệ thống vẫn tiếp tục xử lý nền; giao diện sẽ tự cập nhật lại khi bạn quay lại tab này.');
                } else {
                    stopPolling('');
                }
            } else if (hasActive) {
                state.consecutivePollErrors = 0;
                loadStatus({ verifyRemote: false, isPoll: true });
            }
        };
        var onHybridSynced = function (ev) {
            if (ev && ev.detail && ev.detail.initialLoad) {
                return;
            }
            if (!state.loading && !state.mutating) {
                loadStatus({ verifyRemote: false });
            }
        };
        var destroy = function () {
            state.destroyed = true;
            stopPolling('');
            if (typeof doc.removeEventListener === 'function') {
                doc.removeEventListener('keydown', onKeydown);
                doc.removeEventListener('visibilitychange', onVisibility);
                doc.removeEventListener('screen:hybrid-status-updated', onHybridSynced);
            }
        };

        if (typeof doc.addEventListener === 'function') {
            doc.addEventListener('keydown', onKeydown);
            doc.addEventListener('visibilitychange', onVisibility);
            doc.addEventListener('screen:hybrid-status-updated', onHybridSynced);
        }
        if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
            window.addEventListener('pagehide', destroy);
        }

        renderAll();
        loadStatus({ verifyRemote: false });

        var api = {
            state: state,
            loadStatus: loadStatus,
            submitInitialImmutablePublication: submitInitialImmutablePublication,
            focusOrRetryInitial: focusOrRetryInitial,
            submitAddRenditions: submitAddRenditions,
            submitExplicitRecovery: submitExplicitRecovery,
            executeConfirmedRollback: executeConfirmedRollback,
            cancelActiveJob: cancelActiveJob,
            retryStoppedJob: retryStoppedJob,
            openRollbackDialog: openRollbackDialog,
            closeRollbackDialog: closeRollbackDialog,
            destroy: destroy
        };
        if (root) {
            root.ScreenAdminIncrementalHlsInstance = api;
        }
        return api;
    }

    var exported = {
        TIER_META: TIER_META,
        POLL_SCHEDULE_MS: POLL_SCHEDULE_MS,
        UNKNOWN_SIZE_TEXT: UNKNOWN_SIZE_TEXT,
        isActiveJobStatus: isActiveJobStatus,
        computePollDelayMs: computePollDelayMs,
        formatProfileLabel: formatProfileLabel,
        formatTierList: formatTierList,
        formatBytes: formatBytes,
        formatDurationShort: formatDurationShort,
        formatElapsed: formatElapsed,
        resolveTierRows: resolveTierRows,
        resolveAvailabilityBanner: resolveAvailabilityBanner,
        buildAddOperationSummary: buildAddOperationSummary,
        buildStorageMetrics: buildStorageMetrics,
        formatApiError: formatApiError,
        initIncrementalHlsAdmin: initIncrementalHlsAdmin
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminIncrementalHls = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', function () {
                initIncrementalHlsAdmin(document);
            });
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
