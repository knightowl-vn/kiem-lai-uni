import test from 'node:test';
import assert from 'node:assert/strict';
import { handlePrivateHlsRequest } from './worker.js';

const TEXT_ENCODER = new TextEncoder();

function toBase64Url(bytes) {
    let bin = '';
    for (let i = 0; i < bytes.length; i++) {
        bin += String.fromCharCode(bytes[i]);
    }
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

async function signPayload(payloadObj, secret) {
    const payloadJson = JSON.stringify(payloadObj);
    const payloadB64 = toBase64Url(TEXT_ENCODER.encode(payloadJson));
    const key = await crypto.subtle.importKey(
        'raw',
        TEXT_ENCODER.encode(secret),
        { name: 'HMAC', hash: 'SHA-256' },
        false,
        ['sign']
    );
    const sigBuf = await crypto.subtle.sign('HMAC', key, TEXT_ENCODER.encode(payloadB64));
    const sigB64 = toBase64Url(new Uint8Array(sigBuf));
    return `${payloadB64}.${sigB64}`;
}

const ASSET_ID = '11111111-1111-4111-8111-111111111111';
const PKG_ID = '22222222-2222-4222-8222-222222222222';
const TRACK_ID = '33333333-3333-4333-8333-333333333333';
const ENTRY_ID = '44444444-4444-4444-8444-444444444444';
const VALID_PREFIX = `objects/hls/audio/${ASSET_ID}/v1/${PKG_ID}/`;
const SECRET_K1 = 'test-signing-secret-k1-0123456789abcdef';
const SECRET_K2 = 'test-signing-secret-k2-fedcba9876543210';
const NOW = 1760000100;

function kvRecord(revokedBeforeEpoch, seq = 1) {
    return JSON.stringify({ revokedBeforeEpoch, seq, updatedAt: NOW });
}

function createBaseEnv(overrides = {}) {
    const objects = new Map([
        [VALID_PREFIX + 'playlist.m3u8', TEXT_ENCODER.encode('#EXTM3U\n#EXT-X-VERSION:7\n')],
        [VALID_PREFIX + 'init_audio.mp4', TEXT_ENCODER.encode('0123456789ABCDEF')],
        [VALID_PREFIX + 'seg_00001.m4s', TEXT_ENCODER.encode('segment-zero-one-bytes')]
    ]);
    const kvStore = new Map([
        ['track:' + TRACK_ID, kvRecord(1, 1)],
        ['entry:' + ENTRY_ID, kvRecord(1, 1)]
    ]);
    let bucketGetCalls = 0;
    return {
        ALLOWED_ORIGINS: 'https://kiemlai.vn,https://staging.kiemlai.vn',
        HLS_TOKEN_KEYS_JSON: JSON.stringify({ k1: SECRET_K1, k2: SECRET_K2 }),
        NOW_SECONDS_OVERRIDE: NOW,
        HLS_REVOCATION_KV: {
            async get(key) {
                return kvStore.has(key) ? kvStore.get(key) : null;
            },
            _store: kvStore
        },
        PRIVATE_HLS_BUCKET: {
            getBucketGetCalls() { return bucketGetCalls; },
            async get(key, options) {
                bucketGetCalls++;
                const buf = objects.get(key);
                if (!buf) return null;
                if (options && options.range && typeof options.range.offset === 'number') {
                    const start = options.range.offset;
                    const len = Math.min(options.range.length ?? (buf.length - start), buf.length - start);
                    return {
                        size: buf.length,
                        range: { offset: start, length: len },
                        body: buf.slice(start, start + len)
                    };
                }
                return { size: buf.length, body: buf };
            }
        },
        ...overrides
    };
}

function validPayload(overrides = {}) {
    return {
        v: 1,
        kid: 'k1',
        sub: '55555555-5555-4555-8555-555555555555',
        eid: ENTRY_ID,
        tid: TRACK_ID,
        aid: ASSET_ID,
        pfx: VALID_PREFIX,
        rve: 2,
        iat: NOW - 10,
        exp: NOW + 120,
        jti: '66666666-6666-4666-8666-666666666666',
        ...overrides
    };
}

test('valid k1 and rotated k2 tokens serve playlist, init, and byte-range segments with private no-store CORS', async () => {
    const env = createBaseEnv();
    const tokenK1 = await signPayload(validPayload({ kid: 'k1' }), SECRET_K1);
    const reqPlaylist = new Request(`https://audio.kiemlai.vn/t/${tokenK1}/playlist.m3u8`, {
        headers: { Origin: 'https://kiemlai.vn' }
    });
    const res1 = await handlePrivateHlsRequest(reqPlaylist, env);
    assert.equal(res1.status, 200);
    assert.equal(res1.headers.get('Access-Control-Allow-Origin'), 'https://kiemlai.vn');
    assert.equal(res1.headers.get('Cache-Control'), 'private, no-store');
    assert.equal(res1.headers.get('Referrer-Policy'), 'no-referrer');
    assert.equal(res1.headers.get('Content-Type'), 'application/vnd.apple.mpegurl');
    assert.match(await res1.text(), /^#EXTM3U/);

    const tokenK2 = await signPayload(validPayload({ kid: 'k2' }), SECRET_K2);
    const reqRange = new Request(`https://audio.kiemlai.vn/t/${tokenK2}/init_audio.mp4`, {
        headers: { Origin: 'https://staging.kiemlai.vn', Range: 'bytes=0-3' }
    });
    const res2 = await handlePrivateHlsRequest(reqRange, env);
    assert.equal(res2.status, 206);
    assert.equal(res2.headers.get('Content-Range'), 'bytes 0-3/16');
    assert.equal(await res2.text(), '0123');
});

test('tampered, expired, unknown-kid, or wrong-secret tokens return 401 before R2 read', async () => {
    const env = createBaseEnv();
    const validTok = await signPayload(validPayload(), SECRET_K1);
    const tampered = validTok.slice(0, -1) + (validTok.endsWith('A') ? 'B' : 'A');
    const rTampered = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${tampered}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(rTampered.status, 401);
    assert.equal(rTampered.headers.get('Access-Control-Allow-Origin'), 'https://kiemlai.vn');
    assert.equal(rTampered.headers.get('Cache-Control'), 'private, no-store');

    const expiredTok = await signPayload(validPayload({ iat: NOW - 200, exp: NOW - 1 }), SECRET_K1);
    const rExpired = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${expiredTok}/playlist.m3u8`),
        env
    );
    assert.equal(rExpired.status, 401);

    const unknownKidTok = await signPayload(validPayload({ kid: 'k99' }), SECRET_K1);
    const rUnknown = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${unknownKidTok}/playlist.m3u8`),
        env
    );
    assert.equal(rUnknown.status, 401);
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);
});

test('rejects path traversal, encoded slashes, disallowed CORS origin, and disallowed extensions', async () => {
    const env = createBaseEnv();
    const tok = await signPayload(validPayload(), SECRET_K1);

    for (const badPath of [
        `/t/${tok}/../secret.m3u8`,
        `/t/${tok}/sub%2fseg_00001.m4s`,
        `/t/${tok}/..%5cseg_00001.m4s`,
        `/t/${tok}//playlist.m3u8`,
        `/t/${tok}/notes.txt`
    ]) {
        const res = await handlePrivateHlsRequest(new Request('https://audio.kiemlai.vn' + badPath), env);
        assert.equal(res.status, 400, `Expected 400 for ${badPath}`);
    }

    const badOriginRes = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${tok}/playlist.m3u8`, { headers: { Origin: 'https://evil.example' } }),
        env
    );
    assert.equal(badOriginRes.status, 403);
    assert.equal(badOriginRes.headers.get('Access-Control-Allow-Origin'), null);
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);
});

test('missing KV binding, missing track state, missing entry state, or corrupt KV state all fail closed BEFORE R2 read', async () => {
    const tok = await signPayload(validPayload({ rve: 2 }), SECRET_K1);
    const url = `https://audio.kiemlai.vn/t/${tok}/playlist.m3u8`;

    // 1. Missing KV binding
    const noKvEnv = createBaseEnv({ HLS_REVOCATION_KV: undefined });
    const rNoKv = await handlePrivateHlsRequest(new Request(url), noKvEnv);
    assert.equal(rNoKv.status, 403);
    assert.equal(noKvEnv.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    // 2. Missing track:<tid> key (uninitialized KV must NOT authorize epoch 1!)
    const missingTrackEnv = createBaseEnv();
    missingTrackEnv.HLS_REVOCATION_KV._store.delete('track:' + TRACK_ID);
    const rMissingTrack = await handlePrivateHlsRequest(new Request(url), missingTrackEnv);
    assert.equal(rMissingTrack.status, 403);
    assert.equal((await rMissingTrack.json()).error, 'REVOCATION_STATE_UNINITIALIZED');
    assert.equal(missingTrackEnv.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    // 3. Missing entry:<eid> key
    const missingEntryEnv = createBaseEnv();
    missingEntryEnv.HLS_REVOCATION_KV._store.delete('entry:' + ENTRY_ID);
    const rMissingEntry = await handlePrivateHlsRequest(new Request(url), missingEntryEnv);
    assert.equal(rMissingEntry.status, 403);
    assert.equal((await rMissingEntry.json()).error, 'REVOCATION_STATE_UNINITIALIZED');
    assert.equal(missingEntryEnv.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    // 4. Corrupt / zero-epoch / non-JSON values
    for (const badVal of ['not-json', JSON.stringify({ revokedBeforeEpoch: 0, seq: 1 }), JSON.stringify({ revokedBeforeEpoch: 1 })]) {
        const badKvEnv = createBaseEnv();
        badKvEnv.HLS_REVOCATION_KV._store.set('track:' + TRACK_ID, badVal);
        const res = await handlePrivateHlsRequest(new Request(url), badKvEnv);
        assert.equal(res.status, 403);
        assert.equal(badKvEnv.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);
    }

    // 5. KV read failure throws -> 403 before R2 read
    const brokenKvEnv = createBaseEnv({
        HLS_REVOCATION_KV: {
            async get() { throw new Error('KV timeout'); }
        }
    });
    const rBroken = await handlePrivateHlsRequest(new Request(url), brokenKvEnv);
    assert.equal(rBroken.status, 403);
    assert.equal(brokenKvEnv.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);
});

test('track or entry revocation bumps reject outdated tokens and allow fresh epoch tokens', async () => {
    const env = createBaseEnv();
    env.HLS_REVOCATION_KV._store.set('track:' + TRACK_ID, kvRecord(3, 2));
    const staleEpochTok = await signPayload(validPayload({ rve: 2 }), SECRET_K1);
    const freshEpochTok = await signPayload(validPayload({ rve: 3 }), SECRET_K1);

    const rStale = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${staleEpochTok}/playlist.m3u8`),
        env
    );
    assert.equal(rStale.status, 403);
    assert.equal((await rStale.json()).error, 'TOKEN_REVOKED');
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    const rFresh = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${freshEpochTok}/playlist.m3u8`),
        env
    );
    assert.equal(rFresh.status, 200);

    // Entry-level revocation supersedes track epoch cleanly
    env.HLS_REVOCATION_KV._store.set('entry:' + ENTRY_ID, kvRecord(4, 2));
    const rEntryRevoked = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${freshEpochTok}/playlist.m3u8`),
        env
    );
    assert.equal(rEntryRevoked.status, 403);
    assert.equal((await rEntryRevoked.json()).error, 'TOKEN_REVOKED');
});

test('conservatively disables Cache API writes even if caches.default is present and would fail/reject', async () => {
    let cacheMatchCalls = 0;
    let cachePutCalls = 0;
    const prevCaches = globalThis.caches;
    globalThis.caches = {
        default: {
            async match() { cacheMatchCalls++; return null; },
            async put() { cachePutCalls++; throw new Error('Simulated Cache.put rejection'); }
        }
    };
    try {
        const env = createBaseEnv();
        const tok = await signPayload(validPayload(), SECRET_K1);
        const res = await handlePrivateHlsRequest(
            new Request(`https://audio.kiemlai.vn/t/${tok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
            env
        );
        assert.equal(res.status, 200);
        assert.equal(res.headers.get('Cache-Control'), 'private, no-store');
        assert.equal(cacheMatchCalls, 0);
        assert.equal(cachePutCalls, 0);
    } finally {
        if (prevCaches === undefined) {
            delete globalThis.caches;
        } else {
            globalThis.caches = prevCaches;
        }
    }
});

test('rejects mismatched aid vs pfx, unsupported methods, and handles OPTIONS/HEAD cleanly', async () => {
    const env = createBaseEnv();
    const otherAssetId = '99999999-9999-4999-8999-999999999999';
    const mismatchedTok = await signPayload(validPayload({ aid: otherAssetId }), SECRET_K1);

    const resMismatch = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${mismatchedTok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resMismatch.status, 401);
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    // OPTIONS preflight allowed origin
    const resOptsOk = await handlePrivateHlsRequest(
        new Request('https://audio.kiemlai.vn/t/any/playlist.m3u8', {
            method: 'OPTIONS',
            headers: { Origin: 'https://kiemlai.vn' }
        }),
        env
    );
    assert.equal(resOptsOk.status, 204);
    assert.equal(resOptsOk.headers.get('Access-Control-Allow-Origin'), 'https://kiemlai.vn');
    assert.match(resOptsOk.headers.get('Access-Control-Expose-Headers'), /Content-Range/);

    // OPTIONS preflight disallowed origin
    const resOptsDenied = await handlePrivateHlsRequest(
        new Request('https://audio.kiemlai.vn/t/any/playlist.m3u8', {
            method: 'OPTIONS',
            headers: { Origin: 'https://attacker.example' }
        }),
        env
    );
    assert.equal(resOptsDenied.status, 403);

    // POST / DELETE rejected with 405 before R2 read
    const validTok = await signPayload(validPayload(), SECRET_K1);
    for (const method of ['POST', 'PUT', 'DELETE']) {
        const resMethod = await handlePrivateHlsRequest(
            new Request(`https://audio.kiemlai.vn/t/${validTok}/playlist.m3u8`, { method }),
            env
        );
        assert.equal(resMethod.status, 405);
    }
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), 0);

    // HEAD request returns 200 with Content-Length and empty body
    const resHead = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${validTok}/playlist.m3u8`, {
            method: 'HEAD',
            headers: { Origin: 'https://kiemlai.vn' }
        }),
        env
    );
    assert.equal(resHead.status, 200);
    assert.equal(await resHead.text(), '');
    assert.ok(Number(resHead.headers.get('Content-Length')) > 0);
});

test('CP06-C: supports V2 compact private audio prefix (hls/a/<22-char>/) with full HMAC + KV revocation checks', async () => {
    const invalidV2Prefix = 'hls/a/0123456789ABCDEFabcdef/';
    const validV2Prefix = 'hls/a/AAAAAAAAAAAAAAAAAAAAAQ/';
    const v2Objects = new Map([
        [validV2Prefix + 'playlist.m3u8', TEXT_ENCODER.encode('#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MAP:URI="init.mp4"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXT-X-ENDLIST\n')],
        [validV2Prefix + 'seg_00001.m4s', new Uint8Array([0x00, 0x00, 0x00, 0x18, 0x73, 0x74, 0x79, 0x70, 0x6d, 0x73, 0x64, 0x68])]
    ]);
    let v2BucketGets = 0;
    const env = createBaseEnv({
        PRIVATE_HLS_BUCKET: {
            getBucketGetCalls() { return v2BucketGets; },
            async get(key) {
                v2BucketGets++;
                const buf = v2Objects.get(key);
                if (!buf) return null;
                return { size: buf.length, body: buf };
            }
        }
    });

    // 1. Valid V2 token serves playlist & segment with strict private no-store headers
    const v2Tok = await signPayload(validPayload({ pfx: validV2Prefix }), SECRET_K1);
    const resPl = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${v2Tok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resPl.status, 200);
    assert.equal(resPl.headers.get('Cache-Control'), 'private, no-store');
    assert.match(await resPl.text(), /seg_00001\.m4s/);

    const resSeg = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${v2Tok}/seg_00001.m4s`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resSeg.status, 200);

    // 2. Non-canonical 22nd char (outside [AQgw]) in V2 prefix is rejected BEFORE R2 read
    const beforeInvalid = env.PRIVATE_HLS_BUCKET.getBucketGetCalls();
    const badV2Tok = await signPayload(validPayload({ pfx: invalidV2Prefix }), SECRET_K1);
    const resBad = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${badV2Tok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resBad.status, 401);
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), beforeInvalid);

    // 3. Video V2 prefix (hls/v/...) MUST be rejected by private audio Worker BEFORE R2 read
    const videoV2Tok = await signPayload(validPayload({ pfx: 'hls/v/AAAAAAAAAAAAAAAAAAAAAQ/' }), SECRET_K1);
    const resVideoPfx = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${videoV2Tok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resVideoPfx.status, 401);
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), beforeInvalid);

    // 4. KV revocation still blocks V2 token BEFORE R2 read
    env.HLS_REVOCATION_KV._store.set('track:' + TRACK_ID, kvRecord(5, 2));
    const resRev = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${v2Tok}/playlist.m3u8`, { headers: { Origin: 'https://kiemlai.vn' } }),
        env
    );
    assert.equal(resRev.status, 403);
    assert.equal((await resRev.json()).error, 'TOKEN_REVOKED');
    assert.equal(env.PRIVATE_HLS_BUCKET.getBucketGetCalls(), beforeInvalid);
});

test('AUD-FIN-10: zero-length object or empty range returns HTTP 416 with Content-Range bytes */size', async () => {
    const emptyObjects = new Map([
        [VALID_PREFIX + 'seg_00001.m4s', new Uint8Array(0)]
    ]);
    const env = createBaseEnv({
        PRIVATE_HLS_BUCKET: {
            async get(key, options) {
                const buf = emptyObjects.get(key);
                if (!buf) return null;
                if (options && options.range && typeof options.range.offset === 'number') {
                    return {
                        size: 0,
                        range: { offset: 0, length: 0 },
                        body: new Uint8Array(0)
                    };
                }
                return { size: 0, body: buf };
            }
        }
    });
    const tok = await signPayload(validPayload(), SECRET_K1);
    const res = await handlePrivateHlsRequest(
        new Request(`https://audio.kiemlai.vn/t/${tok}/seg_00001.m4s`, {
            headers: { Origin: 'https://kiemlai.vn', Range: 'bytes=0-0' }
        }),
        env
    );
    assert.equal(res.status, 416);
    assert.equal(res.headers.get('Content-Range'), 'bytes */0');
    assert.equal(res.headers.get('Cache-Control'), 'private, no-store');
});
