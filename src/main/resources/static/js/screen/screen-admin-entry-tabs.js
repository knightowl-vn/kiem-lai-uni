/**
 * Accessible 5-Tab Controller for Screen Episode Admin Detail Page.
 * Implements WAI-ARIA Tabs (ArrowLeft/ArrowRight/Home/End), URL hash deep-linking
 * (#tab=info|video|tracks|characters|advanced), and custom event notification for lazy tool loading.
 */
(function (root) {
    'use strict';

    var VALID_TABS = ['info', 'video', 'tracks', 'characters', 'advanced'];

    function parseTabFromHash(hashStr) {
        if (!hashStr) return null;
        var match = String(hashStr).match(/^#?tab=([a-z]+)$/i);
        if (!match) return null;
        var key = match[1].toLowerCase();
        return VALID_TABS.indexOf(key) !== -1 ? key : null;
    }

    function initScreenEntryTabs(options) {
        if (typeof document === 'undefined') return null;
        var tablist = document.getElementById('screenEntryTabList');
        if (!tablist) return null;

        var tabs = Array.prototype.slice.call(tablist.querySelectorAll('[role="tab"][data-tab-key]'));
        if (tabs.length === 0) return null;

        var panelsByKey = {};
        var tabsByKey = {};
        tabs.forEach(function (tab) {
            var key = tab.getAttribute('data-tab-key');
            var panelId = tab.getAttribute('aria-controls');
            var panel = panelId ? document.getElementById(panelId) : null;
            if (key && panel) {
                tabsByKey[key] = tab;
                panelsByKey[key] = panel;
            }
        });

        var currentKey = null;

        function dispatchTabChanged(key) {
            if (typeof document.dispatchEvent !== 'function') return;
            var evt;
            if (typeof CustomEvent === 'function') {
                evt = new CustomEvent('screen:admin-tab-changed', { detail: { tabKey: key } });
            } else {
                evt = { type: 'screen:admin-tab-changed', detail: { tabKey: key } };
            }
            document.dispatchEvent(evt);
        }

        function activateTab(tabKey, opts) {
            opts = opts || {};
            if (!tabsByKey[tabKey] || !panelsByKey[tabKey]) {
                return false;
            }
            currentKey = tabKey;

            tabs.forEach(function (tab) {
                var key = tab.getAttribute('data-tab-key');
                var isSelected = key === tabKey;
                tab.setAttribute('aria-selected', isSelected ? 'true' : 'false');
                tab.setAttribute('tabindex', isSelected ? '0' : '-1');
                var panel = panelsByKey[key];
                if (panel) {
                    panel.hidden = !isSelected;
                    if (isSelected) {
                        if (typeof panel.removeAttribute === 'function') {
                            panel.removeAttribute('hidden');
                        }
                    } else if (typeof panel.setAttribute === 'function') {
                        panel.setAttribute('hidden', '');
                    }
                }
            });

            if (opts.focus && typeof tabsByKey[tabKey].focus === 'function') {
                tabsByKey[tabKey].focus();
            }

            if (opts.updateHash !== false
                    && typeof window !== 'undefined'
                    && window.history
                    && typeof window.history.replaceState === 'function') {
                try {
                    window.history.replaceState(null, '', '#tab=' + tabKey);
                } catch (e) {
                    // Ignore history errors in sandboxed/file origins
                }
            }

            dispatchTabChanged(tabKey);
            return true;
        }

        tabs.forEach(function (tab, index) {
            tab.addEventListener('click', function () {
                var key = tab.getAttribute('data-tab-key');
                activateTab(key, { focus: false, updateHash: true });
            });

            tab.addEventListener('keydown', function (e) {
                if (!e) return;
                var nextIdx = null;
                if (e.key === 'ArrowRight') {
                    nextIdx = (index + 1) % tabs.length;
                } else if (e.key === 'ArrowLeft') {
                    nextIdx = (index - 1 + tabs.length) % tabs.length;
                } else if (e.key === 'Home') {
                    nextIdx = 0;
                } else if (e.key === 'End') {
                    nextIdx = tabs.length - 1;
                }
                if (nextIdx !== null) {
                    if (typeof e.preventDefault === 'function') {
                        e.preventDefault();
                    }
                    var nextKey = tabs[nextIdx].getAttribute('data-tab-key');
                    activateTab(nextKey, { focus: true, updateHash: true });
                }
            });
        });

        var opts = options || {};
        var hashTab = (typeof window !== 'undefined' && window.location)
            ? parseTabFromHash(window.location.hash)
            : null;
        var defaultTab = opts.defaultTab || tablist.getAttribute('data-default-tab') || 'video';
        var initialKey = (hashTab && tabsByKey[hashTab]) ? hashTab : (tabsByKey[defaultTab] ? defaultTab : tabs[0].getAttribute('data-tab-key'));

        activateTab(initialKey, { focus: false, updateHash: false });

        var api = {
            activateTab: activateTab,
            getActiveTab: function () { return currentKey; }
        };
        if (root) {
            root.ScreenAdminEntryTabsInstance = api;
        }
        return api;
    }

    var exported = {
        VALID_TABS: VALID_TABS,
        parseTabFromHash: parseTabFromHash,
        initScreenEntryTabs: initScreenEntryTabs
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (root) {
        root.ScreenAdminEntryTabs = exported;
        if (typeof document !== 'undefined') {
            document.addEventListener('DOMContentLoaded', function () {
                initScreenEntryTabs();
            });
        }
    }
})(typeof window !== 'undefined' ? window : globalThis);
