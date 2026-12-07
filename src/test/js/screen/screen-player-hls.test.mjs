import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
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

test('dormant 404 or missing hls.js library preserves progressive MP4 fallback', async () => {
    const { doc, elements } = makeDoc();
    const r404 = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({ ok: false, status: 404 }),
        Hls: null
    });
    assert.equal(r404.mode, 'MP4_FALLBACK');
    assert.equal(elements.screenPlayerHybridSettings.hidden, true);

    const rNoLib = await ScreenPlayerHls.init(doc, {
        fetch: async () => ({
            ok: true,
            status: 200,
            json: async () => ({ enabled: true, manifestUrl: '/api/screen/entries/' + ENTRY_ID + '/playback-manifest.m3u8', subtitles: [] })
        }),
        Hls: null
    });
    assert.equal(rNoLib.mode, 'MP4_FALLBACK');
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

    // Entitled private session on Safari native restricts unsupported private loader renewal -> preserves MP4 fallback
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
    assert.equal(resPriv.mode, 'MP4_FALLBACK');
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'MP4_FALLBACK');
});

test('fatal HLS error falls back to progressive MP4 preserving currentTime and distinct playback mode attribute', async () => {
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
    assert.equal(elements.screenPlayerWrap.getAttribute('data-playback-mode'), 'MP4_FALLBACK_AFTER_HLS_ERROR');
    assert.equal(elements.screenWatchVideo.src, '/media/assets/fallback/content');
    assert.equal(elements.screenWatchVideo.currentTime, 88.25);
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
    assert.equal(subContainer.children.length, 3); // Tắt + Tiếng Việt + English
    assert.equal(subContainer.children[0].textContent, 'Tắt');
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

    // 720p-only source shows only Tự động + 720p (no 4K/1080p/480p/360p)
    const hls720 = { currentLevel: -1, levels: [{ width: 1280, height: 720 }] };
    ScreenPlayerHls.renderQualityOptions(doc, container, hls720);
    assert.deepEqual(container.children.map((b) => b.textContent), ['Tự động', '720p']);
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
    assert.match(errorMsg.textContent, /HLS/);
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
