/**
 * Screen Public Watch — Modern HTML5 Video Player Controller (MS-08G2 / MS-08G2-UX01)
 *
 * Progressively enhances native HTML5 video playback on Public Screen Watch with:
 * - Compact runtime error & retry recovery UX (MS-08G2 / G2-C03 invariants)
 * - Accessible playback controls (Play/Pause, -10s / +10s seek, timeline, buffered bar)
 * - Volume/Mute, Playback speed selector (0.5x - 2x), Fullscreen & PiP
 * - Scoped keyboard shortcuts and mobile double-tap seeking
 * - Client-side Resume Watching (throttled localStorage + resume dialog)
 * - Next Episode control bar action and unobtrusive near-end prompt
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenPlayer = factory();
    }
}(typeof self !== 'undefined' ? self : this, function () {
    'use strict';

    var MEDIA_ERR_ABORTED = 1;
    var MEDIA_ERR_NETWORK = 2;
    var MEDIA_ERR_DECODE = 3;
    var MEDIA_ERR_SRC_NOT_SUPPORTED = 4;

    var ALLOWED_SPEEDS = [0.5, 0.75, 1, 1.25, 1.5, 2];
    var STORAGE_KEY_PREFIX = 'kiemlai.screen.watchProgress.v1:';
    var SPEED_STORAGE_KEY = 'kiemlai.screen.playbackSpeed.v1';
    var AUDIO_STORAGE_KEY = 'kiemlai.screen.audioPreference.v1';
    var RESUME_MIN_SECONDS = 30;
    var RESUME_END_MARGIN_SECONDS = 30;
    var SAVE_THROTTLE_MS = 5000;
    var SEEK_STEP_SECONDS = 10;
    var NEXT_UP_WINDOW_SECONDS = 45;
    var NEXT_UP_MIN_DURATION_SECONDS = 120;

    /**
     * Maps MediaError codes to localized Vietnamese user-facing messages.
     *
     * @param {MediaError|number|null|undefined} error
     * @returns {string} Localized explanation
     */
    function getErrorMessage(error) {
        var code = null;
        if (error !== null && error !== undefined) {
            if (typeof error === 'object' && typeof error.code === 'number') {
                code = error.code;
            } else if (typeof error === 'number') {
                code = error;
            }
        }

        switch (code) {
            case MEDIA_ERR_ABORTED:
                return 'Quá trình tải video đã bị hủy. Vui lòng thử lại.';
            case MEDIA_ERR_NETWORK:
                return 'Mất kết nối mạng trong quá trình phát video. Vui lòng kiểm tra đường truyền.';
            case MEDIA_ERR_DECODE:
                return 'Định dạng video hoặc âm thanh không được trình duyệt này hỗ trợ.';
            case MEDIA_ERR_SRC_NOT_SUPPORTED:
                return 'Không thể tải video từ máy chủ hoặc định dạng chưa sẵn sàng.';
            default:
                return 'Không thể tải video. Vui lòng kiểm tra kết nối mạng hoặc thử lại.';
        }
    }

    /**
     * Formats seconds into M:SS or H:MM:SS, or '--:--' when unknown/non-finite.
     *
     * @param {number|null|undefined} seconds
     * @returns {string}
     */
    function formatTime(seconds) {
        if (typeof seconds !== 'number' || !isFinite(seconds) || seconds < 0) {
            return '--:--';
        }
        var total = Math.floor(seconds);
        var hours = Math.floor(total / 3600);
        var minutes = Math.floor((total % 3600) / 60);
        var secs = total % 60;
        var secStr = secs < 10 ? '0' + secs : String(secs);
        if (hours > 0) {
            var minStr = minutes < 10 ? '0' + minutes : String(minutes);
            return hours + ':' + minStr + ':' + secStr;
        }
        return minutes + ':' + secStr;
    }

    /**
     * Normalizes a stable media progress source identity key (e.g. 'hls:<assetId>:v1' or 'asset:<assetId>').
     *
     * @param {string|null|undefined} rawKey
     * @returns {string}
     */
    function normalizeProgressSourceKey(rawKey) {
        if (!rawKey || typeof rawKey !== 'string') {
            return '';
        }
        return rawKey.trim();
    }

    /**
     * Parses a progress source key into normalized asset identity and optional version metadata
     * to distinguish compatible transport switches from incompatible media replacements.
     *
     * @param {string|null|undefined} rawKey
     * @returns {{ raw: string, kind: string, assetId: string|null, version: string|null }|null}
     */
    function parseProgressSourceKey(rawKey) {
        var norm = normalizeProgressSourceKey(rawKey);
        if (!norm) {
            return null;
        }
        var hlsVersioned = /^hls:([^:\s]+):v(\d+)$/i.exec(norm);
        if (hlsVersioned) {
            return { raw: norm, kind: 'hls_versioned', assetId: hlsVersioned[1].toLowerCase(), version: hlsVersioned[2] };
        }
        var hlsUnversioned = /^hls:([^:\s]+)$/i.exec(norm);
        if (hlsUnversioned) {
            return { raw: norm, kind: 'hls_unversioned', assetId: hlsUnversioned[1].toLowerCase(), version: null };
        }
        var assetKey = /^asset:([^:\s]+)$/i.exec(norm);
        if (assetKey) {
            return { raw: norm, kind: 'asset', assetId: assetKey[1].toLowerCase(), version: null };
        }
        var mediaUrl = /\/media\/assets\/([^/?#\s]+)\/content$/i.exec(norm);
        if (mediaUrl) {
            return { raw: norm, kind: 'mp4_url', assetId: mediaUrl[1].toLowerCase(), version: null };
        }
        return { raw: norm, kind: 'opaque', assetId: null, version: null };
    }

    /**
     * Classifies a source identity transition between previous and next progress source keys:
     * - 'UNCHANGED': identical identity or empty next key
     * - 'INITIAL': first authoritative identity learned on startup (prevKey was empty)
     * - 'COMPATIBLE_UPGRADE': same underlying asset transitioning between unversioned MP4/asset and HLS
     * - 'INCOMPATIBLE': replaced media asset or different HLS source version (must invalidate seeks/resume)
     *
     * @param {string|null|undefined} prevKey
     * @param {string|null|undefined} nextKey
     * @returns {'UNCHANGED'|'INITIAL'|'COMPATIBLE_UPGRADE'|'INCOMPATIBLE'}
     */
    function classifySourceIdentityTransition(prevKey, nextKey) {
        var prevNorm = normalizeProgressSourceKey(prevKey);
        var nextNorm = normalizeProgressSourceKey(nextKey);
        if (!nextNorm || prevNorm === nextNorm) {
            return 'UNCHANGED';
        }
        if (!prevNorm) {
            return 'INITIAL';
        }
        var prevParsed = parseProgressSourceKey(prevNorm);
        var nextParsed = parseProgressSourceKey(nextNorm);
        if (prevParsed && nextParsed && prevParsed.assetId && nextParsed.assetId) {
            if (prevParsed.assetId !== nextParsed.assetId) {
                return 'INCOMPATIBLE';
            }
            if (prevParsed.version !== null && nextParsed.version !== null) {
                return prevParsed.version === nextParsed.version ? 'UNCHANGED' : 'INCOMPATIBLE';
            }
            // Same asset ID, one side is unversioned (e.g. 'asset:<id>' or MP4 URL <-> 'hls:<id>:v1')
            return 'COMPATIBLE_UPGRADE';
        }
        return 'INCOMPATIBLE';
    }

    function areSourceKeysCompatible(keyA, keyB) {
        var status = classifySourceIdentityTransition(keyA, keyB);
        return status === 'UNCHANGED' || status === 'COMPATIBLE_UPGRADE';
    }

    /**
     * Normalizes a video source URL to a stable path without query parameters or hashes.
     *
     * @param {string|null|undefined} rawSrc
     * @returns {string}
     */
    function normalizeVideoSrc(rawSrc) {
        if (!rawSrc || typeof rawSrc !== 'string') {
            return '';
        }
        var trimmed = rawSrc.trim();
        if (!trimmed) {
            return '';
        }
        var noHash = trimmed.split('#')[0];
        var noQuery = noHash.split('?')[0];
        return noQuery;
    }

    /**
     * Normalizes a URL or path to a clean path string for safe comparison.
     * Strips scheme, host, port, query parameters, hash fragments, and trailing slashes.
     *
     * @param {string|null|undefined} url
     * @returns {string} Normalized path (e.g. '/media/assets/123/variants/w600')
     */
    function normalizePath(url) {
        if (!url || typeof url !== 'string') {
            return '';
        }
        var trimmed = url.trim();
        if (!trimmed) {
            return '';
        }
        var pathPart = trimmed;
        var schemeIdx = pathPart.indexOf('://');
        if (schemeIdx !== -1) {
            var afterScheme = pathPart.substring(schemeIdx + 3);
            var slashIdx = afterScheme.indexOf('/');
            pathPart = slashIdx !== -1 ? afterScheme.substring(slashIdx) : '/';
        }
        pathPart = pathPart.split('#')[0].split('?')[0];
        if (pathPart.length > 1 && pathPart.charAt(pathPart.length - 1) === '/') {
            pathPart = pathPart.substring(0, pathPart.length - 1);
        }
        return pathPart;
    }

    /**
     * Determines whether a decodable video frame is genuinely available for display.
     * Checks that the media is not actively seeking and has reached at least
     * HAVE_CURRENT_DATA (readyState >= 2).
     *
     * @param {HTMLMediaElement|Object} vid
     * @returns {boolean}
     */
    function isVideoFrameReady(vid) {
        if (!vid) {
            return false;
        }
        if (vid.seeking === true) {
            return false;
        }
        if (typeof vid.readyState === 'number') {
            return vid.readyState >= 2;
        }
        return false;
    }

    function setElementHidden(el, hidden) {
        if (!el) {
            return;
        }
        if (hidden) {
            if (typeof el.setAttribute === 'function') {
                el.setAttribute('hidden', '');
            }
            el.hidden = true;
        } else {
            if (typeof el.removeAttribute === 'function') {
                el.removeAttribute('hidden');
            }
            el.hidden = false;
        }
    }

    /**
     * Initializes the Screen Watch player controller.
     *
     * @param {Document|HTMLElement} [root] Optional container or document (defaults to global document)
     * @param {Object} [options] Optional overrides (storage, now, etc.)
     * @returns {Object|null} Controller instance or null if required elements are not present
     */
    function init(root, options) {
        var context = root || (typeof document !== 'undefined' ? document : null);
        if (!context || typeof context.querySelector !== 'function') {
            return null;
        }

        var opts = options || {};
        var video = context.querySelector('.screen-watch-video') || context.querySelector('video');
        var errorContainer = context.querySelector('#screenPlayerError') || context.querySelector('.screen-watch-player-error');

        if (!video || !errorContainer) {
            return null;
        }

        // Prevent duplicate listener attachment if init() is called repeatedly on the same video
        if (video._screenPlayerController && typeof video._screenPlayerController.destroy === 'function') {
            video._screenPlayerController.destroy();
        }

        var playerWrap = context.querySelector('#screenPlayerWrap')
            || context.querySelector('.screen-watch-player-wrap')
            || video.parentNode
            || null;

        var errorMessageEl = errorContainer.querySelector('#screenPlayerErrorMessage')
            || errorContainer.querySelector('.screen-watch-player-error-message');
        var retryBtn = errorContainer.querySelector('#screenPlayerRetryBtn')
            || errorContainer.querySelector('.screen-watch-player-retry-btn');

        // Optional UX01 controls and overlays
        var controlsContainer = context.querySelector('#screenPlayerControls')
            || context.querySelector('.screen-player-controls');
        var bufferingEl = context.querySelector('#screenPlayerBuffering');
        var bufferingTextEl = context.querySelector('#screenPlayerBufferingText')
            || (bufferingEl && bufferingEl.querySelector ? bufferingEl.querySelector('.screen-player-buffering-text') : null);
        var seekFeedbackEl = context.querySelector('#screenPlayerSeekFeedback');
        var seekFeedbackTextEl = context.querySelector('#screenPlayerSeekFeedbackText')
            || (seekFeedbackEl && seekFeedbackEl.querySelector ? seekFeedbackEl.querySelector('span') : null);
        var bigPlayBtn = context.querySelector('#screenPlayerBigPlayBtn');

        var initialBufferThreshold = (typeof opts.initialBufferThreshold === 'number' && opts.initialBufferThreshold >= 0)
            ? opts.initialBufferThreshold
            : 1.5;
        var startupTimeoutMs = (typeof opts.startupTimeoutMs === 'number' && opts.startupTimeoutMs > 0)
            ? opts.startupTimeoutMs
            : 2000;

        var StartupState = {
            IDLE: 'IDLE',
            PREPARING: 'PREPARING',
            STARTING: 'STARTING',
            PLAYING: 'PLAYING',
            FAILED_OR_CANCELLED: 'FAILED_OR_CANCELLED'
        };
        var startupState = StartupState.IDLE;
        var hasInitialPlaybackOccurred = false;
        var prepareTimeoutTimer = null;
        var prepareCheckTimer = null;
        var activePreparationTargetPos = 0;
        var onPrepareProgressHandler = null;
        var onPrepareCanPlayHandler = null;
        var playAttemptSeq = 0;
        var previousPreload = (video && video.preload) ? video.preload : 'metadata';
        var isDestroyed = false;

        var playPauseBtn = context.querySelector('#screenPlayerPlayPauseBtn');
        var playIcon = playPauseBtn && playPauseBtn.querySelector ? playPauseBtn.querySelector('.screen-player-icon--play') : null;
        var pauseIcon = playPauseBtn && playPauseBtn.querySelector ? playPauseBtn.querySelector('.screen-player-icon--pause') : null;

        var rewindBtn = context.querySelector('#screenPlayerRewindBtn');
        var forwardBtn = context.querySelector('#screenPlayerForwardBtn');

        var muteBtn = context.querySelector('#screenPlayerMuteBtn');
        var volumeIcon = muteBtn && muteBtn.querySelector ? muteBtn.querySelector('.screen-player-icon--volume') : null;
        var mutedIcon = muteBtn && muteBtn.querySelector ? muteBtn.querySelector('.screen-player-icon--muted') : null;
        var volumeSlider = context.querySelector('#screenPlayerVolumeSlider');

        var currentTimeEl = context.querySelector('#screenPlayerCurrentTime');
        var durationEl = context.querySelector('#screenPlayerDuration');
        var seekSlider = context.querySelector('#screenPlayerSeekSlider');
        var playedBar = context.querySelector('#screenPlayerPlayedBar');
        var bufferedBar = context.querySelector('#screenPlayerBufferedBar');

        var speedBtn = context.querySelector('#screenPlayerSpeedBtn');
        var speedLabel = context.querySelector('#screenPlayerSpeedLabel');
        var speedMenu = context.querySelector('#screenPlayerSpeedMenu');

        var settingsWrap = context.querySelector('#screenPlayerSettingsWrap')
            || context.querySelector('.screen-player-settings-wrap');
        var settingsBtn = context.querySelector('#screenPlayerSettingsBtn')
            || context.querySelector('.screen-player-settings-btn');
        var settingsMenu = context.querySelector('#screenPlayerSettingsMenu')
            || context.querySelector('.screen-player-settings-menu');
        var settingsHub = context.querySelector('#screenPlayerSettingsHub');
        var settingsCloseBtn = context.querySelector('#screenPlayerSettingsCloseBtn');
        var settingsRowQuality = context.querySelector('#screenPlayerSettingsRowQuality');
        var settingsRowAudio = context.querySelector('#screenPlayerSettingsRowAudio');
        var settingsRowSubtitles = context.querySelector('#screenPlayerSettingsRowSubtitles');
        var settingsRowSpeed = context.querySelector('#screenPlayerSettingsRowSpeed');
        var settingsRowSubtitleStyle = context.querySelector('#screenPlayerSettingsRowSubtitleStyle');
        var settingsValueQuality = context.querySelector('#screenPlayerSettingsValueQuality');
        var settingsValueAudio = context.querySelector('#screenPlayerSettingsValueAudio');
        var settingsValueSubtitles = context.querySelector('#screenPlayerSettingsValueSubtitles');
        var settingsValueSubtitleStyle = context.querySelector('#screenPlayerSettingsValueSubtitleStyle');
        var settingsSpeedBadge = context.querySelector('#screenPlayerSettingsSpeedBadge')
            || (settingsMenu && settingsMenu.querySelector ? settingsMenu.querySelector('.screen-player-settings-speed-badge') : null);
        var hasHierarchicalSettings = Boolean(settingsMenu && settingsHub);
        var activeSettingsView = 'hub';
        var lastSettingsHubNav = null;
        var subtitleStyleSection = context.querySelector('#screenPlayerSubtitleStyleSettings');
        var subtitleLayerStageEl = context.querySelector('#screenWatchSubtitleLayerStage');
        var subtitleStyleResetBtn = context.querySelector('#screenPlayerSubtitleStyleResetBtn');
        var subtitleSizeUnsupportedNote = context.querySelector('#screenPlayerSubtitleSizeUnsupportedNote');
        var subtitleSizeOptions = (subtitleStyleSection && typeof subtitleStyleSection.querySelectorAll === 'function')
            ? subtitleStyleSection.querySelectorAll('[data-sub-size]')
            : [];
        var subtitleFontOptions = (subtitleStyleSection && typeof subtitleStyleSection.querySelectorAll === 'function')
            ? subtitleStyleSection.querySelectorAll('[data-sub-font]')
            : [];
        var subtitleAppearanceOptions = (subtitleStyleSection && typeof subtitleStyleSection.querySelectorAll === 'function')
            ? subtitleStyleSection.querySelectorAll('[data-sub-appearance]')
            : [];

        function collectSpeedOptions() {
            var arr = [];
            if (speedMenu && typeof speedMenu.querySelectorAll === 'function') {
                var sm = speedMenu.querySelectorAll('.screen-player-speed-option');
                for (var i = 0; i < sm.length; i++) {
                    if (typeof sm[i].getAttribute !== 'function' || sm[i].getAttribute('data-speed') !== null) {
                        arr.push(sm[i]);
                    }
                }
            }
            if (settingsMenu && typeof settingsMenu.querySelectorAll === 'function') {
                var setm = settingsMenu.querySelectorAll('.screen-player-speed-option');
                for (var j = 0; j < setm.length; j++) {
                    if (typeof setm[j].getAttribute === 'function' && setm[j].getAttribute('data-speed') !== null) {
                        arr.push(setm[j]);
                    }
                }
            }
            return arr;
        }
        var speedOptions = collectSpeedOptions();

        var pipBtn = context.querySelector('#screenPlayerPipBtn');
        var fullscreenBtn = context.querySelector('#screenPlayerFullscreenBtn');
        var expandIcon = fullscreenBtn && fullscreenBtn.querySelector ? fullscreenBtn.querySelector('.screen-player-icon--expand') : null;
        var compressIcon = fullscreenBtn && fullscreenBtn.querySelector ? fullscreenBtn.querySelector('.screen-player-icon--compress') : null;

        var resumeModal = context.querySelector('#screenPlayerResumeModal');
        var resumeTitleEl = context.querySelector('#screenPlayerResumeTitle');
        var resumeMessageEl = context.querySelector('#screenPlayerResumeMessage');
        var resumeConfirmBtn = context.querySelector('#screenPlayerResumeConfirmBtn');
        var resumeResetBtn = context.querySelector('#screenPlayerResumeResetBtn');

        var nextEpBtn = context.querySelector('#screenPlayerNextEpBtn');
        var nextUpPrompt = context.querySelector('#screenPlayerNextUpPrompt');
        var nextUpDismissBtn = context.querySelector('#screenPlayerNextUpDismissBtn');
        var skipIntroBtn = context.querySelector('#screenPlayerSkipIntroBtn');
        var skipOutroBtn = context.querySelector('#screenPlayerSkipOutroBtn');
        var nextOutroLink = context.querySelector('#screenPlayerNextOutroLink');

        var LABEL_SKIP_INTRO = 'Bỏ qua mở đầu';
        var LABEL_SKIP_OUTRO = 'Bỏ qua phần kết';
        var LABEL_NEXT_EPISODE = 'Tập tiếp theo';

        var posterEl = context.querySelector('#screenPlayerPoster')
            || context.querySelector('.screen-player-poster');
        var posterImgEl = posterEl && posterEl.querySelector
            ? (posterEl.querySelector('#screenPlayerPosterImg') || posterEl.querySelector('img'))
            : (context.querySelector('#screenPlayerPosterImg') || null);

        var sources = [];
        if (typeof video.querySelectorAll === 'function') {
            sources = video.querySelectorAll('source');
        } else if (video.getElementsByTagName) {
            sources = video.getElementsByTagName('source');
        }

        // Metadata & Identity
        var entryId = (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-entry-id')) || '';
        var entryLabel = (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-entry-label')) || '';
        var rawVideoSrc = (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-video-src'))
            || (sources.length > 0 && typeof sources[0].getAttribute === 'function' ? sources[0].getAttribute('src') : '')
            || video.currentSrc
            || video.src
            || '';
        var videoSrc = normalizeVideoSrc(rawVideoSrc);
        var rawProgressSourceKey = opts.progressSourceKey !== undefined
            ? opts.progressSourceKey
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-progress-source-key') : '');
        var progressSourceKey = normalizeProgressSourceKey(rawProgressSourceKey);
        var isHlsOnly = Boolean(
            (opts.hlsOnly !== undefined
                ? opts.hlsOnly
                : (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-hls-only') === 'true'))
            || !videoSrc
        );
        var hlsBridge = null;
        var playbackMode = isHlsOnly ? 'HLS_PENDING' : 'MP4';
        var attrDuration = playerWrap && typeof playerWrap.getAttribute === 'function'
            ? parseFloat(playerWrap.getAttribute('data-duration-seconds'))
            : NaN;

        var hasIntroOpt = opts.hasIntro !== undefined
            ? Boolean(opts.hasIntro)
            : (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-has-intro') === 'true');
        var rawIntroStart = opts.introStartSeconds !== undefined
            ? opts.introStartSeconds
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-intro-start-seconds') : null);
        var rawIntroEnd = opts.introEndSeconds !== undefined
            ? opts.introEndSeconds
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-intro-end-seconds') : null);

        var introStartSeconds = (rawIntroStart !== null && rawIntroStart !== '' && !isNaN(Number(rawIntroStart)) && isFinite(Number(rawIntroStart)))
            ? Number(rawIntroStart)
            : null;
        var introEndSeconds = (rawIntroEnd !== null && rawIntroEnd !== '' && !isNaN(Number(rawIntroEnd)) && isFinite(Number(rawIntroEnd)))
            ? Number(rawIntroEnd)
            : null;

        var isIntroValid = Boolean(
            hasIntroOpt &&
            introStartSeconds !== null &&
            introEndSeconds !== null &&
            introStartSeconds >= 0 &&
            introEndSeconds > introStartSeconds
        );

        var hasOutroOpt = opts.hasOutro !== undefined
            ? Boolean(opts.hasOutro)
            : (playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-has-outro') === 'true');
        var rawOutroStart = opts.outroStartSeconds !== undefined
            ? opts.outroStartSeconds
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-outro-start-seconds') : null);
        var rawOutroEnd = opts.outroEndSeconds !== undefined
            ? opts.outroEndSeconds
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-outro-end-seconds') : null);

        var outroStartSeconds = (rawOutroStart !== null && rawOutroStart !== '' && !isNaN(Number(rawOutroStart)))
            ? Number(rawOutroStart)
            : null;
        var outroEndSeconds = (rawOutroEnd !== null && rawOutroEnd !== '' && !isNaN(Number(rawOutroEnd)))
            ? Number(rawOutroEnd)
            : null;

        var isOutroValid = Boolean(
            hasOutroOpt &&
            outroStartSeconds !== null &&
            outroStartSeconds >= 0 &&
            (outroEndSeconds === null || outroEndSeconds > outroStartSeconds)
        );

        var rawNextUrl = (opts && opts.nextUrl !== undefined)
            ? opts.nextUrl
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-next-url') : null);
        var rawNextLabel = (opts && opts.nextLabel !== undefined)
            ? opts.nextLabel
            : (playerWrap && typeof playerWrap.getAttribute === 'function' ? playerWrap.getAttribute('data-next-label') : null);

        var nextUrl = (rawNextUrl !== null && rawNextUrl !== undefined) ? String(rawNextUrl).trim() : '';
        if (!nextUrl && nextOutroLink && typeof nextOutroLink.getAttribute === 'function') {
            var linkHref = nextOutroLink.getAttribute('href');
            if (linkHref) {
                nextUrl = String(linkHref).trim();
            }
        }
        if (!nextUrl) {
            var fallbackLink = context && typeof context.querySelector === 'function'
                ? (context.querySelector('#screenPlayerNextUpLink') || context.querySelector('#screenPlayerNextEpBtn'))
                : null;
            if (fallbackLink && typeof fallbackLink.getAttribute === 'function') {
                var fHref = fallbackLink.getAttribute('href');
                if (fHref) {
                    nextUrl = String(fHref).trim();
                }
            }
        }

        var nextLabel = (rawNextLabel !== null && rawNextLabel !== undefined) ? String(rawNextLabel).trim() : '';

        var hasNext = (opts && opts.hasNext !== undefined)
            ? Boolean(opts.hasNext)
            : ((playerWrap && typeof playerWrap.getAttribute === 'function' && playerWrap.getAttribute('data-has-next') !== null)
                ? (playerWrap.getAttribute('data-has-next') === 'true')
                : Boolean(nextUrl && nextUrl.length > 0));

        var storage = opts.storage !== undefined
            ? opts.storage
            : (typeof window !== 'undefined' && window ? getSafeLocalStorage(window) : (typeof localStorage !== 'undefined' ? localStorage : null));
        var nowFn = typeof opts.now === 'function' ? opts.now : function () { return Date.now(); };

        var retrySeq = 0;
        var lastPlaybackIntent = null; // 'play' | 'pause' | null
        var isRestoringAudio = false;
        var hasPlayedOrSeeked = false;
        var hasRenderedVideoFrame = false;
        var lastFailedPosterUrl = null;
        var lastKnownPosition = 0;
        var pendingSeekPosition = null;
        var pendingSeekSourceKey = '';
        var pendingSeekGeneration = 0;
        var pendingRetryRestorePosition = null;
        var pendingRetryRestoreSourceKey = '';
        var pendingRetryGeneration = 0;
        var sourceIdentityGeneration = 0;
        var lastSavedAt = 0;
        var resumePromptPending = false;
        var resumeCandidate = null;
        var appliedResumeSourceKey = null;
        var resumePreviousActiveElement = null;
        var nextUpDismissed = false;
        var seekFeedbackTimer = null;
        var idleTimer = null;
        var touchTapTimer = null;
        var pendingTouchSide = null;
        var lastTouchTime = 0;
        var lastTouchSide = null;
        var TOUCH_DOUBLE_TAP_WINDOW_MS = (opts && typeof opts.touchDoubleTapWindowMs === 'number')
            ? opts.touchDoubleTapWindowMs
            : 280;

        function getSafeLocalStorage(win) {
            try {
                return win.localStorage || null;
            } catch (e) {
                return null;
            }
        }

        function getStorageKey() {
            if (!entryId) {
                return '';
            }
            return STORAGE_KEY_PREFIX + entryId;
        }

        function getEffectiveProgressSourceKey() {
            if (progressSourceKey) {
                return progressSourceKey;
            }
            if (videoSrc) {
                return videoSrc;
            }
            return '';
        }

        function setProgressSourceKey(newKey) {
            var normalized = normalizeProgressSourceKey(newKey);
            if (!normalized) {
                return { status: 'UNCHANGED', generation: sourceIdentityGeneration, sourceKey: getEffectiveProgressSourceKey() };
            }
            var previousEffective = getEffectiveProgressSourceKey();
            var transition = classifySourceIdentityTransition(previousEffective, normalized);
            progressSourceKey = normalized;
            if (playerWrap && typeof playerWrap.setAttribute === 'function') {
                playerWrap.setAttribute('data-progress-source-key', normalized);
            }

            if (transition === 'INCOMPATIBLE') {
                sourceIdentityGeneration++;
                retrySeq++;
                playAttemptSeq++;
                cancelPreparation('source_replaced');
                hideResumeModal();
                resumeCandidate = null;
                appliedResumeSourceKey = null;
                pendingSeekPosition = null;
                pendingSeekSourceKey = '';
                pendingSeekGeneration = sourceIdentityGeneration;
                pendingRetryRestorePosition = null;
                pendingRetryRestoreSourceKey = '';
                pendingRetryGeneration = sourceIdentityGeneration;
                lastKnownPosition = 0;
                hasPlayedOrSeeked = false;
                try {
                    if (typeof video.currentTime === 'number' && video.currentTime > 0) {
                        video.currentTime = 0;
                    }
                } catch (e) {}
                updateTimeline();
                evaluateInitialResume();
                evaluateSkipIntroAction();
                evaluateSkipOutroAction();
                evaluateNextUpPrompt();
                return { status: transition, generation: sourceIdentityGeneration, sourceKey: normalized };
            }

            if (transition === 'COMPATIBLE_UPGRADE') {
                if (pendingSeekPosition !== null && areSourceKeysCompatible(pendingSeekSourceKey, normalized)) {
                    pendingSeekSourceKey = normalized;
                }
                if (pendingRetryRestorePosition !== null && areSourceKeysCompatible(pendingRetryRestoreSourceKey, normalized)) {
                    pendingRetryRestoreSourceKey = normalized;
                }
                if (resumeCandidate && areSourceKeysCompatible(resumeCandidate.sourceKey, normalized)) {
                    resumeCandidate.sourceKey = normalized;
                }
                if (appliedResumeSourceKey && areSourceKeysCompatible(appliedResumeSourceKey, normalized)) {
                    appliedResumeSourceKey = normalized;
                }
            }

            if ((transition === 'INITIAL' || transition === 'COMPATIBLE_UPGRADE') && !hasPlayedOrSeeked && !resumePromptPending) {
                evaluateInitialResume();
            }
            return { status: transition, generation: sourceIdentityGeneration, sourceKey: normalized };
        }

        function registerHlsBridge(bridge) {
            hlsBridge = bridge || null;
        }

        function setPlaybackMode(mode) {
            if (typeof mode === 'string' && mode) {
                playbackMode = mode;
                if (playerWrap && typeof playerWrap.setAttribute === 'function') {
                    playerWrap.setAttribute('data-playback-mode', mode);
                }
            }
        }

        function getPlaybackMode() {
            if (hlsBridge && typeof hlsBridge.getMode === 'function') {
                var bridgeMode = hlsBridge.getMode();
                if (bridgeMode) {
                    return bridgeMode;
                }
            }
            if (playerWrap && typeof playerWrap.getAttribute === 'function') {
                var attrMode = playerWrap.getAttribute('data-playback-mode');
                if (attrMode) {
                    return attrMode;
                }
            }
            return playbackMode;
        }

        function setNativeControlsEnabled(enabled) {
            var useNative = Boolean(enabled);
            video.controls = useNative;
            if (useNative) {
                if (typeof video.setAttribute === 'function') {
                    video.setAttribute('controls', '');
                }
                if (playerWrap && playerWrap.classList) {
                    playerWrap.classList.add('is-native-controls');
                }
            } else {
                if (typeof video.removeAttribute === 'function') {
                    video.removeAttribute('controls');
                }
                if (playerWrap && playerWrap.classList) {
                    playerWrap.classList.remove('is-native-controls');
                }
            }
        }

        function onHlsMediaReady(readyOpts) {
            if (isDestroyed) {
                return;
            }
            var optsObj = readyOpts || {};
            if (typeof optsObj.sourceGeneration === 'number' && optsObj.sourceGeneration !== sourceIdentityGeneration) {
                return;
            }
            var currentKey = getEffectiveProgressSourceKey();
            if (optsObj.sourceKey && currentKey && !areSourceKeysCompatible(optsObj.sourceKey, currentKey)) {
                return;
            }
            if (pendingRetryRestorePosition !== null && pendingRetryRestorePosition > 0) {
                var retryValid = (pendingRetryGeneration === sourceIdentityGeneration)
                    && (!pendingRetryRestoreSourceKey || !currentKey || areSourceKeysCompatible(pendingRetryRestoreSourceKey, currentKey));
                var restoreTarget = pendingRetryRestorePosition;
                pendingRetryRestorePosition = null;
                pendingRetryRestoreSourceKey = '';
                if (retryValid) {
                    seekTo(restoreTarget);
                }
            } else if (pendingSeekPosition !== null && pendingSeekPosition > 0) {
                var seekValid = (pendingSeekGeneration === sourceIdentityGeneration)
                    && (!pendingSeekSourceKey || !currentKey || areSourceKeysCompatible(pendingSeekSourceKey, currentKey));
                var seekTarget = pendingSeekPosition;
                pendingSeekPosition = null;
                pendingSeekSourceKey = '';
                if (seekValid) {
                    seekTo(seekTarget);
                }
            } else if (!hasPlayedOrSeeked && !resumePromptPending) {
                evaluateInitialResume();
            }
            updateTimeline();
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function getEffectiveDuration() {
            if (typeof video.duration === 'number' && isFinite(video.duration) && video.duration > 0) {
                return video.duration;
            }
            if (video.seekable && typeof video.seekable.length === 'number' && video.seekable.length > 0 && typeof video.seekable.end === 'function') {
                try {
                    var seekableEnd = video.seekable.end(video.seekable.length - 1);
                    if (typeof seekableEnd === 'number' && isFinite(seekableEnd) && seekableEnd > 0) {
                        return seekableEnd;
                    }
                } catch (e) {
                    // Ignore seekable access error
                }
            }
            if (typeof attrDuration === 'number' && isFinite(attrDuration) && attrDuration > 0) {
                return attrDuration;
            }
            return null;
        }

        function getCurrentTimeSafe() {
            if (typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime >= 0) {
                return video.currentTime;
            }
            return 0;
        }

        // Progressive Enhancement Setup
        if (playerWrap && playerWrap.classList) {
            playerWrap.classList.add('is-enhanced');
            if (video.paused !== false) {
                playerWrap.classList.add('is-paused');
            } else {
                playerWrap.classList.add('is-playing');
            }
        }
        if (controlsContainer) {
            video.controls = false;
            if (typeof video.removeAttribute === 'function') {
                video.removeAttribute('controls');
            }
        }

        // =====================================================================
        // Error & Retry Logic (MS-08G2 / G2-C03 preserved invariants)
        // =====================================================================

        function showError(customMessage) {
            playAttemptSeq++;
            cancelPreparation('error');
            var msg = customMessage || getErrorMessage(video.error);
            if (errorMessageEl) {
                errorMessageEl.textContent = msg;
            }
            setElementHidden(errorContainer, false);
            setBuffering(false);
            evaluateSkipIntroAction();
        }

        function hideError() {
            setElementHidden(errorContainer, true);
            evaluateSkipIntroAction();
        }

        function isHlsActiveMode() {
            var mode = getPlaybackMode();
            if (mode === 'MP4' || mode === 'MP4_FALLBACK' || mode === 'MP4_FALLBACK_AFTER_HLS_ERROR') {
                return false;
            }
            return mode === 'HLS_JS'
                || mode === 'NATIVE_HLS_SAFARI'
                || mode === 'HLS_UNAVAILABLE'
                || mode === 'HLS_PENDING'
                || isHlsOnly;
        }

        function handleRetry() {
            var thisRetry = ++retrySeq;
            playAttemptSeq++;
            cancelPreparation('retry');
            hideError();

            var restorePos = lastKnownPosition > 0 ? lastKnownPosition : getCurrentTimeSafe();
            var retrySourceKey = getEffectiveProgressSourceKey();
            var retrySourceGen = sourceIdentityGeneration;
            if (restorePos > 0) {
                pendingRetryRestorePosition = restorePos;
                pendingRetryRestoreSourceKey = retrySourceKey;
                pendingRetryGeneration = retrySourceGen;
            }

            if (isHlsActiveMode()) {
                if (hlsBridge && typeof hlsBridge.retry === 'function') {
                    lastPlaybackIntent = 'play';
                    try {
                        var retryResult = hlsBridge.retry({
                            resumePosition: pendingRetryRestorePosition || 0,
                            sourceKey: retrySourceKey,
                            sourceGeneration: retrySourceGen,
                            shouldPlay: true
                        });
                        if (retryResult && typeof retryResult.catch === 'function') {
                            retryResult.catch(function () {
                                if (thisRetry === retrySeq && !isDestroyed) {
                                    syncPlayState(false);
                                    showError('Không thể phát lại video. Vui lòng kiểm tra kết nối mạng hoặc thử lại.');
                                }
                            });
                        }
                    } catch (bridgeErr) {
                        if (thisRetry === retrySeq && !isDestroyed) {
                            syncPlayState(false);
                            showError('Không thể phát lại video. Vui lòng kiểm tra kết nối mạng hoặc thử lại.');
                        }
                    }
                    return;
                }
                if (isHlsOnly && !videoSrc) {
                    syncPlayState(false);
                    showError('Không thể tải lại video lúc này. Vui lòng thử lại sau hoặc tải lại trang.');
                    return;
                }
            }

            if (typeof video.load === 'function') {
                try {
                    video.load();
                } catch (loadErr) {
                    if (thisRetry === retrySeq) {
                        showError('Không thể tải lại video. Vui lòng bấm Thử lại.');
                    }
                    return;
                }
            }

            if (pendingRetryRestorePosition !== null && pendingRetryRestorePosition > 0) {
                try {
                    video.currentTime = pendingRetryRestorePosition;
                } catch (seekErr) {
                    // Will be restored when loadedmetadata fires
                }
            }

            if (typeof video.play === 'function') {
                try {
                    lastPlaybackIntent = 'play';
                    var playPromise = video.play();
                    if (playPromise && typeof playPromise.catch === 'function') {
                        var chained = playPromise;
                        if (typeof chained.then === 'function') {
                            chained = chained.then(function () {
                                if (thisRetry === retrySeq) {
                                    hideError();
                                }
                            });
                        }
                        if (typeof chained.catch === 'function') {
                            chained.catch(function () {
                                if (thisRetry === retrySeq) {
                                    syncPlayState(false);
                                    showError('Không thể phát lại video. Vui lòng bấm Thử lại hoặc tương tác trực tiếp với trình phát.');
                                }
                            });
                        }
                    }
                } catch (playErr) {
                    if (thisRetry === retrySeq) {
                        syncPlayState(false);
                        showError('Không thể phát lại video. Vui lòng bấm Thử lại hoặc tương tác trực tiếp với trình phát.');
                    }
                }
            }
        }

        function onVideoError() {
            retrySeq++;
            var cur = getCurrentTimeSafe();
            if (cur > 0) {
                lastKnownPosition = cur;
            }
            if (hasPlayedOrSeeked && lastKnownPosition >= RESUME_MIN_SECONDS) {
                writeProgressRecord(lastKnownPosition);
            }
            if (hlsBridge && typeof hlsBridge.isRecovering === 'function' && hlsBridge.isRecovering()) {
                return;
            }
            showError();
        }

        function onSourceError() {
            retrySeq++;
            var cur = getCurrentTimeSafe();
            if (cur > 0) {
                lastKnownPosition = cur;
            }
            if (hasPlayedOrSeeked && lastKnownPosition >= RESUME_MIN_SECONDS) {
                writeProgressRecord(lastKnownPosition);
            }
            showError();
        }

        function hidePoster() {
            if (startupState === StartupState.PREPARING) {
                return;
            }
            hasRenderedVideoFrame = true;
            if (posterEl) {
                setElementHidden(posterEl, true);
            }
        }

        function onPosterImgError() {
            if (!posterImgEl) {
                return;
            }
            var currentSrc = posterImgEl.src || (typeof posterImgEl.getAttribute === 'function' ? posterImgEl.getAttribute('src') : '') || '';
            var normCurrent = normalizePath(currentSrc);

            // Guard against duplicate handling of the same failed URL (e.g. dual error triggers or repeated events)
            if (normCurrent && normCurrent === lastFailedPosterUrl) {
                return;
            }
            lastFailedPosterUrl = normCurrent;

            var fallbackSrc = typeof posterImgEl.getAttribute === 'function' ? posterImgEl.getAttribute('data-fallback-src') : null;
            var secondarySrc = typeof posterImgEl.getAttribute === 'function' ? posterImgEl.getAttribute('data-secondary-fallback-src') : null;
            var triedFallback = typeof posterImgEl.getAttribute === 'function' ? posterImgEl.getAttribute('data-tried-fallback') : null;
            var triedSecondary = typeof posterImgEl.getAttribute === 'function' ? posterImgEl.getAttribute('data-tried-secondary') : null;

            var normFallback = normalizePath(fallbackSrc);
            var normSecondary = normalizePath(secondarySrc);

            // If the primary image is already the canonical fallback URL, mark fallback as already evaluated
            if (normFallback && normFallback === normCurrent) {
                triedFallback = 'true';
                if (typeof posterImgEl.setAttribute === 'function') {
                    posterImgEl.setAttribute('data-tried-fallback', 'true');
                }
            }

            if (!triedFallback && normFallback && normFallback !== normCurrent) {
                if (typeof posterImgEl.setAttribute === 'function') {
                    posterImgEl.setAttribute('data-tried-fallback', 'true');
                }
                posterImgEl.src = fallbackSrc;
                if (video) {
                    video.poster = fallbackSrc;
                }
            } else if (!triedSecondary && normSecondary && normSecondary !== normCurrent) {
                if (typeof posterImgEl.setAttribute === 'function') {
                    posterImgEl.setAttribute('data-tried-secondary', 'true');
                }
                posterImgEl.src = secondarySrc;
                if (video) {
                    video.poster = secondarySrc;
                }
            } else {
                if (posterImgEl.style) {
                    posterImgEl.style.display = 'none';
                }
            }
        }

        function onPosterImgLoad() {
            if (posterImgEl && video && posterImgEl.src) {
                video.poster = posterImgEl.src;
            }
        }

        function onRecovery() {
            if (isDestroyed || !video) {
                return;
            }
            if (lastPlaybackIntent === 'pause' && video.paused === true) {
                return;
            }
            retrySeq++;
            cleanupPreparationListeners();
            startupState = StartupState.PLAYING;
            hasInitialPlaybackOccurred = true;
            hideError();
            hidePoster();
            setBuffering(false);
            hasPlayedOrSeeked = true;
            syncPlayState(true);
        }

        function onRetryClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            handleRetry();
        }

        // =====================================================================
        // Play / Pause, Startup Gate & Buffering State (MS-08G3-UX02-QA02-P1)
        // =====================================================================

        function getForwardBuffer(targetPos) {
            if (!video || !video.buffered) {
                return 0;
            }
            var pos;
            if (typeof targetPos === 'number') {
                if (!isFinite(targetPos) || isNaN(targetPos)) {
                    if (targetPos === Infinity || targetPos === -Infinity) {
                        return 0;
                    }
                    pos = (typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime >= 0)
                        ? video.currentTime
                        : 0;
                } else if (targetPos < 0) {
                    pos = 0;
                } else {
                    pos = targetPos;
                }
            } else if (typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime >= 0) {
                pos = video.currentTime;
            } else {
                pos = 0;
            }
            try {
                var ranges = video.buffered;
                var count = (ranges && typeof ranges.length === 'number') ? ranges.length : 0;
                for (var i = 0; i < count; i++) {
                    var start = ranges.start(i);
                    var end = ranges.end(i);
                    if (typeof start === 'number' && typeof end === 'number' && isFinite(start) && isFinite(end)) {
                        // Small tolerance (0.25s) for audio/video interleaving start offset
                        var effectiveStart = (pos === 0) ? Math.min(start, 0.25) : start;
                        if (pos >= (effectiveStart - 0.25) && pos < end) {
                            return Math.max(0, end - pos);
                        }
                    }
                }
            } catch (e) {
                return 0;
            }
            return 0;
        }

        function setBuffering(isBuffering, isPreparing) {
            if (!bufferingEl) {
                return;
            }
            if (isBuffering) {
                if (isPreparing) {
                    if (bufferingEl.classList) {
                        bufferingEl.classList.add('screen-player-buffering--preparing');
                    }
                    if (bufferingTextEl) {
                        bufferingTextEl.textContent = 'Đang chuẩn bị video…';
                    }
                } else {
                    if (bufferingEl.classList) {
                        bufferingEl.classList.remove('screen-player-buffering--preparing');
                    }
                    if (bufferingTextEl) {
                        bufferingTextEl.textContent = 'Đang tải video...';
                    }
                }
                setElementHidden(bufferingEl, false);
            } else {
                if (bufferingEl.classList) {
                    bufferingEl.classList.remove('screen-player-buffering--preparing');
                }
                if (bufferingTextEl) {
                    bufferingTextEl.textContent = 'Đang tải video...';
                }
                setElementHidden(bufferingEl, true);
            }
        }

        function syncPlayState(isPlaying) {
            // Do NOT hide poster here: wait for decodable frame (playing / loadeddata / timeupdate)
            if (playerWrap && playerWrap.classList) {
                if (isPlaying) {
                    playerWrap.classList.add('is-playing');
                    playerWrap.classList.remove('is-paused');
                } else {
                    playerWrap.classList.add('is-paused');
                    playerWrap.classList.remove('is-playing');
                }
            }
            if (playPauseBtn && typeof playPauseBtn.setAttribute === 'function') {
                playPauseBtn.setAttribute('aria-label', isPlaying ? 'Tạm dừng' : 'Phát');
            }
            setElementHidden(playIcon, isPlaying);
            setElementHidden(pauseIcon, !isPlaying);
            setElementHidden(bigPlayBtn, isPlaying || startupState === StartupState.PREPARING);
        }

        function cleanupPreparationListeners() {
            if (prepareTimeoutTimer) {
                clearTimeout(prepareTimeoutTimer);
                prepareTimeoutTimer = null;
            }
            if (prepareCheckTimer) {
                clearInterval(prepareCheckTimer);
                prepareCheckTimer = null;
            }
            if (video && typeof video.removeEventListener === 'function') {
                if (onPrepareProgressHandler) {
                    video.removeEventListener('progress', onPrepareProgressHandler);
                    onPrepareProgressHandler = null;
                }
                if (onPrepareCanPlayHandler) {
                    video.removeEventListener('canplay', onPrepareCanPlayHandler);
                    onPrepareCanPlayHandler = null;
                }
            }
        }

        function cancelPreparation(reason) {
            if (reason === 'user_pause') {
                lastPlaybackIntent = 'pause';
            }
            cleanupPreparationListeners();
            playAttemptSeq++;
            if (startupState === StartupState.PREPARING) {
                startupState = StartupState.IDLE;
                if (video && previousPreload && video.preload !== previousPreload) {
                    try { video.preload = previousPreload; } catch (e) {}
                }
                setBuffering(false);
                setElementHidden(bigPlayBtn, false);
                syncPlayState(false);
            }
        }

        function handlePlayFailure(err) {
            var isNotAllowed = err && (err.name === 'NotAllowedError');
            var isAbort = err && (err.name === 'AbortError');

            if (isNotAllowed) {
                startupState = StartupState.IDLE;
                setBuffering(false);
                setElementHidden(bigPlayBtn, false);
                setElementHidden(posterEl, false);
                syncPlayState(false);
            } else if (isAbort) {
                startupState = StartupState.IDLE;
                setBuffering(false);
                syncPlayState(false);
            } else {
                startupState = StartupState.FAILED_OR_CANCELLED;
                setBuffering(false);
                syncPlayState(false);
            }
        }

        function executePlay() {
            if (isDestroyed || !video || typeof video.play !== 'function') {
                return;
            }
            if (startupState === StartupState.PLAYING && video.paused === false) {
                return;
            }
            lastPlaybackIntent = 'play';
            var thisAttempt = ++playAttemptSeq;
            cleanupPreparationListeners();
            startupState = StartupState.STARTING;
            setBuffering(false);
            setElementHidden(bigPlayBtn, true);

            try {
                var p = video.play();
                if (p && typeof p.then === 'function') {
                    p.then(function () {
                        if (thisAttempt !== playAttemptSeq || isDestroyed) {
                            return;
                        }
                        if (video.paused === true) {
                            startupState = StartupState.IDLE;
                            syncPlayState(false);
                            return;
                        }
                        startupState = StartupState.PLAYING;
                        hasInitialPlaybackOccurred = true;
                        hasPlayedOrSeeked = true;
                        syncPlayState(true);
                    }, function (err) {
                        if (thisAttempt !== playAttemptSeq || isDestroyed) {
                            return;
                        }
                        handlePlayFailure(err);
                    });
                } else {
                    if (thisAttempt !== playAttemptSeq || isDestroyed) {
                        return;
                    }
                    if (video.paused === true) {
                        startupState = StartupState.IDLE;
                        syncPlayState(false);
                        return;
                    }
                    startupState = StartupState.PLAYING;
                    hasInitialPlaybackOccurred = true;
                    hasPlayedOrSeeked = true;
                    syncPlayState(true);
                }
            } catch (err) {
                if (thisAttempt === playAttemptSeq && !isDestroyed) {
                    handlePlayFailure(err);
                }
            }
        }

        function requestPlayback(targetPosition) {
            if (isDestroyed || !video || typeof video.play !== 'function') {
                return;
            }
            lastPlaybackIntent = 'play';

            var intendedPos;
            if (typeof targetPosition === 'number' && isFinite(targetPosition) && targetPosition >= 0) {
                intendedPos = targetPosition;
            } else if (typeof video.currentTime === 'number' && isFinite(video.currentTime) && video.currentTime >= 0) {
                intendedPos = video.currentTime;
            } else {
                intendedPos = 0;
            }

            // Normal subsequent resume/unpause after initial startup bypasses preparation gate
            if (hasInitialPlaybackOccurred) {
                executePlay();
                return;
            }

            // If already in PREPARING
            if (startupState === StartupState.PREPARING) {
                if (Math.abs(activePreparationTargetPos - intendedPos) > 0.5) {
                    activePreparationTargetPos = intendedPos;
                    if (typeof video.currentTime === 'number' && Math.abs(video.currentTime - intendedPos) > 0.5) {
                        try { video.currentTime = intendedPos; } catch (e) {}
                    }
                }
                return;
            }

            activePreparationTargetPos = intendedPos;
            var forwardBuffer = getForwardBuffer(intendedPos);

            // Case B: Forward buffer is already sufficient (>= initialBufferThreshold)
            if (forwardBuffer >= initialBufferThreshold) {
                executePlay();
                return;
            }

            // Case C: Insufficient forward buffer -> enter PREPARING state
            startupState = StartupState.PREPARING;

            // Signal browser to buffer forward
            if (video.preload !== 'auto') {
                previousPreload = video.preload || 'metadata';
                try { video.preload = 'auto'; } catch (e) {}
            }
            if (intendedPos > 0 && typeof video.currentTime === 'number' && Math.abs(video.currentTime - intendedPos) > 0.5) {
                try { video.currentTime = intendedPos; } catch (e) {}
            }

            setBuffering(true, true);
            setElementHidden(bigPlayBtn, true);

            function checkBufferReadiness() {
                if (startupState !== StartupState.PREPARING) {
                    return;
                }
                var currentBuffer = getForwardBuffer(activePreparationTargetPos);
                if (currentBuffer >= initialBufferThreshold) {
                    cleanupPreparationListeners();
                    executePlay();
                }
            }

            onPrepareProgressHandler = function () {
                checkBufferReadiness();
            };
            onPrepareCanPlayHandler = function () {
                checkBufferReadiness();
            };

            if (typeof video.addEventListener === 'function') {
                video.addEventListener('progress', onPrepareProgressHandler);
                video.addEventListener('canplay', onPrepareCanPlayHandler);
            }

            prepareCheckTimer = setInterval(checkBufferReadiness, 40);

            prepareTimeoutTimer = setTimeout(function () {
                if (startupState === StartupState.PREPARING) {
                    cleanupPreparationListeners();
                    executePlay();
                }
            }, startupTimeoutMs);
        }

        function playVideo(targetPosition) {
            requestPlayback(targetPosition);
        }

        function pauseVideo() {
            lastPlaybackIntent = 'pause';
            playAttemptSeq++;
            if (startupState === StartupState.PREPARING) {
                cancelPreparation('user_pause');
                return;
            }
            if (typeof video.pause === 'function') {
                try {
                    video.pause();
                } catch (e) {
                    // Ignore pause error
                }
            }
            startupState = StartupState.IDLE;
            syncPlayState(false);
        }

        function togglePlay() {
            if (startupState === StartupState.PREPARING) {
                pauseVideo();
                return;
            }
            var isCurrentlyPaused = (typeof video.paused === 'boolean') ? video.paused : true;
            if (playerWrap && playerWrap.classList && playerWrap.classList.contains('is-playing') && typeof video.paused !== 'boolean') {
                isCurrentlyPaused = false;
            }
            if (isCurrentlyPaused) {
                playVideo();
            } else {
                pauseVideo();
            }
        }

        // =====================================================================
        // Seeking (-10s / +10s & Timeline)
        // =====================================================================

        function showSeekFeedback(label) {
            if (!seekFeedbackEl) {
                return;
            }
            if (seekFeedbackTextEl) {
                seekFeedbackTextEl.textContent = label;
            }
            setElementHidden(seekFeedbackEl, false);
            if (seekFeedbackTimer) {
                clearTimeout(seekFeedbackTimer);
            }
            seekFeedbackTimer = setTimeout(function () {
                setElementHidden(seekFeedbackEl, true);
                seekFeedbackTimer = null;
            }, 650);
        }

        function seekTo(targetSeconds) {
            if (typeof targetSeconds !== 'number' || !isFinite(targetSeconds)) {
                return getCurrentTimeSafe();
            }
            var dur = getEffectiveDuration();
            var clamped = Math.max(0, targetSeconds);
            if (dur !== null && dur > 0) {
                clamped = Math.min(dur, clamped);
            }
            if (!isFinite(clamped)) {
                return getCurrentTimeSafe();
            }
            try {
                video.currentTime = clamped;
                pendingSeekPosition = null;
                pendingSeekSourceKey = '';
            } catch (e) {
                pendingSeekPosition = clamped;
                pendingSeekSourceKey = getEffectiveProgressSourceKey();
                pendingSeekGeneration = sourceIdentityGeneration;
            }
            hasPlayedOrSeeked = true;
            lastKnownPosition = clamped;
            if (startupState === StartupState.PREPARING) {
                activePreparationTargetPos = clamped;
            }
            updateTimeline();
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            return clamped;
        }

        function seekRelative(deltaSeconds) {
            if (typeof deltaSeconds !== 'number' || !isFinite(deltaSeconds)) {
                return getCurrentTimeSafe();
            }
            var cur = getCurrentTimeSafe();
            var dur = getEffectiveDuration();
            var target;
            if (deltaSeconds < 0) {
                target = Math.max(0, cur + deltaSeconds);
            } else {
                if (dur !== null && dur > 0) {
                    target = Math.min(dur, Math.max(0, cur + deltaSeconds));
                } else {
                    // Duration is unknown: avoid seeking past unknown end or producing NaN
                    target = cur;
                }
            }
            var nextPos = seekTo(target);
            saveProgressImmediate();
            return nextPos;
        }

        function updateTimeline() {
            var cur = getCurrentTimeSafe();
            var dur = getEffectiveDuration();

            if (currentTimeEl) {
                currentTimeEl.textContent = formatTime(cur);
            }
            if (durationEl) {
                if (dur !== null && dur > 0) {
                    durationEl.textContent = formatTime(dur);
                } else if (!durationEl.textContent || durationEl.textContent.trim() === '') {
                    durationEl.textContent = '--:--';
                }
            }

            var pct = (dur !== null && dur > 0)
                ? Math.min(100, Math.max(0, (cur / dur) * 100))
                : 0;

            if (playedBar && playedBar.style) {
                playedBar.style.width = pct + '%';
            }
            if (seekSlider) {
                var rounded = String(Math.round(pct * 10) / 10);
                seekSlider.value = rounded;
                if (typeof seekSlider.setAttribute === 'function') {
                    seekSlider.setAttribute('value', rounded);
                }
            }

            if (bufferedBar && bufferedBar.style) {
                var bufPct = 0;
                if (dur !== null && dur > 0 && video.buffered && typeof video.buffered.length === 'number' && video.buffered.length > 0 && typeof video.buffered.end === 'function') {
                    try {
                        var bufEnd = video.buffered.end(video.buffered.length - 1);
                        if (typeof bufEnd === 'number' && isFinite(bufEnd) && bufEnd >= 0) {
                            bufPct = Math.min(100, Math.max(0, (bufEnd / dur) * 100));
                        }
                    } catch (e) {
                        bufPct = 0;
                    }
                }
                bufferedBar.style.width = bufPct + '%';
            }
        }

        // =====================================================================
        // Volume & Mute
        // =====================================================================

        function syncVolumeUI() {
            var vol = (typeof video.volume === 'number' && isFinite(video.volume)) ? video.volume : 1;
            var isMuted = Boolean(video.muted) || vol === 0;
            if (muteBtn && typeof muteBtn.setAttribute === 'function') {
                muteBtn.setAttribute('aria-label', isMuted ? 'Bật tiếng' : 'Tắt tiếng');
            }
            setElementHidden(volumeIcon, isMuted);
            setElementHidden(mutedIcon, !isMuted);
            if (volumeSlider) {
                var sliderVal = isMuted ? '0' : String(vol);
                volumeSlider.value = sliderVal;
            }
        }

        function saveAudioPreference() {
            if (!storage || typeof storage.setItem !== 'function' || isRestoringAudio) {
                return;
            }
            try {
                var vol = (video && typeof video.volume === 'number' && isFinite(video.volume))
                    ? Math.min(1, Math.max(0, video.volume))
                    : 1;
                var isMuted = video ? Boolean(video.muted) : false;
                var payload = JSON.stringify({
                    volume: Math.round(vol * 100) / 100,
                    muted: isMuted
                });
                storage.setItem(AUDIO_STORAGE_KEY, payload);
            } catch (e) {
                // Ignore storage quota or security errors
            }
        }

        function initAudioPreferences() {
            if (!video) {
                return;
            }
            var restoredVolume = null;
            var restoredMuted = null;

            if (storage && typeof storage.getItem === 'function') {
                try {
                    var raw = storage.getItem(AUDIO_STORAGE_KEY);
                    if (raw) {
                        var data = JSON.parse(raw);
                        if (data && typeof data === 'object') {
                            if (typeof data.volume === 'number' && isFinite(data.volume)) {
                                restoredVolume = Math.min(1, Math.max(0, data.volume));
                            }
                            if (typeof data.muted === 'boolean') {
                                restoredMuted = data.muted;
                            }
                        }
                    }
                } catch (e) {
                    // Corrupt JSON or blocked storage - fallback safely
                }
            }

            isRestoringAudio = true;
            try {
                if (restoredVolume !== null) {
                    try {
                        video.volume = restoredVolume;
                    } catch (volErr) {}
                }
                if (restoredMuted !== null) {
                    try {
                        video.muted = restoredMuted;
                    } catch (muteErr) {}
                }
            } finally {
                isRestoringAudio = false;
            }

            syncVolumeUI();
        }

        function toggleMute() {
            if (!video) {
                return;
            }
            if (video.muted) {
                video.muted = false;
                if (typeof video.volume === 'number' && video.volume === 0) {
                    video.volume = 0.4;
                }
            } else {
                video.muted = true;
            }
            saveAudioPreference();
            syncVolumeUI();
        }

        function setVolume(val) {
            var num = Number(val);
            if (!isFinite(num)) {
                return;
            }
            var clamped = Math.min(1, Math.max(0, num));
            try {
                video.volume = clamped;
            } catch (e) {}
            if (clamped > 0 && video.muted) {
                video.muted = false;
            } else if (clamped === 0) {
                video.muted = true;
            }
            saveAudioPreference();
            syncVolumeUI();
        }

        // =====================================================================
        // Playback Speed (0.5x, 0.75x, 1x, 1.25x, 1.5x, 2x)
        // =====================================================================

        function syncSpeedUI(rate) {
            var activeRate = (typeof rate === 'number' && ALLOWED_SPEEDS.indexOf(rate) !== -1) ? rate : 1;
            if (speedLabel) {
                speedLabel.textContent = activeRate + 'x';
            }
            if (settingsSpeedBadge) {
                settingsSpeedBadge.textContent = activeRate + 'x';
            }
            for (var i = 0; i < speedOptions.length; i++) {
                var opt = speedOptions[i];
                var optSpeed = parseFloat(opt.getAttribute ? opt.getAttribute('data-speed') : '');
                var isMatch = (optSpeed === activeRate);
                if (opt.classList) {
                    if (isMatch) {
                        opt.classList.add('is-active');
                    } else {
                        opt.classList.remove('is-active');
                    }
                }
                if (typeof opt.setAttribute === 'function') {
                    opt.setAttribute('aria-checked', isMatch ? 'true' : 'false');
                }
            }
        }

        function setSpeedMenuOpen(open) {
            setElementHidden(speedMenu, !open);
            if (speedBtn && typeof speedBtn.setAttribute === 'function') {
                speedBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
            if (open) {
                setSettingsMenuOpen(false);
            }
        }

        function getSettingsRowForView(viewName) {
            if (viewName === 'quality') return settingsRowQuality;
            if (viewName === 'audio') return settingsRowAudio;
            if (viewName === 'subtitles') return settingsRowSubtitles;
            if (viewName === 'speed') return settingsRowSpeed;
            if (viewName === 'subtitle-style') return settingsRowSubtitleStyle;
            return null;
        }

        function isSettingsViewAvailable(viewName) {
            if (viewName === 'hub') return true;
            if (viewName === 'speed' || viewName === 'subtitle-style') return true;
            var row = getSettingsRowForView(viewName);
            return Boolean(row && !row.hidden);
        }

        function focusSettingsViewTarget(viewName) {
            if (!settingsMenu || settingsMenu.hidden) {
                return;
            }
            if (viewName === 'hub') {
                var returnRow = lastSettingsHubNav ? getSettingsRowForView(lastSettingsHubNav) : null;
                if (returnRow && !returnRow.hidden && typeof returnRow.focus === 'function') {
                    try { returnRow.focus(); } catch (e) {}
                    return;
                }
                if (settingsHub && typeof settingsHub.querySelectorAll === 'function') {
                    var rows = settingsHub.querySelectorAll('.screen-player-settings-hub-row');
                    for (var i = 0; i < rows.length; i++) {
                        if (!rows[i].hidden && typeof rows[i].focus === 'function') {
                            try { rows[i].focus(); } catch (e) {}
                            return;
                        }
                    }
                }
                return;
            }
            if (typeof settingsMenu.querySelector === 'function') {
                var panel = settingsMenu.querySelector('[data-settings-panel="' + viewName + '"]');
                if (panel && typeof panel.querySelector === 'function') {
                    var backBtn = panel.querySelector('.screen-player-settings-back-btn');
                    if (backBtn && typeof backBtn.focus === 'function') {
                        try { backBtn.focus(); } catch (e) {}
                    }
                }
            }
        }

        function setSettingsView(viewName, manageFocus) {
            if (!hasHierarchicalSettings) {
                return 'hub';
            }
            var targetView = (typeof viewName === 'string' && viewName) ? viewName : 'hub';
            if (targetView !== 'hub' && !isSettingsViewAvailable(targetView)) {
                targetView = 'hub';
            }
            if (targetView !== 'hub') {
                lastSettingsHubNav = targetView;
            }
            activeSettingsView = targetView;
            if (settingsMenu && typeof settingsMenu.setAttribute === 'function') {
                settingsMenu.setAttribute('data-active-view', targetView);
            }
            if (settingsHub && typeof settingsHub.setAttribute === 'function') {
                settingsHub.setAttribute('aria-hidden', targetView === 'hub' ? 'false' : 'true');
            }
            if (settingsMenu && typeof settingsMenu.querySelectorAll === 'function') {
                var panels = settingsMenu.querySelectorAll('[data-settings-panel]');
                for (var pIdx = 0; pIdx < panels.length; pIdx++) {
                    var panel = panels[pIdx];
                    var panelName = typeof panel.getAttribute === 'function' ? panel.getAttribute('data-settings-panel') : '';
                    if (typeof panel.setAttribute === 'function') {
                        panel.setAttribute('aria-hidden', panelName === targetView ? 'false' : 'true');
                    }
                }
            }
            if (manageFocus) {
                focusSettingsViewTarget(targetView);
            }
            return targetView;
        }

        function syncSettingsCapabilities(update) {
            if (!update || typeof update !== 'object') {
                return;
            }
            if (update.quality) {
                setElementHidden(settingsRowQuality, !update.quality.available);
                if (settingsValueQuality && typeof update.quality.label === 'string' && update.quality.label) {
                    settingsValueQuality.textContent = update.quality.label;
                }
                if (hasHierarchicalSettings && activeSettingsView === 'quality' && !update.quality.available) {
                    setSettingsView('hub', false);
                }
            }
            if (update.audio) {
                setElementHidden(settingsRowAudio, !update.audio.available);
                if (settingsValueAudio && typeof update.audio.label === 'string' && update.audio.label) {
                    settingsValueAudio.textContent = update.audio.label;
                }
                if (hasHierarchicalSettings && activeSettingsView === 'audio' && !update.audio.available) {
                    setSettingsView('hub', false);
                }
            }
            if (update.subtitles) {
                setElementHidden(settingsRowSubtitles, !update.subtitles.available);
                if (settingsValueSubtitles && typeof update.subtitles.label === 'string' && update.subtitles.label) {
                    settingsValueSubtitles.textContent = update.subtitles.label;
                }
                if (hasHierarchicalSettings && activeSettingsView === 'subtitles' && !update.subtitles.available) {
                    setSettingsView('hub', false);
                }
            }
        }

        function setSettingsMenuOpen(open, restoreFocus) {
            if (hasHierarchicalSettings) {
                lastSettingsHubNav = null;
                setSettingsView('hub', false);
            }
            setElementHidden(settingsMenu, !open);
            if (settingsBtn && typeof settingsBtn.setAttribute === 'function') {
                settingsBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
            }
            if (playerWrap && playerWrap.classList) {
                if (open) {
                    playerWrap.classList.add('is-settings-open');
                } else {
                    playerWrap.classList.remove('is-settings-open');
                }
            }
            if (open) {
                setSpeedMenuOpen(false);
                wakeControls();
            } else if (restoreFocus && settingsBtn && typeof settingsBtn.focus === 'function') {
                try {
                    settingsBtn.focus();
                } catch (e) {}
            }
        }

        function setPlaybackSpeed(rate) {
            var num = Number(rate);
            var validRate = ALLOWED_SPEEDS.indexOf(num) !== -1 ? num : 1;
            video.playbackRate = validRate;
            syncSpeedUI(validRate);
            setSpeedMenuOpen(false);
            if (!hasHierarchicalSettings) {
                setSettingsMenuOpen(false);
            }
            if (storage && typeof storage.setItem === 'function') {
                try {
                    storage.setItem(SPEED_STORAGE_KEY, String(validRate));
                } catch (e) {
                    // Ignore quota/security errors
                }
            }
            return validRate;
        }

        function initSavedSpeed() {
            var initialSpeed = 1;
            if (storage && typeof storage.getItem === 'function') {
                try {
                    var raw = storage.getItem(SPEED_STORAGE_KEY);
                    if (raw !== null) {
                        var parsed = parseFloat(raw);
                        if (ALLOWED_SPEEDS.indexOf(parsed) !== -1) {
                            initialSpeed = parsed;
                        }
                    }
                } catch (e) {
                    initialSpeed = 1;
                }
            }
            video.playbackRate = initialSpeed;
            syncSpeedUI(initialSpeed);
        }

        // =====================================================================
        // Viewer Subtitle Appearance Preferences (MS08-SUBTITLE-BOTTOM-ANCHOR-AND-VIEWER-PREFERENCES01)
        // =====================================================================

        var SubtitlePrefsApi = opts.subtitlePreferences
            || (typeof self !== 'undefined' && self.ScreenSubtitlePreferences)
            || (typeof window !== 'undefined' && window.ScreenSubtitlePreferences)
            || (typeof globalThis !== 'undefined' && globalThis.ScreenSubtitlePreferences)
            || null;
        var relativeSizeSupported = (opts.relativeSizeSupported !== undefined)
            ? Boolean(opts.relativeSizeSupported)
            : (SubtitlePrefsApi && typeof SubtitlePrefsApi.supportsRelativeSizeScaling === 'function'
                ? SubtitlePrefsApi.supportsRelativeSizeScaling(typeof window !== 'undefined' ? window : null)
                : false);
        var currentSubtitlePrefs = SubtitlePrefsApi && typeof SubtitlePrefsApi.createDefaultPreferences === 'function'
            ? SubtitlePrefsApi.createDefaultPreferences()
            : { size: 'medium', font: 'default', appearance: 'default' };
        var lockedTrackObserver = null;
        var PublicSubtitlesApi = opts.publicSubtitles
            || (typeof self !== 'undefined' && self.ScreenPublicSubtitles)
            || (typeof window !== 'undefined' && window.ScreenPublicSubtitles)
            || (typeof globalThis !== 'undefined' && globalThis.ScreenPublicSubtitles)
            || null;
        var publicSubtitleController = null;
        var subtitleStateListeners = [];
        var fallbackNativePipBound = false;

        function isEffectiveRelativeSizeSupported() {
            return Boolean(
                relativeSizeSupported
                || (publicSubtitleController && publicSubtitleController.getMode() === 'independent')
            );
        }

        function syncSubtitleStyleUI(prefs) {
            var clean = (SubtitlePrefsApi && typeof SubtitlePrefsApi.sanitizePreferences === 'function')
                ? SubtitlePrefsApi.sanitizePreferences(prefs)
                : (prefs || { size: 'medium', font: 'default', appearance: 'default' });
            var effectiveRelSize = isEffectiveRelativeSizeSupported();
            var i;
            for (i = 0; i < subtitleSizeOptions.length; i++) {
                var sizeBtn = subtitleSizeOptions[i];
                var sizeMatch = effectiveRelSize
                    && ((sizeBtn.getAttribute && sizeBtn.getAttribute('data-sub-size')) === clean.size);
                sizeBtn.disabled = !effectiveRelSize;
                if (sizeBtn.classList) sizeBtn.classList.toggle('is-active', sizeMatch);
                if (typeof sizeBtn.setAttribute === 'function') {
                    sizeBtn.setAttribute('aria-checked', sizeMatch ? 'true' : 'false');
                    if (effectiveRelSize) {
                        if (typeof sizeBtn.removeAttribute === 'function') {
                            sizeBtn.removeAttribute('aria-disabled');
                            sizeBtn.removeAttribute('aria-describedby');
                        }
                    } else {
                        sizeBtn.setAttribute('aria-disabled', 'true');
                        if (subtitleSizeUnsupportedNote && subtitleSizeUnsupportedNote.id) {
                            sizeBtn.setAttribute('aria-describedby', subtitleSizeUnsupportedNote.id);
                        }
                    }
                }
            }
            if (subtitleSizeUnsupportedNote) {
                if (!effectiveRelSize && !subtitleSizeUnsupportedNote.textContent) {
                    subtitleSizeUnsupportedNote.textContent = (SubtitlePrefsApi && SubtitlePrefsApi.SIZE_UNSUPPORTED_MESSAGE)
                        || 'Trình duyệt hiện tại chưa hỗ trợ thay đổi cỡ chữ phụ đề.';
                }
                setElementHidden(subtitleSizeUnsupportedNote, effectiveRelSize);
            }
            for (i = 0; i < subtitleFontOptions.length; i++) {
                var fontBtn = subtitleFontOptions[i];
                var fontMatch = (fontBtn.getAttribute && fontBtn.getAttribute('data-sub-font')) === clean.font;
                if (fontBtn.classList) fontBtn.classList.toggle('is-active', fontMatch);
                if (typeof fontBtn.setAttribute === 'function') fontBtn.setAttribute('aria-checked', fontMatch ? 'true' : 'false');
            }
            for (i = 0; i < subtitleAppearanceOptions.length; i++) {
                var appBtn = subtitleAppearanceOptions[i];
                var appMatch = (appBtn.getAttribute && appBtn.getAttribute('data-sub-appearance')) === clean.appearance;
                if (appBtn.classList) appBtn.classList.toggle('is-active', appMatch);
                if (typeof appBtn.setAttribute === 'function') appBtn.setAttribute('aria-checked', appMatch ? 'true' : 'false');
            }
            var atDefault;
            if (effectiveRelSize) {
                atDefault = (SubtitlePrefsApi && typeof SubtitlePrefsApi.isDefaultPreferences === 'function')
                    ? SubtitlePrefsApi.isDefaultPreferences(clean)
                    : (clean.size === 'medium' && clean.font === 'default' && clean.appearance === 'default');
            } else {
                atDefault = (clean.font === 'default' && clean.appearance === 'default');
            }
            if (subtitleStyleResetBtn) {
                subtitleStyleResetBtn.disabled = atDefault;
            }
            if (settingsValueSubtitleStyle) {
                settingsValueSubtitleStyle.textContent = atDefault ? 'Mặc định' : 'Tùy chỉnh';
            }
        }

        function applySubtitlePreferencesToActiveDocuments(prefs) {
            if (publicSubtitleController && typeof publicSubtitleController.setViewerPreferences === 'function') {
                publicSubtitleController.setViewerPreferences(prefs);
            }
            if (!SubtitlePrefsApi || typeof SubtitlePrefsApi.applyPreferencesToDocument !== 'function') {
                return '';
            }
            var applyOpts = { relativeSizeSupported: relativeSizeSupported };
            var mainDoc = getOwnerDoc();
            var cssText = SubtitlePrefsApi.applyPreferencesToDocument(mainDoc, prefs, applyOpts);
            if (documentPipController && typeof documentPipController.getPipWindow === 'function') {
                var pipWin = documentPipController.getPipWindow();
                if (pipWin && pipWin.document && pipWin.document !== mainDoc) {
                    SubtitlePrefsApi.applyPreferencesToDocument(pipWin.document, prefs, applyOpts);
                }
            }
            return cssText;
        }

        function setSubtitlePreferences(partialOrNext, persist) {
            var patch = partialOrNext ? Object.assign({}, partialOrNext) : {};
            if (!isEffectiveRelativeSizeSupported() && Object.prototype.hasOwnProperty.call(patch, 'size')) {
                delete patch.size;
            }
            var next = Object.assign({}, currentSubtitlePrefs, patch);
            var clean = (SubtitlePrefsApi && typeof SubtitlePrefsApi.sanitizePreferences === 'function')
                ? SubtitlePrefsApi.sanitizePreferences(next)
                : next;
            currentSubtitlePrefs = clean;
            syncSubtitleStyleUI(clean);
            applySubtitlePreferencesToActiveDocuments(clean);
            if (persist !== false && SubtitlePrefsApi && typeof SubtitlePrefsApi.savePreferences === 'function') {
                SubtitlePrefsApi.savePreferences(storage, clean);
            }
            return Object.assign({}, currentSubtitlePrefs);
        }

        function resetSubtitlePreferences() {
            if (!isEffectiveRelativeSizeSupported() && currentSubtitlePrefs && currentSubtitlePrefs.size && currentSubtitlePrefs.size !== 'medium') {
                // Preserve valid stored size preference while resetting supported font & appearance overrides
                var preservedSizeNext = {
                    size: currentSubtitlePrefs.size,
                    font: 'default',
                    appearance: 'default'
                };
                currentSubtitlePrefs = preservedSizeNext;
                syncSubtitleStyleUI(preservedSizeNext);
                applySubtitlePreferencesToActiveDocuments(preservedSizeNext);
                if (SubtitlePrefsApi && typeof SubtitlePrefsApi.savePreferences === 'function') {
                    SubtitlePrefsApi.savePreferences(storage, preservedSizeNext);
                }
                return Object.assign({}, currentSubtitlePrefs);
            }
            var defaults = (SubtitlePrefsApi && typeof SubtitlePrefsApi.clearPreferences === 'function')
                ? SubtitlePrefsApi.clearPreferences(storage)
                : { size: 'medium', font: 'default', appearance: 'default' };
            currentSubtitlePrefs = defaults;
            syncSubtitleStyleUI(defaults);
            applySubtitlePreferencesToActiveDocuments(defaults);
            return Object.assign({}, currentSubtitlePrefs);
        }

        function syncSubtitleLockState() {
            if (publicSubtitleController && publicSubtitleController.getMode() === 'independent') {
                if (video.classList) {
                    video.classList.remove('kl-has-locked-cues');
                }
                return false;
            }
            if (lockedTrackObserver && typeof lockedTrackObserver.sync === 'function') {
                return lockedTrackObserver.sync();
            }
            if (SubtitlePrefsApi && typeof SubtitlePrefsApi.syncVideoLockedTrackClass === 'function') {
                return SubtitlePrefsApi.syncVideoLockedTrackClass(video);
            }
            return false;
        }

        function notifySubtitleStateListeners(stateSnap) {
            for (var i = 0; i < subtitleStateListeners.length; i++) {
                try { subtitleStateListeners[i](stateSnap); } catch (_) {}
            }
        }

        function initPublicSubtitles() {
            if (!subtitleLayerStageEl || !PublicSubtitlesApi || typeof PublicSubtitlesApi.createPublicSubtitleController !== 'function') {
                return;
            }
            publicSubtitleController = PublicSubtitlesApi.createPublicSubtitleController({
                videoEl: video,
                stageEl: subtitleLayerStageEl,
                doc: getOwnerDoc(),
                FormatterCore: opts.formatterCore,
                LayerRenderer: opts.layerRenderer,
                SubtitlePreferences: SubtitlePrefsApi,
                fetchFn: opts.subtitleFetchFn || opts.fetchFn,
                AbortControllerCtor: opts.AbortControllerCtor,
                maxCacheEntries: opts.subtitleCacheMaxEntries,
                maxActiveLayers: opts.subtitleMaxActiveLayers,
                initialPreferences: currentSubtitlePrefs,
                getGeometry: function () {
                    return videoSubtitleStage && typeof videoSubtitleStage.getGeometry === 'function'
                        ? videoSubtitleStage.getGeometry()
                        : null;
                },
                onNativeFallbackSync: function (nativeActive) {
                    if (nativeActive) {
                        syncSubtitleLockState();
                    } else if (video.classList) {
                        video.classList.remove('kl-has-locked-cues');
                    }
                },
                onStateChange: function (snap) {
                    syncSubtitleStyleUI(currentSubtitlePrefs);
                    notifySubtitleStateListeners(snap);
                }
            });
            publicSubtitleController.refreshTracks();
        }

        function selectSubtitleTrack(index) {
            if (publicSubtitleController && typeof publicSubtitleController.selectTrack === 'function') {
                return publicSubtitleController.selectTrack(index);
            }
            var ttList = video.textTracks;
            if (ttList && typeof ttList.length === 'number') {
                var subIdx = 0;
                for (var i = 0; i < ttList.length; i++) {
                    var tt = ttList[i];
                    if (tt && (!tt.kind || tt.kind === 'subtitles' || tt.kind === 'captions')) {
                        tt.mode = (subIdx === index) ? 'showing' : 'disabled';
                        subIdx++;
                    }
                }
            }
            return Promise.resolve(null);
        }

        function refreshSubtitleTracks(refreshOpts) {
            if (publicSubtitleController && typeof publicSubtitleController.refreshTracks === 'function') {
                return publicSubtitleController.refreshTracks(refreshOpts);
            }
            return Promise.resolve(null);
        }

        function getSubtitleState() {
            return publicSubtitleController && typeof publicSubtitleController.getState === 'function'
                ? publicSubtitleController.getState()
                : null;
        }

        function onSubtitleStateChange(listener) {
            if (typeof listener !== 'function') return function () {};
            subtitleStateListeners.push(listener);
            return function () {
                var idx = subtitleStateListeners.indexOf(listener);
                if (idx >= 0) subtitleStateListeners.splice(idx, 1);
            };
        }

        function initSubtitlePreferences() {
            var loaded = (SubtitlePrefsApi && typeof SubtitlePrefsApi.loadPreferences === 'function')
                ? SubtitlePrefsApi.loadPreferences(storage)
                : { size: 'medium', font: 'default', appearance: 'default' };
            currentSubtitlePrefs = loaded;
            if (SubtitlePrefsApi && typeof SubtitlePrefsApi.attachLockedTrackObserver === 'function') {
                lockedTrackObserver = SubtitlePrefsApi.attachLockedTrackObserver(video);
            }
            syncSubtitleStyleUI(loaded);
            applySubtitlePreferencesToActiveDocuments(loaded);
        }

        function onSubtitleSizeOptionClick(e) {
            if (e && typeof e.preventDefault === 'function') e.preventDefault();
            if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
            if (!isEffectiveRelativeSizeSupported()) return;
            var btn = (e && (e.currentTarget || e.target)) || null;
            var val = btn && typeof btn.getAttribute === 'function' ? btn.getAttribute('data-sub-size') : null;
            if (val) setSubtitlePreferences({ size: val }, true);
        }

        function onSubtitleFontOptionClick(e) {
            if (e && typeof e.preventDefault === 'function') e.preventDefault();
            if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
            var btn = (e && (e.currentTarget || e.target)) || null;
            var val = btn && typeof btn.getAttribute === 'function' ? btn.getAttribute('data-sub-font') : null;
            if (val) setSubtitlePreferences({ font: val }, true);
        }

        function onSubtitleAppearanceOptionClick(e) {
            if (e && typeof e.preventDefault === 'function') e.preventDefault();
            if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
            var btn = (e && (e.currentTarget || e.target)) || null;
            var val = btn && typeof btn.getAttribute === 'function' ? btn.getAttribute('data-sub-appearance') : null;
            if (val) setSubtitlePreferences({ appearance: val }, true);
        }

        function onSubtitleStyleResetClick(e) {
            if (e && typeof e.preventDefault === 'function') e.preventDefault();
            if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
            resetSubtitlePreferences();
        }

        // =====================================================================
        // Fullscreen & Picture-in-Picture
        // =====================================================================

        function getOwnerDoc() {
            if (context && (context.fullscreenElement !== undefined || context.exitFullscreen || context.webkitExitFullscreen)) {
                return context;
            }
            if (typeof document !== 'undefined') {
                return document;
            }
            return context;
        }

        function isFullscreenActive() {
            var doc = getOwnerDoc();
            return Boolean(
                (doc && (doc.fullscreenElement || doc.webkitFullscreenElement))
                || video.webkitDisplayingFullscreen
            );
        }

        // Video-relative subtitle stage & Document/Native PiP support (MS08-VIDEO-RELATIVE-SUBTITLE-RENDERING01)
        var StageApi = opts.videoSubtitleStage
            || (typeof self !== 'undefined' && self.ScreenVideoSubtitleStage)
            || (typeof window !== 'undefined' && window.ScreenVideoSubtitleStage)
            || null;
        var videoSubtitleStage = (StageApi && playerWrap && typeof StageApi.attachVideoSubtitleStage === 'function')
            ? StageApi.attachVideoSubtitleStage({
                containerEl: playerWrap,
                videoEl: video,
                win: typeof window !== 'undefined' ? window : null,
                doc: getOwnerDoc(),
                onGeometryChange: function (geom) {
                    if (publicSubtitleController && typeof publicSubtitleController.setGeometry === 'function') {
                        publicSubtitleController.setGeometry(geom);
                    }
                }
            })
            : null;
        var documentPipController = null;

        function syncFullscreenUI() {
            var active = isFullscreenActive();
            setSpeedMenuOpen(false);
            setSettingsMenuOpen(false);
            if (playerWrap && playerWrap.classList) {
                if (active) {
                    playerWrap.classList.add('is-fullscreen');
                } else {
                    playerWrap.classList.remove('is-fullscreen');
                }
            }
            if (fullscreenBtn && typeof fullscreenBtn.setAttribute === 'function') {
                fullscreenBtn.setAttribute('aria-label', active ? 'Thoát toàn màn hình' : 'Toàn màn hình');
            }
            setElementHidden(expandIcon, active);
            setElementHidden(compressIcon, !active);
            if (publicSubtitleController && typeof publicSubtitleController.setSurfaceOverride === 'function') {
                var fsDoc = getOwnerDoc();
                var isNativeVideoFs = Boolean(
                    video.webkitDisplayingFullscreen
                    || (fsDoc && (fsDoc.fullscreenElement === video || fsDoc.webkitFullscreenElement === video))
                );
                if (isNativeVideoFs) {
                    publicSubtitleController.setSurfaceOverride('native-fullscreen');
                } else if (publicSubtitleController.getState().surfaceOverride === 'native-fullscreen') {
                    publicSubtitleController.setSurfaceOverride(null);
                }
            }
            if (videoSubtitleStage && typeof videoSubtitleStage.scheduleUpdate === 'function') {
                videoSubtitleStage.scheduleUpdate();
            }
        }

        function toggleFullscreen() {
            var doc = getOwnerDoc();
            var target = playerWrap || video;
            try {
                if (isFullscreenActive()) {
                    if (doc && typeof doc.exitFullscreen === 'function') {
                        var exitP = doc.exitFullscreen();
                        if (exitP && typeof exitP.catch === 'function') {
                            exitP.catch(function () {});
                        }
                    } else if (doc && typeof doc.webkitExitFullscreen === 'function') {
                        doc.webkitExitFullscreen();
                    } else if (typeof video.webkitExitFullscreen === 'function') {
                        video.webkitExitFullscreen();
                    }
                } else {
                    if (target && typeof target.requestFullscreen === 'function') {
                        var reqP = target.requestFullscreen();
                        if (reqP && typeof reqP.catch === 'function') {
                            reqP.catch(function () {});
                        }
                    } else if (target && typeof target.webkitRequestFullscreen === 'function') {
                        target.webkitRequestFullscreen();
                    } else if (typeof video.webkitEnterFullscreen === 'function') {
                        video.webkitEnterFullscreen();
                    } else if (typeof video.requestFullscreen === 'function') {
                        var vidP = video.requestFullscreen();
                        if (vidP && typeof vidP.catch === 'function') {
                            vidP.catch(function () {});
                        }
                    }
                }
            } catch (e) {
                // Fail safely if fullscreen is blocked by browser permissions
            }
            syncFullscreenUI();
        }

        function onFallbackNativeEnterPip() {
            if (publicSubtitleController && typeof publicSubtitleController.setSurfaceOverride === 'function') {
                publicSubtitleController.setSurfaceOverride('native-pip');
            }
        }

        function onFallbackNativeLeavePip() {
            if (publicSubtitleController && typeof publicSubtitleController.setSurfaceOverride === 'function'
                && publicSubtitleController.getState().surfaceOverride === 'native-pip') {
                publicSubtitleController.setSurfaceOverride(null);
            }
        }

        function initPipSupport() {
            if (!pipBtn) {
                return;
            }
            var doc = getOwnerDoc();
            var win = typeof window !== 'undefined' ? window : null;
            if (StageApi && typeof StageApi.createDocumentPipController === 'function' && playerWrap) {
                documentPipController = StageApi.createDocumentPipController({
                    stageHostEl: playerWrap,
                    videoEl: video,
                    stageController: videoSubtitleStage,
                    win: win,
                    doc: doc,
                    onStateChange: function (st) {
                        if (st && st.active && st.mode === 'DOCUMENT_PIP') {
                            applySubtitlePreferencesToActiveDocuments(currentSubtitlePrefs);
                        }
                        if (publicSubtitleController && typeof publicSubtitleController.setSurfaceOverride === 'function') {
                            if (st && st.active && st.mode === 'NATIVE_PIP') {
                                publicSubtitleController.setSurfaceOverride('native-pip');
                            } else if ((!st || !st.active || st.mode === 'DOCUMENT_PIP')
                                && publicSubtitleController.getState().surfaceOverride === 'native-pip') {
                                publicSubtitleController.setSurfaceOverride(null);
                            }
                        }
                        if (pipBtn && typeof pipBtn.setAttribute === 'function') {
                            pipBtn.setAttribute('aria-pressed', (st && st.active) ? 'true' : 'false');
                        }
                    }
                });
                setElementHidden(pipBtn, !documentPipController.isSupported());
                return;
            }
            if (typeof video.addEventListener === 'function' && !fallbackNativePipBound) {
                video.addEventListener('enterpictureinpicture', onFallbackNativeEnterPip);
                video.addEventListener('leavepictureinpicture', onFallbackNativeLeavePip);
                fallbackNativePipBound = true;
            }
            var supported = Boolean(
                doc
                && doc.pictureInPictureEnabled
                && typeof video.requestPictureInPicture === 'function'
                && !video.disablePictureInPicture
            );
            setElementHidden(pipBtn, !supported);
        }

        function togglePip() {
            if (documentPipController) {
                documentPipController.toggle();
                return;
            }
            var doc = getOwnerDoc();
            if (!doc || typeof video.requestPictureInPicture !== 'function') {
                return;
            }
            try {
                if (doc.pictureInPictureElement) {
                    if (typeof doc.exitPictureInPicture === 'function') {
                        var exitP = doc.exitPictureInPicture();
                        if (exitP && typeof exitP.catch === 'function') {
                            exitP.catch(function () {});
                        }
                    }
                } else {
                    var reqP = video.requestPictureInPicture();
                    if (reqP && typeof reqP.catch === 'function') {
                        reqP.catch(function () {});
                    }
                }
            } catch (e) {
                // Ignore PiP rejection
            }
        }

        // =====================================================================
        // Resume Watching (localStorage Persistence & Dialog)
        // =====================================================================

        function readProgressRecord() {
            var key = getStorageKey();
            var currentSourceKey = getEffectiveProgressSourceKey();
            if (!key || !currentSourceKey || !storage || typeof storage.getItem !== 'function') {
                return null;
            }
            try {
                var raw = storage.getItem(key);
                if (!raw) {
                    return null;
                }
                var parsed = JSON.parse(raw);
                if (!parsed || typeof parsed !== 'object') {
                    return null;
                }
                if (parsed.entryId !== entryId) {
                    return null;
                }
                var storedSourceKey = normalizeProgressSourceKey(parsed.sourceKey);
                var storedVideoSrc = normalizeVideoSrc(parsed.videoSrc);
                var isCompatible = false;
                if (storedSourceKey) {
                    isCompatible = areSourceKeysCompatible(storedSourceKey, currentSourceKey);
                } else if (storedVideoSrc) {
                    // Legacy MP4 record without sourceKey remains compatible when MP4 URL or underlying asset matches
                    isCompatible = (Boolean(videoSrc) && storedVideoSrc === videoSrc)
                        || areSourceKeysCompatible(storedVideoSrc, currentSourceKey);
                }
                if (!isCompatible) {
                    // Video source changed (e.g. replaced Media asset or version) -> clear stale record
                    clearSavedProgress();
                    return null;
                }
                var pos = Number(parsed.positionSeconds);
                if (!isFinite(pos) || pos < 0) {
                    return null;
                }
                return {
                    entryId: String(parsed.entryId),
                    sourceKey: currentSourceKey,
                    videoSrc: videoSrc,
                    positionSeconds: Math.floor(pos),
                    durationSeconds: isFinite(Number(parsed.durationSeconds)) && Number(parsed.durationSeconds) > 0
                        ? Math.floor(Number(parsed.durationSeconds))
                        : null,
                    updatedAt: Number(parsed.updatedAt) || 0
                };
            } catch (e) {
                return null;
            }
        }

        function writeProgressRecord(positionSeconds) {
            var key = getStorageKey();
            var currentSourceKey = getEffectiveProgressSourceKey();
            if (!key || !currentSourceKey || !storage || typeof storage.setItem !== 'function') {
                return false;
            }
            if (typeof positionSeconds !== 'number' || !isFinite(positionSeconds) || positionSeconds <= 0) {
                return false;
            }
            var dur = getEffectiveDuration();
            if (dur !== null && dur > RESUME_MIN_SECONDS + RESUME_END_MARGIN_SECONDS && positionSeconds >= dur - RESUME_END_MARGIN_SECONDS) {
                clearSavedProgress();
                return false;
            }
            var payload = {
                entryId: entryId,
                sourceKey: currentSourceKey,
                videoSrc: videoSrc || '',
                positionSeconds: Math.floor(positionSeconds),
                durationSeconds: dur !== null ? Math.floor(dur) : null,
                updatedAt: nowFn()
            };
            try {
                storage.setItem(key, JSON.stringify(payload));
                lastSavedAt = payload.updatedAt;
                return true;
            } catch (e) {
                return false;
            }
        }

        function clearSavedProgress() {
            var key = getStorageKey();
            if (!key || !storage || typeof storage.removeItem !== 'function') {
                return;
            }
            try {
                storage.removeItem(key);
            } catch (e) {
                // Ignore storage error
            }
        }

        function saveProgressThrottled() {
            if (!hasPlayedOrSeeked || resumePromptPending) {
                return false;
            }
            var cur = getCurrentTimeSafe();
            if (cur <= 0) {
                return false;
            }
            lastKnownPosition = cur;
            var now = nowFn();
            if (now - lastSavedAt < SAVE_THROTTLE_MS) {
                return false;
            }
            return writeProgressRecord(cur);
        }

        function saveProgressImmediate() {
            if (!hasPlayedOrSeeked || resumePromptPending) {
                return false;
            }
            var cur = getCurrentTimeSafe();
            if (cur <= 0) {
                return false;
            }
            lastKnownPosition = cur;
            return writeProgressRecord(cur);
        }

        function isEligibleForResume(record) {
            if (!record || typeof record.positionSeconds !== 'number' || !isFinite(record.positionSeconds)) {
                return false;
            }
            if (record.positionSeconds < RESUME_MIN_SECONDS) {
                return false;
            }
            var dur = getEffectiveDuration() || record.durationSeconds;
            if (typeof dur === 'number' && isFinite(dur) && dur > 0) {
                if (record.positionSeconds >= dur - RESUME_END_MARGIN_SECONDS) {
                    return false;
                }
            }
            return true;
        }

        function showResumeModal(record) {
            if (!resumeModal || !record) {
                return;
            }
            resumeCandidate = record;
            resumePromptPending = true;
            if (resumeTitleEl && entryLabel) {
                resumeTitleEl.textContent = 'Tiếp tục xem ' + entryLabel + '?';
            }
            if (resumeMessageEl) {
                resumeMessageEl.textContent = 'Lần trước bạn đã xem đến ' + formatTime(record.positionSeconds) + '.';
            }
            setElementHidden(resumeModal, false);
            evaluateSkipIntroAction();

            var activeEl = null;
            if (context && typeof context.activeElement !== 'undefined') {
                activeEl = context.activeElement;
            } else if (typeof document !== 'undefined') {
                activeEl = document.activeElement;
            }
            if (activeEl && activeEl !== resumeConfirmBtn && activeEl !== resumeResetBtn) {
                resumePreviousActiveElement = activeEl;
            }

            if (resumeConfirmBtn && typeof resumeConfirmBtn.focus === 'function') {
                try {
                    resumeConfirmBtn.focus();
                } catch (e) {
                    // Ignore focus error in headless/restricted environment
                }
            }
        }

        function returnFocusAfterDismissal() {
            var target = null;
            if (playPauseBtn && typeof playPauseBtn.focus === 'function') {
                target = playPauseBtn;
            } else if (bigPlayBtn && !bigPlayBtn.hidden && typeof bigPlayBtn.focus === 'function') {
                target = bigPlayBtn;
            } else if (playerWrap && typeof playerWrap.focus === 'function') {
                target = playerWrap;
            } else if (resumePreviousActiveElement && typeof resumePreviousActiveElement.focus === 'function') {
                target = resumePreviousActiveElement;
            }
            if (target && typeof target.focus === 'function') {
                try {
                    target.focus();
                } catch (e) {
                    // Ignore focus error
                }
            }
            resumePreviousActiveElement = null;
        }

        function hideResumeModal() {
            resumePromptPending = false;
            setElementHidden(resumeModal, true);
            evaluateSkipIntroAction();
        }

        function dismissResumeModal() {
            hideResumeModal();
            returnFocusAfterDismissal();
        }

        function onResumeModalKeyDown(e) {
            if (e && e.key === 'Escape') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                if (typeof e.stopPropagation === 'function') {
                    e.stopPropagation();
                }
                dismissResumeModal();
            }
        }

        function evaluateInitialResume() {
            if (!resumeModal) {
                return;
            }
            var currentSourceKey = getEffectiveProgressSourceKey();
            if (currentSourceKey && appliedResumeSourceKey === currentSourceKey) {
                return;
            }
            var record = readProgressRecord();
            if (!record) {
                hideResumeModal();
                return;
            }
            if (isEligibleForResume(record)) {
                showResumeModal(record);
            } else {
                hideResumeModal();
            }
        }

        function handleResumeConfirm(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            var currentKey = getEffectiveProgressSourceKey();
            var candidate = resumeCandidate;
            hideResumeModal();
            returnFocusAfterDismissal();
            if (!candidate || (candidate.sourceKey && currentKey && !areSourceKeysCompatible(candidate.sourceKey, currentKey))) {
                resumeCandidate = null;
                return;
            }
            var targetPos = candidate.positionSeconds || 0;
            appliedResumeSourceKey = currentKey;
            if (targetPos > 0) {
                seekTo(targetPos);
                pendingSeekPosition = targetPos;
                pendingSeekSourceKey = currentKey;
                pendingSeekGeneration = sourceIdentityGeneration;
            }
            playVideo(targetPos);
        }

        // =====================================================================
        // Manual Skip Intro (AUD-24A)
        // =====================================================================

        function isCurrentTimeInIntro(cur, dur) {
            if (!isIntroValid || !skipIntroBtn) {
                return false;
            }
            if (video.ended) {
                return false;
            }
            if (resumePromptPending || (errorContainer && !errorContainer.hidden)) {
                return false;
            }
            var mediaSeekable = (dur !== null && isFinite(dur) && dur > 0)
                || (typeof video.readyState === 'number' && video.readyState >= 1);
            if (!mediaSeekable) {
                return false;
            }
            if (dur !== null && isFinite(dur) && dur > 0) {
                if (introStartSeconds >= dur || introEndSeconds > dur) {
                    return false;
                }
            }
            return (typeof cur === 'number' && isFinite(cur) && cur >= introStartSeconds && cur < introEndSeconds);
        }

        function evaluateSkipIntroAction() {
            if (!skipIntroBtn) {
                return;
            }
            var dur = getEffectiveDuration();
            var cur = getCurrentTimeSafe();
            var inIntro = isCurrentTimeInIntro(cur, dur);
            if (inIntro) {
                updateActionElementLabel(skipIntroBtn, LABEL_SKIP_INTRO, 'skip-intro');
                setElementHidden(skipIntroBtn, false);
            } else {
                setElementHidden(skipIntroBtn, true);
            }
        }

        function onSkipIntroClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            if (!isIntroValid) {
                return;
            }
            var dur = getEffectiveDuration();
            if (dur !== null && dur > 0 && introEndSeconds > dur) {
                return;
            }
            seekTo(introEndSeconds);
            saveProgressImmediate();
            evaluateSkipIntroAction();
        }

        function handleResumeReset(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            hideResumeModal();
            returnFocusAfterDismissal();
            resumeCandidate = null;
            pendingSeekPosition = null;
            lastKnownPosition = 0;
            clearSavedProgress();
            seekTo(0);
            playVideo(0);
        }

        // =====================================================================
        // Next Episode Near-End Suggestion & Contextual Outro Action
        // (MS-08G3-UX02-C2.1 & MS-08G3-UX02-C3)
        // =====================================================================

        function hasBoundedAfterCredit(dur) {
            return Boolean(
                isOutroValid &&
                outroEndSeconds !== null &&
                dur !== null &&
                dur > 0 &&
                outroEndSeconds < (dur - 0.5)
            );
        }

        function isOutroAtVideoEnd(dur) {
            if (!isOutroValid) {
                return false;
            }
            if (outroEndSeconds === null) {
                return true;
            }
            return Boolean(dur !== null && dur > 0 && outroEndSeconds >= (dur - 0.5));
        }

        function getContextualOutroMode(customDur) {
            if (!isOutroValid) {
                return null;
            }
            var dur = (customDur !== undefined) ? customDur : getEffectiveDuration();
            if (hasBoundedAfterCredit(dur)) {
                return 'SEEK_AFTER_OUTRO';
            }
            if (isOutroAtVideoEnd(dur)) {
                if (hasNext && nextUrl) {
                    return 'NAVIGATE_NEXT';
                }
                return 'SEEK_VIDEO_END';
            }
            if (outroEndSeconds !== null) {
                return 'SEEK_AFTER_OUTRO';
            }
            if (hasNext && nextUrl) {
                return 'NAVIGATE_NEXT';
            }
            return 'SEEK_VIDEO_END';
        }

        function isCurrentTimeInOutro(cur, dur) {
            if (!isOutroValid) {
                return false;
            }
            if (video.ended) {
                return false;
            }
            if (dur !== null && dur > 0 && outroStartSeconds >= dur) {
                return false;
            }
            if (outroEndSeconds !== null && dur !== null && dur > 0 && outroEndSeconds > dur) {
                return false;
            }
            if (outroEndSeconds !== null) {
                return (cur >= outroStartSeconds && cur < outroEndSeconds);
            }
            if (dur !== null && dur > 0) {
                return (cur >= outroStartSeconds && cur < dur);
            }
            return (cur >= outroStartSeconds);
        }

        function updateActionElementLabel(el, label, action) {
            if (!el) {
                return;
            }
            el.setAttribute('aria-label', label);
            el.setAttribute('title', label);
            if (action) {
                el.setAttribute('data-action', action);
            }
            var span = (typeof el.querySelector === 'function') ? el.querySelector('span') : null;
            if (span) {
                span.textContent = label;
            } else {
                el.textContent = label;
            }
        }

        function navigateToNextEpisode() {
            if (!nextUrl) {
                return;
            }
            if (opts && typeof opts.navigate === 'function') {
                opts.navigate(nextUrl);
                return;
            }
            if (typeof window !== 'undefined' && window && window.location) {
                window.location.href = nextUrl;
            }
        }

        function evaluateNextUpPrompt() {
            if (!nextUpPrompt || nextUpDismissed) {
                return;
            }
            if (video.ended) {
                setElementHidden(nextUpPrompt, false);
                return;
            }
            var dur = getEffectiveDuration();
            var cur = getCurrentTimeSafe();

            // When a valid bounded Outro is followed by after-credit content,
            // suppress the floating near-end Next Up suggestion during playback
            // so after-credit scenes remain completely unobstructed.
            if (hasBoundedAfterCredit(dur)) {
                setElementHidden(nextUpPrompt, true);
                return;
            }

            // Suppress floating Next Up prompt whenever contextual Outro action is active/visible
            if (isCurrentTimeInOutro(cur, dur) || (skipOutroBtn && !skipOutroBtn.hidden) || (nextOutroLink && !nextOutroLink.hidden)) {
                setElementHidden(nextUpPrompt, true);
                return;
            }

            if (dur !== null && dur >= NEXT_UP_MIN_DURATION_SECONDS && cur > 0 && cur >= dur - NEXT_UP_WINDOW_SECONDS) {
                setElementHidden(nextUpPrompt, false);
            } else {
                setElementHidden(nextUpPrompt, true);
            }
        }

        function onNextUpDismiss(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            nextUpDismissed = true;
            setElementHidden(nextUpPrompt, true);
        }

        function evaluateSkipOutroAction() {
            var dur = getEffectiveDuration();
            var cur = getCurrentTimeSafe();
            var inOutro = isCurrentTimeInOutro(cur, dur);

            if (!inOutro) {
                if (skipOutroBtn) {
                    setElementHidden(skipOutroBtn, true);
                }
                if (nextOutroLink) {
                    setElementHidden(nextOutroLink, true);
                }
                evaluateNextUpPrompt();
                return;
            }

            var mode = getContextualOutroMode(dur);

            if (mode === 'NAVIGATE_NEXT') {
                if (nextOutroLink) {
                    updateActionElementLabel(nextOutroLink, LABEL_NEXT_EPISODE, 'navigate-next');
                    setElementHidden(nextOutroLink, false);
                    if (skipOutroBtn) {
                        setElementHidden(skipOutroBtn, true);
                    }
                } else if (skipOutroBtn) {
                    updateActionElementLabel(skipOutroBtn, LABEL_NEXT_EPISODE, 'navigate-next');
                    setElementHidden(skipOutroBtn, false);
                }
            } else if (mode === 'SEEK_AFTER_OUTRO') {
                if (nextOutroLink) {
                    setElementHidden(nextOutroLink, true);
                }
                if (skipOutroBtn) {
                    updateActionElementLabel(skipOutroBtn, LABEL_SKIP_OUTRO, 'skip-outro');
                    setElementHidden(skipOutroBtn, false);
                }
            } else if (mode === 'SEEK_VIDEO_END') {
                // When contextual mode is SEEK_VIDEO_END, the action must only be available
                // if a positive, finite, safe effective duration can be determined.
                // If duration is unknown, hide the action to avoid presenting an inert control.
                if (dur !== null && isFinite(dur) && dur > 0) {
                    if (nextOutroLink) {
                        setElementHidden(nextOutroLink, true);
                    }
                    if (skipOutroBtn) {
                        updateActionElementLabel(skipOutroBtn, LABEL_SKIP_OUTRO, 'skip-outro');
                        setElementHidden(skipOutroBtn, false);
                    }
                } else {
                    if (skipOutroBtn) {
                        setElementHidden(skipOutroBtn, true);
                    }
                    if (nextOutroLink) {
                        setElementHidden(nextOutroLink, true);
                    }
                }
            } else {
                if (skipOutroBtn) {
                    setElementHidden(skipOutroBtn, true);
                }
                if (nextOutroLink) {
                    setElementHidden(nextOutroLink, true);
                }
            }

            evaluateNextUpPrompt();
        }

        function onSkipOutroClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            if (!isOutroValid) {
                return;
            }
            var dur = getEffectiveDuration();
            var mode = getContextualOutroMode(dur);

            if (mode === 'NAVIGATE_NEXT') {
                navigateToNextEpisode();
                return;
            }

            if (mode === 'SEEK_AFTER_OUTRO') {
                if (dur !== null && dur > 0 && outroEndSeconds > dur) {
                    return;
                }
                seekTo(outroEndSeconds);
            } else if (mode === 'SEEK_VIDEO_END') {
                if (dur !== null && dur > 0) {
                    seekTo(dur);
                } else if (typeof video.duration === 'number' && isFinite(video.duration) && video.duration > 0) {
                    seekTo(video.duration);
                }
            }
            evaluateSkipOutroAction();
        }

        function onNextOutroLinkClick(e) {
            if (opts && typeof opts.navigate === 'function') {
                if (e && typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                if (e && typeof e.stopPropagation === 'function') {
                    e.stopPropagation();
                }
                navigateToNextEpisode();
            } else {
                if (e && typeof e.stopPropagation === 'function') {
                    e.stopPropagation();
                }
            }
        }

        function onNextOutroLinkKeyDown(e) {
            if (!e) {
                return;
            }
            var key = e.key || '';
            if (key === ' ' || key === 'Spacebar' || key === 'Space') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                if (typeof nextOutroLink.click === 'function') {
                    nextOutroLink.click();
                } else {
                    navigateToNextEpisode();
                }
            }
        }

        // =====================================================================
        // Keyboard Shortcuts & Strict Text-Field Isolation
        // =====================================================================

        function isEditableTarget(target) {
            if (!target || typeof target !== 'object') {
                return false;
            }
            if (target.isContentEditable === true) {
                return true;
            }
            if (typeof target.getAttribute === 'function' && target.getAttribute('contenteditable') === 'true') {
                return true;
            }
            var tag = typeof target.tagName === 'string' ? target.tagName.toUpperCase() : '';
            if (tag === 'TEXTAREA' || tag === 'SELECT') {
                return true;
            }
            if (tag === 'INPUT') {
                var inputType = (typeof target.getAttribute === 'function' && target.getAttribute('type'))
                    || target.type
                    || 'text';
                var normalizedType = String(inputType).toLowerCase();
                // Range sliders inside the player are not text fields, but any text-like input is isolated
                if (normalizedType !== 'range') {
                    return true;
                }
            }
            // Also check if target is inside the comment section
            var node = target;
            while (node) {
                if (node.id === 'screenDiscussion' || (node.classList && node.classList.contains('screen-discussion-section'))) {
                    return true;
                }
                node = node.parentNode;
            }
            return false;
        }

        function handleKeyDown(e) {
            if (!e) {
                return false;
            }
            var target = e.target || (context && context.activeElement) || null;
            if (isEditableTarget(target)) {
                return false;
            }
            if (e.ctrlKey || e.altKey || e.metaKey) {
                return false;
            }

            var key = e.key || '';
            if (key === 'ArrowLeft') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                seekRelative(-SEEK_STEP_SECONDS);
                showSeekFeedback('-10 giây');
                return true;
            }
            if (key === 'ArrowRight') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                seekRelative(SEEK_STEP_SECONDS);
                showSeekFeedback('+10 giây');
                return true;
            }
            if (key === ' ' || key === 'Spacebar' || key === 'Space' || key === 'k' || key === 'K') {
                var targetTag = (target && typeof target.tagName === 'string') ? target.tagName.toUpperCase() : '';
                if (key !== 'k' && key !== 'K' && (targetTag === 'BUTTON' || targetTag === 'A')) {
                    // Let native button/link activation handle Space
                    return false;
                }
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                togglePlay();
                return true;
            }
            if (key === 'f' || key === 'F') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                toggleFullscreen();
                return true;
            }
            if (key === 'm' || key === 'M') {
                if (typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                toggleMute();
                return true;
            }
            if (key === 'Escape') {
                if (speedMenu && !speedMenu.hidden) {
                    setSpeedMenuOpen(false);
                    if (speedBtn && typeof speedBtn.focus === 'function') {
                        speedBtn.focus();
                    }
                    return true;
                }
                if (settingsMenu && !settingsMenu.hidden) {
                    if (hasHierarchicalSettings && activeSettingsView !== 'hub') {
                        setSettingsView('hub', true);
                        return true;
                    }
                    setSettingsMenuOpen(false, true);
                    return true;
                }
                if (resumeModal && !resumeModal.hidden) {
                    dismissResumeModal();
                    return true;
                }
            }
            return false;
        }

        // =====================================================================
        // Video Surface Click & Touch Double-Tap Seek
        // =====================================================================

        function wakeControls() {
            if (!playerWrap || !playerWrap.classList) {
                return;
            }
            playerWrap.classList.add('is-controls-visible');
            if (idleTimer) {
                clearTimeout(idleTimer);
            }
            idleTimer = setTimeout(function () {
                if (settingsMenu && !settingsMenu.hidden) {
                    idleTimer = null;
                    return;
                }
                if (playerWrap && playerWrap.classList) {
                    playerWrap.classList.remove('is-controls-visible');
                }
                idleTimer = null;
            }, 3000);
        }

        function onVideoClick(e) {
            wakeControls();
            if (speedMenu && !speedMenu.hidden) {
                setSpeedMenuOpen(false);
                return;
            }
            if (settingsMenu && !settingsMenu.hidden) {
                setSettingsMenuOpen(false);
                return;
            }

            var isTouch = Boolean(e && (e.pointerType === 'touch' || e.isTouch === true));
            if (!isTouch) {
                // Mouse clicks must not acquire an unnecessary touch-gesture delay
                if (touchTapTimer) {
                    clearTimeout(touchTapTimer);
                    touchTapTimer = null;
                    pendingTouchSide = null;
                }
                togglePlay();
                return;
            }

            // Touch interaction on video surface
            var rect = typeof video.getBoundingClientRect === 'function'
                ? video.getBoundingClientRect()
                : { left: 0, width: (e && e.width) || 360 };
            var width = rect.width || 360;
            var clientX = (e && typeof e.clientX === 'number') ? e.clientX : (width * 0.5);
            var relX = clientX - (rect.left || 0);
            var side = relX < width * 0.4 ? 'left' : (relX > width * 0.6 ? 'right' : 'center');

            if (side === 'center') {
                if (touchTapTimer) {
                    clearTimeout(touchTapTimer);
                    touchTapTimer = null;
                    pendingTouchSide = null;
                }
                togglePlay();
                return;
            }

            var now = nowFn();
            if (touchTapTimer && pendingTouchSide === side && (now - lastTouchTime) <= TOUCH_DOUBLE_TAP_WINDOW_MS) {
                // Confirmed double-tap on same left/right zone within gesture window:
                // cancel pending single-tap action and seek without toggling play/pause!
                clearTimeout(touchTapTimer);
                touchTapTimer = null;
                pendingTouchSide = null;
                lastTouchTime = 0;

                if (side === 'left') {
                    seekRelative(-SEEK_STEP_SECONDS);
                    showSeekFeedback('-10 giây');
                } else {
                    seekRelative(SEEK_STEP_SECONDS);
                    showSeekFeedback('+10 giây');
                }
                return;
            }

            if (touchTapTimer) {
                clearTimeout(touchTapTimer);
                touchTapTimer = null;
                pendingTouchSide = null;
                togglePlay();
            }

            lastTouchTime = now;
            pendingTouchSide = side;
            touchTapTimer = setTimeout(function () {
                touchTapTimer = null;
                pendingTouchSide = null;
                lastTouchTime = 0;
                togglePlay();
            }, TOUCH_DOUBLE_TAP_WINDOW_MS);
        }

        // =====================================================================
        // Video & Control Event Listeners
        // =====================================================================

        function onPlay() {
            if (isDestroyed || !video) {
                return;
            }
            if (lastPlaybackIntent === 'pause' && video.paused === true) {
                return;
            }
            if (video.paused === false) {
                lastPlaybackIntent = 'play';
            }
            hasPlayedOrSeeked = true;
            if (startupState !== StartupState.PLAYING && startupState !== StartupState.STARTING) {
                startupState = StartupState.STARTING;
            }
            // First-frame visibility: poster is NOT hidden here.
            // It remains visible while buffering until decodable frame is ready (playing, loadeddata while playing, or timeupdate).
            syncPlayState(true);
        }

        function onLoadedData() {
            if (video.paused === false) {
                hidePoster();
            }
        }

        function onPause() {
            if (isDestroyed || !video) {
                return;
            }
            if (lastPlaybackIntent === 'play' && video.paused === false) {
                return;
            }
            if (video.paused === true) {
                lastPlaybackIntent = 'pause';
            }
            playAttemptSeq++;
            if (startupState !== StartupState.PREPARING) {
                startupState = StartupState.IDLE;
                syncPlayState(false);
                setBuffering(false);
            }
            saveProgressImmediate();
        }

        function onWaiting() {
            if (startupState === StartupState.PREPARING) {
                setBuffering(true, true);
            } else {
                setBuffering(true, false);
            }
        }

        function onCanPlay() {
            if (startupState === StartupState.PREPARING) {
                return;
            }
            setBuffering(false);
            if (!hasInitialPlaybackOccurred && (lastPlaybackIntent === 'pause' || (video && video.paused === true && lastPlaybackIntent !== 'play'))) {
                evaluateSkipIntroAction();
                evaluateSkipOutroAction();
                evaluateNextUpPrompt();
                return;
            }
            if (!hasRenderedVideoFrame && (hasPlayedOrSeeked || (typeof video.currentTime === 'number' && video.currentTime > 0)) && isVideoFrameReady(video)) {
                hidePoster();
            }
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onSeeked() {
            if (startupState === StartupState.PREPARING) {
                evaluateSkipIntroAction();
                evaluateSkipOutroAction();
                evaluateNextUpPrompt();
                return;
            }
            if (!hasRenderedVideoFrame && (hasPlayedOrSeeked || (typeof video.currentTime === 'number' && video.currentTime > 0)) && isVideoFrameReady(video)) {
                hidePoster();
            }
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onLoadedMetadata() {
            var currentKey = getEffectiveProgressSourceKey();
            if (pendingRetryRestorePosition !== null && pendingRetryRestorePosition > 0) {
                var retryValid = (pendingRetryGeneration === sourceIdentityGeneration)
                    && (!pendingRetryRestoreSourceKey || !currentKey || areSourceKeysCompatible(pendingRetryRestoreSourceKey, currentKey));
                var restoreTarget = pendingRetryRestorePosition;
                pendingRetryRestorePosition = null;
                pendingRetryRestoreSourceKey = '';
                if (retryValid) {
                    seekTo(restoreTarget);
                }
            } else if (pendingSeekPosition !== null && pendingSeekPosition > 0) {
                var seekValid = (pendingSeekGeneration === sourceIdentityGeneration)
                    && (!pendingSeekSourceKey || !currentKey || areSourceKeysCompatible(pendingSeekSourceKey, currentKey));
                var seekTarget = pendingSeekPosition;
                pendingSeekPosition = null;
                pendingSeekSourceKey = '';
                if (seekValid) {
                    seekTo(seekTarget);
                }
            } else if (resumeCandidate && resumePromptPending) {
                if (!isEligibleForResume(resumeCandidate) || (resumeCandidate.sourceKey && currentKey && !areSourceKeysCompatible(resumeCandidate.sourceKey, currentKey))) {
                    hideResumeModal();
                }
            } else if (!hasPlayedOrSeeked) {
                evaluateInitialResume();
            }
            updateTimeline();
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onTimeUpdate() {
            var cur = getCurrentTimeSafe();
            if (cur > 0) {
                lastKnownPosition = cur;
                if (hasRenderedVideoFrame || (video.paused === false && isVideoFrameReady(video))) {
                    hidePoster();
                }
            }
            updateTimeline();
            saveProgressThrottled();
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onProgress() {
            updateTimeline();
        }

        function onDurationChange() {
            updateTimeline();
            if (resumeCandidate && resumePromptPending && !isEligibleForResume(resumeCandidate)) {
                hideResumeModal();
            }
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onEnded() {
            syncPlayState(false);
            setBuffering(false);
            clearSavedProgress();
            evaluateSkipIntroAction();
            evaluateSkipOutroAction();
            evaluateNextUpPrompt();
        }

        function onVolumeChange() {
            saveAudioPreference();
            syncVolumeUI();
        }

        function onRateChange() {
            if (typeof video.playbackRate === 'number' && isFinite(video.playbackRate)) {
                syncSpeedUI(video.playbackRate);
            }
        }

        function onPlayPauseBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            togglePlay();
        }

        function onRewindBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            seekRelative(-SEEK_STEP_SECONDS);
            showSeekFeedback('-10 giây');
        }

        function onForwardBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            seekRelative(SEEK_STEP_SECONDS);
            showSeekFeedback('+10 giây');
        }

        function onSeekSliderInput() {
            if (!seekSlider) {
                return;
            }
            var dur = getEffectiveDuration();
            if (dur === null || dur <= 0) {
                return;
            }
            var pct = parseFloat(seekSlider.value);
            if (!isFinite(pct)) {
                return;
            }
            var target = (Math.min(100, Math.max(0, pct)) / 100) * dur;
            seekTo(target);
            saveProgressImmediate();
        }

        function onMuteBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            toggleMute();
        }

        function onVolumeSliderInput() {
            if (!volumeSlider) {
                return;
            }
            setVolume(volumeSlider.value);
        }

        function onSpeedBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            var isOpen = speedMenu ? !speedMenu.hidden : false;
            setSpeedMenuOpen(!isOpen);
        }

        function findClosestWithAttr(node, attrName) {
            var cur = node;
            while (cur && cur !== settingsMenu) {
                if (typeof cur.getAttribute === 'function' && cur.getAttribute(attrName) !== null) {
                    return cur;
                }
                cur = cur.parentNode || cur.parentElement || null;
            }
            return null;
        }

        function onSettingsMenuClick(e) {
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            var target = e && e.target;
            if (!target) {
                return;
            }
            if (settingsCloseBtn && (target === settingsCloseBtn || (typeof settingsCloseBtn.contains === 'function' && settingsCloseBtn.contains(target)))) {
                if (e && typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                setSettingsMenuOpen(false, true);
                return;
            }
            if (!hasHierarchicalSettings) {
                return;
            }
            var navBtn = findClosestWithAttr(target, 'data-settings-nav');
            if (navBtn) {
                if (e && typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                var navTarget = navBtn.getAttribute('data-settings-nav');
                if (navTarget) {
                    setSettingsView(navTarget, true);
                }
                return;
            }
            var backBtn = findClosestWithAttr(target, 'data-settings-back');
            if (backBtn) {
                if (e && typeof e.preventDefault === 'function') {
                    e.preventDefault();
                }
                setSettingsView('hub', true);
            }
        }

        function onSettingsBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            var isOpen = settingsMenu ? !settingsMenu.hidden : false;
            setSettingsMenuOpen(!isOpen);
        }

        function onSpeedOptionClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            if (e && typeof e.stopPropagation === 'function') {
                e.stopPropagation();
            }
            var btn = (e && (e.currentTarget || e.target)) || null;
            if (!btn || typeof btn.getAttribute !== 'function') {
                return;
            }
            var rate = parseFloat(btn.getAttribute('data-speed'));
            setPlaybackSpeed(rate);
        }

        function onDocumentClick(e) {
            var target = e && e.target;
            if (!target) {
                return;
            }
            if (speedMenu && !speedMenu.hidden) {
                var isSpeedBtn = speedBtn && (speedBtn === target || (typeof speedBtn.contains === 'function' && speedBtn.contains(target)));
                var isSpeedMenu = speedMenu === target || (typeof speedMenu.contains === 'function' && speedMenu.contains(target));
                if (!isSpeedBtn && !isSpeedMenu) {
                    setSpeedMenuOpen(false);
                }
            }
            if (settingsMenu && !settingsMenu.hidden) {
                var isSettingsBtn = settingsBtn && (settingsBtn === target || (typeof settingsBtn.contains === 'function' && settingsBtn.contains(target)));
                var isSettingsMenu = settingsMenu === target || (typeof settingsMenu.contains === 'function' && settingsMenu.contains(target));
                if (!isSettingsBtn && !isSettingsMenu) {
                    setSettingsMenuOpen(false);
                }
            }
        }

        function onFullscreenBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            toggleFullscreen();
        }

        function onPipBtnClick(e) {
            if (e && typeof e.preventDefault === 'function') {
                e.preventDefault();
            }
            togglePip();
        }

        function onPageLifecycleSave() {
            saveProgressImmediate();
        }

        function onPageHide(e) {
            saveProgressImmediate();
            if (hlsBridge && typeof hlsBridge.onPageHide === 'function') {
                hlsBridge.onPageHide(e);
            }
        }

        function onPageShow(e) {
            if (e && e.persisted && hlsBridge && typeof hlsBridge.onPageShow === 'function') {
                hlsBridge.onPageShow(e);
            }
        }

        // Attach video event listeners (strictly 1 'error' and 1 'playing' listener for G2 compatibility)
        if (typeof video.addEventListener === 'function') {
            video.addEventListener('error', onVideoError);
            video.addEventListener('playing', onRecovery);
            video.addEventListener('loadeddata', onLoadedData);
            video.addEventListener('play', onPlay);
            video.addEventListener('pause', onPause);
            video.addEventListener('waiting', onWaiting);
            video.addEventListener('canplay', onCanPlay);
            video.addEventListener('seeked', onSeeked);
            video.addEventListener('loadedmetadata', onLoadedMetadata);
            video.addEventListener('timeupdate', onTimeUpdate);
            video.addEventListener('progress', onProgress);
            video.addEventListener('durationchange', onDurationChange);
            video.addEventListener('ended', onEnded);
            video.addEventListener('volumechange', onVolumeChange);
            video.addEventListener('ratechange', onRateChange);
            video.addEventListener('click', onVideoClick);
        }

        for (var i = 0; i < sources.length; i++) {
            if (typeof sources[i].addEventListener === 'function') {
                sources[i].addEventListener('error', onSourceError);
            }
        }

        if (retryBtn && typeof retryBtn.addEventListener === 'function') {
            retryBtn.addEventListener('click', onRetryClick);
        }
        if (bigPlayBtn && typeof bigPlayBtn.addEventListener === 'function') {
            bigPlayBtn.addEventListener('click', onPlayPauseBtnClick);
        }
        if (playPauseBtn && typeof playPauseBtn.addEventListener === 'function') {
            playPauseBtn.addEventListener('click', onPlayPauseBtnClick);
        }
        if (rewindBtn && typeof rewindBtn.addEventListener === 'function') {
            rewindBtn.addEventListener('click', onRewindBtnClick);
        }
        if (forwardBtn && typeof forwardBtn.addEventListener === 'function') {
            forwardBtn.addEventListener('click', onForwardBtnClick);
        }
        if (seekSlider && typeof seekSlider.addEventListener === 'function') {
            seekSlider.addEventListener('input', onSeekSliderInput);
            seekSlider.addEventListener('change', onSeekSliderInput);
        }
        if (muteBtn && typeof muteBtn.addEventListener === 'function') {
            muteBtn.addEventListener('click', onMuteBtnClick);
        }
        if (volumeSlider && typeof volumeSlider.addEventListener === 'function') {
            volumeSlider.addEventListener('input', onVolumeSliderInput);
            volumeSlider.addEventListener('change', onVolumeSliderInput);
        }
        if (speedBtn && typeof speedBtn.addEventListener === 'function') {
            speedBtn.addEventListener('click', onSpeedBtnClick);
        }
        if (settingsBtn && typeof settingsBtn.addEventListener === 'function') {
            settingsBtn.addEventListener('click', onSettingsBtnClick);
        }
        if (settingsMenu && typeof settingsMenu.addEventListener === 'function') {
            settingsMenu.addEventListener('click', onSettingsMenuClick);
        }
        for (var k = 0; k < speedOptions.length; k++) {
            if (typeof speedOptions[k].addEventListener === 'function') {
                speedOptions[k].addEventListener('click', onSpeedOptionClick);
            }
        }
        for (var sIdx = 0; sIdx < subtitleSizeOptions.length; sIdx++) {
            if (typeof subtitleSizeOptions[sIdx].addEventListener === 'function') {
                subtitleSizeOptions[sIdx].addEventListener('click', onSubtitleSizeOptionClick);
            }
        }
        for (var fIdx = 0; fIdx < subtitleFontOptions.length; fIdx++) {
            if (typeof subtitleFontOptions[fIdx].addEventListener === 'function') {
                subtitleFontOptions[fIdx].addEventListener('click', onSubtitleFontOptionClick);
            }
        }
        for (var aIdx = 0; aIdx < subtitleAppearanceOptions.length; aIdx++) {
            if (typeof subtitleAppearanceOptions[aIdx].addEventListener === 'function') {
                subtitleAppearanceOptions[aIdx].addEventListener('click', onSubtitleAppearanceOptionClick);
            }
        }
        if (subtitleStyleResetBtn && typeof subtitleStyleResetBtn.addEventListener === 'function') {
            subtitleStyleResetBtn.addEventListener('click', onSubtitleStyleResetClick);
        }
        if (fullscreenBtn && typeof fullscreenBtn.addEventListener === 'function') {
            fullscreenBtn.addEventListener('click', onFullscreenBtnClick);
        }
        if (pipBtn && typeof pipBtn.addEventListener === 'function') {
            pipBtn.addEventListener('click', onPipBtnClick);
        }
        if (resumeConfirmBtn && typeof resumeConfirmBtn.addEventListener === 'function') {
            resumeConfirmBtn.addEventListener('click', handleResumeConfirm);
        }
        if (resumeResetBtn && typeof resumeResetBtn.addEventListener === 'function') {
            resumeResetBtn.addEventListener('click', handleResumeReset);
        }
        if (resumeModal && typeof resumeModal.addEventListener === 'function') {
            resumeModal.addEventListener('keydown', onResumeModalKeyDown);
        }
        if (nextUpDismissBtn && typeof nextUpDismissBtn.addEventListener === 'function') {
            nextUpDismissBtn.addEventListener('click', onNextUpDismiss);
        }
        if (skipIntroBtn && typeof skipIntroBtn.addEventListener === 'function') {
            skipIntroBtn.addEventListener('click', onSkipIntroClick);
        }
        if (skipOutroBtn && typeof skipOutroBtn.addEventListener === 'function') {
            skipOutroBtn.addEventListener('click', onSkipOutroClick);
        }
        if (nextOutroLink && typeof nextOutroLink.addEventListener === 'function') {
            nextOutroLink.addEventListener('click', onNextOutroLinkClick);
            nextOutroLink.addEventListener('keydown', onNextOutroLinkKeyDown);
        }
        if (playerWrap && typeof playerWrap.addEventListener === 'function') {
            playerWrap.addEventListener('keydown', handleKeyDown);
            playerWrap.addEventListener('mousemove', wakeControls);
        }

        var ownerDoc = getOwnerDoc();
        if (ownerDoc && typeof ownerDoc.addEventListener === 'function') {
            ownerDoc.addEventListener('fullscreenchange', syncFullscreenUI);
            ownerDoc.addEventListener('webkitfullscreenchange', syncFullscreenUI);
            ownerDoc.addEventListener('visibilitychange', onPageLifecycleSave);
            ownerDoc.addEventListener('click', onDocumentClick);
        }
        if (typeof video.addEventListener === 'function') {
            video.addEventListener('webkitbeginfullscreen', syncFullscreenUI);
            video.addEventListener('webkitendfullscreen', syncFullscreenUI);
        }
        var globalWin = typeof window !== 'undefined' ? window : null;
        if (globalWin && typeof globalWin.addEventListener === 'function') {
            globalWin.addEventListener('pagehide', onPageHide);
            globalWin.addEventListener('pageshow', onPageShow);
            globalWin.addEventListener('beforeunload', onPageLifecycleSave);
        }

        // Initialize UI State
        initSavedSpeed();
        initPipSupport();
        initSubtitlePreferences();
        initPublicSubtitles();
        initAudioPreferences();
        updateTimeline();
        evaluateInitialResume();
        evaluateSkipIntroAction();
        evaluateSkipOutroAction();

        if (posterImgEl) {
            // Neutralize any legacy or residual inline onerror handler
            posterImgEl.onerror = null;
            if (typeof posterImgEl.removeAttribute === 'function') {
                posterImgEl.removeAttribute('onerror');
            }

            if (typeof posterImgEl.addEventListener === 'function') {
                posterImgEl.addEventListener('error', onPosterImgError);
                posterImgEl.addEventListener('load', onPosterImgLoad);
            }

            // Early-load check: if image already completed before init() ran
            if (posterImgEl.complete) {
                if (typeof posterImgEl.naturalWidth === 'number' && posterImgEl.naturalWidth === 0) {
                    onPosterImgError();
                } else if (typeof posterImgEl.naturalWidth === 'number' && posterImgEl.naturalWidth > 0) {
                    onPosterImgLoad();
                }
            }
        }
        if (isVideoFrameReady(video) && (video.paused === false || (typeof video.currentTime === 'number' && video.currentTime > 0))) {
            hidePoster();
        }

        function destroy() {
            if (seekFeedbackTimer) {
                clearTimeout(seekFeedbackTimer);
                seekFeedbackTimer = null;
            }
            if (idleTimer) {
                clearTimeout(idleTimer);
                idleTimer = null;
            }
            if (touchTapTimer) {
                clearTimeout(touchTapTimer);
                touchTapTimer = null;
            }
            pendingTouchSide = null;
            lastTouchTime = 0;

            if (typeof video.removeEventListener === 'function') {
                video.removeEventListener('error', onVideoError);
                video.removeEventListener('playing', onRecovery);
                video.removeEventListener('loadeddata', onLoadedData);
                video.removeEventListener('play', onPlay);
                video.removeEventListener('pause', onPause);
                video.removeEventListener('waiting', onWaiting);
                video.removeEventListener('canplay', onCanPlay);
                video.removeEventListener('seeked', onSeeked);
                video.removeEventListener('loadedmetadata', onLoadedMetadata);
                video.removeEventListener('timeupdate', onTimeUpdate);
                video.removeEventListener('progress', onProgress);
                video.removeEventListener('durationchange', onDurationChange);
                video.removeEventListener('ended', onEnded);
                video.removeEventListener('volumechange', onVolumeChange);
                video.removeEventListener('ratechange', onRateChange);
                video.removeEventListener('click', onVideoClick);
            }
            for (var j = 0; j < sources.length; j++) {
                if (typeof sources[j].removeEventListener === 'function') {
                    sources[j].removeEventListener('error', onSourceError);
                }
            }
            if (retryBtn && typeof retryBtn.removeEventListener === 'function') {
                retryBtn.removeEventListener('click', onRetryClick);
            }
            if (bigPlayBtn && typeof bigPlayBtn.removeEventListener === 'function') {
                bigPlayBtn.removeEventListener('click', onPlayPauseBtnClick);
            }
            if (playPauseBtn && typeof playPauseBtn.removeEventListener === 'function') {
                playPauseBtn.removeEventListener('click', onPlayPauseBtnClick);
            }
            if (rewindBtn && typeof rewindBtn.removeEventListener === 'function') {
                rewindBtn.removeEventListener('click', onRewindBtnClick);
            }
            if (forwardBtn && typeof forwardBtn.removeEventListener === 'function') {
                forwardBtn.removeEventListener('click', onForwardBtnClick);
            }
            if (seekSlider && typeof seekSlider.removeEventListener === 'function') {
                seekSlider.removeEventListener('input', onSeekSliderInput);
                seekSlider.removeEventListener('change', onSeekSliderInput);
            }
            if (muteBtn && typeof muteBtn.removeEventListener === 'function') {
                muteBtn.removeEventListener('click', onMuteBtnClick);
            }
            if (volumeSlider && typeof volumeSlider.removeEventListener === 'function') {
                volumeSlider.removeEventListener('input', onVolumeSliderInput);
                volumeSlider.removeEventListener('change', onVolumeSliderInput);
            }
            if (speedBtn && typeof speedBtn.removeEventListener === 'function') {
                speedBtn.removeEventListener('click', onSpeedBtnClick);
            }
            if (settingsBtn && typeof settingsBtn.removeEventListener === 'function') {
                settingsBtn.removeEventListener('click', onSettingsBtnClick);
            }
            if (settingsMenu && typeof settingsMenu.removeEventListener === 'function') {
                settingsMenu.removeEventListener('click', onSettingsMenuClick);
            }
            for (var m = 0; m < speedOptions.length; m++) {
                if (typeof speedOptions[m].removeEventListener === 'function') {
                    speedOptions[m].removeEventListener('click', onSpeedOptionClick);
                }
            }
            for (var rsIdx = 0; rsIdx < subtitleSizeOptions.length; rsIdx++) {
                if (typeof subtitleSizeOptions[rsIdx].removeEventListener === 'function') {
                    subtitleSizeOptions[rsIdx].removeEventListener('click', onSubtitleSizeOptionClick);
                }
            }
            for (var rfIdx = 0; rfIdx < subtitleFontOptions.length; rfIdx++) {
                if (typeof subtitleFontOptions[rfIdx].removeEventListener === 'function') {
                    subtitleFontOptions[rfIdx].removeEventListener('click', onSubtitleFontOptionClick);
                }
            }
            for (var raIdx = 0; raIdx < subtitleAppearanceOptions.length; raIdx++) {
                if (typeof subtitleAppearanceOptions[raIdx].removeEventListener === 'function') {
                    subtitleAppearanceOptions[raIdx].removeEventListener('click', onSubtitleAppearanceOptionClick);
                }
            }
            if (subtitleStyleResetBtn && typeof subtitleStyleResetBtn.removeEventListener === 'function') {
                subtitleStyleResetBtn.removeEventListener('click', onSubtitleStyleResetClick);
            }
            if (fullscreenBtn && typeof fullscreenBtn.removeEventListener === 'function') {
                fullscreenBtn.removeEventListener('click', onFullscreenBtnClick);
            }
            if (pipBtn && typeof pipBtn.removeEventListener === 'function') {
                pipBtn.removeEventListener('click', onPipBtnClick);
            }
            if (resumeConfirmBtn && typeof resumeConfirmBtn.removeEventListener === 'function') {
                resumeConfirmBtn.removeEventListener('click', handleResumeConfirm);
            }
            if (resumeResetBtn && typeof resumeResetBtn.removeEventListener === 'function') {
                resumeResetBtn.removeEventListener('click', handleResumeReset);
            }
            if (resumeModal && typeof resumeModal.removeEventListener === 'function') {
                resumeModal.removeEventListener('keydown', onResumeModalKeyDown);
            }
            if (nextUpDismissBtn && typeof nextUpDismissBtn.removeEventListener === 'function') {
                nextUpDismissBtn.removeEventListener('click', onNextUpDismiss);
            }
            if (skipIntroBtn && typeof skipIntroBtn.removeEventListener === 'function') {
                skipIntroBtn.removeEventListener('click', onSkipIntroClick);
            }
            if (skipOutroBtn && typeof skipOutroBtn.removeEventListener === 'function') {
                skipOutroBtn.removeEventListener('click', onSkipOutroClick);
            }
            if (nextOutroLink && typeof nextOutroLink.removeEventListener === 'function') {
                nextOutroLink.removeEventListener('click', onNextOutroLinkClick);
                nextOutroLink.removeEventListener('keydown', onNextOutroLinkKeyDown);
            }
            if (playerWrap && typeof playerWrap.removeEventListener === 'function') {
                playerWrap.removeEventListener('keydown', handleKeyDown);
                playerWrap.removeEventListener('mousemove', wakeControls);
            }
            if (ownerDoc && typeof ownerDoc.removeEventListener === 'function') {
                ownerDoc.removeEventListener('fullscreenchange', syncFullscreenUI);
                ownerDoc.removeEventListener('webkitfullscreenchange', syncFullscreenUI);
                ownerDoc.removeEventListener('visibilitychange', onPageLifecycleSave);
                ownerDoc.removeEventListener('click', onDocumentClick);
            }
            if (typeof video.removeEventListener === 'function') {
                video.removeEventListener('webkitbeginfullscreen', syncFullscreenUI);
                video.removeEventListener('webkitendfullscreen', syncFullscreenUI);
                if (fallbackNativePipBound) {
                    video.removeEventListener('enterpictureinpicture', onFallbackNativeEnterPip);
                    video.removeEventListener('leavepictureinpicture', onFallbackNativeLeavePip);
                    fallbackNativePipBound = false;
                }
            }
            if (globalWin && typeof globalWin.removeEventListener === 'function') {
                globalWin.removeEventListener('pagehide', onPageHide);
                globalWin.removeEventListener('pageshow', onPageShow);
                globalWin.removeEventListener('beforeunload', onPageLifecycleSave);
            }
            if (posterImgEl && typeof posterImgEl.removeEventListener === 'function') {
                posterImgEl.removeEventListener('error', onPosterImgError);
                posterImgEl.removeEventListener('load', onPosterImgLoad);
            }

            if (publicSubtitleController && typeof publicSubtitleController.destroy === 'function') {
                try { publicSubtitleController.destroy(); } catch (_) {}
            }
            publicSubtitleController = null;
            subtitleStateListeners.length = 0;
            if (documentPipController && typeof documentPipController.destroy === 'function') {
                try { documentPipController.destroy(); } catch (_) {}
            }
            documentPipController = null;
            if (lockedTrackObserver && typeof lockedTrackObserver.destroy === 'function') {
                try { lockedTrackObserver.destroy(); } catch (_) {}
            }
            lockedTrackObserver = null;
            if (SubtitlePrefsApi && typeof SubtitlePrefsApi.removePreferencesFromDocument === 'function') {
                try { SubtitlePrefsApi.removePreferencesFromDocument(ownerDoc); } catch (_) {}
            }
            if (videoSubtitleStage && typeof videoSubtitleStage.destroy === 'function') {
                try { videoSubtitleStage.destroy(); } catch (_) {}
            }
            videoSubtitleStage = null;

            if (hlsBridge && typeof hlsBridge.destroy === 'function') {
                try { hlsBridge.destroy(); } catch (bridgeDestroyErr) {}
            }
            hlsBridge = null;

            if (controlsContainer) {
                video.controls = true;
                if (typeof video.setAttribute === 'function') {
                    video.setAttribute('controls', '');
                }
            }
            if (playerWrap && playerWrap.classList) {
                playerWrap.classList.remove('is-enhanced');
                playerWrap.classList.remove('is-settings-open');
                playerWrap.classList.remove('is-native-controls');
            }
            playAttemptSeq++;
            isDestroyed = true;
            cancelPreparation('destroy');
            video._screenPlayerController = null;
        }

        var controller = {
            video: video,
            playerWrap: playerWrap,
            errorContainer: errorContainer,
            errorMessageEl: errorMessageEl,
            retryBtn: retryBtn,
            resumeModal: resumeModal,
            nextEpBtn: nextEpBtn,
            nextUpPrompt: nextUpPrompt,
            skipIntroBtn: skipIntroBtn,
            skipOutroBtn: skipOutroBtn,
            nextOutroLink: nextOutroLink,
            evaluateSkipIntroAction: evaluateSkipIntroAction,
            isIntroActive: function () {
                return Boolean(skipIntroBtn && !skipIntroBtn.hidden);
            },
            evaluateSkipOutroAction: evaluateSkipOutroAction,
            registerHlsBridge: registerHlsBridge,
            setPlaybackMode: setPlaybackMode,
            getPlaybackMode: getPlaybackMode,
            setNativeControlsEnabled: setNativeControlsEnabled,
            setProgressSourceKey: setProgressSourceKey,
            getProgressSourceKey: getEffectiveProgressSourceKey,
            getSourceIdentityGeneration: function () { return sourceIdentityGeneration; },
            onHlsMediaReady: onHlsMediaReady,
            getContextualOutroMode: getContextualOutroMode,
            isOutroActive: function () {
                return Boolean(
                    (skipOutroBtn && !skipOutroBtn.hidden) ||
                    (nextOutroLink && !nextOutroLink.hidden)
                );
            },
            getStartupState: function () { return startupState; },
            getForwardBuffer: function (pos) { return getForwardBuffer(pos); },
            playVideo: playVideo,
            pauseVideo: pauseVideo,
            showError: showError,
            hideError: hideError,
            handleRetry: handleRetry,
            getErrorMessage: getErrorMessage,
            formatTime: formatTime,
            togglePlay: togglePlay,
            seekTo: seekTo,
            seekRelative: seekRelative,
            setPlaybackSpeed: setPlaybackSpeed,
            speedBtn: speedBtn,
            speedMenu: speedMenu,
            setSpeedMenuOpen: setSpeedMenuOpen,
            isSpeedMenuOpen: function () { return speedMenu ? !speedMenu.hidden : false; },
            settingsBtn: settingsBtn,
            settingsMenu: settingsMenu,
            setSettingsMenuOpen: setSettingsMenuOpen,
            isSettingsMenuOpen: function () { return settingsMenu ? !settingsMenu.hidden : false; },
            getSettingsView: function () { return activeSettingsView; },
            setSettingsView: setSettingsView,
            syncSettingsCapabilities: syncSettingsCapabilities,
            pipBtn: pipBtn,
            fullscreenBtn: fullscreenBtn,
            getPipMode: function () { return documentPipController ? documentPipController.getMode() : 'NONE'; },
            getVideoSubtitleGeometry: function () { return videoSubtitleStage ? videoSubtitleStage.getGeometry() : null; },
            getSubtitlePreferences: function () { return Object.assign({}, currentSubtitlePrefs); },
            isSubtitleRelativeSizeSupported: isEffectiveRelativeSizeSupported,
            selectSubtitleTrack: selectSubtitleTrack,
            refreshSubtitleTracks: refreshSubtitleTracks,
            getSubtitleState: getSubtitleState,
            onSubtitleStateChange: onSubtitleStateChange,
            syncSubtitleLockState: syncSubtitleLockState,
            setSubtitlePreferences: setSubtitlePreferences,
            resetSubtitlePreferences: resetSubtitlePreferences,
            toggleMute: toggleMute,
            setVolume: setVolume,
            toggleFullscreen: toggleFullscreen,
            handleKeyDown: handleKeyDown,
            saveProgressImmediate: saveProgressImmediate,
            clearSavedProgress: clearSavedProgress,
            getLastKnownPosition: function () { return lastKnownPosition; },
            getPosterElement: function () { return posterEl; },
            getPosterImgElement: function () { return posterImgEl; },
            hasRenderedFirstFrame: function () { return hasRenderedVideoFrame; },
            isVideoFrameReady: function () { return isVideoFrameReady(video); },
            hidePoster: hidePoster,
            destroy: destroy
        };

        video._screenPlayerController = controller;
        return controller;
    }

    return {
        init: init,
        getErrorMessage: getErrorMessage,
        formatTime: formatTime,
        normalizeProgressSourceKey: normalizeProgressSourceKey,
        classifySourceIdentityTransition: classifySourceIdentityTransition,
        areSourceKeysCompatible: areSourceKeysCompatible,
        normalizeVideoSrc: normalizeVideoSrc,
        normalizePath: normalizePath,
        isVideoFrameReady: isVideoFrameReady,
        ALLOWED_SPEEDS: ALLOWED_SPEEDS,
        STORAGE_KEY_PREFIX: STORAGE_KEY_PREFIX,
        SPEED_STORAGE_KEY: SPEED_STORAGE_KEY,
        AUDIO_STORAGE_KEY: AUDIO_STORAGE_KEY,
        MEDIA_ERR_ABORTED: MEDIA_ERR_ABORTED,
        MEDIA_ERR_NETWORK: MEDIA_ERR_NETWORK,
        MEDIA_ERR_DECODE: MEDIA_ERR_DECODE,
        MEDIA_ERR_SRC_NOT_SUPPORTED: MEDIA_ERR_SRC_NOT_SUPPORTED
    };
}));
