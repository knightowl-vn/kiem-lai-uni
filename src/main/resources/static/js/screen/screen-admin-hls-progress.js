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
        { id: '2160p', label: '4K (2160p)', shortLabel: '4K', minWidth: 3200, minHeight: 1600, lowMbps: 8.0, highMbps: 16.0 },
        { id: '1080p', label: 'Full HD (1080p)', shortLabel: '1080p', minWidth: 1600, minHeight: 800, lowMbps: 3.0, highMbps: 6.0 },
        { id: '720p', label: 'HD (720p)', shortLabel: '720p', minWidth: 1200, minHeight: 600, lowMbps: 1.5, highMbps: 3.0 }
    ];

    var PHASE_LABELS = {
        QUEUED: 'Đang chờ worker nhận lệnh',
        PROBING_SOURCE: 'Đang kiểm tra tệp nguồn',
        ENCODING_VIDEO: 'Đang mã hóa video HLS',
        UPLOADING_VIDEO: 'Đang tải tệp HLS lên bộ nhớ',
        VERIFYING_VIDEO: 'Đang kiểm tra toàn vẹn gói video',
        PROCESSING_AUDIO: 'Đang xử lý âm thanh',
        FINALIZING: 'Đang hoàn tất gói phát sóng',
        COMPLETED: 'Đã hoàn tất',
        FAILED: 'Xử lý thất bại',
        CANCELLED: 'Đã hủy'
    };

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
        var audioText = probe.hasAudio === false ? 'Không có âm thanh gốc' : 'Có âm thanh gốc';
        var summaryParts = ['Nguồn: ' + resLabel];
        if (durText) summaryParts.push('Thời lượng ' + durText);
        summaryParts.push(audioText);

        return {
            supported: supported,
            defaultSelection: supported.slice(),
            disabledReasons: disabledReasons,
            warnings: warnings,
            sourceSummary: summaryParts.join(' • '),
            durationSeconds: dur > 0 ? dur : null,
            probed: true
        };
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

    function estimateOutputSizeRangeBytes(durationSeconds, selectedTiers) {
        var norm = normalizeSelectedTiers(selectedTiers);
        if (typeof durationSeconds !== 'number' || !isFinite(durationSeconds) || durationSeconds <= 0 || norm.length === 0) {
            return null;
        }
        var lowMbps = 0.128; // audio baseline
        var highMbps = 0.16;
        CANONICAL_TIERS.forEach(function (t) {
            if (norm.indexOf(t.id) >= 0) {
                lowMbps += t.lowMbps;
                highMbps += t.highMbps;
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
    function renderProgressTelemetry(refs, progress, options) {
        if (!refs) return;
        var opts = options || {};
        var isActive = opts.active !== false;
        var fallbackMessage = opts.fallbackMessage || 'Đang xử lý video và âm thanh...';
        var nowMs = typeof opts.nowEpochMs === 'number' ? opts.nowEpochMs : Date.now();
        var heartbeatRef = opts.heartbeatAt || (progress && progress.updatedAtEpochMs) || null;
        var encodeProgressRef = (progress && progress.encodeProgressUpdatedAtEpochMs) || null;

        var hasOverallPct = !!(progress && typeof progress.overallPercent === 'number'
                && isFinite(progress.overallPercent)
                && progress.overallPercent >= 0
                && progress.overallPercent <= 100);
        var hasEncodePct = !!(progress && progress.phase === 'ENCODING_VIDEO'
                && typeof progress.encodePercent === 'number'
                && isFinite(progress.encodePercent)
                && progress.encodePercent >= 0
                && progress.encodePercent <= 100);
        var determinatePct = hasOverallPct
                ? Math.round(progress.overallPercent)
                : (hasEncodePct ? Math.round(progress.encodePercent) : null);

        if (refs.messageEl) {
            if (progress && progress.phase) {
                var phaseTitle = formatPhaseLabel(progress.phase);
                if (hasOverallPct) {
                    refs.messageEl.textContent = phaseTitle + ' — ' + Math.round(progress.overallPercent) + '%';
                } else if (hasEncodePct) {
                    refs.messageEl.textContent = phaseTitle + ' — Mã hóa video: ' + Math.round(progress.encodePercent) + '%';
                } else {
                    refs.messageEl.textContent = phaseTitle + '...';
                }
            } else {
                refs.messageEl.textContent = fallbackMessage;
            }
        }

        if (refs.trackEl) {
            refs.trackEl.setAttribute('role', 'progressbar');
            refs.trackEl.setAttribute('aria-valuemin', '0');
            refs.trackEl.setAttribute('aria-valuemax', '100');
            if (hasOverallPct) {
                refs.trackEl.setAttribute('aria-label', 'Tiến độ xử lý gói video');
                refs.trackEl.setAttribute('aria-valuenow', String(determinatePct));
            } else if (hasEncodePct) {
                refs.trackEl.setAttribute('aria-label', 'Tiến độ mã hóa video');
                refs.trackEl.setAttribute('aria-valuenow', String(determinatePct));
            } else {
                refs.trackEl.setAttribute('aria-label', 'Đang xử lý video');
                if (typeof refs.trackEl.removeAttribute === 'function') {
                    refs.trackEl.removeAttribute('aria-valuenow');
                }
            }
        }

        if (refs.barEl) {
            if (determinatePct !== null) {
                refs.barEl.classList.add('is-determinate');
                refs.barEl.style.width = determinatePct + '%';
            } else {
                refs.barEl.classList.remove('is-determinate');
                refs.barEl.style.width = '';
            }
        }

        if (refs.metricsEl) {
            refs.metricsEl.replaceChildren();
            if (progress) {
                var items = [];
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
                if (progress.phase === 'ENCODING_VIDEO') {
                    items.push(formatEtaVietnamese(progress.etaSeconds));
                }
                if (typeof progress.uploadedFiles === 'number' && progress.uploadedFiles > 0) {
                    var upText = 'Đã tải lên: ' + progress.uploadedFiles + ' tệp';
                    if (typeof progress.uploadedBytes === 'number' && progress.uploadedBytes > 0) {
                        upText += ' (' + formatBytesCompact(progress.uploadedBytes) + ')';
                    }
                    items.push(upText);
                }
                if (typeof progress.spoolPendingFiles === 'number' && progress.spoolPendingFiles > 0) {
                    items.push('Chờ tải (spool): ' + progress.spoolPendingFiles + ' tệp');
                }
                if (typeof progress.inFlightUploads === 'number' && progress.inFlightUploads > 0) {
                    items.push('Đang tải song song: ' + progress.inFlightUploads);
                }
                items.forEach(function (txt) {
                    var chip = document.createElement('span');
                    chip.className = 'hls-progress-metric-chip';
                    chip.textContent = txt;
                    refs.metricsEl.appendChild(chip);
                });
                refs.metricsEl.style.display = items.length > 0 ? 'flex' : 'none';
            } else {
                refs.metricsEl.style.display = 'none';
            }
        }

        if (refs.tiersEl) {
            refs.tiersEl.replaceChildren();
            var tiers = (progress && Array.isArray(progress.tiers)) ? progress.tiers : [];
            if (tiers.length > 0) {
                tiers.forEach(function (t) {
                    if (!t || !t.id) return;
                    var pill = document.createElement('span');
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
            var heartbeatStale = isActive && isHeartbeatStale(heartbeatRef, nowMs, opts.staleThresholdMs || 60000);
            var encodeStale = isActive && !heartbeatStale
                    && progress && progress.phase === 'ENCODING_VIDEO'
                    && encodeProgressRef !== null
                    && isHeartbeatStale(encodeProgressRef, nowMs, opts.encodeStaleThresholdMs || 30000);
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
        var currentProbeInfo = computeSupportedTiersFromProbe(null);
        var defaultSelection = ['2160p', '1080p', '720p'];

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
            if (refs.estimateEl) {
                var est = estimateOutputSizeRangeBytes(currentProbeInfo.durationSeconds, selected);
                if (est) {
                    refs.estimateEl.style.display = 'block';
                    refs.estimateEl.textContent = 'Dung lượng HLS ước lượng sơ bộ: '
                            + formatBytesCompact(est.lowBytes) + ' – ' + formatBytesCompact(est.highBytes)
                            + '. Thời gian mã hóa thực tế phụ thuộc CPU (ETA sẽ hiển thị sau khi worker bắt đầu).';
                } else if (selected.length > 0) {
                    refs.estimateEl.style.display = 'block';
                    refs.estimateEl.textContent = 'Đã chọn: ' + formatRenditionBadgeList(selected)
                            + '. Thời gian mã hóa (ETA) sẽ được tính sau khi worker bắt đầu xử lý.';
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
            defaultSelection = currentProbeInfo.defaultSelection.slice();
            CANONICAL_TIERS.forEach(function (t) {
                var cb = checkboxes[t.id];
                if (!cb) return;
                var isSupported = currentProbeInfo.supported.indexOf(t.id) >= 0;
                cb.disabled = !isSupported;
                cb.checked = isSupported;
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
        PHASE_LABELS: PHASE_LABELS,
        computeSupportedTiersFromProbe: computeSupportedTiersFromProbe,
        normalizeSelectedTiers: normalizeSelectedTiers,
        estimateOutputSizeRangeBytes: estimateOutputSizeRangeBytes,
        formatBytesCompact: formatBytesCompact,
        formatMediaClock: formatMediaClock,
        formatPhaseLabel: formatPhaseLabel,
        formatEtaVietnamese: formatEtaVietnamese,
        formatRenditionBadgeList: formatRenditionBadgeList,
        isHeartbeatStale: isHeartbeatStale,
        isSafeStoragePrefix: isSafeStoragePrefix,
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
