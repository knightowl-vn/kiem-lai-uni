/**
 * Kiem Lai Novel Reader — Chapter Bookmark & Bookmarks List Script
 *
 * Handles toggle bookmark on chapter reader page (POST / DELETE),
 * clean browsing vs editing mode toggle on bookmarks list page,
 * and removal of bookmarks with live count and error recovery.
 */
(function () {
    'use strict';

    function initAll() {
        initChapterBookmarkToggle();
        initBookmarkEditModeToggle();
        initBookmarkListRemoval();
    }

    if (typeof document !== 'undefined') {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', initAll);
        } else {
            initAll();
        }
    }

    function initChapterBookmarkToggle() {
        const bookmarkBtn = document.getElementById('novelChapterBookmarkBtn');
        if (!bookmarkBtn) {
            return;
        }

        bookmarkBtn.addEventListener('click', async function (e) {
            e.preventDefault();

            const chapterId = bookmarkBtn.getAttribute('data-chapter-id');
            const bookmarkUrl = bookmarkBtn.getAttribute('data-bookmark-url');
            const isBookmarked = bookmarkBtn.getAttribute('data-bookmarked') === 'true';
            const csrfToken = bookmarkBtn.getAttribute('data-csrf-token');
            const csrfHeader = bookmarkBtn.getAttribute('data-csrf-header');

            if (!chapterId || !bookmarkUrl) {
                return;
            }

            bookmarkBtn.disabled = true;

            try {
                const method = isBookmarked ? 'DELETE' : 'POST';
                const headers = {
                    'Content-Type': 'application/json'
                };
                if (csrfToken && csrfHeader) {
                    headers[csrfHeader] = csrfToken;
                }

                const response = await fetch(bookmarkUrl, {
                    method: method,
                    headers: headers
                });

                if (response.ok || response.status === 204) {
                    const newBookmarkedState = !isBookmarked;
                    bookmarkBtn.setAttribute('data-bookmarked', String(newBookmarkedState));
                    bookmarkBtn.setAttribute('aria-pressed', String(newBookmarkedState));
                    if (newBookmarkedState) {
                        bookmarkBtn.classList.add('is-bookmarked');
                    } else {
                        bookmarkBtn.classList.remove('is-bookmarked');
                    }

                    const textSpan = bookmarkBtn.querySelector('.novel-bookmark-btn-text');
                    if (textSpan) {
                        textSpan.textContent = newBookmarkedState ? 'Đã đánh dấu' : 'Đánh dấu';
                    }
                } else if (response.status === 409) {
                    showBookmarkLimitToast('Bạn đã đạt giới hạn 100 chương đã đánh dấu. Hãy bỏ một dấu trang trước khi thêm chương mới.');
                } else if (response.status === 401) {
                    window.location.href = '/login';
                }
            } catch (err) {
                console.error('Lỗi khi cập nhật dấu trang:', err);
            } finally {
                bookmarkBtn.disabled = false;
            }
        });
    }

    function initBookmarkEditModeToggle() {
        const toggleBtn = document.getElementById('novelBookmarksEditToggle');
        const listContainer = document.getElementById('novelBookmarksList');
        if (!toggleBtn || !listContainer) {
            return;
        }

        toggleBtn.addEventListener('click', function () {
            const nextEditing = !listContainer.classList.contains('is-editing');
            listContainer.classList.toggle('is-editing', nextEditing);
            toggleBtn.classList.toggle('is-editing', nextEditing);
            toggleBtn.setAttribute('aria-pressed', String(nextEditing));
            toggleBtn.setAttribute(
                'aria-label',
                nextEditing ? 'Hoàn tất chỉnh sửa dấu trang' : 'Chỉnh sửa danh sách dấu trang'
            );
            toggleBtn.title = nextEditing ? 'Hoàn tất' : 'Chỉnh sửa danh sách dấu trang';
        });
    }

    function showBookmarkLimitToast(message) {
        const existingToast = document.getElementById('novelBookmarkLimitToast');
        if (existingToast) {
            existingToast.remove();
        }

        const toast = document.createElement('div');
        toast.id = 'novelBookmarkLimitToast';
        toast.className = 'novel-bookmark-toast';
        toast.setAttribute('role', 'alert');
        toast.setAttribute('aria-live', 'polite');

        const textSpan = document.createElement('span');
        textSpan.textContent = message;
        toast.appendChild(textSpan);

        const closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.className = 'novel-bookmark-toast-close';
        closeBtn.setAttribute('aria-label', 'Đóng');
        closeBtn.innerHTML = '&times;';
        closeBtn.addEventListener('click', function () {
            toast.classList.remove('is-visible');
            setTimeout(function () {
                if (toast.parentNode) {
                    toast.remove();
                }
            }, 220);
        });
        toast.appendChild(closeBtn);

        document.body.appendChild(toast);

        if (typeof requestAnimationFrame === 'function') {
            requestAnimationFrame(function () {
                toast.classList.add('is-visible');
            });
        } else {
            toast.classList.add('is-visible');
        }

        setTimeout(function () {
            if (toast.parentNode) {
                toast.classList.remove('is-visible');
                setTimeout(function () {
                    if (toast.parentNode) {
                        toast.remove();
                    }
                }, 220);
            }
        }, 5000);
    }

    function updateBookmarkCollectionSummary() {
        const remaining = document.querySelectorAll('.novel-bookmark-item');
        const countEl = document.getElementById('novelBookmarksCount');
        if (countEl) {
            countEl.textContent = remaining.length + ' / 100 chương';
        }

        if (remaining.length === 0) {
            const listContainer = document.getElementById('novelBookmarksList');
            const emptyContainer = document.getElementById('novelBookmarksEmpty');
            const editToggle = document.getElementById('novelBookmarksEditToggle');
            const footnote = document.getElementById('novelBookmarksFootnote');
            if (listContainer) {
                listContainer.classList.add('d-none');
                listContainer.classList.remove('is-editing');
            }
            if (emptyContainer) emptyContainer.classList.remove('d-none');
            if (editToggle) editToggle.hidden = true;
            if (footnote) footnote.hidden = true;
        }
    }

    function setBookmarkListStatus(message, isError) {
        const statusEl = document.getElementById('novelBookmarksStatus');
        if (!statusEl) {
            return;
        }
        statusEl.textContent = message || '';
        statusEl.classList.toggle('is-error', Boolean(isError && message));
    }

    function initBookmarkListRemoval() {
        const removeButtons = document.querySelectorAll('.js-novel-bookmark-remove-btn');
        if (!removeButtons || removeButtons.length === 0) {
            return;
        }

        removeButtons.forEach(function (btn) {
            btn.addEventListener('click', async function (e) {
                e.preventDefault();
                e.stopPropagation();

                const unbookmarkUrl = btn.getAttribute('data-unbookmark-url');
                const csrfToken = btn.getAttribute('data-csrf-token');
                const csrfHeader = btn.getAttribute('data-csrf-header');
                const rowOrCard = btn.closest('.novel-bookmark-item');

                if (!unbookmarkUrl) {
                    return;
                }

                btn.disabled = true;
                if (rowOrCard) {
                    rowOrCard.classList.add('is-removing');
                }
                setBookmarkListStatus('', false);

                try {
                    const headers = {};
                    if (csrfToken && csrfHeader) {
                        headers[csrfHeader] = csrfToken;
                    }

                    const response = await fetch(unbookmarkUrl, {
                        method: 'DELETE',
                        headers: headers
                    });

                    if (response.ok || response.status === 204) {
                        if (rowOrCard) {
                            rowOrCard.remove();
                        }
                        updateBookmarkCollectionSummary();
                    } else if (response.status === 401) {
                        window.location.href = '/login';
                    } else {
                        if (rowOrCard) {
                            rowOrCard.classList.remove('is-removing');
                        }
                        btn.disabled = false;
                        setBookmarkListStatus('Không thể bỏ lưu chương này. Vui lòng thử lại.', true);
                    }
                } catch (err) {
                    console.error('Lỗi khi xóa dấu trang:', err);
                    if (rowOrCard) {
                        rowOrCard.classList.remove('is-removing');
                    }
                    btn.disabled = false;
                    setBookmarkListStatus('Không thể kết nối máy chủ. Vui lòng thử lại.', true);
                }
            });
        });
    }

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = {
            initChapterBookmarkToggle: initChapterBookmarkToggle,
            initBookmarkEditModeToggle: initBookmarkEditModeToggle,
            initBookmarkListRemoval: initBookmarkListRemoval,
            updateBookmarkCollectionSummary: updateBookmarkCollectionSummary
        };
    }
})();
