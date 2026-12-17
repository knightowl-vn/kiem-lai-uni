/**
 * KiemLai Universe — Shared Community Post Card Renderer (MS-07B8.2.1 / MS-07B8.3.1)
 *
 * Responsibilities:
 * - Pure DOM creation for Community post cards (zero HTML injection for user data).
 * - Exact parity with canonical SSR post-card fragment.
 * - Renders author avatar with fallback, display name, handle, canonical profile link.
 * - Formats relative time via RelativeTime engine (never raw ISO string).
 * - Renders escaped caption and optional responsive image attachment.
 * - Renders reaction widget (authenticated) or read-only login link (guest).
 * - Renders comment count metric.
 * - Renders owner-only action menu (⋯ -> Chỉnh sửa bài viết) for authenticated author.
 * - Manages singleton post caption edit modal with CSRF, live counter, and in-place DOM update.
 */
(function (root, factory) {
    'use strict';
    if (typeof module === 'object' && typeof module.exports === 'object') {
        module.exports = factory();
    } else {
        const exports = factory();
        root.CommunityPostCard = exports;
        if (!root.KiemLai) {
            root.KiemLai = {};
        }
        root.KiemLai.CommunityPostCard = exports;
    }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
    'use strict';

    const defaultAvatar = '/images/default_avatar.jpg';

    let currentEditSessionId = 0;
    let activePostId = null;
    let activeCardEl = null;
    let activeOriginalCaption = null;
    let activeEditTrigger = null;
    let isSubmitting = false;

    let currentDeleteSessionId = 0;
    let activeDeletePostId = null;
    let activeDeleteCardEl = null;
    let activeDeleteTrigger = null;
    let isDeleting = false;

    let currentRevisionSessionId = 0;
    let activeRevisionPostId = null;
    let activeRevisionTrigger = null;
    let isFetchingRevisions = false;

    function createPostCardSvgIcon(doc, iconName, className, size) {
        const d = doc || (typeof document !== 'undefined' ? document : null);
        if (!d) return null;
        const svgNS = 'http://www.w3.org/2000/svg';
        const px = String(size || 16);
        if (typeof d.createElementNS === 'function') {
            const svg = d.createElementNS(svgNS, 'svg');
            svg.setAttribute('class', className ? ('kl-icon ' + className) : 'kl-icon');
            svg.setAttribute('width', px);
            svg.setAttribute('height', px);
            svg.setAttribute('viewBox', '0 0 24 24');
            svg.setAttribute('aria-hidden', 'true');
            if (iconName === 'ellipsis') {
                svg.setAttribute('fill', 'currentColor');
                [5, 12, 19].forEach(function (cx) {
                    const c = d.createElementNS(svgNS, 'circle');
                    c.setAttribute('cx', String(cx));
                    c.setAttribute('cy', '12');
                    c.setAttribute('r', '1.75');
                    svg.appendChild(c);
                });
                return svg;
            }
            svg.setAttribute('fill', 'none');
            svg.setAttribute('stroke', 'currentColor');
            svg.setAttribute('stroke-width', '1.75');
            svg.setAttribute('stroke-linecap', 'round');
            svg.setAttribute('stroke-linejoin', 'round');

            function addPath(tag, attrs) {
                const el = d.createElementNS(svgNS, tag);
                Object.keys(attrs).forEach(function (k) { el.setAttribute(k, attrs[k]); });
                svg.appendChild(el);
            }

            if (iconName === 'edit') {
                addPath('path', { d: 'M12 20h9' });
                addPath('path', { d: 'M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z' });
            } else if (iconName === 'trash') {
                addPath('polyline', { points: '3 6 5 6 21 6' });
                addPath('path', { d: 'M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2' });
            } else if (iconName === 'flag') {
                addPath('path', { d: 'M4 15s1-1 4-1 5 2 8 2 4-1 4-1V3s-1 1-4 1-5-2-8-2-4 1-4 1z' });
                addPath('line', { x1: '4', y1: '22', x2: '4', y2: '15' });
            } else if (iconName === 'thumbs-up') {
                addPath('path', { d: 'M7 10v12' });
                addPath('path', { d: 'M15 5.88 14 10h5.83a2 2 0 0 1 1.92 2.56l-2.33 8A2 2 0 0 1 17.5 22H4a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2h2.76a2 2 0 0 0 1.79-1.11L12 2a3.13 3.13 0 0 1 3 3.88Z' });
            } else if (iconName === 'comment') {
                addPath('path', { d: 'M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z' });
            } else if (iconName === 'lock') {
                addPath('rect', { x: '3', y: '11', width: '18', height: '11', rx: '2', ry: '2' });
                addPath('path', { d: 'M7 11V7a5 5 0 0 1 10 0v4' });
            }
            return svg;
        }
        const fallback = d.createElement('span');
        fallback.className = className ? ('kl-icon ' + className) : 'kl-icon';
        fallback.setAttribute('aria-hidden', 'true');
        return fallback;
    }

    const OVERLAY_EVENT = 'kl:overlay-open';
    const FOCUSABLE_SELECTOR = [
        'a[href]',
        'button:not([disabled])',
        'input:not([disabled]):not([type="hidden"])',
        'select:not([disabled])',
        'textarea:not([disabled])',
        '[tabindex]:not([tabindex="-1"])'
    ].join(', ');

    let modalInertRecords = [];
    let activeInertModal = null;

    function dispatchOverlayOpen(doc, source) {
        if (!doc || typeof doc.dispatchEvent !== 'function') return;
        try {
            const EventCtor = (typeof window !== 'undefined' && typeof window.CustomEvent === 'function')
                ? window.CustomEvent
                : (typeof CustomEvent === 'function' ? CustomEvent : null);
            if (EventCtor) {
                doc.dispatchEvent(new EventCtor(OVERLAY_EVENT, { detail: { source: source } }));
            } else {
                doc.dispatchEvent({ type: OVERLAY_EVENT, detail: { source: source } });
            }
        } catch (_) {
            try { doc.dispatchEvent({ type: OVERLAY_EVENT, detail: { source: source } }); } catch (_e) {}
        }
    }

    function isNonInteractiveTag(el) {
        const tag = el && el.tagName ? String(el.tagName).toUpperCase() : '';
        return tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META';
    }

    function isDisabledFieldsetDescendant(el) {
        if (!el) return false;
        let cur = el.parentElement || el.parentNode;
        while (cur && cur.nodeType !== 9) {
            const tag = cur.tagName ? String(cur.tagName).toUpperCase() : '';
            if (tag === 'FIELDSET' && (cur.disabled || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('disabled')))) {
                const firstLegend = typeof cur.querySelector === 'function' ? cur.querySelector('legend') : null;
                if (firstLegend && typeof firstLegend.contains === 'function' && firstLegend.contains(el)) {
                    cur = cur.parentElement || cur.parentNode;
                    continue;
                }
                return true;
            }
            cur = cur.parentElement || cur.parentNode;
        }
        return false;
    }

    function isElementVisible(el, win) {
        if (!el) return false;
        const w = win || (typeof window !== 'undefined' ? window : null);
        let cur = el;
        while (cur && cur.nodeType !== 9) {
            if (cur.hidden || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('hidden'))) return false;
            if (cur.inert || (typeof cur.hasAttribute === 'function' && cur.hasAttribute('inert'))) return false;
            if (typeof cur.getAttribute === 'function' && cur.getAttribute('aria-hidden') === 'true') return false;
            if (w && typeof w.getComputedStyle === 'function') {
                try {
                    const style = w.getComputedStyle(cur);
                    if (style && (style.display === 'none' || style.visibility === 'hidden')) return false;
                } catch (_) {}
            }
            cur = cur.parentElement || cur.parentNode;
        }
        return true;
    }

    function getFocusableElements(container, win) {
        if (!container || typeof container.querySelectorAll !== 'function') return [];
        const w = win || (typeof window !== 'undefined' ? window : null);
        return Array.from(container.querySelectorAll(FOCUSABLE_SELECTOR)).filter(function (el) {
            if (!el) return false;
            if (el.disabled || (typeof el.hasAttribute === 'function' && el.hasAttribute('disabled'))) return false;
            const tag = el.tagName ? String(el.tagName).toUpperCase() : '';
            if (tag === 'INPUT' && String(el.type || (typeof el.getAttribute === 'function' ? el.getAttribute('type') : '') || '').toLowerCase() === 'hidden') {
                return false;
            }
            const rawTabIdx = typeof el.getAttribute === 'function' ? el.getAttribute('tabindex') : null;
            if (rawTabIdx !== null && rawTabIdx !== '') {
                const parsed = parseInt(rawTabIdx, 10);
                if (!isNaN(parsed) && parsed < 0) return false;
            }
            if (isDisabledFieldsetDescendant(el)) return false;
            return isElementVisible(el, w);
        });
    }

    function releaseModalBackgroundInert(doc) {
        if (modalInertRecords.length > 0) {
            modalInertRecords.forEach(function (rec) {
                rec.el.inert = rec.prevProp;
                if (!rec.hadAttr && typeof rec.el.removeAttribute === 'function') {
                    rec.el.removeAttribute('inert');
                }
            });
            modalInertRecords = [];
        }
        activeInertModal = null;
        const d = doc || (typeof document !== 'undefined' ? document : null);
        if (d && d.body && d.body.classList) {
            d.body.classList.remove('has-community-modal-open');
        }
    }

    function applyModalBackgroundInert(modal, doc) {
        const d = doc || (modal ? modal.ownerDocument : null) || (typeof document !== 'undefined' ? document : null);
        releaseModalBackgroundInert(d);
        if (!modal || !d || !d.body || !d.body.children) return;
        activeInertModal = modal;
        Array.from(d.body.children).forEach(function (child) {
            if (!child || child === modal || isNonInteractiveTag(child)) return;
            if (typeof child.contains === 'function' && child.contains(modal)) return;
            const hadAttr = typeof child.hasAttribute === 'function' && child.hasAttribute('inert');
            const prevProp = Boolean(child.inert);
            modalInertRecords.push({ el: child, hadAttr: hadAttr, prevProp: prevProp });
            child.inert = true;
            if (typeof child.setAttribute === 'function') {
                child.setAttribute('inert', '');
            }
        });
        if (d.body.classList) {
            d.body.classList.add('has-community-modal-open');
        }
    }

    function restoreFocusSafely(target, doc) {
        if (target && typeof target.focus === 'function') {
            const connected = (typeof target.isConnected === 'boolean') ? target.isConnected : true;
            if (connected && isElementVisible(target)) {
                try { target.focus(); return; } catch (_) {}
            }
        }
        const d = doc || (typeof document !== 'undefined' ? document : null);
        if (!d || typeof d.querySelector !== 'function') return;
        const fallbacks = ['#communityComposerTrigger', '.community-back-link', '.community-title', 'main a, main button'];
        for (let i = 0; i < fallbacks.length; i++) {
            const fb = d.querySelector(fallbacks[i]);
            if (fb && isElementVisible(fb) && typeof fb.focus === 'function') {
                try { fb.focus(); return; } catch (_) {}
            }
        }
    }

    function trapModalFocus(modal, event, doc) {
        if (!modal || modal.hidden || !event || event.key !== 'Tab') return;
        const focusables = getFocusableElements(modal);
        if (focusables.length === 0) return;
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        const active = doc ? doc.activeElement : null;
        if (event.shiftKey) {
            if (active === first || !modal.contains || !modal.contains(active)) {
                if (typeof event.preventDefault === 'function') event.preventDefault();
                if (typeof last.focus === 'function') last.focus();
            }
        } else {
            if (active === last || !modal.contains || !modal.contains(active)) {
                if (typeof event.preventDefault === 'function') event.preventDefault();
                if (typeof first.focus === 'function') first.focus();
            }
        }
    }

    function resolveCurrentUserId(doc) {
        if (!doc) return null;
        const metaUser = doc.querySelector('meta[name="current-user-id"]');
        if (metaUser && metaUser.getAttribute('content')) {
            return metaUser.getAttribute('content');
        }
        const feedList = doc.getElementById('communityFeedList');
        if (feedList && feedList.getAttribute('data-current-user-id')) {
            return feedList.getAttribute('data-current-user-id');
        }
        const profileContainer = doc.querySelector('.community-profile-container');
        if (profileContainer && profileContainer.getAttribute('data-current-user-id')) {
            return profileContainer.getAttribute('data-current-user-id');
        }
        const permalinkContainer = doc.querySelector('.community-permalink-container');
        if (permalinkContainer && permalinkContainer.getAttribute('data-current-user-id')) {
            return permalinkContainer.getAttribute('data-current-user-id');
        }
        if (doc.body && doc.body.dataset && doc.body.dataset.currentUserId) {
            return doc.body.dataset.currentUserId;
        }
        return null;
    }

    function createPostCardElement(item, options) {
        if (!item || typeof item !== 'object') {
            throw new Error('item must be an object');
        }

        const opts = options || {};
        let isAuthenticated = false;
        if (typeof opts.isAuthenticated === 'boolean') {
            isAuthenticated = opts.isAuthenticated;
        } else if (typeof document !== 'undefined') {
            const feedList = document.getElementById('communityFeedList');
            const profileContainer = document.querySelector('.community-profile-container');
            const permalinkContainer = document.querySelector('.community-permalink-container');
            if (feedList && feedList.getAttribute('data-authenticated') === 'true') {
                isAuthenticated = true;
            } else if (profileContainer && profileContainer.getAttribute('data-authenticated') === 'true') {
                isAuthenticated = true;
            } else if (permalinkContainer && permalinkContainer.getAttribute('data-authenticated') === 'true') {
                isAuthenticated = true;
            } else if (document.body && document.body.dataset && document.body.dataset.authenticated === 'true') {
                isAuthenticated = true;
            }
        }

        let currentUserId = null;
        if (opts.currentUserId) {
            currentUserId = String(opts.currentUserId);
        } else if (typeof document !== 'undefined') {
            currentUserId = resolveCurrentUserId(document);
        }

        const isOwner = Boolean(
            isAuthenticated &&
            currentUserId &&
            item.authorUserId &&
            String(currentUserId) === String(item.authorUserId)
        );

        const article = document.createElement('article');
        article.className = 'community-post-card';
        article.setAttribute('data-post-id', item.id);
        if (item.authorUserId) {
            article.setAttribute('data-author-id', item.authorUserId);
        }

        // Header
        const header = document.createElement('header');
        header.className = 'post-header';

        const authorInfo = document.createElement('div');
        authorInfo.className = 'post-author-info';

        const hasHandle = item.authorPublicHandle && item.authorPublicHandle.trim().length > 0;
        const avatarUrl = (item.authorAvatarUrl && item.authorAvatarUrl.trim().length > 0)
            ? item.authorAvatarUrl
            : defaultAvatar;
        const displayName = (item.authorDisplayName && item.authorDisplayName.trim().length > 0)
            ? item.authorDisplayName
            : 'Người dùng';

        const avatarImg = document.createElement('img');
        avatarImg.className = 'post-author-avatar';
        avatarImg.src = avatarUrl;
        avatarImg.alt = 'Ảnh đại diện';
        avatarImg.onerror = function () {
            this.onerror = null;
            this.src = defaultAvatar;
        };

        if (hasHandle) {
            const avatarLink = document.createElement('a');
            avatarLink.className = 'post-author-avatar-link';
            avatarLink.href = '/community/@' + encodeURIComponent(item.authorPublicHandle);
            avatarLink.appendChild(avatarImg);
            authorInfo.appendChild(avatarLink);
        } else {
            authorInfo.appendChild(avatarImg);
        }

        const postMeta = document.createElement('div');
        postMeta.className = 'post-meta';

        const authorRow = document.createElement('div');
        authorRow.className = 'post-author-row';

        if (hasHandle) {
            const authorNameLink = document.createElement('a');
            authorNameLink.className = 'post-author-name';
            authorNameLink.href = '/community/@' + encodeURIComponent(item.authorPublicHandle);
            authorNameLink.textContent = displayName;
            authorRow.appendChild(authorNameLink);

            const handleSpan = document.createElement('span');
            handleSpan.className = 'post-author-handle';
            handleSpan.textContent = '@' + item.authorPublicHandle;
            authorRow.appendChild(handleSpan);
        } else {
            const authorNameSpan = document.createElement('span');
            authorNameSpan.className = 'post-author-name';
            authorNameSpan.textContent = displayName;
            authorRow.appendChild(authorNameSpan);
        }

        // Timestamp (Never exposes raw ISO text)
        const timeEl = document.createElement('time');
        timeEl.className = 'post-time';
        timeEl.setAttribute('datetime', item.publishedAt);
        timeEl.setAttribute('data-relative-time', '');
        if (typeof window !== 'undefined' && window.RelativeTime && typeof window.RelativeTime.format === 'function') {
            timeEl.textContent = window.RelativeTime.format(item.publishedAt);
        } else {
            timeEl.textContent = 'Vừa xong';
        }

        postMeta.appendChild(authorRow);
        postMeta.appendChild(timeEl);

        if (Number(item.contentVersion) > 0) {
            const editedBtn = document.createElement('button');
            editedBtn.type = 'button';
            editedBtn.className = 'post-edited-indicator';
            editedBtn.setAttribute('data-action', 'view-revisions');
            editedBtn.setAttribute('data-post-id', String(item.id));
            editedBtn.setAttribute('title', 'Xem lịch sử chỉnh sửa');
            editedBtn.textContent = 'Đã chỉnh sửa';
            postMeta.appendChild(editedBtn);
        }

        authorInfo.appendChild(postMeta);
        header.appendChild(authorInfo);

        // Owner action menu affordance (⋯ -> Chỉnh sửa bài viết)
        if (isOwner) {
            const actionsDropdown = document.createElement('div');
            actionsDropdown.className = 'post-actions-dropdown';

            const triggerBtn = document.createElement('button');
            triggerBtn.type = 'button';
            triggerBtn.className = 'post-actions-trigger';
            triggerBtn.setAttribute('data-action', 'toggle-post-menu');
            triggerBtn.setAttribute('aria-haspopup', 'menu');
            triggerBtn.setAttribute('aria-expanded', 'false');
            triggerBtn.setAttribute('aria-label', 'Tùy chọn bài viết');
            triggerBtn.title = 'Tùy chọn';

            const triggerIcon = createPostCardSvgIcon(document, 'ellipsis', '', 18);
            triggerBtn.appendChild(triggerIcon);
            actionsDropdown.appendChild(triggerBtn);

            const actionsMenu = document.createElement('div');
            actionsMenu.className = 'post-actions-menu';
            actionsMenu.setAttribute('role', 'menu');
            actionsMenu.hidden = true;

            const editBtn = document.createElement('button');
            editBtn.type = 'button';
            editBtn.className = 'post-actions-item';
            editBtn.setAttribute('role', 'menuitem');
            editBtn.setAttribute('data-action', 'edit-post');
            editBtn.setAttribute('data-post-id', String(item.id));

            const editIcon = createPostCardSvgIcon(document, 'edit', 'post-actions-icon', 15);
            editBtn.appendChild(editIcon);

            const editSpan = document.createElement('span');
            editSpan.textContent = 'Chỉnh sửa bài viết';
            editBtn.appendChild(editSpan);

            actionsMenu.appendChild(editBtn);

            const deleteBtn = document.createElement('button');
            deleteBtn.type = 'button';
            deleteBtn.className = 'post-actions-item post-actions-item--danger text-danger';
            deleteBtn.setAttribute('role', 'menuitem');
            deleteBtn.setAttribute('data-action', 'delete-post');
            deleteBtn.setAttribute('data-post-id', String(item.id));

            const deleteIcon = createPostCardSvgIcon(document, 'trash', 'post-actions-icon', 15);
            deleteBtn.appendChild(deleteIcon);

            const deleteSpan = document.createElement('span');
            deleteSpan.textContent = 'Xóa bài viết';
            deleteBtn.appendChild(deleteSpan);

            actionsMenu.appendChild(deleteBtn);
            actionsDropdown.appendChild(actionsMenu);
            header.appendChild(actionsDropdown);
        } else if (isAuthenticated) {
            const actionsDropdown = document.createElement('div');
            actionsDropdown.className = 'post-actions-dropdown';

            const triggerBtn = document.createElement('button');
            triggerBtn.type = 'button';
            triggerBtn.className = 'post-actions-trigger';
            triggerBtn.setAttribute('data-action', 'toggle-post-menu');
            triggerBtn.setAttribute('aria-haspopup', 'menu');
            triggerBtn.setAttribute('aria-expanded', 'false');
            triggerBtn.setAttribute('aria-label', 'Tùy chọn bài viết');
            triggerBtn.title = 'Tùy chọn';

            const triggerIcon = createPostCardSvgIcon(document, 'ellipsis', '', 18);
            triggerBtn.appendChild(triggerIcon);
            actionsDropdown.appendChild(triggerBtn);

            const actionsMenu = document.createElement('div');
            actionsMenu.className = 'post-actions-menu';
            actionsMenu.setAttribute('role', 'menu');
            actionsMenu.hidden = true;

            const reportBtn = document.createElement('button');
            reportBtn.type = 'button';
            reportBtn.className = 'post-actions-item post-actions-item--danger text-danger';
            reportBtn.setAttribute('role', 'menuitem');
            reportBtn.setAttribute('data-action', 'report-post');
            reportBtn.setAttribute('data-post-id', String(item.id));

            const reportIcon = createPostCardSvgIcon(document, 'flag', 'post-actions-icon', 15);
            reportBtn.appendChild(reportIcon);

            const reportSpan = document.createElement('span');
            reportSpan.textContent = 'Báo cáo bài viết';
            reportBtn.appendChild(reportSpan);

            actionsMenu.appendChild(reportBtn);
            actionsDropdown.appendChild(actionsMenu);
            header.appendChild(actionsDropdown);
        }

        article.appendChild(header);

        // Caption (Permalink Affordance, XSS-safe via textContent)
        const captionLink = document.createElement('a');
        captionLink.className = 'post-caption';
        captionLink.href = '/community/posts/' + encodeURIComponent(item.id);
        captionLink.textContent = item.caption;
        article.appendChild(captionLink);

        // Image attachment
        if (item.imageUrl && item.imageUrl.trim().length > 0) {
            const imgContainer = document.createElement('div');
            imgContainer.className = 'post-image-container';

            const postImg = document.createElement('img');
            postImg.className = 'post-image';
            postImg.src = item.imageUrl;
            postImg.alt = 'Ảnh đính kèm';
            postImg.loading = 'lazy';

            imgContainer.appendChild(postImg);
            article.appendChild(imgContainer);
        }

        // Footer
        const footer = document.createElement('footer');
        footer.className = 'post-footer';

        if (isAuthenticated) {
            // Authenticated: Reaction Picker widget for COMMUNITY_POST
            const reactionWidget = document.createElement('div');
            reactionWidget.className = 'kl-reaction-widget';
            reactionWidget.setAttribute('data-reaction-widget', '');
            reactionWidget.setAttribute('data-reaction-target-type', 'COMMUNITY_POST');
            reactionWidget.setAttribute('data-reaction-target-id', String(item.id));
            reactionWidget.setAttribute('data-reaction-total', String(item.reactionCount || 0));
            if (item.currentUserReaction) {
                reactionWidget.setAttribute('data-reaction-current', String(item.currentUserReaction));
            }
            footer.appendChild(reactionWidget);
        } else {
            // Guest: Read-only thumbs-up metric linking to login
            const guestLike = document.createElement('a');
            guestLike.className = 'post-metric post-metric--login-link';
            let returnTo = '/community';
            if (typeof window !== 'undefined' && window.location) {
                returnTo = encodeURIComponent(window.location.pathname + window.location.search);
            }
            guestLike.href = '/login?returnTo=' + returnTo;
            guestLike.title = 'Đăng nhập để thích';
            guestLike.setAttribute('aria-label', String(item.reactionCount || 0) + ' lượt thích — Đăng nhập để thích');

            const likeIcon = createPostCardSvgIcon(document, 'thumbs-up', 'post-metric-icon', 15);
            guestLike.appendChild(likeIcon);

            const likeCountSpan = document.createElement('span');
            likeCountSpan.className = 'post-metric-count';
            likeCountSpan.textContent = item.reactionCount || 0;
            guestLike.appendChild(likeCountSpan);
            footer.appendChild(guestLike);
        }

        // Comment toggle button
        const commentMetric = document.createElement('button');
        commentMetric.type = 'button';
        commentMetric.className = 'post-metric post-comment-toggle-btn';
        commentMetric.setAttribute('data-action', 'toggle-comments');
        commentMetric.setAttribute('data-post-id', String(item.id));
        commentMetric.setAttribute('aria-expanded', 'false');
        commentMetric.setAttribute('aria-label', String(item.commentCount || 0) + ' bình luận');
        commentMetric.title = 'Bình luận';

        const commentIcon = createPostCardSvgIcon(document, 'comment', 'post-metric-icon', 15);
        commentMetric.appendChild(commentIcon);

        const commentCountSpan = document.createElement('span');
        commentCountSpan.className = 'post-comment-count';
        commentCountSpan.textContent = item.commentCount || 0;
        commentMetric.appendChild(commentCountSpan);
        footer.appendChild(commentMetric);

        article.appendChild(footer);

        // Inline Comments Container (Lazy-loaded on first toggle)
        const commentsContainer = document.createElement('section');
        commentsContainer.className = 'post-comments-container';
        commentsContainer.setAttribute('data-post-comments', String(item.id));
        commentsContainer.hidden = true;
        article.appendChild(commentsContainer);

        return article;
    }

    // =========================================================================
    // Action Menu & Singleton Modal Management
    // =========================================================================

    function closeAllPostMenus(doc) {
        if (!doc) return;
        const menus = doc.querySelectorAll('.post-actions-menu');
        menus.forEach(menu => {
            menu.hidden = true;
        });
        const triggers = doc.querySelectorAll('.post-actions-trigger[aria-expanded="true"]');
        triggers.forEach(trigger => {
            trigger.setAttribute('aria-expanded', 'false');
        });
    }

    function togglePostMenu(triggerBtn) {
        if (!triggerBtn) return;
        const dropdown = triggerBtn.closest('.post-actions-dropdown');
        if (!dropdown) return;
        const menu = dropdown.querySelector('.post-actions-menu');
        if (!menu) return;

        const isCurrentlyOpen = !menu.hidden && triggerBtn.getAttribute('aria-expanded') === 'true';
        const doc = triggerBtn.ownerDocument || document;

        closeAllPostMenus(doc);

        if (!isCurrentlyOpen) {
            menu.hidden = false;
            triggerBtn.setAttribute('aria-expanded', 'true');
            dispatchOverlayOpen(doc, 'community-post-menu');
        }
    }

    function getOrCreateEditModal(doc) {
        if (!doc) return null;
        let modal = doc.getElementById('communityEditPostModal');
        if (modal) return modal;

        modal = doc.createElement('div');
        modal.id = 'communityEditPostModal';
        modal.className = 'kl-modal community-edit-modal';
        modal.setAttribute('role', 'dialog');
        modal.setAttribute('aria-modal', 'true');
        modal.setAttribute('aria-labelledby', 'communityEditModalTitle');
        modal.hidden = true;

        const backdrop = doc.createElement('div');
        backdrop.className = 'kl-modal-backdrop';
        backdrop.setAttribute('data-action', 'close-edit-modal');
        modal.appendChild(backdrop);

        const dialog = doc.createElement('div');
        dialog.className = 'kl-modal-dialog';

        const content = doc.createElement('div');
        content.className = 'kl-modal-content';

        const sheetHandle = doc.createElement('div');
        sheetHandle.className = 'kl-modal-sheet-handle';
        sheetHandle.setAttribute('aria-hidden', 'true');
        content.appendChild(sheetHandle);

        const header = doc.createElement('div');
        header.className = 'kl-modal-header';

        const title = doc.createElement('h2');
        title.id = 'communityEditModalTitle';
        title.className = 'kl-modal-title';
        title.textContent = 'Chỉnh sửa bài viết';
        header.appendChild(title);

        const closeBtn = doc.createElement('button');
        closeBtn.type = 'button';
        closeBtn.id = 'communityEditCloseBtn';
        closeBtn.className = 'kl-modal-close';
        closeBtn.setAttribute('data-action', 'close-edit-modal');
        closeBtn.setAttribute('aria-label', 'Đóng');
        closeBtn.textContent = '×';
        header.appendChild(closeBtn);
        content.appendChild(header);

        const form = doc.createElement('form');
        form.id = 'communityEditPostForm';
        form.className = 'community-edit-form';

        const body = doc.createElement('div');
        body.className = 'kl-modal-body';

        const alertDiv = doc.createElement('div');
        alertDiv.id = 'communityEditModalAlert';
        alertDiv.className = 'alert alert-danger';
        alertDiv.setAttribute('role', 'alert');
        alertDiv.hidden = true;
        body.appendChild(alertDiv);

        const label = doc.createElement('label');
        label.setAttribute('for', 'communityEditCaptionInput');
        label.className = 'visually-hidden';
        label.textContent = 'Nội dung bài viết';
        body.appendChild(label);

        const textarea = doc.createElement('textarea');
        textarea.id = 'communityEditCaptionInput';
        textarea.className = 'community-edit-textarea';
        textarea.rows = 4;
        textarea.maxLength = 2000;
        textarea.placeholder = 'Chia sẻ suy nghĩ của bạn...';
        body.appendChild(textarea);

        const charRow = doc.createElement('div');
        charRow.className = 'community-edit-char-row';

        const charCount = doc.createElement('span');
        charCount.id = 'communityEditCharCount';
        charCount.className = 'community-edit-char-count';
        charCount.textContent = '0 / 2000';
        charRow.appendChild(charCount);
        body.appendChild(charRow);

        // Read-only immutable image attachment notice (shown only when post has an image)
        const attachmentNotice = doc.createElement('div');
        attachmentNotice.id = 'communityEditAttachmentNotice';
        attachmentNotice.className = 'community-edit-attachment';
        attachmentNotice.hidden = true;

        const attachmentThumb = doc.createElement('img');
        attachmentThumb.id = 'communityEditAttachmentThumb';
        attachmentThumb.className = 'community-edit-attachment__thumb';
        attachmentThumb.src = '';
        attachmentThumb.alt = 'Ảnh đính kèm hiện tại';
        attachmentNotice.appendChild(attachmentThumb);

        const attachmentCopy = doc.createElement('div');
        attachmentCopy.className = 'community-edit-attachment__copy';

        const attachmentTitleRow = doc.createElement('div');
        attachmentTitleRow.className = 'community-edit-attachment__title';
        const lockIcon = createPostCardSvgIcon(doc, 'lock', 'community-edit-attachment__lock', 13);
        if (lockIcon) attachmentTitleRow.appendChild(lockIcon);
        const attachmentTitleText = doc.createElement('span');
        attachmentTitleText.textContent = 'Ảnh đính kèm';
        attachmentTitleRow.appendChild(attachmentTitleText);
        attachmentCopy.appendChild(attachmentTitleRow);

        const attachmentHint = doc.createElement('p');
        attachmentHint.className = 'community-edit-attachment__hint';
        attachmentHint.textContent = 'Không thể đổi hoặc xóa ảnh khi chỉnh sửa.';
        attachmentCopy.appendChild(attachmentHint);

        attachmentNotice.appendChild(attachmentCopy);
        body.appendChild(attachmentNotice);

        form.appendChild(body);

        const footer = doc.createElement('div');
        footer.className = 'kl-modal-footer';

        const cancelBtn = doc.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.id = 'communityEditCancelBtn';
        cancelBtn.className = 'btn btn-secondary';
        cancelBtn.setAttribute('data-action', 'close-edit-modal');
        cancelBtn.textContent = 'Hủy';
        footer.appendChild(cancelBtn);

        const submitBtn = doc.createElement('button');
        submitBtn.type = 'submit';
        submitBtn.id = 'communityEditSubmitBtn';
        submitBtn.className = 'btn btn-primary community-edit-save-btn';

        const submitText = doc.createElement('span');
        submitText.id = 'communityEditSubmitText';
        submitText.textContent = 'Lưu thay đổi';
        submitBtn.appendChild(submitText);

        const spinner = doc.createElement('span');
        spinner.id = 'communityEditSubmitSpinner';
        spinner.className = 'spinner-border spinner-border-sm ms-1';
        spinner.setAttribute('role', 'status');
        spinner.hidden = true;
        submitBtn.appendChild(spinner);

        footer.appendChild(submitBtn);
        form.appendChild(footer);
        content.appendChild(form);
        dialog.appendChild(content);
        modal.appendChild(dialog);

        textarea.addEventListener('input', function () {
            charCount.textContent = textarea.value.length + ' / 2000';
        });

        form.addEventListener('submit', handleEditSubmit);

        doc.body.appendChild(modal);
        return modal;
    }

    function setSubmittingState(modal, submitting) {
        isSubmitting = submitting;
        if (!modal) return;
        const submitBtn = modal.querySelector('#communityEditSubmitBtn');
        const spinner = modal.querySelector('#communityEditSubmitSpinner');
        const textarea = modal.querySelector('#communityEditCaptionInput');
        const cancelBtn = modal.querySelector('#communityEditCancelBtn') || modal.querySelector('.btn-secondary');
        const closeBtn = modal.querySelector('#communityEditCloseBtn') || modal.querySelector('.kl-modal-close');

        if (submitBtn) submitBtn.disabled = submitting;
        if (spinner) spinner.hidden = !submitting;
        if (textarea) textarea.disabled = submitting;
        if (cancelBtn) cancelBtn.disabled = submitting;
        if (closeBtn) closeBtn.disabled = submitting;
    }

    function openEditModal(postId, cardEl, doc) {
        if (isSubmitting) {
            return false;
        }

        const targetDoc = doc || (cardEl ? cardEl.ownerDocument : document);
        if (!targetDoc) return false;

        currentEditSessionId++;

        const modal = getOrCreateEditModal(targetDoc);
        activePostId = postId;
        activeCardEl = cardEl;
        activeEditTrigger = (cardEl && cardEl.querySelector('.post-actions-trigger')) || (targetDoc && targetDoc.activeElement) || null;

        const captionEl = cardEl ? cardEl.querySelector('.post-caption') : null;
        const currentCaption = captionEl ? (captionEl.textContent || '') : '';
        activeOriginalCaption = currentCaption;

        const textarea = modal.querySelector('#communityEditCaptionInput');
        const charCount = modal.querySelector('#communityEditCharCount');
        const alertDiv = modal.querySelector('#communityEditModalAlert');
        const attachmentNotice = modal.querySelector('#communityEditAttachmentNotice');
        const attachmentThumb = modal.querySelector('#communityEditAttachmentThumb');

        if (textarea) {
            textarea.value = currentCaption;
            if (charCount) {
                charCount.textContent = currentCaption.length + ' / 2000';
            }
        }
        if (attachmentNotice && attachmentThumb) {
            const postImg = cardEl ? cardEl.querySelector('.post-image') : null;
            const imgSrc = postImg ? (postImg.getAttribute('src') || postImg.src || '') : '';
            if (imgSrc) {
                attachmentThumb.src = imgSrc;
                attachmentNotice.hidden = false;
            } else {
                attachmentThumb.src = '';
                attachmentNotice.hidden = true;
            }
        }
        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }

        if (typeof window !== 'undefined' && window.CommunityComments && typeof window.CommunityComments.closeCommentsDrawer === 'function') {
            window.CommunityComments.closeCommentsDrawer();
        }

        setSubmittingState(modal, false);
        closeAllPostMenus(targetDoc);
        dispatchOverlayOpen(targetDoc, 'community-edit-modal');
        modal.hidden = false;
        applyModalBackgroundInert(modal, targetDoc);

        if (textarea && typeof textarea.focus === 'function') {
            textarea.focus();
        }
        return true;
    }

    function closeEditModal(doc) {
        if (isSubmitting) {
            return false;
        }

        const targetDoc = doc || document;
        const modal = targetDoc ? targetDoc.getElementById('communityEditPostModal') : null;
        if (modal) {
            modal.hidden = true;
            const alertDiv = modal.querySelector('#communityEditModalAlert');
            if (alertDiv) {
                alertDiv.textContent = '';
                alertDiv.hidden = true;
            }
            setSubmittingState(modal, false);
        }
        if (activeInertModal === modal) {
            releaseModalBackgroundInert(targetDoc);
        }
        const triggerToRestore = activeEditTrigger;
        currentEditSessionId++;
        activePostId = null;
        activeCardEl = null;
        activeOriginalCaption = null;
        activeEditTrigger = null;
        isSubmitting = false;
        restoreFocusSafely(triggerToRestore, targetDoc);
        return true;
    }

    async function handleEditSubmit(event) {
        if (event && typeof event.preventDefault === 'function') {
            event.preventDefault();
        }
        const doc = (event && event.target && event.target.ownerDocument) ? event.target.ownerDocument : document;
        const modal = doc.getElementById('communityEditPostModal');
        if (!modal || !activePostId || isSubmitting) return;

        const submittedSessionId = currentEditSessionId;
        const submittedPostId = activePostId;
        const submittedCardEl = activeCardEl;
        const originalCaption = (typeof activeOriginalCaption === 'string' && activeOriginalCaption)
            ? activeOriginalCaption
            : ((submittedCardEl && submittedCardEl.querySelector('.post-caption')) ? submittedCardEl.querySelector('.post-caption').textContent : '');

        const textarea = modal.querySelector('#communityEditCaptionInput');
        const alertDiv = modal.querySelector('#communityEditModalAlert');
        const newCaption = textarea ? textarea.value : '';

        // Client validation
        if (!newCaption || newCaption.trim().length === 0) {
            if (alertDiv) {
                alertDiv.textContent = 'Nội dung bài viết không được để trống.';
                alertDiv.hidden = false;
            }
            return;
        }

        if (newCaption.trim().length > 2000) {
            if (alertDiv) {
                alertDiv.textContent = 'Nội dung bài viết không được vượt quá 2000 ký tự.';
                alertDiv.hidden = false;
            }
            return;
        }

        setSubmittingState(modal, true);
        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }

        // Read CSRF meta
        const csrfTokenMeta = doc.querySelector('meta[name="_csrf"]');
        const csrfHeaderMeta = doc.querySelector('meta[name="_csrf_header"]');
        const csrfToken = csrfTokenMeta ? csrfTokenMeta.getAttribute('content') : null;
        const csrfHeader = csrfHeaderMeta ? csrfHeaderMeta.getAttribute('content') : null;

        const headers = {
            'Content-Type': 'application/json'
        };
        if (csrfToken && csrfHeader) {
            headers[csrfHeader] = csrfToken;
        }

        try {
            const fetchFn = (typeof globalThis !== 'undefined' && globalThis.fetch)
                ? globalThis.fetch.bind(globalThis)
                : (typeof window !== 'undefined' && window.fetch)
                    ? window.fetch.bind(window)
                    : null;

            if (!fetchFn) {
                throw new Error('fetch is not available');
            }

            const response = await fetchFn('/api/community/posts/' + encodeURIComponent(submittedPostId), {
                method: 'PATCH',
                headers: headers,
                body: JSON.stringify({ caption: newCaption })
            });

            // Discard stale response if edit session was closed or switched
            if (submittedSessionId !== currentEditSessionId) {
                return;
            }

            // 1. Explicit redirect handling (e.g. Spring Security 302 -> /login or /access-denied)
            const isRedirected = Boolean(
                response.redirected ||
                (response.url && (response.url.includes('/login') || response.url.includes('/access-denied')))
            );
            const urlStr = response.url || '';

            if (isRedirected || urlStr.includes('/login') || urlStr.includes('/access-denied')) {
                let redirectMsg = 'Yêu cầu không hợp lệ hoặc phiên làm việc đã hết hạn. Vui lòng tải lại trang.';
                if (urlStr.includes('/login')) {
                    redirectMsg = 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';
                } else if (urlStr.includes('/access-denied')) {
                    redirectMsg = 'Yêu cầu không hợp lệ hoặc phiên làm việc đã hết hạn. Vui lòng tải lại trang.';
                }
                if (alertDiv) {
                    alertDiv.textContent = redirectMsg;
                    alertDiv.hidden = false;
                }
                setSubmittingState(modal, false);
                return;
            }

            // 2. Content-Type verification
            let contentType = '';
            if (response.headers) {
                if (typeof response.headers.get === 'function') {
                    contentType = response.headers.get('content-type') || response.headers.get('Content-Type') || '';
                } else if (typeof response.headers === 'object') {
                    contentType = response.headers['content-type'] || response.headers['Content-Type'] || '';
                }
            }
            const isJson = contentType.includes('application/json');

            if (response.ok) {
                if (!isJson) {
                    if (alertDiv) {
                        alertDiv.textContent = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                        alertDiv.hidden = false;
                    }
                    setSubmittingState(modal, false);
                    return;
                }

                let updatedPost = null;
                try {
                    updatedPost = await response.json();
                } catch (_) {
                    if (alertDiv) {
                        alertDiv.textContent = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                        alertDiv.hidden = false;
                    }
                    setSubmittingState(modal, false);
                    return;
                }

                // Payload validation: object, matching id, string caption
                const isObject = typeof updatedPost === 'object' && updatedPost !== null;
                const hasMatchingId = isObject && String(updatedPost.id) === String(submittedPostId);
                const hasStringCaption = isObject && typeof updatedPost.caption === 'string';

                if (!isObject || !hasMatchingId || !hasStringCaption) {
                    if (alertDiv) {
                        alertDiv.textContent = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                        alertDiv.hidden = false;
                    }
                    setSubmittingState(modal, false);
                    return;
                }

                if (submittedSessionId !== currentEditSessionId) {
                    return;
                }

                if (submittedCardEl) {
                    const captionEl = submittedCardEl.querySelector('.post-caption');
                    if (captionEl) {
                        captionEl.textContent = updatedPost.caption;
                    }
                    if (Number(updatedPost.contentVersion) > 0) {
                        const postMeta = submittedCardEl.querySelector('.post-meta');
                        if (postMeta && !postMeta.querySelector('.post-edited-indicator')) {
                            const editedBtn = doc.createElement('button');
                            editedBtn.type = 'button';
                            editedBtn.className = 'post-edited-indicator';
                            editedBtn.setAttribute('data-action', 'view-revisions');
                            editedBtn.setAttribute('data-post-id', String(submittedPostId));
                            editedBtn.setAttribute('title', 'Xem lịch sử chỉnh sửa');
                            editedBtn.textContent = 'Đã chỉnh sửa';
                            const timeEl = postMeta.querySelector('.post-time');
                            const sublineParent = (timeEl && timeEl.parentNode) ? timeEl.parentNode : postMeta;
                            if (timeEl && timeEl.nextSibling && sublineParent.insertBefore) {
                                sublineParent.insertBefore(editedBtn, timeEl.nextSibling);
                            } else {
                                sublineParent.appendChild(editedBtn);
                            }
                        }
                    }

                    const isModerationPending = Boolean(updatedPost.pendingCaption) || (
                        newCaption.trim().length > 0 &&
                        originalCaption.trim().length > 0 &&
                        newCaption.trim() !== originalCaption.trim() &&
                        updatedPost.caption === originalCaption
                    );

                    if (isModerationPending) {
                        const composerModule = (typeof window !== 'undefined' && window.CommunityComposer)
                            ? window.CommunityComposer
                            : ((typeof globalThis !== 'undefined' && globalThis.CommunityComposer) ? globalThis.CommunityComposer : null);

                        if (composerModule && typeof composerModule.renderOwnPendingPost === 'function') {
                            composerModule.renderOwnPendingPost({
                                id: submittedPostId,
                                authorUserId: submittedCardEl.getAttribute('data-author-id'),
                                caption: updatedPost.caption,
                                pendingCaption: newCaption.trim(),
                                publishedAt: updatedPost.publishedAt || true
                            }, doc);
                        }
                    }
                }
                setSubmittingState(modal, false);
                closeEditModal(doc);
            } else {
                let errorMsg = 'Không thể cập nhật bài viết. Vui lòng thử lại.';
                if (isJson) {
                    try {
                        const errData = await response.json();
                        if (errData && errData.message) {
                            errorMsg = errData.message;
                        }
                    } catch (_) {
                        // Non-JSON or empty response body
                    }
                }

                if (response.status === 401) {
                    errorMsg = 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';
                } else if (response.status === 403) {
                    errorMsg = 'Bạn không có quyền chỉnh sửa bài viết này.';
                } else if (response.status === 404) {
                    errorMsg = 'Bài viết không tồn tại hoặc đã bị xóa.';
                }

                if (submittedSessionId !== currentEditSessionId) {
                    return;
                }

                if (alertDiv) {
                    alertDiv.textContent = errorMsg;
                    alertDiv.hidden = false;
                }
                setSubmittingState(modal, false);
            }
        } catch (err) {
            if (submittedSessionId !== currentEditSessionId) {
                return;
            }
            if (alertDiv) {
                alertDiv.textContent = 'Lỗi kết nối máy chủ. Vui lòng thử lại.';
                alertDiv.hidden = false;
            }
            setSubmittingState(modal, false);
        }
    }

    function getOrCreateDeleteModal(doc) {
        const targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        if (!targetDoc) return null;
        let modal = targetDoc.getElementById('communityDeletePostModal');
        if (modal) return modal;

        modal = targetDoc.createElement('div');
        modal.id = 'communityDeletePostModal';
        modal.className = 'kl-modal community-delete-modal';
        modal.hidden = true;
        modal.setAttribute('role', 'dialog');
        modal.setAttribute('aria-modal', 'true');
        modal.setAttribute('aria-labelledby', 'communityDeleteModalTitle');

        const backdrop = targetDoc.createElement('div');
        backdrop.className = 'kl-modal-backdrop';
        backdrop.setAttribute('data-action', 'close-delete-modal');
        modal.appendChild(backdrop);

        const dialog = targetDoc.createElement('div');
        dialog.className = 'kl-modal-dialog';

        const content = targetDoc.createElement('div');
        content.className = 'kl-modal-content';

        // Header
        const header = targetDoc.createElement('div');
        header.className = 'kl-modal-header';

        const titleWrap = targetDoc.createElement('div');
        titleWrap.className = 'kl-modal-title-group';

        const trashIcon = createPostCardSvgIcon(targetDoc, 'trash', 'kl-modal-title-icon kl-modal-title-icon--danger', 18);
        if (trashIcon) titleWrap.appendChild(trashIcon);

        const title = targetDoc.createElement('h3');
        title.id = 'communityDeleteModalTitle';
        title.className = 'kl-modal-title';
        title.textContent = 'Xóa bài viết';
        titleWrap.appendChild(title);
        header.appendChild(titleWrap);

        const closeBtn = targetDoc.createElement('button');
        closeBtn.type = 'button';
        closeBtn.id = 'communityDeleteCloseBtn';
        closeBtn.className = 'kl-modal-close';
        closeBtn.setAttribute('data-action', 'close-delete-modal');
        closeBtn.setAttribute('aria-label', 'Đóng');
        closeBtn.innerHTML = '&times;';
        header.appendChild(closeBtn);

        content.appendChild(header);

        // Body
        const body = targetDoc.createElement('div');
        body.className = 'kl-modal-body';

        const warningP = targetDoc.createElement('p');
        warningP.className = 'community-delete-warning';
        warningP.textContent = 'Bạn có chắc chắn muốn xóa bài viết này không? Bài viết và toàn bộ bình luận, cảm xúc liên quan sẽ bị xóa vĩnh viễn và không thể khôi phục.';
        body.appendChild(warningP);

        const alertDiv = targetDoc.createElement('div');
        alertDiv.id = 'communityDeleteModalAlert';
        alertDiv.className = 'alert alert-danger mb-0 mt-3';
        alertDiv.setAttribute('role', 'alert');
        alertDiv.hidden = true;
        body.appendChild(alertDiv);

        content.appendChild(body);

        // Footer
        const footer = targetDoc.createElement('div');
        footer.className = 'kl-modal-footer';

        const cancelBtn = targetDoc.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.id = 'communityDeleteCancelBtn';
        cancelBtn.className = 'btn btn-secondary';
        cancelBtn.setAttribute('data-action', 'cancel-delete');
        cancelBtn.textContent = 'Hủy';
        footer.appendChild(cancelBtn);

        const confirmBtn = targetDoc.createElement('button');
        confirmBtn.type = 'button';
        confirmBtn.id = 'communityDeleteConfirmBtn';
        confirmBtn.className = 'btn btn-danger community-delete-confirm-btn';
        confirmBtn.setAttribute('data-action', 'confirm-delete');

        const confirmText = targetDoc.createElement('span');
        confirmText.id = 'communityDeleteConfirmText';
        confirmText.textContent = 'Xóa vĩnh viễn';
        confirmBtn.appendChild(confirmText);

        const spinner = targetDoc.createElement('span');
        spinner.id = 'communityDeleteConfirmSpinner';
        spinner.className = 'spinner-border spinner-border-sm ms-1';
        spinner.setAttribute('role', 'status');
        spinner.hidden = true;
        confirmBtn.appendChild(spinner);

        footer.appendChild(confirmBtn);
        content.appendChild(footer);
        dialog.appendChild(content);
        modal.appendChild(dialog);

        if (targetDoc.body) {
            targetDoc.body.appendChild(modal);
        }
        return modal;
    }

    function setDeletingState(modal, deleting) {
        isDeleting = deleting;
        if (!modal) return;
        const confirmBtn = modal.querySelector('#communityDeleteConfirmBtn') || modal.querySelector('[data-action="confirm-delete"]');
        const spinner = modal.querySelector('#communityDeleteConfirmSpinner');
        const cancelBtn = modal.querySelector('#communityDeleteCancelBtn') || modal.querySelector('[data-action="cancel-delete"]');
        const closeBtn = modal.querySelector('#communityDeleteCloseBtn') || modal.querySelector('.kl-modal-close');

        if (confirmBtn) confirmBtn.disabled = deleting;
        if (spinner) spinner.hidden = !deleting;
        if (cancelBtn) cancelBtn.disabled = deleting;
        if (closeBtn) closeBtn.disabled = deleting;
    }

    function openDeleteModal(postId, cardEl, doc) {
        if (isDeleting) {
            return false;
        }

        const targetDoc = doc || (cardEl ? cardEl.ownerDocument : (typeof document !== 'undefined' ? document : null));
        if (!targetDoc) return false;

        currentDeleteSessionId++;

        const modal = getOrCreateDeleteModal(targetDoc);
        activeDeletePostId = postId;
        activeDeleteCardEl = cardEl;
        activeDeleteTrigger = (cardEl && cardEl.querySelector('.post-actions-trigger')) || (targetDoc && targetDoc.activeElement) || null;

        const alertDiv = modal ? modal.querySelector('#communityDeleteModalAlert') : null;
        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }

        if (typeof window !== 'undefined' && window.CommunityComments && typeof window.CommunityComments.closeCommentsDrawer === 'function') {
            window.CommunityComments.closeCommentsDrawer();
        }

        setDeletingState(modal, false);
        closeAllPostMenus(targetDoc);
        dispatchOverlayOpen(targetDoc, 'community-delete-modal');
        if (modal) {
            modal.hidden = false;
        }
        applyModalBackgroundInert(modal, targetDoc);

        // Safe destructive confirmation focus placement: focus Cancel (never destructive confirm)
        const cancelBtn = modal ? (modal.querySelector('#communityDeleteCancelBtn') || modal.querySelector('#communityDeleteCloseBtn')) : null;
        if (cancelBtn && typeof cancelBtn.focus === 'function') {
            cancelBtn.focus();
        }
        return true;
    }

    function closeDeleteModal(doc) {
        if (isDeleting) {
            return false;
        }

        const targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        const modal = targetDoc ? targetDoc.getElementById('communityDeletePostModal') : null;
        if (modal) {
            modal.hidden = true;
            const alertDiv = modal.querySelector('#communityDeleteModalAlert');
            if (alertDiv) {
                alertDiv.textContent = '';
                alertDiv.hidden = true;
            }
            setDeletingState(modal, false);
        }
        if (activeInertModal === modal) {
            releaseModalBackgroundInert(targetDoc);
        }
        const triggerToRestore = activeDeleteTrigger;
        currentDeleteSessionId++;
        activeDeletePostId = null;
        activeDeleteCardEl = null;
        activeDeleteTrigger = null;
        isDeleting = false;
        restoreFocusSafely(triggerToRestore, targetDoc);
        return true;
    }

    async function handleDeleteSubmit(event) {
        if (event && typeof event.preventDefault === 'function') {
            event.preventDefault();
        }
        const doc = (event && event.target && event.target.ownerDocument) ? event.target.ownerDocument : (typeof document !== 'undefined' ? document : null);
        if (!doc) return;
        const modal = doc.getElementById('communityDeletePostModal');
        if (!modal || !activeDeletePostId || isDeleting) return;

        const submittedSessionId = currentDeleteSessionId;
        const submittedPostId = activeDeletePostId;
        const submittedCardEl = activeDeleteCardEl;

        const alertDiv = modal.querySelector('#communityDeleteModalAlert');
        setDeletingState(modal, true);
        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }

        // Read CSRF meta
        const csrfTokenMeta = doc.querySelector('meta[name="_csrf"]');
        const csrfHeaderMeta = doc.querySelector('meta[name="_csrf_header"]');
        const csrfToken = csrfTokenMeta ? csrfTokenMeta.getAttribute('content') : null;
        const csrfHeader = csrfHeaderMeta ? csrfHeaderMeta.getAttribute('content') : null;

        const headers = {};
        if (csrfToken && csrfHeader) {
            headers[csrfHeader] = csrfToken;
        }

        try {
            const fetchFn = (typeof globalThis !== 'undefined' && globalThis.fetch)
                ? globalThis.fetch.bind(globalThis)
                : (typeof window !== 'undefined' && window.fetch)
                    ? window.fetch.bind(window)
                    : null;

            if (!fetchFn) {
                throw new Error('fetch is not available');
            }

            const response = await fetchFn('/api/community/posts/' + encodeURIComponent(submittedPostId), {
                method: 'DELETE',
                headers: headers
            });

            // Discard stale response if delete session was closed or switched
            if (submittedSessionId !== currentDeleteSessionId) {
                return;
            }

            // 1. Explicit redirect handling (e.g. Spring Security 302 -> /login or /access-denied)
            const isRedirected = Boolean(
                response.redirected ||
                (response.url && (response.url.includes('/login') || response.url.includes('/access-denied')))
            );
            const urlStr = response.url || '';

            if (isRedirected || urlStr.includes('/login') || urlStr.includes('/access-denied')) {
                let redirectMsg = 'Yêu cầu không hợp lệ hoặc phiên làm việc đã hết hạn. Vui lòng tải lại trang.';
                if (urlStr.includes('/login')) {
                    redirectMsg = 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';
                } else if (urlStr.includes('/access-denied')) {
                    redirectMsg = 'Yêu cầu không hợp lệ hoặc phiên làm việc đã hết hạn. Vui lòng tải lại trang.';
                }
                if (alertDiv) {
                    alertDiv.textContent = redirectMsg;
                    alertDiv.hidden = false;
                }
                setDeletingState(modal, false);
                return;
            }

            // 2. Strict 204 No Content verification (200, 201, 202 are NOT success)
            if (response.status === 204) {
                if (submittedSessionId !== currentDeleteSessionId) {
                    return;
                }

                // Remove all matching cards from DOM (handles multiple cards of same post if present)
                const matchingCards = doc.querySelectorAll('.community-post-card[data-post-id="' + submittedPostId + '"]');
                if (matchingCards.length > 0) {
                    matchingCards.forEach(function (card) {
                        card.remove();
                    });
                } else if (submittedCardEl && submittedCardEl.parentNode) {
                    submittedCardEl.remove();
                }

                // Check permalink container: redirect to /community after canonical 204
                const permalinkContainer = doc.querySelector('.community-permalink-container');
                if (permalinkContainer) {
                    setDeletingState(modal, false);
                    closeDeleteModal(doc);
                    if (typeof window !== 'undefined' && window.location) {
                        window.location.href = '/community';
                    }
                    return;
                }

                // Update Feed empty state if on feed page
                const feedList = doc.getElementById('communityFeedList');
                if (feedList) {
                    const remainingFeedCards = feedList.querySelectorAll('.community-post-card');
                    if (remainingFeedCards.length === 0) {
                        const emptyFeedMsg = doc.getElementById('emptyFeedMessage') || feedList.querySelector('.empty-feed-card');
                        if (emptyFeedMsg) {
                            emptyFeedMsg.hidden = false;
                        }
                    }
                }

                // Update Profile empty state if on profile page
                const profileContainer = doc.querySelector('.community-profile-container');
                if (profileContainer) {
                    const remainingProfileCards = profileContainer.querySelectorAll('.community-post-card');
                    if (remainingProfileCards.length === 0) {
                        const emptyProfileMsg = profileContainer.querySelector('.empty-feed-card');
                        if (emptyProfileMsg) {
                            emptyProfileMsg.hidden = false;
                        }
                    }
                }

                setDeletingState(modal, false);
                closeDeleteModal(doc);
            } else {
                // Non-204 Failure classification
                let errorMsg = 'Không thể xóa bài viết. Vui lòng thử lại.';

                if (response.status === 401) {
                    errorMsg = 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';
                } else if (response.status === 403) {
                    errorMsg = 'Bạn không có quyền xóa bài viết này.';
                } else if (response.status === 404) {
                    errorMsg = 'Bài viết không tồn tại hoặc đã bị xóa.';
                } else if (response.status >= 200 && response.status < 300) {
                    // Unexpected 2xx (200, 201, 202) is invalid server response for DELETE
                    errorMsg = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                } else {
                    let contentType = '';
                    if (response.headers) {
                        if (typeof response.headers.get === 'function') {
                            contentType = response.headers.get('content-type') || response.headers.get('Content-Type') || '';
                        } else if (typeof response.headers === 'object') {
                            contentType = response.headers['content-type'] || response.headers['Content-Type'] || '';
                        }
                    }
                    const isJson = contentType.includes('application/json');

                    if (isJson) {
                        try {
                            const errData = await response.json();
                            if (errData && typeof errData === 'object' && typeof errData.message === 'string' && errData.message.trim().length > 0) {
                                errorMsg = errData.message;
                            }
                        } catch (_) {
                            // Malformed JSON: do not expose SyntaxError; retain generic error message
                            errorMsg = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                        }
                    } else {
                        // Arbitrary HTML or unexpected non-JSON response
                        errorMsg = 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.';
                    }
                }

                if (submittedSessionId !== currentDeleteSessionId) {
                    return;
                }

                if (alertDiv) {
                    alertDiv.textContent = errorMsg;
                    alertDiv.hidden = false;
                }
                setDeletingState(modal, false);
            }
        } catch (err) {
            if (submittedSessionId !== currentDeleteSessionId) {
                return;
            }
            if (alertDiv) {
                alertDiv.textContent = 'Lỗi kết nối máy chủ. Vui lòng thử lại.';
                alertDiv.hidden = false;
            }
            setDeletingState(modal, false);
        }
    }

    function getOrCreateRevisionModal(targetDoc) {
        if (!targetDoc) return null;
        let modal = targetDoc.getElementById('communityRevisionHistoryModal');
        if (modal) return modal;

        modal = targetDoc.createElement('div');
        modal.id = 'communityRevisionHistoryModal';
        modal.className = 'kl-modal community-history-modal';
        modal.hidden = true;
        modal.setAttribute('role', 'dialog');
        modal.setAttribute('aria-modal', 'true');
        modal.setAttribute('aria-labelledby', 'communityRevisionModalTitle');

        const backdrop = targetDoc.createElement('div');
        backdrop.className = 'kl-modal-backdrop';
        backdrop.setAttribute('data-action', 'close-revision-modal');
        modal.appendChild(backdrop);

        const dialog = targetDoc.createElement('div');
        dialog.className = 'kl-modal-dialog';

        const content = targetDoc.createElement('div');
        content.className = 'kl-modal-content';

        // Header
        const header = targetDoc.createElement('div');
        header.className = 'kl-modal-header';

        const title = targetDoc.createElement('h3');
        title.id = 'communityRevisionModalTitle';
        title.className = 'kl-modal-title';
        title.textContent = 'Lịch sử chỉnh sửa';
        header.appendChild(title);

        const closeBtn = targetDoc.createElement('button');
        closeBtn.type = 'button';
        closeBtn.id = 'communityRevisionCloseBtn';
        closeBtn.className = 'kl-modal-close';
        closeBtn.setAttribute('data-action', 'close-revision-modal');
        closeBtn.setAttribute('aria-label', 'Đóng');
        closeBtn.textContent = '×';
        header.appendChild(closeBtn);

        content.appendChild(header);

        // Body
        const body = targetDoc.createElement('div');
        body.className = 'kl-modal-body';

        const alertDiv = targetDoc.createElement('div');
        alertDiv.id = 'communityRevisionModalAlert';
        alertDiv.className = 'alert alert-danger mb-3';
        alertDiv.setAttribute('role', 'alert');
        alertDiv.hidden = true;
        body.appendChild(alertDiv);

        const spinner = targetDoc.createElement('div');
        spinner.id = 'communityRevisionModalSpinner';
        spinner.className = 'text-center py-4';
        spinner.hidden = true;
        const spinnerBorder = targetDoc.createElement('span');
        spinnerBorder.className = 'spinner-border text-primary';
        spinnerBorder.setAttribute('role', 'status');
        const spinnerText = targetDoc.createElement('span');
        spinnerText.className = 'visually-hidden';
        spinnerText.textContent = 'Đang tải...';
        spinnerBorder.appendChild(spinnerText);
        spinner.appendChild(spinnerBorder);
        body.appendChild(spinner);

        const listContainer = targetDoc.createElement('div');
        listContainer.id = 'communityRevisionList';
        listContainer.className = 'community-revision-list';
        body.appendChild(listContainer);

        content.appendChild(body);

        // Footer
        const footer = targetDoc.createElement('div');
        footer.className = 'kl-modal-footer';

        const footerCloseBtn = targetDoc.createElement('button');
        footerCloseBtn.type = 'button';
        footerCloseBtn.id = 'communityRevisionFooterCloseBtn';
        footerCloseBtn.className = 'btn btn-secondary';
        footerCloseBtn.setAttribute('data-action', 'close-revision-modal');
        footerCloseBtn.textContent = 'Đóng';
        footer.appendChild(footerCloseBtn);

        content.appendChild(footer);
        dialog.appendChild(content);
        modal.appendChild(dialog);

        if (targetDoc.body) {
            targetDoc.body.appendChild(modal);
        }
        return modal;
    }

    function showRevisionError(modal, message) {
        if (!modal) return;
        const alertDiv = modal.querySelector('#communityRevisionModalAlert');
        const spinner = modal.querySelector('#communityRevisionModalSpinner');
        const listContainer = modal.querySelector('#communityRevisionList');
        if (spinner) spinner.hidden = true;
        if (listContainer) listContainer.innerHTML = '';
        if (alertDiv) {
            alertDiv.textContent = message;
            alertDiv.hidden = false;
        }
    }

    function renderRevisionList(modal, revisions, doc) {
        if (!modal) return;
        const alertDiv = modal.querySelector('#communityRevisionModalAlert');
        const spinner = modal.querySelector('#communityRevisionModalSpinner');
        const listContainer = modal.querySelector('#communityRevisionList');
        if (spinner) spinner.hidden = true;
        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }
        if (!listContainer) return;
        listContainer.innerHTML = '';

        const targetDoc = doc || modal.ownerDocument || (typeof document !== 'undefined' ? document : null);
        if (!Array.isArray(revisions) || revisions.length === 0) {
            const emptyP = targetDoc.createElement('p');
            emptyP.className = 'text-muted text-center py-3 mb-0';
            emptyP.textContent = 'Chưa có lịch sử chỉnh sửa.';
            listContainer.appendChild(emptyP);
            return;
        }

        revisions.forEach(function (rev) {
            const itemDiv = targetDoc.createElement('div');
            itemDiv.className = 'community-history-item';

            const headerDiv = targetDoc.createElement('div');
            headerDiv.className = 'community-history-item-header';

            const versionBadge = targetDoc.createElement('span');
            versionBadge.className = 'community-history-version-badge';
            versionBadge.textContent = 'Phiên bản #' + rev.revisionNumber;
            headerDiv.appendChild(versionBadge);

            const timeSpan = targetDoc.createElement('time');
            timeSpan.className = 'community-history-time';
            if (rev.editedAt) {
                timeSpan.setAttribute('datetime', rev.editedAt);
                if (typeof window !== 'undefined' && window.RelativeTime && typeof window.RelativeTime.format === 'function') {
                    timeSpan.textContent = window.RelativeTime.format(rev.editedAt);
                } else {
                    timeSpan.textContent = rev.editedAt;
                }
            }
            headerDiv.appendChild(timeSpan);
            itemDiv.appendChild(headerDiv);

            // Previous caption
            const prevLabel = targetDoc.createElement('div');
            prevLabel.className = 'community-history-caption-label text-muted';
            prevLabel.textContent = 'Nội dung trước:';
            itemDiv.appendChild(prevLabel);

            const prevBox = targetDoc.createElement('div');
            prevBox.className = 'community-history-caption-box mb-2';
            prevBox.textContent = rev.previousCaption != null ? rev.previousCaption : '';
            itemDiv.appendChild(prevBox);

            // Current caption
            const nextLabel = targetDoc.createElement('div');
            nextLabel.className = 'community-history-caption-label text-muted';
            nextLabel.textContent = 'Nội dung sau:';
            itemDiv.appendChild(nextLabel);

            const nextBox = targetDoc.createElement('div');
            nextBox.className = 'community-history-caption-box';
            nextBox.textContent = rev.caption != null ? rev.caption : '';
            itemDiv.appendChild(nextBox);

            listContainer.appendChild(itemDiv);
        });
    }

    function classifyRevisionResponse(response, bodyText) {
        if (!response) {
            return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
        }

        // 1. Explicit redirect handling (e.g. Spring Security 302 -> /login or /access-denied)
        const isRedirected = Boolean(
            response.redirected ||
            (response.url && (response.url.includes('/login') || response.url.includes('/access-denied')))
        );
        const urlStr = response.url || '';
        if (isRedirected || urlStr.includes('/login') || urlStr.includes('/access-denied')) {
            if (urlStr.includes('/login')) {
                return { success: false, message: 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.' };
            }
            return { success: false, message: 'Yêu cầu không hợp lệ hoặc phiên làm việc đã hết hạn. Vui lòng tải lại trang.' };
        }

        // 2. HTTP Status classification
        if (response.status === 401) {
            return { success: false, message: 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.' };
        }
        if (response.status === 403) {
            return { success: false, message: 'Bạn không có quyền xem lịch sử chỉnh sửa của bài viết này.' };
        }
        if (response.status === 404) {
            return { success: false, message: 'Bài viết không còn tồn tại hoặc đã bị xóa.' };
        }
        if (response.status >= 500 && response.status < 600) {
            return { success: false, message: 'Không thể tải lịch sử chỉnh sửa. Vui lòng thử lại sau.' };
        }

        // Must be exactly 200 OK (reject any other 2xx, 3xx, 4xx)
        if (response.status !== 200) {
            return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
        }

        // 3. Content-Type check (must include application/json)
        const contentType = response.headers && typeof response.headers.get === 'function'
            ? (response.headers.get('content-type') || '')
            : '';
        if (!contentType.includes('application/json')) {
            return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
        }

        // 4. Parse JSON
        let data;
        try {
            if (typeof bodyText === 'string') {
                data = JSON.parse(bodyText);
            } else if (bodyText && typeof bodyText === 'object') {
                data = bodyText;
            } else {
                return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
            }
        } catch (_) {
            return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
        }

        // 5. Must be a JSON array
        if (!Array.isArray(data)) {
            return { success: false, message: 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.' };
        }

        return { success: true, data: data };
    }

    async function fetchRevisions(postId, sessionId, modal, doc) {
        isFetchingRevisions = true;
        let response;
        try {
            const fetchFn = (typeof globalThis !== 'undefined' && globalThis.fetch)
                ? globalThis.fetch.bind(globalThis)
                : (typeof window !== 'undefined' && window.fetch)
                    ? window.fetch.bind(window)
                    : null;

            if (!fetchFn) {
                throw new Error('fetch is not available');
            }

            response = await fetchFn('/api/community/posts/' + encodeURIComponent(postId) + '/revisions', {
                method: 'GET',
                headers: {
                    'Accept': 'application/json'
                }
            });
        } catch (_) {
            if (sessionId !== currentRevisionSessionId) {
                return;
            }
            isFetchingRevisions = false;
            showRevisionError(modal, 'Không thể kết nối đến máy chủ. Vui lòng kiểm tra mạng.');
            return;
        }

        if (sessionId !== currentRevisionSessionId) {
            return;
        }

        let bodyText = '';
        try {
            if (response && typeof response.text === 'function') {
                bodyText = await response.text();
            } else if (response && typeof response.json === 'function') {
                bodyText = await response.json();
            }
        } catch (_) {
            if (sessionId !== currentRevisionSessionId) return;
            isFetchingRevisions = false;
            showRevisionError(modal, 'Phản hồi máy chủ không hợp lệ. Vui lòng thử lại.');
            return;
        }

        if (sessionId !== currentRevisionSessionId) {
            return;
        }

        isFetchingRevisions = false;
        const result = classifyRevisionResponse(response, bodyText);
        if (result.success) {
            renderRevisionList(modal, result.data, doc);
        } else {
            showRevisionError(modal, result.message);
        }
    }

    function openRevisionModal(postId, triggerEl, doc) {
        const targetDoc = doc || (triggerEl ? triggerEl.ownerDocument : (typeof document !== 'undefined' ? document : null));
        if (!targetDoc || !postId) return false;

        currentRevisionSessionId++;
        const thisSessionId = currentRevisionSessionId;
        activeRevisionPostId = postId;
        activeRevisionTrigger = triggerEl || null;

        const modal = getOrCreateRevisionModal(targetDoc);
        const alertDiv = modal.querySelector('#communityRevisionModalAlert');
        const spinner = modal.querySelector('#communityRevisionModalSpinner');
        const listContainer = modal.querySelector('#communityRevisionList');

        if (alertDiv) {
            alertDiv.textContent = '';
            alertDiv.hidden = true;
        }
        if (listContainer) {
            listContainer.innerHTML = '';
        }
        if (spinner) {
            spinner.hidden = false;
        }

        closeAllPostMenus(targetDoc);
        dispatchOverlayOpen(targetDoc, 'community-revision-modal');
        modal.hidden = false;
        applyModalBackgroundInert(modal, targetDoc);

        const closeBtn = modal.querySelector('#communityRevisionCloseBtn');
        if (closeBtn && typeof closeBtn.focus === 'function') {
            closeBtn.focus();
        }

        fetchRevisions(postId, thisSessionId, modal, targetDoc);
        return true;
    }

    function closeRevisionModal(doc) {
        const targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        const modal = targetDoc ? targetDoc.getElementById('communityRevisionHistoryModal') : null;
        if (modal) {
            modal.hidden = true;
            const alertDiv = modal.querySelector('#communityRevisionModalAlert');
            const spinner = modal.querySelector('#communityRevisionModalSpinner');
            const listContainer = modal.querySelector('#communityRevisionList');
            if (alertDiv) {
                alertDiv.textContent = '';
                alertDiv.hidden = true;
            }
            if (spinner) {
                spinner.hidden = true;
            }
            if (listContainer) {
                listContainer.innerHTML = '';
            }
        }
        if (activeInertModal === modal) {
            releaseModalBackgroundInert(targetDoc);
        }

        const triggerToRestore = activeRevisionTrigger;

        currentRevisionSessionId++;
        activeRevisionPostId = null;
        activeRevisionTrigger = null;
        isFetchingRevisions = false;

        restoreFocusSafely(triggerToRestore, targetDoc);

        return true;
    }

    let customReportModal = null;

    function setReportModalImplementation(impl) {
        customReportModal = impl;
    }

    function resolveReportModal(doc) {
        if (customReportModal) {
            return customReportModal;
        }
        if (typeof window !== 'undefined') {
            if (window.CommentReportModal) return window.CommentReportModal;
            if (window.KiemLai && window.KiemLai.CommentReportModal) return window.KiemLai.CommentReportModal;
        }
        if (typeof globalThis !== 'undefined') {
            if (globalThis.CommentReportModal) return globalThis.CommentReportModal;
            if (globalThis.KiemLai && globalThis.KiemLai.CommentReportModal) return globalThis.KiemLai.CommentReportModal;
        }
        return null;
    }

    function openReportModal(postId, triggerEl, doc) {
        if (!postId) return false;
        const targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        const modal = resolveReportModal(targetDoc);
        if (!modal || typeof modal.open !== 'function') {
            return false;
        }
        if (targetDoc) {
            closeAllPostMenus(targetDoc);
            dispatchOverlayOpen(targetDoc, 'community-report-modal');
        }
        const submitUrl = '/api/community/posts/' + encodeURIComponent(postId) + '/reports';
        return modal.open({
            commentId: String(postId),
            submitUrl: submitUrl,
            contextLabel: 'bài viết',
            triggerEl: triggerEl || null,
            doc: targetDoc
        });
    }

    function initDelegation(doc) {
        const targetDoc = doc || (typeof document !== 'undefined' ? document : null);
        if (!targetDoc || targetDoc._communityDelegationInitialized) return;
        targetDoc._communityDelegationInitialized = true;

        targetDoc.addEventListener('click', function (e) {
            const target = e.target;
            if (!target) return;

            // 1. Toggle action menu trigger
            const trigger = target.closest ? target.closest('[data-action="toggle-post-menu"]') : null;
            if (trigger) {
                e.preventDefault();
                e.stopPropagation();
                togglePostMenu(trigger);
                return;
            }

            // 2. Edit post item click
            const editBtn = target.closest ? target.closest('[data-action="edit-post"]') : null;
            if (editBtn) {
                e.preventDefault();
                e.stopPropagation();
                if (isSubmitting || isDeleting) return;
                const cardEl = editBtn.closest('.community-post-card');
                const postId = editBtn.getAttribute('data-post-id') || (cardEl ? cardEl.getAttribute('data-post-id') : null);
                if (postId && cardEl) {
                    openEditModal(postId, cardEl, targetDoc);
                }
                return;
            }

            // 3. Delete post item click
            const deleteBtn = target.closest ? target.closest('[data-action="delete-post"]') : null;
            if (deleteBtn) {
                e.preventDefault();
                e.stopPropagation();
                if (isDeleting || isSubmitting) return;
                const cardEl = deleteBtn.closest('.community-post-card');
                const postId = deleteBtn.getAttribute('data-post-id') || (cardEl ? cardEl.getAttribute('data-post-id') : null);
                if (postId && cardEl) {
                    openDeleteModal(postId, cardEl, targetDoc);
                }
                return;
            }

            // 3b. Report post item click
            const reportBtn = target.closest ? target.closest('[data-action="report-post"]') : null;
            if (reportBtn) {
                e.preventDefault();
                e.stopPropagation();
                closeAllPostMenus(targetDoc);
                const cardEl = reportBtn.closest('.community-post-card');
                const postId = reportBtn.getAttribute('data-post-id') || (cardEl ? cardEl.getAttribute('data-post-id') : null);
                if (postId) {
                    openReportModal(postId, reportBtn, targetDoc);
                }
                return;
            }

            // 4. Close edit modal click
            const closeBtn = target.closest ? target.closest('[data-action="close-edit-modal"]') : null;
            if (closeBtn) {
                e.preventDefault();
                if (isSubmitting) return;
                closeEditModal(targetDoc);
                return;
            }

            // 5. Close delete modal click
            const closeDeleteBtn = target.closest ? target.closest('[data-action="close-delete-modal"], [data-action="cancel-delete"]') : null;
            if (closeDeleteBtn) {
                e.preventDefault();
                if (isDeleting) return;
                closeDeleteModal(targetDoc);
                return;
            }

            // 6. Confirm delete click
            const confirmDeleteBtn = target.closest ? target.closest('[data-action="confirm-delete"]') : null;
            if (confirmDeleteBtn) {
                e.preventDefault();
                handleDeleteSubmit(e);
                return;
            }

            // 7. View revisions click
            const viewRevBtn = target.closest ? target.closest('[data-action="view-revisions"]') : null;
            if (viewRevBtn) {
                e.preventDefault();
                e.stopPropagation();
                const cardEl = viewRevBtn.closest('.community-post-card');
                const postId = viewRevBtn.getAttribute('data-post-id') || (cardEl ? cardEl.getAttribute('data-post-id') : null);
                if (postId) {
                    openRevisionModal(postId, viewRevBtn, targetDoc);
                }
                return;
            }

            // 8. Close revision modal click
            const closeRevBtn = target.closest ? target.closest('[data-action="close-revision-modal"]') : null;
            if (closeRevBtn) {
                e.preventDefault();
                closeRevisionModal(targetDoc);
                return;
            }

            // 9. Outside clicks close open dropdown menus
            if (!target.closest || !target.closest('.post-actions-dropdown')) {
                closeAllPostMenus(targetDoc);
            }
        });

        targetDoc.addEventListener(OVERLAY_EVENT, function (e) {
            const src = e && e.detail ? e.detail.source : null;
            if (src !== 'community-post-menu') {
                closeAllPostMenus(targetDoc);
            }
            if (src !== 'community-edit-modal' && !isSubmitting) {
                const editM = targetDoc.getElementById('communityEditPostModal');
                if (editM && !editM.hidden) closeEditModal(targetDoc);
            }
            if (src !== 'community-delete-modal' && !isDeleting) {
                const delM = targetDoc.getElementById('communityDeletePostModal');
                if (delM && !delM.hidden) closeDeleteModal(targetDoc);
            }
            if (src !== 'community-revision-modal') {
                const revM = targetDoc.getElementById('communityRevisionHistoryModal');
                if (revM && !revM.hidden) closeRevisionModal(targetDoc);
            }
        });

        targetDoc.addEventListener('focusin', function (e) {
            if (!activeInertModal || activeInertModal.hidden) return;
            const target = e && e.target;
            if (!target || (typeof activeInertModal.contains === 'function' && activeInertModal.contains(target))) {
                return;
            }
            const focusables = getFocusableElements(activeInertModal);
            if (focusables.length > 0 && typeof focusables[0].focus === 'function') {
                focusables[0].focus();
            }
        });

        targetDoc.addEventListener('keydown', function (e) {
            if (e.key === 'Tab') {
                const revModal = targetDoc.getElementById('communityRevisionHistoryModal');
                if (revModal && !revModal.hidden) {
                    trapModalFocus(revModal, e, targetDoc);
                    return;
                }
                const deleteModal = targetDoc.getElementById('communityDeletePostModal');
                if (deleteModal && !deleteModal.hidden) {
                    trapModalFocus(deleteModal, e, targetDoc);
                    return;
                }
                const editModal = targetDoc.getElementById('communityEditPostModal');
                if (editModal && !editModal.hidden) {
                    trapModalFocus(editModal, e, targetDoc);
                    return;
                }
            }
            if (e.key === 'Escape' || e.keyCode === 27) {
                const revModal = targetDoc.getElementById('communityRevisionHistoryModal');
                if (revModal && !revModal.hidden) {
                    closeRevisionModal(targetDoc);
                    return;
                }
                const deleteModal = targetDoc.getElementById('communityDeletePostModal');
                if (deleteModal && !deleteModal.hidden) {
                    if (isDeleting) return;
                    closeDeleteModal(targetDoc);
                    return;
                }
                if (isSubmitting) return;
                const modal = targetDoc.getElementById('communityEditPostModal');
                if (modal && !modal.hidden) {
                    closeEditModal(targetDoc);
                } else {
                    closeAllPostMenus(targetDoc);
                }
            }
        });
    }

    if (typeof document !== 'undefined') {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', function () {
                initDelegation(document);
            });
        } else {
            initDelegation(document);
        }
    }

    return {
        create: createPostCardElement,
        resolveCurrentUserId: resolveCurrentUserId,
        openEditModal: openEditModal,
        closeEditModal: closeEditModal,
        openDeleteModal: openDeleteModal,
        closeDeleteModal: closeDeleteModal,
        openRevisionModal: openRevisionModal,
        closeRevisionModal: closeRevisionModal,
        closeAllPostMenus: closeAllPostMenus,
        togglePostMenu: togglePostMenu,
        getOrCreateEditModal: getOrCreateEditModal,
        getOrCreateDeleteModal: getOrCreateDeleteModal,
        getOrCreateRevisionModal: getOrCreateRevisionModal,
        handleEditSubmit: handleEditSubmit,
        handleDeleteSubmit: handleDeleteSubmit,
        initDelegation: initDelegation,
        getCurrentEditSessionId: function () {
            return currentEditSessionId;
        },
        isSubmitting: function () {
            return isSubmitting;
        },
        getCurrentDeleteSessionId: function () {
            return currentDeleteSessionId;
        },
        isDeleting: function () {
            return isDeleting;
        },
        getCurrentRevisionSessionId: function () {
            return currentRevisionSessionId;
        },
        isFetchingRevisions: function () {
            return isFetchingRevisions;
        },
        classifyRevisionResponse: classifyRevisionResponse,
        openReportModal: openReportModal,
        resolveReportModal: resolveReportModal,
        setReportModalImplementation: setReportModalImplementation
    };
});
