/**
 * Admin Screen Bulk Episode Intake & Source Mapping UI Controller (Phase E).
 *
 * Security & UX Invariants:
 * - Zero innerHTML injection (strict textContent / createElement rendering).
 * - Filename parsing is advisory only; human preview & explicit confirmation are mandatory.
 * - Never triggers FFmpeg encoding during discovery or preview.
 * - Attaches CSRF header and stable per-batch idempotency key on submission.
 */
(function (root) {
    'use strict';

    function formatBytes(bytes) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return '—';
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
        return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
    }

    function formatTiers(tiers) {
        if (!Array.isArray(tiers) || tiers.length === 0) return '—';
        return tiers.map(function (t) { return t === '2160p' ? '4K' : t; }).join(' + ');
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

        var host = doc.getElementById('bulkIntakeRoot');
        if (!host || !fetchFn) return null;

        var apiBase = host.getAttribute('data-api-base') || '';
        var alertBox = doc.getElementById('bulkAlert');
        var reloadBtn = doc.getElementById('bulkReloadSourcesBtn');
        var defaultProfileSel = doc.getElementById('bulkDefaultProfile');
        var tier2160 = doc.getElementById('bulkTier2160p');
        var tier1080 = doc.getElementById('bulkTier1080p');
        var tier720 = doc.getElementById('bulkTier720p');
        var filterInput = doc.getElementById('bulkSourceFilterInput');
        var selectMatchedBtn = doc.getElementById('bulkSelectMatchedBtn');
        var clearSelectionBtn = doc.getElementById('bulkClearSelectionBtn');
        var mappingBody = doc.getElementById('bulkMappingBody');
        var previewBtn = doc.getElementById('bulkPreviewBtn');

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
            discovery: null,
            rows: [],
            filterText: '',
            lastPreview: null,
            pendingBatchKey: null,
            reviewedPayload: null,
            reviewedMappingVersion: null,
            mappingVersion: 0,
            previewSeq: 0,
            loading: false,
            submitting: false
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
            if (confirmSubmitBtn) confirmSubmitBtn.disabled = true;
            syncPreviewButton();
        }

        function syncPreviewButton() {
            if (!previewBtn) return;
            var selectedCount = state.rows.filter(function (r) { return r.selected; }).length;
            var hasTiers = getDefaultRenditions().length > 0;
            previewBtn.disabled = state.loading || state.submitting || selectedCount === 0 || !hasTiers;
            previewBtn.textContent = selectedCount > 0
                ? ('Xem trước & kiểm tra (' + selectedCount + ' tệp)')
                : 'Xem trước & kiểm tra ánh xạ';
        }

        function findEntryById(entryId) {
            if (!state.discovery || !Array.isArray(state.discovery.existingEntries)) return null;
            return state.discovery.existingEntries.find(function (e) { return e.entryId === entryId; }) || null;
        }

        function renderMappingTable() {
            if (!mappingBody) return;
            mappingBody.replaceChildren();
            var filter = (state.filterText || '').trim().toLowerCase();
            var visibleRows = state.rows.filter(function (r) {
                return !filter || r.relativePath.toLowerCase().indexOf(filter) >= 0;
            });

            if (visibleRows.length === 0) {
                var emptyTr = doc.createElement('tr');
                var emptyTd = doc.createElement('td');
                emptyTd.setAttribute('colspan', '5');
                emptyTd.className = 'hls-subtext';
                emptyTd.style.padding = '18px';
                emptyTd.style.textAlign = 'center';
                emptyTd.textContent = state.rows.length === 0
                    ? 'Chưa tìm thấy tệp MP4 nào trong thư mục nguồn cục bộ.'
                    : 'Không có tệp nguồn nào khớp bộ lọc.';
                emptyTr.appendChild(emptyTd);
                mappingBody.appendChild(emptyTr);
                syncPreviewButton();
                return;
            }

            var existingEntries = (state.discovery && Array.isArray(state.discovery.existingEntries))
                ? state.discovery.existingEntries
                : [];

            visibleRows.forEach(function (row) {
                var tr = doc.createElement('tr');
                tr.setAttribute('data-row-key', row.rowKey);

                // Col 1: Select checkbox
                var tdSel = doc.createElement('td');
                var cb = doc.createElement('input');
                cb.type = 'checkbox';
                cb.checked = !!row.selected;
                cb.setAttribute('aria-label', 'Chọn tệp ' + row.filename);
                cb.addEventListener('change', function () {
                    row.selected = cb.checked;
                    invalidatePreview();
                });
                tdSel.appendChild(cb);
                tr.appendChild(tdSel);

                // Col 2: Source file
                var tdFile = doc.createElement('td');
                var fnStrong = doc.createElement('strong');
                fnStrong.textContent = row.filename;
                tdFile.appendChild(fnStrong);
                var metaDiv = doc.createElement('div');
                metaDiv.className = 'hls-subtext';
                metaDiv.textContent = row.relativePath + ' • ' + formatBytes(row.sizeBytes);
                tdFile.appendChild(metaDiv);
                tr.appendChild(tdFile);

                // Col 3: Filename Suggestion
                var tdSug = doc.createElement('td');
                var confBadge = doc.createElement('span');
                confBadge.className = row.confidence === 'HIGH'
                    ? 'hls-badge hls-badge-success'
                    : (row.confidence === 'AMBIGUOUS' ? 'hls-badge hls-badge-warning' : 'hls-badge hls-badge-neutral');
                confBadge.textContent = row.confidence === 'HIGH'
                    ? 'Khớp rõ'
                    : (row.confidence === 'AMBIGUOUS' ? 'Cần chọn tay' : (row.confidence === 'LOW' ? 'Gợi ý yếu' : 'Chưa nhận diện'));
                tdSug.appendChild(confBadge);
                if (row.diagnosticNote) {
                    var noteDiv = doc.createElement('div');
                    noteDiv.className = 'hls-subtext';
                    noteDiv.style.marginTop = '4px';
                    noteDiv.textContent = row.diagnosticNote;
                    tdSug.appendChild(noteDiv);
                }
                tr.appendChild(tdSug);

                // Col 4: Authoritative target episode selector
                var tdTarget = doc.createElement('td');
                var modeSelect = doc.createElement('select');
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
                tdTarget.appendChild(modeSelect);

                var detailBox = doc.createElement('div');
                detailBox.style.marginTop = '6px';
                if (row.targetMode === 'CREATE_EPISODE') {
                    var numInput = doc.createElement('input');
                    numInput.type = 'number';
                    numInput.min = '1';
                    numInput.placeholder = 'Số tập';
                    numInput.style.width = '84px';
                    numInput.style.marginRight = '6px';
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
                    var titleInput = doc.createElement('input');
                    titleInput.type = 'text';
                    titleInput.placeholder = 'Tên tập (VD: Tập 2)';
                    titleInput.style.width = '160px';
                    titleInput.value = row.createEpisodeTitle || '';
                    titleInput.addEventListener('input', function () {
                        row.createEpisodeTitleEdited = true;
                        row.createEpisodeTitle = titleInput.value;
                        invalidatePreview();
                    });
                    detailBox.appendChild(numInput);
                    detailBox.appendChild(titleInput);
                } else {
                    var entrySel = doc.createElement('select');
                    entrySel.style.width = '100%';
                    var ph = doc.createElement('option');
                    ph.value = '';
                    ph.textContent = '-- Chọn tập phim hiện có --';
                    entrySel.appendChild(ph);
                    existingEntries.forEach(function (e) {
                        var opt = doc.createElement('option');
                        opt.value = e.entryId;
                        var lbl = (e.episodeNumber != null ? ('Tập ' + e.episodeNumber + ' — ') : '') + e.title;
                        if (e.status === 'PUBLISHED' && e.hasAttachedVideo) lbl += ' [Đã xuất bản]';
                        else if (e.status === 'ARCHIVED') lbl += ' [Đã lưu trữ]';
                        else if (e.hasAttachedVideo) lbl += ' [Nháp đã có video]';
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
                    detailBox.appendChild(entrySel);

                    var matched = row.targetEntryId ? findEntryById(row.targetEntryId) : null;
                    if (matched && matched.status === 'PUBLISHED' && matched.hasAttachedVideo) {
                        var replLbl = doc.createElement('label');
                        replLbl.style.display = 'flex';
                        replLbl.style.alignItems = 'center';
                        replLbl.style.gap = '6px';
                        replLbl.style.marginTop = '6px';
                        replLbl.style.color = '#9a3412';
                        replLbl.style.fontSize = '12px';
                        var replCb = doc.createElement('input');
                        replCb.type = 'checkbox';
                        replCb.checked = !!row.confirmStagedReplacement;
                        replCb.addEventListener('change', function () {
                            row.confirmStagedReplacement = replCb.checked;
                            invalidatePreview();
                        });
                        replLbl.appendChild(replCb);
                        var replTxt = doc.createElement('span');
                        replTxt.textContent = 'Xác nhận tạo bản thay thế có kiểm soát (giữ nguyên video đang phát)';
                        replLbl.appendChild(replTxt);
                        detailBox.appendChild(replLbl);
                    }
                }
                tdTarget.appendChild(detailBox);
                tr.appendChild(tdTarget);

                // Col 5: Per-row quality override
                var tdOv = doc.createElement('td');
                var ovSel = doc.createElement('select');
                ovSel.setAttribute('aria-label', 'Ghi đè chất lượng cho ' + row.filename);
                [
                    { v: '', l: 'Theo mặc định cả đợt' },
                    { v: '2160p', l: 'Chỉ 4K' },
                    { v: '2160p,1080p', l: '4K + 1080p' },
                    { v: '2160p,1080p,720p', l: '4K + 1080p + 720p' },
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
                });
                tdOv.appendChild(ovSel);
                tr.appendChild(tdOv);

                mappingBody.appendChild(tr);
            });
            syncPreviewButton();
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
                        showAlert('error', (data && data.message) || 'Không thể tải danh sách tệp nguồn cục bộ.');
                        return null;
                    }
                    state.discovery = data;
                    if (!data.localFirstEnabled) {
                        showAlert('warning', 'Tính năng nguồn cục bộ (Local-First) hiện đang tắt trên máy chủ.');
                    }
                    if (defaultProfileSel && data.defaultEncodingProfile) {
                        defaultProfileSel.value = data.defaultEncodingProfile;
                    }
                    state.rows = (Array.isArray(data.sources) ? data.sources : []).map(function (s, idx) {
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

        function runPreview() {
            var defaultProfile = defaultProfileSel ? defaultProfileSel.value : 'efficient-h264-v1';
            var defaultRenditions = getDefaultRenditions();
            if (defaultRenditions.length === 0) {
                showAlert('error', 'Vui lòng chọn ít nhất 1 mức chất lượng mặc định.');
                return Promise.resolve(null);
            }
            var batchKey = generateIdempotencyKey();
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
            previewSection.style.display = 'block';
            previewSummaryGrid.replaceChildren();
            [
                { l: 'Tổng tệp đã chọn', v: String(data.totalSelected || 0) },
                { l: 'Hợp lệ sẵn sàng', v: String(data.validCount || 0) },
                { l: 'Cần sửa / Mơ hồ', v: String(data.invalidOrAmbiguousCount || 0) },
                { l: 'Trùng lặp', v: String(data.duplicateCount || 0) },
                { l: 'Tập mới sẽ tạo', v: String(data.episodesToCreateCount || 0) },
                { l: 'Tổng dung lượng nguồn', v: formatBytes(data.totalEstimatedSourceBytes || 0) }
            ].forEach(function (card) {
                var box = doc.createElement('div');
                box.className = 'bulk-summary-box';
                var lbl = doc.createElement('div');
                lbl.className = 'bulk-summary-box-label';
                lbl.textContent = card.l;
                var val = doc.createElement('div');
                val.className = 'bulk-summary-box-val';
                val.textContent = card.v;
                box.appendChild(lbl);
                box.appendChild(val);
                previewSummaryGrid.appendChild(box);
            });

            previewBody.replaceChildren();
            (Array.isArray(data.rows) ? data.rows : []).forEach(function (r) {
                var tr = doc.createElement('tr');
                var td1 = doc.createElement('td');
                td1.textContent = r.relativePath || '—';
                var td2 = doc.createElement('td');
                td2.textContent = r.episodeTitle
                    ? (r.episodeNumber != null ? ('Tập ' + r.episodeNumber + ' — ' + r.episodeTitle) : r.episodeTitle)
                    : (r.episodeNumber != null ? ('Tập ' + r.episodeNumber) : '—');
                var td3 = doc.createElement('td');
                td3.textContent = formatTiers(r.effectiveRenditions) + ' • ' + (r.effectiveEncodingProfile || 'efficient-h264-v1');
                var td4 = doc.createElement('td');
                var badge = doc.createElement('span');
                badge.className = r.valid ? 'hls-badge hls-badge-success' : 'hls-badge hls-badge-danger';
                badge.textContent = r.valid ? '✓ Hợp lệ' : '! Không hợp lệ';
                td4.appendChild(badge);
                var msgDiv = doc.createElement('div');
                msgDiv.className = 'hls-subtext';
                msgDiv.style.marginTop = '4px';
                msgDiv.textContent = r.message || '';
                td4.appendChild(msgDiv);
                tr.appendChild(td1);
                tr.appendChild(td2);
                tr.appendChild(td3);
                tr.appendChild(td4);
                previewBody.appendChild(tr);
            });

            if (confirmSubmitBtn) {
                confirmSubmitBtn.disabled = state.submitting || (data.validCount || 0) === 0;
                confirmSubmitBtn.textContent = 'Thêm ' + (data.validCount || 0) + ' tập vào hàng đợi';
            }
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

            state.submitting = true;
            if (confirmSubmitBtn) confirmSubmitBtn.disabled = true;
            showAlert('', '');
            return fetchFn(apiBase + '/submit', {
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
                    renderSubmitResult(data);
                    return data;
                });
            }).catch(function () {
                showAlert('error', 'Lỗi mạng khi gửi đợt xử lý. Bạn có thể nhấn gửi lại an toàn (không tạo trùng tác vụ).');
                return null;
            }).finally(function () {
                state.submitting = false;
                if (confirmSubmitBtn && state.lastPreview && state.reviewedMappingVersion === state.mappingVersion) {
                    confirmSubmitBtn.disabled = (state.lastPreview.validCount || 0) === 0;
                }
            });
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
                var td1 = doc.createElement('td');
                td1.textContent = it.relativePath || '—';
                var td2 = doc.createElement('td');
                if (it.episodeAdminUrl) {
                    var a = doc.createElement('a');
                    a.setAttribute('href', it.episodeAdminUrl);
                    a.textContent = it.entryTitle || 'Mở tập';
                    td2.appendChild(a);
                } else {
                    td2.textContent = it.entryTitle || '—';
                }
                var td3 = doc.createElement('td');
                var badge = doc.createElement('span');
                var ok = it.status === 'ACCEPTED' || it.status === 'ALREADY_QUEUED';
                badge.className = ok ? 'hls-badge hls-badge-success' : 'hls-badge hls-badge-danger';
                var statusLabels = {
                    ACCEPTED: '✓ Đã thêm vào hàng đợi',
                    ALREADY_QUEUED: '✓ Đã có trong hàng đợi',
                    REPLACEMENT_CONFIRMATION_REQUIRED: '! Cần xác nhận thay thế',
                    VALIDATION_FAILED: '! Không hợp lệ',
                    SOURCE_UNAVAILABLE: '! Nguồn không khả dụng',
                    CONFLICTING_ACTIVE_JOB: '! Đang có tác vụ xử lý',
                    FAILED: '! Không thể gửi tác vụ'
                };
                badge.textContent = statusLabels[it.status] || ('! ' + it.status);
                td3.appendChild(badge);
                var td4 = doc.createElement('td');
                td4.textContent = it.message || '';
                tr.appendChild(td1);
                tr.appendChild(td2);
                tr.appendChild(td3);
                tr.appendChild(td4);
                resultBody.appendChild(tr);
            });
        }

        if (reloadBtn) reloadBtn.addEventListener('click', loadSources);
        if (filterInput) {
            filterInput.addEventListener('input', function () {
                state.filterText = filterInput.value || '';
                renderMappingTable();
            });
        }
        [defaultProfileSel, tier2160, tier1080, tier720].forEach(function (el) {
            if (el) el.addEventListener('change', invalidatePreview);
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

        loadSources();

        return { state: state, loadSources: loadSources, runPreview: runPreview, submitConfirmedBatch: submitConfirmedBatch };
    }

    var exported = {
        formatBytes: formatBytes,
        formatTiers: formatTiers,
        buildBatchPayload: buildBatchPayload,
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
