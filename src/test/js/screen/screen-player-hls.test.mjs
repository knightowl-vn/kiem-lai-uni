import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..', '..');
const ScreenPlayerHls = require('../../../main/resources/static/js/screen/screen-player-hls.js');

const ENTRY_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const TRACK_PRIV = '33333333-3333-4333-8333-333333333333';
const ASSET_PRIV = '11111111-1111-4111-8111-111111111111';

function makeToken(expEpochSec, tid = TRACK_PRIV) {
    const payload = Buffer.from(JSON.stringify({ v: 1, tid, aid: ASSET_PRIV, exp: expEpochSec })).toString('base64url');
    return `${payload}.dummySignatureBytes`;
}

function makeNode(tag, id = '') {
    const attrs = {};
    const children = [];
    const handlers = {};
    const el = {
        tagName: tag.toUpperCase(),
        id,
        hidden: false,
        disabled: false,
        textContent: '',
        className: '',
        children,
        currentTime: 0,
        setAttribute(k, v) { attrs[k] = String(v); },
        getAttribute(k) { return k in attrs ? attrs[k] : null; },
        appendChild(child) { children.push(child); },
        replaceChildren(...args) { children.splice(0, children.length, ...args); },
        addEventListener(ev, fn) { (handlers[ev] = handlers[ev] || []).push(fn); },
        removeEventListener(ev, fn) {
            if (!handlers[ev]) return;
            handlers[ev] = handlers[ev].filter(h => h !== fn);
        },
        dispatchEvent(evt) {
            const type = typeof evt === 'string' ? evt : (evt && evt.type);
            (handlers[type] || []).slice().forEach(fn => fn(evt));
        },
        click() { (handlers.click || []).forEach(fn => fn()); },
        canPlayType() { return ''; }
    };
    return el;
}

function makeDoc(entryId = ENTRY_ID) {
    const wrap = makeNode('div', 'screenPlayerWrap');
    wrap.setAttribute('data-entry-id', entryId);
    wrap.setAttribute('data-video-src', '/media/assets/fallback/content');
    const video = makeNode('video', 'screenWatchVideo');
    const panel = makeNode('div', 'screenPlayerHybridSettings');
    panel.hidden = true;
    const qualityOpts = makeNode('div', 'screenPlayerQualityOptions');
    const audioOpts = makeNode('div', 'screenPlayerAudioOptions');
    const csrfMeta = makeNode('meta');
    csrfMeta.setAttribute('content', 'csrf-tok-123');
    const csrfHdrMeta = makeNode('meta');
    csrfHdrMeta.setAttribute('content', 'X-CSRF-TOKEN');

    const byId = {
        screenPlayerWrap: wrap,
        screenWatchVideo: video,
        screenPlayerHybridSettings: panel,
        screenPlayerQualityOptions: qualityOpts,
        screenPlayerAudioOptions: audioOpts
    };

    return {
        elements: byId,
        doc: {
            head: makeNode('head'),
            getElementById(id) { return byId[id] || null; },
            createElement(tag) { return makeNode(tag); },
            querySelector(sel) {
                if (sel === 'meta[name="_csrf"]') return csrfMeta;
                if (sel === 'meta[name="_csrf_header"]') return csrfHdrMeta;
                return null;
            }
        }
    };
}

function buildMockHlsEnv(baseLoadBehavior) {
    class MockBaseLoader {
        constructor(config) { this.config = config; }
        load(ctx, cfg, cb) { return baseLoadBehavior(ctx, cfg, cb); }
        abort() {}
        destroy() {}
    }

    let createdHls = null;
    class FakeHls {
        static isSupported() { return true; }
        static Events = { MANIFEST_PARSED: 'hlsManifestParsed', AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated', ERROR: 'hlsError' };
        static DefaultConfig = { loader: MockBaseLoader };
        constructor(hlsCfg) {
            this.hlsCfg = hlsCfg;
            this.loaderInstance = hlsCfg.loader ? new hlsCfg.loader(hlsCfg) : null;
            this.handlers = {};
            this.audioTrack = 0;
            this.currentLevel = -1;
            this.levels = [{ height: 720 }, { height: 1080 }];
            this.audioTracks = [
                { name: 'Original', lang: 'zh', url: 'https://cdn.kiemlai.vn/objects/hls/audio/orig/playlist.m3u8' },
                { name: 'Long tieng VIP', lang: 'vi', url: `https://audio.kiemlai.vn/t/${makeToken(1000)}/playlist.m3u8` }
            ];
            createdHls = this;
        }
        loadSource(url) { this.loadedSource = url; }
        attachMedia() {}
        on(ev, fn) { (this.handlers[ev] = this.handlers[ev] || []).push(fn); }
        emit(ev, ...args) { (this.handlers[ev] || []).forEach(fn => fn(...args)); }
        destroy() { this.destroyed = true; }
    }
    return { FakeHls, getHls: () => createdHls };
}

test('dormant 404 or missing hls.js library fails closed to honest HLS_UNAVAILABLE (zero MP4 fallback)', async () => {
    const { doc, elements } = makeDoc();
    const r404 = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({ ok: false, status: 404 }),
        Hls: null
    });
    assert.equal(r404.mode, 'HLS_UNAVAILABLE');
    assert.equal(elements.screenPlayerHybridSettings.hidden, true);

    const rNoLib = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({ enabled: true, manifestUrl: '/api/screen/entries/' + ENTRY_ID + '/playback-manifest.m3u8', subtitles: [] })
        }),
        Hls: null
    });
    assert.equal(rNoLib.mode, 'HLS_UNAVAILABLE');
});

test('proactive token expiry before segment fetch renews token once and rewrites segment URL', async () => {
    const { doc, elements } = makeDoc();
    elements.screenWatchVideo.currentTime = 42.5;
    let nowSec = 985; // Within 30s of token exp=1000
    let requestedSegmentUrl = null;
    let renewalCalls = 0;
    const freshToken = makeToken(1300);

    const { FakeHls } = buildMockHlsEnv((ctx, cfg, cb) => {
        requestedSegmentUrl = ctx.url;
        cb.onSuccess({ data: new Uint8Array([1, 2]) }, { total: 2 }, ctx, null);
    });

    const fetchMock = async (url, init) => {
        if (url.endsWith('/hybrid-playback-config')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    enabled: true,
                    manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                    tokenRenewalUrl: `/api/screen/entries/${ENTRY_ID}/audio-token`,
                    subtitles: [{ languageCode: 'vi', displayLabel: 'Tieng Viet', isDefault: true, url: '/media/assets/sub1/content' }]
                })
            };
        }
        renewalCalls++;
        assert.equal(init.headers['X-CSRF-TOKEN'], 'csrf-tok-123');
        return {
            ok: true,
            status: 200,
            json: async () => ({
                trackId: TRACK_PRIV,
                expiresAtEpochSeconds: 1300,
                workerPlaylistUrl: `https://audio.kiemlai.vn/t/${freshToken}/playlist.m3u8`
            })
        };
    };

    const res = await ScreenPlayerHls.init(doc, { fetch: fetchMock, Hls: FakeHls, nowSeconds: () => nowSec });
    assert.equal(res.mode, 'HLS_JS');
    res.hls.emit('hlsManifestParsed');
    assert.equal(elements.screenWatchVideo.currentTime, 42.5);
    assert.equal(elements.screenPlayerAudioOptions.children.length, 2);
    assert.equal(elements.screenPlayerQualityOptions.children.length, 3);

    // Invoke loader for segment seg_00004.m4s with near-expired token (exp=1000, now=985)
    await new Promise((resolve) => {
        res.hls.loaderInstance.load(
            { url: `https://audio.kiemlai.vn/t/${makeToken(1000)}/seg_00004.m4s` },
            {},
            { onSuccess: () => resolve() }
        );
    });
    assert.equal(renewalCalls, 1);
    assert.equal(requestedSegmentUrl, `https://audio.kiemlai.vn/t/${freshToken}/seg_00004.m4s`);

    // Switching quality & audio track mutates hls properties cleanly
    elements.screenPlayerQualityOptions.children[2].click();
    assert.equal(res.hls.currentLevel, 1);
    elements.screenPlayerAudioOptions.children[1].click();
    assert.equal(res.hls.audioTrack, 1);
});

test('worker 403/401 denial exhausts bounded retries, stops loop, and restores public audio safely', async () => {
    const { doc } = makeDoc();
    let baseLoadCalls = 0;
    let renewCalls = 0;

    const { FakeHls } = buildMockHlsEnv((ctx, cfg, cb) => {
        baseLoadCalls++;
        cb.onError({ code: 403, text: 'Forbidden' }, ctx, null, null);
    });

    const fetchMock = async (url) => {
        if (url.endsWith('/hybrid-playback-config')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    enabled: true,
                    manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                    tokenRenewalUrl: `/api/screen/entries/${ENTRY_ID}/audio-token`,
                    subtitles: []
                })
            };
        }
        renewCalls++;
        return { ok: false, status: 403 };
    };

    const res = await ScreenPlayerHls.init(doc, { fetch: fetchMock, Hls: FakeHls, nowSeconds: () => 500 });
    res.hls.audioTrack = 1; // Currently on VIP track

    let finalErrorCode = null;
    await new Promise((resolve) => {
        res.hls.loaderInstance.load(
            { url: `https://audio.kiemlai.vn/t/${makeToken(900)}/seg_00002.m4s` },
            {},
            { onError: (resp) => { finalErrorCode = resp.code; resolve(); } }
        );
    });
    assert.equal(finalErrorCode, 403);
    assert.equal(baseLoadCalls, 1);
    assert.equal(renewCalls, 1);
    assert.equal(res.state.exhaustedTracks[TRACK_PRIV], true);
    assert.equal(res.hls.audioTrack, 0); // Safely fell back to Public Original track

    // Subsequent fetch on exhausted track fails immediately without calling fetch/network loop
    let secondErrorCode = null;
    res.hls.loaderInstance.load(
        { url: `https://audio.kiemlai.vn/t/${makeToken(900)}/seg_00003.m4s` },
        {},
        { onError: (resp) => { secondErrorCode = resp.code; } }
    );
    assert.equal(secondErrorCode, 403);
    assert.equal(baseLoadCalls, 1);
    assert.equal(renewCalls, 1);
});

test('safari native HLS permits public-only playback and restricts private token renewal cleanly', async () => {
    const { doc, elements } = makeDoc();
    elements.screenWatchVideo.canPlayType = (mime) => mime === 'application/vnd.apple.mpegurl' ? 'maybe' : '';

    // Public-only session works natively on Safari
    const resPub = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: null,
                subtitles: []
            })
        }),
        Hls: null
    });
    assert.equal(resPub.mode, 'NATIVE_HLS_SAFARI');
    assert.match(elements.screenWatchVideo.src, /playback-manifest\.m3u8$/);

    // Entitled private session on Safari native restricts unsupported private loader renewal -> fails closed to HLS_UNAVAILABLE (no MP4 fallback)
    const resPriv = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: `/api/screen/entries/${ENTRY_ID}/audio-token`,
                subtitles: []
            })
        }),
        Hls: null
    });
    assert.equal(resPriv.mode, 'HLS_UNAVAILABLE');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
});

test('fatal HLS error fails closed to honest HLS_UNAVAILABLE without falling back to MP4', async () => {
    const { doc, elements } = makeDoc();
    elements.screenWatchVideo.currentTime = 88.25;
    const { FakeHls } = buildMockHlsEnv((_ctx, _cfg, cb) => cb.onSuccess({ data: new Uint8Array([1]) }, { total: 1 }, _ctx, null));

    const res = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: null,
                subtitles: []
            })
        }),
        Hls: FakeHls
    });
    assert.equal(res.mode, 'HLS_JS');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_JS');
    assert.equal(elements.screenPlayerHybridSettings.hidden, false);

    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'networkError' });
    assert.equal(res.hls.destroyed, true);
    assert.equal(elements.screenPlayerHybridSettings.hidden, true);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
    assert.notEqual(elements.screenWatchVideo.src, '/media/assets/fallback/content');
});

test('attachWebVttSubtitles deduplicates existing track src entries', () => {
    const { doc, elements } = makeDoc();
    const subs = [
        { languageCode: 'vi', displayLabel: 'Tiếng Việt', isDefault: true, url: '/media/assets/sub-vi/content' },
        { languageCode: 'en', displayLabel: 'English', isDefault: false, url: '/media/assets/sub-en/content' }
    ];
    const first = ScreenPlayerHls.attachWebVttSubtitles(doc, elements.screenWatchVideo, subs);
    const second = ScreenPlayerHls.attachWebVttSubtitles(doc, elements.screenWatchVideo, subs);
    assert.equal(first.length, 2);
    assert.equal(second.length, 0);
    assert.equal(elements.screenWatchVideo.children.length, 2);
});

test('renderSubtitleOptions toggles textTracks between Off and language tracks without duplicates', () => {
    const { doc, elements } = makeDoc();
    const subSection = makeNode('div', 'screenPlayerSubtitleSettings');
    subSection.hidden = true;
    const subContainer = makeNode('div', 'screenPlayerSubtitleOptions');
    elements.screenWatchVideo.textTracks = [
        { kind: 'subtitles', label: 'Tiếng Việt', language: 'vi', mode: 'showing' },
        { kind: 'subtitles', label: 'English', language: 'en', mode: 'disabled' }
    ];

    ScreenPlayerHls.renderSubtitleOptions(doc, subSection, subContainer, elements.screenWatchVideo);
    assert.equal(subSection.hidden, false);
    assert.equal(subContainer.children.length, 3); // Tắt phụ đề + Tiếng Việt + English
    assert.equal(subContainer.children[0].textContent, 'Tắt phụ đề');
    assert.equal(subContainer.children[0].getAttribute('role'), 'menuitemradio');
    assert.match(subContainer.children[1].className, /is-active/);

    // Switch to English
    subContainer.children[2].click();
    assert.equal(elements.screenWatchVideo.textTracks[0].mode, 'disabled');
    assert.equal(elements.screenWatchVideo.textTracks[1].mode, 'showing');

    // Switch Off
    subContainer.children[0].click();
    assert.equal(elements.screenWatchVideo.textTracks[0].mode, 'disabled');
    assert.equal(elements.screenWatchVideo.textTracks[1].mode, 'disabled');
});

test('formatQualityLabel and renderQualityOptions display 4K/1080p/720p + Auto cleanly for cinematic 3840x1608 and standard tiers', () => {
    const { doc } = makeDoc();
    const container = makeNode('div', 'screenPlayerQualityOptions');
    const hls = {
        currentLevel: -1,
        levels: [
            { width: 1280, height: 536 },
            { width: 1920, height: 804 },
            { width: 3840, height: 1608 }
        ]
    };

    ScreenPlayerHls.renderQualityOptions(doc, container, hls);
    assert.deepEqual(
        container.children.map((b) => b.textContent),
        ['Tự động', '720p', '1080p', '4K (2160p)']
    );
    assert.match(container.children[0].className, /is-active/);

    // Select 4K manually
    container.children[3].click();
    assert.equal(hls.currentLevel, 2);

    // 1-tier 720p-only package shows ONLY the single real tier (no fake Auto/multi-quality switcher)
    const hls720 = { currentLevel: -1, levels: [{ width: 1280, height: 720 }] };
    ScreenPlayerHls.renderQualityOptions(doc, container, hls720);
    assert.deepEqual(container.children.map((b) => b.textContent), ['720p']);
    assert.equal(container.children[0].getAttribute('data-quality-single'), 'true');
    assert.equal(container.children[0].getAttribute('aria-checked'), 'true');

    // 1-tier cinematic 4K-only package shows ONLY 4K (2160p)
    const hls4kOnly = { currentLevel: 0, levels: [{ width: 3840, height: 1608 }] };
    ScreenPlayerHls.renderQualityOptions(doc, container, hls4kOnly);
    assert.deepEqual(container.children.map((b) => b.textContent), ['4K (2160p)']);

    // 2-tier 4K + 1080p package shows Tự động + both real tiers
    const hls2Tier = {
        currentLevel: -1,
        levels: [{ width: 1920, height: 804 }, { width: 3840, height: 1608 }]
    };
    ScreenPlayerHls.renderQualityOptions(doc, container, hls2Tier);
    assert.deepEqual(container.children.map((b) => b.textContent), ['Tự động', '1080p', '4K (2160p)']);

    // OPT05 Case F: Verify remaining combinations (1080p-only, 4K+720p, 1080p+720p)
    ScreenPlayerHls.renderQualityOptions(doc, container, { currentLevel: 0, levels: [{ width: 1920, height: 1080 }] });
    assert.deepEqual(container.children.map((b) => b.textContent), ['1080p']);
    assert.equal(container.children[0].getAttribute('data-quality-single'), 'true');

    ScreenPlayerHls.renderQualityOptions(doc, container, {
        currentLevel: -1,
        levels: [{ width: 1280, height: 720 }, { width: 3840, height: 2160 }]
    });
    assert.deepEqual(container.children.map((b) => b.textContent), ['Tự động', '720p', '4K (2160p)']);

    ScreenPlayerHls.renderQualityOptions(doc, container, {
        currentLevel: -1,
        levels: [{ width: 1280, height: 720 }, { width: 1920, height: 1080 }]
    });
    assert.deepEqual(container.children.map((b) => b.textContent), ['Tự động', '720p', '1080p']);
});

test('OPT05 Case F: unsupported codec or 4K-only decode error fails fast without retry loops and never claims nonexistent 1080p fallback', async () => {
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;

    let recoverCalls = 0;
    const { FakeHls } = buildMockHlsEnv((_ctx, _cfg, cb) => cb.onSuccess({ data: new Uint8Array([1]) }, { total: 1 }, _ctx, null));
    FakeHls.prototype.recoverMediaError = () => { recoverCalls += 1; };

    const res = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: null,
                subtitles: []
            })
        }),
        Hls: FakeHls
    });

    // Simulate 4K-only single-rendition multi-prefix package encountering unsupported H.264 Level 5.1 codec error
    res.hls.levels = [{ width: 3840, height: 2160, url: 'https://cdn.kiemlai.vn/objects/hls/renditions/r4k/playlist.m3u8' }];
    res.hls.emit('hlsManifestParsed');
    assert.deepEqual(elements.screenPlayerQualityOptions.children.map((b) => b.textContent), ['4K (2160p)']);

    res.hls.emit('hlsError', 'hlsError', {
        fatal: true,
        type: 'mediaError',
        details: 'bufferAddCodecError',
        reason: 'Codec avc1.640033 is not supported'
    });

    // Must fail fast with ZERO recoverMediaError retry loops
    assert.equal(recoverCalls, 0);
    assert.equal(res.hls.destroyed, true);
    assert.equal(errorCard.hidden, false);
    assert.match(errorMsg.textContent, /4K \(2160p\)/);
    assert.doesNotMatch(errorMsg.textContent, /1080p/);
});

test('HLS-only entry (blank data-video-src) displays clear unavailable error instead of bogus MP4 fallback on 404 or fatal HLS error', async () => {
    // 1. Config 404 on HLS-only entry
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;

    const res404 = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({ ok: false, status: 404, json: async () => ({}) })
    });
    assert.equal(res404.mode, 'HLS_UNAVAILABLE');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
    assert.equal(errorCard.hidden, false);
    assert.match(errorMsg.textContent, /chưa sẵn sàng phát/);
    assert.doesNotMatch(errorMsg.textContent, /\bHLS\b|\bMP4\b/);
    assert.equal(elements.screenWatchVideo.src || '', '');

    // 2. Fatal HLS error on HLS-only entry does NOT set nonexistent MP4 src
    const { doc: doc2, elements: el2 } = makeDoc();
    el2.screenPlayerWrap.setAttribute('data-video-src', '');
    const errCard2 = makeNode('div', 'screenPlayerError');
    errCard2.hidden = true;
    const errMsg2 = makeNode('p', 'screenPlayerErrorMessage');
    el2.screenPlayerError = errCard2;
    el2.screenPlayerErrorMessage = errMsg2;
    const { FakeHls } = buildMockHlsEnv((_ctx, _cfg, cb) => cb.onSuccess({ data: new Uint8Array([1]) }, { total: 1 }, _ctx, null));

    const resFatal = await ScreenPlayerHls.init(doc2, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: null,
                subtitles: []
            })
        }),
        Hls: FakeHls
    });
    assert.equal(resFatal.mode, 'HLS_JS');
    resFatal.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'mediaError' });
    assert.equal(resFatal.hls.destroyed, true);
    assert.equal(el2.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
    assert.equal(errCard2.hidden, false);
    assert.equal(el2.screenWatchVideo.src || '', '');
});

test('AUD-14: pinned self-hosted hls.js@1.5.18 URL, SRI integrity, shared script load promise, and zero external CDN fallback', async () => {
    assert.equal(ScreenPlayerHls.PINNED_HLS_JS_VERSION, '1.5.18');
    assert.equal(ScreenPlayerHls.PINNED_HLS_JS_URL, '/js/vendor/hls.js-1.5.18/hls.min.js');
    assert.doesNotMatch(ScreenPlayerHls.PINNED_HLS_JS_URL, /^https?:\/\//i);
    assert.match(ScreenPlayerHls.PINNED_HLS_JS_INTEGRITY, /^sha384-[A-Za-z0-9+/=]+$/);

    ScreenPlayerHls._resetHlsLoaderState();
    const { doc } = makeDoc();
    const appendedScripts = [];
    doc.head.appendChild = (el) => {
        el.parentNode = doc.head;
        appendedScripts.push(el);
    };
    doc.head.removeChild = (el) => {
        const idx = appendedScripts.indexOf(el);
        if (idx >= 0) appendedScripts.splice(idx, 1);
    };

    const prevWindow = globalThis.window;
    globalThis.window = { MediaSource: function () {} };
    try {
        // Concurrent calls share one single script tag/promise
        const p1 = ScreenPlayerHls.loadPinnedHlsLibraryIfNeeded(doc, {});
        const p2 = ScreenPlayerHls.loadPinnedHlsLibraryIfNeeded(doc, {});
        assert.equal(appendedScripts.length, 1);
        assert.equal(appendedScripts[0].src, '/js/vendor/hls.js-1.5.18/hls.min.js');
        assert.equal(appendedScripts[0].getAttribute('integrity'), ScreenPlayerHls.PINNED_HLS_JS_INTEGRITY);

        // Simulate script load error -> resets promise cleanly without external CDN fallback
        appendedScripts[0].onerror();
        const [r1, r2] = await Promise.all([p1, p2]);
        assert.equal(r1, null);
        assert.equal(r2, null);
        assert.equal(appendedScripts.length, 0);

        // Subsequent retry loads again and resolves window.Hls on success
        const FakeLoadedHls = function () {};
        const p3 = ScreenPlayerHls.loadPinnedHlsLibraryIfNeeded(doc, {});
        assert.equal(appendedScripts.length, 1);
        globalThis.window.Hls = FakeLoadedHls;
        appendedScripts[0].onload();
        assert.equal(await p3, FakeLoadedHls);
    } finally {
        ScreenPlayerHls._resetHlsLoaderState();
        globalThis.window = prevWindow;
    }
});

test('UIUX-HLS-VENDOR-INTEGRITY01: vendored hls.min.js raw bytes match PINNED_HLS_JS_INTEGRITY and .gitattributes prevents CRLF conversion', () => {
    const relativeStaticPath = ScreenPlayerHls.PINNED_HLS_JS_URL.replace(/^\/+/, '');
    const vendorFilePath = path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', ...relativeStaticPath.split('/'));
    assert.equal(fs.existsSync(vendorFilePath), true, `Expected vendored HLS asset at ${vendorFilePath}`);

    const rawBytes = fs.readFileSync(vendorFilePath);
    const actualSri = 'sha384-' + crypto.createHash('sha384').update(rawBytes).digest('base64');
    assert.equal(
        actualSri,
        ScreenPlayerHls.PINNED_HLS_JS_INTEGRITY,
        'Vendored hls.min.js raw bytes must match PINNED_HLS_JS_INTEGRITY (check Git autocrlf / CRLF conversion)'
    );
    assert.equal(
        rawBytes.includes(Buffer.from('\r\n')),
        false,
        'Vendored hls.min.js must not contain CRLF line endings'
    );

    const gitattributesPath = path.join(REPO_ROOT, '.gitattributes');
    assert.equal(fs.existsSync(gitattributesPath), true, '.gitattributes must exist at repository root');
    const gitattributesContent = fs.readFileSync(gitattributesPath, 'utf8');
    assert.match(
        gitattributesContent,
        /^\/src\/main\/resources\/static\/js\/vendor\/\*\*\s+(-text|binary|text\s+eol=lf)\s*$/m,
        '.gitattributes must prevent Git text/CRLF conversion for /src/main/resources/static/js/vendor/**'
    );
});

test('AUD-06A: bounded network/media recovery, budget reset on playback, 401/403 fail-closed, and manual retry teardown', async () => {
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;

    const scheduledTimers = [];
    const createdInstances = [];
    class RecoverableFakeHls {
        static isSupported() { return true; }
        static Events = {
            MANIFEST_PARSED: 'hlsManifestParsed',
            AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated',
            LEVEL_SWITCHED: 'hlsLevelSwitched',
            FRAG_BUFFERED: 'hlsFragBuffered',
            ERROR: 'hlsError'
        };
        static ErrorTypes = { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
        constructor() {
            this.handlers = {};
            this.levels = [{ width: 1280, height: 720 }, { width: 1920, height: 1080 }];
            this.audioTracks = [{ name: 'Gốc', lang: 'zh', url: 'https://cdn.kiemlai.vn/orig/playlist.m3u8' }];
            this.currentLevel = 1;
            this.autoLevelEnabled = true;
            this.startLoadCalls = 0;
            this.recoverMediaCalls = 0;
            this.swapAudioCodecCalls = 0;
            this.destroyed = false;
            createdInstances.push(this);
        }
        loadSource(url) { this.loadedSource = url; }
        attachMedia() {}
        on(ev, fn) { (this.handlers[ev] = this.handlers[ev] || []).push(fn); }
        emit(ev, ...args) { (this.handlers[ev] || []).forEach(fn => fn(...args)); }
        startLoad() { this.startLoadCalls++; }
        recoverMediaError() { this.recoverMediaCalls++; }
        swapAudioCodec() { this.swapAudioCodecCalls++; }
        destroy() { this.destroyed = true; }
    }

    const res = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                sourceIdentity: 'hls:asset-abc:v1',
                tokenRenewalUrl: null,
                subtitles: []
            })
        }),
        Hls: RecoverableFakeHls,
        setTimeout: (fn) => { scheduledTimers.push(fn); return scheduledTimers.length; },
        clearTimeout: () => {}
    });

    assert.equal(res.mode, 'HLS_JS');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-progress-source-key'), 'hls:asset-abc:v1');

    // 1. Bounded network retries (2 retries via startLoad)
    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'networkError' });
    scheduledTimers.pop()();
    assert.equal(res.hls.startLoadCalls, 1);
    assert.equal(res.hls.destroyed, false);

    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'networkError' });
    scheduledTimers.pop()();
    assert.equal(res.hls.startLoadCalls, 2);
    assert.equal(res.hls.destroyed, false);

    // FRAG_BUFFERED resets recovery counters
    res.hls.emit('hlsFragBuffered');
    assert.deepEqual(res.getRecoveryStats(), { networkRetries: 0, mediaRetries: 0 });

    // 2. Bounded media retries: 1st recoverMediaError, 2nd swapAudioCodec + recoverMediaError, 3rd exhausts budget -> HLS_UNAVAILABLE
    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'mediaError' });
    assert.equal(res.hls.recoverMediaCalls, 1);
    assert.equal(res.hls.swapAudioCodecCalls, 0);

    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'mediaError' });
    assert.equal(res.hls.recoverMediaCalls, 2);
    assert.equal(res.hls.swapAudioCodecCalls, 1);

    res.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'mediaError' });
    assert.equal(res.hls.destroyed, true);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
    assert.equal(errorCard.hidden, false);
    assert.equal(elements.screenWatchVideo.src || '', '');

    // 3. Manual retry creates fresh Hls instance and restores position cleanly
    const retried = await res.retry({ resumePosition: 120, shouldPlay: false });
    assert.equal(retried.mode, 'HLS_JS');
    assert.equal(createdInstances.length, 2);
    assert.equal(createdInstances[0].destroyed, true);
    assert.equal(createdInstances[1].destroyed, false);

    // 4. 401/403 fatal network error fails closed immediately without retry loop
    retried.hls.emit('hlsError', 'hlsError', { fatal: true, type: 'networkError', response: { code: 403 } });
    assert.equal(retried.hls.startLoadCalls, 0);
    assert.equal(retried.hls.destroyed, true);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
});

test('AUD-06B: autoLevelEnabled + LEVEL_SWITCHED renders Tự động (1080p) accurately and deduplicates labels preserving highest bitrate index', () => {
    const { doc } = makeDoc();
    const container = makeNode('div', 'screenPlayerQualityOptions');
    const qualitySection = makeNode('div', 'screenPlayerQualitySection');
    const qualityState = { requestedManualLevel: -1 };
    const hls = {
        autoLevelEnabled: true,
        manualLevel: -1,
        currentLevel: 1,
        levels: [
            { width: 1280, height: 720, bitrate: 2000000 },
            { width: 1920, height: 1080, bitrate: 4000000 },
            { width: 1920, height: 1080, bitrate: 6000000 }, // duplicate 1080p higher bitrate -> index 2
            { width: 3840, height: 1608, bitrate: 15000000 }
        ]
    };

    ScreenPlayerHls.renderQualityOptions(doc, container, hls, qualityState, qualitySection);
    assert.equal(qualitySection.hidden, false);
    assert.deepEqual(
        container.children.map((b) => b.textContent),
        ['Tự động (1080p)', '720p', '1080p', '4K (2160p)']
    );
    assert.match(container.children[0].className, /is-active/);
    assert.equal(container.children[0].getAttribute('aria-checked'), 'true');
    assert.doesNotMatch(container.children[2].className, /is-active/);

    // ABR switches down to 720p while still in Auto mode
    hls.currentLevel = 0;
    ScreenPlayerHls.renderQualityOptions(doc, container, hls, qualityState, qualitySection);
    assert.equal(container.children[0].textContent, 'Tự động (720p)');
    assert.match(container.children[0].className, /is-active/);

    // Viewer selects 1080p manually -> targets highest-bitrate original index 2
    hls.autoLevelEnabled = false;
    hls.manualLevel = 2;
    container.children[2].click();
    assert.equal(hls.currentLevel, 2);
    assert.equal(container.children[0].textContent, 'Tự động');
    assert.doesNotMatch(container.children[0].className, /is-active/);
    assert.match(container.children[2].className, /is-active/);
    assert.equal(container.children[2].getAttribute('aria-checked'), 'true');

    // Viewer switches back to Auto
    hls.autoLevelEnabled = true;
    hls.manualLevel = -1;
    container.children[0].click();
    assert.equal(hls.currentLevel, -1);
    assert.match(container.children[0].className, /is-active/);
});

test('AUD-24B: Safari native HLS preserves playsinline, omits fake quality options, wires native audioTracks when present, and supports retry', async () => {
    const { doc, elements } = makeDoc();
    const qualitySection = makeNode('div', 'screenPlayerQualitySection');
    const audioSection = makeNode('div', 'screenPlayerAudioSection');
    elements.screenPlayerQualitySection = qualitySection;
    elements.screenPlayerAudioSection = audioSection;
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenWatchVideo.canPlayType = (mime) => mime === 'application/vnd.apple.mpegurl' ? 'probably' : '';
    elements.screenWatchVideo.audioTracks = [
        { label: 'Tiếng Trung (Gốc)', language: 'zh', enabled: true },
        { label: 'Tiếng Việt', language: 'vi', enabled: false }
    ];

    const res = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: null,
                subtitles: [{ languageCode: 'vi', displayLabel: 'Tiếng Việt', isDefault: true, url: '/media/assets/sub/content' }]
            })
        }),
        Hls: null
    });

    assert.equal(res.mode, 'NATIVE_HLS_SAFARI');
    assert.equal(elements.screenWatchVideo.playsInline, true);
    assert.equal(elements.screenWatchVideo.getAttribute('playsinline'), '');
    assert.equal(qualitySection.hidden, true);
    assert.equal(elements.screenPlayerQualityOptions.children.length, 0);
    assert.equal(audioSection.hidden, false);
    assert.equal(elements.screenPlayerAudioOptions.children.length, 2);

    // Switch native audio track
    elements.screenPlayerAudioOptions.children[1].click();
    assert.equal(elements.screenWatchVideo.audioTracks[0].enabled, false);
    assert.equal(elements.screenWatchVideo.audioTracks[1].enabled, true);

    // Native retry succeeds cleanly without hls.js
    const retried = await res.retry({ resumePosition: 45, shouldPlay: false });
    assert.equal(retried.mode, 'NATIVE_HLS_SAFARI');
    res.destroy();
});

test('AUD-24C: destroy during in-flight config fetch prevents stale Hls attachment and aborts fetch', async () => {
    const { doc } = makeDoc();
    let resolveFetch;
    let aborted = false;
    let hlsConstructed = 0;

    class GuardedFakeHls {
        static isSupported() { return true; }
        constructor() { hlsConstructed++; }
        loadSource() {}
        attachMedia() {}
        on() {}
        destroy() {}
    }

    const initPromise = ScreenPlayerHls.init(doc, {
        fetch: (_url, opts) => new Promise((resolve) => {
            if (opts && opts.signal) {
                opts.signal.addEventListener('abort', () => { aborted = true; });
            }
            resolveFetch = resolve;
        }),
        Hls: GuardedFakeHls
    });

    // Destroy immediately while fetch is still pending
    doc.getElementById('screenWatchVideo')._screenPlayerHlsController.destroy();
    assert.equal(aborted, true);

    resolveFetch({
        ok: true,
        status: 200,
        json: async () => ({
            enabled: true,
            manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
            subtitles: []
        })
    });

    const result = await initPromise;
    assert.equal(result.mode, 'STALE');
    assert.equal(hlsConstructed, 0);
});

test('CP02-R1: retry preserves position on same identity with changed transient URL, but discards old position on incompatible asset/version replacement and blocks late stale callbacks', async () => {
    const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    elements.screenPlayerWrap.setAttribute('data-progress-source-key', 'hls:asset-1:v1');
    elements.screenPlayerWrap.setAttribute('data-duration-seconds', '1800');
    elements.screenWatchVideo.duration = 1800;
    elements.screenWatchVideo.readyState = 2;

    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    const retryBtn = makeNode('button', 'screenPlayerRetryBtn');
    errorCard.appendChild(errorMsg);
    errorCard.appendChild(retryBtn);
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;
    elements.screenPlayerRetryBtn = retryBtn;

    // Minimal querySelector support on doc & errorCard so ScreenPlayer.init attaches cleanly
    const origQuery = doc.querySelector.bind(doc);
    doc.querySelector = (sel) => {
        if (sel === '.screen-watch-video' || sel === 'video') return elements.screenWatchVideo;
        if (sel === '#screenPlayerError') return errorCard;
        if (sel === '#screenPlayerWrap') return elements.screenPlayerWrap;
        return origQuery(sel);
    };
    errorCard.querySelector = (sel) => {
        if (sel === '#screenPlayerErrorMessage') return errorMsg;
        if (sel === '#screenPlayerRetryBtn') return retryBtn;
        return null;
    };

    const hlsInstances = [];
    class IdentityTestHls {
        static isSupported() { return true; }
        static Events = {
            MANIFEST_PARSED: 'hlsManifestParsed',
            AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated',
            LEVEL_SWITCHED: 'hlsLevelSwitched',
            ERROR: 'hlsError'
        };
        constructor() {
            this.handlers = {};
            this.levels = [{ width: 1920, height: 1080 }];
            this.audioTracks = [];
            this.currentLevel = 0;
            this.autoLevelEnabled = true;
            this.destroyed = false;
            hlsInstances.push(this);
        }
        loadSource(url) { this.loadedSource = url; }
        attachMedia() {}
        on(ev, fn) { (this.handlers[ev] = this.handlers[ev] || []).push(fn); }
        emit(ev, ...args) { (this.handlers[ev] || []).forEach(fn => fn(...args)); }
        destroy() { this.destroyed = true; }
    }

    let currentConfig = {
        enabled: true,
        manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?sig=initial`,
        sourceIdentity: 'hls:asset-1:v1',
        tokenRenewalUrl: null,
        subtitles: []
    };

    const playerCtrl = ScreenPlayer.init(doc, { storage: null });
    const hlsRes = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({ ok: true, status: 200, json: async () => currentConfig }),
        Hls: IdentityTestHls
    });
    assert.equal(hlsRes.mode, 'HLS_JS');

    // Play to 240s on hls:asset-1:v1
    playerCtrl.seekTo(240);
    assert.equal(elements.screenWatchVideo.currentTime, 240);

    // 1. Retry with SAME sourceIdentity ('hls:asset-1:v1') but changed transient manifest URL -> MUST preserve 240s!
    currentConfig = {
        enabled: true,
        manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?sig=refreshed-token`,
        sourceIdentity: 'hls:asset-1:v1',
        tokenRenewalUrl: null,
        subtitles: []
    };
    const retrySame = await hlsRes.retry({ resumePosition: 240, sourceKey: 'hls:asset-1:v1', shouldPlay: false });
    assert.equal(retrySame.mode, 'HLS_JS');
    elements.screenWatchVideo.currentTime = 0; // simulate freshly attached MSE before MANIFEST_PARSED
    retrySame.hls.emit('hlsManifestParsed');
    assert.equal(elements.screenWatchVideo.currentTime, 240);

    // 2. Retry when backend returns INCOMPATIBLE replaced version ('hls:asset-1:v2') -> MUST NOT apply old 240s!
    const oldInstance = retrySame.hls;
    currentConfig = {
        enabled: true,
        manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?sig=v2`,
        sourceIdentity: 'hls:asset-1:v2',
        tokenRenewalUrl: null,
        subtitles: []
    };
    const retryReplaced = await hlsRes.retry({ resumePosition: 240, sourceKey: 'hls:asset-1:v1', shouldPlay: false });
    assert.equal(retryReplaced.mode, 'HLS_JS');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-progress-source-key'), 'hls:asset-1:v2');
    assert.equal(elements.screenWatchVideo.currentTime, 0);

    // Emitting MANIFEST_PARSED on new replacement video keeps currentTime at 0 (never transfers 240s)
    retryReplaced.hls.emit('hlsManifestParsed');
    assert.equal(elements.screenWatchVideo.currentTime, 0);

    // 3. Late asynchronous MANIFEST_PARSED emitted on superseded old Hls instance cannot seek replacement video
    oldInstance.emit('hlsManifestParsed');
    assert.equal(elements.screenWatchVideo.currentTime, 0);

    playerCtrl.destroy();
});

test('AUD-16B: SSR hybrid bootstrap skips initial /hybrid-playback-config fetch while retry still fetches fresh config', async () => {
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    elements.screenPlayerWrap.setAttribute('data-hybrid-bootstrap', 'true');
    elements.screenPlayerWrap.setAttribute('data-hybrid-manifest-url', `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`);
    elements.screenPlayerWrap.setAttribute('data-progress-source-key', 'hls:asset-boot:v1');

    const loadedUrls = [];
    class BootstrapHls {
        static isSupported() { return true; }
        static Events = {
            MANIFEST_PARSED: 'hlsManifestParsed',
            ERROR: 'hlsError',
            AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated',
            AUDIO_TRACK_SWITCHED: 'hlsAudioTrackSwitched',
            LEVEL_SWITCHED: 'hlsLevelSwitched'
        };
        static ErrorTypes = { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
        constructor() {
            this.listeners = new Map();
            this.levels = [];
            this.audioTracks = [];
            this.currentLevel = -1;
            this.autoLevelEnabled = true;
        }
        on(ev, fn) { this.listeners.set(ev, fn); }
        loadSource(url) { loadedUrls.push(url); }
        attachMedia() {}
        destroy() {}
    }

    let configFetches = 0;
    const hlsRes = await ScreenPlayerHls.init(doc, {
        fetch: async (url) => {
            if (String(url).includes('/hybrid-playback-config')) {
                configFetches += 1;
            }
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    enabled: true,
                    manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?retry=1`,
                    sourceIdentity: 'hls:asset-boot:v2',
                    tokenRenewalUrl: null,
                    subtitles: []
                })
            };
        },
        Hls: BootstrapHls
    });

    // Initial page load MUST use SSR bootstrap manifest URL pinned with expectedSource and ZERO /hybrid-playback-config fetch!
    assert.equal(hlsRes.mode, 'HLS_JS');
    assert.equal(configFetches, 0);
    assert.equal(loadedUrls.length, 1);
    assert.equal(
        loadedUrls[0],
        `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?expectedSource=hls%3Aasset-boot%3Av1`
    );

    // Explicit retry MUST still fetch fresh /hybrid-playback-config (preserves CP02-R1 source identity check)
    const retryRes = await hlsRes.retry({ resumePosition: 45, sourceKey: 'hls:asset-boot:v1', shouldPlay: false });
    assert.equal(retryRes.mode, 'HLS_JS');
    assert.equal(configFetches, 1);
    assert.equal(loadedUrls.length, 2);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-progress-source-key'), 'hls:asset-boot:v2');
});

test('CP03-R2: stale SSR bootstrap receiving HTTP 409 discards stale resume/seek and refreshes authoritative config once (hls.js)', async () => {
    const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    elements.screenPlayerWrap.setAttribute('data-hybrid-bootstrap', 'true');
    elements.screenPlayerWrap.setAttribute(
        'data-hybrid-manifest-url',
        `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?expectedSource=hls%3Aasset-old%3Av1`
    );
    elements.screenPlayerWrap.setAttribute('data-progress-source-key', 'hls:asset-old:v1');
    elements.screenPlayerWrap.setAttribute('data-duration-seconds', '1800');
    elements.screenWatchVideo.duration = 1800;
    elements.screenWatchVideo.readyState = 2;
    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    const retryBtn = makeNode('button', 'screenPlayerRetryBtn');
    errorCard.appendChild(errorMsg);
    errorCard.appendChild(retryBtn);
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;
    elements.screenPlayerRetryBtn = retryBtn;
    const origQuery = doc.querySelector.bind(doc);
    doc.querySelector = (sel) => {
        if (sel === '.screen-watch-video' || sel === 'video') return elements.screenWatchVideo;
        if (sel === '#screenPlayerError') return errorCard;
        if (sel === '#screenPlayerWrap') return elements.screenPlayerWrap;
        return origQuery(sel);
    };
    errorCard.querySelector = (sel) => {
        if (sel === '#screenPlayerErrorMessage') return errorMsg;
        if (sel === '#screenPlayerRetryBtn') return retryBtn;
        return null;
    };

    const instances = [];
    class ConflictTestHls {
        static isSupported() { return true; }
        static Events = {
            MANIFEST_PARSED: 'hlsManifestParsed',
            ERROR: 'hlsError',
            AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated',
            LEVEL_SWITCHED: 'hlsLevelSwitched'
        };
        static ErrorTypes = { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
        constructor() {
            this.handlers = {};
            this.levels = [{ width: 1920, height: 1080 }];
            this.audioTracks = [];
            this.currentLevel = 0;
            this.autoLevelEnabled = true;
            this.destroyed = false;
            instances.push(this);
        }
        loadSource(url) { this.loadedSource = url; }
        attachMedia() {}
        on(ev, fn) { (this.handlers[ev] = this.handlers[ev] || []).push(fn); }
        emit(ev, ...args) { (this.handlers[ev] || []).forEach(fn => fn(...args)); }
        destroy() { this.destroyed = true; }
    }

    let configFetches = 0;
    const playerCtrl = ScreenPlayer.init(doc, { storage: null });
    elements.screenWatchVideo.currentTime = 185; // simulate stale resume position

    const initRes = await ScreenPlayerHls.init(doc, {
        fetch: async (url) => {
            if (String(url).includes('/hybrid-playback-config')) {
                configFetches += 1;
            }
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    enabled: true,
                    manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                    sourceIdentity: 'hls:asset-new:v2',
                    tokenRenewalUrl: null,
                    subtitles: [
                        { subtitleId: 'sub-new', languageCode: 'vi', displayLabel: 'Tiếng Việt Mới', isDefault: true, url: '/media/assets/sub-new/content' }
                    ]
                })
            };
        },
        Hls: ConflictTestHls
    });

    assert.equal(initRes.mode, 'HLS_JS');
    assert.equal(configFetches, 0);
    assert.equal(instances.length, 1);
    assert.match(instances[0].loadedSource, /expectedSource=hls%3Aasset-old%3Av1/);

    // Server rejects stale expectedSource with HTTP 409 Conflict!
    instances[0].emit('hlsError', 'hlsError', {
        type: 'networkError',
        details: 'manifestLoadError',
        fatal: true,
        response: { code: 409 },
        context: { url: instances[0].loadedSource }
    });

    // Wait microtasks for async startSession refresh
    await new Promise(resolve => setTimeout(resolve, 20));

    assert.equal(configFetches, 1);
    assert.equal(instances.length, 2);
    assert.equal(instances[0].destroyed, true);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-hybrid-bootstrap'), 'false');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-progress-source-key'), 'hls:asset-new:v2');
    assert.equal(elements.screenWatchVideo.currentTime, 0);
    assert.match(instances[1].loadedSource, /expectedSource=hls%3Aasset-new%3Av2/);

    // Late MANIFEST_PARSED from destroyed stale instance cannot restore old 185s
    instances[0].emit('hlsManifestParsed');
    assert.equal(elements.screenWatchVideo.currentTime, 0);

    // Bounded: a second 409 on the refreshed session does NOT loop infinitely
    instances[1].emit('hlsError', 'hlsError', {
        type: 'networkError',
        details: 'manifestLoadError',
        fatal: true,
        response: { code: 409 },
        context: { url: instances[1].loadedSource }
    });
    await new Promise(resolve => setTimeout(resolve, 20));
    assert.equal(configFetches, 1);

    playerCtrl.destroy();
});

test('CP03-R2: stale SSR bootstrap receiving HTTP 409 fails closed to HLS_UNAVAILABLE when entry became unavailable (404)', async () => {
    const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    elements.screenPlayerWrap.setAttribute('data-hybrid-bootstrap', 'true');
    elements.screenPlayerWrap.setAttribute(
        'data-hybrid-manifest-url',
        `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?expectedSource=hls%3Aasset-old%3Av1`
    );
    elements.screenPlayerWrap.setAttribute('data-progress-source-key', 'hls:asset-old:v1');
    elements.screenPlayerWrap.setAttribute('data-duration-seconds', '1800');
    elements.screenWatchVideo.duration = 1800;
    elements.screenWatchVideo.readyState = 2;
    const errorCard = makeNode('div', 'screenPlayerError');
    errorCard.hidden = true;
    const errorMsg = makeNode('p', 'screenPlayerErrorMessage');
    const retryBtn = makeNode('button', 'screenPlayerRetryBtn');
    errorCard.appendChild(errorMsg);
    errorCard.appendChild(retryBtn);
    elements.screenPlayerError = errorCard;
    elements.screenPlayerErrorMessage = errorMsg;
    elements.screenPlayerRetryBtn = retryBtn;
    const origQuery = doc.querySelector.bind(doc);
    doc.querySelector = (sel) => {
        if (sel === '.screen-watch-video' || sel === 'video') return elements.screenWatchVideo;
        if (sel === '#screenPlayerError') return errorCard;
        if (sel === '#screenPlayerWrap') return elements.screenPlayerWrap;
        return origQuery(sel);
    };
    errorCard.querySelector = (sel) => {
        if (sel === '#screenPlayerErrorMessage') return errorMsg;
        if (sel === '#screenPlayerRetryBtn') return retryBtn;
        return null;
    };

    const instances = [];
    class UnavailableHls {
        static isSupported() { return true; }
        static Events = { MANIFEST_PARSED: 'hlsManifestParsed', ERROR: 'hlsError' };
        static ErrorTypes = { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
        constructor() { this.handlers = {}; instances.push(this); }
        loadSource(url) { this.loadedSource = url; }
        attachMedia() {}
        on(ev, fn) { (this.handlers[ev] = this.handlers[ev] || []).push(fn); }
        emit(ev, ...args) { (this.handlers[ev] || []).forEach(fn => fn(...args)); }
        destroy() {}
    }

    let configFetches = 0;
    const initRes = await ScreenPlayerHls.init(doc, {
        fetch: async () => {
            configFetches += 1;
            return { ok: false, status: 404 };
        },
        Hls: UnavailableHls
    });

    assert.equal(initRes.mode, 'HLS_JS');
    instances[0].emit('hlsError', 'hlsError', {
        type: 'networkError',
        details: 'manifestLoadError',
        fatal: true,
        response: { code: 409 },
        context: { url: instances[0].loadedSource }
    });
    await new Promise(resolve => setTimeout(resolve, 20));

    assert.equal(configFetches, 1);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
});

test('CP03-R2: Safari native HLS stale SSR bootstrap refreshes authoritative config on manifest error', async () => {
    const { doc, elements } = makeDoc();
    elements.screenPlayerWrap.setAttribute('data-video-src', '');
    elements.screenPlayerWrap.setAttribute('data-hls-only', 'true');
    elements.screenPlayerWrap.setAttribute('data-hybrid-bootstrap', 'true');
    elements.screenPlayerWrap.setAttribute(
        'data-hybrid-manifest-url',
        `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8?expectedSource=hls%3Aasset-safari%3Av1`
    );
    elements.screenPlayerWrap.setAttribute('data-progress-source-key', 'hls:asset-safari:v1');
    elements.screenWatchVideo.canPlayType = (mime) => mime === 'application/vnd.apple.mpegurl' ? 'maybe' : '';

    let configFetches = 0;
    const initRes = await ScreenPlayerHls.init(doc, {
        fetch: async () => {
            configFetches += 1;
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    enabled: true,
                    manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                    sourceIdentity: 'hls:asset-safari:v2',
                    tokenRenewalUrl: null,
                    subtitles: []
                })
            };
        },
        Hls: null
    });

    assert.equal(initRes.mode, 'NATIVE_HLS_SAFARI');
    assert.equal(configFetches, 0);
    assert.match(elements.screenWatchVideo.src, /expectedSource=hls%3Aasset-safari%3Av1/);

    // Simulate HTTP 409 causing native <video> error event
    elements.screenWatchVideo.dispatchEvent({ type: 'error' });
    await new Promise(resolve => setTimeout(resolve, 20));

    assert.equal(configFetches, 1);
    assert.equal(elements.screenPlayerWrap.getAttribute('data-progress-source-key'), 'hls:asset-safari:v2');
    assert.match(elements.screenWatchVideo.src, /expectedSource=hls%3Aasset-safari%3Av2/);
});

test('IMP-07: canonical HLS-only disables MP4 fallback even when stale data-video-src is present and cleans up cleanly on destroy', async () => {
    const { doc, elements } = makeDoc();
    const subSection = makeNode('div', 'screenPlayerSubtitleSettings');
    subSection.hidden = true;
    const subOptions = makeNode('div', 'screenPlayerSubtitleOptions');
    const origGetById = doc.getElementById;
    doc.getElementById = (id) => {
        if (id === 'screenPlayerSubtitleSettings') return subSection;
        if (id === 'screenPlayerSubtitleOptions') return subOptions;
        return origGetById(id);
    };
    elements.screenPlayerWrap.setAttribute('data-video-src', '/media/assets/mp4-1/content');

    const initRes = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({ enabled: false })
        }),
        Hls: null
    });

    assert.equal(initRes.mode, 'HLS_UNAVAILABLE');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'HLS_UNAVAILABLE');
    assert.equal(ScreenPlayerHls.hasMp4Fallback(elements.screenPlayerWrap), false);
    initRes.destroy();
});

test('FIX02 (F-15): Safari native HLS plays publicOnly=true manifest when mixed public+private audio exists, and fails closed when private-only', async () => {
    // 1. Mixed public + entitled private audio on iOS Safari -> uses publicOnly=true (never locked out, never exposes private audio)
    const mixed = makeDoc();
    mixed.elements.screenWatchVideo.canPlayType = (mime) => mime === 'application/vnd.apple.mpegurl' ? 'maybe' : '';
    const mixedRes = await ScreenPlayerHls.init(mixed.doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: `/api/screen/entries/${ENTRY_ID}/audio-token`,
                hasPublicAudio: true,
                sourceIdentity: 'hls:asset-mixed:v1',
                subtitles: []
            })
        }),
        Hls: null
    });
    assert.equal(mixedRes.mode, 'NATIVE_HLS_SAFARI');
    assert.match(mixed.elements.screenWatchVideo.src, /publicOnly=true/);
    mixedRes.destroy();

    // 2. Private-audio-only on iOS Safari -> still fails closed to HLS_UNAVAILABLE
    const privOnly = makeDoc();
    privOnly.elements.screenWatchVideo.canPlayType = (mime) => mime === 'application/vnd.apple.mpegurl' ? 'maybe' : '';
    const privRes = await ScreenPlayerHls.init(privOnly.doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                enabled: true,
                manifestUrl: `/api/screen/entries/${ENTRY_ID}/playback-manifest.m3u8`,
                tokenRenewalUrl: `/api/screen/entries/${ENTRY_ID}/audio-token`,
                hasPublicAudio: false,
                sourceIdentity: 'hls:asset-priv:v1',
                subtitles: []
            })
        }),
        Hls: null
    });
    assert.equal(privRes.mode, 'HLS_UNAVAILABLE');
    privRes.destroy();
});
