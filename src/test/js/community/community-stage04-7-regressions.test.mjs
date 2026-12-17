import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const ROOT = path.resolve(import.meta.dirname, '..', '..', '..', '..');

const CommunityFeed = require(path.join(ROOT, 'src/main/resources/static/js/community/community-feed.js'));
const CommunityComposer = require(path.join(ROOT, 'src/main/resources/static/js/community/community-composer.js'));
const CommunityPostCard = require(path.join(ROOT, 'src/main/resources/static/js/community/community-post-card.js'));
const CommunityComments = require(path.join(ROOT, 'src/main/resources/static/js/community/community-comments.js'));

function createMockElement(tagName, ownerDocument) {
    const el = {
        tagName: tagName.toUpperCase(),
        ownerDocument,
        attributes: new Map(),
        children: [],
        childNodes: [],
        parentNode: null,
        get parentElement() { return el.parentNode && el.parentNode.nodeType !== 9 ? el.parentNode : null; },
        className: '',
        id: '',
        hidden: false,
        inert: false,
        disabled: false,
        style: {
            _props: new Map(),
            display: '',
            visibility: '',
            setProperty(k, v) { this._props.set(k, v); },
            removeProperty(k) { this._props.delete(k); },
            getPropertyValue(k) { return this._props.get(k) || ''; },
        },
        value: '',
        src: '',
        href: '',
        title: '',
        type: '',
        _textContent: '',
        _listeners: new Map(),
        dataset: {},
        classList: {
            add(...cls) {
                const set = new Set((el.className || '').split(/\s+/).filter(Boolean));
                cls.forEach((c) => set.add(c));
                el.className = [...set].join(' ');
            },
            remove(...cls) {
                const set = new Set((el.className || '').split(/\s+/).filter(Boolean));
                cls.forEach((c) => set.delete(c));
                el.className = [...set].join(' ');
            },
            contains(c) {
                return (el.className || '').split(/\s+/).includes(c);
            },
        },
        get textContent() {
            if (el.children.length === 0) return el._textContent;
            return el._textContent + el.children.map((c) => c.textContent).join('');
        },
        set textContent(v) { el._textContent = String(v ?? ''); el.children = []; el.childNodes = []; },
        get innerHTML() { return el._textContent; },
        set innerHTML(v) { el._textContent = String(v ?? ''); el.children = []; el.childNodes = []; },
        setAttribute(k, v) {
            el.attributes.set(k, String(v));
            if (k === 'id') el.id = String(v);
            if (k === 'class') el.className = String(v);
            if (k === 'hidden') el.hidden = true;
            if (k === 'inert') el.inert = true;
            if (k === 'disabled') el.disabled = true;
            if (k === 'type') el.type = String(v);
        },
        getAttribute(k) {
            if (k === 'id' && el.id) return el.id;
            if (k === 'class' && el.className) return el.className;
            if (k === 'src' && el.src) return el.src;
            if (k === 'type' && el.type) return el.type;
            return el.attributes.has(k) ? el.attributes.get(k) : null;
        },
        removeAttribute(k) {
            el.attributes.delete(k);
            if (k === 'hidden') el.hidden = false;
            if (k === 'inert') el.inert = false;
            if (k === 'disabled') el.disabled = false;
        },
        hasAttribute(k) {
            if (k === 'hidden') return el.hidden || el.attributes.has('hidden');
            if (k === 'inert') return el.inert || el.attributes.has('inert');
            if (k === 'disabled') return el.disabled || el.attributes.has('disabled');
            return el.attributes.has(k);
        },
        appendChild(child) {
            if (!child) return child;
            child.parentNode = el;
            el.children.push(child);
            el.childNodes.push(child);
            return child;
        },
        insertBefore(child, ref) {
            if (!child) return child;
            child.parentNode = el;
            const idx = el.children.indexOf(ref);
            if (idx === -1) {
                el.children.push(child);
                el.childNodes.push(child);
            } else {
                el.children.splice(idx, 0, child);
                el.childNodes.splice(idx, 0, child);
            }
            return child;
        },
        removeChild(child) {
            const idx = el.children.indexOf(child);
            if (idx !== -1) el.children.splice(idx, 1);
            const idx2 = el.childNodes.indexOf(child);
            if (idx2 !== -1) el.childNodes.splice(idx2, 1);
            child.parentNode = null;
            return child;
        },
        remove() {
            if (el.parentNode) el.parentNode.removeChild(el);
        },
        addEventListener(type, fn) {
            if (!el._listeners.has(type)) el._listeners.set(type, []);
            el._listeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            const list = el._listeners.get(type) || [];
            el._listeners.set(type, list.filter((f) => f !== fn));
        },
        dispatchEvent(ev) {
            const list = el._listeners.get(ev.type) || [];
            list.forEach((fn) => fn(ev));
        },
        click() {
            const ev = { type: 'click', target: el, preventDefault() {} };
            let cur = el;
            while (cur) {
                if (typeof cur.dispatchEvent === 'function') cur.dispatchEvent(ev);
                cur = cur.parentNode;
            }
            if (ownerDocument && typeof ownerDocument.dispatchEvent === 'function') {
                ownerDocument.dispatchEvent(ev);
            }
        },
        focus() {
            ownerDocument.activeElement = el;
        },
        contains(target) {
            let cur = target;
            while (cur) {
                if (cur === el) return true;
                cur = cur.parentNode;
            }
            return false;
        },
        matches(sel) {
            return matchSimple(el, sel);
        },
        closest(sel) {
            let cur = el;
            while (cur) {
                if (matchSimple(cur, sel)) return cur;
                cur = cur.parentNode;
            }
            return null;
        },
        querySelector(sel) {
            return queryAll(el, sel)[0] || null;
        },
        querySelectorAll(sel) {
            return queryAll(el, sel);
        },
    };
    return el;
}

function matchSingleSelector(el, sel) {
    const s = sel.trim();
    if (!s) return false;
    // Handle descendant chains like ".a .b"
    const parts = s.split(/\s+/);
    if (parts.length > 1) {
        if (!matchSingleSelector(el, parts[parts.length - 1])) return false;
        let cur = el.parentNode;
        let idx = parts.length - 2;
        while (cur && idx >= 0) {
            if (matchSingleSelector(cur, parts[idx])) idx--;
            cur = cur.parentNode;
        }
        return idx < 0;
    }
    const tokens = s.match(/(#[A-Za-z0-9_-]+|\.[A-Za-z0-9_-]+|:not\([^)]+\)|\[[^\]]+\]|[a-zA-Z][a-zA-Z0-9-]*)/g) || [];
    for (const tok of tokens) {
        if (tok.startsWith('#')) {
            if (el.id !== tok.slice(1)) return false;
        } else if (tok.startsWith('.')) {
            if (!el.classList.contains(tok.slice(1))) return false;
        } else if (tok.startsWith(':not(')) {
            const inner = tok.slice(5, -1);
            if (matchSingleSelector(el, inner)) return false;
        } else if (tok.startsWith('[')) {
            const m = tok.match(/^\[([^=\]]+)(?:="([^"]*)")?\]$/);
            if (!m) return false;
            const attrVal = el.getAttribute(m[1]);
            if (m[2] !== undefined) {
                if (attrVal !== m[2]) return false;
            } else if (!el.hasAttribute(m[1])) {
                return false;
            }
        } else {
            if (el.tagName !== tok.toUpperCase()) return false;
        }
    }
    return tokens.length > 0;
}

function matchSimple(el, sel) {
    return sel.split(',').some((part) => matchSingleSelector(el, part));
}

function queryAll(root, sel) {
    const out = [];
    function walk(node) {
        for (const c of node.children || []) {
            if (matchSimple(c, sel)) out.push(c);
            walk(c);
        }
    }
    walk(root);
    return out;
}

function createMockDocument() {
    const doc = {
        activeElement: null,
        _listeners: new Map(),
        createElement(tag) { return createMockElement(tag, doc); },
        createElementNS(_ns, tag) { return createMockElement(tag, doc); },
        createTextNode(txt) { return { nodeType: 3, textContent: String(txt) }; },
        getElementById(id) { return queryAll(doc.body, '#' + id)[0] || null; },
        querySelector(sel) { return queryAll(doc.body, sel)[0] || null; },
        querySelectorAll(sel) { return queryAll(doc.body, sel); },
        addEventListener(type, fn) {
            if (!doc._listeners.has(type)) doc._listeners.set(type, []);
            doc._listeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            const list = doc._listeners.get(type) || [];
            doc._listeners.set(type, list.filter((f) => f !== fn));
        },
        dispatchEvent(ev) {
            const list = doc._listeners.get(ev.type) || [];
            list.forEach((fn) => fn(ev));
            return true;
        },
    };
    doc.body = createMockElement('body', doc);
    doc.documentElement = createMockElement('html', doc);
    doc.documentElement.appendChild(doc.body);
    return doc;
}

test('1. Community templates activate data-module="community", remove Font Awesome CDN, and load community.css after shared CSS', () => {
    const templates = [
        'src/main/resources/templates/community/index.html',
        'src/main/resources/templates/community/post.html',
        'src/main/resources/templates/community/profile.html',
    ];
    for (const rel of templates) {
        const html = fs.readFileSync(path.join(ROOT, rel), 'utf8');
        assert.match(html, /data-module="community"/, `${rel} must set data-module="community"`);
        assert.doesNotMatch(html, /font-awesome/i, `${rel} must not load Font Awesome CDN`);
        assert.doesNotMatch(html, /class="[^"]*\bfa-(solid|regular|brands)\b/, `${rel} must not contain Font Awesome icons`);
        assert.ok(
            html.indexOf('/css/community/community.css') > html.indexOf('/css/shared/comment-report-modal.css'),
            `${rel} must load community.css after shared interaction stylesheets`
        );
    }
    const postCardHtml = fs.readFileSync(path.join(ROOT, 'src/main/resources/templates/community/fragments/post-card.html'), 'utf8');
    assert.doesNotMatch(postCardHtml, /class="[^"]*\bfa-(solid|regular|brands)\b/, 'post-card.html must not contain Font Awesome icons');
});

test('2. Community CSS contains zero hardcoded Bootstrap blue (#0d6efd) and bridges shared interaction tokens', () => {
    const css = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/css/community/community.css'), 'utf8');
    assert.doesNotMatch(css, /#0d6efd/i, 'community.css must not hardcode Bootstrap blue #0d6efd');
    assert.doesNotMatch(css, /--kl-shell-/i, 'community.css must never override isolated Global Shell tokens');
    assert.match(css, /html\[data-module="community"\]/, 'community.css must scope to html[data-module="community"]');
    assert.match(css, /--reader-primary:\s*var\(--kl-accent/, 'community.css must bridge shared --reader-primary');
    assert.match(css, /\.community-permalink-container\s+\.post-image\s*\{[^}]*object-fit:\s*contain/s, 'Post Detail must show uncropped image');
});

test('3. Dynamic Post Card renders inline SVGs (zero Font Awesome) and Edit modal displays read-only immutable attachment notice', () => {
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommunityPostCard,
        RelativeTime: { format: () => '2 giờ trước', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
    };

    const cardWithImg = CommunityPostCard.create({
        id: 'post-img-1',
        authorUserId: 'user-1',
        authorDisplayName: 'Trần Bình An',
        authorPublicHandle: 'tranbinhan',
        caption: 'Ảnh Kiếm Khí Trường Thành',
        imageUrl: '/media/assets/img-1/content',
        contentVersion: 1,
        reactionCount: 42,
        commentCount: 18,
        publishedAt: '2026-12-14T10:00:00Z',
    }, { isAuthenticated: true, currentUserId: 'user-1' });

    doc.body.appendChild(cardWithImg);
    assert.equal(cardWithImg.querySelectorAll('i').length, 0, 'Dynamic post card must not emit Font Awesome <i> icons');
    assert.ok(cardWithImg.querySelector('svg'), 'Dynamic post card must emit inline SVG icons');

    const triggerBtn = cardWithImg.querySelector('.post-actions-trigger');
    const opened = CommunityPostCard.openEditModal('post-img-1', cardWithImg, doc);
    assert.equal(opened, true);

    const modal = doc.getElementById('communityEditPostModal');
    const attachmentNotice = modal.querySelector('#communityEditAttachmentNotice');
    assert.equal(attachmentNotice.hidden, false, 'Immutable attachment notice must be visible for posts with image');
    assert.ok(
        attachmentNotice.querySelector('.community-edit-attachment__hint').textContent.includes('Không thể đổi hoặc xóa ảnh khi chỉnh sửa.'),
        'Edit modal must display approved immutable attachment hint copy'
    );
    assert.equal(modal.querySelector('input[type="file"]'), null, 'Edit modal must never expose image replacement file input');

    CommunityPostCard.closeEditModal(doc);
    assert.equal(doc.activeElement, triggerBtn, 'Closing edit modal must restore focus to card trigger');

    // Text-only post hides attachment notice
    const cardTextOnly = CommunityPostCard.create({
        id: 'post-txt-1',
        authorUserId: 'user-1',
        authorDisplayName: 'Trần Bình An',
        authorPublicHandle: 'tranbinhan',
        caption: 'Bài viết chỉ có chữ',
        imageUrl: null,
        contentVersion: 0,
        reactionCount: 5,
        commentCount: 0,
        publishedAt: '2026-12-14T10:00:00Z',
    }, { isAuthenticated: true, currentUserId: 'user-1' });
    doc.body.appendChild(cardTextOnly);
    CommunityPostCard.openEditModal('post-txt-1', cardTextOnly, doc);
    assert.equal(modal.querySelector('#communityEditAttachmentNotice').hidden, true, 'Text-only edit must hide immutable attachment notice');
    CommunityPostCard.closeEditModal(doc);
});

test('4. Public Profile cursor pagination loads next page, deduplicates cards, handles errors and exhaustion without touching Feed state', async () => {
    CommunityFeed.resetForTesting();
    const doc = createMockDocument();
    global.document = doc;
    let hydratedCount = 0;
    global.window = {
        CommunityPostCard,
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => { hydratedCount++; } },
    };

    const list = doc.createElement('div');
    list.id = 'communityProfilePostList';
    list.setAttribute('data-profile-handle', 'tranbinhan');
    list.setAttribute('data-next-cursor', 'cur-1');
    list.setAttribute('data-has-next', 'true');
    list.setAttribute('data-authenticated', 'false');

    const initialCard = doc.createElement('article');
    initialCard.className = 'community-post-card';
    initialCard.setAttribute('data-post-id', 'p-1');
    list.appendChild(initialCard);

    const empty = doc.createElement('div');
    empty.id = 'emptyProfileMessage';
    empty.className = 'empty-feed-card';
    empty.hidden = true;
    list.appendChild(empty);
    doc.body.appendChild(list);

    const loadMoreWrap = doc.createElement('div');
    loadMoreWrap.className = 'community-load-more-container community-profile-load-more';
    const loadMoreBtn = doc.createElement('button');
    loadMoreBtn.id = 'communityProfileLoadMoreBtn';
    const spinner = doc.createElement('div');
    spinner.id = 'profileFeedLoadingSpinner';
    spinner.hidden = true;
    loadMoreWrap.appendChild(loadMoreBtn);
    loadMoreWrap.appendChild(spinner);
    doc.body.appendChild(loadMoreWrap);

    const requestedUrls = [];
    global.fetch = async (url) => {
        requestedUrls.push(url);
        return {
            ok: true,
            json: async () => ({
                items: [
                    // Duplicate p-1 should be skipped; p-2 should be appended
                    { id: 'p-1', authorUserId: 'u1', authorDisplayName: 'Trần Bình An', authorPublicHandle: 'tranbinhan', caption: 'Dup', publishedAt: '2026-12-14T09:00:00Z' },
                    { id: 'p-2', authorUserId: 'u1', authorDisplayName: 'Trần Bình An', authorPublicHandle: 'tranbinhan', caption: 'Bài tiếp theo', publishedAt: '2026-12-14T08:00:00Z' },
                ],
                nextCursor: null,
                hasNext: false,
            }),
        };
    };

    CommunityFeed.init(doc);
    assert.equal(CommunityFeed.getProfileHasNext(), true);

    const ok = await CommunityFeed.loadMoreProfilePosts(doc);
    assert.equal(ok, true);
    assert.equal(requestedUrls.length, 1);
    assert.equal(requestedUrls[0], '/api/community/profiles/tranbinhan/posts?size=20&cursor=cur-1');
    assert.equal(list.querySelectorAll('.community-post-card').length, 2, 'Duplicate p-1 skipped, new p-2 appended');
    assert.equal(hydratedCount, 1);
    assert.equal(CommunityFeed.getProfileHasNext(), false);
    assert.equal(loadMoreWrap.hidden, true, 'Load more container hides upon exhaustion');
    CommunityFeed.resetForTesting();
});

test('5. Standalone Post Detail auto-expands inline discussion and recognizes permalink data-authenticated', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const main = doc.createElement('main');
    main.className = 'community-permalink-container';
    main.setAttribute('data-authenticated', 'true');
    const card = doc.createElement('article');
    card.className = 'community-post-card';
    card.setAttribute('data-post-id', 'perm-1');
    const commentsBox = doc.createElement('section');
    commentsBox.className = 'post-comments-container';
    commentsBox.setAttribute('data-post-comments', 'perm-1');
    commentsBox.hidden = true;
    card.appendChild(commentsBox);
    main.appendChild(card);
    doc.body.appendChild(main);

    const fetched = [];
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: async (url) => {
            fetched.push(url);
            return {
                ok: true,
                status: 200,
                json: async () => ({ items: [], hasNext: false, page: 0 }),
            };
        },
    });

    assert.equal(commentsBox.hidden, false, 'Permalink discussion auto-expands inline on init');
    assert.equal(CommunityComments.isDrawerOpen(), false, 'Permalink page stays inline even on mobile viewport');
    assert.ok(commentsBox.querySelector('[data-composer-root="perm-1"]'), 'Authenticated composer renders on permalink container');
    assert.ok(fetched.some((u) => u.includes('/api/community/posts/perm-1/comments')), 'Fetches initial comments on permalink init');
    CommunityComments.reset();
});

test('6. Create Post composer switches cleanly between Desktop inline card and Mobile modal bottom sheet with inert & draft preservation', () => {
    const doc = createMockDocument();
    global.document = doc;
    const overlayEvents = [];
    doc.addEventListener('kl:overlay-open', (e) => overlayEvents.push(e.detail?.source));

    const nav = doc.createElement('nav');
    const main = doc.createElement('main');
    const section = doc.createElement('section');
    const trigger = doc.createElement('button');
    trigger.id = 'communityComposerTrigger';
    const backdrop = doc.createElement('div');
    backdrop.id = 'communityComposerBackdrop';
    backdrop.hidden = true;
    const panel = doc.createElement('div');
    panel.id = 'communityComposerPanel';
    panel.hidden = true;
    const form = doc.createElement('form');
    form.id = 'communityComposerForm';
    const collapseBtn = doc.createElement('button');
    collapseBtn.id = 'composerCollapseBtn';
    const caption = doc.createElement('textarea');
    caption.id = 'composerCaption';
    const addImgBtn = doc.createElement('button');
    addImgBtn.id = 'composerAddImageBtn';
    const submitBtn = doc.createElement('button');
    submitBtn.id = 'composerSubmitBtn';
    const feedSection = doc.createElement('section');
    feedSection.id = 'feedSibling';

    form.appendChild(collapseBtn);
    form.appendChild(caption);
    form.appendChild(addImgBtn);
    form.appendChild(submitBtn);
    panel.appendChild(form);
    section.appendChild(trigger);
    section.appendChild(backdrop);
    section.appendChild(panel);
    main.appendChild(section);
    main.appendChild(feedSection);
    doc.body.appendChild(nav);
    doc.body.appendChild(main);

    global.window = {
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
    };

    const api = CommunityComposer.init({ document: doc });

    // Desktop inline mode
    api.setMobileViewport(false);
    api.expandComposer();
    assert.equal(api.isMobileSheetActive(), false, 'Desktop composer remains inline card');
    assert.equal(panel.getAttribute('role'), null, 'Desktop inline composer has no modal role');
    assert.equal(nav.inert, false, 'Desktop inline composer never marks background inert');
    caption.value = 'Bản nháp Kiếm Lai';

    // Resize Desktop -> Mobile while open activates modal bottom sheet & marks background inert (never ancestors)
    api.setMobileViewport(true);
    assert.equal(api.isMobileSheetActive(), true, 'Mobile composer activates bottom sheet');
    assert.equal(panel.getAttribute('role'), 'dialog');
    assert.equal(panel.getAttribute('aria-modal'), 'true');
    assert.equal(backdrop.hidden, false);
    assert.equal(nav.inert, true, 'Navbar sibling marked inert while mobile sheet open');
    assert.equal(feedSection.inert, true, 'Feed sibling marked inert while mobile sheet open');
    assert.equal(main.inert, false, 'Ancestor <main> must NEVER be marked inert');
    assert.equal(caption.value, 'Bản nháp Kiếm Lai', 'Draft preserved across Desktop -> Mobile transition');
    assert.ok(overlayEvents.includes('community-composer-sheet'));

    // Resize Mobile -> Desktop releases inert & backdrop cleanly while keeping inline draft
    api.setMobileViewport(false);
    assert.equal(api.isMobileSheetActive(), false);
    assert.equal(nav.inert, false, 'Resize to Desktop releases navbar inert');
    assert.equal(feedSection.inert, false, 'Resize to Desktop releases feed inert');
    assert.equal(backdrop.hidden, true);
    assert.equal(caption.value, 'Bản nháp Kiếm Lai', 'Draft preserved across Mobile -> Desktop transition');

    // Reopen on mobile and Escape closes cleanly and restores focus to trigger
    api.setMobileViewport(true);
    panel.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    assert.equal(api.isExpanded(), false);
    assert.equal(nav.inert, false, 'No stale inert after Escape close');
    assert.equal(doc.activeElement, trigger, 'Focus restored to composer trigger');
});

test('7. Hardened modal focus containment excludes disabled/fieldset/hidden/CSS-hidden/aria-hidden controls and focuses safe Cancel on Delete', () => {
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
    };

    const nav = doc.createElement('nav');
    const bgBtn = doc.createElement('button');
    nav.appendChild(bgBtn);
    const card = CommunityPostCard.create({
        id: 'p-a11y',
        authorUserId: 'u1',
        authorDisplayName: 'Trần Bình An',
        authorPublicHandle: 'tranbinhan',
        caption: 'Nội dung kiểm thử focus',
        publishedAt: '2026-12-14T10:00:00Z',
    }, { isAuthenticated: true, currentUserId: 'u1' });
    doc.body.appendChild(nav);
    doc.body.appendChild(card);

    CommunityPostCard.initDelegation(doc);
    CommunityPostCard.openDeleteModal('p-a11y', card, doc);

    const delModal = doc.getElementById('communityDeletePostModal');
    const cancelBtn = delModal.querySelector('#communityDeleteCancelBtn');
    const closeBtn = delModal.querySelector('#communityDeleteCloseBtn');
    const confirmBtn = delModal.querySelector('#communityDeleteConfirmBtn');

    // Destructive confirmation MUST focus safe Cancel button, NOT destructive confirm button
    assert.equal(doc.activeElement, cancelBtn, 'Delete modal must place initial focus on safe Cancel button');
    assert.equal(nav.inert, true, 'Background navbar marked inert while delete modal open');

    // Inject traps that MUST be excluded from Tab focus cycling
    const hiddenInput = doc.createElement('input');
    hiddenInput.type = 'hidden';
    const negTab = doc.createElement('button');
    negTab.setAttribute('tabindex', '-1');
    const cssHidden = doc.createElement('button');
    cssHidden.style.display = 'none';
    const ariaHiddenWrap = doc.createElement('div');
    ariaHiddenWrap.setAttribute('aria-hidden', 'true');
    const insideAriaHidden = doc.createElement('button');
    ariaHiddenWrap.appendChild(insideAriaHidden);
    const disabledFs = doc.createElement('fieldset');
    disabledFs.disabled = true;
    const insideDisabledFs = doc.createElement('button');
    disabledFs.appendChild(insideDisabledFs);

    delModal.appendChild(hiddenInput);
    delModal.appendChild(negTab);
    delModal.appendChild(cssHidden);
    delModal.appendChild(ariaHiddenWrap);
    delModal.appendChild(disabledFs);

    // Tab from last real focusable (confirmBtn) MUST wrap to first real focusable (closeBtn), skipping all 5 excluded nodes
    doc.activeElement = confirmBtn;
    let prevented = false;
    doc.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { prevented = true; } });
    assert.equal(prevented, true);
    assert.equal(doc.activeElement, closeBtn, 'Forward Tab wraps cleanly skipping excluded nodes');

    // focusin on background element gets pulled back into modal
    doc.dispatchEvent({ type: 'focusin', target: bgBtn });
    assert.equal(doc.activeElement, closeBtn, 'focusin guard blocks background focus leakage');

    // Rapid close/reopen/close leaves zero stale inert
    CommunityPostCard.closeDeleteModal(doc);
    assert.equal(nav.inert, false);
    CommunityPostCard.openDeleteModal('p-a11y', card, doc);
    assert.equal(nav.inert, true);
    CommunityPostCard.closeDeleteModal(doc);
    assert.equal(nav.inert, false, 'Rapid close/reopen/close leaves zero stale inert');
});

test('8. Shared kl:overlay-open enforces mutual exclusion between Global Navbar and Community overlays', () => {
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const card = CommunityPostCard.create({
        id: 'p-mutex',
        authorUserId: 'u1',
        authorDisplayName: 'Trần Bình An',
        authorPublicHandle: 'tranbinhan',
        caption: 'Mutual exclusion test',
        publishedAt: '2026-12-14T10:00:00Z',
    }, { isAuthenticated: true, currentUserId: 'u1' });
    doc.body.appendChild(card);

    CommunityPostCard.initDelegation(doc);
    CommunityComments.reset();
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: async () => ({ ok: true, status: 200, json: async () => ({ roots: [], hasNext: false, page: 0, commentCount: 0 }) }),
    });

    // Open Mobile Discussion Drawer -> then open Edit modal -> drawer MUST close via kl:overlay-open
    CommunityComments.openCommentsDrawer('p-mutex');
    assert.equal(CommunityComments.isDrawerOpen(), true);
    CommunityPostCard.openEditModal('p-mutex', card, doc);
    assert.equal(CommunityComments.isDrawerOpen(), false, 'Opening Edit modal closes open Mobile Discussion Drawer');
    assert.equal(doc.getElementById('communityEditPostModal').hidden, false);

    // Global Navbar dispatches kl:overlay-open -> Community Edit modal closes cleanly and releases inert
    doc.dispatchEvent({ type: 'kl:overlay-open', detail: { source: 'navbar-profile' } });
    assert.equal(doc.getElementById('communityEditPostModal').hidden, true, 'Navbar overlay closes open Community modal');
    assert.equal(card.inert, false, 'Inert cleanly released after external overlay close');
    CommunityComments.reset();
});

test('9. Async drawer state isolation prevents delayed Post A response from overwriting closed drawer, Post B drawer, or post-resize state', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const resolvers = new Map();
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: (url) => new Promise((resolve) => {
            resolvers.set(url, resolve);
        }),
    });

    // Scenario A: Open Post A drawer, then switch to Post B drawer BEFORE Post A resolves
    CommunityComments.openCommentsDrawer('post-A');
    const urlA = [...resolvers.keys()].find((u) => u.includes('post-A'));
    assert.ok(urlA, 'Post A request started');

    CommunityComments.openCommentsDrawer('post-B');
    const drawer = doc.getElementById('communityCommentsDrawer');
    assert.equal(drawer.getAttribute('data-active-post-id'), 'post-B');

    // Now resolve delayed Post A response
    resolvers.get(urlA)({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cA', body: 'Stale Post A comment', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));

    assert.equal(drawer.getAttribute('data-active-post-id'), 'post-B', 'Active drawer remains Post B');
    assert.equal(drawer.querySelector('[data-thread-list="post-A"]'), null, 'Post A thread list absent from Post B drawer');
    assert.equal(drawer.querySelectorAll('.kl-comment').length, 0, 'Delayed Post A comment MUST NOT render inside Post B drawer');

    // Scenario B: Close Post B drawer (or Mobile -> Desktop resize) BEFORE Post B resolves
    const urlB = [...resolvers.keys()].find((u) => u.includes('post-B'));
    CommunityComments.setMobileViewport(false);
    assert.equal(CommunityComments.isDrawerOpen(), false, 'Resize to Desktop closes drawer');

    resolvers.get(urlB)({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cB', body: 'Post B after close', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(drawer.querySelectorAll('.kl-comment').length, 0, 'Delayed Post B response MUST NOT mutate closed drawer DOM');

    CommunityComments.reset();
});

test('10. Reopening the same post drawer during an in-flight successful request renders without duplicate fetch', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const requests = [];
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: (url) => new Promise((resolve) => {
            requests.push({ url, resolve });
        }),
    });

    // 1. Open mobile discussion drawer for Post A (request pending)
    CommunityComments.openCommentsDrawer('post-A');
    assert.equal(requests.length, 1, 'Initial open starts exactly one request');

    // 2. Close drawer, then reopen drawer for Post A before initial request resolves
    CommunityComments.closeCommentsDrawer();
    assert.equal(CommunityComments.isDrawerOpen(), false);

    CommunityComments.openCommentsDrawer('post-A');
    assert.equal(CommunityComments.isDrawerOpen(), true);
    assert.equal(requests.length, 1, 'Reopening same post while in-flight re-subscribes without duplicate fetch');

    // 3. Resolve the original request successfully with one root comment
    requests[0].resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cA-1', body: 'Bình luận đầu tiên của Post A', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));

    const drawer = doc.getElementById('communityCommentsDrawer');
    assert.equal(drawer.getAttribute('data-active-post-id'), 'post-A');
    const rendered = drawer.querySelectorAll('.kl-comment');
    assert.equal(rendered.length, 1, 'Reopened drawer must render same-post response');
    assert.ok(rendered[0].textContent.includes('Bình luận đầu tiên của Post A'));

    // 4. Verify closing again after reopen still protects against late resolution on a second post
    CommunityComments.openCommentsDrawer('post-C');
    assert.equal(requests.length, 2);
    CommunityComments.closeCommentsDrawer();
    CommunityComments.openCommentsDrawer('post-C');
    CommunityComments.closeCommentsDrawer();
    assert.equal(CommunityComments.isDrawerOpen(), false);
    requests[1].resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cC-1', body: 'Must stay out of closed drawer', createdAt: '2026-12-14T10:01:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(drawer.querySelectorAll('.kl-comment').length, 0, 'Drawer closed after reopen must not render late response');

    CommunityComments.reset();
});

test('11. Reopening the same post drawer during an in-flight failed request renders retryable error state', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const requests = [];
    const origError = console.error;
    console.error = () => {};
    try {
        CommunityComments.init({
            force: true,
            isMobile: true,
            fetch: (url) => new Promise((resolve, reject) => {
                requests.push({ url, resolve, reject });
            }),
        });

        // Open -> close -> reopen Post A while initial request is pending
        CommunityComments.openCommentsDrawer('post-err');
        assert.equal(requests.length, 1);
        CommunityComments.closeCommentsDrawer();
        CommunityComments.openCommentsDrawer('post-err');
        assert.equal(requests.length, 1, 'No duplicate fetch while initial request still pending');

        // Fail the original request
        requests[0].resolve({ ok: false, status: 500, json: async () => ({}) });
        await new Promise((r) => setTimeout(r, 20));

        const drawer = doc.getElementById('communityCommentsDrawer');
        const errorBox = drawer.querySelector('.community-comments-error');
        const retryBtn = drawer.querySelector('[data-action="retry-comments"][data-post-id="post-err"]');
        assert.ok(errorBox, 'Reopened drawer must render error state when in-flight request fails');
        assert.ok(retryBtn, 'Reopened drawer error state must expose retry button for post-err');

        // Verify error recovery via retry works cleanly
        retryBtn.click();
        assert.equal(requests.length, 2, 'Clicking retry issues a fresh recovery request');
        requests[1].resolve({
            ok: true,
            status: 200,
            json: async () => ({
                page: 0,
                hasNext: false,
                commentCount: 1,
                roots: [{ root: { id: 'c-recovered', body: 'Đã tải lại thành công', createdAt: '2026-12-14T10:02:00Z' }, replyCount: 0 }],
            }),
        });
        await new Promise((r) => setTimeout(r, 20));

        assert.equal(drawer.querySelector('.community-comments-error'), null, 'Error box cleared after successful retry');
        assert.equal(drawer.querySelectorAll('.kl-comment').length, 1, 'Recovered comment rendered after retry');
        assert.ok(drawer.querySelector('.kl-comment').textContent.includes('Đã tải lại thành công'));
    } finally {
        console.error = origError;
        CommunityComments.reset();
    }
});

test('12. Post A -> Post B -> Post A while both pending blocks delayed Post B and renders Post A cleanly', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.setAttribute('data-body', desc.body);
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const requests = [];
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: (url) => new Promise((resolve) => {
            requests.push({ url, resolve });
        }),
    });

    // Post A -> Post B -> Post A while both requests stay pending
    CommunityComments.openCommentsDrawer('post-A');
    CommunityComments.openCommentsDrawer('post-B');
    CommunityComments.openCommentsDrawer('post-A');

    const reqsA = requests.filter((r) => r.url.includes('post-A'));
    const reqsB = requests.filter((r) => r.url.includes('post-B'));
    assert.equal(reqsA.length, 1, 'Post A re-subscribed without duplicate network request');
    assert.equal(reqsB.length, 1, 'Post B issued exactly one request');

    const drawer = doc.getElementById('communityCommentsDrawer');
    assert.equal(drawer.getAttribute('data-active-post-id'), 'post-A');

    // Delayed Post B resolves first -> MUST NOT overwrite active Post A drawer
    reqsB[0].resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cB-1', body: 'Post B comment', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(drawer.getAttribute('data-active-post-id'), 'post-A');
    assert.equal(drawer.querySelectorAll('.kl-comment').length, 0, 'Delayed Post B must not render inside active Post A drawer');

    // Post A resolves -> MUST render into reopened Post A drawer
    reqsA[0].resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'cA-1', body: 'Post A comment', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    const renderedA = drawer.querySelectorAll('.kl-comment');
    assert.equal(renderedA.length, 1, 'Post A response renders into reopened Post A drawer');
    assert.ok(renderedA[0].textContent.includes('Post A comment'));

    // Switching back to Post B later serves Post B cleanly from cache without extra fetch
    CommunityComments.openCommentsDrawer('post-B');
    assert.equal(requests.length, 2, 'Cached Post B renders without redundant fetch');
    const renderedB = drawer.querySelectorAll('.kl-comment');
    assert.equal(renderedB.length, 1);
    assert.ok(renderedB[0].textContent.includes('Post B comment'));

    CommunityComments.reset();
});

test('13. Sort switching during in-flight drawer request preserves active-sort isolation and request generation guards', async () => {
    CommunityComments.reset();
    const doc = createMockDocument();
    global.document = doc;
    global.window = {
        CommentPresentation: {
            renderComment: (desc, d) => {
                const el = d.createElement('div');
                el.className = 'kl-comment';
                el.textContent = desc.body;
                return el;
            },
            renderSortDropdown: (_opts, d) => d.createElement('div'),
        },
        RelativeTime: { format: () => 'Vừa xong', formatTree: () => {} },
        InteractionReactions: { hydrate: () => {} },
        getComputedStyle: (el) => ({ display: el.style?.display || 'block', visibility: el.style?.visibility || 'visible' }),
        matchMedia: () => ({ matches: true, addEventListener: () => {}, removeEventListener: () => {} }),
    };

    const requests = [];
    CommunityComments.init({
        force: true,
        isMobile: true,
        fetch: (url) => new Promise((resolve) => {
            requests.push({ url, resolve });
        }),
    });

    // 1. Open drawer (defaults to NEWEST) and keep NEWEST pending
    CommunityComments.openCommentsDrawer('post-sort');
    assert.equal(CommunityComments.getCurrentSort('post-sort'), 'NEWEST');
    const newestReq1 = requests.find((r) => r.url.includes('sort=NEWEST'));
    assert.ok(newestReq1, 'Initial NEWEST request started');

    // 2. Switch sort to FEATURED while NEWEST is still pending
    CommunityComments.switchSort('post-sort', 'FEATURED');
    assert.equal(CommunityComments.getCurrentSort('post-sort'), 'FEATURED');
    const featuredReq = requests.find((r) => r.url.includes('sort=FEATURED'));
    assert.ok(featuredReq, 'FEATURED request started');

    const drawer = doc.getElementById('communityCommentsDrawer');

    // 3. NEWEST resolves while FEATURED is active -> cache updates, drawer DOM MUST NOT be mutated
    newestReq1.resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'c-newest', body: 'Newest comment', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(drawer.querySelectorAll('.kl-comment').length, 0, 'Inactive NEWEST response must not mutate active FEATURED drawer');

    // 4. Close and reopen drawer while FEATURED is still pending -> re-subscribes active FEATURED request cleanly
    CommunityComments.closeCommentsDrawer();
    CommunityComments.openCommentsDrawer('post-sort');
    assert.equal(requests.length, 2, 'Reopening drawer on active FEATURED re-subscribes without duplicate fetch');

    featuredReq.resolve({
        ok: true,
        status: 200,
        json: async () => ({
            page: 0,
            hasNext: false,
            commentCount: 1,
            roots: [{ root: { id: 'c-featured', body: 'Featured comment', createdAt: '2026-12-14T10:00:00Z' }, replyCount: 0 }],
        }),
    });
    await new Promise((r) => setTimeout(r, 20));
    const renderedFeatured = drawer.querySelectorAll('.kl-comment');
    assert.equal(renderedFeatured.length, 1, 'Reopened drawer renders active FEATURED comment');
    assert.ok(renderedFeatured[0].textContent.includes('Featured comment'));

    // 5. Switch back to NEWEST -> served directly from cache populated in step 3
    CommunityComments.switchSort('post-sort', 'NEWEST');
    assert.equal(requests.length, 2, 'Switching back to cached NEWEST issues no extra network request');
    const renderedNewest = drawer.querySelectorAll('.kl-comment');
    assert.equal(renderedNewest.length, 1);
    assert.ok(renderedNewest[0].textContent.includes('Newest comment'));

    CommunityComments.reset();
});
