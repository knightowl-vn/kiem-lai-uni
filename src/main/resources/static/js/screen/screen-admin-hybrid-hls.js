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

    function formatPackagingActionError(httpStatus, payload) {
        var code = payload && payload.code ? payload.code : '';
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
                message: 'Tính năng chưa được bật (media.hls.hybrid.request.enabled=false). Vui lòng kiểm tra cấu hình máy chủ.'
            };
        }
        if (httpStatus === 409 || code === 'PACKAGING_MODE_CONFLICT') {
            return {
                disabled: false,
                level: 'warning',
                message: 'Đang có tác vụ đóng gói ở chế độ khác (LEGACY/HYBRID) đang hoạt động cho phiên bản video này. Vui lòng chờ tác vụ đó kết thúc trước khi gửi yêu cầu mới.'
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

    function initHybridHlsAdmin() {
        var section = document.getElementById('hybridTracksSection');
        if (!section) return;

        var tracksApi = section.getAttribute('data-tracks-api');
        if (!tracksApi) return;
        var hasVideo = section.getAttribute('data-has-video') === 'true';
        var currentVideoAssetId = section.getAttribute('data-current-video-asset-id') || '';
        var localFirstApi = section.getAttribute('data-local-first-api') || '';
        var localFirstEnabled = section.getAttribute('data-local-first-enabled') === 'true';

        // Elements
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
        var audioForm = document.getElementById('hybridAudioAttachForm');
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
            loading: false,
            mutating: false,
            featureDisabled: false,
            lastStatus: null,
            lastTracks: { audioTracks: [], subtitles: [] },
            pollTimerId: null,
            pollAttempts: 0,
            consecutivePollErrors: 0
        };

        function showAlert(level, message) {
            if (!alertBox) return;
            alertBox.style.display = 'block';
            alertBox.className = 'hls-alert hls-alert-' + level;
            alertBox.textContent = message;
        }

        function hideAlert() {
            if (!alertBox) return;
            alertBox.style.display = 'none';
            alertBox.textContent = '';
        }

        function stopPolling(reasonText) {
            if (state.pollTimerId !== null) {
                clearTimeout(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (pollingHint) {
                pollingHint.textContent = reasonText || '';
                pollingHint.style.display = reasonText ? 'inline' : 'none';
            }
        }

        function scheduleNextPoll() {
            if (state.pollTimerId !== null) return;
            if (document.hidden) {
                stopPolling('Tạm dừng cập nhật khi tab đang ẩn.');
                return;
            }
            if (state.pollAttempts >= MAX_POLL_ATTEMPTS) {
                stopPolling('Đã dừng tự động làm mới sau ' + MAX_POLL_ATTEMPTS + ' lần kiểm tra. Bấm "Làm mới" để kiểm tra lại.');
                return;
            }
            var delayMs = computePollDelayMs(state.pollAttempts);
            if (pollingHint) {
                pollingHint.textContent = 'Đang tự động cập nhật tiến trình sau ' + Math.round(delayMs / 1000) + ' giây...';
                pollingHint.style.display = 'inline';
            }
            state.pollTimerId = setTimeout(function () {
                state.pollTimerId = null;
                state.pollAttempts += 1;
                refreshAll({ isPoll: true });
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
                var active = !!(status && isActiveJobStatus(status.latestJobStatus));
                var missingVideo = !hasVideo && (!status || !status.videoMediaAssetId);
                requestBtn.disabled = state.mutating || state.featureDisabled || active || missingVideo;
                if (display.key === 'NEEDS_REPACKAGE' || display.key === 'FAILED' || display.key === 'CANCELLED') {
                    requestBtn.textContent = 'Đóng gói lại Hybrid HLS';
                } else if (active) {
                    requestBtn.textContent = status.latestJobStatus === 'PENDING' ? 'Đang chờ đóng gói...' : 'Đang đóng gói...';
                } else {
                    requestBtn.textContent = 'Đóng gói Hybrid HLS';
                }
            }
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
                return;
            }
            if (audioEmptyState) audioEmptyState.style.display = 'none';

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

                // Col 5: Actions (Publish / Archive only — no visibility transition bypass)
                var tdActions = document.createElement('td');
                var actionWrap = document.createElement('div');
                actionWrap.className = 'hls-row-actions';

                if (track.publicationStatus !== 'PUBLISHED') {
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

                if (track.publicationStatus !== 'ARCHIVED') {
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
            if (!subtitleTableBody) return;
            subtitleTableBody.replaceChildren();
            var subs = Array.isArray(state.lastTracks.subtitles) ? state.lastTracks.subtitles : [];
            if (subs.length === 0) {
                if (subtitleEmptyState) subtitleEmptyState.style.display = 'block';
                return;
            }
            if (subtitleEmptyState) subtitleEmptyState.style.display = 'none';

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
                subLine.textContent = 'WebVTT • Ngôn ngữ: ' + (sub.languageCode || '—') + ' • Thứ tự: ' + sub.displayOrder;
                tdInfo.appendChild(subLine);
                tr.appendChild(tdInfo);

                var tdAccess = document.createElement('td');
                var accessBadge = document.createElement('span');
                accessBadge.className = 'hls-badge ' + (sub.accessMode === 'PRIVATE' ? 'hls-badge-warning' : 'hls-badge-neutral');
                accessBadge.textContent = sub.accessMode || 'PUBLIC';
                tdAccess.appendChild(accessBadge);
                tr.appendChild(tdAccess);

                var tdPub = document.createElement('td');
                var pubBadge = document.createElement('span');
                var pubCls = sub.publicationStatus === 'PUBLISHED'
                    ? 'hls-badge-success'
                    : (sub.publicationStatus === 'ARCHIVED' ? 'hls-badge-muted' : 'hls-badge-neutral');
                pubBadge.className = 'hls-badge ' + pubCls;
                pubBadge.textContent = PUB_STATUS_LABELS[sub.publicationStatus] || sub.publicationStatus;
                tdPub.appendChild(pubBadge);
                tr.appendChild(tdPub);

                var tdActions = document.createElement('td');
                var actionWrap = document.createElement('div');
                actionWrap.className = 'hls-row-actions';

                // Safe replacement file input + button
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
                    replaceSubtitleFile(sub.id, replacementFile);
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

                if (sub.accessMode === 'PUBLIC' && sub.subtitleMediaAssetId) {
                    var previewBtn = document.createElement('button');
                    previewBtn.type = 'button';
                    previewBtn.className = 'admin-secondary-button hls-btn-sm';
                    previewBtn.textContent = 'Xem thử';
                    previewBtn.addEventListener('click', function () {
                        previewPublicSubtitleOnAdminVideo(sub);
                    });
                    actionWrap.appendChild(previewBtn);
                }

                if (sub.publicationStatus !== 'PUBLISHED') {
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
                if (sub.publicationStatus !== 'ARCHIVED') {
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

        function refreshAll(options) {
            options = options || {};
            if (state.loading) return Promise.resolve();
            state.loading = true;
            if (refreshBtn) refreshBtn.disabled = true;

            var statusPromise = fetch(tracksApi + '/hybrid-packaging/status', {
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    return { ok: resp.ok, status: resp.status, data: data };
                });
            });

            var tracksPromise = options.statusOnly
                ? Promise.resolve({ ok: true, status: 200, data: state.lastTracks })
                : fetch(tracksApi, {
                    credentials: 'same-origin',
                    headers: { 'Accept': 'application/json' }
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        return { ok: resp.ok, status: resp.status, data: data };
                    });
                });

            return Promise.all([statusPromise, tracksPromise]).then(function (results) {
                var statusRes = results[0];
                var tracksRes = results[1];
                state.loadedOnce = true;

                if (statusRes.ok) {
                    state.lastStatus = statusRes.data;
                    state.consecutivePollErrors = 0;
                    if (!options.keepDisabledFlag) {
                        state.featureDisabled = false;
                    }
                } else if (statusRes.status === 503) {
                    state.featureDisabled = true;
                } else {
                    state.consecutivePollErrors += 1;
                    if (!options.isPoll) {
                        var err = formatPackagingActionError(statusRes.status, statusRes.data);
                        showAlert(err.level, err.message);
                    }
                }

                if (tracksRes.ok && tracksRes.data) {
                    state.lastTracks = tracksRes.data;
                } else if (!tracksRes.ok && !options.isPoll) {
                    var tErr = formatPackagingActionError(tracksRes.status, tracksRes.data);
                    showAlert(tErr.level, 'Không thể tải danh sách track: ' + tErr.message);
                }

                renderStatusSummary();
                renderAudioTracks();
                renderSubtitles();

                if (state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus) && !state.featureDisabled) {
                    if (state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                        stopPolling('Tạm dừng tự động cập nhật do lỗi kết nối liên tiếp.');
                    } else {
                        scheduleNextPoll();
                    }
                } else {
                    stopPolling('');
                    state.pollAttempts = 0;
                }
            }).catch(function () {
                state.consecutivePollErrors += 1;
                if (options.isPoll && state.consecutivePollErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
                    stopPolling('Đã dừng tự động cập nhật do mất kết nối mạng.');
                } else if (!options.isPoll) {
                    showAlert('error', 'Không thể kết nối máy chủ để tải trạng thái Hybrid HLS.');
                }
            }).finally(function () {
                state.loading = false;
                if (refreshBtn) refreshBtn.disabled = false;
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
                renderAudioTracks();
                renderSubtitles();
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

        function previewPublicSubtitleOnAdminVideo(sub) {
            var player = document.getElementById('completedVideoPlayer');
            if (!player) {
                showAlert('warning', 'Chưa có trình phát video quản trị để xem thử phụ đề.');
                return;
            }
            var existing = player.querySelectorAll('track[data-admin-preview="true"]');
            existing.forEach(function (el) { el.remove(); });
            var trackEl = document.createElement('track');
            trackEl.setAttribute('data-admin-preview', 'true');
            trackEl.setAttribute('kind', 'subtitles');
            trackEl.setAttribute('srclang', sub.languageCode || 'vi');
            trackEl.setAttribute('label', (sub.displayLabel || 'Phụ đề') + ' (Xem thử)');
            trackEl.setAttribute('src', '/media/assets/' + encodeURIComponent(sub.subtitleMediaAssetId) + '/content?previewTs=' + Date.now());
            trackEl.setAttribute('default', '');
            player.appendChild(trackEl);
            if (player.textTracks && player.textTracks.length > 0) {
                for (var i = 0; i < player.textTracks.length; i++) {
                    player.textTracks[i].mode = (i === player.textTracks.length - 1) ? 'showing' : 'disabled';
                }
            }
            player.scrollIntoView({ behavior: 'smooth', block: 'center' });
            showAlert('info', 'Đã nạp phụ đề "' + (sub.displayLabel || '') + '" vào trình phát video phía trên để xem thử.');
        }

        function replaceSubtitleFile(subtitleId, file) {
            if (state.mutating) return;
            state.mutating = true;
            hideAlert();
            renderSubtitles();

            var headers = getCsrfHeaders();
            headers['Accept'] = 'application/json';
            var formData = new FormData();
            formData.append('file', file);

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

        function loadLocalFirstCandidates() {
            if (!localFirstEnabled || !localFirstApi || state.loading) return;
            if (refreshLocalSourcesBtn) refreshLocalSourcesBtn.disabled = true;
            hideAlert();
            fetch(localFirstApi + '/sources?kind=ALL', {
                credentials: 'same-origin',
                headers: { 'Accept': 'application/json' }
            }).then(function (resp) {
                return parseJsonSafely(resp).then(function (data) {
                    if (!resp.ok) {
                        var err = formatPackagingActionError(resp.status, data);
                        showAlert(err.level, err.message);
                        return;
                    }
                    var sources = (data && Array.isArray(data.sources)) ? data.sources : [];
                    if (localFirstVideoSelect) {
                        localFirstVideoSelect.replaceChildren();
                        var defOpt = document.createElement('option');
                        defOpt.value = '';
                        defOpt.textContent = '-- Chọn tệp MP4 nội bộ (' + sources.filter(function (s) { return s.mediaKind === 'VIDEO'; }).length + ' tệp) --';
                        localFirstVideoSelect.appendChild(defOpt);
                        sources.forEach(function (item) {
                            if (item.mediaKind === 'VIDEO') {
                                var opt = document.createElement('option');
                                opt.value = item.relativePath;
                                opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                                localFirstVideoSelect.appendChild(opt);
                            }
                        });
                    }
                    if (hybridAudioLocalSelect) {
                        hybridAudioLocalSelect.replaceChildren();
                        var defAudioOpt = document.createElement('option');
                        defAudioOpt.value = '';
                        defAudioOpt.textContent = '-- Chọn tệp âm thanh nội bộ (' + sources.length + ' tệp) --';
                        hybridAudioLocalSelect.appendChild(defAudioOpt);
                        sources.forEach(function (item) {
                            var opt = document.createElement('option');
                            opt.value = item.relativePath;
                            opt.textContent = item.relativePath + ' (' + formatFileSizeBytes(item.sizeBytes) + ')';
                            hybridAudioLocalSelect.appendChild(opt);
                        });
                    }
                    showAlert('info', 'Đã tải ' + sources.length + ' tệp hợp lệ trong thư mục Local-First.');
                });
            }).catch(function () {
                showAlert('error', 'Không thể kết nối máy chủ để liệt kê thư mục Local-First.');
            }).finally(function () {
                if (refreshLocalSourcesBtn) refreshLocalSourcesBtn.disabled = false;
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
            refreshLocalSourcesBtn.addEventListener('click', loadLocalFirstCandidates);
        }
        if (probeLocalVideoBtn) {
            probeLocalVideoBtn.addEventListener('click', probeSelectedLocalVideo);
        }
        if (localFirstVideoForm) {
            localFirstVideoForm.addEventListener('submit', function (e) {
                e.preventDefault();
                if (!localFirstEnabled || !localFirstApi || state.mutating) return;
                var relPath = resolveSelectedLocalVideoPath();
                if (!relPath) {
                    showAlert('error', 'Vui lòng chọn hoặc nhập đường dẫn tương đối của tệp MP4 nội bộ.');
                    return;
                }
                var replaceExisting = hasVideo && !!currentVideoAssetId;
                var extractAudio = !!(localFirstExtractAudioCheckbox && localFirstExtractAudioCheckbox.checked);
                var autoEnqueue = !!(localFirstAutoEnqueueCheckbox && localFirstAutoEnqueueCheckbox.checked);
                var origLang = localFirstOrigAudioLang ? localFirstOrigAudioLang.value.trim() : 'und';
                var origLabel = localFirstOrigAudioLabel ? localFirstOrigAudioLabel.value.trim() : 'Âm thanh gốc';

                state.mutating = true;
                if (probeLocalVideoBtn) probeLocalVideoBtn.disabled = true;
                if (ingestLocalVideoBtn) ingestLocalVideoBtn.disabled = true;
                hideAlert();

                var headers = getCsrfHeaders();
                headers['Accept'] = 'application/json';
                headers['Content-Type'] = 'application/json';

                fetch(localFirstApi + '/ingest-video', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: headers,
                    body: JSON.stringify({
                        relativePath: relPath,
                        replaceExisting: replaceExisting,
                        expectedCurrentVideoMediaAssetId: replaceExisting ? currentVideoAssetId : null,
                        extractEmbeddedOriginalAudio: extractAudio,
                        originalAudioLanguage: origLang || 'und',
                        originalAudioLabel: origLabel || 'Âm thanh gốc',
                        publishOriginalAudioTrack: true,
                        enqueueHybridPackaging: autoEnqueue
                    })
                }).then(function (resp) {
                    return parseJsonSafely(resp).then(function (data) {
                        if (!resp.ok) {
                            var err = formatPackagingActionError(resp.status, data);
                            showAlert(err.level, err.message);
                            return;
                        }
                        hasVideo = true;
                        if (data && data.videoMediaAssetId) {
                            currentVideoAssetId = data.videoMediaAssetId;
                            section.setAttribute('data-has-video', 'true');
                            section.setAttribute('data-current-video-asset-id', currentVideoAssetId);
                        }
                        if (data && data.probe) {
                            renderLocalProbeBox(data.probe);
                        }
                        var msg = 'Đã gắn nguồn video Local-First (bản gốc giữ tại máy, không upload lên Cloud).';
                        if (data && data.packagingNotice) {
                            msg += ' ' + data.packagingNotice;
                        } else if (data && data.packagingOutcome) {
                            msg += ' Đã đưa yêu cầu đóng gói Hybrid HLS vào hàng đợi.';
                        }
                        showAlert('success', msg);
                        state.pollAttempts = 0;
                        state.consecutivePollErrors = 0;
                        return refreshAll();
                    });
                }).catch(function () {
                    showAlert('error', 'Lỗi mạng khi gắn nguồn Local-First.');
                }).finally(function () {
                    state.mutating = false;
                    if (probeLocalVideoBtn) probeLocalVideoBtn.disabled = false;
                    if (ingestLocalVideoBtn) ingestLocalVideoBtn.disabled = false;
                    renderStatusSummary();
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
                        showAlert('error', 'Vui lòng chọn tệp âm thanh (MP3, M4A, AAC, WAV, OGG, FLAC hoặc WEBM).');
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

        if (refreshBtn) {
            refreshBtn.addEventListener('click', function () {
                hideAlert();
                state.pollAttempts = 0;
                state.consecutivePollErrors = 0;
                stopPolling('');
                refreshAll();
            });
        }

        if (requestBtn) {
            requestBtn.addEventListener('click', requestHybridPackaging);
        }

        section.addEventListener('toggle', function () {
            if (section.open && !state.loadedOnce) {
                refreshAll();
            } else if (!section.open) {
                stopPolling('');
            }
        });

        document.addEventListener('visibilitychange', function () {
            if (document.hidden) {
                stopPolling('Tạm dừng cập nhật khi tab đang ẩn.');
            } else if (section.open && state.lastStatus && isActiveJobStatus(state.lastStatus.latestJobStatus) && !state.featureDisabled) {
                state.consecutivePollErrors = 0;
                refreshAll({ isPoll: true });
            }
        });

        window.addEventListener('pagehide', function () {
            stopPolling('');
        });

        if (section.open) {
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
        resolveAudioReadinessBadge: resolveAudioReadinessBadge,
        formatPackagingActionError: formatPackagingActionError,
        formatFileSizeBytes: formatFileSizeBytes,
        formatProbeSummaryLines: formatProbeSummaryLines,
        sanitizeErrorText: sanitizeErrorText,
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
