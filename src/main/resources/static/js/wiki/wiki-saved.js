/**
 * Kiem Lai Wiki — Saved Articles & Saved List Script (STAGE04.6)
 *
 * Handles toggle save on Wiki article detail page (POST / DELETE),
 * 0px-shift Edit Mode toggle, and removal of saved articles on /wiki/saved.
 */
(function () {
    'use strict';

    document.addEventListener('DOMContentLoaded', function () {
        initWikiDetailSaveToggle();
        initWikiSavedEditMode();
        initWikiSavedListRemoval();
    });

    /**
     * Validates whether a redirect URL is an allowed same-origin security destination.
     */
    function getValidSecurityRedirectUrl(targetUrl) {
        if (!targetUrl || typeof targetUrl !== 'string') {
            return null;
        }

        try {
            const currentOrigin = (window.location && window.location.origin)
                ? window.location.origin
                : new URL(window.location.href).origin;

            const parsed = new URL(targetUrl, window.location.href);

            if (parsed.origin !== currentOrigin) {
                return null;
            }

            if (parsed.pathname === '/login' || parsed.pathname === '/access-denied') {
                return parsed.href;
            }

            return null;
        } catch (e) {
            return null;
        }
    }

    /**
     * Detail Page: Toggle Save / Unsave
     */
    function initWikiDetailSaveToggle() {
        const saveBtn = document.getElementById('wikiSaveArticleBtn');
        if (!saveBtn) {
            return;
        }

        saveBtn.addEventListener('click', async function (e) {
            e.preventDefault();

            const isAuthenticated = saveBtn.getAttribute('data-authenticated') === 'true';
            const loginUrl = saveBtn.getAttribute('data-login-url') || '/login';

            if (!isAuthenticated) {
                window.location.href = loginUrl;
                return;
            }

            const articleId = saveBtn.getAttribute('data-article-id');
            const saveUrl = saveBtn.getAttribute('data-save-url');
            const isSaved = saveBtn.getAttribute('data-saved') === 'true';
            const csrfToken = saveBtn.getAttribute('data-csrf-token');
            const csrfHeader = saveBtn.getAttribute('data-csrf-header');

            if (!articleId || !saveUrl) {
                return;
            }

            saveBtn.disabled = true;

            try {
                const method = isSaved ? 'DELETE' : 'POST';
                const headers = {
                    'Content-Type': 'application/json'
                };
                if (csrfToken && csrfHeader) {
                    headers[csrfHeader] = csrfToken;
                }

                const response = await fetch(saveUrl, {
                    method: method,
                    headers: headers
                });

                if (response.redirected) {
                    const validRedirectUrl = getValidSecurityRedirectUrl(response.url);
                    if (validRedirectUrl) {
                        window.location.href = validRedirectUrl;
                    } else {
                        showWikiToast('Có lỗi xảy ra khi lưu bài viết. Vui lòng thử lại sau.');
                    }
                    return;
                }

                if (response.status === 204) {
                    const newSavedState = !isSaved;
                    saveBtn.setAttribute('data-saved', String(newSavedState));
                    saveBtn.setAttribute('aria-pressed', String(newSavedState));

                    const desktopSpan = saveBtn.querySelector('.wiki-save-label-desktop')
                        || saveBtn.querySelector('.wiki-save-btn-text');
                    const mobileSpan = saveBtn.querySelector('.wiki-save-label-mobile')
                        || saveBtn.querySelector('.wiki-save-btn-text-mobile');

                    if (newSavedState) {
                        saveBtn.classList.add('is-saved');
                        saveBtn.setAttribute('aria-label', 'Bỏ lưu bài viết');
                        saveBtn.setAttribute('title', 'Bỏ lưu bài viết');
                        if (desktopSpan) {
                            desktopSpan.textContent = 'Đã lưu';
                        }
                        if (mobileSpan) {
                            mobileSpan.textContent = 'Đã lưu';
                        }
                    } else {
                        saveBtn.classList.remove('is-saved');
                        saveBtn.setAttribute('aria-label', 'Lưu bài viết');
                        saveBtn.setAttribute('title', 'Lưu bài viết');
                        if (desktopSpan) {
                            desktopSpan.textContent = 'Lưu bài viết';
                        }
                        if (mobileSpan) {
                            mobileSpan.textContent = 'Lưu';
                        }
                    }
                } else if (response.status === 401) {
                    window.location.href = loginUrl;
                } else if (response.status === 404) {
                    showWikiToast('Bài viết không còn khả dụng để lưu.');
                } else {
                    showWikiToast('Có lỗi xảy ra khi lưu bài viết. Vui lòng thử lại sau.');
                }
            } catch (err) {
                console.error('Lỗi khi cập nhật trạng thái lưu bài viết Wiki:', err);
                showWikiToast('Không thể kết nối đến máy chủ. Vui lòng kiểm tra lại kết nối mạng.');
            } finally {
                saveBtn.disabled = false;
            }
        });
    }

    /**
     * Saved List Page: Transparent Pencil ↔ Check Edit Mode Toggle (0px shift)
     */
    function initWikiSavedEditMode() {
        const editToggle = document.getElementById('wikiSavedEditToggle');
        const listContainer = document.getElementById('wikiSavedList');
        if (!editToggle || !listContainer) {
            return;
        }

        editToggle.addEventListener('click', function () {
            const isEditing = listContainer.classList.toggle('is-editing');
            editToggle.classList.toggle('is-active', isEditing);
            editToggle.setAttribute('aria-pressed', String(isEditing));
            editToggle.setAttribute(
                'aria-label',
                isEditing ? 'Hoàn tất chỉnh sửa danh sách đã lưu' : 'Chỉnh sửa danh sách bài viết đã lưu'
            );
        });
    }

    function decrementSavedCountLabel() {
        const countEl = document.getElementById('wikiSavedCountLabel');
        if (!countEl) {
            return;
        }
        const raw = parseInt(countEl.getAttribute('data-total-count') || '', 10);
        if (!Number.isNaN(raw) && raw > 0) {
            const next = raw - 1;
            countEl.setAttribute('data-total-count', String(next));
            countEl.textContent = next + ' bài viết';
        }
    }

    /**
     * Saved List Page: Remove / Unsave Article
     * Supports both production .wiki-saved-card and legacy .wiki-saved-item selectors.
     */
    function initWikiSavedListRemoval() {
        const removeButtons = document.querySelectorAll('.js-wiki-unsave-btn');
        if (!removeButtons || removeButtons.length === 0) {
            return;
        }

        removeButtons.forEach(function (btn) {
            btn.addEventListener('click', async function (e) {
                e.preventDefault();

                const unsaveUrl = btn.getAttribute('data-unsave-url');
                const csrfToken = btn.getAttribute('data-csrf-token');
                const csrfHeader = btn.getAttribute('data-csrf-header');
                const itemCard = (typeof btn.closest === 'function')
                    ? (btn.closest('.wiki-saved-card') || btn.closest('.wiki-saved-item'))
                    : null;

                if (!unsaveUrl) {
                    return;
                }

                btn.disabled = true;
                if (itemCard && itemCard.classList) {
                    itemCard.classList.add('is-removing');
                }

                try {
                    const headers = {};
                    if (csrfToken && csrfHeader) {
                        headers[csrfHeader] = csrfToken;
                    }

                    const response = await fetch(unsaveUrl, {
                        method: 'DELETE',
                        headers: headers
                    });

                    if (response.redirected) {
                        const validRedirectUrl = getValidSecurityRedirectUrl(response.url);
                        if (validRedirectUrl) {
                            window.location.href = validRedirectUrl;
                        } else {
                            showWikiToast('Không thể bỏ lưu bài viết. Vui lòng thử lại sau.');
                            if (itemCard && itemCard.classList) {
                                itemCard.classList.remove('is-removing');
                            }
                            btn.disabled = false;
                        }
                        return;
                    }

                    if (response.status === 204) {
                        if (itemCard) {
                            itemCard.remove();
                        }
                        decrementSavedCountLabel();
                        const remainingCards = document.querySelectorAll('.wiki-saved-card');
                        const remaining = remainingCards.length > 0
                            ? remainingCards
                            : document.querySelectorAll('.wiki-saved-item');
                        if (remaining.length === 0) {
                            const listContainer = document.getElementById('wikiSavedList');
                            const currentPage = listContainer
                                ? parseInt(listContainer.getAttribute('data-current-page') || '0', 10)
                                : 0;
                            if (currentPage > 0) {
                                window.location.href = '/wiki/saved?page=' + (currentPage - 1);
                            } else {
                                window.location.reload();
                            }
                        }
                    } else if (response.status === 401) {
                        window.location.href = '/login';
                    } else {
                        showWikiToast('Không thể bỏ lưu bài viết. Vui lòng thử lại sau.');
                        if (itemCard && itemCard.classList) {
                            itemCard.classList.remove('is-removing');
                        }
                        btn.disabled = false;
                    }
                } catch (err) {
                    console.error('Lỗi khi bỏ lưu bài viết Wiki:', err);
                    showWikiToast('Không thể kết nối đến máy chủ. Vui lòng kiểm tra lại kết nối mạng.');
                    if (itemCard && itemCard.classList) {
                        itemCard.classList.remove('is-removing');
                    }
                    btn.disabled = false;
                }
            });
        });
    }

    /**
     * Generic Toast Notification (Wiki Semantic Tokens)
     */
    function showWikiToast(message) {
        const existingToast = document.getElementById('wikiSavedToast');
        if (existingToast) {
            existingToast.remove();
        }

        const toast = document.createElement('div');
        toast.id = 'wikiSavedToast';
        toast.setAttribute('role', 'alert');
        toast.setAttribute('aria-live', 'polite');
        toast.style.cssText = [
            'position: fixed',
            'bottom: 24px',
            'right: 24px',
            'max-width: 360px',
            'padding: 12px 16px',
            'background-color: var(--kl-bg-elevated, var(--surface-bg, #181a1f))',
            'color: var(--kl-fg-primary, var(--text-primary, #efece6))',
            'border: 1px solid var(--kl-border-strong, var(--border-color, #3d414d))',
            'font-size: 13.5px',
            'line-height: 1.5',
            'border-radius: 10px',
            'box-shadow: var(--kl-shadow-popover, 0 16px 40px rgba(0, 0, 0, 0.28))',
            'z-index: 9999',
            'display: flex',
            'align-items: center',
            'justify-content: space-between',
            'gap: 12px',
            'transition: opacity 0.25s ease, transform 0.25s ease',
            'opacity: 0',
            'transform: translateY(10px)'
        ].join(';');

        const textSpan = document.createElement('span');
        textSpan.textContent = message;
        toast.appendChild(textSpan);

        const closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.setAttribute('aria-label', 'Đóng');
        closeBtn.innerHTML = '&times;';
        closeBtn.style.cssText = [
            'background: transparent',
            'border: none',
            'color: var(--kl-fg-secondary, var(--text-secondary, #b0b3bb))',
            'font-size: 18px',
            'line-height: 1',
            'cursor: pointer',
            'padding: 0 4px'
        ].join(';');
        closeBtn.addEventListener('click', function () {
            toast.style.opacity = '0';
            toast.style.transform = 'translateY(10px)';
            setTimeout(function () {
                if (toast.parentNode) {
                    toast.remove();
                }
            }, 250);
        });
        toast.appendChild(closeBtn);

        document.body.appendChild(toast);

        requestAnimationFrame(function () {
            toast.style.opacity = '1';
            toast.style.transform = 'translateY(0)';
        });

        setTimeout(function () {
            if (toast.parentNode) {
                toast.style.opacity = '0';
                toast.style.transform = 'translateY(10px)';
                setTimeout(function () {
                    if (toast.parentNode) {
                        toast.remove();
                    }
                }, 250);
            }
        }, 5000);
    }
})();
