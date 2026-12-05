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
        static Events = { MANIFEST_PARSED: 'hlsManifestParsed', AUDIO_TRACKS_UPDATED: 'hlsAudioTracksUpdated' };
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
        emit(ev) { (this.handlers[ev] || []).forEach(fn => fn()); }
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
});
