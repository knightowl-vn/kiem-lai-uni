/**
 * Shared Pure Helpers & Accessible UI Components for CP06-E2:
 * - Source-aware HLS rendition selector (4K / 1080p / 720p, zero upscaling)
 * - Live concurrent encode + upload progress, EWMA ETA, per-tier pills, and stale-heartbeat detection
 * - Safe non-secret storage prefix copy helper (V1/V2)
 *
 * Security & Accessibility invariants:
 * - Zero innerHTML injection (strict textContent & createElement rendering)
 * - Never fabricates progress percentages or pre-encode ETA
 * - Never exposes credentials, signed URLs, or local absolute paths
 */
(function (root) {
    'use strict';

    var CANONICAL_TIERS = [
        { id: '2160p', label: '4K — Chất lượng cao nhất', shortLabel: '4K', minWidth: 3200, minHeight: 1600, lowMbps: 8.0, highMbps: 16.0, efficientLowMbps: 5.5, efficientHighMbps: 11.5 },
        { id: '1080p', label: '1080p — Phù hợp với điện thoại', shortLabel: '1080p', minWidth: 1600, minHeight: 800, lowMbps: 3.0, highMbps: 6.0, efficientLowMbps: 2.0, efficientHighMbps: 4.2 },
        { id: '720p', label: '720p — Dành cho mạng yếu', shortLabel: '720p', minWidth: 1200, minHeight: 600, lowMbps: 1.5, highMbps: 3.0, efficientLowMbps: 1.1, efficientHighMbps: 2.2 }
    ];

    var ENCODING_PROFILE_LABELS = {
        'efficient-h264-v1': 'H.264 — Tối ưu dung lượng',
        'compat-h264-v1': 'H.264 — Tiêu chuẩn'
    };

    var PHASE_LABELS = {
        PENDING: 'Đang chờ xử lý',
        QUEUED: 'Đang chờ xử lý',
        PROBING_SOURCE: 'Đang kiểm tra tệp nguồn',
        VERIFYING_EXISTING: 'Đang kiểm tra dữ liệu hiện có',
        VERIFYING_REMOTE: 'Đang kiểm tra dữ liệu hiện có',
        ENCODING_VIDEO: 'Đang mã hóa video',
        UPLOADING_VIDEO: 'Đang tải dữ liệu lên',
        VERIFYING_VIDEO: 'Đang xác minh gói HLS',
        PROCESSING_AUDIO: 'Đang xử lý âm thanh',
        ACTIVATING: 'Đang kích hoạt',
        FINALIZING: 'Đang kích hoạt',
        COMPLETED: 'Đã hoàn tất',
        SUCCEEDED: 'Hoàn thành',
        FAILED: 'Xử lý thất bại',
        CANCELLED: 'Đã hủy'
    };

    var DETAIL_STAGE_LABELS = {
        CHECKING_STORAGE: 'Đang kiểm tra kết nối lưu trữ R2',
        ENCODE_COMPLETE_AWAITING_UPLOAD: 'Đã mã hóa xong video, đang chờ tải lên R2',
        RETRYING_UPLOAD_FROM_CHECKPOINT: 'Đang thử tải lại lên R2 (không cần mã hóa lại)',
        UPLOAD_FAILED_CHECKPOINT_RETAINED: 'Tải lên thất bại — bản mã hóa đã xác minh được giữ tạm để thử lại'
    };

    var UNKNOWN_SIZE_MESSAGE = 'Dung lượng thực tế sẽ được cập nhật sau khi xử lý.';
    var FOUR_K_ONLY_COMPAT_WARNING = 'Lưu ý tương thích: Gói chỉ có 4K (2160p) có thể không phát được trên một số điện thoại hoặc trình duyệt không hỗ trợ giải mã H.264 4K. Nên chọn thêm 1080p nếu muốn tăng khả năng tương thích di động.';

    var SAFE_STORAGE_PREFIX_RE = /^(?:objects\/hls\/[a-z0-9/_-]+\/|hls\/[va]\/[A-Za-z0-9_-]{21}[AQgw]\/)$/;

    function computeSupportedTiersFromProbe(probe) {
        if (!probe || typeof probe !== 'object') {
            return {
                supported: ['2160p', '1080p', '720p'],
                defaultSelection: ['2160p', '1080p', '720p'],
                disabledReasons: {},
                warnings: [],
                sourceSummary: '',
                durationSeconds: null,
                probed: false
            };
        }
        var w = Number(probe.displayWidth || probe.width || 0);
        var h = Number(probe.displayHeight || probe.height || 0);
        var dur = Number(probe.durationSeconds || 0);
        var supported = [];
        var disabledReasons = {};
        var warnings = [];

        if (w > 0 && h > 0) {
            CANONICAL_TIERS.forEach(function (t) {
                if (w >= t.minWidth || h >= t.minHeight) {
                    supported.push(t.id);
                } else {
                    disabledReasons[t.id] = 'Nguồn ' + w + '×' + h + ' không đủ độ phân giải cho ' + t.label + ' (không nâng cấp ảo).';
                }
            });
        } else {
            supported = ['2160p', '1080p', '720p'];
        }

        if (w > 0 && h > 0 && supported.length === 0) {
            warnings.push('Video nguồn có độ phân giải ' + w + '×' + h + ' thấp hơn ngưỡng tối thiểu 720p.');
        }
        if (probe.hdrOr10Bit) {
            warnings.push('Video nguồn có thể là HDR/10-bit; worker hiện chỉ hỗ trợ SDR 8-bit.');
        }

        var resLabel = (w > 0 && h > 0) ? (w + '×' + h) : 'Không rõ độ phân giải';
        var durText = dur > 0 ? formatMediaClock(dur) : '';
        var fps = Number(probe.frameRate || probe.effectiveFps || 0);
        var fpsText = (isFinite(fps) && fps > 0)
            ? ((Math.abs(fps - Math.round(fps)) < 0.01 ? String(Math.round(fps)) : fps.toFixed(2)) + ' fps')
            : '';
        var audioText = (probe.hasAudio === false || probe.hasEmbeddedAudio === false)
            ? 'Không có âm thanh gốc'
            : 'Có âm thanh gốc';
        var summaryParts = ['Nguồn: ' + resLabel];
        if (fpsText) summaryParts.push(fpsText);
        if (durText) summaryParts.push('Thời lượng ' + durText);
        summaryParts.push(audioText);

        var recommended = computeRecommendedInitialSelection(supported);

        return {
            supported: supported,
            defaultSelection: supported.slice(),
            recommendedSelection: recommended,
            disabledReasons: disabledReasons,
            warnings: warnings,
            sourceSummary: summaryParts.join(' • '),
            durationSeconds: dur > 0 ? dur : null,
            frameRate: (isFinite(fps) && fps > 0) ? fps : null,
            probed: true
        };
    }

    function computeRecommendedInitialSelection(supportedTiers) {
        var norm = normalizeSelectedTiers(supportedTiers);
        if (norm.indexOf('2160p') >= 0 && norm.indexOf('1080p') >= 0) {
            return ['2160p', '1080p'];
        }
        return norm.slice();
    }

    function formatEncodingProfileLabel(profileId) {
        if (!profileId || typeof profileId !== 'string') {
            return ENCODING_PROFILE_LABELS['compat-h264-v1'];
        }
        var key = profileId.trim().toLowerCase();
        return ENCODING_PROFILE_LABELS[key] || profileId;
    }

    function isFourKOnlySelection(selectedTiers) {
        var norm = normalizeSelectedTiers(selectedTiers);
        return norm.length === 1 && norm[0] === '2160p';
    }

    function normalizeSelectedTiers(tiers) {
        if (!Array.isArray(tiers)) return [];
        var set = {};
        tiers.forEach(function (t) {
            if (typeof t === 'string') set[t.trim().toLowerCase()] = true;
        });
        var out = [];
        CANONICAL_TIERS.forEach(function (t) {
            if (set[t.id]) out.push(t.id);
        });
        return out;
    }

    function estimateOutputSizeRangeBytes(durationSeconds, selectedTiers, encodingProfile) {
        var norm = normalizeSelectedTiers(selectedTiers);
        if (typeof durationSeconds !== 'number' || !isFinite(durationSeconds) || durationSeconds <= 0 || norm.length === 0) {
            return null;
        }
        var useEfficient = typeof encodingProfile === 'string' && encodingProfile.trim().toLowerCase() === 'efficient-h264-v1';
        var lowMbps = 0.128; // audio baseline
        var highMbps = 0.16;
        CANONICAL_TIERS.forEach(function (t) {
            if (norm.indexOf(t.id) >= 0) {
                lowMbps += useEfficient ? t.efficientLowMbps : t.lowMbps;
                highMbps += useEfficient ? t.efficientHighMbps : t.highMbps;
            }
        });
        return {
            lowBytes: Math.round((lowMbps * 1000 * 1000 / 8) * durationSeconds),
            highBytes: Math.round((highMbps * 1000 * 1000 / 8) * durationSeconds)
        };
    }

    function formatBytesCompact(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return Math.round(bytes) + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
    }

    function formatMediaClock(seconds) {
        if (typeof seconds !== 'number' || !isFinite(seconds) || seconds < 0) return '—';
        var total = Math.floor(seconds);
        var hrs = Math.floor(total / 3600);
        var mins = Math.floor((total % 3600) / 60);
        var secs = total % 60;
        var pad = function (n) { return n < 10 ? '0' + n : String(n); };
        return hrs > 0 ? (hrs + ':' + pad(mins) + ':' + pad(secs)) : (pad(mins) + ':' + pad(secs));
    }

    function formatPhaseLabel(phase) {
        if (!phase) return 'Đang xử lý video HLS';
        var key = String(phase).toUpperCase();
        return PHASE_LABELS[key] || String(phase);
    }

    function formatDetailStageLabel(detailStage) {
        if (!detailStage) return '';
        var key = String(detailStage).toUpperCase();
        return DETAIL_STAGE_LABELS[key] || '';
    }

    var TIER_STATE_LABELS = {
        PENDING: 'Chờ xử lý',
        ENCODING: 'Đang mã hóa',
        UPLOADING: 'Đang tải lên',
        VERIFYING: 'Đang kiểm tra',
        DONE: 'Hoàn tất',
        FAILED: 'Thất bại',
        CANCELLED: 'Đã hủy'
    };

    function formatTierStateLabel(state) {
        if (!state) return 'Đang xử lý';
        var key = String(state).toUpperCase();
        return TIER_STATE_LABELS[key] || String(state);
    }

    function formatEtaVietnamese(etaSeconds) {
        if (typeof etaSeconds !== 'number' || !isFinite(etaSeconds) || etaSeconds < 0) {
            return 'Đang tính ước tính mã hóa video...';
        }
        if (etaSeconds < 45) {
            return 'Ước tính mã hóa video còn lại: dưới 1 phút';
        }
        var totalMins = Math.round(etaSeconds / 60);
        if (totalMins < 60) {
            return 'Ước tính mã hóa video còn lại: ~' + totalMins + ' phút';
        }
        var hrs = Math.floor(totalMins / 60);
        var remMins = totalMins % 60;
        return remMins > 0
            ? ('Ước tính mã hóa video còn lại: ~' + hrs + ' giờ ' + remMins + ' phút')
            : ('Ước tính mã hóa video còn lại: ~' + hrs + ' giờ');
    }

    function formatRenditionBadgeList(tiers) {
        var norm = normalizeSelectedTiers(tiers);
        if (norm.length === 0) return '';
        return norm.map(function (id) {
            return id === '2160p' ? '4K' : id;
        }).join(' / ');
    }

    function parseEpochMs(ts) {
        if (typeof ts === 'number' && isFinite(ts) && ts > 0) return ts;
        if (typeof ts === 'string' && ts.trim()) {
            var parsed = Date.parse(ts);
            if (isFinite(parsed)) return parsed;
        }
        return null;
    }

    function isHeartbeatStale(heartbeatOrUpdatedAt, nowEpochMs, thresholdMs) {
        var limit = typeof thresholdMs === 'number' && thresholdMs > 0 ? thresholdMs : 60000;
        var ts = parseEpochMs(heartbeatOrUpdatedAt);
        var now = typeof nowEpochMs === 'number' && isFinite(nowEpochMs) ? nowEpochMs : Date.now();
        if (ts === null) return false;
        return (now - ts) > limit;
    }

    function isSafeStoragePrefix(prefix) {
        if (typeof prefix !== 'string' || !prefix.trim()) return false;
        return SAFE_STORAGE_PREFIX_RE.test(prefix.trim());
    }

    /**
     * Renders live progress telemetry into standard CP06-E2 progress card DOM elements.
     * Strict textContent/createElement only (zero innerHTML).
     *
     * Truthfulness invariants (Corrective01 R2):
     * - Distinguishes measured video encodePercent from overallPercent (null while non-terminal).
     * - Labels ETA explicitly as video-encode remaining ETA, never overall job ETA.
     * - Renders observed per-tier segment counts only when non-null (spool mode); in batch mode
     *   shows tier phase state without fabricating segment counts.
     * - Distinguishes worker heartbeat freshness from video encode-progress freshness.
     */
    function isTerminalStoppedPhase(phase) {
        if (!phase) return false;
        var key = String(phase).toUpperCase();
        return key === 'FAILED' || key === 'CANCELLED';
    }

    function isTerminalCompletedPhase(phase) {
        if (!phase) return false;
        var key = String(phase).toUpperCase();
        return key === 'COMPLETED' || key === 'SUCCEEDED';
    }

    function renderProgressTelemetry(refs, progress, options) {
        if (!refs) return;
        var opts = options || {};
        var isActive = opts.active !== false;
        var fallbackMessage = opts.fallbackMessage || 'Đang xử lý video và âm thanh...';
        var nowMs = typeof opts.nowEpochMs === 'number' ? opts.nowEpochMs : Date.now();
        var heartbeatRef = opts.heartbeatAt || (progress && progress.updatedAtEpochMs) || null;
        var encodeProgressRef = (progress && progress.encodeProgressUpdatedAtEpochMs) || null;

        var phaseKey = (progress && progress.phase) ? String(progress.phase).toUpperCase() : '';
        var isStopped = isTerminalStoppedPhase(phaseKey) || (!isActive && !isTerminalCompletedPhase(phaseKey));
        var isCompleted = isTerminalCompletedPhase(phaseKey);

        var hasOverallPct = !isStopped && !!(progress && typeof progress.overallPercent === 'number'
                && isFinite(progress.overallPercent)
                && progress.overallPercent >= 0
                && progress.overallPercent <= 100);
        var hasEncodePct = !isStopped && !isCompleted && !!(progress && phaseKey === 'ENCODING_VIDEO'
                && typeof progress.encodePercent === 'number'
                && isFinite(progress.encodePercent)
                && progress.encodePercent >= 0
                && progress.encodePercent <= 100);
        var totalUploadBytes = (progress && typeof progress.uploadedBytes === 'number' && typeof progress.spoolPendingBytes === 'number')
                ? (progress.uploadedBytes + progress.spoolPendingBytes)
                : 0;
        var totalUploadFiles = (progress && typeof progress.uploadedFiles === 'number' && typeof progress.spoolPendingFiles === 'number')
                ? (progress.uploadedFiles + progress.spoolPendingFiles)
                : 0;
        var hasUploadPct = !isStopped && !isCompleted && phaseKey === 'UPLOADING_VIDEO'
                && totalUploadBytes > 0 && isFinite(totalUploadBytes);
        var uploadPct = hasUploadPct
                ? Math.max(0, Math.min(100, Math.round((progress.uploadedBytes / totalUploadBytes) * 100)))
                : null;
        var determinatePct = hasOverallPct
                ? Math.round(progress.overallPercent)
                : (hasEncodePct ? Math.round(progress.encodePercent) : (hasUploadPct ? uploadPct : null));

        if (refs.messageEl) {
            var detailStageLabel = (progress && progress.detailStage) ? formatDetailStageLabel(progress.detailStage) : '';
            if (progress && progress.phase) {
                var phaseTitle = formatPhaseLabel(progress.phase);
                if (isStopped) {
                    refs.messageEl.textContent = detailStageLabel ? (phaseTitle + ' — ' + detailStageLabel) : phaseTitle;
                } else if (detailStageLabel && (progress.detailStage === 'CHECKING_STORAGE'
                        || progress.detailStage === 'ENCODE_COMPLETE_AWAITING_UPLOAD'
                        || progress.detailStage === 'RETRYING_UPLOAD_FROM_CHECKPOINT')) {
                    refs.messageEl.textContent = hasUploadPct ? (detailStageLabel + ' — ' + uploadPct + '%') : detailStageLabel;
                } else if (hasOverallPct) {
                    refs.messageEl.textContent = phaseTitle + ' — ' + Math.round(progress.overallPercent) + '%';
                } else if (hasEncodePct) {
                    refs.messageEl.textContent = phaseTitle + ' — Mã hóa video: ' + Math.round(progress.encodePercent) + '%';
                } else if (hasUploadPct) {
                    refs.messageEl.textContent = phaseTitle + ' — ' + uploadPct + '%';
                } else if (isCompleted) {
                    refs.messageEl.textContent = phaseTitle;
                } else {
                    refs.messageEl.textContent = phaseTitle + '...';
                }
            } else {
                refs.messageEl.textContent = fallbackMessage;
            }
        }

        if (refs.trackEl) {
            if (isStopped) {
                refs.trackEl.style.display = 'none';
                if (typeof refs.trackEl.removeAttribute === 'function') {
                    refs.trackEl.removeAttribute('aria-valuenow');
                }
            } else {
                refs.trackEl.style.display = '';
                refs.trackEl.setAttribute('role', 'progressbar');
                refs.trackEl.setAttribute('aria-valuemin', '0');
                refs.trackEl.setAttribute('aria-valuemax', '100');
                if (hasOverallPct) {
                    refs.trackEl.setAttribute('aria-label', 'Tiến độ xử lý gói video');
                    refs.trackEl.setAttribute('aria-valuenow', String(determinatePct));
                } else if (hasEncodePct) {
                    refs.trackEl.setAttribute('aria-label', 'Tiến độ mã hóa video');
                    refs.trackEl.setAttribute('aria-valuenow', String(determinatePct));
                } else if (hasUploadPct) {
                    refs.trackEl.setAttribute('aria-label', 'Tiến độ tải dữ liệu lên R2');
                    refs.trackEl.setAttribute('aria-valuenow', String(determinatePct));
                } else {
                    refs.trackEl.setAttribute('aria-label', 'Đang xử lý video');
                    if (typeof refs.trackEl.removeAttribute === 'function') {
                        refs.trackEl.removeAttribute('aria-valuenow');
                    }
                }
            }
        }

        if (refs.barEl) {
            if (isStopped) {
                refs.barEl.classList.remove('is-determinate');
                refs.barEl.classList.add('is-stopped');
                refs.barEl.style.width = '0%';
            } else if (determinatePct !== null) {
                refs.barEl.classList.remove('is-stopped');
                refs.barEl.classList.add('is-determinate');
                refs.barEl.style.width = determinatePct + '%';
            } else if (isCompleted) {
                refs.barEl.classList.remove('is-stopped');
                refs.barEl.classList.add('is-determinate');
                refs.barEl.style.width = '100%';
            } else {
                refs.barEl.classList.remove('is-stopped');
                refs.barEl.classList.remove('is-determinate');
                refs.barEl.style.width = '';
            }
        }

        var heartbeatStale = isActive && isHeartbeatStale(heartbeatRef, nowMs, opts.staleThresholdMs || 60000);
        var encodeStale = isActive && !heartbeatStale
                && progress && progress.phase === 'ENCODING_VIDEO'
                && encodeProgressRef !== null
                && isHeartbeatStale(encodeProgressRef, nowMs, opts.encodeStaleThresholdMs || 30000);

        var docRef = opts.doc || (typeof document !== 'undefined' ? document : null);
        if (refs.metricsEl && docRef) {
            refs.metricsEl.replaceChildren();
            if (progress && isStopped) {
                var stoppedItems = [];
                if (progress.failedPhase) {
                    stoppedItems.push('Giai đoạn dừng: ' + formatPhaseLabel(progress.failedPhase));
                }
                if (progress.checkpointRetained) {
                    stoppedItems.push('Đã giữ tạm bản mã hóa cục bộ (sẵn sàng tải lại không mã hóa lại)');
                }
                stoppedItems.forEach(function (txt) {
                    var chip = docRef.createElement('span');
                    chip.className = 'hls-progress-metric-chip';
                    chip.textContent = txt;
                    refs.metricsEl.appendChild(chip);
                });
                refs.metricsEl.style.display = stoppedItems.length > 0 ? 'flex' : 'none';
            } else if (progress && !isStopped) {
                var items = [];
                if (progress.checkpointRetained && !isCompleted) {
                    items.push('Đã giữ tạm bản mã hóa cục bộ (sẵn sàng tải lại không mã hóa lại)');
                }
                if (typeof progress.encodedSeconds === 'number' && typeof progress.totalDurationSeconds === 'number' && progress.totalDurationSeconds > 0) {
                    var videoTimeText = 'Mã hóa video: ' + formatMediaClock(progress.encodedSeconds) + ' / ' + formatMediaClock(progress.totalDurationSeconds);
                    if (typeof progress.encodePercent === 'number' && isFinite(progress.encodePercent)) {
                        videoTimeText += ' (' + Math.round(progress.encodePercent) + '%)';
                    }
                    items.push(videoTimeText);
                }
                if (typeof progress.encodeSpeed === 'number' && progress.encodeSpeed > 0) {
                    var speedPart = 'Tốc độ mã hóa: ' + progress.encodeSpeed.toFixed(2) + 'x';
                    if (typeof progress.encodeFps === 'number' && progress.encodeFps > 0) {
                        speedPart += ' (' + Math.round(progress.encodeFps) + ' fps)';
                    }
                    items.push(speedPart);
                }
                if (phaseKey === 'ENCODING_VIDEO' && !encodeStale) {
                    items.push(formatEtaVietnamese(progress.etaSeconds));
                }
                if (hasUploadPct) {
                    var batchUp = 'Tải lên R2: ' + formatBytesCompact(progress.uploadedBytes) + ' / ' + formatBytesCompact(totalUploadBytes);
                    if (totalUploadFiles > 0) {
                        batchUp += ' (' + progress.uploadedFiles + '/' + totalUploadFiles + ' tệp)';
                    }
                    items.push(batchUp);
                } else if (typeof progress.uploadedFiles === 'number' && progress.uploadedFiles > 0) {
                    var upText = 'Đã tải lên: ' + progress.uploadedFiles + ' tệp';
                    if (typeof progress.uploadedBytes === 'number' && progress.uploadedBytes > 0) {
                        upText += ' (' + formatBytesCompact(progress.uploadedBytes) + ')';
                    }
                    items.push(upText);
                }
                if (!hasUploadPct && typeof progress.spoolPendingFiles === 'number' && progress.spoolPendingFiles > 0) {
                    items.push('Chờ tải (spool): ' + progress.spoolPendingFiles + ' tệp');
                }
                if (!hasUploadPct && typeof progress.inFlightUploads === 'number' && progress.inFlightUploads > 0) {
                    items.push('Đang tải song song: ' + progress.inFlightUploads);
                }
                items.forEach(function (txt) {
                    var chip = docRef.createElement('span');
                    chip.className = 'hls-progress-metric-chip';
                    chip.textContent = txt;
                    refs.metricsEl.appendChild(chip);
                });
                refs.metricsEl.style.display = items.length > 0 ? 'flex' : 'none';
            } else {
                refs.metricsEl.style.display = 'none';
            }
        }

        if (refs.tiersEl && docRef) {
            refs.tiersEl.replaceChildren();
            var tiers = (progress && Array.isArray(progress.tiers)) ? progress.tiers : [];
            if (tiers.length > 0) {
                tiers.forEach(function (t) {
                    if (!t || !t.id) return;
                    var pill = docRef.createElement('span');
                    pill.className = 'hls-tier-progress-pill';
                    var label = t.id === '2160p' ? '4K' : t.id;
                    var hasObservedSegs = typeof t.completedSegments === 'number' && isFinite(t.completedSegments);
                    var hasUploadedSegs = typeof t.uploadedSegments === 'number' && isFinite(t.uploadedSegments) && t.uploadedSegments > 0;
                    var detailText;
                    if (hasObservedSegs && hasUploadedSegs) {
                        detailText = t.completedSegments + ' đoạn đã hoàn tất • ' + t.uploadedSegments + ' đã tải';
                    } else if (hasObservedSegs) {
                        detailText = t.completedSegments + ' đoạn đã hoàn tất';
                    } else if (hasUploadedSegs) {
                        detailText = t.uploadedSegments + ' đoạn đã tải';
                    } else {
                        detailText = formatTierStateLabel(t.state);
                    }
                    pill.textContent = label + ': ' + detailText;
                    refs.tiersEl.appendChild(pill);
                });
                refs.tiersEl.style.display = 'flex';
            } else {
                refs.tiersEl.style.display = 'none';
            }
        }

        if (refs.staleEl) {
            if (heartbeatStale) {
                refs.staleEl.style.display = 'block';
                refs.staleEl.textContent = 'Chưa nhận tín hiệu heartbeat mới từ worker trong hơn 1 phút (chưa phải lỗi). Nhấn "Kiểm tra lại trạng thái" để đồng bộ.';
            } else if (encodeStale) {
                refs.staleEl.style.display = 'block';
                refs.staleEl.textContent = 'Worker vẫn gửi heartbeat bình thường, nhưng tiến độ mã hóa video chưa tăng gần đây — ước tính ETA tạm ẩn.';
            } else {
                refs.staleEl.style.display = 'none';
                refs.staleEl.textContent = '';
            }
        }
    }

    /**
     * Binds an accessible 3-checkbox HLS rendition selector inside a video ingest or staged replacement form.
     */
    function bindRenditionSelector(refs, options) {
        var opts = options || {};
        var checkboxes = refs.checkboxes || {};
        var recommend4kPlus1080p = !!opts.recommend4kPlus1080p;
        var currentProbeInfo = computeSupportedTiersFromProbe(null);
        var defaultSelection = recommend4kPlus1080p ? ['2160p', '1080p'] : ['2160p', '1080p', '720p'];

        function getActiveProfile() {
            if (refs.profileSelectEl && refs.profileSelectEl.value) {
                return refs.profileSelectEl.value;
            }
            if (typeof opts.getEncodingProfile === 'function') {
                return opts.getEncodingProfile();
            }
            return 'compat-h264-v1';
        }

        function getSelectedTiers() {
            var selected = [];
            CANONICAL_TIERS.forEach(function (t) {
                var cb = checkboxes[t.id];
                if (cb && cb.checked && !cb.disabled) {
                    selected.push(t.id);
                }
            });
            return selected;
        }

        function updateUi() {
            var selected = getSelectedTiers();
            var isEmpty = selected.length === 0;
            if (refs.errorEl) {
                if (isEmpty) {
                    refs.errorEl.style.display = 'block';
                    refs.errorEl.textContent = 'Vui lòng chọn ít nhất 1 mức chất lượng video.';
                } else {
                    refs.errorEl.style.display = 'none';
                    refs.errorEl.textContent = '';
                }
            }
            if (refs.compatNoticeEl) {
                if (isFourKOnlySelection(selected)) {
                    refs.compatNoticeEl.style.display = 'block';
                    refs.compatNoticeEl.textContent = FOUR_K_ONLY_COMPAT_WARNING;
                } else {
                    refs.compatNoticeEl.style.display = 'none';
                    refs.compatNoticeEl.textContent = '';
                }
            }
            if (refs.estimateEl) {
                var est = estimateOutputSizeRangeBytes(currentProbeInfo.durationSeconds, selected, getActiveProfile());
                if (est) {
                    refs.estimateEl.style.display = 'block';
                    refs.estimateEl.textContent = 'Dung lượng HLS ước lượng sơ bộ: '
                            + formatBytesCompact(est.lowBytes) + ' – ' + formatBytesCompact(est.highBytes)
                            + '. Thời gian mã hóa thực tế phụ thuộc CPU (ETA sẽ hiển thị sau khi worker bắt đầu).';
                } else if (selected.length > 0) {
                    refs.estimateEl.style.display = 'block';
                    refs.estimateEl.textContent = 'Đã chọn: ' + formatRenditionBadgeList(selected)
                            + '. ' + UNKNOWN_SIZE_MESSAGE;
                } else {
                    refs.estimateEl.style.display = 'none';
                    refs.estimateEl.textContent = '';
                }
            }
            if (typeof opts.onSelectionChange === 'function') {
                opts.onSelectionChange(selected, currentProbeInfo);
            }
        }

        function applyProbe(probe) {
            currentProbeInfo = computeSupportedTiersFromProbe(probe);
            defaultSelection = recommend4kPlus1080p
                    ? currentProbeInfo.recommendedSelection.slice()
                    : currentProbeInfo.defaultSelection.slice();
            CANONICAL_TIERS.forEach(function (t) {
                var cb = checkboxes[t.id];
                if (!cb) return;
                var isSupported = currentProbeInfo.supported.indexOf(t.id) >= 0;
                cb.disabled = !isSupported;
                cb.checked = isSupported && defaultSelection.indexOf(t.id) >= 0;
                var reason = currentProbeInfo.disabledReasons[t.id] || '';
                if (refs.reasonEls && refs.reasonEls[t.id]) {
                    refs.reasonEls[t.id].textContent = reason;
                    refs.reasonEls[t.id].style.display = reason ? 'block' : 'none';
                }
                if (cb.parentElement && cb.parentElement.classList) {
                    if (!isSupported) {
                        cb.parentElement.classList.add('is-disabled');
                    } else {
                        cb.parentElement.classList.remove('is-disabled');
                    }
                }
            });
            if (refs.sourceSummaryEl) {
                if (currentProbeInfo.sourceSummary) {
                    refs.sourceSummaryEl.style.display = 'block';
                    refs.sourceSummaryEl.textContent = currentProbeInfo.sourceSummary;
                } else {
                    refs.sourceSummaryEl.style.display = 'none';
                    refs.sourceSummaryEl.textContent = '';
                }
            }
            if (refs.warningEl) {
                if (currentProbeInfo.warnings.length > 0) {
                    refs.warningEl.style.display = 'block';
                    refs.warningEl.textContent = currentProbeInfo.warnings.join(' ');
                } else {
                    refs.warningEl.style.display = 'none';
                    refs.warningEl.textContent = '';
                }
            }
            updateUi();
        }

        function resetDefaults() {
            CANONICAL_TIERS.forEach(function (t) {
                var cb = checkboxes[t.id];
                if (!cb || cb.disabled) return;
                cb.checked = defaultSelection.indexOf(t.id) >= 0;
            });
            updateUi();
        }

        CANONICAL_TIERS.forEach(function (t) {
            var cb = checkboxes[t.id];
            if (cb && typeof cb.addEventListener === 'function') {
                cb.addEventListener('change', updateUi);
            }
        });
        if (refs.profileSelectEl && typeof refs.profileSelectEl.addEventListener === 'function') {
            refs.profileSelectEl.addEventListener('change', updateUi);
        }
        if (refs.resetBtn && typeof refs.resetBtn.addEventListener === 'function') {
            refs.resetBtn.addEventListener('click', resetDefaults);
        }

        updateUi();

        return {
            applyProbe: applyProbe,
            resetDefaults: resetDefaults,
            getSelectedTiers: getSelectedTiers,
            isValid: function () { return getSelectedTiers().length > 0; }
        };
    }

    function createCopyPrefixElement(prefixText) {
        if (!isSafeStoragePrefix(prefixText)) return null;
        var clean = prefixText.trim();
        var wrap = document.createElement('div');
        wrap.className = 'hls-prefix-copy-row';

        var code = document.createElement('code');
        code.className = 'hls-prefix-code';
        code.textContent = clean;

        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'admin-secondary-button hls-btn-sm hls-copy-prefix-btn';
        btn.textContent = 'Sao chép prefix';
        btn.addEventListener('click', function () {
            if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
                navigator.clipboard.writeText(clean).then(function () {
                    btn.textContent = 'Đã sao chép';
                    setTimeout(function () { btn.textContent = 'Sao chép prefix'; }, 1800);
                }).catch(function () {
                    btn.textContent = 'Không thể sao chép';
                });
            } else {
                btn.textContent = 'Đã chọn';
            }
        });

        wrap.appendChild(code);
        wrap.appendChild(btn);
        return wrap;
    }

    var exported = {
        CANONICAL_TIERS: CANONICAL_TIERS,
        ENCODING_PROFILE_LABELS: ENCODING_PROFILE_LABELS,
        PHASE_LABELS: PHASE_LABELS,
        DETAIL_STAGE_LABELS: DETAIL_STAGE_LABELS,
        UNKNOWN_SIZE_MESSAGE: UNKNOWN_SIZE_MESSAGE,
        FOUR_K_ONLY_COMPAT_WARNING: FOUR_K_ONLY_COMPAT_WARNING,
        computeSupportedTiersFromProbe: computeSupportedTiersFromProbe,
        computeRecommendedInitialSelection: computeRecommendedInitialSelection,
        formatEncodingProfileLabel: formatEncodingProfileLabel,
        isFourKOnlySelection: isFourKOnlySelection,
        normalizeSelectedTiers: normalizeSelectedTiers,
        estimateOutputSizeRangeBytes: estimateOutputSizeRangeBytes,
        formatBytesCompact: formatBytesCompact,
        formatMediaClock: formatMediaClock,
        formatPhaseLabel: formatPhaseLabel,
        formatDetailStageLabel: formatDetailStageLabel,
        formatEtaVietnamese: formatEtaVietnamese,
        formatRenditionBadgeList: formatRenditionBadgeList,
        isHeartbeatStale: isHeartbeatStale,
        isSafeStoragePrefix: isSafeStoragePrefix,
        isTerminalStoppedPhase: isTerminalStoppedPhase,
        isTerminalCompletedPhase: isTerminalCompletedPhase,
        renderProgressTelemetry: renderProgressTelemetry,
        bindRenditionSelector: bindRenditionSelector,
        createCopyPrefixElement: createCopyPrefixElement
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    }
    if (root) {
        root.ScreenAdminHlsProgress = exported;
    }
})(typeof window !== 'undefined' ? window : globalThis);
