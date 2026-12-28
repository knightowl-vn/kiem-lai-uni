/**
 * Central Media Operations Queue ("Hàng đợi xử lý media") UI Controller (Phase D).
 *
 * Performance & Security Invariants:
 * - Strict textContent/createElement rendering (zero innerHTML).
 * - Consolidated polling strictly for the visible page when activeCount > 0 || waitingCount > 0.
 * - Automatically pauses on document.hidden and STOPS polling completely when queue is idle.
 * - CSRF token attached on cancel / retry POST actions.
 */
(function (root) {
    'use strict';

    var POLL_SCHEDULE_MS = [5000, 8000, 12000, 15000];
    var MAX_CONSECUTIVE_ERRORS = 4;

    var WORKER_LABELS = {
        ONLINE: { text: '✓ Đang hoạt động', cls: 'hls-badge hls-badge-success' },
        STALE: { text: '! Tín hiệu chậm', cls: 'hls-badge hls-badge-warning' },
        OFFLINE: { text: '○ Ngoại tuyến', cls: 'hls-badge hls-badge-muted' },
        HALTED: { text: '✕ Đã dừng an toàn', cls: 'hls-badge hls-badge-danger' }
    };

    var STORAGE_LABELS = {
        HEALTHY: { text: '✓ Bình thường', cls: 'hls-badge hls-badge-success' },
        DEGRADED_OPEN: { text: '! Tạm ngắt bảo vệ R2', cls: 'hls-badge hls-badge-danger' },
        UNKNOWN: { text: '○ Chưa có sự cố', cls: 'hls-badge hls-badge-neutral' }
    };

    var STATUS_META = {
        LEASED: { label: '↻ Đang xử lý', cls: 'hls-badge hls-badge-info' },
        PENDING: { label: '○ Đang chờ', cls: 'hls-badge hls-badge-neutral' },
        SUCCEEDED: { label: '✓ Hoàn thành', cls: 'hls-badge hls-badge-success' },
        FAILED: { label: '! Thất bại', cls: 'hls-badge hls-badge-danger' },
        CANCELLED: { label: '— Đã hủy', cls: 'hls-badge hls-badge-muted' }
    };

    var OPERATION_KIND_LABELS = {
        INITIAL_PUBLICATION: 'Xuất bản mới',
        INCREMENTAL_ADD: 'Bổ sung chất lượng',
        DELIVERY_RECOVERY: 'Đóng gói lại',
        STAGED_REPLACEMENT: 'Thay thế video'
    };

    function formatTiers(tiers) {
        if (!Array.isArray(tiers) || tiers.length === 0) return '—';
        return tiers.map(function (t) { return t === '2160p' ? '4K' : t; }).join(' + ');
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

    function sanitizeText(raw) {
        if (!raw || typeof raw !== 'string') return '';
        var clean = raw
            .replace(/[A-Za-z]:\\[^\s"'<>|]+/g, '[local-media]')
            .replace(/(?<![A-Za-z0-9._-])\/(?:[A-Za-z0-9._-]+\/){2,}[^\s"'<>|]*/g, '[local-media]')
            .replace(/\s+/g, ' ')
            .trim();
        return clean.length > 220 ? (clean.slice(0, 217) + '...') : clean;
    }

    function shouldKeepPolling(summary) {
        if (!summary) return false;
        return (Number(summary.activeCount) || 0) > 0 || (Number(summary.waitingCount) || 0) > 0;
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

        var apiBase = host.getAttribute('data-api-base') || '/admin/screen/media-operations/api/jobs';
        var alertBox = doc.getElementById('opsAlert');
        var workerBadge = doc.getElementById('opsWorkerBadge');
        var workerMeta = doc.getElementById('opsWorkerMeta');
        var activeCountEl = doc.getElementById('opsActiveCount');
        var waitingCountEl = doc.getElementById('opsWaitingCount');
        var failedCountEl = doc.getElementById('opsFailedCount');
        var completedCountEl = doc.getElementById('opsCompletedCount');
        var storageBadge = doc.getElementById('opsStorageBadge');
        var storageMeta = doc.getElementById('opsStorageMeta');
        var pollingNote = doc.getElementById('opsPollingNote');
        var tableBody = doc.getElementById('opsTableBody');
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
            loading: false,
            mutating: false,
            pollTimerId: null,
            pollAttempts: 0,
            consecutiveErrors: 0,
            requestSeq: 0,
            latestAppliedSeq: 0,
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
                alertBox.style.display = 'none';
                alertBox.textContent = '';
                return;
            }
            alertBox.className = 'hls-alert hls-alert-' + (level || 'info');
            alertBox.textContent = msg;
            alertBox.style.display = 'block';
        }

        function stopPolling(note) {
            if (state.pollTimerId !== null) {
                clearTimeoutFn(state.pollTimerId);
                state.pollTimerId = null;
            }
            if (pollingNote) {
                pollingNote.textContent = note || '';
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
                pollingNote.textContent = 'Đang theo dõi hàng đợi — tự động cập nhật sau ' + Math.round(delay / 1000) + ' giây.';
            }
            state.pollTimerId = setTimeoutFn(function () {
                state.pollTimerId = null;
                state.pollAttempts += 1;
                loadPage({ isPoll: true });
            }, delay);
        }

        function renderSummary(summary) {
            if (!summary) return;
            var wMeta = WORKER_LABELS[summary.workerHealthState] || WORKER_LABELS.OFFLINE;
            if (workerBadge) {
                workerBadge.className = wMeta.cls;
                workerBadge.textContent = wMeta.text;
            }
            if (workerMeta) {
                var wParts = ['Đồng thời: ' + (summary.workerConcurrency || 1)];
                if (summary.lastWorkerHeartbeatAt) {
                    wParts.push('Tín hiệu: ' + formatTime(summary.lastWorkerHeartbeatAt));
                }
                workerMeta.textContent = wParts.join(' • ');
            }
            if (activeCountEl) activeCountEl.textContent = String(summary.activeCount || 0);
            if (waitingCountEl) waitingCountEl.textContent = String(summary.waitingCount || 0);
            if (failedCountEl) failedCountEl.textContent = String(summary.failedCount || 0);
            if (completedCountEl) completedCountEl.textContent = String(summary.recentCompletedCount || 0);

            var sMeta = STORAGE_LABELS[summary.storageHealthState] || STORAGE_LABELS.UNKNOWN;
            if (storageBadge) {
                storageBadge.className = sMeta.cls;
                storageBadge.textContent = sMeta.text;
            }
            if (storageMeta) {
                storageMeta.textContent = summary.storageHealthReason
                    ? sanitizeText(summary.storageHealthReason)
                    : (summary.storageHealthState === 'HEALTHY' ? 'Sẵn sàng nhận tải lên' : 'Chưa ghi nhận lỗi R2');
            }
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
                emptyTd.style.padding = '20px';
                emptyTd.style.textAlign = 'center';
                emptyTd.textContent = 'Không có tác vụ xử lý media nào phù hợp bộ lọc hiện tại.';
                emptyTr.appendChild(emptyTd);
                tableBody.appendChild(emptyTr);
            } else {
                items.forEach(function (item) {
                    var tr = doc.createElement('tr');
                    tr.setAttribute('data-job-id', item.jobId || '');

                    // Col 1: Title / Episode
                    var tdEp = doc.createElement('td');
                    var titleDiv = doc.createElement('div');
                    titleDiv.style.fontWeight = '700';
                    titleDiv.textContent = item.titleName || 'Tài nguyên media';
                    tdEp.appendChild(titleDiv);
                    var epDiv = doc.createElement('div');
                    epDiv.className = 'hls-subtext';
                    var epLabel = item.entryTitle || ('Asset ' + String(item.assetId || '').slice(0, 8) + '…');
                    if (typeof item.episodeNumber === 'number') {
                        epLabel = 'Tập ' + item.episodeNumber + ' — ' + epLabel;
                    }
                    epDiv.textContent = epLabel;
                    tdEp.appendChild(epDiv);
                    tr.appendChild(tdEp);

                    // Col 2: Source & Request
                    var tdSrc = doc.createElement('td');
                    var kindSpan = doc.createElement('span');
                    kindSpan.className = 'hls-badge hls-badge-neutral';
                    kindSpan.textContent = OPERATION_KIND_LABELS[item.operationKind] || 'Xử lý HLS';
                    tdSrc.appendChild(kindSpan);

                    var qualDiv = doc.createElement('div');
                    qualDiv.style.marginTop = '4px';
                    qualDiv.style.fontWeight = '600';
                    qualDiv.textContent = formatTiers(item.requestedRenditions)
                        + (item.encodingProfile ? (' • ' + (progressUi ? progressUi.formatEncodingProfileLabel(item.encodingProfile) : item.encodingProfile)) : '');
                    tdSrc.appendChild(qualDiv);

                    if (item.sourceFilename) {
                        var fnDiv = doc.createElement('div');
                        fnDiv.className = 'hls-subtext';
                        fnDiv.textContent = item.sourceFilename;
                        tdSrc.appendChild(fnDiv);
                    }
                    tr.appendChild(tdSrc);

                    // Col 3: Status & Progress
                    var tdState = doc.createElement('td');
                    var stMeta = STATUS_META[item.status] || { label: item.status, cls: 'hls-badge hls-badge-neutral' };
                    var stBadge = doc.createElement('span');
                    stBadge.className = stMeta.cls;
                    stBadge.textContent = stMeta.label;
                    tdState.appendChild(stBadge);

                    var prog = item.progress || null;
                    var phaseDiv = doc.createElement('div');
                    phaseDiv.className = 'hls-subtext';
                    phaseDiv.style.marginTop = '4px';
                    if (item.status === 'LEASED' && prog) {
                        var phaseLabel = progressUi ? progressUi.formatPhaseLabel(prog.phase) : (prog.phase || 'Đang xử lý');
                        var pct = typeof prog.encodePercent === 'number' ? Math.round(prog.encodePercent)
                            : (typeof prog.overallPercent === 'number' ? Math.round(prog.overallPercent) : null);
                        phaseDiv.textContent = pct !== null ? (phaseLabel + ' (' + pct + '%)') : phaseLabel;
                        if (pct !== null) {
                            var miniTrack = doc.createElement('div');
                            miniTrack.className = 'media-ops-progress-mini';
                            var miniFill = doc.createElement('div');
                            miniFill.className = 'media-ops-progress-fill';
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
                        phaseDiv.textContent = item.nextAttemptAt
                            ? ('Dự kiến nhận việc từ ' + formatTime(item.nextAttemptAt))
                            : 'Đang chờ worker tiếp nhận';
                    } else if (item.status === 'FAILED') {
                        phaseDiv.textContent = item.checkpointRetained
                            ? 'Đã giữ tạm bản mã hóa cục bộ — có thể thử tải lên lại không cần mã hóa lại.'
                            : 'Chưa có bản mã hóa tạm có thể tái sử dụng.';
                    } else {
                        phaseDiv.textContent = item.completedAt ? ('Hoàn tất lúc ' + formatTime(item.completedAt)) : '';
                    }
                    if (phaseDiv.textContent) tdState.appendChild(phaseDiv);

                    if (item.status === 'FAILED' && item.lastError) {
                        var errDiv = doc.createElement('div');
                        errDiv.style.color = '#b91c1c';
                        errDiv.style.fontSize = '12px';
                        errDiv.style.marginTop = '4px';
                        errDiv.textContent = sanitizeText(item.lastError);
                        tdState.appendChild(errDiv);
                    }
                    tr.appendChild(tdState);

                    // Col 4: Duration & Attempts
                    var tdTime = doc.createElement('td');
                    var isActive = item.status === 'LEASED' || item.status === 'PENDING';
                    var durDiv = doc.createElement('div');
                    durDiv.textContent = 'Thời gian: ' + formatElapsed(item.createdAt, isActive ? null : (item.completedAt || item.updatedAt), Date.now());
                    tdTime.appendChild(durDiv);
                    var attDiv = doc.createElement('div');
                    attDiv.className = 'hls-subtext';
                    attDiv.textContent = 'Lần thử: ' + (item.attemptCount || 0) + '/' + (item.maxAttempts || 0) + ' • Tạo: ' + formatTime(item.createdAt);
                    tdTime.appendChild(attDiv);
                    tr.appendChild(tdTime);

                    // Col 5: Safe Actions
                    var tdAct = doc.createElement('td');
                    var actWrap = doc.createElement('div');
                    actWrap.className = 'media-ops-actions';

                    if (item.episodeAdminUrl) {
                        var openLink = doc.createElement('a');
                        openLink.className = 'admin-secondary-button hls-btn-sm';
                        openLink.setAttribute('href', item.episodeAdminUrl);
                        openLink.textContent = 'Mở tập';
                        actWrap.appendChild(openLink);
                    }
                    if (item.cancellable) {
                        var cancelBtn = doc.createElement('button');
                        cancelBtn.type = 'button';
                        cancelBtn.className = 'admin-secondary-button hls-btn-sm hls-btn-warn';
                        cancelBtn.textContent = 'Hủy';
                        cancelBtn.disabled = state.mutating;
                        cancelBtn.addEventListener('click', function () { cancelJob(item); });
                        actWrap.appendChild(cancelBtn);
                    }
                    if (item.retryEligible) {
                        var retryBtn = doc.createElement('button');
                        retryBtn.type = 'button';
                        retryBtn.className = 'admin-primary-button hls-btn-sm';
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
                    : ('Trang ' + (state.page + 1) + '/' + Math.max(1, totalPages) + ' • Tổng ' + total + ' tác vụ');
            }
            if (prevPageBtn) prevPageBtn.disabled = state.loading || state.page <= 0;
            if (nextPageBtn) nextPageBtn.disabled = state.loading || (state.page + 1) >= totalPages;
        }

        function loadPage(opts) {
            opts = opts || {};
            var isPoll = !!opts.isPoll;
            if (isPoll && (state.loading || state.mutating)) return Promise.resolve(state.data);
            var mySeq = ++state.requestSeq;
            if (!isPoll) state.loading = true;

            var qs = '?status=' + encodeURIComponent(state.statusFilter)
                + '&q=' + encodeURIComponent(state.query || '')
                + '&page=' + encodeURIComponent(String(state.page))
                + '&size=' + encodeURIComponent(String(state.size));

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
                    state.data = parsed;
                    renderSummary(parsed.summary);
                    renderTable(parsed);
                    if (shouldKeepPolling(parsed.summary)) {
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
        if (refreshBtn) {
            refreshBtn.addEventListener('click', function () {
                state.pollAttempts = 0;
                state.consecutiveErrors = 0;
                stopPolling('');
                loadPage({ isPoll: false });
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

        var onVisibility = function () {
            if (doc.hidden) {
                if (state.data && shouldKeepPolling(state.data.summary)) {
                    stopPolling('Tab đang ẩn — tạm dừng tự động làm mới.');
                } else {
                    stopPolling('');
                }
            } else if (state.data && shouldKeepPolling(state.data.summary)) {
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

        loadPage({ isPoll: false });

        return { state: state, loadPage: loadPage, cancelJob: cancelJob, retryJob: retryJob, destroy: destroy };
    }

    var exported = {
        shouldKeepPolling: shouldKeepPolling,
        formatTiers: formatTiers,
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
