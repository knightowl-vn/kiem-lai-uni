/**
 * Admin Hybrid HLS Management & Multi-Audio / WebVTT Track Controller.
 * Vanilla JS progressive enhancement for /admin/screen/titles/{titleId}/entries/{entryId}.
 *
 * Performance & Security invariants:
 * - Bounded backoff polling (4s -> 8s -> 15s -> 30s, max 30 polls), active ONLY while job is PENDING/LEASED.
 * - Stops immediately on terminal state (SUCCEEDED/FAILED/CANCELLED/NONE), pagehide, tab hidden, or repeated errors.
 * - Duplicate-click lock on every mutating action.
 * - CSRF token attached from <meta name="_csrf"> / <meta name="_csrf_header">.
 * - Zero raw private URLs, credentials, or bucket names displayed.
 * - Zero innerHTML injection of untrusted/server values (strict DOM textContent rendering).
 */
(function (root) {
    'use strict';

    var POLL_SCHEDULE_MS = [4000, 8000, 15000, 30000];
    var MAX_POLL_ATTEMPTS = 30;
    var MAX_CONSECUTIVE_POLL_ERRORS = 3;

    var JOB_STATE_META = {
        NONE: { label: 'Chưa đóng gói', badgeClass: 'hls-badge-neutral' },
        PENDING: { label: 'Đang chờ xử lý', badgeClass: 'hls-badge-info' },
        LEASED: { label: 'Đang xử lý', badgeClass: 'hls-badge-info' },
        READY: { label: 'Sẵn sàng', badgeClass: 'hls-badge-success' },
        NEEDS_REPACKAGE: { label: 'Cần đóng gói lại', badgeClass: 'hls-badge-warning' },
        FAILED: { label: 'Xử lý thất bại', badgeClass: 'hls-badge-danger' },
        CANCELLED: { label: 'Đã hủy đóng gói', badgeClass: 'hls-badge-muted' },
        DISABLED: { label: 'Tính năng chưa được bật', badgeClass: 'hls-badge-muted' }
    };

    var JOB_STATUS_LABELS = {
        NONE: 'Chưa có (NONE)',
        PENDING: 'Đang chờ xử lý (PENDING)',
        LEASED: 'Đang xử lý (LEASED)',
        SUCCEEDED: 'Hoàn tất (SUCCEEDED)',
        FAILED: 'Thất bại (FAILED)',
        CANCELLED: 'Đã hủy (CANCELLED)'
    };

    var PUB_STATUS_LABELS = {
        DRAFT: 'Bản nháp',
        PUBLISHED: 'Đã xuất bản',
        ARCHIVED: 'Đã lưu trữ'
    };

    var SUBTITLE_PUB_STATUS_LABELS = {
        DRAFT: 'Nháp (chỉ Admin xem thử)',
        PUBLISHED: 'Đã xuất bản công khai',
        ARCHIVED: 'Đã lưu trữ (đã ẩn)'
    };

    function formatSubtitlePublicationStatus(status) {
        if (!status) return '';
        return SUBTITLE_PUB_STATUS_LABELS[status] || String(status);
    }

    var LANGUAGE_LABELS = {
        vi: 'Tiếng Việt (vi)',
        zh: 'Tiếng Trung (zh)',
        en: 'Tiếng Anh (en)',
        ja: 'Tiếng Nhật (ja)',
        ko: 'Tiếng Hàn (ko)',
        und: 'Chưa xác định'
    };

    function formatLanguageLabel(code) {
        if (!code) return '—';
        var key = String(code).toLowerCase();
        return LANGUAGE_LABELS[key] || String(code);
    }

    function formatSubtitleVisibilityLabel(sub) {
        if (!sub) return '';
        if (sub.publicationStatus === 'ARCHIVED') {
            return 'Đã ẩn';
        }
        if (sub.publicationStatus === 'DRAFT') {
            return sub.accessMode === 'PRIVATE' ? 'Riêng tư (chưa xuất bản)' : 'Công khai khi xuất bản';
        }
        return sub.accessMode === 'PRIVATE' ? 'Riêng tư (cần đăng nhập)' : 'Công khai';
    }

    function formatDurationHuman(seconds) {
        if (typeof seconds !== 'number' || !isFinite(seconds) || seconds <= 0) {
            return 'Chưa thiết lập';
        }
        var total = Math.round(seconds);
        var hrs = Math.floor(total / 3600);
        var mins = Math.floor((total % 3600) / 60);
        var secs = total % 60;
        var parts = [];
        if (hrs > 0) parts.push(hrs + ' giờ');
        if (mins > 0) parts.push(mins + ' phút');
        if (secs > 0 || parts.length === 0) parts.push(secs + ' giây');
        return parts.join(' ');
    }

    function resolveSuggestedAudioTrackDefaults(trackKind, defaultOriginalLabel, defaultDubbedLabel) {
        var origLabel = defaultOriginalLabel || 'Âm thanh gốc';
        var dubLabel = defaultDubbedLabel || 'Lồng tiếng';
        if (trackKind === 'DUBBED') {
            return { languageCode: 'vi', displayLabelPlaceholder: dubLabel };
        }
        if (trackKind === 'VOICE_OVER') {
            return { languageCode: 'vi', displayLabelPlaceholder: 'Thuyết minh' };
        }
        return { languageCode: 'zh', displayLabelPlaceholder: origLabel };
    }

    var TRACK_KIND_LABELS = {
        ORIGINAL: 'Âm thanh gốc',
        VOICE_OVER: 'Thuyết minh',
        DUBBED: 'Lồng tiếng'
    };

    function computePollDelayMs(attemptIndex) {
        var idx = Math.max(0, Math.min(attemptIndex, POLL_SCHEDULE_MS.length - 1));
        return POLL_SCHEDULE_MS[idx];
    }

    function isActiveJobStatus(jobStatus) {
        return jobStatus === 'PENDING' || jobStatus === 'LEASED';
    }

    function formatJobStatusLabel(jobStatus) {
        var key = jobStatus || 'NONE';
        return JOB_STATUS_LABELS[key] || String(key);
    }

    function resolveOverallPackagingDisplay(status, featureDisabled) {
        if (featureDisabled) {
            return { key: 'DISABLED', label: JOB_STATE_META.DISABLED.label, badgeClass: JOB_STATE_META.DISABLED.badgeClass };
        }
        if (!status || !status.videoMediaAssetId) {
            return { key: 'NONE', label: JOB_STATE_META.NONE.label, badgeClass: JOB_STATE_META.NONE.badgeClass };
        }
        var jobStatus = status.latestJobStatus || 'NONE';
        if (jobStatus === 'PENDING' || jobStatus === 'LEASED') {
            return { key: jobStatus, label: JOB_STATE_META[jobStatus].label, badgeClass: JOB_STATE_META[jobStatus].badgeClass };
        }
        if (jobStatus === 'FAILED') {
            return { key: 'FAILED', label: JOB_STATE_META.FAILED.label, badgeClass: JOB_STATE_META.FAILED.badgeClass };
        }
        if (jobStatus === 'CANCELLED') {
            return { key: 'CANCELLED', label: JOB_STATE_META.CANCELLED.label, badgeClass: JOB_STATE_META.CANCELLED.badgeClass };
        }
        var audioList = Array.isArray(status.audioTracks) ? status.audioTracks : [];
        var hasUnreadyOrIncompatibleAudio = audioList.some(function (a) {
            return !a || !a.ready || !a.compatibleWithReadyVideo;
        });
        if (status.videoOnlyReady && audioList.length === 0) {
            return {
                key: 'NEEDS_REPACKAGE',
                label: 'Sẵn sàng video (chưa có âm thanh độc lập)',
                badgeClass: JOB_STATE_META.NEEDS_REPACKAGE.badgeClass
            };
        }
        if (status.videoOnlyReady && hasUnreadyOrIncompatibleAudio) {
            return {
                key: 'NEEDS_REPACKAGE',
                label: JOB_STATE_META.NEEDS_REPACKAGE.label,
                badgeClass: JOB_STATE_META.NEEDS_REPACKAGE.badgeClass
            };
        }
        if (status.videoOnlyReady && status.hybridPlaybackArtifactsReady && !hasUnreadyOrIncompatibleAudio) {
            return { key: 'READY', label: JOB_STATE_META.READY.label, badgeClass: JOB_STATE_META.READY.badgeClass };
        }
        if (jobStatus === 'SUCCEEDED') {
            return {
                key: 'NEEDS_REPACKAGE',
                label: JOB_STATE_META.NEEDS_REPACKAGE.label,
                badgeClass: JOB_STATE_META.NEEDS_REPACKAGE.badgeClass
            };
        }
        return { key: 'NONE', label: JOB_STATE_META.NONE.label, badgeClass: JOB_STATE_META.NONE.badgeClass };
    }

    function inferAuthoritativePublicReadiness(status, tracks) {
        if (!status || !status.videoMediaAssetId) {
            return { publicPlaybackReady: false, reason: 'NO_VIDEO', hasPendingOrUnreadyOptionalPrivateAudio: false };
        }
        // Prefer authoritative backend-computed publicPlaybackReady & publicReadinessReason whenever present
        if (typeof status.publicPlaybackReady === 'boolean' && status.publicReadinessReason) {
            return {
                publicPlaybackReady: status.publicPlaybackReady,
                reason: status.publicReadinessReason,
                hasPendingOrUnreadyOptionalPrivateAudio: !!status.hasPendingOrUnreadyOptionalPrivateAudio
            };
        }
        // Defensive fallback for minimal/mocked payloads lacking enriched Screen fields:
        // NEVER treat PRIVATE-only or unpublished (DRAFT) PUBLIC audio as publicly playable!
        var audioList = Array.isArray(status.audioTracks) ? status.audioTracks : [];
        var trackMetaList = Array.isArray(tracks) ? tracks : [];
        var trackByAssetId = {};
        trackMetaList.forEach(function (t) {
            if (t && t.audioMediaAssetId && t.publicationStatus !== 'ARCHIVED') {
                trackByAssetId[t.audioMediaAssetId] = t;
            }
        });

        var hasPendingPrivate = audioList.some(function (a) {
            return a && a.accessMode === 'PRIVATE' && (!a.ready || !a.compatibleWithReadyVideo);
        });

        if (!status.videoOnlyReady) {
            return {
                publicPlaybackReady: false,
                reason: 'VIDEO_NOT_READY',
                hasPendingOrUnreadyOptionalPrivateAudio: hasPendingPrivate
            };
        }

        var publicStatusTracks = audioList.filter(function (a) {
            return a && a.accessMode === 'PUBLIC' && a.expectedDestination === 'PUBLIC_HLS';
        });
        var publicMetaTracks = trackMetaList.filter(function (t) {
            return t && t.publicationStatus !== 'ARCHIVED' && t.accessMode === 'PUBLIC';
        });

        if (publicStatusTracks.length === 0 && publicMetaTracks.length === 0) {
            return {
                publicPlaybackReady: false,
                reason: 'NO_PUBLIC_AUDIO',
                hasPendingOrUnreadyOptionalPrivateAudio: hasPendingPrivate
            };
        }

        if (publicMetaTracks.length > 0) {
            var publishedPublicMeta = publicMetaTracks.filter(function (t) { return t.publicationStatus === 'PUBLISHED'; });
            if (publishedPublicMeta.length === 0) {
                return {
                    publicPlaybackReady: false,
                    reason: 'PUBLIC_AUDIO_UNPUBLISHED',
                    hasPendingOrUnreadyOptionalPrivateAudio: hasPendingPrivate
                };
            }
        }

        var hasReadyCompatiblePublishedPublic = publicStatusTracks.some(function (a) {
            if (!a.ready || !a.compatibleWithReadyVideo) return false;
            var meta = trackByAssetId[a.audioMediaAssetId];
            if (meta && meta.publicationStatus && meta.publicationStatus !== 'PUBLISHED') {
                return false;
            }
            if (a.publicationStatus && a.publicationStatus !== 'PUBLISHED') {
                return false;
            }
            return true;
        });

        if (!hasReadyCompatiblePublishedPublic) {
            var allPublicDraft = publicStatusTracks.length > 0 && publicStatusTracks.every(function (a) {
                var meta = trackByAssetId[a.audioMediaAssetId];
                var pubStatus = (meta && meta.publicationStatus) || a.publicationStatus;
                return pubStatus === 'DRAFT';
            });
            return {
                publicPlaybackReady: false,
                reason: allPublicDraft ? 'PUBLIC_AUDIO_UNPUBLISHED' : 'PUBLIC_AUDIO_NOT_READY',
                hasPendingOrUnreadyOptionalPrivateAudio: hasPendingPrivate
            };
        }

        return {
            publicPlaybackReady: true,
            reason: 'READY',
            hasPendingOrUnreadyOptionalPrivateAudio: hasPendingPrivate
        };
    }

    function resolveSimpleProcessingState(status, context) {
        var ctx = context || {};
        var hasVideo = !!(ctx.hasVideo || (status && status.videoMediaAssetId));
        var videoIsLocalFirst = !!ctx.videoIsLocalFirst;
        var featureDisabled = !!ctx.featureDisabled;
        var checking = !!ctx.checking;
        var loadedOnce = !!ctx.loadedOnce;
        var tracks = Array.isArray(ctx.audioTracks) ? ctx.audioTracks : null;

        if (checking) {
            return {
                key: 'CHECKING',
                label: 'Đang kiểm tra video',
                badgeClass: 'hls-badge-info',
                active: true,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Hệ thống đang kiểm tra định dạng, độ phân giải và âm thanh của tệp đã chọn...'
            };
        }
        if (!hasVideo) {
            return {
                key: 'NO_VIDEO',
                label: 'Chưa có video',
                badgeClass: 'hls-badge-muted',
                active: false,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Chọn video gốc để hệ thống tự động kiểm tra, tách âm thanh gốc và xử lý phát trực tuyến.'
            };
        }
        if (featureDisabled) {
            return {
                key: 'DISABLED',
                label: 'Chưa bật xử lý tự động',
                badgeClass: 'hls-badge-muted',
                active: false,
                showRetry: false,
                publicReady: !videoIsLocalFirst,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Tính năng xử lý tự động hiện chưa được bật trên máy chủ này.'
            };
        }
        if (!status && !loadedOnce) {
            return {
                key: 'LOADING',
                label: 'Đang tải trạng thái...',
                badgeClass: 'hls-badge-neutral',
                active: false,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Đang kiểm tra trạng thái xử lý video...'
            };
        }

        var jobStatus = (status && status.latestJobStatus) ? status.latestJobStatus : 'NONE';
        var pubAssessment = inferAuthoritativePublicReadiness(status, tracks);

        // Authoritative UX-02 separation: when public playback is ALREADY READY (VIDEO_ONLY +
        // compatible READY PUBLISHED PUBLIC audio in PUBLIC_HLS), a pending or failed optional
        // private dubbed-audio job NEVER downgrades public playback readiness!
        if (pubAssessment.publicPlaybackReady) {
            if (jobStatus === 'PENDING') {
                return {
                    key: 'READY',
                    label: 'Sẵn sàng phát sóng',
                    badgeClass: 'hls-badge-success',
                    active: true,
                    showRetry: false,
                    publicReady: true,
                    dubNotice: 'Đang chờ xử lý file lồng tiếng riêng tư. Bản phát công khai vẫn sẵn sàng bình thường.',
                    dubNoticeLevel: 'info',
                    subtext: 'Video và âm thanh công khai đã sẵn sàng phát trực tuyến.'
                };
            }
            if (jobStatus === 'LEASED') {
                return {
                    key: 'READY',
                    label: 'Sẵn sàng phát sóng',
                    badgeClass: 'hls-badge-success',
                    active: true,
                    showRetry: false,
                    publicReady: true,
                    dubNotice: 'Đang xử lý file lồng tiếng riêng tư. Bản phát công khai vẫn sẵn sàng bình thường.',
                    dubNoticeLevel: 'info',
                    subtext: 'Video và âm thanh công khai đã sẵn sàng phát trực tuyến.'
                };
            }
            if (jobStatus === 'FAILED') {
                return {
                    key: 'READY',
                    label: 'Sẵn sàng phát sóng',
                    badgeClass: 'hls-badge-success',
                    active: false,
                    showRetry: true,
                    publicReady: true,
                    dubNotice: 'Bản phát công khai vẫn sẵn sàng bình thường, nhưng xử lý file lồng tiếng riêng tư gặp sự cố. Nhấn "Thử xử lý lại" để xử lý lại lồng tiếng.',
                    dubNoticeLevel: 'warning',
                    subtext: 'Video và âm thanh công khai đã sẵn sàng phát trực tuyến.'
                };
            }
            if (jobStatus === 'CANCELLED' || pubAssessment.hasPendingOrUnreadyOptionalPrivateAudio) {
                return {
                    key: 'READY',
                    label: 'Sẵn sàng phát sóng',
                    badgeClass: 'hls-badge-success',
                    active: false,
                    showRetry: true,
                    publicReady: true,
                    dubNotice: 'Bản phát công khai đã sẵn sàng. Có file lồng tiếng riêng tư chưa hoàn tất xử lý — nhấn "Thử xử lý lại" để xử lý lồng tiếng.',
                    dubNoticeLevel: 'warning',
                    subtext: 'Video và âm thanh công khai đã sẵn sàng phát trực tuyến.'
                };
            }
            return {
                key: 'READY',
                label: 'Sẵn sàng phát sóng',
                badgeClass: 'hls-badge-success',
                active: false,
                showRetry: false,
                publicReady: true,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Video và âm thanh công khai đã sẵn sàng phát trực tuyến.'
            };
        }

        // Public playback is NOT yet READY for Hybrid HLS
        if (jobStatus === 'PENDING') {
            return {
                key: 'PENDING',
                label: 'Đang chờ xử lý',
                badgeClass: 'hls-badge-info',
                active: true,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Yêu cầu đã vào hàng đợi và đang chờ máy xử lý (worker) tiếp nhận.'
            };
        }
        if (jobStatus === 'LEASED') {
            return {
                key: 'PROCESSING',
                label: 'Đang xử lý video và âm thanh',
                badgeClass: 'hls-badge-info',
                active: true,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Đang mã hóa video (4K / 1080p / 720p), âm thanh và đồng bộ bản phát trực tuyến lên Cloud...'
            };
        }
        if (jobStatus === 'FAILED') {
            return {
                key: 'FAILED',
                label: 'Xử lý thất bại',
                badgeClass: 'hls-badge-danger',
                active: false,
                showRetry: true,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Quá trình xử lý gặp sự cố. Bạn có thể nhấn "Thử xử lý lại" hoặc mở Cài đặt nâng cao để xem chi tiết.'
            };
        }
        if (jobStatus === 'CANCELLED') {
            return {
                key: 'CANCELLED',
                label: 'Đã hủy xử lý',
                badgeClass: 'hls-badge-muted',
                active: false,
                showRetry: true,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Tác vụ xử lý trước đó đã bị hủy. Nhấn "Thử xử lý lại" để bắt đầu lại.'
            };
        }

        if (pubAssessment.reason === 'NO_PUBLIC_AUDIO') {
            return {
                key: 'NEEDS_PUBLIC_AUDIO',
                label: 'Cần âm thanh công khai',
                badgeClass: 'hls-badge-warning',
                active: false,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Video đã xử lý xong nhưng chưa có âm thanh gốc công khai (file lồng tiếng riêng tư đơn lẻ không đủ điều kiện phát công khai). Hãy chọn video có âm thanh gốc hoặc thêm và xuất bản âm thanh công khai (PUBLIC) trong Cài đặt nâng cao.'
            };
        }
        if (pubAssessment.reason === 'PUBLIC_AUDIO_UNPUBLISHED') {
            return {
                key: 'PUBLIC_AUDIO_UNPUBLISHED',
                label: 'Chưa xuất bản âm thanh công khai',
                badgeClass: 'hls-badge-warning',
                active: false,
                showRetry: false,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Đã có luồng âm thanh công khai (PUBLIC) nhưng đang ở trạng thái Bản nháp. Mở Cài đặt nâng cao và nhấn "Xuất bản" cho luồng âm thanh công khai để sẵn sàng phát sóng.'
            };
        }
        if (pubAssessment.reason === 'PUBLIC_AUDIO_NOT_READY') {
            return {
                key: 'NEEDS_REPACKAGE',
                label: 'Cần xử lý lại',
                badgeClass: 'hls-badge-warning',
                active: false,
                showRetry: true,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Luồng âm thanh công khai chưa có gói HLS tương thích với video hiện tại. Nhấn "Thử xử lý lại" để hoàn tất.'
            };
        }

        if (videoIsLocalFirst) {
            return {
                key: 'NOT_PROCESSED',
                label: 'Chưa xử lý',
                badgeClass: 'hls-badge-neutral',
                active: false,
                showRetry: true,
                publicReady: false,
                dubNotice: null,
                dubNoticeLevel: null,
                subtext: 'Video nguồn đã được gắn nhưng chưa xử lý phát trực tuyến. Nhấn "Thử xử lý lại" để bắt đầu.'
            };
        }
        return {
            key: 'NOT_PACKAGED',
            label: 'Chưa có gói HLS',
            badgeClass: 'hls-badge-neutral',
            active: false,
            showRetry: false,
            publicReady: false,
            dubNotice: null,
            dubNoticeLevel: null,
            subtext: 'Tập phim chưa có gói phát sóng HLS bất biến. Chọn chất lượng bên dưới để xử lý và tải lên R2.'
        };
    }

    function formatPackagingActionError(httpStatus, payload) {
        var code = payload && payload.code ? payload.code : '';
        if (code === 'PARTIAL_INGEST_FAILURE') {
            return {
                disabled: false,
                level: 'warning',
                message: (payload && payload.message)
                    ? String(payload.message)
                    : 'Thao tác đã hoàn tất một phần nhưng gặp sự cố ở bước tiếp theo. Hệ thống đã đồng bộ lại trạng thái mới nhất.'
            };
        }
        if (httpStatus === 503 && code === 'LOCAL_FIRST_DISABLED') {
            return {
                disabled: true,
                level: 'warning',
                message: 'Tính năng Local-First chưa được bật (media.hls.local-first.enabled=false).'
            };
        }
        if (httpStatus === 503 || code === 'HYBRID_PACKAGING_DISABLED') {
            return {
                disabled: true,
                level: 'warning',
                message: 'Hàng đợi xử lý HLS hiện không khả dụng trên máy chủ. Vui lòng kiểm tra cấu hình.'
            };
        }
        if (httpStatus === 409 || code === 'PACKAGING_MODE_CONFLICT') {
            return {
                disabled: false,
                level: 'warning',
                message: 'Đang có tác vụ xử lý HLS khác đang hoạt động cho phiên bản video này. Vui lòng chờ tác vụ đó kết thúc trước khi gửi yêu cầu mới.'
            };
        }
        if (httpStatus === 413 || code === 'UPLOAD_TOO_LARGE') {
            return {
                disabled: false,
                level: 'error',
                message: 'Tệp tải lên vượt quá giới hạn dung lượng cho phép.'
            };
        }
        if (payload && payload.message) {
            return {
                disabled: false,
                level: 'error',
                message: String(payload.message)
            };
        }
        return {
            disabled: false,
            level: 'error',
            message: 'Yêu cầu thất bại (HTTP ' + httpStatus + ').'
        };
    }

    function sanitizeErrorText(raw) {
        if (!raw) return '';
        var text = String(raw);
        if (text.length > 260) {
            return text.slice(0, 260) + '…';
        }
        return text;
    }

    function shortId(uuid) {
        if (!uuid) return '—';
        var str = String(uuid);
        return str.length > 12 ? str.slice(0, 8) + '…' : str;
    }

    function formatTimestamp(isoString) {
        if (!isoString) return '—';
        try {
            var d = new Date(isoString);
            if (isNaN(d.getTime())) return String(isoString);
            return d.toLocaleString('vi-VN');
        } catch (e) {
            return String(isoString);
        }
    }

    function getCsrfHeaders() {
        var tokenMeta = document.querySelector('meta[name="_csrf"]');
        var headerMeta = document.querySelector('meta[name="_csrf_header"]');
        var headers = {};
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
                return { message: txt.slice(0, 200) };
            }
        });
    }

    function resolveAudioReadinessBadge(track, pkgStatus) {
        if (track.publicationStatus === 'ARCHIVED') {
            return { label: 'Đã lưu trữ', cls: 'hls-badge-muted' };
        }
        if (!pkgStatus) {
            return { label: 'Chưa đóng gói', cls: 'hls-badge-neutral' };
        }
        if (pkgStatus.ready && pkgStatus.compatibleWithReadyVideo) {
            return { label: 'Sẵn sàng', cls: 'hls-badge-success' };
        }
        if (pkgStatus.ready && !pkgStatus.compatibleWithReadyVideo) {
            return { label: 'Cần đóng gói lại', cls: 'hls-badge-warning' };
        }
        return { label: 'Chưa sẵn sàng', cls: 'hls-badge-warning' };
    }

    function formatFileSizeBytes(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MiB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GiB';
    }

    function formatProbeSummaryLines(probe) {
        if (!probe) return [];
        var lines = [];
        lines.push('Tệp nguồn nội bộ: ' + (probe.relativePath || probe.filename || '—') + ' (' + formatFileSizeBytes(probe.sizeBytes) + ')');
        lines.push('Độ phân giải phát hiện: ' + probe.displayWidth + 'x' + probe.displayHeight
            + ' • Codec: ' + (probe.videoCodec || '—')
            + ' • Thời lượng: ' + (typeof probe.durationSeconds === 'number' ? probe.durationSeconds.toFixed(1) + 's' : '—'));
        if (probe.hasEmbeddedAudio) {
            lines.push('Âm thanh gốc nhúng sẵn: Có (' + (probe.embeddedAudioCodec || 'audio')
                + ', ' + (probe.embeddedAudioChannels || 0) + ' kênh, '
                + (probe.embeddedAudioSampleRateHz || 0) + ' Hz, ngôn ngữ: ' + (probe.embeddedAudioLanguage || 'und') + ')');
        } else {
            lines.push('Âm thanh gốc nhúng sẵn: Không có (cần gắn luồng âm thanh độc lập)');
        }
        if (probe.eligibleForThreeRenditionPolicy && Array.isArray(probe.eligibleTiers) && probe.eligibleTiers.length > 0) {
            var tierLabels = probe.eligibleTiers.map(function (t) {
                return t.displayLabel || (t.tierName + ' (' + t.width + 'x' + t.height + ')');
            });
            lines.push('Các mức chất lượng sẽ đóng gói (3-rendition policy): ' + tierLabels.join(' • '));
        } else {
            lines.push('Không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p): '
                + (probe.policyRejectionReason || 'Độ phân giải dưới 720p không được hỗ trợ.'));
        }
        return lines;
    }

    function isElementEffectivelyHidden(el) {
        var cur = el;
        while (cur) {
            if (cur.hidden === true) {
                return true;
            }
            if (cur.style && cur.style.display === 'none') {
                return true;
            }
            cur = cur.parentNode || null;
        }
        return false;
    }

    function hasActiveVideoSource(player) {
        if (!player) return false;
        if (typeof player.currentSrc === 'string' && player.currentSrc.trim().length > 0) {
            return true;
        }
        if (typeof player.src === 'string' && player.src.trim().length > 0) {
            return true;
        }
        if (typeof player.getAttribute === 'function') {
            var directSrc = player.getAttribute('src');
            if (directSrc && directSrc.trim().length > 0) {
                return true;
            }
        }
        if (typeof player.querySelectorAll === 'function') {
            var sources = player.querySelectorAll('source');
            for (var i = 0; i < sources.length; i++) {
                var s = sources[i];
                var sSrc = (s && typeof s.getAttribute === 'function' ? s.getAttribute('src') : (s && s.src)) || '';
                if (typeof sSrc === 'string' && sSrc.trim().length > 0) {
                    return true;
                }
            }
        } else if (Array.isArray(player.children)) {
            for (var j = 0; j < player.children.length; j++) {
                var child = player.children[j];
                if (child && child.tagName === 'SOURCE') {
                    var cSrc = (typeof child.getAttribute === 'function' ? child.getAttribute('src') : child.src) || '';
                    if (typeof cSrc === 'string' && cSrc.trim().length > 0) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    function findVisibleAdminVideoPlayer(doc) {
        if (!doc || typeof doc.getElementById !== 'function') {
            return null;
        }
        var player = doc.getElementById('adminAttachedVideoPlayer');
        if (player && !isElementEffectivelyHidden(player) && hasActiveVideoSource(player)) {
            return player;
        }
        return null;
    }

    function buildAdminSubtitlePreviewUrl(tracksApi, subtitleId, nowMs) {
        var base = String(tracksApi || '').replace(/\/+$/, '');
        var ts = (typeof nowMs === 'number' && isFinite(nowMs)) ? nowMs : Date.now();
        return base + '/subtitles/' + encodeURIComponent(subtitleId) + '/content?previewTs=' + ts;
    }

    function initHybridHlsAdmin() {
        var section = document.getElementById('hybridTracksSection');
        if (!section) return;

        var tracksApi = section.getAttribute('data-tracks-api');
        if (!tracksApi) return;
        var scopeTitleId = section.getAttribute('data-title-id') || '';
        var scopeEntryId = section.getAttribute('data-entry-id') || '';
        var scopeAccountId = section.getAttribute('data-account-id') || '';
        var hasVideo = section.getAttribute('data-has-video') === 'true';
        var currentVideoAssetId = section.getAttribute('data-current-video-asset-id') || '';
        var videoIsLocalFirst = section.getAttribute('data-video-is-local-first') === 'true';
        var localFirstApi = section.getAttribute('data-local-first-api') || '';
        var localFirstEnabled = section.getAttribute('data-local-first-enabled') === 'true';
        var entryStatus = section.getAttribute('data-entry-status') || '';
        var titleStatus = section.getAttribute('data-title-status') || '';
        var isArchivedReadOnly = entryStatus === 'ARCHIVED' || titleStatus === 'ARCHIVED';

        // Header Publish & Duration Elements (AUD-28)
        var entryPublishBtn = document.getElementById('entryPublishBtn');
        var entryPublishReadinessHint = document.getElementById('entryPublishReadinessHint');
        var entryDurationValue = document.getElementById('entryDurationValue');

        // Primary Simplified Workflow Elements
        var simpleProcessingBadge = document.getElementById('simpleProcessingBadge');
        var simpleProcessingSubtext = document.getElementById('simpleProcessingSubtext');
        var simpleManualRefreshBtn = document.getElementById('simpleManualRefreshBtn');
        var simpleProcessingProgressWrap = document.getElementById('simpleProcessingProgressWrap');
        var simpleProgressMessage = document.getElementById('simpleProgressMessage');
        var simpleProgressTrack = document.getElementById('simpleProgressTrack');
        var simpleProgressBar = document.getElementById('simpleProgressBar');
        var simpleProgressMetrics = document.getElementById('simpleProgressMetrics');
        var simpleProgressTiers = document.getElementById('simpleProgressTiers');
        var simpleProgressStaleNote = document.getElementById('simpleProgressStaleNote');
        var simplePollingNote = document.getElementById('simplePollingNote');
        var videoCardFormatText = document.getElementById('videoCardFormatText');
        var HlsProgressUi = (typeof window !== 'undefined' && window.ScreenAdminHlsProgress)
            || (typeof globalThis !== 'undefined' && globalThis.ScreenAdminHlsProgress)
            || null;
        var SubtitleFormatterUi = (typeof window !== 'undefined' && window.ScreenAdminSubtitleFormatter)
            || (typeof globalThis !== 'undefined' && globalThis.ScreenAdminSubtitleFormatter)
            || null;
        var hybridLocalDraftBanner = document.getElementById('hybridLocalDraftBanner');
        var hybridLocalDraftBannerText = document.getElementById('hybridLocalDraftBannerText');
        var openRecoverableLocalDraftBtn = document.getElementById('openRecoverableLocalDraftBtn');
        var subtitleFormatterInstance = null;

        function refreshLocalDraftBanner() {
            if (!hybridLocalDraftBanner || !subtitleFormatterInstance
                || typeof subtitleFormatterInstance.listDiscoverableCreateDrafts !== 'function') {
                return;
            }
            subtitleFormatterInstance.listDiscoverableCreateDrafts().then(function (drafts) {
                if (!Array.isArray(drafts) || drafts.length === 0 || isArchivedReadOnly) {
                    hybridLocalDraftBanner.style.display = 'none';
                    return;
                }
                hybridLocalDraftBanner.style.display = 'flex';
                if (hybridLocalDraftBannerText) {
                    hybridLocalDraftBannerText.textContent = drafts.length === 1
                        ? ('Phát hiện 1 bản nháp phụ đề cục bộ chưa tải lên trên thiết bị này (' + (drafts[0].displayLabel || drafts[0].language || 'WebVTT') + ').')
                        : ('Phát hiện ' + drafts.length + ' bản nháp phụ đề cục bộ chưa tải lên trên thiết bị này.');
                }
            }).catch(function () {
                if (hybridLocalDraftBanner) hybridLocalDraftBanner.style.display = 'none';
            });
        }

        if (SubtitleFormatterUi && typeof SubtitleFormatterUi.initSubtitleFormatterModal === 'function') {
            subtitleFormatterInstance = SubtitleFormatterUi.initSubtitleFormatterModal({
                doc: document,
                win: typeof window !== 'undefined' ? window : globalThis,
                tracksApi: tracksApi,
                titleId: scopeTitleId,
                entryId: scopeEntryId,
                accountId: scopeAccountId,
                getCsrfHeaders: getCsrfHeaders,
                onLocalDraftsChanged: refreshLocalDraftBanner,
                onSaved: function (_data, meta) {
                    if (meta && meta.created) {
                        if (subtitleForm && typeof subtitleForm.reset === 'function') {
                            subtitleForm.reset();
                        }
                        if (typeof syncSubtitlePrivateConstraint === 'function') {
                            syncSubtitlePrivateConstraint();
                        }
                        if (typeof setSubtitleDrawerOpen === 'function') {
                            setSubtitleDrawerOpen(false);
                        }
                    }
                    refreshLocalDraftBanner();
                    refreshAll({ tracksOnly: true });
                }
            });
            refreshLocalDraftBanner();
        }

        if (openRecoverableLocalDraftBtn) {
            openRecoverableLocalDraftBtn.addEventListener('click', function () {
                if (!subtitleFormatterInstance || typeof subtitleFormatterInstance.openForNewSubtitle !== 'function') {
                    return;
                }
                subtitleFormatterInstance.openForNewSubtitle({
                    rawVtt: '',
                    filename: '',
                    languageCode: 'vi',
                    displayLabel: '',
                    accessMode: 'PUBLIC',
                    isDefault: false,
                    displayOrder: 0
                });
            });
        }

        // R1 (FMT-31): Format local .vtt BEFORE initial server upload (zero upload until explicit Save DRAFT)
        var openFormatterForNewSubtitleBtn = document.getElementById('openFormatterForNewSubtitleBtn');
        if (openFormatterForNewSubtitleBtn) {
            openFormatterForNewSubtitleBtn.addEventListener('click', function () {
                if (!subtitleFormatterInstance || typeof subtitleFormatterInstance.openForNewSubtitle !== 'function') {
                    showAlert('error', 'Trình định dạng phụ đề WebVTT chưa sẵn sàng trên trang này.');
                    return;
                }
                var fileInput = document.getElementById('hybridSubtitleFileInput');
                var file = fileInput && fileInput.files ? fileInput.files[0] : null;
                var langInput = document.getElementById('hybridSubtitleLanguageCode');
                var labelInput = document.getElementById('hybridSubtitleDisplayLabel');
                var orderInput = document.getElementById('hybridSubtitleDisplayOrder');
                var lang = langInput ? langInput.value.trim() : 'vi';
                var label = labelInput ? labelInput.value.trim() : '';
                var accessMode = subtitleAccessSelect ? subtitleAccessSelect.value : 'PUBLIC';
                var isDefault = !!(subtitleDefaultCheckbox && subtitleDefaultCheckbox.checked && accessMode !== 'PRIVATE');
                var order = parseInt((orderInput && orderInput.value) || '0', 10) || 0;

                if (!file) {
                    subtitleFormatterInstance.openForNewSubtitle({
                        rawVtt: '',
                        filename: '',
                        languageCode: lang,
                        displayLabel: label,
                        accessMode: accessMode,
                        isDefault: isDefault,
                        displayOrder: order
                    });
                    return;
                }
                if (file.size > 2 * 1024 * 1024) {
                    showAlert('error', 'Tệp phụ đề WebVTT vượt quá giới hạn 2 MiB.');
                    return;
                }
                if (typeof FileReader === 'undefined') {
                    showAlert('error', 'Trình duyệt không hỗ trợ đọc tệp cục bộ để định dạng trước khi tải lên.');
                    return;
                }
                hideAlert();
                var reader = new FileReader();
                reader.onload = function () {
                    subtitleFormatterInstance.openForNewSubtitle({
                        rawVtt: String(reader.result || ''),
                        filename: file.name || 'subtitle.vtt',
                        languageCode: lang,
                        displayLabel: label,
                        accessMode: accessMode,
                        isDefault: isDefault,
                        displayOrder: order
                    });
                };
                reader.onerror = function () {
                    showAlert('error', 'Không thể đọc tệp phụ đề cục bộ.');
                };
                reader.readAsText(file, 'utf-8');
            });
        }

        // Inline Subtitle Presentation Edit Drawer (IMP-05)
        var subtitleEditDrawer = document.getElementById('subtitleEditPresentationDrawer');
        var subtitleEditTitle = document.getElementById('subtitleEditPresentationTitle');
        var subtitleEditForm = document.getElementById('subtitleEditPresentationForm');
        var subtitleEditIdInput = document.getElementById('subtitleEditIdInput');
        var subtitleEditLabelInput = document.getElementById('subtitleEditDisplayLabelInput');
        var subtitleEditOrderInput = document.getElementById('subtitleEditDisplayOrderInput');
        var subtitleEditDefaultCheckbox = document.getElementById('subtitleEditIsDefaultCheckbox');
        var subtitleEditSubmitBtn = document.getElementById('subtitleEditSubmitBtn');
        var subtitleEditCancelBtn = document.getElementById('subtitleEditCancelBtn');

        function closeSubtitleEditDrawer() {
            if (subtitleEditDrawer) subtitleEditDrawer.style.display = 'none';
            if (subtitleEditIdInput) subtitleEditIdInput.value = '';
        }

        function openSubtitleEditDrawer(sub) {
            if (!subtitleEditDrawer || !sub) return;
            if (subtitleEditTitle) {
                subtitleEditTitle.textContent = 'Chỉnh sửa thông tin phụ đề (' + formatLanguageLabel(sub.languageCode) + ')';
            }
            if (subtitleEditIdInput) subtitleEditIdInput.value = sub.id || '';
            if (subtitleEditLabelInput) subtitleEditLabelInput.value = sub.displayLabel || '';
            if (subtitleEditOrderInput) subtitleEditOrderInput.value = String(sub.displayOrder != null ? sub.displayOrder : 0);
            if (subtitleEditDefaultCheckbox) {
                var isPrivate = sub.accessMode === 'PRIVATE';
                subtitleEditDefaultCheckbox.checked = !!sub.isDefault && !isPrivate;
                subtitleEditDefaultCheckbox.disabled = isPrivate;
            }
            subtitleEditDrawer.style.display = 'block';
            if (subtitleEditLabelInput && typeof subtitleEditLabelInput.focus === 'function') {
                subtitleEditLabelInput.focus();
            }
        }

        if (subtitleEditCancelBtn) {
            subtitleEditCancelBtn.addEventListener('click', closeSubtitleEditDrawer);
        }
        if (subtitleEditForm) {
            subtitleEditForm.addEventListener('submit', function (e) {
                e.preventDefault();
                if (state.mutating) return;
                var subId = subtitleEditIdInput ? subtitleEditIdInput.value.trim() : '';
                var label = subtitleEditLabelInput ? subtitleEditLabelInput.value.trim() : '';
                var order = parseInt((subtitleEditOrderInput && subtitleEditOrderInput.value) || '0', 10) || 0;
                var isDefault = !!(subtitleEditDefaultCheckbox && !subtitleEditDefaultCheckbox.disabled && subtitleEditDefaultCheckbox.checked);
                if (!subId || !label) {
                    showAlert('error', 'Vui lòng nhập tên hiển thị phụ đề hợp lệ.');
                    return;
                }
                state.mutating = true;
                if (subtitleEditSubmitBtn) subtitleEditSubmitBtn.disabled = true;
                hideAlert();
                var headers = getCsrfHeaders();
                headers['Accept'] = 'application/json';
                headers['Content-Type'] = 'application/json';
                fetch(tracksApi + '/subtitles/' + encodeURIComponent(subId) + '/presentation', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: headers,
                    body: JSON.stringify({
                        displayLabel: label,
                        isDefault: isDefault,
                        displayOrder: order
                    })
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        if (!resp.ok) {
                            var err = formatPackagingActionError(resp.status, data);
                            showAlert(err.level, err.message);
                            return;
                        }
                        closeSubtitleEditDrawer();
                        showAlert('success', 'Đã cập nhật thông tin hiển thị phụ đề.');
                        return refreshAll({ tracksOnly: true });
                    });
                }).catch(function () {
                    showAlert('error', 'Lỗi mạng khi cập nhật thông tin phụ đề.');
                }).finally(function () {
                    state.mutating = false;
                    if (subtitleEditSubmitBtn) subtitleEditSubmitBtn.disabled = false;
                    renderSubtitles();
                });
            });
        }
        var simpleProbeCache = {};
        var simpleProbeSeq = 0;
        var incrementalRenditionsEnabled = section.getAttribute('data-incremental-renditions-enabled') === 'true';
        var simpleInitialIdempotencyKey = null;
        var simpleInitialSignature = '';
        var simpleEncodingProfileSelect = document.getElementById('simpleEncodingProfileSelect');
        var simpleRenditionController = null;
        if (HlsProgressUi && typeof HlsProgressUi.bindRenditionSelector === 'function' && document.getElementById('simpleTier1080p')) {
            simpleRenditionController = HlsProgressUi.bindRenditionSelector({
                checkboxes: {
                    '2160p': document.getElementById('simpleTier2160p'),
                    '1080p': document.getElementById('simpleTier1080p'),
                    '720p': document.getElementById('simpleTier720p')
                },
                reasonEls: {
                    '2160p': document.getElementById('simpleTier2160pReason'),
                    '1080p': document.getElementById('simpleTier1080pReason'),
                    '720p': document.getElementById('simpleTier720pReason')
                },
                sourceSummaryEl: document.getElementById('simpleRenditionSourceSummary'),
                resetBtn: document.getElementById('simpleRenditionResetBtn'),
                estimateEl: document.getElementById('simpleRenditionEstimate'),
                compatNoticeEl: document.getElementById('simpleRenditionCompatNote'),
                profileSelectEl: simpleEncodingProfileSelect,
                warningEl: document.getElementById('simpleRenditionWarning'),
                errorEl: document.getElementById('simpleRenditionError')
            }, {
                recommend4kPlus1080p: true,
                onSelectionChange: function (selected) {
                    if (typeof state !== 'undefined' && state && simpleSaveAndProcessBtn && !state.mutating) {
                        simpleSaveAndProcessBtn.disabled = selected.length === 0 || isArchivedReadOnly;
                    }
                }
            });
        }
        var simpleDubStatusBanner = document.getElementById('simpleDubStatusBanner');
        var simpleMediaAlert = document.getElementById('simpleMediaAlert');
        var simpleErrorBanner = document.getElementById('simpleErrorBanner');
        var simpleEmptyVideoState = document.getElementById('simpleEmptyVideoState');
        var simpleAttachedVideoBox = document.getElementById('simpleAttachedVideoBox');
        var simpleLocalFirstSummaryBox = document.getElementById('simpleLocalFirstSummaryBox');
        var simpleAudioTracksBox = document.getElementById('simpleAudioTracksBox');
        var simpleAudioSummaryList = document.getElementById('simpleAudioSummaryList');
        var simpleAudioCountBadge = document.getElementById('simpleAudioCountBadge');
        var simpleAudioEmptyState = document.getElementById('simpleAudioEmptyState');
        var simpleSubtitleCountBadge = document.getElementById('simpleSubtitleCountBadge');
        var tracksTabCountBadge = document.getElementById('tracksTabCountBadge');
        var tracksTabAlert = document.getElementById('tracksTabAlert');

        var openSubtitleUploadBtn = document.getElementById('openSubtitleUploadBtn');
        var subtitleUploadDrawer = document.getElementById('subtitleUploadDrawer');
        var cancelSubtitleUploadBtn = document.getElementById('cancelSubtitleUploadBtn');
        var openManualAudioBtn = document.getElementById('openManualAudioBtn');
        var audioAdvancedOptionsGroup = document.getElementById('audioAdvancedOptionsGroup');
        var audioTableWrap = document.getElementById('hybridAudioTableWrap');
        var subtitleTableWrap = document.getElementById('hybridSubtitlesTableWrap');
        var videoCardDurationText = document.getElementById('videoCardDurationText');
        var headerDurationSummary = document.getElementById('headerDurationSummary');
        var audioForm = document.getElementById('hybridAudioAttachForm');
        var audioTrackKindSelect = document.getElementById('hybridAudioTrackKind');
        var audioLanguageInput = document.getElementById('hybridAudioLanguageCode');
        var audioDisplayLabelInput = document.getElementById('hybridAudioDisplayLabel');
        var defaultOriginalAudioName = section.getAttribute('data-default-original-audio-name')
            || (audioForm && audioForm.getAttribute('data-default-original-label'))
            || 'Âm thanh gốc';
        var defaultDubbedAudioName = section.getAttribute('data-default-dubbed-audio-name')
            || (audioForm && audioForm.getAttribute('data-default-dubbed-label'))
            || 'Lồng tiếng';

        var openSimpleVideoPickerBtn = document.getElementById('openSimpleVideoPickerBtn');
        var openSimpleDubPickerBtn = document.getElementById('openSimpleDubPickerBtn');
        var simpleRetryPackagingBtn = document.getElementById('simpleRetryPackagingBtn');

        var simpleVideoWorkflowPanel = document.getElementById('simpleVideoWorkflowPanel');
        var simpleVideoIngestForm = document.getElementById('simpleVideoIngestForm');
        var simpleRefreshSourcesBtn = document.getElementById('simpleRefreshSourcesBtn');
        var simpleSourcesStatusText = document.getElementById('simpleSourcesStatusText');
        var simpleVideoSelect = document.getElementById('simpleVideoSelect');
        var simpleSelectedVideoMeta = document.getElementById('simpleSelectedVideoMeta');
        var simpleOptionalDubSelect = document.getElementById('simpleOptionalDubSelect');
        var simpleSaveAndProcessBtn = document.getElementById('simpleSaveAndProcessBtn');
        var cancelSimpleVideoBtn = document.getElementById('cancelSimpleVideoBtn');

        var simpleDubbedAudioPanel = document.getElementById('simpleDubbedAudioPanel');
        var simpleDubbedAudioForm = document.getElementById('simpleDubbedAudioForm');
        var simpleRefreshDubSourcesBtn = document.getElementById('simpleRefreshDubSourcesBtn');
        var simpleDubSourcesStatusText = document.getElementById('simpleDubSourcesStatusText');
        var simpleDubAudioSelect = document.getElementById('simpleDubAudioSelect');
        var simpleSelectedDubMeta = document.getElementById('simpleSelectedDubMeta');
        var simpleSaveDubBtn = document.getElementById('simpleSaveDubBtn');
        var cancelSimpleDubBtn = document.getElementById('cancelSimpleDubBtn');

        var hasIncrementalCoordinator = !!document.getElementById('incrementalHlsSection');
        var activeVideoEyebrow = document.getElementById('activeVideoEyebrow');
        var isPrimaryVisible = !!simpleProcessingBadge;

        // Advanced / Technical Elements
        var alertBox = document.getElementById('hybridTracksAlert');
        var refreshBtn = document.getElementById('refreshHybridHlsBtn');
        var requestBtn = document.getElementById('requestHybridPackagingBtn');
        var overallBadge = document.getElementById('hybridOverallBadge');
        var videoStatusText = document.getElementById('hybridVideoStatusText');
        var jobMetaText = document.getElementById('hybridJobMetaText');
        var lastErrorBox = document.getElementById('hybridLastErrorBox');
        var pollingHint = document.getElementById('hybridPollingHint');

        var refreshLocalSourcesBtn = document.getElementById('refreshLocalSourcesBtn');
        var localFirstVideoForm = document.getElementById('localFirstVideoForm');
        var localFirstVideoSelect = document.getElementById('localFirstVideoSelect');
        var localFirstVideoPathInput = document.getElementById('localFirstVideoPathInput');
        var localFirstOrigAudioLang = document.getElementById('localFirstOrigAudioLang');
        var localFirstOrigAudioLabel = document.getElementById('localFirstOrigAudioLabel');
        var localFirstExtractAudioCheckbox = document.getElementById('localFirstExtractAudioCheckbox');
        var localFirstAutoEnqueueCheckbox = document.getElementById('localFirstAutoEnqueueCheckbox');
        var localFirstProbeBox = document.getElementById('localFirstProbeBox');
        var probeLocalVideoBtn = document.getElementById('probeLocalVideoBtn');
        var ingestLocalVideoBtn = document.getElementById('ingestLocalVideoBtn');

        var audioModeUploadRadio = document.getElementById('audioAttachModeUpload');
        var audioModeAssetRadio = document.getElementById('audioAttachModeAsset');
        var audioModeLocalFirstRadio = document.getElementById('audioAttachModeLocalFirst');
        var audioFileGroup = document.getElementById('audioUploadFileGroup');
        var audioAssetGroup = document.getElementById('audioAssetIdGroup');
        var audioLocalFirstGroup = document.getElementById('audioLocalFirstGroup');
        var hybridAudioLocalSelect = document.getElementById('hybridAudioLocalSelect');
        var hybridAudioLocalPathInput = document.getElementById('hybridAudioLocalPathInput');
        var audioSubmitBtn = document.getElementById('hybridAudioSubmitBtn');
        var audioAccessSelect = document.getElementById('hybridAudioAccessMode');
        var audioDefaultCheckbox = document.getElementById('hybridAudioIsDefault');
        var audioDefaultHint = document.getElementById('hybridAudioDefaultHint');

        var audioTableBody = document.getElementById('hybridAudioTracksBody');
        var audioEmptyState = document.getElementById('hybridAudioEmptyState');
        var subtitleTableBody = document.getElementById('hybridSubtitlesBody');
        var subtitleEmptyState = document.getElementById('hybridSubtitlesEmptyState');
        var subtitleForm = document.getElementById('hybridSubtitleUploadForm');
        var subtitleSubmitBtn = document.getElementById('hybridSubtitleSubmitBtn');
        var subtitleAccessSelect = document.getElementById('hybridSubtitleAccessMode');
        var subtitleDefaultCheckbox = document.getElementById('hybridSubtitleIsDefault');

        var state = {
            loadedOnce: false,
            statusLoadedOnce: false,
            loading: false,
            inFlightIsPoll: false,
            discardInFlightPoll: false,
            refreshSeq: 0,
            pendingRefreshOptions: null,
            pendingRefreshResolvers: [],
            loadingSources: false,
            sourcesLoadedOnce: false,
            localSources: [],
            checking: false,
            mutating: false,
            featureDisabled: false,
            showManualRefreshBtn: false,
            lastStatus: null,
            lastTracks: { audioTracks: [], subtitles: [] },
            pollTimerId: null,
            pollAttempts: 0,
            consecutivePollErrors: 0,
            subtitlePreviewSeq: 0,
            activePreviewTrackEl: null,
            activePreviewLoadHandler: null,
            activePreviewErrorHandler: null
        };

        function showAlert(level, message) {
            if (alertBox) {
                alertBox.style.display = 'block';
                alertBox.className = 'hls-alert hls-alert-' + level;
                alertBox.textContent = message;
            }
            if (simpleMediaAlert) {
                simpleMediaAlert.style.display = 'block';
                simpleMediaAlert.className = 'hls-alert hls-alert-' + level;
                simpleMediaAlert.textContent = message;
            }
            if (tracksTabAlert) {
                tracksTabAlert.style.display = 'block';
                tracksTabAlert.className = 'hls-alert hls-alert-' + level;
                tracksTabAlert.textContent = message;
            }
        }

        function hideAlert() {
            if (alertBox) {
                alertBox.style.display = 'none';
                alertBox.textContent = '';
            }
            if (simpleMediaAlert) {
                simpleMediaAlert.style.display = 'none';
                simpleMediaAlert.textContent = '';
            }
            if (tracksTabAlert) {
                tracksTabAlert.style.display = 'none';
                tracksTabAlert.textContent = '';
            }
        }

        function setManualRefreshVisibility(visible) {
            state.showManualRefreshBtn = !!visible;
            if (simpleManualRefreshBtn) {
                simpleManualRefreshBtn.style.display = state.showManualRefreshBtn ? 'inline-block' : 'none';
                simpleManualRefreshBtn.disabled = state.loading || state.mutating;
            }
        }

        function stopPolling(reasonText, offerManualRefresh) {
            if (state.pollTimerId !== null) {
                clearTimeout(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (pollingHint) {
                pollingHint.textContent = reasonText || '';
                pollingHint.style.display = reasonText ? 'inline' : 'none';
            }
            if (simplePollingNote) {
                simplePollingNote.textContent = reasonText || '';
            }
            setManualRefreshVisibility(!!offerManualRefresh);
        }

        function scheduleNextPoll() {
            if (state.pollTimerId !== null) return;
            if (document.hidden) {
                stopPolling('Tab đang ẩn — hệ thống vẫn tiếp tục xử lý nền; giao diện sẽ tự cập nhật lại khi bạn quay lại tab này.', false);
                return;
            }
            if (state.pollAttempts >= MAX_POLL_ATTEMPTS) {
                stopPolling('Đã dừng tự động làm mới sau ' + MAX_POLL_ATTEMPTS + ' lần kiểm tra. Nhấn "Kiểm tra lại trạng thái" để cập nhật.', true);
                return;
            }
            setManualRefreshVisibility(false);
            var delayMs = computePollDelayMs(state.pollAttempts);
            var hintMsg = 'Đang tự động cập nhật tiến trình sau ' + Math.round(delayMs / 1000) + ' giây...';
            if (pollingHint) {
                pollingHint.textContent = hintMsg;
                pollingHint.style.display = 'inline';
            }
            if (simplePollingNote) {
                simplePollingNote.textContent = hintMsg;
            }
            state.pollTimerId = setTimeout(function () {
                state.pollTimerId = null;
                state.pollAttempts += 1;
                refreshAll({ isPoll: true, statusOnly: true });
            }, delayMs);
        }

        function setBadge(el, label, cls) {
            if (!el) return;
            el.textContent = label;
            el.className = 'hls-badge ' + cls;
        }

        function renderStatusSummary() {
            var status = state.lastStatus;
            var display = resolveOverallPackagingDisplay(status, state.featureDisabled);
            setBadge(overallBadge, display.label, display.badgeClass);

            if (videoStatusText) {
                if (!hasVideo && (!status || !status.videoMediaAssetId)) {
                    videoStatusText.textContent = 'Chưa có video gắn cho tập phim này. Hãy tải video MP4 lên trước khi đóng gói Hybrid HLS.';
                } else if (!status) {
                    videoStatusText.textContent = 'Đang chờ tải trạng thái đóng gói...';
                } else {
                    var vReady = status.videoOnlyReady ? 'Sẵn sàng (VIDEO_ONLY)' : 'Chưa sẵn sàng';
                    var vVer = status.currentVideoVersionNumber != null ? 'v' + status.currentVideoVersionNumber : '—';
                    var audioTotal = Array.isArray(status.audioTracks) ? status.audioTracks.length : 0;
                    var audioReady = Array.isArray(status.audioTracks)
                        ? status.audioTracks.filter(function (a) { return a.ready && a.compatibleWithReadyVideo; }).length
                        : 0;
                    videoStatusText.textContent = 'Video: ' + vReady + ' (' + vVer + ') • Âm thanh sẵn sàng: ' + audioReady + '/' + audioTotal;
                }
            }

            if (jobMetaText) {
                if (status && status.latestJobId) {
                    var parts = [
                        'Job: ' + shortId(status.latestJobId),
                        'Trạng thái job: ' + formatJobStatusLabel(status.latestJobStatus),
                        'Lần thử: ' + (status.latestJobAttemptCount || 0) + '/' + (status.latestJobMaxAttempts || 0)
                    ];
                    if (status.latestJobUpdatedAt) {
                        parts.push('Cập nhật: ' + formatTimestamp(status.latestJobUpdatedAt));
                    }
                    jobMetaText.textContent = parts.join(' • ');
                } else {
                    jobMetaText.textContent = 'Chưa có tác vụ đóng gói Hybrid HLS nào được ghi nhận.';
                }
            }

            if (lastErrorBox) {
                if (status && status.latestJobStatus === 'FAILED' && status.latestJobLastError) {
                    lastErrorBox.style.display = 'block';
                    lastErrorBox.textContent = 'Lỗi gần nhất: ' + sanitizeErrorText(status.latestJobLastError);
                } else if (status && status.latestJobStatus === 'CANCELLED' && status.latestJobLastError) {
                    lastErrorBox.style.display = 'block';
                    lastErrorBox.textContent = 'Lý do hủy: ' + sanitizeErrorText(status.latestJobLastError);
                } else if (status && status.latestJobStatus === 'PENDING' && (status.latestJobAttemptCount || 0) > 0 && status.latestJobLastError) {
                    lastErrorBox.style.display = 'block';
                    lastErrorBox.textContent = 'Đang chờ thử lại sau lỗi: ' + sanitizeErrorText(status.latestJobLastError);
                } else {
                    lastErrorBox.style.display = 'none';
                    lastErrorBox.textContent = '';
                }
            }

            if (requestBtn) {
                if (hasIncrementalCoordinator) {
                    requestBtn.style.display = 'none';
                    requestBtn.disabled = true;
                } else {
                    var active = !!(status && isActiveJobStatus(status.latestJobStatus));
                    var missingVideo = !hasVideo && (!status || !status.videoMediaAssetId);
                    requestBtn.disabled = state.mutating || state.featureDisabled || active || missingVideo || isArchivedReadOnly;
                    if (display.key === 'NEEDS_REPACKAGE' || display.key === 'FAILED' || display.key === 'CANCELLED') {
                        requestBtn.textContent = 'Đóng gói lại Hybrid HLS';
                    } else if (active) {
                        requestBtn.textContent = status.latestJobStatus === 'PENDING' ? 'Đang chờ đóng gói...' : 'Đang đóng gói...';
                    } else {
                        requestBtn.textContent = 'Đóng gói Hybrid HLS';
                    }
                }
            }

            // Synchronize Primary Simplified Media Status & Indeterminate Progress
            var simpleState = resolveSimpleProcessingState(status, {
                hasVideo: hasVideo,
                videoIsLocalFirst: videoIsLocalFirst,
                featureDisabled: state.featureDisabled,
                checking: state.checking,
                loadedOnce: state.statusLoadedOnce || state.loadedOnce,
                audioTracks: Array.isArray(state.lastTracks.audioTracks) ? state.lastTracks.audioTracks : []
            });
            setBadge(simpleProcessingBadge, simpleState.label, simpleState.badgeClass);
            if (simpleProcessingSubtext) {
                simpleProcessingSubtext.textContent = simpleState.subtext;
            }
            var failedWithRetainedCheckpoint = !simpleState.active
                && status
                && status.latestJobStatus === 'FAILED'
                && status.latestJobProgress
                && status.latestJobProgress.checkpointRetained === true;
            if (simpleProcessingProgressWrap) {
                simpleProcessingProgressWrap.style.display = (simpleState.active || failedWithRetainedCheckpoint) ? 'block' : 'none';
            }
            if (simpleState.active || failedWithRetainedCheckpoint) {
                var fallbackMsg = failedWithRetainedCheckpoint
                    ? 'Tải lên thất bại — bản mã hóa đã xác minh được giữ tạm để thử lại (không cần mã hóa lại).'
                    : (simpleState.dubNotice
                        ? simpleState.dubNotice
                        : (simpleState.label + '...'));
                var progressPayload = failedWithRetainedCheckpoint
                    ? {
                        phase: 'FAILED',
                        overallPercent: null,
                        encodePercent: null,
                        detailStage: status.latestJobProgress.detailStage || 'UPLOAD_FAILED_CHECKPOINT_RETAINED',
                        checkpointRetained: true,
                        failedPhase: status.latestJobProgress.failedPhase || null
                    }
                    : (status ? status.latestJobProgress : null);
                if (HlsProgressUi && typeof HlsProgressUi.renderProgressTelemetry === 'function') {
                    HlsProgressUi.renderProgressTelemetry({
                        messageEl: simpleProgressMessage,
                        trackEl: simpleProgressTrack,
                        barEl: simpleProgressBar,
                        metricsEl: simpleProgressMetrics,
                        tiersEl: simpleProgressTiers,
                        staleEl: simpleProgressStaleNote
                    }, progressPayload, {
                        active: simpleState.active,
                        fallbackMessage: fallbackMsg,
                        heartbeatAt: status ? status.latestJobHeartbeatAt : null
                    });
                } else if (simpleProgressMessage) {
                    simpleProgressMessage.textContent = fallbackMsg;
                }
            }
            var hasPlayableHls = !!(status && status.videoOnlyReady === true
                && Array.isArray(status.readyVideoRenditions)
                && status.readyVideoRenditions.length > 0);
            if (activeVideoEyebrow && status) {
                activeVideoEyebrow.style.display = hasPlayableHls ? '' : 'none';
            }
            if (videoCardFormatText && videoIsLocalFirst && status) {
                if (hasPlayableHls && HlsProgressUi && typeof HlsProgressUi.formatRenditionBadgeList === 'function') {
                    videoCardFormatText.textContent = 'HLS (' + HlsProgressUi.formatRenditionBadgeList(status.readyVideoRenditions) + ')';
                } else if (status.latestJobStatus && isActiveJobStatus(status.latestJobStatus)) {
                    videoCardFormatText.textContent = 'Chưa sẵn sàng (đang đóng gói)';
                } else {
                    videoCardFormatText.textContent = 'Chưa có bản phát sóng';
                }
            }
            if (simpleDubStatusBanner) {
                if (simpleState.dubNotice && !simpleState.active) {
                    simpleDubStatusBanner.style.display = 'block';
                    simpleDubStatusBanner.className = 'hls-alert hls-alert-' + (simpleState.dubNoticeLevel || 'warning');
                    simpleDubStatusBanner.textContent = simpleState.dubNotice;
                } else {
                    simpleDubStatusBanner.style.display = 'none';
                    simpleDubStatusBanner.textContent = '';
                }
            }
            if (simpleErrorBanner) {
                if (status && status.latestJobStatus === 'FAILED' && status.latestJobLastError) {
                    simpleErrorBanner.style.display = 'block';
                    simpleErrorBanner.textContent = 'Chi tiết lỗi xử lý: ' + sanitizeErrorText(status.latestJobLastError);
                } else if (status && status.latestJobStatus === 'PENDING' && (status.latestJobAttemptCount || 0) > 0 && status.latestJobLastError) {
                    simpleErrorBanner.style.display = 'block';
                    simpleErrorBanner.textContent = 'Hệ thống đang tự động thử lại sau sự cố tạm thời: ' + sanitizeErrorText(status.latestJobLastError);
                } else {
                    simpleErrorBanner.style.display = 'none';
                    simpleErrorBanner.textContent = '';
                }
            }
            if (simpleRetryPackagingBtn) {
                var canShowRetry = !!(simpleState.showRetry && !state.featureDisabled && !isArchivedReadOnly && (hasVideo || (status && status.videoMediaAssetId)));
                simpleRetryPackagingBtn.style.display = canShowRetry ? 'inline-block' : 'none';
                simpleRetryPackagingBtn.disabled = state.mutating || simpleState.active || isArchivedReadOnly;
            }
            if (simpleManualRefreshBtn) {
                simpleManualRefreshBtn.style.display = state.showManualRefreshBtn ? 'inline-block' : 'none';
                simpleManualRefreshBtn.disabled = state.loading || state.mutating;
            }
            if (openSimpleVideoPickerBtn) {
                openSimpleVideoPickerBtn.disabled = state.mutating || state.checking || isArchivedReadOnly;
                openSimpleVideoPickerBtn.textContent = hasVideo ? 'Thay video' : 'Chọn video';
            }
            if (openSimpleDubPickerBtn) {
                openSimpleDubPickerBtn.disabled = state.mutating || state.checking || isArchivedReadOnly;
            }
            syncEntryPublishReadiness(simpleState);
        }

        function syncEntryPublishReadiness(simpleState) {
            if (!entryPublishBtn) return;
            var requiresLocalFirstReady = videoIsLocalFirst || entryPublishBtn.getAttribute('data-requires-public-hls-ready') === 'true';
            if (!requiresLocalFirstReady || entryStatus !== 'DRAFT') {
                if (entryPublishReadinessHint) {
                    entryPublishReadinessHint.style.display = 'none';
                    entryPublishReadinessHint.textContent = '';
                }
                return;
            }
            if (state.statusLoadedOnce && !simpleState.publicReady) {
                entryPublishBtn.disabled = true;
                entryPublishBtn.setAttribute('aria-disabled', 'true');
                if (entryPublishReadinessHint) {
                    entryPublishReadinessHint.style.display = 'block';
                    entryPublishReadinessHint.textContent = 'Chưa thể xuất bản tập phim Local-First: ' + simpleState.subtext;
                }
            } else if (simpleState.publicReady) {
                entryPublishBtn.disabled = false;
                if (typeof entryPublishBtn.removeAttribute === 'function') {
                    entryPublishBtn.removeAttribute('aria-disabled');
                }
                if (entryPublishReadinessHint) {
                    entryPublishReadinessHint.style.display = 'none';
                    entryPublishReadinessHint.textContent = '';
                }
            }
        }

        function updateTracksTabCounter() {
            var activeAudio = Array.isArray(state.lastTracks.audioTracks)
                ? state.lastTracks.audioTracks.filter(function (t) { return t && t.publicationStatus !== 'ARCHIVED'; }).length
                : 0;
            var activeSubs = Array.isArray(state.lastTracks.subtitles)
                ? state.lastTracks.subtitles.filter(function (s) { return s && s.publicationStatus !== 'ARCHIVED'; }).length
                : 0;
            if (simpleAudioCountBadge) {
                simpleAudioCountBadge.textContent = String(activeAudio);
            }
            if (tracksTabCountBadge) {
                var total = activeAudio + activeSubs;
                tracksTabCountBadge.textContent = String(total);
                tracksTabCountBadge.style.display = total > 0 ? 'inline-flex' : 'none';
            }
        }

        function renderSimpleAudioSummary() {
            updateTracksTabCounter();
            if (!simpleAudioSummaryList || !simpleAudioTracksBox) return;
            simpleAudioSummaryList.replaceChildren();

            var tracks = Array.isArray(state.lastTracks.audioTracks)
                ? state.lastTracks.audioTracks.filter(function (t) { return t && t.publicationStatus !== 'ARCHIVED'; })
                : [];
            if (tracks.length === 0) {
                simpleAudioTracksBox.style.display = 'none';
                if (simpleAudioEmptyState) simpleAudioEmptyState.style.display = 'block';
                return;
            }
            simpleAudioTracksBox.style.display = 'block';
            if (simpleAudioEmptyState) simpleAudioEmptyState.style.display = 'none';

            var pkgMap = {};
            if (state.lastStatus && Array.isArray(state.lastStatus.audioTracks)) {
                state.lastStatus.audioTracks.forEach(function (item) {
                    if (item && item.audioMediaAssetId) {
                        pkgMap[item.audioMediaAssetId] = item;
                    }
                });
            }
            var jobActive = !!(state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus));

            tracks.forEach(function (track) {
                var row = document.createElement('div');
                row.className = 'simple-audio-item';

                var mainWrap = document.createElement('div');
                mainWrap.className = 'simple-audio-item-main';

                var nameEl = document.createElement('span');
                nameEl.className = 'simple-audio-item-name';
                nameEl.textContent = track.displayLabel || (TRACK_KIND_LABELS[track.trackKind] || 'Âm thanh');
                mainWrap.appendChild(nameEl);

                if (track.isDefault) {
                    var defTag = document.createElement('span');
                    defTag.className = 'hls-badge hls-badge-info';
                    defTag.style.marginLeft = '6px';
                    defTag.textContent = 'Mặc định';
                    mainWrap.appendChild(defTag);
                }

                var metaEl = document.createElement('div');
                metaEl.className = 'simple-audio-item-meta';
                metaEl.textContent = (TRACK_KIND_LABELS[track.trackKind] || track.trackKind || 'Âm thanh')
                    + ' • ' + formatLanguageLabel(track.languageCode);
                mainWrap.appendChild(metaEl);

                row.appendChild(mainWrap);

                var rightWrap = document.createElement('div');
                rightWrap.className = 'simple-audio-item-right';

                var badgesWrap = document.createElement('div');
                badgesWrap.className = 'simple-audio-item-badges';

                var accessPill = document.createElement('span');
                if (track.accessMode === 'PRIVATE') {
                    accessPill.className = 'hls-badge hls-badge-warning';
                    accessPill.textContent = 'Riêng tư';
                } else {
                    accessPill.className = 'hls-badge hls-badge-neutral';
                    accessPill.textContent = 'Công khai';
                }
                badgesWrap.appendChild(accessPill);

                if (track.publicationStatus === 'DRAFT') {
                    var draftPill = document.createElement('span');
                    draftPill.className = 'hls-badge hls-badge-neutral';
                    draftPill.textContent = 'Bản nháp';
                    badgesWrap.appendChild(draftPill);
                }

                var pkg = pkgMap[track.audioMediaAssetId] || null;
                var readyPill = document.createElement('span');
                if (pkg && pkg.ready && pkg.compatibleWithReadyVideo) {
                    readyPill.className = 'hls-badge hls-badge-success';
                    readyPill.textContent = 'Sẵn sàng';
                } else if (jobActive) {
                    readyPill.className = 'hls-badge hls-badge-info';
                    readyPill.textContent = 'Đang xử lý';
                } else if (pkg && pkg.ready && !pkg.compatibleWithReadyVideo) {
                    readyPill.className = 'hls-badge hls-badge-warning';
                    readyPill.textContent = 'Cần xử lý lại';
                } else {
                    readyPill.className = 'hls-badge hls-badge-neutral';
                    readyPill.textContent = 'Chưa xử lý';
                }
                badgesWrap.appendChild(readyPill);
                rightWrap.appendChild(badgesWrap);

                if (!isArchivedReadOnly) {
                    var rowActions = document.createElement('div');
                    rowActions.className = 'hls-row-actions';
                    if (track.publicationStatus === 'DRAFT') {
                        var pubBtn = document.createElement('button');
                        pubBtn.type = 'button';
                        pubBtn.className = 'admin-primary-button hls-btn-sm';
                        pubBtn.textContent = 'Xuất bản';
                        pubBtn.disabled = state.mutating;
                        pubBtn.addEventListener('click', function () {
                            mutateTrackAction(tracksApi + '/audio/' + encodeURIComponent(track.id) + '/publish', 'Đã xuất bản luồng âm thanh.');
                        });
                        rowActions.appendChild(pubBtn);
                    }
                    var archBtn = document.createElement('button');
                    archBtn.type = 'button';
                    archBtn.className = 'admin-secondary-button hls-btn-sm hls-btn-warn';
                    archBtn.textContent = 'Lưu trữ';
                    archBtn.disabled = state.mutating;
                    archBtn.addEventListener('click', function () {
                        if (!window.confirm('Lưu trữ luồng âm thanh "' + (track.displayLabel || '') + '"?')) return;
                        mutateTrackAction(tracksApi + '/audio/' + encodeURIComponent(track.id) + '/archive', 'Đã lưu trữ luồng âm thanh.');
                    });
                    rowActions.appendChild(archBtn);
                    rightWrap.appendChild(rowActions);
                }

                row.appendChild(rightWrap);
                simpleAudioSummaryList.appendChild(row);
            });
        }

        function renderAudioTracks() {
            if (!audioTableBody) return;
            audioTableBody.replaceChildren();

            var tracks = Array.isArray(state.lastTracks.audioTracks) ? state.lastTracks.audioTracks : [];
            var pkgMap = {};
            if (state.lastStatus && Array.isArray(state.lastStatus.audioTracks)) {
                state.lastStatus.audioTracks.forEach(function (item) {
                    if (item && item.audioMediaAssetId) {
                        pkgMap[item.audioMediaAssetId] = item;
                    }
                });
            }

            if (tracks.length === 0) {
                if (audioEmptyState) audioEmptyState.style.display = 'block';
                if (audioTableWrap) audioTableWrap.style.display = 'none';
                return;
            }
            if (audioEmptyState) audioEmptyState.style.display = 'none';
            if (audioTableWrap) audioTableWrap.style.display = 'block';

            tracks.forEach(function (track) {
                var tr = document.createElement('tr');
                var pkg = pkgMap[track.audioMediaAssetId] || null;
                var readiness = resolveAudioReadinessBadge(track, pkg);

                // Col 1: Label & Language & Kind
                var tdInfo = document.createElement('td');
                var strong = document.createElement('strong');
                strong.textContent = track.displayLabel || '(Không tên)';
                tdInfo.appendChild(strong);
                if (track.isDefault) {
                    var defTag = document.createElement('span');
                    defTag.className = 'hls-badge hls-badge-info';
                    defTag.style.marginLeft = '6px';
                    defTag.textContent = 'Mặc định';
                    tdInfo.appendChild(defTag);
                }
                var subLine = document.createElement('div');
                subLine.className = 'hls-subtext';
                var kindLabel = TRACK_KIND_LABELS[track.trackKind] || track.trackKind;
                subLine.textContent = kindLabel + ' • Ngôn ngữ: ' + (track.languageCode || '—') + ' • Thứ tự: ' + track.displayOrder;
                tdInfo.appendChild(subLine);
                tr.appendChild(tdInfo);

                // Col 2: Access Mode & Destination (never raw URL)
                var tdAccess = document.createElement('td');
                var accessBadge = document.createElement('span');
                accessBadge.className = 'hls-badge ' + (track.accessMode === 'PRIVATE' ? 'hls-badge-warning' : 'hls-badge-neutral');
                accessBadge.textContent = track.accessMode === 'PRIVATE' ? 'PRIVATE (Yêu cầu xác thực)' : 'PUBLIC';
                tdAccess.appendChild(accessBadge);
                var destSub = document.createElement('div');
                destSub.className = 'hls-subtext';
                var expectedDest = pkg && pkg.expectedDestination
                    ? pkg.expectedDestination
                    : (track.accessMode === 'PRIVATE' ? 'PRIVATE_HLS' : 'PUBLIC_HLS');
                destSub.textContent = 'Đích: ' + expectedDest + ' • Epoch ' + track.revocationEpoch;
                tdAccess.appendChild(destSub);
                tr.appendChild(tdAccess);

                // Col 3: Publication Status
                var tdPub = document.createElement('td');
                var pubBadge = document.createElement('span');
                var pubCls = track.publicationStatus === 'PUBLISHED'
                    ? 'hls-badge-success'
                    : (track.publicationStatus === 'ARCHIVED' ? 'hls-badge-muted' : 'hls-badge-neutral');
                pubBadge.className = 'hls-badge ' + pubCls;
                pubBadge.textContent = PUB_STATUS_LABELS[track.publicationStatus] || track.publicationStatus;
                tdPub.appendChild(pubBadge);
                tr.appendChild(tdPub);

                // Col 4: HLS Readiness
                var tdReady = document.createElement('td');
                var readyBadge = document.createElement('span');
                readyBadge.className = 'hls-badge ' + readiness.cls;
                readyBadge.textContent = readiness.label;
                tdReady.appendChild(readyBadge);
                if (pkg && pkg.currentAudioVersionNumber != null) {
                    var verLine = document.createElement('div');
                    verLine.className = 'hls-subtext';
                    verLine.textContent = 'Phiên bản audio: v' + pkg.currentAudioVersionNumber;
                    tdReady.appendChild(verLine);
                }
                tr.appendChild(tdReady);

                // Col 5: Actions (Publish DRAFT only / Archive non-ARCHIVED only — never offer Publish for ARCHIVED)
                var tdActions = document.createElement('td');
                var actionWrap = document.createElement('div');
                actionWrap.className = 'hls-row-actions';

                if (track.publicationStatus === 'DRAFT' && !isArchivedReadOnly) {
                    var pubBtn = document.createElement('button');
                    pubBtn.type = 'button';
                    pubBtn.className = 'admin-primary-button hls-btn-sm';
                    pubBtn.textContent = 'Xuất bản';
                    pubBtn.disabled = state.mutating;
                    pubBtn.addEventListener('click', function () {
                        mutateTrackAction(tracksApi + '/audio/' + encodeURIComponent(track.id) + '/publish', 'Đã xuất bản luồng âm thanh.');
                    });
                    actionWrap.appendChild(pubBtn);
                }

                if (track.publicationStatus !== 'ARCHIVED' && !isArchivedReadOnly) {
                    var archBtn = document.createElement('button');
                    archBtn.type = 'button';
                    archBtn.className = 'admin-secondary-button hls-btn-sm hls-btn-warn';
                    archBtn.textContent = 'Lưu trữ';
                    archBtn.disabled = state.mutating;
                    archBtn.addEventListener('click', function () {
                        if (!window.confirm('Lưu trữ luồng âm thanh "' + (track.displayLabel || '') + '"?')) return;
                        mutateTrackAction(tracksApi + '/audio/' + encodeURIComponent(track.id) + '/archive', 'Đã lưu trữ luồng âm thanh.');
                    });
                    actionWrap.appendChild(archBtn);
                }

                tdActions.appendChild(actionWrap);
                tr.appendChild(tdActions);
                audioTableBody.appendChild(tr);
            });
        }

        function renderSubtitles() {
            var subs = Array.isArray(state.lastTracks.subtitles) ? state.lastTracks.subtitles : [];
            if (simpleSubtitleCountBadge) {
                simpleSubtitleCountBadge.textContent = String(subs.length);
            }
            updateTracksTabCounter();
            if (!subtitleTableBody) return;
            subtitleTableBody.replaceChildren();
            if (subs.length === 0) {
                if (subtitleEmptyState) subtitleEmptyState.style.display = 'block';
                if (subtitleTableWrap) subtitleTableWrap.style.display = 'none';
                return;
            }
            if (subtitleEmptyState) subtitleEmptyState.style.display = 'none';
            if (subtitleTableWrap) subtitleTableWrap.style.display = 'block';

            subs.forEach(function (sub) {
                var tr = document.createElement('tr');

                var tdInfo = document.createElement('td');
                var strong = document.createElement('strong');
                strong.textContent = sub.displayLabel || '(Không tên)';
                tdInfo.appendChild(strong);
                if (sub.isDefault) {
                    var defTag = document.createElement('span');
                    defTag.className = 'hls-badge hls-badge-info';
                    defTag.style.marginLeft = '6px';
                    defTag.textContent = 'Mặc định';
                    tdInfo.appendChild(defTag);
                }
                var subLine = document.createElement('div');
                subLine.className = 'hls-subtext';
                subLine.textContent = 'WebVTT • ' + formatLanguageLabel(sub.languageCode);
                tdInfo.appendChild(subLine);
                tr.appendChild(tdInfo);

                var tdAccess = document.createElement('td');
                var accessBadge = document.createElement('span');
                var accessCls = sub.publicationStatus === 'ARCHIVED'
                    ? 'hls-badge-muted'
                    : (sub.accessMode === 'PRIVATE' ? 'hls-badge-warning' : 'hls-badge-neutral');
                accessBadge.className = 'hls-badge ' + accessCls;
                accessBadge.textContent = formatSubtitleVisibilityLabel(sub);
                tdAccess.appendChild(accessBadge);
                tr.appendChild(tdAccess);

                var tdPub = document.createElement('td');
                var pubBadge = document.createElement('span');
                var pubCls = sub.publicationStatus === 'PUBLISHED'
                    ? 'hls-badge-success'
                    : (sub.publicationStatus === 'ARCHIVED' ? 'hls-badge-muted' : 'hls-badge-neutral');
                pubBadge.className = 'hls-badge ' + pubCls;
                pubBadge.textContent = formatSubtitlePublicationStatus(sub.publicationStatus);
                tdPub.appendChild(pubBadge);
                tr.appendChild(tdPub);

                var tdActions = document.createElement('td');
                var actionWrap = document.createElement('div');
                actionWrap.className = 'hls-row-actions';

                // Safe replacement file input + button + formatter + metadata edit (hidden for ARCHIVED subtitles/entries)
                if (sub.publicationStatus !== 'ARCHIVED' && !isArchivedReadOnly) {
                    if (subtitleFormatterInstance && sub.id && sub.subtitleMediaAssetId) {
                        var formatBtn = document.createElement('button');
                        formatBtn.type = 'button';
                        formatBtn.className = 'admin-secondary-button hls-btn-sm';
                        formatBtn.textContent = 'Định dạng phụ đề';
                        formatBtn.disabled = state.mutating;
                        formatBtn.addEventListener('click', function () {
                            subtitleFormatterInstance.openForSubtitle(sub, { mode: 'format' });
                        });
                        actionWrap.appendChild(formatBtn);
                    }

                    if (subtitleEditDrawer) {
                        var editMetaBtn = document.createElement('button');
                        editMetaBtn.type = 'button';
                        editMetaBtn.className = 'admin-secondary-button hls-btn-sm';
                        editMetaBtn.textContent = 'Chỉnh sửa';
                        editMetaBtn.disabled = state.mutating;
                        editMetaBtn.addEventListener('click', function () {
                            openSubtitleEditDrawer(sub);
                        });
                        actionWrap.appendChild(editMetaBtn);
                    }

                    var replaceInput = document.createElement('input');
                    replaceInput.type = 'file';
                    replaceInput.accept = '.vtt,text/vtt';
                    replaceInput.style.display = 'none';
                    replaceInput.addEventListener('change', function () {
                        var replacementFile = replaceInput.files && replaceInput.files[0];
                        replaceInput.value = '';
                        if (!replacementFile) return;
                        if (replacementFile.size > 2 * 1024 * 1024) {
                            showAlert('error', 'Tệp phụ đề WebVTT vượt quá giới hạn 2 MiB.');
                            return;
                        }
                        replaceSubtitleFile(sub.id, replacementFile, sub.subtitleMediaAssetId);
                    });
                    actionWrap.appendChild(replaceInput);

                    var replaceBtn = document.createElement('button');
                    replaceBtn.type = 'button';
                    replaceBtn.className = 'admin-secondary-button hls-btn-sm';
                    replaceBtn.textContent = 'Thay tệp .vtt';
                    replaceBtn.disabled = state.mutating;
                    replaceBtn.addEventListener('click', function () {
                        replaceInput.click();
                    });
                    actionWrap.appendChild(replaceBtn);
                }

                if (sub.id && sub.subtitleMediaAssetId) {
                    var previewPlayer = findVisibleAdminVideoPlayer(document);
                    var tabbedPlayer = previewPlayer || (function () {
                        var candidate = document.getElementById('adminAttachedVideoPlayer');
                        return (candidate && hasActiveVideoSource(candidate)) ? candidate : null;
                    })();
                    var previewBtn = document.createElement('button');
                    previewBtn.type = 'button';
                    previewBtn.className = 'admin-secondary-button hls-btn-sm';
                    previewBtn.textContent = 'Xem thử';
                    if (tabbedPlayer) {
                        previewBtn.disabled = state.mutating;
                        previewBtn.addEventListener('click', function () {
                            if (root && root.ScreenAdminEntryTabsInstance && typeof root.ScreenAdminEntryTabsInstance.activateTab === 'function') {
                                root.ScreenAdminEntryTabsInstance.activateTab('video', { focus: false, updateHash: true });
                            }
                            previewSubtitleOnAdminVideo(sub);
                        });
                    } else if (subtitleFormatterInstance && hasVideo) {
                        previewBtn.disabled = state.mutating;
                        previewBtn.addEventListener('click', function () {
                            subtitleFormatterInstance.openForSubtitle(sub, { mode: 'preview' });
                        });
                    } else {
                        previewBtn.disabled = true;
                        previewBtn.setAttribute('aria-disabled', 'true');
                        previewBtn.title = hasVideo
                            ? (videoIsLocalFirst
                                ? 'Tập phim dùng nguồn Local-First (hãy mở chế độ xem trước HLS khi đã đóng gói).'
                                : 'Chưa có trình phát video quản trị để xem thử phụ đề.')
                            : 'Tập phim chưa có video để xem thử phụ đề.';
                    }
                    actionWrap.appendChild(previewBtn);
                }

                if (sub.publicationStatus === 'DRAFT' && !isArchivedReadOnly) {
                    var pubBtn = document.createElement('button');
                    pubBtn.type = 'button';
                    pubBtn.className = 'admin-primary-button hls-btn-sm';
                    pubBtn.textContent = 'Xuất bản';
                    pubBtn.disabled = state.mutating;
                    pubBtn.addEventListener('click', function () {
                        mutateTrackAction(tracksApi + '/subtitles/' + encodeURIComponent(sub.id) + '/publish', 'Đã xuất bản phụ đề WebVTT.');
                    });
                    actionWrap.appendChild(pubBtn);
                }
                if (sub.publicationStatus !== 'ARCHIVED' && !isArchivedReadOnly) {
                    var archBtn = document.createElement('button');
                    archBtn.type = 'button';
                    archBtn.className = 'admin-secondary-button hls-btn-sm hls-btn-warn';
                    archBtn.textContent = 'Lưu trữ';
                    archBtn.disabled = state.mutating;
                    archBtn.addEventListener('click', function () {
                        if (!window.confirm('Lưu trữ phụ đề "' + (sub.displayLabel || '') + '"?')) return;
                        mutateTrackAction(tracksApi + '/subtitles/' + encodeURIComponent(sub.id) + '/archive', 'Đã lưu trữ phụ đề WebVTT.');
                    });
                    actionWrap.appendChild(archBtn);
                }
                tdActions.appendChild(actionWrap);
                tr.appendChild(tdActions);

                subtitleTableBody.appendChild(tr);
            });
        }

        function mergePendingRefreshOptions(existing, incoming) {
            if (!existing) {
                return {
                    isPoll: !!incoming.isPoll,
                    statusOnly: !!incoming.statusOnly,
                    tracksOnly: !!incoming.tracksOnly,
                    keepDisabledFlag: !!incoming.keepDisabledFlag
                };
            }
            var isPoll = !!(existing.isPoll && incoming.isPoll);
            var statusOnly = !!(existing.statusOnly && incoming.statusOnly);
            var tracksOnly = !!(existing.tracksOnly && incoming.tracksOnly);
            if (statusOnly && tracksOnly) {
                statusOnly = false;
                tracksOnly = false;
            }
            return {
                isPoll: isPoll,
                statusOnly: statusOnly,
                tracksOnly: tracksOnly,
                keepDisabledFlag: !!(existing.keepDisabledFlag && incoming.keepDisabledFlag)
            };
        }

        function refreshAll(options) {
            options = options || {};
            if (state.loading) {
                state.pendingRefreshOptions = mergePendingRefreshOptions(state.pendingRefreshOptions, options);
                if (!options.isPoll && state.inFlightIsPoll) {
                    state.discardInFlightPoll = true;
                }
                return new Promise(function (resolve) {
                    state.pendingRefreshResolvers.push(resolve);
                });
            }

            var isPoll = !!options.isPoll;
            var statusOnly = !!options.statusOnly && !options.tracksOnly;
            var tracksOnly = !!options.tracksOnly && !options.statusOnly;
            var mySeq = ++state.refreshSeq;

            state.loading = true;
            state.inFlightIsPoll = isPoll;
            state.discardInFlightPoll = false;
            if (refreshBtn) refreshBtn.disabled = true;
            if (simpleManualRefreshBtn) simpleManualRefreshBtn.disabled = true;

            var prevStatus = state.lastStatus;
            var prevJobStatus = prevStatus ? (prevStatus.latestJobStatus || 'NONE') : 'NONE';
            var prevVideoId = prevStatus ? (prevStatus.videoMediaAssetId || '') : '';
            var prevAudioCount = (prevStatus && Array.isArray(prevStatus.audioTracks)) ? prevStatus.audioTracks.length : -1;

            var statusPromise = tracksOnly
                ? Promise.resolve({ skipped: true, ok: true, status: 200, data: state.lastStatus })
                : fetch(tracksApi + '/hybrid-packaging/status', {
                    credentials: 'same-origin',
                    headers: { 'Accept': 'application/json' }
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        return { skipped: false, ok: resp.ok, status: resp.status, data: data };
                    });
                });

            var tracksPromise = statusOnly
                ? Promise.resolve({ skipped: true, ok: true, status: 200, data: state.lastTracks })
                : fetch(tracksApi, {
                    credentials: 'same-origin',
                    headers: { 'Accept': 'application/json' }
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        return { skipped: false, ok: resp.ok, status: resp.status, data: data };
                    });
                });

            var triggerFullFollowUp = false;

            return Promise.all([statusPromise, tracksPromise]).then(function (results) {
                if (mySeq !== state.refreshSeq || (isPoll && state.discardInFlightPoll)) {
                    return;
                }
                var statusRes = results[0];
                var tracksRes = results[1];
                state.loadedOnce = true;

                if (!statusRes.skipped) {
                    state.statusLoadedOnce = true;
                    if (statusRes.ok) {
                        state.lastStatus = statusRes.data;
                        state.consecutivePollErrors = 0;
                        if (!options.keepDisabledFlag) {
                            state.featureDisabled = false;
                        }
                        if (statusRes.data && statusRes.data.videoMediaAssetId) {
                            hasVideo = true;
                            currentVideoAssetId = statusRes.data.videoMediaAssetId;
                            section.setAttribute('data-has-video', 'true');
                            section.setAttribute('data-current-video-asset-id', currentVideoAssetId);
                            if (simpleEmptyVideoState) simpleEmptyVideoState.style.display = 'none';
                            if (simpleAttachedVideoBox) simpleAttachedVideoBox.style.display = 'block';
                        }
                        if (statusOnly && statusRes.data) {
                            var nextJobStatus = statusRes.data.latestJobStatus || 'NONE';
                            var nextVideoId = statusRes.data.videoMediaAssetId || '';
                            var nextAudioCount = Array.isArray(statusRes.data.audioTracks) ? statusRes.data.audioTracks.length : 0;
                            if ((isActiveJobStatus(prevJobStatus) && !isActiveJobStatus(nextJobStatus))
                                    || (nextVideoId && nextVideoId !== prevVideoId)
                                    || (prevAudioCount >= 0 && nextAudioCount !== prevAudioCount)) {
                                triggerFullFollowUp = true;
                            }
                        }
                    } else if (statusRes.status === 503) {
                        state.featureDisabled = true;
                    } else {
                        state.consecutivePollErrors += 1;
                        if (!isPoll) {
                            var err = formatPackagingActionError(statusRes.status, statusRes.data);
                            showAlert(err.level, err.message);
                        }
                    }
                }

                if (!tracksRes.skipped) {
                    if (tracksRes.ok && tracksRes.data) {
                        state.lastTracks = tracksRes.data;
                    } else if (!tracksRes.ok && !isPoll) {
                        var tErr = formatPackagingActionError(tracksRes.status, tracksRes.data);
                        showAlert(tErr.level, 'Không thể tải danh sách track: ' + tErr.message);
                    }
                }

                renderStatusSummary();
                renderSimpleAudioSummary();
                renderAudioTracks();
                renderSubtitles();
                if (typeof document !== 'undefined' && typeof document.dispatchEvent === 'function' && typeof CustomEvent === 'function') {
                    var wasInitialLoad = !state.hasDispatchedInitialSync;
                    state.hasDispatchedInitialSync = true;
                    document.dispatchEvent(new CustomEvent('screen:hybrid-status-updated', {
                        detail: { hasVideo: hasVideo, videoMediaAssetId: currentVideoAssetId, initialLoad: wasInitialLoad }
                    }));
                }

                if (!tracksOnly) {
                    if (!hasIncrementalCoordinator && state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus) && !state.featureDisabled) {
                        if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                            stopPolling('Tạm dừng tự động cập nhật do lỗi kết nối liên tiếp. Nhấn "Kiểm tra lại trạng thái" để thử lại.', true);
                        } else {
                            scheduleNextPoll();
                        }
                    } else {
                        stopPolling('', false);
                        state.pollAttempts = 0;
                    }
                }
            }).catch(function () {
                if (mySeq !== state.refreshSeq || (isPoll && state.discardInFlightPoll)) {
                    return;
                }
                state.consecutivePollErrors += 1;
                if (isPoll) {
                    if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                        stopPolling('Đã dừng tự động cập nhật do mất kết nối mạng. Nhấn "Kiểm tra lại trạng thái" để thử lại.', true);
                    } else {
                        scheduleNextPoll();
                    }
                } else {
                    showAlert('error', 'Không thể kết nối máy chủ để tải trạng thái Hybrid HLS.');
                    setManualRefreshVisibility(true);
                }
            }).finally(function () {
                state.loading = false;
                state.inFlightIsPoll = false;
                state.discardInFlightPoll = false;
                if (refreshBtn) refreshBtn.disabled = false;
                if (simpleManualRefreshBtn) simpleManualRefreshBtn.disabled = state.mutating;

                var nextOptions = state.pendingRefreshOptions;
                var waitingResolvers = state.pendingRefreshResolvers;
                state.pendingRefreshOptions = null;
                state.pendingRefreshResolvers = [];

                if (!nextOptions && triggerFullFollowUp) {
                    nextOptions = { isPoll: false, statusOnly: false, tracksOnly: true };
                }

                if (nextOptions) {
                    refreshAll(nextOptions).then(function () {
                        waitingResolvers.forEach(function (fn) { fn(); });
                    });
                } else {
                    waitingResolvers.forEach(function (fn) { fn(); });
                }
            });
        }

        function mutateTrackAction(url, successMessage) {
            if (state.mutating) return;
            state.mutating = true;
            hideAlert();
            renderAudioTracks();
            renderSubtitles();
            renderStatusSummary();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';

            fetch(url, {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        showAlert(err.level, err.message);
                        return;
                    }
                    showAlert('success', successMessage);
                    return refreshAll();
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi thực hiện thao tác track.');
            }).finally(function () {
                state.mutating = false;
                renderStatusSummary();
                renderSimpleAudioSummary();
                renderAudioTracks();
                renderSubtitles();
                if (typeof document !== 'undefined' && typeof document.dispatchEvent === 'function' && typeof CustomEvent === 'function') {
                    var wasInitialLoad = !state.hasDispatchedInitialSync;
                    state.hasDispatchedInitialSync = true;
                    document.dispatchEvent(new CustomEvent('screen:hybrid-status-updated', {
                        detail: { hasVideo: hasVideo, videoMediaAssetId: currentVideoAssetId, initialLoad: wasInitialLoad }
                    }));
                }
            });
        }

        function requestHybridPackaging() {
            if (state.mutating || state.featureDisabled) return;
            if (state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus)) return;
            state.mutating = true;
            hideAlert();
            renderStatusSummary();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';

            fetch(tracksApi + '/hybrid-packaging', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        if (err.disabled) {
                            state.featureDisabled = true;
                            stopPolling('');
                        }
                        showAlert(err.level, err.message);
                        return;
                    }
                    state.featureDisabled = false;
                    state.pollAttempts = 0;
                    state.consecutivePollErrors = 0;
                    if (data && data.status) {
                        state.lastStatus = data.status;
                    }
                    var outcome = data && data.outcome ? data.outcome : '';
                    if (outcome === 'ALREADY_READY') {
                        showAlert('success', 'Các gói Hybrid HLS cho video và âm thanh hiện tại đã ở trạng thái sẵn sàng.');
                    } else if (outcome === 'REUSED_ACTIVE_JOB') {
                        showAlert('info', 'Đã có tác vụ đóng gói Hybrid HLS đang hoạt động. Hệ thống đang theo dõi tiến trình.');
                    } else {
                        showAlert('success', 'Đã đưa yêu cầu đóng gói Hybrid HLS vào hàng đợi xử lý nền.');
                    }
                    renderStatusSummary();
                    renderSimpleAudioSummary();
                    renderAudioTracks();
                    if (state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus)) {
                        scheduleNextPoll();
                    } else {
                        stopPolling('');
                    }
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi yêu cầu đóng gói Hybrid HLS.');
            }).finally(function () {
                state.mutating = false;
                renderStatusSummary();
            });
        }

        function cleanupActiveSubtitlePreview(player) {
            if (state.activePreviewTrackEl && typeof state.activePreviewTrackEl.removeEventListener === 'function') {
                if (state.activePreviewLoadHandler) {
                    state.activePreviewTrackEl.removeEventListener('load', state.activePreviewLoadHandler);
                }
                if (state.activePreviewErrorHandler) {
                    state.activePreviewTrackEl.removeEventListener('error', state.activePreviewErrorHandler);
                }
            }
            state.activePreviewTrackEl = null;
            state.activePreviewLoadHandler = null;
            state.activePreviewErrorHandler = null;

            if (player && typeof player.querySelectorAll === 'function') {
                var existing = player.querySelectorAll('track[data-admin-preview="true"]');
                for (var i = 0; i < existing.length; i++) {
                    if (typeof existing[i].remove === 'function') {
                        existing[i].remove();
                    } else if (existing[i].parentNode && typeof existing[i].parentNode.removeChild === 'function') {
                        existing[i].parentNode.removeChild(existing[i]);
                    }
                }
            }
        }

        function previewSubtitleOnAdminVideo(sub) {
            var player = findVisibleAdminVideoPlayer(document);
            if (!player) {
                var unavailableMsg = videoIsLocalFirst
                    ? 'Không thể xem thử phụ đề trên video quản trị vì tập phim này dùng nguồn Local-First (chưa có trình phát MP4 quản trị trực tiếp).'
                    : 'Chưa có trình phát video MP4 quản trị đang hiển thị để xem thử phụ đề.';
                showAlert('warning', unavailableMsg);
                return false;
            }
            if (!sub || !sub.id) {
                showAlert('error', 'Không xác định được bản ghi phụ đề để xem thử.');
                return false;
            }

            var thisSeq = ++state.subtitlePreviewSeq;
            cleanupActiveSubtitlePreview(player);

            var previewUrl = buildAdminSubtitlePreviewUrl(tracksApi, sub.id);
            var trackEl = document.createElement('track');
            trackEl.setAttribute('data-admin-preview', 'true');
            trackEl.setAttribute('kind', 'subtitles');
            trackEl.setAttribute('srclang', sub.languageCode || 'vi');
            trackEl.setAttribute('label', (sub.displayLabel || 'Phụ đề') + ' (Xem thử)');
            trackEl.setAttribute('src', previewUrl);
            trackEl.setAttribute('default', '');

            var onLoad = function () {
                if (thisSeq !== state.subtitlePreviewSeq) return;
                if (trackEl.track) {
                    trackEl.track.mode = 'showing';
                }
                if (player.textTracks && player.textTracks.length > 0) {
                    for (var i = 0; i < player.textTracks.length; i++) {
                        var tt = player.textTracks[i];
                        var isThis = trackEl.track ? (tt === trackEl.track) : (i === player.textTracks.length - 1);
                        tt.mode = isThis ? 'showing' : 'disabled';
                    }
                }
                showAlert('success', 'Đã tải phụ đề "' + (sub.displayLabel || '') + '" vào trình phát video phía trên để xem thử.');
            };

            var onError = function () {
                if (thisSeq !== state.subtitlePreviewSeq) return;
                cleanupActiveSubtitlePreview(player);
                showAlert('error', 'Không thể tải tệp phụ đề "' + (sub.displayLabel || '') + '" để xem thử. Vui lòng kiểm tra lại tệp .vtt hoặc phiên quản trị.');
            };

            state.activePreviewTrackEl = trackEl;
            state.activePreviewLoadHandler = onLoad;
            state.activePreviewErrorHandler = onError;
            if (typeof trackEl.addEventListener === 'function') {
                trackEl.addEventListener('load', onLoad);
                trackEl.addEventListener('error', onError);
            }

            player.appendChild(trackEl);
            if (player.textTracks && player.textTracks.length > 0) {
                for (var j = 0; j < player.textTracks.length; j++) {
                    player.textTracks[j].mode = (j === player.textTracks.length - 1) ? 'showing' : 'disabled';
                }
            }
            if (typeof player.scrollIntoView === 'function') {
                player.scrollIntoView({ behavior: 'smooth', block: 'center' });
            }
            showAlert('info', 'Đang nạp phụ đề "' + (sub.displayLabel || '') + '" vào trình phát video phía trên để xem thử...');
            return true;
        }

        function replaceSubtitleFile(subtitleId, file, expectedCurrentMediaAssetId) {
            if (state.mutating) return;
            state.mutating = true;
            hideAlert();
            renderSubtitles();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            var formData = new FormData();
            formData.append('file', file);
            if (expectedCurrentMediaAssetId) {
                formData.append('expectedCurrentMediaAssetId', expectedCurrentMediaAssetId);
            }

            fetch(tracksApi + '/subtitles/' + encodeURIComponent(subtitleId) + '/replace', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: formData
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        showAlert(err.level, 'Thay tệp phụ đề thất bại (bản cũ được giữ nguyên): ' + err.message);
                        return;
                    }
                    showAlert('success', 'Đã thay thế tệp phụ đề WebVTT thành công.');
                    return refreshAll();
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi thay tệp phụ đề WebVTT (bản cũ được giữ nguyên).');
            }).finally(function () {
                state.mutating = false;
                renderSubtitles();
            });
        }

        function syncSubtitlePrivateConstraint() {
            if (!subtitleAccessSelect || !subtitleDefaultCheckbox) return;
            if (subtitleAccessSelect.value === 'PRIVATE') {
                subtitleDefaultCheckbox.checked = false;
                subtitleDefaultCheckbox.disabled = true;
            } else {
                subtitleDefaultCheckbox.disabled = false;
            }
        }
        if (subtitleAccessSelect) {
            subtitleAccessSelect.addEventListener('change', syncSubtitlePrivateConstraint);
            syncSubtitlePrivateConstraint();
        }
        if (subtitleForm) {
            subtitleForm.addEventListener('submit', function (e) {
                e.preventDefault();
                if (state.mutating) return;
                var fileInput = document.getElementById('hybridSubtitleFileInput');
                var file = fileInput && fileInput.files ? fileInput.files[0] : null;
                var lang = document.getElementById('hybridSubtitleLanguageCode').value.trim();
                var label = document.getElementById('hybridSubtitleDisplayLabel').value.trim();
                var accessMode = subtitleAccessSelect ? subtitleAccessSelect.value : 'PUBLIC';
                var isDefault = !!(subtitleDefaultCheckbox && subtitleDefaultCheckbox.checked && accessMode !== 'PRIVATE');
                var order = parseInt(document.getElementById('hybridSubtitleDisplayOrder').value || '0', 10) || 0;

                if (!file) {
                    showAlert('error', 'Vui lòng chọn tệp phụ đề WebVTT (.vtt).');
                    return;
                }
                if (file.size > 2 * 1024 * 1024) {
                    showAlert('error', 'Tệp phụ đề WebVTT vượt quá giới hạn 2 MiB.');
                    return;
                }
                if (!lang || !label) {
                    showAlert('error', 'Vui lòng nhập đầy đủ mã ngôn ngữ và tên hiển thị phụ đề.');
                    return;
                }

                var formData = new FormData();
                formData.append('file', file);
                formData.append('languageCode', lang);
                formData.append('displayLabel', label);
                formData.append('accessMode', accessMode);
                formData.append('isDefault', String(isDefault));
                formData.append('displayOrder', String(order));

                var headers = getCsrfHeaders();
                headers['Accept'] = 'application/json';
                state.mutating = true;
                if (subtitleSubmitBtn) subtitleSubmitBtn.disabled = true;
                hideAlert();

                fetch(tracksApi + '/subtitles/upload', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: headers,
                    body: formData
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        if (!resp.ok) {
                            var err = formatPackagingActionError(resp.status, data);
                            showAlert(err.level, err.message);
                            return;
                        }
                        subtitleForm.reset();
                        syncSubtitlePrivateConstraint();
                        setSubtitleDrawerOpen(false);
                        showAlert('success', 'Đã tải lên phụ đề WebVTT ở trạng thái Bản nháp. Nhấn "Xuất bản" để hiển thị cho người xem.');
                        return refreshAll();
                    });
                }).catch(function () {
                    showAlert('error', 'Lỗi mạng khi tải lên phụ đề WebVTT.');
                }).finally(function () {
                    state.mutating = false;
                    if (subtitleSubmitBtn) subtitleSubmitBtn.disabled = false;
                    renderSubtitles();
                });
            });
        }

        function syncAudioAttachModeUI() {
            var isAsset = !!(audioModeAssetRadio && audioModeAssetRadio.checked);
            var isLocalFirst = !!(audioModeLocalFirstRadio && audioModeLocalFirstRadio.checked);
            var isUpload = !isAsset && !isLocalFirst;
            if (audioFileGroup) audioFileGroup.style.display = isUpload ? 'block' : 'none';
            if (audioAssetGroup) audioAssetGroup.style.display = isAsset ? 'block' : 'none';
            if (audioLocalFirstGroup) audioLocalFirstGroup.style.display = isLocalFirst ? 'block' : 'none';
            if (audioSubmitBtn) {
                audioSubmitBtn.textContent = isLocalFirst
                    ? 'Gắn âm thanh Local-First'
                    : (isAsset ? 'Gắn Media Asset âm thanh' : 'Tải lên & Gắn âm thanh');
            }
        }

        function resolveSelectedLocalVideoPath() {
            var manual = localFirstVideoPathInput ? localFirstVideoPathInput.value.trim() : '';
            if (manual) return manual;
            return localFirstVideoSelect ? localFirstVideoSelect.value.trim() : '';
        }

        function renderLocalProbeBox(probe) {
            if (!localFirstProbeBox) return;
            localFirstProbeBox.replaceChildren();
            if (!probe) {
                localFirstProbeBox.style.display = 'none';
                return;
            }
            var lines = formatProbeSummaryLines(probe);
            lines.forEach(function (line, idx) {
                var div = document.createElement('div');
                if (idx === lines.length - 1) {
                    div.style.fontWeight = '600';
                    div.style.color = probe.eligibleForThreeRenditionPolicy ? '#137333' : '#c5221f';
                }
                div.textContent = line;
                localFirstProbeBox.appendChild(div);
            });
            localFirstProbeBox.style.display = 'block';
        }

        function populateSourceSelects(sources) {
            var list = Array.isArray(sources) ? sources : [];
            var videos = list.filter(function (s) { return s && s.mediaKind === 'VIDEO'; });
            var audios = list.filter(function (s) { return s && s.mediaKind === 'AUDIO'; });

            if (simpleVideoSelect) {
                var prevSimpleVideo = simpleVideoSelect.value;
                simpleVideoSelect.replaceChildren();
                var defSimpleVid = document.createElement('option');
                defSimpleVid.value = '';
                defSimpleVid.textContent = videos.length > 0
                    ? '-- Chọn video gốc (.mp4) (' + videos.length + ' tệp) --'
                    : '-- Không tìm thấy tệp video .mp4 nào trong thư mục nguồn --';
                simpleVideoSelect.appendChild(defSimpleVid);
                videos.forEach(function (item) {
                    var opt = document.createElement('option');
                    opt.value = item.relativePath;
                    opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                    simpleVideoSelect.appendChild(opt);
                });
                if (prevSimpleVideo) simpleVideoSelect.value = prevSimpleVideo;
            }

            if (simpleOptionalDubSelect) {
                var prevOptDub = simpleOptionalDubSelect.value;
                simpleOptionalDubSelect.replaceChildren();
                var noneOpt = document.createElement('option');
                noneOpt.value = '';
                noneOpt.textContent = 'Không thêm file lồng tiếng lúc này';
                simpleOptionalDubSelect.appendChild(noneOpt);
                audios.forEach(function (item) {
                    var opt = document.createElement('option');
                    opt.value = item.relativePath;
                    opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                    simpleOptionalDubSelect.appendChild(opt);
                });
                if (prevOptDub) simpleOptionalDubSelect.value = prevOptDub;
            }

            if (simpleDubAudioSelect) {
                var prevDub = simpleDubAudioSelect.value;
                simpleDubAudioSelect.replaceChildren();
                var defDubOpt = document.createElement('option');
                defDubOpt.value = '';
                defDubOpt.textContent = audios.length > 0
                    ? '-- Chọn file lồng tiếng (' + audios.length + ' tệp) --'
                    : '-- Không tìm thấy tệp âm thanh nào trong thư mục nguồn --';
                simpleDubAudioSelect.appendChild(defDubOpt);
                audios.forEach(function (item) {
                    var opt = document.createElement('option');
                    opt.value = item.relativePath;
                    opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                    simpleDubAudioSelect.appendChild(opt);
                });
                if (prevDub) simpleDubAudioSelect.value = prevDub;
            }

            if (localFirstVideoSelect) {
                localFirstVideoSelect.replaceChildren();
                var defOpt = document.createElement('option');
                defOpt.value = '';
                defOpt.textContent = '-- Chọn tệp MP4 nội bộ (' + videos.length + ' tệp) --';
                localFirstVideoSelect.appendChild(defOpt);
                videos.forEach(function (item) {
                    var opt = document.createElement('option');
                    opt.value = item.relativePath;
                    opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                    localFirstVideoSelect.appendChild(opt);
                });
            }

            if (hybridAudioLocalSelect) {
                hybridAudioLocalSelect.replaceChildren();
                var defAudioOpt = document.createElement('option');
                defAudioOpt.value = '';
                defAudioOpt.textContent = '-- Chọn tệp âm thanh nội bộ (' + list.length + ' tệp) --';
                hybridAudioLocalSelect.appendChild(defAudioOpt);
                list.forEach(function (item) {
                    var opt = document.createElement('option');
                    opt.value = item.relativePath;
                    opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                    hybridAudioLocalSelect.appendChild(opt);
                });
            }

            if (simpleSourcesStatusText) {
                if (videos.length === 0) {
                    simpleSourcesStatusText.textContent = 'Chưa tìm thấy tệp video .mp4 nào trong thư mục nguồn được cấp phép.';
                } else {
                    simpleSourcesStatusText.textContent = 'Đã sẵn sàng ' + videos.length + ' tệp video và ' + audios.length + ' tệp âm thanh từ thư mục nguồn.';
                }
            }
            if (simpleDubSourcesStatusText) {
                if (audios.length === 0) {
                    simpleDubSourcesStatusText.textContent = 'Chưa tìm thấy tệp âm thanh (.m4a, .mp3, .aac, .wav, .ogg, .opus, .flac) trong thư mục nguồn.';
                } else {
                    simpleDubSourcesStatusText.textContent = 'Đã sẵn sàng ' + audios.length + ' tệp âm thanh từ thư mục nguồn.';
                }
            }
        }

        function findLocalSourceByPath(relPath) {
            if (!relPath || !Array.isArray(state.localSources)) return null;
            for (var i = 0; i < state.localSources.length; i++) {
                if (state.localSources[i] && state.localSources[i].relativePath === relPath) {
                    return state.localSources[i];
                }
            }
            return null;
        }

        function updateSimpleSelectedFileMeta(selectEl, metaEl) {
            if (!selectEl || !metaEl) return;
            var relPath = selectEl.value ? selectEl.value.trim() : '';
            if (!relPath) {
                metaEl.style.display = 'none';
                metaEl.textContent = '';
                return;
            }
            var item = findLocalSourceByPath(relPath);
            metaEl.style.display = 'block';
            if (item) {
                metaEl.textContent = 'Đã chọn: ' + (item.filename || item.relativePath) + ' • Dung lượng: ' + formatFileSizeBytes(item.sizeBytes);
            } else {
                metaEl.textContent = 'Đã chọn: ' + relPath;
            }
        }

        function loadLocalFirstCandidates(options) {
            options = options || {};
            if (!localFirstEnabled || !localFirstApi || state.loadingSources) return Promise.resolve();
            if (!options.force && state.sourcesLoadedOnce) {
                populateSourceSelects(state.localSources);
                return Promise.resolve();
            }
            state.loadingSources = true;
            if (refreshLocalSourcesBtn) refreshLocalSourcesBtn.disabled = true;
            if (simpleRefreshSourcesBtn) simpleRefreshSourcesBtn.disabled = true;
            if (simpleRefreshDubSourcesBtn) simpleRefreshDubSourcesBtn.disabled = true;
            if (simpleSourcesStatusText) simpleSourcesStatusText.textContent = 'Đang tải danh sách tệp trong thư mục nguồn...';
            if (simpleDubSourcesStatusText) simpleDubSourcesStatusText.textContent = 'Đang tải danh sách tệp âm thanh...';
            if (!options.silent) hideAlert();

            return fetch(localFirstApi + '/sources?kind=ALL', {
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        if (simpleSourcesStatusText) simpleSourcesStatusText.textContent = err.message;
                        if (simpleDubSourcesStatusText) simpleDubSourcesStatusText.textContent = err.message;
                        if (!options.silent) showAlert(err.level, err.message);
                        return;
                    }
                    state.localSources = (data && Array.isArray(data.sources)) ? data.sources : [];
                    state.sourcesLoadedOnce = true;
                    populateSourceSelects(state.localSources);
                    updateSimpleSelectedFileMeta(simpleVideoSelect, simpleSelectedVideoMeta);
                    updateSimpleSelectedFileMeta(simpleDubAudioSelect, simpleSelectedDubMeta);
                    if (!options.silent) {
                        showAlert('info', 'Đã tải ' + state.localSources.length + ' tệp hợp lệ trong thư mục nguồn.');
                    }
                });
            }).catch(function () {
                var netMsg = 'Không thể kết nối máy chủ để tải danh sách tệp nguồn.';
                if (simpleSourcesStatusText) simpleSourcesStatusText.textContent = netMsg;
                if (simpleDubSourcesStatusText) simpleDubSourcesStatusText.textContent = netMsg;
                if (!options.silent) showAlert('error', netMsg);
            }).finally(function () {
                state.loadingSources = false;
                if (refreshLocalSourcesBtn) refreshLocalSourcesBtn.disabled = false;
                if (simpleRefreshSourcesBtn) simpleRefreshSourcesBtn.disabled = false;
                if (simpleRefreshDubSourcesBtn) simpleRefreshDubSourcesBtn.disabled = false;
            });
        }

        function probeSelectedLocalVideo() {
            if (!localFirstEnabled || !localFirstApi || state.mutating) return;
            var relPath = resolveSelectedLocalVideoPath();
            if (!relPath) {
                showAlert('error', 'Vui lòng chọn hoặc nhập đường dẫn tương đối của tệp MP4 nội bộ.');
                return;
            }
            state.mutating = true;
            if (probeLocalVideoBtn) probeLocalVideoBtn.disabled = true;
            if (ingestLocalVideoBtn) ingestLocalVideoBtn.disabled = true;
            hideAlert();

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
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        showAlert(err.level, err.message);
                        renderLocalProbeBox(null);
                        return;
                    }
                    renderLocalProbeBox(data);
                    if (data && data.eligibleForThreeRenditionPolicy) {
                        showAlert('success', 'Tệp MP4 hợp lệ và đạt chính sách 3 mức chất lượng (4K / 1080p / 720p).');
                    } else {
                        showAlert('warning', 'Tệp MP4 không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p).');
                    }
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi kiểm tra thông số video nội bộ.');
            }).finally(function () {
                state.mutating = false;
                if (probeLocalVideoBtn) probeLocalVideoBtn.disabled = false;
                if (ingestLocalVideoBtn) ingestLocalVideoBtn.disabled = false;
            });
        }

        if (localFirstVideoSelect && localFirstVideoPathInput) {
            localFirstVideoSelect.addEventListener('change', function () {
                if (localFirstVideoSelect.value) {
                    localFirstVideoPathInput.value = localFirstVideoSelect.value;
                }
            });
        }
        if (hybridAudioLocalSelect && hybridAudioLocalPathInput) {
            hybridAudioLocalSelect.addEventListener('change', function () {
                if (hybridAudioLocalSelect.value) {
                    hybridAudioLocalPathInput.value = hybridAudioLocalSelect.value;
                }
            });
        }
        if (refreshLocalSourcesBtn) {
            refreshLocalSourcesBtn.addEventListener('click', function () {
                loadLocalFirstCandidates({ force: true, silent: false });
            });
        }
        if (simpleRefreshSourcesBtn) {
            simpleRefreshSourcesBtn.addEventListener('click', function () {
                loadLocalFirstCandidates({ force: true, silent: true });
            });
        }
        if (simpleRefreshDubSourcesBtn) {
            simpleRefreshDubSourcesBtn.addEventListener('click', function () {
                loadLocalFirstCandidates({ force: true, silent: true });
            });
        }
        function probeLocalVideoForRenditions(relPath) {
            if (!simpleRenditionController || !localFirstEnabled || !localFirstApi) return;
            if (!relPath) {
                simpleRenditionController.applyProbe(null);
                return;
            }
            if (simpleProbeCache[relPath]) {
                simpleRenditionController.applyProbe(simpleProbeCache[relPath]);
                return;
            }
            var seq = ++simpleProbeSeq;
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
                    if (seq !== simpleProbeSeq) return;
                    if (resp.ok && data) {
                        simpleProbeCache[relPath] = data;
                        simpleRenditionController.applyProbe(data);
                    }
                });
            }).catch(function () {
                // Keep selector interactive with server-side validation as fallback
            });
        }

        if (simpleVideoSelect) {
            simpleVideoSelect.addEventListener('change', function () {
                updateSimpleSelectedFileMeta(simpleVideoSelect, simpleSelectedVideoMeta);
                probeLocalVideoForRenditions(simpleVideoSelect.value ? simpleVideoSelect.value.trim() : '');
            });
        }
        if (simpleDubAudioSelect) {
            simpleDubAudioSelect.addEventListener('change', function () {
                updateSimpleSelectedFileMeta(simpleDubAudioSelect, simpleSelectedDubMeta);
            });
        }
        function setVideoDrawerOpen(open) {
            if (simpleVideoWorkflowPanel) {
                simpleVideoWorkflowPanel.style.display = open ? 'block' : 'none';
            }
            if (openSimpleVideoPickerBtn) {
                openSimpleVideoPickerBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
        }

        function setDubDrawerOpen(open) {
            if (simpleDubbedAudioPanel) {
                simpleDubbedAudioPanel.style.display = open ? 'block' : 'none';
            }
            if (openSimpleDubPickerBtn) {
                openSimpleDubPickerBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
        }

        function setSubtitleDrawerOpen(open) {
            if (subtitleUploadDrawer) {
                subtitleUploadDrawer.style.display = open ? 'block' : 'none';
            }
            if (openSubtitleUploadBtn) {
                openSubtitleUploadBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
        }

        function applyAutoPopulatedDuration(updatedDurationSeconds) {
            if (typeof updatedDurationSeconds === 'number' && isFinite(updatedDurationSeconds) && updatedDurationSeconds > 0) {
                var formatted = formatDurationHuman(updatedDurationSeconds);
                if (entryDurationValue) {
                    entryDurationValue.textContent = formatted;
                }
                if (videoCardDurationText) {
                    videoCardDurationText.textContent = formatted;
                }
                if (headerDurationSummary) {
                    headerDurationSummary.textContent = 'Thời lượng: ' + formatted;
                }
            }
        }

        function submitLocalFirstVideoIngest(config) {
            if (!localFirstEnabled || !localFirstApi || state.mutating || isArchivedReadOnly) return;
            var relPath = config.relativePath;
            if (!relPath) {
                showAlert('error', config.missingPathMessage || 'Vui lòng chọn tệp video gốc (.mp4) trước khi lưu.');
                return;
            }
            var replaceExisting = hasVideo && !!currentVideoAssetId;

            state.mutating = true;
            state.checking = true;
            if (config.submitBtn) {
                config.submitBtn.disabled = true;
                if (config.busyLabel) config.submitBtn.textContent = config.busyLabel;
            }
            if (config.extraDisableBtn) config.extraDisableBtn.disabled = true;
            hideAlert();
            renderStatusSummary();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            headers['Content-Type'] = 'application/json';

            var requestBody = {
                relativePath: relPath,
                replaceExisting: replaceExisting,
                expectedCurrentVideoMediaAssetId: replaceExisting ? currentVideoAssetId : null,
                extractEmbeddedOriginalAudio: config.extractEmbeddedOriginalAudio !== false,
                publishOriginalAudioTrack: true,
                enqueueHybridPackaging: config.enqueueHybridPackaging !== false
            };
            if (config.originalAudioLanguage) {
                requestBody.originalAudioLanguage = config.originalAudioLanguage;
            }
            if (config.originalAudioLabel) {
                requestBody.originalAudioLabel = config.originalAudioLabel;
            }
            if (config.dubbedAudioRelativePath) {
                requestBody.dubbedAudioRelativePath = config.dubbedAudioRelativePath;
            }
            if (Array.isArray(config.requestedVideoRenditions) && config.requestedVideoRenditions.length > 0) {
                requestBody.requestedVideoRenditions = config.requestedVideoRenditions;
            }
            if (config.encodingProfile) {
                requestBody.encodingProfile = config.encodingProfile;
            }
            if (config.idempotencyKey) {
                requestBody.idempotencyKey = config.idempotencyKey;
            }

            fetch(localFirstApi + '/ingest-video', {
                method: 'POST',
                credentials: 'same-origin',
                headers: headers,
                body: JSON.stringify(requestBody)
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        state.checking = false;
                        var err = formatPackagingActionError(resp.status, data);
                        if (data && data.code === 'PARTIAL_INGEST_FAILURE') {
                            if (data.videoAttached && data.videoMediaAssetId) {
                                hasVideo = true;
                                videoIsLocalFirst = true;
                                currentVideoAssetId = data.videoMediaAssetId;
                                section.setAttribute('data-has-video', 'true');
                                section.setAttribute('data-video-is-local-first', 'true');
                                section.setAttribute('data-current-video-asset-id', currentVideoAssetId);
                                if (entryPublishBtn) entryPublishBtn.setAttribute('data-requires-public-hls-ready', 'true');
                                if (simpleEmptyVideoState) simpleEmptyVideoState.style.display = 'none';
                                if (simpleAttachedVideoBox) simpleAttachedVideoBox.style.display = 'block';
                                if (simpleLocalFirstSummaryBox) simpleLocalFirstSummaryBox.style.display = 'block';
                            }
                            showAlert('warning', err.message);
                            return refreshAll();
                        }
                        showAlert(err.level, err.message);
                        if (resp.status === 409) {
                            return refreshAll();
                        }
                        return;
                    }
                    hasVideo = true;
                    videoIsLocalFirst = true;
                    if (data && data.videoMediaAssetId) {
                        currentVideoAssetId = data.videoMediaAssetId;
                        section.setAttribute('data-has-video', 'true');
                        section.setAttribute('data-video-is-local-first', 'true');
                        section.setAttribute('data-current-video-asset-id', currentVideoAssetId);
                        if (entryPublishBtn) entryPublishBtn.setAttribute('data-requires-public-hls-ready', 'true');
                    }
                    if (simpleEmptyVideoState) simpleEmptyVideoState.style.display = 'none';
                    if (simpleAttachedVideoBox) simpleAttachedVideoBox.style.display = 'block';
                    if (simpleLocalFirstSummaryBox) simpleLocalFirstSummaryBox.style.display = 'block';
                    setVideoDrawerOpen(false);
                    if (data && data.probe) {
                        renderLocalProbeBox(data.probe);
                    }
                    if (data && typeof data.updatedDurationSeconds === 'number') {
                        applyAutoPopulatedDuration(data.updatedDurationSeconds);
                    }

                    var level = 'success';
                    var msg = (data && data.packagingStorageLayoutMode === 'SHARED_IMMUTABLE_RENDITIONS')
                        ? 'Đã lưu video gốc cục bộ và đưa vào hàng đợi tạo gói HLS bất biến (hỗ trợ bổ sung chất lượng về sau).'
                        : (config.defaultSuccessMessage || 'Đã lưu video và bắt đầu xử lý tự động.');
                    simpleInitialIdempotencyKey = null;
                    simpleInitialSignature = '';
                    if (data && data.reconciledExistingVideo) {
                        msg = 'Tệp video này đã được lưu trước đó — hệ thống đã đồng bộ lại các bước còn thiếu mà không tạo trùng lặp.';
                    } else if (data && data.dubbedAudioTrack) {
                        msg = (data && data.packagingStorageLayoutMode === 'SHARED_IMMUTABLE_RENDITIONS')
                            ? 'Đã lưu video kèm file lồng tiếng và đưa vào hàng đợi tạo gói HLS bất biến.'
                            : 'Đã lưu video kèm file lồng tiếng và bắt đầu xử lý tự động.';
                    }
                    if (data && data.embeddedAudioMissing) {
                        level = 'warning';
                        msg = 'Video gốc không có luồng âm thanh nhúng sẵn. '
                            + (data.dubbedAudioTrack
                                ? 'Đã gắn file lồng tiếng riêng tư; tập phim vẫn cần ít nhất một luồng âm thanh công khai (PUBLIC) trước khi có thể xuất bản.'
                                : 'Tập phim cần ít nhất một luồng âm thanh công khai (PUBLIC) trong Cài đặt nâng cao trước khi có thể xuất bản (file lồng tiếng riêng tư đơn lẻ không đủ điều kiện phát công khai).');
                    } else if (data && data.packagingNotice) {
                        level = 'warning';
                        msg += ' ' + data.packagingNotice;
                    }
                    showAlert(level, msg);
                    state.checking = false;
                    state.pollAttempts = 0;
                    state.consecutivePollErrors = 0;
                    return refreshAll();
                });
            }).catch(function () {
                state.checking = false;
                showAlert('warning', 'Mất kết nối hoặc chưa nhận được phản hồi từ máy chủ — thao tác có thể đã được ghi nhận một phần. Hệ thống đã tự động đồng bộ lại trạng thái mới nhất; hãy kiểm tra trước khi thử lại (thử lại cùng tệp sẽ không tạo bản sao trùng lặp).');
                return refreshAll();
            }).finally(function () {
                state.mutating = false;
                state.checking = false;
                if (config.submitBtn) {
                    config.submitBtn.disabled = false;
                    if (config.idleLabel) config.submitBtn.textContent = config.idleLabel;
                }
                if (config.extraDisableBtn) config.extraDisableBtn.disabled = false;
                renderStatusSummary();
            });
        }

        if (openSimpleVideoPickerBtn && simpleVideoWorkflowPanel) {
            openSimpleVideoPickerBtn.addEventListener('click', function () {
                hideAlert();
                setDubDrawerOpen(false);
                var willOpen = simpleVideoWorkflowPanel.style.display === 'none';
                setVideoDrawerOpen(willOpen);
                if (willOpen && localFirstEnabled && simpleVideoIngestForm) {
                    loadLocalFirstCandidates({ force: false, silent: true });
                }
            });
        }
        if (cancelSimpleVideoBtn && simpleVideoWorkflowPanel) {
            cancelSimpleVideoBtn.addEventListener('click', function () {
                setVideoDrawerOpen(false);
            });
        }
        if (openManualAudioBtn && audioAdvancedOptionsGroup) {
            openManualAudioBtn.addEventListener('click', function () {
                var willOpen = !audioAdvancedOptionsGroup.open;
                audioAdvancedOptionsGroup.open = willOpen;
                openManualAudioBtn.setAttribute('aria-expanded', willOpen ? 'true' : 'false');
                if (willOpen && audioTrackKindSelect && typeof audioTrackKindSelect.focus === 'function') {
                    audioTrackKindSelect.focus();
                }
            });
            audioAdvancedOptionsGroup.addEventListener('toggle', function () {
                openManualAudioBtn.setAttribute('aria-expanded', audioAdvancedOptionsGroup.open ? 'true' : 'false');
            });
        }
        var audioLangUserEdited = false;
        if (audioLanguageInput) {
            audioLanguageInput.addEventListener('input', function () {
                audioLangUserEdited = true;
            });
        }
        function syncAudioTrackKindSuggestions() {
            if (!audioTrackKindSelect) return;
            var suggested = resolveSuggestedAudioTrackDefaults(
                audioTrackKindSelect.value,
                defaultOriginalAudioName,
                defaultDubbedAudioName
            );
            if (audioDisplayLabelInput) {
                audioDisplayLabelInput.placeholder = suggested.displayLabelPlaceholder;
                if (typeof audioDisplayLabelInput.setAttribute === 'function') {
                    audioDisplayLabelInput.setAttribute('placeholder', suggested.displayLabelPlaceholder);
                }
            }
            if (audioLanguageInput && !audioLangUserEdited) {
                audioLanguageInput.value = suggested.languageCode;
            }
        }
        if (audioTrackKindSelect) {
            audioTrackKindSelect.addEventListener('change', syncAudioTrackKindSuggestions);
            syncAudioTrackKindSuggestions();
        }
        if (openSubtitleUploadBtn && subtitleUploadDrawer) {
            openSubtitleUploadBtn.addEventListener('click', function () {
                hideAlert();
                setDubDrawerOpen(false);
                var willOpen = subtitleUploadDrawer.style.display === 'none';
                setSubtitleDrawerOpen(willOpen);
            });
        }
        if (cancelSubtitleUploadBtn && subtitleUploadDrawer) {
            cancelSubtitleUploadBtn.addEventListener('click', function () {
                setSubtitleDrawerOpen(false);
            });
        }
        if (openSimpleDubPickerBtn && simpleDubbedAudioPanel) {
            openSimpleDubPickerBtn.addEventListener('click', function () {
                hideAlert();
                setVideoDrawerOpen(false);
                var willOpen = simpleDubbedAudioPanel.style.display === 'none';
                setDubDrawerOpen(willOpen);
                if (willOpen && localFirstEnabled) {
                    loadLocalFirstCandidates({ force: false, silent: true });
                }
            });
        }
        if (cancelSimpleDubBtn && simpleDubbedAudioPanel) {
            cancelSimpleDubBtn.addEventListener('click', function () {
                setDubDrawerOpen(false);
            });
        }
        document.addEventListener('keydown', function (e) {
            if (!e || e.key !== 'Escape') return;
            if (simpleVideoWorkflowPanel && simpleVideoWorkflowPanel.style.display !== 'none') {
                setVideoDrawerOpen(false);
                if (openSimpleVideoPickerBtn && typeof openSimpleVideoPickerBtn.focus === 'function') {
                    openSimpleVideoPickerBtn.focus();
                }
            } else if (simpleDubbedAudioPanel && simpleDubbedAudioPanel.style.display !== 'none') {
                setDubDrawerOpen(false);
                if (openSimpleDubPickerBtn && typeof openSimpleDubPickerBtn.focus === 'function') {
                    openSimpleDubPickerBtn.focus();
                }
            } else if (subtitleUploadDrawer && subtitleUploadDrawer.style.display !== 'none') {
                setSubtitleDrawerOpen(false);
                if (openSubtitleUploadBtn && typeof openSubtitleUploadBtn.focus === 'function') {
                    openSubtitleUploadBtn.focus();
                }
            }
        });
        if (simpleRetryPackagingBtn) {
            simpleRetryPackagingBtn.addEventListener('click', function () {
                var hasReadyVideoPkg = !!(state.lastStatus && state.lastStatus.videoOnlyReady);
                if (incrementalRenditionsEnabled
                        && !hasReadyVideoPkg
                        && root
                        && root.ScreenAdminIncrementalHlsInstance
                        && typeof root.ScreenAdminIncrementalHlsInstance.focusOrRetryInitial === 'function') {
                    root.ScreenAdminIncrementalHlsInstance.focusOrRetryInitial();
                    return;
                }
                requestHybridPackaging();
            });
        }
        if (simpleVideoIngestForm) {
            simpleVideoIngestForm.addEventListener('submit', function (e) {
                e.preventDefault();
                var relPath = simpleVideoSelect ? simpleVideoSelect.value.trim() : '';
                var optionalDubPath = simpleOptionalDubSelect ? simpleOptionalDubSelect.value.trim() : '';
                var selectedRenditions = null;
                if (simpleRenditionController) {
                    selectedRenditions = simpleRenditionController.getSelectedTiers();
                    if (!selectedRenditions || selectedRenditions.length === 0) {
                        showAlert('error', 'Vui lòng chọn ít nhất 1 mức chất lượng video.');
                        return;
                    }
                }
                var selectedProfile = simpleEncodingProfileSelect ? simpleEncodingProfileSelect.value : null;
                var intentSig = [
                    relPath,
                    optionalDubPath || '',
                    selectedProfile || '',
                    Array.isArray(selectedRenditions) ? selectedRenditions.join(',') : ''
                ].join('|');
                if (!simpleInitialIdempotencyKey || simpleInitialSignature !== intentSig) {
                    simpleInitialSignature = intentSig;
                    simpleInitialIdempotencyKey = (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function')
                        ? ('init-' + crypto.randomUUID())
                        : ('init-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10));
                }
                submitLocalFirstVideoIngest({
                    relativePath: relPath,
                    dubbedAudioRelativePath: optionalDubPath || null,
                    requestedVideoRenditions: selectedRenditions,
                    encodingProfile: selectedProfile || null,
                    idempotencyKey: incrementalRenditionsEnabled ? simpleInitialIdempotencyKey : null,
                    extractEmbeddedOriginalAudio: true,
                    enqueueHybridPackaging: true,
                    submitBtn: simpleSaveAndProcessBtn,
                    busyLabel: 'Đang kiểm tra video...',
                    idleLabel: 'Bắt đầu xử lý',
                    missingPathMessage: 'Vui lòng chọn tệp video gốc (.mp4) trước khi lưu.',
                    defaultSuccessMessage: 'Đã lưu video và bắt đầu xử lý tự động.'
                });
            });
        }
        if (simpleDubbedAudioForm) {
            simpleDubbedAudioForm.addEventListener('submit', function (e) {
                e.preventDefault();
                if (!localFirstEnabled || !localFirstApi || state.mutating || isArchivedReadOnly) return;
                var dubRelPath = simpleDubAudioSelect ? simpleDubAudioSelect.value.trim() : '';
                if (!dubRelPath) {
                    showAlert('error', 'Vui lòng chọn file âm thanh lồng tiếng trước khi lưu.');
                    return;
                }

                state.mutating = true;
                state.checking = true;
                if (simpleSaveDubBtn) {
                    simpleSaveDubBtn.disabled = true;
                    simpleSaveDubBtn.textContent = 'Đang kiểm tra âm thanh...';
                }
                hideAlert();
                renderStatusSummary();

                var headers = getCsrfHeaders();
                headers['Accept'] = 'application/json';
                headers['Content-Type'] = 'application/json';

                fetch(localFirstApi + '/add-dubbed-audio', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: headers,
                    body: JSON.stringify({
                        relativePath: dubRelPath
                    })
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        if (!resp.ok) {
                            state.checking = false;
                            var err = formatPackagingActionError(resp.status, data);
                            showAlert(err.level, err.message);
                            if (data && data.code === 'PARTIAL_INGEST_FAILURE') {
                                return refreshAll();
                            }
                            return;
                        }
                        setDubDrawerOpen(false);
                        if (simpleDubAudioSelect) simpleDubAudioSelect.value = '';
                        updateSimpleSelectedFileMeta(simpleDubAudioSelect, simpleSelectedDubMeta);

                        var trackName = (data && data.audioTrack && data.audioTrack.displayLabel)
                            ? data.audioTrack.displayLabel
                            : 'file lồng tiếng';
                        var level = 'success';
                        var msg = (data && data.reconciledExisting)
                            ? 'File lồng tiếng "' + trackName + '" đã tồn tại với cùng nội dung — hệ thống đã sử dụng lại bản ghi hiện có (không tạo trùng lặp) và đồng bộ trạng thái xử lý.'
                            : 'Đã thêm "' + trackName + '" ở chế độ riêng tư và đưa vào hàng đợi xử lý âm thanh.';
                        if (data && data.packagingNotice) {
                            level = 'warning';
                            msg = 'Đã lưu "' + trackName + '" ở chế độ riêng tư. ' + data.packagingNotice;
                        }
                        showAlert(level, msg);
                        state.checking = false;
                        state.pollAttempts = 0;
                        state.consecutivePollErrors = 0;
                        return refreshAll();
                    });
                }).catch(function () {
                    state.checking = false;
                    showAlert('warning', 'Mất kết nối hoặc chưa nhận được phản hồi từ máy chủ khi thêm file lồng tiếng. Hệ thống đã tự động đồng bộ lại trạng thái mới nhất; hãy kiểm tra trước khi thử lại (thử lại cùng tệp sẽ không tạo trùng lặp).');
                    return refreshAll();
                }).finally(function () {
                    state.mutating = false;
                    state.checking = false;
                    if (simpleSaveDubBtn) {
                        simpleSaveDubBtn.disabled = false;
                        simpleSaveDubBtn.textContent = 'Lưu và xử lý lồng tiếng';
                    }
                    renderStatusSummary();
                });
            });
        }
        if (probeLocalVideoBtn) {
            probeLocalVideoBtn.addEventListener('click', probeSelectedLocalVideo);
        }
        if (localFirstVideoForm) {
            localFirstVideoForm.addEventListener('submit', function (e) {
                e.preventDefault();
                var relPath = resolveSelectedLocalVideoPath();
                var extractAudio = !!(localFirstExtractAudioCheckbox && localFirstExtractAudioCheckbox.checked);
                var autoEnqueue = !!(localFirstAutoEnqueueCheckbox && localFirstAutoEnqueueCheckbox.checked);
                var origLang = localFirstOrigAudioLang ? localFirstOrigAudioLang.value.trim() : 'und';
                var origLabel = localFirstOrigAudioLabel ? localFirstOrigAudioLabel.value.trim() : 'Âm thanh gốc';
                submitLocalFirstVideoIngest({
                    relativePath: relPath,
                    extractEmbeddedOriginalAudio: extractAudio,
                    originalAudioLanguage: origLang || 'und',
                    originalAudioLabel: origLabel || 'Âm thanh gốc',
                    enqueueHybridPackaging: autoEnqueue,
                    submitBtn: ingestLocalVideoBtn,
                    extraDisableBtn: probeLocalVideoBtn,
                    missingPathMessage: 'Vui lòng chọn hoặc nhập đường dẫn tương đối của tệp MP4 nội bộ.',
                    defaultSuccessMessage: 'Đã gắn nguồn video Local-First (bản gốc giữ tại máy, không upload lên Cloud).'
                });
            });
        }

        function syncPrivateDefaultConstraint() {
            if (!audioAccessSelect || !audioDefaultCheckbox) return;
            var isPrivate = audioAccessSelect.value === 'PRIVATE';
            if (isPrivate) {
                audioDefaultCheckbox.checked = false;
                audioDefaultCheckbox.disabled = true;
                if (audioDefaultHint) audioDefaultHint.style.display = 'block';
            } else {
                audioDefaultCheckbox.disabled = false;
                if (audioDefaultHint) audioDefaultHint.style.display = 'none';
            }
        }

        if (audioModeUploadRadio) audioModeUploadRadio.addEventListener('change', syncAudioAttachModeUI);
        if (audioModeAssetRadio) audioModeAssetRadio.addEventListener('change', syncAudioAttachModeUI);
        if (audioModeLocalFirstRadio) audioModeLocalFirstRadio.addEventListener('change', syncAudioAttachModeUI);
        if (audioAccessSelect) audioAccessSelect.addEventListener('change', syncPrivateDefaultConstraint);
        syncAudioAttachModeUI();
        syncPrivateDefaultConstraint();

        if (audioForm) {
            audioForm.addEventListener('submit', function (e) {
                e.preventDefault();
                if (state.mutating) return;

                var isAsset = !!(audioModeAssetRadio && audioModeAssetRadio.checked);
                var isLocalFirstAudio = !!(audioModeLocalFirstRadio && audioModeLocalFirstRadio.checked);
                var isUpload = !isAsset && !isLocalFirstAudio;
                var trackKind = document.getElementById('hybridAudioTrackKind').value;
                var languageCode = document.getElementById('hybridAudioLanguageCode').value.trim();
                var displayLabel = document.getElementById('hybridAudioDisplayLabel').value.trim();
                var accessMode = audioAccessSelect ? audioAccessSelect.value : 'PUBLIC';
                var isDefault = !!(audioDefaultCheckbox && audioDefaultCheckbox.checked && accessMode !== 'PRIVATE');
                var displayOrder = parseInt(document.getElementById('hybridAudioDisplayOrder').value || '0', 10) || 0;

                if (!languageCode || !displayLabel) {
                    showAlert('error', 'Vui lòng nhập đầy đủ mã ngôn ngữ và tên hiển thị cho luồng âm thanh.');
                    return;
                }

                var fetchPromise;
                var headers = getCsrfHeaders();
                headers['Accept'] = 'application/json';

                if (isUpload) {
                    var fileInput = document.getElementById('hybridAudioFileInput');
                    var file = fileInput && fileInput.files ? fileInput.files[0] : null;
                    if (!file) {
                        showAlert('error', 'Vui lòng chọn tệp âm thanh (MP3, M4A, AAC, WAV, OGG, OPUS, FLAC hoặc WEBM).');
                        return;
                    }
                    if (file.size > 50 * 1024 * 1024) {
                        showAlert('error', 'Tệp âm thanh vượt quá giới hạn 50 MiB.');
                        return;
                    }
                    var formData = new FormData();
                    formData.append('file', file);
                    formData.append('trackKind', trackKind);
                    formData.append('languageCode', languageCode);
                    formData.append('displayLabel', displayLabel);
                    formData.append('accessMode', accessMode);
                    formData.append('isDefault', String(isDefault));
                    formData.append('displayOrder', String(displayOrder));

                    state.mutating = true;
                    if (audioSubmitBtn) audioSubmitBtn.disabled = true;
                    hideAlert();
                    fetchPromise = fetch(tracksApi + '/audio/upload', {
                        method: 'POST',
                        credentials: 'same-origin',
                        headers: headers,
                        body: formData
                    });
                } else if (isLocalFirstAudio) {
                    var localAudioPath = hybridAudioLocalPathInput ? hybridAudioLocalPathInput.value.trim() : '';
                    if (!localAudioPath && hybridAudioLocalSelect) {
                        localAudioPath = hybridAudioLocalSelect.value.trim();
                    }
                    if (!localAudioPath) {
                        showAlert('error', 'Vui lòng chọn hoặc nhập đường dẫn tương đối của tệp âm thanh Local-First.');
                        return;
                    }
                    headers['Content-Type'] = 'application/json';
                    state.mutating = true;
                    if (audioSubmitBtn) audioSubmitBtn.disabled = true;
                    hideAlert();
                    fetchPromise = fetch(localFirstApi + '/attach-audio', {
                        method: 'POST',
                        credentials: 'same-origin',
                        headers: headers,
                        body: JSON.stringify({
                            relativePath: localAudioPath,
                            trackKind: trackKind,
                            languageCode: languageCode,
                            displayLabel: displayLabel,
                            accessMode: accessMode,
                            isDefault: isDefault,
                            displayOrder: displayOrder,
                            enqueueHybridPackaging: false
                        })
                    });
                } else {
                    var assetInput = document.getElementById('hybridAudioAssetIdInput');
                    var assetId = assetInput ? assetInput.value.trim() : '';
                    if (!assetId) {
                        showAlert('error', 'Vui lòng nhập Media Asset ID (UUID) của tệp âm thanh.');
                        return;
                    }
                    headers['Content-Type'] = 'application/json';
                    state.mutating = true;
                    if (audioSubmitBtn) audioSubmitBtn.disabled = true;
                    hideAlert();
                    fetchPromise = fetch(tracksApi + '/audio', {
                        method: 'POST',
                        credentials: 'same-origin',
                        headers: headers,
                        body: JSON.stringify({
                            audioMediaAssetId: assetId,
                            trackKind: trackKind,
                            languageCode: languageCode,
                            displayLabel: displayLabel,
                            accessMode: accessMode,
                            isDefault: isDefault,
                            displayOrder: displayOrder
                        })
                    });
                }

                fetchPromise.then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        if (!resp.ok) {
                            var err = formatPackagingActionError(resp.status, data);
                            showAlert(err.level, err.message);
                            return;
                        }
                        audioForm.reset();
                        audioLangUserEdited = false;
                        syncAudioTrackKindSuggestions();
                        syncAudioAttachModeUI();
                        syncPrivateDefaultConstraint();
                        showAlert('success', 'Đã gắn luồng âm thanh mới ở trạng thái Bản nháp. Hãy xuất bản và đóng gói Hybrid HLS để đưa vào phát trực tuyến.');
                        return refreshAll();
                    });
                }).catch(function () {
                    showAlert('error', 'Lỗi mạng khi tải lên hoặc gắn luồng âm thanh.');
                }).finally(function () {
                    state.mutating = false;
                    if (audioSubmitBtn) audioSubmitBtn.disabled = false;
                    renderStatusSummary();
                });
            });
        }

        function handleManualRefreshClick() {
            hideAlert();
            state.pollAttempts = 0;
            state.consecutivePollErrors = 0;
            stopPolling('', false);
            refreshAll();
        }

        if (refreshBtn) {
            refreshBtn.addEventListener('click', handleManualRefreshClick);
        }
        if (simpleManualRefreshBtn) {
            simpleManualRefreshBtn.addEventListener('click', handleManualRefreshClick);
        }

        if (requestBtn) {
            requestBtn.addEventListener('click', requestHybridPackaging);
        }

        document.addEventListener('screen:admin-tab-changed', function (ev) {
            var tabKey = ev && ev.detail ? ev.detail.tabKey : null;
            if (tabKey === 'tracks' && !state.loadedOnce) {
                refreshAll({ tracksOnly: !hasVideo });
            } else if (tabKey === 'advanced' && !state.statusLoadedOnce) {
                refreshAll();
            }
        });

        document.addEventListener('visibilitychange', function () {
            if (document.hidden) {
                stopPolling('Tab đang ẩn — hệ thống vẫn tiếp tục xử lý nền; giao diện sẽ tự cập nhật lại khi bạn quay lại tab này.', false);
            } else if (!hasIncrementalCoordinator && (isPrimaryVisible || section.open) && state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus) && !state.featureDisabled) {
                state.consecutivePollErrors = 0;
                refreshAll({ isPoll: true, statusOnly: true });
            }
        });

        document.addEventListener('screen:replacement-cutover-committed', function (ev) {
            var detail = ev && ev.detail ? ev.detail : null;
            if (detail && detail.activeVideoMediaAssetId) {
                hasVideo = true;
                currentVideoAssetId = detail.activeVideoMediaAssetId;
                section.setAttribute('data-has-video', 'true');
                section.setAttribute('data-current-video-asset-id', currentVideoAssetId);
            }
            state.pollAttempts = 0;
            state.consecutivePollErrors = 0;
            stopPolling('', false);
            refreshAll();
        });

        var lastIncrementalJobActive = false;
        document.addEventListener('screen:incremental-hls-status-updated', function (ev) {
            var incStatus = ev && ev.detail ? ev.detail.status : null;
            var nowActive = !!(incStatus && incStatus.activeJob && isActiveJobStatus(incStatus.activeJob.status));
            if (lastIncrementalJobActive && !nowActive && !state.loading && !state.mutating) {
                refreshAll({ isPoll: true, statusOnly: false });
            }
            lastIncrementalJobActive = nowActive;
        });

        window.addEventListener('pagehide', function () {
            stopPolling('', false);
        });

        if (isPrimaryVisible) {
            if (hasVideo) {
                refreshAll();
            } else {
                renderStatusSummary();
                refreshAll({ tracksOnly: true });
            }
        } else if (section.open) {
            refreshAll();
        }
    }

    var exported = {
        POLL_SCHEDULE_MS: POLL_SCHEDULE_MS,
        MAX_POLL_ATTEMPTS: MAX_POLL_ATTEMPTS,
        computePollDelayMs: computePollDelayMs,
        isActiveJobStatus: isActiveJobStatus,
        formatJobStatusLabel: formatJobStatusLabel,
        resolveOverallPackagingDisplay: resolveOverallPackagingDisplay,
        resolveSimpleProcessingState: resolveSimpleProcessingState,
        resolveAudioReadinessBadge: resolveAudioReadinessBadge,
        formatSubtitlePublicationStatus: formatSubtitlePublicationStatus,
        formatSubtitleVisibilityLabel: formatSubtitleVisibilityLabel,
        formatLanguageLabel: formatLanguageLabel,
        formatDurationHuman: formatDurationHuman,
        resolveSuggestedAudioTrackDefaults: resolveSuggestedAudioTrackDefaults,
        formatPackagingActionError: formatPackagingActionError,
        formatFileSizeBytes: formatFileSizeBytes,
        formatProbeSummaryLines: formatProbeSummaryLines,
        sanitizeErrorText: sanitizeErrorText,
        findVisibleAdminVideoPlayer: findVisibleAdminVideoPlayer,
        buildAdminSubtitlePreviewUrl: buildAdminSubtitlePreviewUrl,
        initHybridHlsAdmin: initHybridHlsAdmin
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminHybridHls = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', initHybridHlsAdmin);
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
