/**
 * Admin Screen UI Controller for Incremental HLS Rendition Management (MS08-VIDEO-OPTIMIZATION05):
 * - Displays authoritative per-tier availability states (never assumes remote presence from READY DB alone)
 * - Supports explicit bounded remote verification (?verifyRemote=true) without polling scans
 * - Supports zero-copy incremental addition ("Bổ sung chất lượng") with operation summary, idempotency key,
 *   and expected-active-package/version fencing
 * - Displays bounded database-recorded storage accounting (unique vs logical vs reused vs estimated)
 * - Displays honest Empty-R2 / missing-object recovery states with explicit rebuild action (never silent fallback)
 * - Exposes protected rollback ("Khôi phục gói trước") with accessible confirmation modal
 * - Manages bounded polling with backoff, single-timer guard, reload recovery, and job cancellation
 *
 * Security & Accessibility Invariants:
 * - Strict textContent / createElement rendering (zero innerHTML)
 * - Never exposes absolute host paths, credentials, bucket secrets, or raw stack traces
 * - Never communicates status by color alone (text + symbol + ARIA labels)
 */
(function (root) {
    'use strict';

    var TIER_META = [
        { id: '2160p', label: '4K — Chất lượng cao nhất', shortLabel: '4K (2160p)' },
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
        PENDING: 'Đang chờ xử lý',
        LEASED: 'Đang xử lý',
        SUCCEEDED: 'Hoàn thành',
        FAILED: 'Xử lý thất bại',
        CANCELLED: 'Đã hủy'
    };

    var JOB_INTENT_LABELS = {
        INITIAL_OR_FULL: 'Tạo gói HLS đầy đủ',
        INCREMENTAL_ADD_RENDITIONS: 'Bổ sung chất lượng HLS',
        EXPLICIT_DELIVERY_RECOVERY: 'Khôi phục gói HLS từ nguồn gốc'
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
        if (tierId === '2160p') return '4K (2160p)';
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

        return TIER_META.map(function (meta) {
            var id = meta.id;
            var inCurrent = current.indexOf(id) >= 0;
            var elig = eligByTier[id] || null;
            var avail = availByTier[id] || null;
            var unsupportedReason = unsupportedMap[id] || null;
            var inActiveJob = jobActive && jobRequested.indexOf(id) >= 0 && !inCurrent;
            var failedInJob = jobFailed && jobRequested.indexOf(id) >= 0 && !inCurrent;

            var stateKey = 'ELIGIBLE_TO_ADD';
            var symbol = '+';
            var badgeText = 'Có thể bổ sung';
            var badgeClass = 'inc-badge inc-badge-neutral';
            var note = '';
            var canSelectToAdd = false;

            if (unsupportedReason && !inCurrent) {
                stateKey = 'UNSUPPORTED_SOURCE';
                symbol = '—';
                badgeText = 'Không hỗ trợ cho nguồn này';
                badgeClass = 'inc-badge inc-badge-muted';
                note = unsupportedReason;
            } else if (inActiveJob) {
                stateKey = 'PROCESSING';
                symbol = '↻';
                badgeText = 'Đang xử lý';
                badgeClass = 'inc-badge inc-badge-info';
                note = 'Đang được mã hóa trong tác vụ hiện tại.';
            } else if (inCurrent) {
                var tierPhysical = avail ? avail.physicalState : physicalGlobal;
                if (tierPhysical === 'MISSING_IN_REMOTE_STORAGE' || tierPhysical === 'PARTIALLY_MISSING') {
                    stateKey = 'MISSING_REMOTE';
                    symbol = '✕';
                    badgeText = 'Thiếu tệp trên lưu trữ';
                    badgeClass = 'inc-badge inc-badge-danger';
                    note = avail && avail.missingObjectCount > 0
                        ? ('Phát hiện thiếu ' + avail.missingObjectCount + ' tệp phân đoạn/manifest trên lưu trữ R2.')
                        : 'Không tìm thấy tệp phát sóng trên lưu trữ R2 — không thể tái sử dụng zero-copy.';
                } else if (tierPhysical === 'VERIFIED_PRESENT' && elig && elig.reusableCandidate) {
                    stateKey = 'AVAILABLE_VERIFIED';
                    symbol = '✓';
                    badgeText = 'Sẵn sàng & đã xác minh';
                    badgeClass = 'inc-badge inc-badge-success';
                    note = 'Đủ điều kiện giữ nguyên không cần mã hóa lại khi bổ sung chất lượng khác.';
                } else if (tierPhysical === 'VERIFIED_PRESENT') {
                    stateKey = 'AVAILABLE_VERIFIED';
                    symbol = '✓';
                    badgeText = 'Hiện có trên lưu trữ';
                    badgeClass = 'inc-badge inc-badge-success';
                    note = status && status.activeStorageLayout === 'LEGACY_EXCLUSIVE_PACKAGE'
                        ? 'Gói HLS định dạng cũ; cần kiểm tra tương thích trước khi tái sử dụng.'
                        : 'Đã xác nhận có tệp trên lưu trữ.';
                } else {
                    stateKey = 'RECORDED_UNVERIFIED';
                    symbol = '◌';
                    badgeText = 'Đã ghi nhận (chưa xác minh từ xa)';
                    badgeClass = 'inc-badge inc-badge-warning';
                    note = 'Chỉ mới có bản ghi cơ sở dữ liệu; hãy nhấn "Kiểm tra tệp trên lưu trữ" để xác nhận tệp R2 còn tồn tại.';
                }
            } else if (failedInJob) {
                stateKey = 'FAILED';
                symbol = '!';
                badgeText = 'Thất bại';
                badgeClass = 'inc-badge inc-badge-danger';
                note = 'Tác vụ gần nhất thất bại. Gói đang phát hiện tại vẫn được giữ nguyên.';
                canSelectToAdd = !!(status && status.activeVideoPackageId && status.incrementalFeatureEnabled);
            } else if (!status || !status.hasVideo || !status.activeVideoPackageId) {
                stateKey = 'NOT_CREATED';
                symbol = '○';
                badgeText = 'Chưa tạo';
                badgeClass = 'inc-badge inc-badge-muted';
                note = 'Tạo gói HLS ban đầu để xuất bản mức chất lượng này.';
            } else {
                stateKey = 'ELIGIBLE_TO_ADD';
                symbol = '+';
                badgeText = 'Có thể bổ sung';
                badgeClass = 'inc-badge inc-badge-neutral';
                var estBytes = estimates[id];
                note = (typeof estBytes === 'number' && isFinite(estBytes) && estBytes > 0)
                    ? ('Ước lượng bổ sung sơ bộ: ~' + formatBytes(estBytes) + ' (tùy nội dung video).')
                    : UNKNOWN_SIZE_TEXT;
                canSelectToAdd = !!(status.incrementalFeatureEnabled && !jobActive);
            }

            return {
                id: id,
                label: meta.label,
                shortLabel: meta.shortLabel,
                stateKey: stateKey,
                symbol: symbol,
                badgeText: badgeText,
                badgeClass: badgeClass,
                recordedBytes: elig && typeof elig.recordedBytes === 'number' ? elig.recordedBytes : null,
                segmentCount: elig && typeof elig.segmentCount === 'number' ? elig.segmentCount : null,
                codec: elig && elig.actualCodecString ? elig.actualCodecString : null,
                level: elig && elig.actualH264Level ? elig.actualH264Level : null,
                note: note,
                canSelectToAdd: canSelectToAdd
            };
        });
    }

    /**
     * Classifies honest availability & Empty-R2 / recovery banner state.
     */
    function resolveAvailabilityBanner(status) {
        if (!status || !status.hasVideo) {
            return {
                key: 'NO_VIDEO',
                level: 'neutral',
                symbol: '○',
                title: 'Chưa tạo gói HLS nào',
                message: 'Tập phim chưa có video gốc. Chọn video Local-First để tạo gói HLS đầu tiên (tệp gốc giữ tại máy, không tải lên R2).',
                canExplicitRebuild: false
            };
        }
        var a = status.recoveryAssessment;
        if (!a || a.historicalMetadataState === 'NONE' || a.decision === 'NO_DELIVERY_MEDIA_YET') {
            return {
                key: 'NO_PACKAGE_YET',
                level: 'neutral',
                symbol: '○',
                title: 'Chưa có gói HLS nào được xuất bản',
                message: status.localSourceAvailable
                    ? 'Video nguồn cục bộ sẵn sàng. Bạn có thể tạo gói HLS mới với các mức chất lượng mong muốn.'
                    : 'Video nguồn cục bộ hiện không khả dụng trên máy chủ này để đóng gói mới.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE' || a.physicalAvailabilityState === 'PARTIALLY_MISSING') {
            var localNote = status.localSourceAvailable
                ? 'Tệp video gốc tại máy vẫn khả dụng — bạn có thể chọn "Đóng gói lại đầy đủ từ nguồn gốc" để khôi phục rõ ràng.'
                : 'Tệp video gốc cục bộ hiện không khả dụng trên máy chủ này; khôi phục cần thực hiện trên máy Local-First hoặc quy trình khôi phục ở giai đoạn tiếp theo (OPTIMIZATION06).';
            return {
                key: 'CONFIRMED_MISSING_OBJECTS',
                level: 'danger',
                symbol: '✕',
                title: 'Thiếu tệp phát sóng trên lưu trữ R2 (không thể phát hoặc tái sử dụng)',
                message: 'Bản ghi gói HLS trong cơ sở dữ liệu vẫn còn nhưng tệp thực tế trên R2 bị thiếu hoặc đã hết hạn. Hệ thống không tự động mã hóa lại âm thầm. ' + localNote,
                canExplicitRebuild: !!(a.eligibleForExplicitDeliveryRebuild && status.incrementalFeatureEnabled && status.localSourceAvailable && !a.sourceReplacementRequired)
            };
        }
        if (a.sourceReplacementRequired || a.decision === 'SOURCE_REPLACEMENT_REQUIRED') {
            return {
                key: 'SOURCE_REPLACEMENT_REQUIRED',
                level: 'danger',
                symbol: '!',
                title: 'Không xác minh được danh tính tệp nguồn gốc',
                message: 'Không thể đối chiếu mã băm nguồn gốc để tái sử dụng hoặc khôi phục an toàn. Cần thay thế tệp video nguồn mới.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'STORAGE_UNAVAILABLE' || a.decision === 'REMOTE_CHECK_UNAVAILABLE') {
            return {
                key: 'REMOTE_CHECK_UNAVAILABLE',
                level: 'warning',
                symbol: '!',
                title: 'Không thể kết nối kiểm tra lưu trữ R2 lúc này',
                message: 'Hệ thống chưa xác minh được tệp trên R2 nên tạm thời không xác nhận tái sử dụng zero-copy. Vui lòng thử kiểm tra lại sau.',
                canExplicitRebuild: false
            };
        }
        if (a.physicalAvailabilityState === 'VERIFIED_PRESENT' && a.safeForZeroCopyReuse) {
            return {
                key: 'VERIFIED_REUSABLE',
                level: 'success',
                symbol: '✓',
                title: 'Đã xác minh tệp trên lưu trữ — đủ điều kiện tái sử dụng zero-copy',
                message: 'Các chất lượng hiện có (' + formatTierList(status.currentAvailableTiers) + ') đã được xác minh tồn tại và khớp thông số. Bổ sung chất lượng mới sẽ không mã hóa lại hay sao chép chất lượng cũ.',
                canExplicitRebuild: false
            };
        }
        if (a.historicalMetadataState === 'READY_LEGACY_EXCLUSIVE') {
            return {
                key: 'LEGACY_PACKAGE',
                level: 'warning',
                symbol: '◌',
                title: 'Gói HLS định dạng cũ (không dùng chung rendition bất biến)',
                message: 'Gói hiện tại được tạo theo cấu trúc cũ nên không hỗ trợ bổ sung zero-copy trực tiếp. Nếu muốn chuyển sang cấu trúc tối ưu mới, hãy dùng thao tác đóng gói lại rõ ràng.',
                canExplicitRebuild: !!(a.eligibleForExplicitDeliveryRebuild && status.incrementalFeatureEnabled && status.localSourceAvailable)
            };
        }
        return {
            key: 'UNVERIFIED_METADATA_ONLY',
            level: 'warning',
            symbol: '◌',
            title: 'Có dữ liệu gói HLS trong cơ sở dữ liệu — chưa xác minh tệp thực tế trên R2',
            message: 'Trạng thái READY trong cơ sở dữ liệu không tự chứng minh tệp còn trên R2. Nhấn "Kiểm tra tệp trên lưu trữ" để xác minh trước khi bổ sung chất lượng.',
            canExplicitRebuild: false
        };
    }

    /**
     * Builds the authoritative Vietnamese operation summary for "Bổ sung chất lượng".
     */
    function buildAddOperationSummary(status, selectedAdditions) {
        var additions = Array.isArray(selectedAdditions) ? selectedAdditions : [];
        var current = (status && Array.isArray(status.currentAvailableTiers)) ? status.currentAvailableTiers : [];
        var assessment = (status && status.recoveryAssessment) ? status.recoveryAssessment : null;
        var verifiedReuse = !!(assessment && assessment.safeForZeroCopyReuse);
        var audioCount = (status && typeof status.activeAudioTrackCount === 'number') ? status.activeAudioTrackCount : 0;

        var lines = [];
        lines.push({
            label: 'Chất lượng giữ nguyên:',
            value: verifiedReuse
                ? (formatTierList(current) + ' (đã xác minh đủ điều kiện tái sử dụng không mã hóa lại)')
                : (formatTierList(current) + ' (sẽ được máy chủ kiểm tra lại điều kiện tái sử dụng trước khi xử lý)')
        });
        lines.push({
            label: 'Chất lượng mã hóa mới:',
            value: additions.length > 0 ? formatTierList(additions) : 'Chưa chọn mức chất lượng nào'
        });
        lines.push({
            label: 'Âm thanh tương thích:',
            value: audioCount > 0
                ? ('Giữ nguyên và liên kết lại ' + audioCount + ' luồng âm thanh hiện có (không mã hóa lại âm thanh khi tương thích).')
                : 'Không có luồng âm thanh hoạt động nào cần liên kết lại.'
        });
        if (!verifiedReuse) {
            var reasonText = (assessment && assessment.physicalAvailabilityState === 'MISSING_IN_REMOTE_STORAGE')
                ? 'Cảnh báo: Tệp cũ đang bị thiếu trên lưu trữ R2 — yêu cầu bổ sung sẽ bị từ chối và yêu cầu khôi phục đầy đủ rõ ràng.'
                : 'Lưu ý xác minh: Hệ thống sẽ kiểm tra lại điều kiện tái sử dụng và tệp trên lưu trữ; nếu không đủ điều kiện sẽ từ chối an toàn, không tự mã hóa lại toàn bộ.';
            lines.push({
                label: 'Xác minh / Tương thích:',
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
                emptyMessage: UNKNOWN_SIZE_TEXT,
                items: []
            };
        }
        var uniqueStored = rep.totalUniqueRecordedNonPurgedBytes || 0;
        var logicalTotal = rep.logicalPackageReferencedBytes || 0;
        var savedBytes = rep.deduplicatedSavedBytes || 0;
        var rollbackOnly = rep.rollbackOnlyUniqueRenditionBytes || 0;
        var missingBytes = rep.missingUnverifiedRenditionBytes || 0;
        var unknownStaging = !!rep.containsUnknownStagingBytes;

        if (uniqueStored <= 0 && logicalTotal <= 0 && missingBytes <= 0) {
            return {
                available: false,
                emptyMessage: UNKNOWN_SIZE_TEXT,
                items: []
            };
        }

        var items = [
            {
                label: 'Dung lượng duy nhất đã ghi nhận',
                value: formatBytes(uniqueStored),
                hint: 'Không tính trùng các chất lượng dùng chung giữa nhiều phiên bản gói.'
            },
            {
                label: 'Tổng dung lượng logic các gói',
                value: logicalTotal > 0 ? formatBytes(logicalTotal) : '—',
                hint: 'Tổng kích thước nếu không tái sử dụng rendition.'
            },
            {
                label: 'Dung lượng tiết kiệm nhờ tái sử dụng',
                value: savedBytes > 0 ? formatBytes(savedBytes) : '0 B',
                hint: 'Phần byte không cần sao chép hay tải lên lại.'
            }
        ];
        if (rollbackOnly > 0) {
            items.push({
                label: 'Giữ lại cho khôi phục gói trước',
                value: formatBytes(rollbackOnly),
                hint: 'Nằm trong tổng duy nhất (không cộng hai lần).'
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
                label: 'Tác vụ đang xử lý',
                value: UNKNOWN_SIZE_TEXT,
                hint: 'Một số rendition đang tạo chưa có kích thước cuối cùng.'
            });
        }
        return {
            available: true,
            basisNote: 'Số liệu dựa trên siêu dữ liệu ghi nhận trong cơ sở dữ liệu, không phải hóa đơn trực tiếp từ Cloudflare R2.',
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
                message: 'Tính năng quản lý chất lượng HLS bổ sung hiện đang tắt trên máy chủ.'
            };
        }
        if (httpStatus === 409) {
            if (code === 'STALE_PACKAGE_VERSION') {
                return {
                    level: 'warning',
                    stale: true,
                    message: 'Gói HLS hiện tại đã thay đổi từ một thao tác khác. Hệ thống đã tải lại trạng thái mới nhất.'
                };
            }
            if (code === 'ACTIVE_JOB_CONFLICT') {
                return {
                    level: 'warning',
                    stale: true,
                    message: 'Đang có tác vụ đóng gói HLS khác hoạt động cho tập phim này. Vui lòng chờ hoàn tất hoặc hủy tác vụ hiện tại.'
                };
            }
            if (code === 'REMOTE_OBJECTS_MISSING') {
                return {
                    level: 'error',
                    stale: true,
                    message: 'Không thể thực hiện vì tệp phát sóng trên lưu trữ R2 đang bị thiếu hoặc chưa xác minh hợp lệ.'
                };
            }
            return {
                level: 'warning',
                stale: true,
                message: sanitizeErrorText(rawMsg, 'Xung đột trạng thái gói HLS. Vui lòng kiểm tra lại trạng thái mới nhất.')
            };
        }
        if (httpStatus === 403) {
            return {
                level: 'error',
                message: 'Bạn không có quyền thực hiện thao tác quản trị HLS này hoặc phiên CSRF đã hết hạn.'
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
        var profileBadge = doc.getElementById('incHlsProfileBadge');
        var layoutBadge = doc.getElementById('incHlsLayoutBadge');
        var tiersBody = doc.getElementById('incHlsTiersBody');

        // Active job progress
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
        var jobPollingNote = doc.getElementById('incHlsPollingNote');
        var cancelJobBtn = doc.getElementById('incHlsCancelJobBtn');

        // Initial immutable publication panel (when video is attached without active package yet)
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
        var addSubmitBtn = doc.getElementById('incHlsAddSubmitBtn');

        // Storage panel
        var storageGrid = doc.getElementById('incHlsStorageGrid');
        var storageBasisNote = doc.getElementById('incHlsStorageBasisNote');
        var storageEmptyNote = doc.getElementById('incHlsStorageEmptyNote');

        // Explicit recovery panel
        var recoveryPanel = doc.getElementById('incHlsRecoveryPanel');
        var recoveryProfileSelect = doc.getElementById('incHlsRecoveryProfile');
        var recoverySubmitBtn = doc.getElementById('incHlsRecoverySubmitBtn');

        // Rollback panel & modal
        var rollbackPanel = doc.getElementById('incHlsRollbackPanel');
        var rollbackList = doc.getElementById('incHlsRollbackList');
        var rollbackDialog = doc.getElementById('incrementalRollbackDialog');
        var rollbackDialogSummary = doc.getElementById('incRollbackDialogSummary');
        var rollbackConfirmBtn = doc.getElementById('incRollbackConfirmBtn');
        var rollbackCancelBtn = doc.getElementById('incRollbackCancelBtn');

        var state = {
            status: null,
            loading: false,
            verifyingRemote: false,
            mutating: false,
            featureEnabled: ssrFeatureEnabled,
            selectedAdditions: [],
            currentAddIdempotencyKey: null,
            currentAddSignature: '',
            currentInitialIdempotencyKey: null,
            currentInitialSignature: '',
            pendingRollbackCandidate: null,
            rollbackTriggerEl: null,
            pollTimerId: null,
            pollAttempts: 0,
            consecutivePollErrors: 0,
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
                stopPolling('Tạm dừng cập nhật khi tab đang ẩn.');
                return;
            }
            if (state.pollAttempts >= MAX_POLL_ATTEMPTS) {
                stopPolling('Đã dừng tự động cập nhật. Nhấn "Làm mới" để kiểm tra lại.');
                return;
            }
            var delay = computePollDelayMs(state.pollAttempts);
            if (jobPollingNote) {
                jobPollingNote.textContent = 'Đang tự động cập nhật tiến trình sau ' + Math.round(delay / 1000) + ' giây...';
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
            if (addSubmitBtn) {
                var jobActive = !!(state.status && state.status.activeJob && isActiveJobStatus(state.status.activeJob.status));
                addSubmitBtn.disabled = state.mutating
                    || state.loading
                    || !state.featureEnabled
                    || isArchivedReadOnly
                    || jobActive
                    || state.selectedAdditions.length === 0;
            }
        }

        function renderTiersAndAddForm() {
            var rows = resolveTierRows(state.status, null);
            if (tiersBody) {
                tiersBody.replaceChildren();
                rows.forEach(function (r) {
                    var tr = doc.createElement('tr');

                    var tdName = doc.createElement('td');
                    var nameStrong = doc.createElement('strong');
                    nameStrong.textContent = r.shortLabel;
                    tdName.appendChild(nameStrong);
                    var subLbl = doc.createElement('div');
                    subLbl.className = 'hls-subtext';
                    subLbl.textContent = r.label;
                    tdName.appendChild(subLbl);
                    tr.appendChild(tdName);

                    var tdStatus = doc.createElement('td');
                    var badge = doc.createElement('span');
                    badge.className = r.badgeClass;
                    badge.setAttribute('data-tier-state', r.stateKey);
                    badge.textContent = r.symbol + ' ' + r.badgeText;
                    tdStatus.appendChild(badge);
                    if (r.note) {
                        var noteDiv = doc.createElement('div');
                        noteDiv.className = 'hls-subtext';
                        noteDiv.textContent = r.note;
                        tdStatus.appendChild(noteDiv);
                    }
                    tr.appendChild(tdStatus);

                    var tdMeta = doc.createElement('td');
                    var metaParts = [];
                    if (r.recordedBytes != null) metaParts.push(formatBytes(r.recordedBytes));
                    if (r.segmentCount != null) metaParts.push(r.segmentCount + ' đoạn');
                    if (r.level) metaParts.push('H.264 L' + r.level);
                    tdMeta.textContent = metaParts.length > 0 ? metaParts.join(' • ') : '—';
                    tr.appendChild(tdMeta);

                    tiersBody.appendChild(tr);
                });
            }

            if (addPanel && addCheckboxesWrap) {
                var addable = rows.filter(function (r) { return r.canSelectToAdd; });
                var hasActivePkg = !!(state.status && state.status.activeVideoPackageId);
                var assessment = state.status && state.status.recoveryAssessment;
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
                        lbl.className = 'inc-add-tier-option';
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
                            renderAddSummary();
                        });
                        lbl.appendChild(cb);
                        var txt = doc.createElement('span');
                        txt.textContent = r.label;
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
                return;
            }
            var active = isActiveJobStatus(job.status);
            var isTerminalRecent = job.status === 'FAILED' || job.status === 'CANCELLED' || job.status === 'SUCCEEDED';
            if (!active && !isTerminalRecent) {
                jobCard.style.display = 'none';
                return;
            }

            jobCard.style.display = 'block';
            if (jobHeaderTitle) {
                jobHeaderTitle.textContent = JOB_INTENT_LABELS[job.jobIntent] || 'Tác vụ xử lý HLS';
            }
            if (jobStatusBadge) {
                var cls = active ? 'inc-badge inc-badge-info'
                    : (job.status === 'SUCCEEDED' ? 'inc-badge inc-badge-success'
                        : (job.status === 'FAILED' ? 'inc-badge inc-badge-danger' : 'inc-badge inc-badge-muted'));
                jobStatusBadge.className = cls;
                jobStatusBadge.textContent = JOB_STATUS_LABELS[job.status] || job.status;
            }
            if (jobMetaEl) {
                var parts = [];
                if (Array.isArray(job.requestedRenditions) && job.requestedRenditions.length > 0) {
                    parts.push('Mục tiêu: ' + formatTierList(job.requestedRenditions));
                }
                if (job.encodingProfile) {
                    parts.push('Chế độ: ' + formatProfileLabel(job.encodingProfile));
                }
                parts.push('Lần thử: ' + (job.attemptCount || 0) + '/' + (job.maxAttempts || 0));
                if (job.updatedAt) {
                    parts.push('Cập nhật: ' + formatTimestamp(job.updatedAt));
                }
                jobMetaEl.textContent = parts.join(' • ');
            }

            if (HlsProgressUi && typeof HlsProgressUi.renderProgressTelemetry === 'function') {
                HlsProgressUi.renderProgressTelemetry({
                    messageEl: jobMsgEl,
                    trackEl: jobTrackEl,
                    barEl: jobBarEl,
                    metricsEl: jobMetricsEl,
                    tiersEl: jobTiersEl,
                    staleEl: jobStaleEl
                }, job.progress || { phase: job.status }, {
                    doc: doc,
                    active: active,
                    fallbackMessage: JOB_STATUS_LABELS[job.status] || 'Đang xử lý...'
                });
            } else if (jobMsgEl) {
                jobMsgEl.textContent = JOB_STATUS_LABELS[job.status] || job.status;
            }

            if (cancelJobBtn) {
                var canCancel = !!(active && job.cancellable && state.featureEnabled && !isArchivedReadOnly);
                cancelJobBtn.style.display = canCancel ? 'inline-flex' : 'none';
                cancelJobBtn.disabled = state.mutating;
            }
        }

        function renderStorage() {
            if (!storageGrid) return;
            storageGrid.replaceChildren();
            var summary = buildStorageMetrics(state.status);
            if (!summary.available) {
                storageGrid.style.display = 'none';
                if (storageEmptyNote) {
                    storageEmptyNote.style.display = 'block';
                    storageEmptyNote.textContent = summary.emptyMessage;
                }
                if (storageBasisNote) {
                    storageBasisNote.style.display = 'none';
                }
                return;
            }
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
                rollbackDialogSummary.textContent = 'Gói hiện tại (' + curTiers + ') sẽ chuyển về gói trước (' + prevTiers + ', '
                    + formatProfileLabel(candidate.encodingProfile) + '). '
                    + 'Thao tác này không mã hóa lại video, không sao chép tệp R2 và sẽ liên kết lại các luồng âm thanh tương thích một cách nguyên tử.';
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
                    + ' • ' + c.retainedRenditionRefCount + ' tham chiếu được bảo vệ'
                    + (c.readyAt ? (' • Sẵn sàng lúc ' + formatTimestamp(c.readyAt)) : '');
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

        function renderInitialPanel() {
            if (!initialPanel) return;
            var st = state.status;
            var jobActive = !!(st && st.activeJob && isActiveJobStatus(st.activeJob.status));
            var shouldShow = !!(state.featureEnabled && st && st.hasVideo && !st.activeVideoPackageId && !jobActive && !isArchivedReadOnly);
            initialPanel.style.display = shouldShow ? 'block' : 'none';
            if (!shouldShow) return;

            var selected = getSelectedInitialTiers();
            if (initialCompatNote) {
                var is4kOnly = selected.length === 1 && selected[0] === '2160p';
                if (is4kOnly) {
                    initialCompatNote.style.display = 'block';
                    initialCompatNote.textContent = (HlsProgressUi && HlsProgressUi.FOUR_K_ONLY_COMPAT_WARNING)
                        ? HlsProgressUi.FOUR_K_ONLY_COMPAT_WARNING
                        : 'Lưu ý tương thích: Gói chỉ có 4K (2160p) có thể không phát được trên một số điện thoại hoặc trình duyệt không hỗ trợ giải mã H.264 4K.';
                } else {
                    initialCompatNote.style.display = 'none';
                    initialCompatNote.textContent = '';
                }
            }
            if (initialSubmitBtn) {
                initialSubmitBtn.disabled = state.mutating || state.loading || selected.length === 0;
            }
        }

        function renderAll() {
            var st = state.status;
            state.featureEnabled = st ? !!st.incrementalFeatureEnabled : ssrFeatureEnabled;

            if (featureDisabledNote) {
                featureDisabledNote.style.display = state.featureEnabled ? 'none' : 'block';
            }

            if (profileBadge) {
                profileBadge.textContent = 'Chế độ: ' + formatProfileLabel(st && st.encodingProfile);
            }
            if (layoutBadge) {
                var layoutText = 'Chưa có gói';
                if (st && st.activeStorageLayout === 'SHARED_IMMUTABLE_RENDITIONS') {
                    layoutText = 'Cấu trúc bất biến (hỗ trợ bổ sung)';
                } else if (st && st.activeStorageLayout === 'LEGACY_EXCLUSIVE_PACKAGE') {
                    layoutText = 'Cấu trúc HLS cũ';
                }
                layoutBadge.textContent = layoutText;
            }

            var banner = resolveAvailabilityBanner(st);
            if (availabilityBanner) {
                availabilityBanner.className = 'inc-availability-banner inc-availability-' + banner.level;
            }
            if (availabilityTitle) {
                availabilityTitle.textContent = banner.symbol + ' ' + banner.title;
            }
            if (availabilityMsg) {
                availabilityMsg.textContent = banner.message;
            }

            if (verifyRemoteBtn) {
                var canVerify = !!(state.featureEnabled && st && st.hasVideo && st.activeVideoPackageId);
                verifyRemoteBtn.style.display = canVerify ? 'inline-flex' : 'none';
                verifyRemoteBtn.disabled = state.loading || state.verifyingRemote || state.mutating;
                verifyRemoteBtn.textContent = state.verifyingRemote ? 'Đang kiểm tra R2...' : 'Kiểm tra tệp trên lưu trữ';
            }
            if (refreshBtn) {
                refreshBtn.disabled = state.loading || state.verifyingRemote || state.mutating;
            }

            if (recoveryPanel) {
                var jobActive = !!(st && st.activeJob && isActiveJobStatus(st.activeJob.status));
                recoveryPanel.style.display = (banner.canExplicitRebuild && !jobActive && !isArchivedReadOnly) ? 'block' : 'none';
                if (recoverySubmitBtn) {
                    recoverySubmitBtn.disabled = state.mutating || state.loading;
                }
            }

            renderInitialPanel();
            renderTiersAndAddForm();
            renderActiveJob();
            renderStorage();
            renderRollback();
        }

        function loadStatus(opts) {
            opts = opts || {};
            var verifyRemote = !!opts.verifyRemote;
            var isPoll = !!opts.isPoll;
            if (state.loading && !verifyRemote) return Promise.resolve(state.status);

            state.loading = true;
            if (verifyRemote) state.verifyingRemote = true;
            renderAll();

            var url = apiBase + '/status?verifyRemote=' + (verifyRemote ? 'true' : 'false');
            return fetchFn(url, {
                method: 'GET',
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        state.consecutivePollErrors += 1;
                        if (!isPoll) {
                            var err = formatApiError(resp.status, data);
                            showAlert(err.level, err.message);
                        }
                        if (isPoll && state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                            stopPolling('Tạm dừng cập nhật do lỗi kết nối liên tiếp. Nhấn "Làm mới" để thử lại.');
                        }
                        return null;
                    }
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
                    return data;
                });
            }).catch(function () {
                state.consecutivePollErrors += 1;
                if (isPoll && state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                    stopPolling('Đã dừng tự động cập nhật do lỗi mạng. Nhấn "Làm mới" để kiểm tra lại.');
                } else if (!isPoll) {
                    showAlert('error', 'Lỗi kết nối mạng khi tải trạng thái chất lượng HLS.');
                }
                return null;
            }).finally(function () {
                state.loading = false;
                state.verifyingRemote = false;
                renderAll();
            });
        }

        function submitInitialImmutablePublication() {
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.hasVideo || state.status.activeVideoPackageId) return;
            var selected = getSelectedInitialTiers();
            if (selected.length === 0) {
                showAlert('error', 'Vui lòng chọn ít nhất 1 mức chất lượng để tạo gói HLS ban đầu.');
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
                        showAlert('info', 'Yêu cầu tạo gói HLS bất biến đang được xử lý (không tạo tác vụ trùng lặp).');
                    } else {
                        showAlert('success', 'Đã đưa yêu cầu tạo gói HLS bất biến vào hàng đợi (' + formatTierList(selected) + ', ' + formatProfileLabel(profile) + ').');
                    }
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu tạo gói HLS ban đầu. Vui lòng thử lại (khóa idempotency được giữ nguyên để tránh trùng lặp).');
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
            loadStatus({ verifyRemote: false }).then(function () {
                if (initialPanel && initialPanel.style.display !== 'none' && initialSubmitBtn && typeof initialSubmitBtn.focus === 'function') {
                    initialSubmitBtn.focus();
                }
            });
            return true;
        }

        function submitAddRenditions() {
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.activeVideoPackageId) return;
            if (state.selectedAdditions.length === 0) {
                showAlert('error', 'Vui lòng chọn ít nhất 1 mức chất lượng cần bổ sung.');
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
                        showAlert('warning', 'Không thể tái sử dụng tệp cũ: ' + sanitizeErrorText(data.detail, 'Cần khôi phục gói đầy đủ từ nguồn gốc.'));
                    } else if (outcome === 'ALREADY_SATISFIED') {
                        showAlert('info', 'Các mức chất lượng bạn chọn đã có sẵn trong gói hiện tại.');
                    } else if (outcome === 'REUSED_ACTIVE_JOB' || outcome === 'REPLAYED_BY_IDEMPOTENCY_KEY') {
                        showAlert('info', 'Yêu cầu bổ sung chất lượng đang được xử lý (không tạo tác vụ trùng lặp).');
                    } else {
                        var enc = formatTierList(data && data.encodeOnlyTiers);
                        var reused = formatTierList(data && data.reuseTiers);
                        showAlert('success', 'Đã đưa yêu cầu bổ sung chất lượng vào hàng đợi: mã hóa mới ' + enc + ', giữ nguyên ' + reused + '.');
                    }
                    state.selectedAdditions = [];
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu bổ sung chất lượng. Gói đang phát hiện tại vẫn được giữ nguyên.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
        }

        function submitExplicitRecovery() {
            if (state.mutating || !state.featureEnabled || !state.status || !state.status.sourceVersionId) return;
            var tiers = (state.status.currentAvailableTiers && state.status.currentAvailableTiers.length > 0)
                ? state.status.currentAvailableTiers.slice()
                : ['2160p', '1080p'];
            var profile = recoveryProfileSelect && recoveryProfileSelect.value
                ? recoveryProfileSelect.value
                : (state.status.recommendedEncodingProfile || 'efficient-h264-v1');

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
                    idempotencyKey: generateIdempotencyKey('rec')
                })
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatApiError(resp.status, data);
                        showAlert(err.level, err.message);
                        return loadStatus({ verifyRemote: false });
                    }
                    showAlert('success', 'Đã gửi yêu cầu đóng gói lại đầy đủ từ nguồn gốc (' + formatTierList(tiers) + ', ' + formatProfileLabel(profile) + ').');
                    state.pollAttempts = 0;
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu khôi phục gói HLS.');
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
                    showAlert('success', 'Đã khôi phục gói HLS trước thành công (' + formatTierList(candidate.renditions)
                        + ', liên kết lại ' + audioCount + ' luồng âm thanh, không mã hóa lại video).');
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                closeRollbackDialog();
                showAlert('error', 'Lỗi mạng khi thực hiện khôi phục gói trước. Gói hiện tại chưa thay đổi.');
            }).finally(function () {
                state.mutating = false;
                if (rollbackConfirmBtn) rollbackConfirmBtn.disabled = false;
                renderAll();
            });
        }

        function cancelActiveJob() {
            var job = state.status && state.status.activeJob;
            if (state.mutating || !job || !job.jobId || !job.cancellable) return;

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
                        showAlert('info', 'Đã hủy tác vụ xử lý HLS. Gói đang phát hiện tại vẫn được giữ nguyên.');
                    } else {
                        showAlert('info', 'Tác vụ đã kết thúc trước khi hủy.');
                    }
                    stopPolling('');
                    return loadStatus({ verifyRemote: false });
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi hủy tác vụ đóng gói HLS.');
            }).finally(function () {
                state.mutating = false;
                renderAll();
            });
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
        [initialTier2160, initialTier1080, initialTier720, initialProfileSelect].forEach(function (el) {
            if (el && typeof el.addEventListener === 'function') {
                el.addEventListener('change', renderInitialPanel);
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
            if (doc.hidden) {
                stopPolling('Tạm dừng cập nhật khi tab đang ẩn.');
            } else if (state.status && state.status.activeJob && isActiveJobStatus(state.status.activeJob.status) && state.featureEnabled) {
                state.consecutivePollErrors = 0;
                loadStatus({ verifyRemote: false, isPoll: true });
            }
        };
        var onHybridSynced = function () {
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
