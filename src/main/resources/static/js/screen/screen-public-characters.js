/**
 * Lazy-loaded Public Screen Title Detail Characters Tab Controller (MS08-K3).
 *
 * Design guarantees:
 * - Zero network requests during initial page render before the "Nhân vật" tab is first activated.
 * - Single-flight initial fetch prevents duplicate concurrent GET requests.
 * - Page-local cache reuse across tab switches (switching back to Episodes and returning to Characters
 *   makes zero additional requests after a successful load).
 * - Stale async response fencing via monotonic request sequence and AbortController on destroy.
 * - Explicit loading, populated, confirmed-empty, and unavailable/retry states (never fabricates empty on failure).
 * - Strict XSS-safe DOM rendering via textContent (never innerHTML) and safe URL validation.
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenPublicCharacters = factory();
    }
}(typeof self !== 'undefined' ? self : this, function () {
    'use strict';

    var UNAVAILABLE_MESSAGE = 'Thông tin nhân vật hiện tạm thời không khả dụng. Vui lòng thử lại sau.';
    var EMPTY_TITLE_MESSAGE = 'Chưa có nhân vật nào được liên kết cho tác phẩm này.';
    var LOADING_MESSAGE = 'Đang tải danh sách nhân vật...';

    function extractInitials(title) {
        if (title == null) {
            return '?';
        }
        var trimmed = String(title).trim();
        if (!trimmed) {
            return '?';
        }
        var words = trimmed.split(/\s+/);
        if (words.length === 1) {
            return words[0].slice(0, 2).toUpperCase();
        }
        return (words[0].charAt(0) + words[words.length - 1].charAt(0)).toUpperCase();
    }

    function isSafeUrl(url) {
        if (typeof url !== 'string') {
            return false;
        }
        var trimmed = url.trim();
        if (!trimmed) {
            return false;
        }
        if (trimmed.startsWith('/') && !trimmed.startsWith('//')) {
            return true;
        }
        return /^https?:\/\//i.test(trimmed);
    }

    function clearElement(el) {
        if (!el) {
            return;
        }
        while (el.firstChild) {
            el.removeChild(el.firstChild);
        }
    }

    function parseJsonSafe(response) {
        if (!response || typeof response.json !== 'function') {
            return Promise.resolve(null);
        }
        return response.json().catch(function () {
            return null;
        });
    }

    function createAvatarElement(doc, item) {
        var avatar = doc.createElement('div');
        avatar.className = 'screen-character-avatar';

        var displayUrl = isSafeUrl(item.displayCoverImageUrl) ? item.displayCoverImageUrl.trim() : null;
        var fallbackUrl = isSafeUrl(item.fallbackCoverImageUrl) ? item.fallbackCoverImageUrl.trim() : null;
        var primaryUrl = displayUrl || fallbackUrl;
        var distinctFallback = (displayUrl && fallbackUrl && displayUrl !== fallbackUrl) ? fallbackUrl : null;

        if (primaryUrl) {
            var img = doc.createElement('img');
            img.className = 'screen-character-avatar-img';
            img.src = primaryUrl;
            img.alt = item.title ? ('Ảnh nhân vật ' + item.title) : 'Ảnh nhân vật Wiki';
            img.loading = 'lazy';
            img.decoding = 'async';
            img.style.objectPosition = item.coverObjectPosition || '50% 50%';

            var fallbackSpan = doc.createElement('span');
            fallbackSpan.className = 'screen-character-avatar-fallback';
            fallbackSpan.setAttribute('aria-hidden', 'true');
            fallbackSpan.style.display = 'none';
            fallbackSpan.textContent = extractInitials(item.title);

            img.addEventListener('error', function () {
                if (distinctFallback && img.src !== distinctFallback && !img.getAttribute('data-fallback-tried')) {
                    img.setAttribute('data-fallback-tried', '1');
                    img.src = distinctFallback;
                } else {
                    img.style.display = 'none';
                    fallbackSpan.style.display = 'flex';
                }
            });

            avatar.appendChild(img);
            avatar.appendChild(fallbackSpan);
        } else {
            var placeholder = doc.createElement('span');
            placeholder.className = 'screen-character-avatar-fallback';
            placeholder.setAttribute('aria-hidden', 'true');
            placeholder.textContent = extractInitials(item.title);
            avatar.appendChild(placeholder);
        }

        return avatar;
    }

    function createCharacterCard(doc, item) {
        var li = doc.createElement('li');
        li.className = 'screen-character-grid-item';

        var safeHref = isSafeUrl(item.canonicalUrl) ? item.canonicalUrl.trim() : null;
        var card = doc.createElement(safeHref ? 'a' : 'div');
        card.className = 'screen-character-card';
        if (safeHref) {
            card.href = safeHref;
        }
        if (item.wikiArticleId) {
            card.setAttribute('data-wiki-article-id', String(item.wikiArticleId));
        }

        card.appendChild(createAvatarElement(doc, item));

        var body = doc.createElement('span');
        body.className = 'screen-character-card-body';

        var nameEl = doc.createElement('span');
        nameEl.className = 'screen-character-card-name';
        nameEl.textContent = item.title != null ? String(item.title) : '';
        body.appendChild(nameEl);

        card.appendChild(body);
        li.appendChild(card);
        return li;
    }

    function init(docOrOptions) {
        var options = {};
        if (docOrOptions && typeof docOrOptions.getElementById === 'function') {
            options = { document: docOrOptions };
        } else if (docOrOptions && typeof docOrOptions === 'object') {
            options = docOrOptions;
        }

        var doc = options.document || (typeof document !== 'undefined' ? document : null);
        if (!doc) {
            return null;
        }

        var tabEpisodes = options.tabEpisodesEl || doc.getElementById('tab-episodes');
        var tabCharacters = options.tabCharactersEl || doc.getElementById('tab-characters');
        var panelEpisodes = options.panelEpisodesEl || doc.getElementById('panel-episodes');
        var panelCharacters = options.panelCharactersEl || doc.getElementById('panel-characters');
        if (!tabEpisodes || !tabCharacters || !panelEpisodes || !panelCharacters) {
            return null;
        }

        var statusEl = options.statusEl || doc.getElementById('screenTitleCharactersStatus');
        var contentEl = options.contentEl || doc.getElementById('screenTitleCharactersContent');
        var charactersUrl = options.charactersUrl || panelCharacters.getAttribute('data-characters-url') || '';
        var fetchImpl = options.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);

        var destroyed = false;
        var hasLoadedSuccess = false;
        var cachedItems = null;
        var inFlightPromise = null;
        var requestSeq = 0;
        var activeAbortController = null;
        var activeTab = tabCharacters.classList.contains('is-active') ? 'characters' : 'episodes';

        function setStatus(message) {
            if (statusEl) {
                statusEl.textContent = message || '';
            }
        }

        function setBusy(isBusy) {
            panelCharacters.setAttribute('aria-busy', isBusy ? 'true' : 'false');
        }

        function renderLoading() {
            if (!contentEl) {
                return;
            }
            clearElement(contentEl);
            var wrap = doc.createElement('div');
            wrap.className = 'screen-character-state screen-character-state--loading';

            var msg = doc.createElement('p');
            msg.className = 'screen-character-state-text';
            msg.textContent = LOADING_MESSAGE;
            wrap.appendChild(msg);

            contentEl.appendChild(wrap);
            setStatus(LOADING_MESSAGE);
            setBusy(true);
        }

        function renderEmpty() {
            if (!contentEl) {
                return;
            }
            clearElement(contentEl);
            var wrap = doc.createElement('div');
            wrap.className = 'screen-section-empty-state screen-character-state screen-character-state--empty';

            var title = doc.createElement('h3');
            title.className = 'screen-empty-title';
            title.textContent = EMPTY_TITLE_MESSAGE;
            wrap.appendChild(title);

            var desc = doc.createElement('p');
            desc.className = 'screen-empty-description';
            desc.textContent = 'Các nhân vật xuất hiện trong những tập đã xuất bản sẽ hiển thị tại đây.';
            wrap.appendChild(desc);

            contentEl.appendChild(wrap);
            setStatus(EMPTY_TITLE_MESSAGE);
            setBusy(false);
        }

        function renderUnavailable(message) {
            if (!contentEl) {
                return;
            }
            clearElement(contentEl);
            var wrap = doc.createElement('div');
            wrap.className = 'screen-section-empty-state screen-character-state screen-character-state--unavailable';
            wrap.setAttribute('role', 'alert');

            var title = doc.createElement('h3');
            title.className = 'screen-empty-title';
            title.textContent = 'Không thể tải danh sách nhân vật';
            wrap.appendChild(title);

            var desc = doc.createElement('p');
            desc.className = 'screen-empty-description';
            desc.textContent = message || UNAVAILABLE_MESSAGE;
            wrap.appendChild(desc);

            var retryBtn = doc.createElement('button');
            retryBtn.type = 'button';
            retryBtn.className = 'screen-action-btn screen-action-btn--secondary screen-character-retry-btn';
            retryBtn.textContent = 'Thử lại';
            retryBtn.addEventListener('click', function () {
                if (destroyed) {
                    return;
                }
                loadCharacters(true);
            });
            wrap.appendChild(retryBtn);

            contentEl.appendChild(wrap);
            setStatus(message || UNAVAILABLE_MESSAGE);
            setBusy(false);
        }

        function renderItems(items) {
            if (!contentEl) {
                return;
            }
            if (!Array.isArray(items) || items.length === 0) {
                renderEmpty();
                return;
            }

            clearElement(contentEl);
            var list = doc.createElement('ul');
            list.className = 'screen-character-grid';
            list.setAttribute('aria-label', 'Danh sách nhân vật liên kết từ Wiki');

            for (var i = 0; i < items.length; i++) {
                var item = items[i];
                if (!item || typeof item !== 'object') {
                    continue;
                }
                list.appendChild(createCharacterCard(doc, item));
            }

            if (!list.firstChild) {
                renderEmpty();
                return;
            }

            contentEl.appendChild(list);
            setStatus('Đã tải ' + list.children.length + ' nhân vật.');
            setBusy(false);
        }

        function loadCharacters(forceRetry) {
            if (destroyed) {
                return Promise.resolve(null);
            }
            if (hasLoadedSuccess && !forceRetry) {
                return Promise.resolve(cachedItems);
            }
            if (inFlightPromise) {
                return inFlightPromise;
            }
            if (!charactersUrl || !fetchImpl) {
                renderUnavailable(UNAVAILABLE_MESSAGE);
                return Promise.resolve(null);
            }

            var mySeq = ++requestSeq;
            if (activeAbortController && typeof activeAbortController.abort === 'function') {
                try {
                    activeAbortController.abort();
                } catch (_) {
                    // Ignore abort errors in minimal test environments
                }
            }
            activeAbortController = (typeof AbortController === 'function') ? new AbortController() : null;

            renderLoading();

            var fetchOptions = {
                method: 'GET',
                headers: {
                    'Accept': 'application/json'
                }
            };
            if (activeAbortController) {
                fetchOptions.signal = activeAbortController.signal;
            }

            var fetchResult;
            try {
                fetchResult = fetchImpl(charactersUrl, fetchOptions);
            } catch (syncErr) {
                fetchResult = Promise.reject(syncErr);
            }

            var promise = Promise.resolve(fetchResult)
                .then(function (response) {
                    if (destroyed || mySeq !== requestSeq) {
                        return null;
                    }
                    if (!response || !response.ok) {
                        return parseJsonSafe(response).then(function (errorBody) {
                            if (destroyed || mySeq !== requestSeq) {
                                return null;
                            }
                            var msg = (errorBody && typeof errorBody.message === 'string' && errorBody.message.trim())
                                ? errorBody.message.trim()
                                : UNAVAILABLE_MESSAGE;
                            renderUnavailable(msg);
                            return null;
                        });
                    }

                    return parseJsonSafe(response).then(function (payload) {
                        if (destroyed || mySeq !== requestSeq) {
                            return null;
                        }
                        if (!payload || !Array.isArray(payload.items)) {
                            renderUnavailable(UNAVAILABLE_MESSAGE);
                            return null;
                        }
                        hasLoadedSuccess = true;
                        cachedItems = payload.items.slice();
                        renderItems(cachedItems);
                        return cachedItems;
                    });
                })
                .catch(function () {
                    if (destroyed || mySeq !== requestSeq) {
                        return null;
                    }
                    renderUnavailable(UNAVAILABLE_MESSAGE);
                    return null;
                })
                .finally(function () {
                    if (mySeq === requestSeq) {
                        inFlightPromise = null;
                        activeAbortController = null;
                    }
                });

            inFlightPromise = promise;
            return promise;
        }

        function selectTab(target) {
            if (destroyed) {
                return;
            }
            var showCharacters = target === 'characters';
            var selectedTab = showCharacters ? tabCharacters : tabEpisodes;
            var selectedPanel = showCharacters ? panelCharacters : panelEpisodes;
            var otherTab = showCharacters ? tabEpisodes : tabCharacters;
            var otherPanel = showCharacters ? panelEpisodes : panelCharacters;

            activeTab = showCharacters ? 'characters' : 'episodes';

            selectedTab.classList.add('is-active');
            selectedTab.setAttribute('aria-selected', 'true');
            selectedTab.setAttribute('tabindex', '0');
            selectedPanel.classList.add('is-active');
            selectedPanel.removeAttribute('hidden');

            otherTab.classList.remove('is-active');
            otherTab.setAttribute('aria-selected', 'false');
            otherTab.setAttribute('tabindex', '-1');
            otherPanel.classList.remove('is-active');
            otherPanel.setAttribute('hidden', '');

            if (showCharacters && !hasLoadedSuccess) {
                loadCharacters(false);
            }
        }

        function onEpisodesClick() {
            selectTab('episodes');
        }

        function onCharactersClick() {
            selectTab('characters');
        }

        function onEpisodesKeydown(e) {
            if (e.key === 'ArrowRight' || e.key === 'ArrowDown' || e.key === 'End') {
                e.preventDefault();
                if (typeof tabCharacters.focus === 'function') {
                    tabCharacters.focus();
                }
                selectTab('characters');
            } else if (e.key === 'Home') {
                e.preventDefault();
                if (typeof tabEpisodes.focus === 'function') {
                    tabEpisodes.focus();
                }
                selectTab('episodes');
            }
        }

        function onCharactersKeydown(e) {
            if (e.key === 'ArrowLeft' || e.key === 'ArrowUp' || e.key === 'Home') {
                e.preventDefault();
                if (typeof tabEpisodes.focus === 'function') {
                    tabEpisodes.focus();
                }
                selectTab('episodes');
            } else if (e.key === 'End') {
                e.preventDefault();
                if (typeof tabCharacters.focus === 'function') {
                    tabCharacters.focus();
                }
                selectTab('characters');
            }
        }

        tabEpisodes.addEventListener('click', onEpisodesClick);
        tabCharacters.addEventListener('click', onCharactersClick);
        tabEpisodes.addEventListener('keydown', onEpisodesKeydown);
        tabCharacters.addEventListener('keydown', onCharactersKeydown);

        // If the characters tab is somehow already active at init time, load lazily now.
        if (activeTab === 'characters') {
            loadCharacters(false);
        }

        return {
            selectTab: selectTab,
            loadCharacters: loadCharacters,
            getState: function () {
                return {
                    activeTab: activeTab,
                    hasLoadedSuccess: hasLoadedSuccess,
                    inFlight: inFlightPromise !== null,
                    cachedCount: cachedItems ? cachedItems.length : 0,
                    destroyed: destroyed
                };
            },
            destroy: function () {
                if (destroyed) {
                    return;
                }
                destroyed = true;
                requestSeq++;
                inFlightPromise = null;
                if (activeAbortController && typeof activeAbortController.abort === 'function') {
                    try {
                        activeAbortController.abort();
                    } catch (_) {
                        // Ignore abort errors
                    }
                }
                activeAbortController = null;
                tabEpisodes.removeEventListener('click', onEpisodesClick);
                tabCharacters.removeEventListener('click', onCharactersClick);
                tabEpisodes.removeEventListener('keydown', onEpisodesKeydown);
                tabCharacters.removeEventListener('keydown', onCharactersKeydown);
            }
        };
    }

    return {
        init: init,
        extractInitials: extractInitials,
        isSafeUrl: isSafeUrl
    };
}));
