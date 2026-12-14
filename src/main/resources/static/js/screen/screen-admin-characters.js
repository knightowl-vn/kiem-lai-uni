/**
 * Lazy-loaded Admin ScreenEntry Character Management Controller (MS08-K2).
 *
 * Design guarantees:
 * - Zero network calls during initial page render before the "Nhân vật" tab is first activated.
 * - Single-flight initial fetch + page-local cache reuse across tab switches (preserves unsaved edits).
 * - Bounded debounced/explicit Wiki character search (<= 20 results), stale-response fencing, duplicate UUID prevention.
 * - Client-side add/remove/reorder until explicit Save (PUT with opaque expectedStateToken + CSRF).
 * - Preserves existing stale Wiki associations (DRAFT_CHARACTER, ARCHIVED_CHARACTER, NON_CHARACTER, MISSING)
 *   and clearly distinguishes UNAVAILABLE diagnostics from MISSING articles.
 * - Preserves unsaved local edits on 409 conflict with explicit manual reload (never silently overwrites/resubmits).
 * - Renders all external Wiki text strictly via DOM textContent (never innerHTML).
 */
(function (root) {
    'use strict';

    var DEFAULT_MAX_CHARACTERS = 250;
    var DEFAULT_SEARCH_LIMIT = 20;
    var DEFAULT_SEARCH_DEBOUNCE_MS = 250;

    var DIAGNOSTIC_META = {
        ELIGIBLE: { label: 'Hợp lệ', badgeClass: 'hls-badge hls-badge-success' },
        DRAFT_CHARACTER: { label: 'Bản nháp Wiki', badgeClass: 'hls-badge hls-badge-warning' },
        ARCHIVED_CHARACTER: { label: 'Đã lưu trữ Wiki', badgeClass: 'hls-badge hls-badge-warning' },
        NON_CHARACTER: { label: 'Không còn là Nhân vật', badgeClass: 'hls-badge hls-badge-warning' },
        MISSING: { label: 'Không tìm thấy trên Wiki', badgeClass: 'hls-badge hls-badge-danger' },
        UNAVAILABLE: { label: 'Tạm không kiểm tra được', badgeClass: 'hls-badge hls-badge-muted' }
    };

    function getDiagnosticMeta(state) {
        return DIAGNOSTIC_META[state] || DIAGNOSTIC_META.UNAVAILABLE;
    }

    function cloneItem(item) {
        if (!item) return null;
        return {
            associationId: item.associationId || null,
            screenEntryId: item.screenEntryId || null,
            wikiArticleId: item.wikiArticleId,
            displayOrder: typeof item.displayOrder === 'number' ? item.displayOrder : 0,
            createdAt: item.createdAt || null,
            updatedAt: item.updatedAt || null,
            diagnosticState: item.diagnosticState || 'ELIGIBLE',
            eligible: item.eligible !== false && item.diagnosticState === 'ELIGIBLE',
            stale: Boolean(item.stale),
            unavailable: Boolean(item.unavailable) || item.diagnosticState === 'UNAVAILABLE',
            title: item.title != null ? String(item.title) : null,
            articleType: item.articleType != null ? String(item.articleType) : null,
            wikiStatus: item.wikiStatus != null ? String(item.wikiStatus) : null,
            canonicalUrl: item.canonicalUrl != null ? String(item.canonicalUrl) : null,
            coverMediaAssetId: item.coverMediaAssetId || null,
            displayCoverImageUrl: item.displayCoverImageUrl != null ? String(item.displayCoverImageUrl) : null,
            fallbackCoverImageUrl: item.fallbackCoverImageUrl != null ? String(item.fallbackCoverImageUrl) : null,
            coverPositionX: item.coverPositionX != null ? item.coverPositionX : null,
            coverPositionY: item.coverPositionY != null ? item.coverPositionY : null,
            coverObjectPosition: item.coverObjectPosition != null ? String(item.coverObjectPosition) : null,
            newlyAdded: Boolean(item.newlyAdded)
        };
    }

    function cloneItems(items) {
        if (!Array.isArray(items)) return [];
        return items.map(cloneItem).filter(Boolean);
    }

    function normalizeOrderedIds(items) {
        if (!Array.isArray(items)) return [];
        return items.map(function (it) { return it.wikiArticleId; });
    }

    function sameOrderedIds(a, b) {
        if (!Array.isArray(a) || !Array.isArray(b)) return false;
        if (a.length !== b.length) return false;
        for (var i = 0; i < a.length; i++) {
            if (a[i] !== b[i]) return false;
        }
        return true;
    }

    function buildDefaultCsrfHeaders(doc) {
        var headers = {};
        if (!doc || typeof doc.querySelector !== 'function') return headers;
        var tokenEl = doc.querySelector('meta[name="_csrf"]');
        var headerEl = doc.querySelector('meta[name="_csrf_header"]');
        var token = tokenEl && tokenEl.getAttribute('content');
        var headerName = headerEl && headerEl.getAttribute('content');
        if (token && headerName) {
            headers[headerName] = token;
        }
        return headers;
    }

    function extractInitials(title) {
        if (!title || !String(title).trim()) return '?';
        var words = String(title).trim().split(/\s+/);
        if (words.length === 1) return words[0].slice(0, 2).toUpperCase();
        return (words[0].charAt(0) + words[words.length - 1].charAt(0)).toUpperCase();
    }

    function shortUuid(id) {
        if (!id) return '';
        var s = String(id);
        return s.length > 13 ? s.slice(0, 8) + '…' + s.slice(-4) : s;
    }

    function parseJsonSafe(response) {
        if (!response || typeof response.json !== 'function') {
            return Promise.resolve(null);
        }
        return response.json().catch(function () { return null; });
    }

    function createPortraitElement(doc, opts) {
        var box = doc.createElement('div');
        box.className = 'screen-char-avatar';

        var primaryUrl = opts.displayCoverImageUrl || opts.fallbackCoverImageUrl || null;
        var fallbackUrl = (opts.displayCoverImageUrl && opts.fallbackCoverImageUrl
                && opts.displayCoverImageUrl !== opts.fallbackCoverImageUrl)
            ? opts.fallbackCoverImageUrl
            : null;

        if (opts.allowPortrait && primaryUrl) {
            var img = doc.createElement('img');
            img.src = primaryUrl;
            img.alt = opts.title ? ('Ảnh nhân vật ' + opts.title) : 'Ảnh nhân vật Wiki';
            img.loading = 'lazy';
            img.decoding = 'async';
            if (opts.coverObjectPosition) {
                img.style.objectPosition = opts.coverObjectPosition;
            }
            img.addEventListener('error', function () {
                if (fallbackUrl && img.src !== fallbackUrl && !img.getAttribute('data-fallback-tried')) {
                    img.setAttribute('data-fallback-tried', '1');
                    img.src = fallbackUrl;
                } else {
                    img.style.display = 'none';
                    var fallbackSpan = doc.createElement('span');
                    fallbackSpan.className = 'screen-char-avatar-fallback';
                    fallbackSpan.textContent = extractInitials(opts.title);
                    box.appendChild(fallbackSpan);
                }
            });
            box.appendChild(img);
        } else {
            var span = doc.createElement('span');
            span.className = 'screen-char-avatar-fallback';
            span.textContent = opts.fallbackSymbol || extractInitials(opts.title);
            box.appendChild(span);
        }
        return box;
    }

    function initScreenAdminCharacters(options) {
        options = options || {};
        var doc = options.document || (typeof document !== 'undefined' ? document : null);
        if (!doc) return null;

        var rootSection = options.rootEl || doc.getElementById('hybridTracksSection');
        var panelEl = options.panelEl || doc.getElementById('tabPanelCharacters');
        if (!rootSection || !panelEl) return null;

        var apiBase = options.apiBase || rootSection.getAttribute('data-characters-api') || '';
        if (!apiBase) return null;

        var fetchFn = options.fetch || (typeof fetch === 'function' ? fetch.bind(root || globalThis) : null);
        if (!fetchFn) return null;

        var debounceMs = typeof options.debounceMs === 'number' ? options.debounceMs : DEFAULT_SEARCH_DEBOUNCE_MS;
        var confirmFn = options.confirm || (typeof window !== 'undefined' && typeof window.confirm === 'function'
            ? window.confirm.bind(window)
            : function () { return true; });
        var getCsrfHeaders = options.getCsrfHeaders || function () { return buildDefaultCsrfHeaders(doc); };

        // DOM references
        var el = {
            tabBadge: doc.getElementById('charactersTabCountBadge'),
            countBadge: doc.getElementById('charactersCountBadge'),
            unsavedBadge: doc.getElementById('charactersUnsavedBadge'),
            reloadBtn: doc.getElementById('charactersReloadBtn'),
            resetBtn: doc.getElementById('charactersResetBtn'),
            saveBtn: doc.getElementById('charactersSaveBtn'),
            archivedNotice: doc.getElementById('charactersArchivedNotice'),
            alertBox: doc.getElementById('charactersAlertBox'),
            conflictBox: doc.getElementById('charactersConflictBox'),
            conflictText: doc.getElementById('charactersConflictText'),
            conflictReloadBtn: doc.getElementById('charactersConflictReloadBtn'),
            wikiUnavailableNotice: doc.getElementById('charactersWikiUnavailableNotice'),
            loadingState: doc.getElementById('charactersLoadingState'),
            loadErrorState: doc.getElementById('charactersLoadErrorState'),
            loadErrorText: doc.getElementById('charactersLoadErrorText'),
            retryBtn: doc.getElementById('charactersRetryBtn'),
            workspace: doc.getElementById('charactersWorkspace'),
            pickerCard: doc.getElementById('charactersPickerCard'),
            searchForm: doc.getElementById('characterSearchForm'),
            searchInput: doc.getElementById('characterSearchInput'),
            searchBtn: doc.getElementById('characterSearchBtn'),
            searchClearBtn: doc.getElementById('characterSearchClearBtn'),
            searchStatus: doc.getElementById('characterSearchStatus'),
            searchResults: doc.getElementById('characterSearchResults'),
            emptyState: doc.getElementById('charactersEmptyState'),
            selectedList: doc.getElementById('charactersSelectedList')
        };

        var state = {
            hasLoadedOnce: false,
            isLoading: false,
            loadError: null,
            isSaving: false,
            persisted: null,
            editableItems: [],
            invalidIds: {},
            alert: null,
            conflictMessage: null,
            search: {
                query: '',
                inFlightQuery: null,
                lastFetchedQuery: null,
                isSearching: false,
                seq: 0,
                resultsSeq: 0,
                abortController: null,
                debounceTimer: null,
                results: [],
                statusMessage: null,
                statusKind: 'info'
            }
        };

        function getMaxLimit() {
            return (state.persisted && typeof state.persisted.maxCharactersPerEntry === 'number')
                ? state.persisted.maxCharactersPerEntry
                : DEFAULT_MAX_CHARACTERS;
        }

        function isEditable() {
            return Boolean(state.persisted && state.persisted.editable);
        }

        function isBusy() {
            return Boolean(state.isLoading || state.isSaving);
        }

        function canMutateLocalState() {
            return Boolean(state.hasLoadedOnce && isEditable() && !isBusy());
        }

        function cancelAndInvalidateSearch(nextNormalizedQuery, clearStatus) {
            if (state.search.debounceTimer) {
                clearTimeout(state.search.debounceTimer);
                state.search.debounceTimer = null;
            }
            state.search.seq++;
            if (state.search.abortController && typeof state.search.abortController.abort === 'function') {
                state.search.abortController.abort();
            }
            state.search.abortController = null;
            state.search.isSearching = false;
            state.search.inFlightQuery = null;
            state.search.lastFetchedQuery = null;
            state.search.results = [];
            state.search.resultsSeq = 0;
            if (typeof nextNormalizedQuery === 'string') {
                state.search.query = nextNormalizedQuery;
            }
            if (clearStatus) {
                state.search.statusMessage = null;
            }
        }

        function isDirty() {
            if (!state.persisted) return false;
            return !sameOrderedIds(
                normalizeOrderedIds(state.persisted.items),
                normalizeOrderedIds(state.editableItems)
            );
        }

        function hasSelectedId(wikiArticleId) {
            for (var i = 0; i < state.editableItems.length; i++) {
                if (state.editableItems[i].wikiArticleId === wikiArticleId) {
                    return true;
                }
            }
            return false;
        }

        function setDisplay(node, visible, displayValue) {
            if (!node) return;
            node.style.display = visible ? (displayValue || '') : 'none';
            if (visible) {
                node.hidden = false;
                if (typeof node.removeAttribute === 'function') {
                    node.removeAttribute('hidden');
                }
            } else {
                node.hidden = true;
                if (typeof node.setAttribute === 'function') {
                    node.setAttribute('hidden', '');
                }
            }
        }

        function setAlert(kind, message) {
            state.alert = message ? { kind: kind || 'info', message: message } : null;
        }

        function renderHeaderAndAlerts() {
            var count = state.editableItems.length;
            var maxLimit = getMaxLimit();
            var dirty = isDirty();
            var editable = isEditable();

            if (el.tabBadge) {
                if (state.hasLoadedOnce) {
                    el.tabBadge.textContent = String(count);
                    el.tabBadge.style.display = '';
                } else {
                    el.tabBadge.style.display = 'none';
                }
            }

            if (el.countBadge) {
                el.countBadge.textContent = count + ' / ' + maxLimit;
                el.countBadge.className = count >= maxLimit
                    ? 'hls-badge hls-badge-warning'
                    : 'hls-badge hls-badge-neutral';
            }

            setDisplay(el.unsavedBadge, state.hasLoadedOnce && dirty, 'inline-flex');
            setDisplay(el.archivedNotice, state.hasLoadedOnce && !editable, 'block');

            if (el.alertBox) {
                if (state.alert && state.alert.message) {
                    el.alertBox.className = 'hls-alert hls-alert-' + state.alert.kind;
                    el.alertBox.textContent = state.alert.message;
                    setDisplay(el.alertBox, true, 'block');
                } else {
                    el.alertBox.textContent = '';
                    setDisplay(el.alertBox, false);
                }
            }

            if (el.conflictBox) {
                if (state.conflictMessage) {
                    if (el.conflictText) {
                        el.conflictText.textContent = state.conflictMessage;
                    }
                    setDisplay(el.conflictBox, true, 'flex');
                } else {
                    setDisplay(el.conflictBox, false);
                }
            }

            if (el.wikiUnavailableNotice) {
                var diagOutage = Boolean(state.persisted && state.persisted.wikiDiagnosticsUnavailable);
                var portraitOutage = Boolean(state.persisted && state.persisted.portraitEnrichmentUnavailable);
                if (state.hasLoadedOnce && (diagOutage || portraitOutage)) {
                    el.wikiUnavailableNotice.textContent = diagOutage
                        ? 'Hệ thống Wiki tạm thời không phản hồi khi kiểm tra trạng thái nhân vật. Danh sách liên kết hiện có vẫn được giữ nguyên (không phải nhân vật bị xóa); bạn vẫn có thể sắp xếp lại hoặc gỡ bỏ liên kết.'
                        : 'Ảnh chân dung từ Wiki/Media tạm thời chưa tải được. Trạng thái hợp lệ và thứ tự nhân vật vẫn được hiển thị đầy đủ.';
                    setDisplay(el.wikiUnavailableNotice, true, 'block');
                } else {
                    setDisplay(el.wikiUnavailableNotice, false);
                }
            }

            if (el.reloadBtn) {
                el.reloadBtn.disabled = state.isLoading || state.isSaving;
            }
            if (el.resetBtn) {
                el.resetBtn.disabled = !state.hasLoadedOnce || !dirty || state.isSaving || state.isLoading;
            }
            if (el.saveBtn) {
                el.saveBtn.disabled = !state.hasLoadedOnce || !editable || state.isSaving || state.isLoading;
                el.saveBtn.textContent = state.isSaving ? 'Đang lưu...' : 'Lưu thay đổi';
            }
            if (el.conflictReloadBtn) {
                el.conflictReloadBtn.disabled = state.isLoading || state.isSaving;
            }
        }

        function renderSearchResults() {
            var editable = isEditable();
            var canEdit = canMutateLocalState();
            var atCap = state.editableItems.length >= getMaxLimit();

            if (el.pickerCard) {
                setDisplay(el.pickerCard, state.hasLoadedOnce && editable, 'block');
            }
            if (el.searchInput) {
                el.searchInput.disabled = !canEdit;
            }
            if (el.searchBtn) {
                el.searchBtn.disabled = !canEdit || state.search.isSearching;
                el.searchBtn.textContent = state.search.isSearching ? 'Đang tìm...' : 'Tìm';
            }
            if (el.searchClearBtn) {
                var hasText = Boolean(el.searchInput && el.searchInput.value && el.searchInput.value.trim().length > 0);
                el.searchClearBtn.disabled = !canEdit || (!hasText && state.search.results.length === 0);
            }

            if (el.searchStatus) {
                if (state.search.statusMessage) {
                    el.searchStatus.className = 'screen-char-search-status screen-char-status-' + state.search.statusKind;
                    el.searchStatus.textContent = state.search.statusMessage;
                    setDisplay(el.searchStatus, true, 'block');
                } else {
                    el.searchStatus.textContent = '';
                    setDisplay(el.searchStatus, false);
                }
            }

            if (!el.searchResults) return;
            while (el.searchResults.firstChild) {
                el.searchResults.removeChild(el.searchResults.firstChild);
            }

            if (!state.search.results || state.search.results.length === 0) {
                setDisplay(el.searchResults, false);
                return;
            }

            setDisplay(el.searchResults, true, 'flex');

            state.search.results.forEach(function (hit) {
                var ch = hit.character;
                if (!ch || !ch.wikiArticleId) return;

                var row = doc.createElement('div');
                row.className = 'screen-char-search-item';
                row.setAttribute('role', 'listitem');
                row.setAttribute('data-wiki-article-id', ch.wikiArticleId);

                row.appendChild(createPortraitElement(doc, {
                    allowPortrait: true,
                    title: ch.title,
                    displayCoverImageUrl: ch.displayCoverImageUrl,
                    fallbackCoverImageUrl: ch.fallbackCoverImageUrl,
                    coverObjectPosition: ch.coverObjectPosition
                }));

                var info = doc.createElement('div');
                info.className = 'screen-char-item-info';

                var titleRow = doc.createElement('div');
                titleRow.className = 'screen-char-item-title-row';

                var nameEl = doc.createElement('strong');
                nameEl.className = 'screen-char-item-name';
                nameEl.textContent = ch.title;
                titleRow.appendChild(nameEl);

                if (hit.matchedAlias) {
                    var aliasBadge = doc.createElement('span');
                    aliasBadge.className = 'hls-badge hls-badge-info';
                    aliasBadge.textContent = 'Biệt danh: ' + hit.matchedAlias;
                    titleRow.appendChild(aliasBadge);
                }
                info.appendChild(titleRow);

                if (ch.canonicalUrl) {
                    var link = doc.createElement('a');
                    link.className = 'screen-char-wiki-link';
                    link.href = ch.canonicalUrl;
                    link.target = '_blank';
                    link.rel = 'noopener noreferrer';
                    link.textContent = ch.canonicalUrl + ' ↗';
                    info.appendChild(link);
                }

                row.appendChild(info);

                var actions = doc.createElement('div');
                actions.className = 'screen-char-item-actions';

                var alreadySelected = hasSelectedId(ch.wikiArticleId);
                var addBtn = doc.createElement('button');
                addBtn.type = 'button';
                addBtn.className = alreadySelected
                    ? 'admin-secondary-button hls-btn-sm'
                    : 'admin-primary-button hls-btn-sm';
                addBtn.setAttribute('data-action', 'add-character');
                addBtn.setAttribute('data-wiki-article-id', ch.wikiArticleId);

                if (alreadySelected) {
                    addBtn.textContent = 'Đã chọn';
                    addBtn.disabled = true;
                } else if (atCap) {
                    addBtn.textContent = 'Đạt giới hạn ' + getMaxLimit();
                    addBtn.disabled = true;
                } else {
                    var capturedSeq = state.search.resultsSeq;
                    addBtn.textContent = '+ Thêm';
                    addBtn.disabled = !canEdit;
                    addBtn.setAttribute('aria-label', 'Thêm nhân vật ' + ch.title);
                    addBtn.addEventListener('click', function () {
                        addCharacterFromSearch(hit, capturedSeq);
                    });
                }

                actions.appendChild(addBtn);
                row.appendChild(actions);
                el.searchResults.appendChild(row);
            });
        }

        function renderSelectedList(focusTarget) {
            if (!el.selectedList) return;
            while (el.selectedList.firstChild) {
                el.selectedList.removeChild(el.selectedList.firstChild);
            }

            var items = state.editableItems;
            setDisplay(el.emptyState, state.hasLoadedOnce && items.length === 0, 'block');
            setDisplay(el.selectedList, state.hasLoadedOnce && items.length > 0, 'flex');

            if (items.length === 0) return;

            var canEdit = canMutateLocalState();
            var buttonToFocus = null;

            items.forEach(function (item, idx) {
                var diagMeta = getDiagnosticMeta(item.diagnosticState);
                var isInvalid = Boolean(state.invalidIds[item.wikiArticleId]);

                var row = doc.createElement('div');
                row.className = 'screen-char-row'
                    + (item.stale ? ' is-stale' : '')
                    + (item.unavailable ? ' is-unavailable' : '')
                    + (isInvalid ? ' is-invalid' : '');
                row.setAttribute('role', 'listitem');
                row.setAttribute('data-wiki-article-id', item.wikiArticleId);
                row.setAttribute('data-diagnostic-state', item.diagnosticState);
                row.setAttribute('data-display-order', String(idx));

                var orderNum = doc.createElement('span');
                orderNum.className = 'screen-char-order';
                orderNum.textContent = '#' + (idx + 1);
                row.appendChild(orderNum);

                var allowPortrait = item.diagnosticState === 'ELIGIBLE';
                var fallbackSymbol = item.diagnosticState === 'MISSING'
                    ? '!'
                    : (item.diagnosticState === 'UNAVAILABLE' ? '?' : null);
                row.appendChild(createPortraitElement(doc, {
                    allowPortrait: allowPortrait,
                    title: item.title,
                    displayCoverImageUrl: allowPortrait ? item.displayCoverImageUrl : null,
                    fallbackCoverImageUrl: allowPortrait ? item.fallbackCoverImageUrl : null,
                    coverObjectPosition: allowPortrait ? item.coverObjectPosition : null,
                    fallbackSymbol: fallbackSymbol
                }));

                var info = doc.createElement('div');
                info.className = 'screen-char-item-info';

                var titleRow = doc.createElement('div');
                titleRow.className = 'screen-char-item-title-row';

                var nameEl = doc.createElement('strong');
                nameEl.className = 'screen-char-item-name';
                var displayLabel;
                if (item.title && item.title.trim()) {
                    displayLabel = item.title;
                } else if (item.diagnosticState === 'MISSING') {
                    displayLabel = 'Bài viết Wiki không còn tồn tại';
                } else if (item.diagnosticState === 'UNAVAILABLE') {
                    displayLabel = 'Chưa kiểm tra được thông tin Wiki';
                } else {
                    displayLabel = 'Nhân vật Wiki';
                }
                nameEl.textContent = displayLabel;
                titleRow.appendChild(nameEl);

                var badge = doc.createElement('span');
                badge.className = diagMeta.badgeClass;
                badge.textContent = diagMeta.label;
                titleRow.appendChild(badge);

                if (item.newlyAdded) {
                    var newBadge = doc.createElement('span');
                    newBadge.className = 'hls-badge hls-badge-info';
                    newBadge.textContent = 'Mới thêm';
                    titleRow.appendChild(newBadge);
                }

                info.appendChild(titleRow);

                var metaRow = doc.createElement('div');
                metaRow.className = 'screen-char-item-meta';

                if (item.canonicalUrl && item.diagnosticState === 'ELIGIBLE') {
                    var link = doc.createElement('a');
                    link.className = 'screen-char-wiki-link';
                    link.href = item.canonicalUrl;
                    link.target = '_blank';
                    link.rel = 'noopener noreferrer';
                    link.textContent = 'Xem bài Wiki ↗';
                    metaRow.appendChild(link);
                } else if (item.diagnosticState === 'MISSING') {
                    var missingHint = doc.createElement('span');
                    missingHint.textContent = 'Liên kết cũ sẽ bị ẩn ở trang công khai cho đến khi được gỡ bỏ. ID: ' + shortUuid(item.wikiArticleId);
                    metaRow.appendChild(missingHint);
                } else if (item.diagnosticState === 'UNAVAILABLE') {
                    var unavailHint = doc.createElement('span');
                    unavailHint.textContent = 'Dịch vụ Wiki tạm gián đoạn (không phải lỗi xóa). ID: ' + shortUuid(item.wikiArticleId);
                    metaRow.appendChild(unavailHint);
                } else if (item.stale) {
                    var staleHint = doc.createElement('span');
                    var detailParts = [];
                    if (item.articleType) detailParts.push('Loại: ' + item.articleType);
                    if (item.wikiStatus) detailParts.push('Trạng thái: ' + item.wikiStatus);
                    detailParts.push('ID: ' + shortUuid(item.wikiArticleId));
                    staleHint.textContent = 'Đang bị ẩn ở trang công khai (' + detailParts.join(' • ') + ').';
                    metaRow.appendChild(staleHint);
                } else {
                    var idSpan = doc.createElement('span');
                    idSpan.textContent = 'ID: ' + shortUuid(item.wikiArticleId);
                    metaRow.appendChild(idSpan);
                }

                info.appendChild(metaRow);
                row.appendChild(info);

                var actions = doc.createElement('div');
                actions.className = 'screen-char-item-actions';

                var upBtn = doc.createElement('button');
                upBtn.type = 'button';
                upBtn.className = 'admin-secondary-button hls-btn-sm';
                upBtn.setAttribute('data-action', 'move-up');
                upBtn.setAttribute('aria-label', 'Đưa nhân vật ' + displayLabel + ' lên vị trí trên');
                upBtn.textContent = '↑ Lên';
                upBtn.disabled = !canEdit || idx === 0;
                upBtn.addEventListener('click', function () {
                    moveCharacter(idx, -1);
                });

                var downBtn = doc.createElement('button');
                downBtn.type = 'button';
                downBtn.className = 'admin-secondary-button hls-btn-sm';
                downBtn.setAttribute('data-action', 'move-down');
                downBtn.setAttribute('aria-label', 'Đưa nhân vật ' + displayLabel + ' xuống vị trí dưới');
                downBtn.textContent = '↓ Xuống';
                downBtn.disabled = !canEdit || idx === items.length - 1;
                downBtn.addEventListener('click', function () {
                    moveCharacter(idx, 1);
                });

                var removeBtn = doc.createElement('button');
                removeBtn.type = 'button';
                removeBtn.className = 'admin-danger-button hls-btn-sm';
                removeBtn.setAttribute('data-action', 'remove-character');
                removeBtn.setAttribute('aria-label', 'Gỡ nhân vật ' + displayLabel + ' khỏi danh sách');
                removeBtn.textContent = 'Gỡ';
                removeBtn.disabled = !canEdit;
                removeBtn.addEventListener('click', function () {
                    removeCharacter(idx);
                });

                actions.appendChild(upBtn);
                actions.appendChild(downBtn);
                actions.appendChild(removeBtn);
                row.appendChild(actions);

                if (focusTarget && focusTarget.wikiArticleId === item.wikiArticleId) {
                    if (focusTarget.action === 'move-up' && !upBtn.disabled) {
                        buttonToFocus = upBtn;
                    } else if (focusTarget.action === 'move-down' && !downBtn.disabled) {
                        buttonToFocus = downBtn;
                    } else if (focusTarget.action === 'move-up' && !downBtn.disabled) {
                        buttonToFocus = downBtn;
                    } else if (focusTarget.action === 'move-down' && !upBtn.disabled) {
                        buttonToFocus = upBtn;
                    } else {
                        buttonToFocus = removeBtn;
                    }
                }

                el.selectedList.appendChild(row);
            });

            if (buttonToFocus && typeof buttonToFocus.focus === 'function') {
                buttonToFocus.focus();
            }
        }

        function renderAll(focusTarget) {
            setDisplay(el.loadingState, state.isLoading && !state.hasLoadedOnce, 'block');
            setDisplay(el.loadErrorState, !state.isLoading && !state.hasLoadedOnce && Boolean(state.loadError), 'block');
            if (el.loadErrorText && state.loadError) {
                el.loadErrorText.textContent = state.loadError;
            }
            setDisplay(el.workspace, state.hasLoadedOnce, 'flex');

            renderHeaderAndAlerts();
            renderSearchResults();
            renderSelectedList(focusTarget);
        }

        function loadCharacters(forceReload) {
            if (isBusy()) {
                return Promise.resolve(null);
            }
            if (state.hasLoadedOnce && !forceReload) {
                renderAll();
                return Promise.resolve(state.persisted);
            }

            state.isLoading = true;
            state.loadError = null;
            cancelAndInvalidateSearch(state.search.query, true);
            renderAll();

            return fetchFn(apiBase, {
                method: 'GET',
                headers: { 'Accept': 'application/json' },
                credentials: 'same-origin'
            })
                .then(function (response) {
                    return parseJsonSafe(response).then(function (body) {
                        if (!response.ok || !body) {
                            var msg = (body && body.message)
                                ? body.message
                                : ('Không thể tải danh sách nhân vật (HTTP ' + response.status + ').');
                            throw new Error(msg);
                        }
                        state.persisted = {
                            titleId: body.titleId,
                            entryId: body.entryId,
                            entryStatus: body.entryStatus,
                            editable: Boolean(body.editable),
                            characterRevision: body.characterRevision,
                            stateToken: body.stateToken,
                            maxCharactersPerEntry: typeof body.maxCharactersPerEntry === 'number'
                                ? body.maxCharactersPerEntry
                                : DEFAULT_MAX_CHARACTERS,
                            staleCount: typeof body.staleCount === 'number' ? body.staleCount : 0,
                            wikiDiagnosticsUnavailable: Boolean(body.wikiDiagnosticsUnavailable),
                            portraitEnrichmentUnavailable: Boolean(body.portraitEnrichmentUnavailable),
                            items: cloneItems(body.items)
                        };
                        state.editableItems = cloneItems(body.items);
                        state.hasLoadedOnce = true;
                        state.loadError = null;
                        state.invalidIds = {};
                        state.conflictMessage = null;
                        return state.persisted;
                    });
                })
                .catch(function (err) {
                    var errorMsg = (err && err.message)
                        ? err.message
                        : 'Lỗi kết nối khi tải danh sách nhân vật. Vui lòng thử lại.';
                    if (!state.hasLoadedOnce) {
                        state.loadError = errorMsg;
                    } else {
                        setAlert('error', errorMsg);
                    }
                    return null;
                })
                .finally(function () {
                    state.isLoading = false;
                    renderAll();
                });
        }

        function ensureLoadedOnce() {
            if (state.hasLoadedOnce || state.isLoading) {
                return Promise.resolve(state.persisted);
            }
            return loadCharacters(false);
        }

        function performSearch(rawQuery, force) {
            if (!canMutateLocalState()) {
                return Promise.resolve([]);
            }

            var trimmed = rawQuery != null ? String(rawQuery).trim() : '';

            if (!trimmed) {
                cancelAndInvalidateSearch('', true);
                renderSearchResults();
                return Promise.resolve([]);
            }

            if (!force
                    && trimmed === state.search.query
                    && trimmed === state.search.lastFetchedQuery
                    && !state.search.isSearching) {
                renderSearchResults();
                return Promise.resolve(state.search.results);
            }

            if (state.search.debounceTimer) {
                clearTimeout(state.search.debounceTimer);
                state.search.debounceTimer = null;
            }
            var mySeq = ++state.search.seq;
            if (state.search.abortController && typeof state.search.abortController.abort === 'function') {
                state.search.abortController.abort();
            }
            var controller = typeof AbortController === 'function' ? new AbortController() : null;
            state.search.query = trimmed;
            state.search.inFlightQuery = trimmed;
            state.search.abortController = controller;
            state.search.isSearching = true;
            state.search.results = [];
            state.search.resultsSeq = 0;
            state.search.statusKind = 'info';
            state.search.statusMessage = 'Đang tìm nhân vật Wiki...';
            renderSearchResults();

            var url = apiBase + '/search?q=' + encodeURIComponent(trimmed) + '&limit=' + DEFAULT_SEARCH_LIMIT;
            var fetchOpts = {
                method: 'GET',
                headers: { 'Accept': 'application/json' },
                credentials: 'same-origin'
            };
            if (controller && controller.signal) {
                fetchOpts.signal = controller.signal;
            }

            return fetchFn(url, fetchOpts)
                .then(function (response) {
                    return parseJsonSafe(response).then(function (body) {
                        if (mySeq !== state.search.seq || !canMutateLocalState()) {
                            return null;
                        }
                        if (!response.ok || !body) {
                            var errMsg = (body && body.message)
                                ? body.message
                                : ('Không thể tìm kiếm nhân vật Wiki (HTTP ' + response.status + ').');
                            state.search.results = [];
                            state.search.resultsSeq = 0;
                            state.search.lastFetchedQuery = null;
                            state.search.statusKind = 'error';
                            state.search.statusMessage = errMsg;
                            return [];
                        }
                        var items = Array.isArray(body.items) ? body.items : [];
                        state.search.results = items;
                        state.search.resultsSeq = mySeq;
                        state.search.lastFetchedQuery = trimmed;
                        if (items.length === 0) {
                            state.search.statusKind = 'muted';
                            state.search.statusMessage = 'Không tìm thấy nhân vật Wiki đã xuất bản nào khớp với "' + trimmed + '".';
                        } else {
                            state.search.statusKind = 'info';
                            state.search.statusMessage = 'Hiển thị ' + items.length + ' nhân vật đã xuất bản (tối đa ' + (body.maxLimit || DEFAULT_SEARCH_LIMIT) + ' kết quả mỗi lần tìm).';
                        }
                        return items;
                    });
                })
                .catch(function (err) {
                    if (mySeq !== state.search.seq || !canMutateLocalState() || (err && err.name === 'AbortError')) {
                        return null;
                    }
                    state.search.results = [];
                    state.search.resultsSeq = 0;
                    state.search.lastFetchedQuery = null;
                    state.search.statusKind = 'error';
                    state.search.statusMessage = 'Lỗi kết nối khi tìm kiếm nhân vật Wiki. Vui lòng thử lại.';
                    return [];
                })
                .finally(function () {
                    if (mySeq === state.search.seq) {
                        state.search.isSearching = false;
                        state.search.inFlightQuery = null;
                        renderSearchResults();
                    }
                });
        }

        function scheduleDebouncedSearch(rawQuery) {
            if (!canMutateLocalState()) {
                return;
            }
            var trimmed = rawQuery != null ? String(rawQuery).trim() : '';
            if (!trimmed) {
                cancelAndInvalidateSearch('', true);
                renderSearchResults();
                return;
            }

            // Unchanged normalized query: preserve valid results, active search, or pending debounce
            if (trimmed === state.search.query
                    && (state.search.lastFetchedQuery === trimmed
                        || (state.search.isSearching && state.search.inFlightQuery === trimmed)
                        || state.search.debounceTimer !== null)) {
                renderSearchResults();
                return;
            }

            // Normalized query genuinely changed: immediately invalidate in-flight & obsolete results
            cancelAndInvalidateSearch(trimmed, true);
            renderSearchResults();

            if (debounceMs <= 0) {
                performSearch(trimmed, false);
                return;
            }
            state.search.debounceTimer = setTimeout(function () {
                state.search.debounceTimer = null;
                if (canMutateLocalState() && state.search.query === trimmed) {
                    performSearch(trimmed, false);
                }
            }, debounceMs);
        }

        function addCharacterFromSearch(hit, expectedSearchSeq) {
            if (!canMutateLocalState() || !hit || !hit.character || !hit.character.wikiArticleId) {
                return false;
            }
            if (typeof expectedSearchSeq === 'number' && expectedSearchSeq !== state.search.seq) {
                return false;
            }
            var ch = hit.character;
            if (hasSelectedId(ch.wikiArticleId)) {
                setAlert('warning', 'Nhân vật "' + ch.title + '" đã có trong danh sách.');
                renderAll();
                return false;
            }
            var maxLimit = getMaxLimit();
            if (state.editableItems.length >= maxLimit) {
                setAlert('warning', 'Mỗi tập/mục chỉ được gắn tối đa ' + maxLimit + ' nhân vật.');
                renderAll();
                return false;
            }

            state.editableItems.push({
                associationId: null,
                screenEntryId: state.persisted ? state.persisted.entryId : null,
                wikiArticleId: ch.wikiArticleId,
                displayOrder: state.editableItems.length,
                createdAt: null,
                updatedAt: null,
                diagnosticState: 'ELIGIBLE',
                eligible: true,
                stale: false,
                unavailable: false,
                title: ch.title,
                articleType: 'CHARACTER',
                wikiStatus: 'PUBLISHED',
                canonicalUrl: ch.canonicalUrl || null,
                coverMediaAssetId: ch.coverMediaAssetId || null,
                displayCoverImageUrl: ch.displayCoverImageUrl || null,
                fallbackCoverImageUrl: ch.fallbackCoverImageUrl || null,
                coverPositionX: ch.coverPositionX != null ? ch.coverPositionX : null,
                coverPositionY: ch.coverPositionY != null ? ch.coverPositionY : null,
                coverObjectPosition: ch.coverObjectPosition || null,
                newlyAdded: true
            });
            delete state.invalidIds[ch.wikiArticleId];
            setAlert(null, null);
            renderAll();
            return true;
        }

        function removeCharacter(index) {
            if (!canMutateLocalState()) return false;
            if (index < 0 || index >= state.editableItems.length) return false;
            var removed = state.editableItems.splice(index, 1)[0];
            if (removed) {
                delete state.invalidIds[removed.wikiArticleId];
            }
            setAlert(null, null);
            renderAll();
            return true;
        }

        function moveCharacter(index, delta) {
            if (!canMutateLocalState()) return false;
            var targetIndex = index + delta;
            if (index < 0 || index >= state.editableItems.length) return false;
            if (targetIndex < 0 || targetIndex >= state.editableItems.length) return false;

            var moved = state.editableItems[index];
            state.editableItems[index] = state.editableItems[targetIndex];
            state.editableItems[targetIndex] = moved;
            setAlert(null, null);
            renderAll({
                wikiArticleId: moved.wikiArticleId,
                action: delta < 0 ? 'move-up' : 'move-down'
            });
            return true;
        }

        function resetEdits() {
            if (!state.hasLoadedOnce || isBusy()) return false;
            state.editableItems = cloneItems(state.persisted.items);
            state.invalidIds = {};
            state.conflictMessage = null;
            setAlert('info', 'Đã hoàn tác về danh sách nhân vật đã lưu gần nhất.');
            renderAll();
            return true;
        }

        function saveChanges() {
            if (!canMutateLocalState()) {
                return Promise.resolve(false);
            }
            if (!state.persisted || !state.persisted.stateToken) {
                setAlert('error', 'Thiếu mã đồng bộ trạng thái. Vui lòng tải lại danh sách nhân vật.');
                renderAll();
                return Promise.resolve(false);
            }

            var maxLimit = getMaxLimit();
            if (state.editableItems.length > maxLimit) {
                setAlert('error', 'Số lượng nhân vật vượt quá giới hạn tối đa ' + maxLimit + ' cho mỗi mục.');
                renderAll();
                return Promise.resolve(false);
            }

            state.isSaving = true;
            state.invalidIds = {};
            if (state.search.debounceTimer) {
                clearTimeout(state.search.debounceTimer);
                state.search.debounceTimer = null;
            }
            setAlert('info', 'Đang lưu danh sách nhân vật...');
            renderAll();

            var headers = Object.assign(
                { 'Content-Type': 'application/json', 'Accept': 'application/json' },
                getCsrfHeaders()
            );

            var payload = {
                expectedStateToken: state.persisted.stateToken,
                orderedWikiArticleIds: normalizeOrderedIds(state.editableItems)
            };

            return fetchFn(apiBase, {
                method: 'PUT',
                headers: headers,
                credentials: 'same-origin',
                body: JSON.stringify(payload)
            })
                .then(function (response) {
                    return parseJsonSafe(response).then(function (body) {
                        if (response.ok && body) {
                            var localByWikiId = {};
                            state.editableItems.forEach(function (it) {
                                localByWikiId[it.wikiArticleId] = it;
                            });
                            var authoritativeItems = (Array.isArray(body.items) ? body.items : []).map(function (row) {
                                var existing = localByWikiId[row.wikiArticleId] || {};
                                return cloneItem({
                                    associationId: row.associationId,
                                    screenEntryId: row.screenEntryId,
                                    wikiArticleId: row.wikiArticleId,
                                    displayOrder: row.displayOrder,
                                    createdAt: row.createdAt,
                                    updatedAt: row.updatedAt,
                                    diagnosticState: existing.diagnosticState || 'ELIGIBLE',
                                    eligible: existing.diagnosticState ? existing.diagnosticState === 'ELIGIBLE' : true,
                                    stale: Boolean(existing.stale),
                                    unavailable: Boolean(existing.unavailable),
                                    title: existing.title != null ? existing.title : null,
                                    articleType: existing.articleType != null ? existing.articleType : null,
                                    wikiStatus: existing.wikiStatus != null ? existing.wikiStatus : null,
                                    canonicalUrl: existing.canonicalUrl != null ? existing.canonicalUrl : null,
                                    coverMediaAssetId: existing.coverMediaAssetId || null,
                                    displayCoverImageUrl: existing.displayCoverImageUrl || null,
                                    fallbackCoverImageUrl: existing.fallbackCoverImageUrl || null,
                                    coverPositionX: existing.coverPositionX != null ? existing.coverPositionX : null,
                                    coverPositionY: existing.coverPositionY != null ? existing.coverPositionY : null,
                                    coverObjectPosition: existing.coverObjectPosition || null,
                                    newlyAdded: false
                                });
                            });

                            state.persisted = Object.assign({}, state.persisted, {
                                entryStatus: body.entryStatus || state.persisted.entryStatus,
                                editable: (body.entryStatus || state.persisted.entryStatus) !== 'ARCHIVED',
                                characterRevision: body.characterRevision,
                                stateToken: body.stateToken,
                                maxCharactersPerEntry: typeof body.maxCharactersPerEntry === 'number'
                                    ? body.maxCharactersPerEntry
                                    : state.persisted.maxCharactersPerEntry,
                                items: cloneItems(authoritativeItems)
                            });
                            state.editableItems = cloneItems(authoritativeItems);
                            state.conflictMessage = null;
                            state.invalidIds = {};

                            if (body.mutated === false) {
                                setAlert('info', 'Danh sách nhân vật không có thay đổi mới nào cần lưu.');
                            } else {
                                setAlert('success', 'Đã lưu danh sách nhân vật thành công (' + authoritativeItems.length + ' nhân vật).');
                            }
                            return true;
                        }

                        if (response.status === 409) {
                            var conflictReason = body && body.conflictReason;
                            if (conflictReason === 'ENTRY_ARCHIVED') {
                                state.conflictMessage = (body && body.message)
                                    || 'Mục này đã được lưu trữ (ARCHIVED) ở phiên khác. Các thay đổi chưa lưu của bạn vẫn được giữ trên màn hình để kiểm tra.';
                            } else {
                                state.conflictMessage = 'Danh sách nhân vật trên máy chủ đã bị thay đổi bởi một phiên quản trị khác. Các chỉnh sửa hiện tại của bạn vẫn được giữ nguyên — hãy tải lại dữ liệu mới nhất trước khi lưu lại.';
                            }
                            setAlert(null, null);
                            return false;
                        }

                        if (body && Array.isArray(body.invalidWikiArticleIds)) {
                            body.invalidWikiArticleIds.forEach(function (id) {
                                state.invalidIds[id] = true;
                            });
                        }

                        var errMsg = (body && body.message)
                            ? body.message
                            : ((response.status === 403 || response.redirected || (response.ok && !body))
                                ? 'Phiên đăng nhập hoặc mã bảo mật (CSRF) đã hết hạn, hoặc bạn không có quyền thực hiện thao tác này. Vui lòng tải lại trang.'
                                : ('Lưu danh sách nhân vật thất bại (HTTP ' + response.status + ').'));
                        setAlert('error', errMsg);
                        return false;
                    });
                })
                .catch(function () {
                    setAlert('error', 'Lỗi kết nối mạng khi lưu danh sách nhân vật. Các thay đổi chưa lưu vẫn được giữ nguyên.');
                    return false;
                })
                .finally(function () {
                    state.isSaving = false;
                    renderAll();
                });
        }

        function handleReloadClick(skipConfirm) {
            if (state.isLoading || state.isSaving) return Promise.resolve(null);
            if (!skipConfirm && isDirty()) {
                var ok = confirmFn('Bạn có thay đổi nhân vật chưa lưu. Tải lại dữ liệu từ máy chủ sẽ hủy các thay đổi chưa lưu này. Tiếp tục?');
                if (!ok) return Promise.resolve(null);
            }
            setAlert(null, null);
            return loadCharacters(true);
        }

        // Wire event listeners
        if (el.retryBtn) {
            el.retryBtn.addEventListener('click', function () {
                loadCharacters(true);
            });
        }
        if (el.reloadBtn) {
            el.reloadBtn.addEventListener('click', function () {
                handleReloadClick(false);
            });
        }
        if (el.conflictReloadBtn) {
            el.conflictReloadBtn.addEventListener('click', function () {
                handleReloadClick(true);
            });
        }
        if (el.resetBtn) {
            el.resetBtn.addEventListener('click', function () {
                resetEdits();
            });
        }
        if (el.saveBtn) {
            el.saveBtn.addEventListener('click', function () {
                saveChanges();
            });
        }
        if (el.searchForm) {
            el.searchForm.addEventListener('submit', function (e) {
                if (e && typeof e.preventDefault === 'function') e.preventDefault();
                if (state.search.debounceTimer) {
                    clearTimeout(state.search.debounceTimer);
                    state.search.debounceTimer = null;
                }
                performSearch(el.searchInput ? el.searchInput.value : '', true);
            });
        }
        if (el.searchInput) {
            el.searchInput.addEventListener('input', function () {
                scheduleDebouncedSearch(el.searchInput.value);
            });
        }
        if (el.searchClearBtn) {
            el.searchClearBtn.addEventListener('click', function () {
                if (!canMutateLocalState()) return;
                if (state.search.debounceTimer) {
                    clearTimeout(state.search.debounceTimer);
                    state.search.debounceTimer = null;
                }
                if (el.searchInput) {
                    el.searchInput.value = '';
                    if (typeof el.searchInput.focus === 'function') el.searchInput.focus();
                }
                performSearch('', false);
            });
        }

        function onTabChanged(ev) {
            var key = ev && ev.detail ? ev.detail.tabKey : null;
            if (key === 'characters') {
                ensureLoadedOnce();
            }
        }
        if (typeof doc.addEventListener === 'function') {
            doc.addEventListener('screen:admin-tab-changed', onTabChanged);
        }

        // If user deep-linked directly into #tab=characters and tabs already initialized before us, load lazily now.
        var alreadyActiveCharacters = Boolean(
            (root && root.ScreenAdminEntryTabsInstance
                && typeof root.ScreenAdminEntryTabsInstance.getActiveTab === 'function'
                && root.ScreenAdminEntryTabsInstance.getActiveTab() === 'characters')
            || (!panelEl.hidden && panelEl.getAttribute('hidden') === null)
        );
        if (alreadyActiveCharacters) {
            ensureLoadedOnce();
        }

        function destroy() {
            if (state.search.debounceTimer) {
                clearTimeout(state.search.debounceTimer);
                state.search.debounceTimer = null;
            }
            if (state.search.abortController && typeof state.search.abortController.abort === 'function') {
                state.search.abortController.abort();
                state.search.abortController = null;
            }
            if (typeof doc.removeEventListener === 'function') {
                doc.removeEventListener('screen:admin-tab-changed', onTabChanged);
            }
        }

        var api = {
            ensureLoadedOnce: ensureLoadedOnce,
            loadCharacters: loadCharacters,
            performSearch: performSearch,
            addCharacterFromSearch: addCharacterFromSearch,
            removeCharacter: removeCharacter,
            moveCharacter: moveCharacter,
            resetEdits: resetEdits,
            saveChanges: saveChanges,
            isDirty: isDirty,
            getState: function () {
                return {
                    hasLoadedOnce: state.hasLoadedOnce,
                    isLoading: state.isLoading,
                    loadError: state.loadError,
                    isSaving: state.isSaving,
                    dirty: isDirty(),
                    persisted: state.persisted ? Object.assign({}, state.persisted, { items: cloneItems(state.persisted.items) }) : null,
                    editableItems: cloneItems(state.editableItems),
                    conflictMessage: state.conflictMessage,
                    alert: state.alert ? Object.assign({}, state.alert) : null,
                    searchResults: state.search.results.slice()
                };
            },
            destroy: destroy
        };

        if (root) {
            root.ScreenAdminCharactersInstance = api;
        }
        return api;
    }

    var exported = {
        DEFAULT_MAX_CHARACTERS: DEFAULT_MAX_CHARACTERS,
        DEFAULT_SEARCH_LIMIT: DEFAULT_SEARCH_LIMIT,
        getDiagnosticMeta: getDiagnosticMeta,
        initScreenAdminCharacters: initScreenAdminCharacters
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminCharacters = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', function () {
                initScreenAdminCharacters();
            });
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
