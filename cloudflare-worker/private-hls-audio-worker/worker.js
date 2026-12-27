/**
 * Standalone Cloudflare Worker for Private HLS Audio Delivery (MS-08 Hybrid HLS).
 *
 * Security & Caching Model:
 * - Binds PRIVATE_HLS_BUCKET (R2 binding, zero public custom domain or r2.dev).
 * - Verifies compact HMAC-SHA256 scoped tokens at `/t/<token>/<relPath>` via WebCrypto.
 * - Normalizes and rejects path traversal, double slashes, null bytes, or encoded slashes.
 * - Fails closed on missing KV binding, missing/uninitialized track or entry revocation keys,
 *   corrupt epoch payloads, revoked epochs, or KV read failures BEFORE any R2 bucket read.
 * - Internal Cache API (`caches.default`) is conservatively disabled to eliminate stale or
 *   mis-keyed cross-request caching; all responses carry `Cache-Control: private, no-store`
 *   and `Referrer-Policy: no-referrer`.
 * - Note on Cloudflare KV: KV reads are eventually consistent across edge POPs; short token TTLs
 *   plus initialized floor state provide bounded containment rather than instantaneous global
 *   in-flight session termination.
 */

const ALLOWED_REL_PATH_RE = /^(playlist\.m3u8|init[a-zA-Z0-9_-]*\.mp4|seg_[0-9]+\.m4s)$/;
const TOKEN_FORMAT_RE = /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/;
const V1_PREFIX_FORMAT_RE = /^objects\/hls\/audio\/[0-9a-f-]{36}\/v[1-9][0-9]*\/[0-9a-f-]{36}\/$/;
const V2_PREFIX_FORMAT_RE = /^hls\/a\/[A-Za-z0-9_-]{21}[AQgw]\/$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function isValidAuthorizedAudioPrefix(pfx, aid) {
    if (typeof pfx !== 'string' || typeof aid !== 'string' || !UUID_RE.test(aid)) {
        return false;
    }
    if (V1_PREFIX_FORMAT_RE.test(pfx)) {
        return pfx.toLowerCase().startsWith('objects/hls/audio/' + aid.toLowerCase() + '/');
    }
    // V2 compact immutable audio prefix: strict canonical 22-char Base64URL UUID with zero trailing pad bits.
    // Authoritative ownership is verified by the backend DB lookup and bound inside the HMAC-signed claims (aid, tid, eid, pfx).
    return V2_PREFIX_FORMAT_RE.test(pfx);
}
const MAX_TOKEN_LENGTH = 2048;
const MAX_IAT_FUTURE_SKEW_SEC = 60;

const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder();

function decodeBase64UrlToBytes(b64url) {
    const normalized = b64url.replace(/-/g, '+').replace(/_/g, '/');
    const padLen = (4 - (normalized.length % 4)) % 4;
    const padded = normalized + '='.repeat(padLen);
    const bin = atob(padded);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
        out[i] = bin.charCodeAt(i);
    }
    return out;
}

function parseAllowedOrigins(env) {
    const raw = (env && env.ALLOWED_ORIGINS) ? String(env.ALLOWED_ORIGINS) : '';
    return raw.split(',')
        .map(s => s.trim())
        .filter(Boolean);
}

function buildSecurityAndCorsHeaders(requestOrigin, allowedOrigins) {
    const headers = new Headers();
    headers.set('X-Content-Type-Options', 'nosniff');
    headers.set('Cache-Control', 'private, no-store');
    headers.set('Referrer-Policy', 'no-referrer');
    headers.set('Vary', 'Origin');
    if (requestOrigin && allowedOrigins.includes(requestOrigin)) {
        headers.set('Access-Control-Allow-Origin', requestOrigin);
        headers.set('Access-Control-Allow-Methods', 'GET, HEAD, OPTIONS');
        headers.set('Access-Control-Allow-Headers', 'Range');
        headers.set('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Accept-Ranges');
        headers.set('Access-Control-Max-Age', '600');
    }
    return headers;
}

function errorResponse(status, code, requestOrigin, allowedOrigins) {
    const headers = buildSecurityAndCorsHeaders(requestOrigin, allowedOrigins);
    headers.set('Content-Type', 'application/json; charset=utf-8');
    return new Response(JSON.stringify({ error: code }), { status, headers });
}

function resolveSigningKeys(env) {
    const map = Object.create(null);
    if (env && env.HLS_TOKEN_KEYS_JSON) {
        try {
            const parsed = JSON.parse(String(env.HLS_TOKEN_KEYS_JSON));
            if (parsed && typeof parsed === 'object') {
                for (const [kid, secret] of Object.entries(parsed)) {
                    if (typeof secret === 'string' && secret.length >= 16) {
                        map[kid] = secret;
                    }
                }
            }
        } catch (_) {
            // Fall closed if malformed
        }
    }
    if (env && env.HLS_TOKEN_SECRET_K1 && String(env.HLS_TOKEN_SECRET_K1).length >= 16) {
        map['k1'] = String(env.HLS_TOKEN_SECRET_K1);
    }
    return map;
}

async function verifyHmacSignature(secret, payloadB64, sigB64) {
    const key = await crypto.subtle.importKey(
        'raw',
        TEXT_ENCODER.encode(secret),
        { name: 'HMAC', hash: 'SHA-256' },
        false,
        ['verify']
    );
    const sigBytes = decodeBase64UrlToBytes(sigB64);
    return crypto.subtle.verify(
        'HMAC',
        key,
        sigBytes,
        TEXT_ENCODER.encode(payloadB64)
    );
}

function parseValidatedPath(rawPathname) {
    const lowerRaw = rawPathname.toLowerCase();
    if (lowerRaw.includes('%2f') || lowerRaw.includes('%5c') || lowerRaw.includes('%00') || lowerRaw.includes('\\') || rawPathname.includes('//')) {
        return null;
    }
    let decoded;
    try {
        decoded = decodeURIComponent(rawPathname);
    } catch (_) {
        return null;
    }
    if (decoded.includes('..') || decoded.includes('\\') || decoded.includes('\0') || decoded.includes('//')) {
        return null;
    }
    if (!decoded.startsWith('/t/')) {
        return null;
    }
    const rest = decoded.slice(3);
    const slashIdx = rest.indexOf('/');
    if (slashIdx <= 0 || slashIdx === rest.length - 1) {
        return null;
    }
    const token = rest.slice(0, slashIdx);
    const relPath = rest.slice(slashIdx + 1);
    if (!token || token.length > MAX_TOKEN_LENGTH || !TOKEN_FORMAT_RE.test(token)) {
        return null;
    }
    if (!ALLOWED_REL_PATH_RE.test(relPath)) {
        return null;
    }
    return { token, relPath };
}

function contentTypeForRelPath(relPath) {
    if (relPath.endsWith('.m3u8')) {
        return 'application/vnd.apple.mpegurl';
    }
    if (relPath.endsWith('.mp4')) {
        return 'audio/mp4';
    }
    if (relPath.endsWith('.m4s')) {
        return 'video/iso.segment';
    }
    return 'application/octet-stream';
}

function parseSingleByteRange(rangeHeader) {
    if (!rangeHeader) {
        return null;
    }
    const match = /^bytes=([0-9]*)-([0-9]*)$/.exec(rangeHeader.trim());
    if (!match) {
        return { invalid: true };
    }
    const startStr = match[1];
    const endStr = match[2];
    if (startStr === '' && endStr === '') {
        return { invalid: true };
    }
    if (startStr !== '' && endStr !== '') {
        const start = Number(startStr);
        const end = Number(endStr);
        if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || end < start) {
            return { invalid: true };
        }
        return { invalid: false, offset: start, length: (end - start) + 1, start, end };
    }
    if (startStr !== '') {
        const start = Number(startStr);
        if (!Number.isSafeInteger(start)) {
            return { invalid: true };
        }
        return { invalid: false, offset: start, start };
    }
    const suffix = Number(endStr);
    if (!Number.isSafeInteger(suffix) || suffix <= 0) {
        return { invalid: true };
    }
    return { invalid: false, suffix };
}

/**
 * Requires explicit initialized KV state for a given revocation scope key.
 * Missing/null/undefined keys fail CLOSED so unprovisioned KV entries never authorize old epochs.
 * Accepted schema: `{ "revokedBeforeEpoch": <int >= 1>, "seq": <int >= 1> }` (JSON string or object).
 */
async function requireInitializedRevokedBeforeEpoch(kv, key) {
    const raw = await kv.get(key);
    if (raw === null || raw === undefined) {
        const err = new Error('Missing initialized revocation state for ' + key);
        err.code = 'REVOCATION_STATE_UNINITIALIZED';
        throw err;
    }
    let parsed = raw;
    if (typeof raw === 'string') {
        try {
            parsed = JSON.parse(raw);
        } catch (_) {
            const err = new Error('Malformed JSON revocation state for ' + key);
            err.code = 'REVOCATION_STATE_CORRUPT';
            throw err;
        }
    }
    if (!parsed || typeof parsed !== 'object') {
        const err = new Error('Invalid non-object revocation state for ' + key);
        err.code = 'REVOCATION_STATE_CORRUPT';
        throw err;
    }
    const epoch = parsed.revokedBeforeEpoch;
    const seq = parsed.seq;
    if (!Number.isSafeInteger(epoch) || epoch < 1 || !Number.isSafeInteger(seq) || seq < 1) {
        const err = new Error('Corrupt revocation epoch/seq values for ' + key);
        err.code = 'REVOCATION_STATE_CORRUPT';
        throw err;
    }
    return epoch;
}

export async function handlePrivateHlsRequest(request, env) {
    const url = new URL(request.url);
    const requestOrigin = request.headers.get('Origin');
    const allowedOrigins = parseAllowedOrigins(env);

    if (requestOrigin && !allowedOrigins.includes(requestOrigin)) {
        return errorResponse(403, 'CORS_ORIGIN_FORBIDDEN', requestOrigin, allowedOrigins);
    }

    if (request.method === 'OPTIONS') {
        const headers = buildSecurityAndCorsHeaders(requestOrigin, allowedOrigins);
        return new Response(null, { status: 204, headers });
    }

    if (request.method !== 'GET' && request.method !== 'HEAD') {
        return errorResponse(405, 'METHOD_NOT_ALLOWED', requestOrigin, allowedOrigins);
    }

    const parsedPath = parseValidatedPath(url.pathname);
    if (!parsedPath) {
        return errorResponse(400, 'INVALID_PATH_OR_TOKEN_FORMAT', requestOrigin, allowedOrigins);
    }

    const [payloadB64, sigB64] = parsedPath.token.split('.');
    let payload;
    try {
        payload = JSON.parse(TEXT_DECODER.decode(decodeBase64UrlToBytes(payloadB64)));
    } catch (_) {
        return errorResponse(401, 'MALFORMED_TOKEN_PAYLOAD', requestOrigin, allowedOrigins);
    }

    const signingKeys = resolveSigningKeys(env);
    if (!payload || payload.v !== 1 || typeof payload.kid !== 'string' || !signingKeys[payload.kid]) {
        return errorResponse(401, 'UNKNOWN_KEY_OR_VERSION', requestOrigin, allowedOrigins);
    }

    let sigOk = false;
    try {
        sigOk = await verifyHmacSignature(signingKeys[payload.kid], payloadB64, sigB64);
    } catch (_) {
        sigOk = false;
    }
    if (!sigOk) {
        return errorResponse(401, 'INVALID_TOKEN_SIGNATURE', requestOrigin, allowedOrigins);
    }

    const nowSec = (env && typeof env.NOW_SECONDS_OVERRIDE === 'number')
        ? env.NOW_SECONDS_OVERRIDE
        : Math.floor(Date.now() / 1000);

    if (
        !Number.isSafeInteger(payload.exp) ||
        !Number.isSafeInteger(payload.iat) ||
        !Number.isSafeInteger(payload.rve) ||
        payload.rve < 1 ||
        payload.exp <= payload.iat ||
        nowSec > payload.exp ||
        payload.iat > nowSec + MAX_IAT_FUTURE_SKEW_SEC ||
        typeof payload.pfx !== 'string' ||
        typeof payload.tid !== 'string' ||
        !UUID_RE.test(payload.tid) ||
        typeof payload.eid !== 'string' ||
        !UUID_RE.test(payload.eid) ||
        typeof payload.aid !== 'string' ||
        !UUID_RE.test(payload.aid) ||
        !isValidAuthorizedAudioPrefix(payload.pfx, payload.aid) ||
        typeof payload.jti !== 'string' ||
        payload.jti.trim().length < 8
    ) {
        return errorResponse(401, 'TOKEN_CLAIMS_INVALID_OR_EXPIRED', requestOrigin, allowedOrigins);
    }

    // Fail-closed revocation epoch check against KV BEFORE any R2 bucket access
    if (!env || !env.HLS_REVOCATION_KV || typeof env.HLS_REVOCATION_KV.get !== 'function') {
        return errorResponse(403, 'REVOCATION_STORE_UNAVAILABLE', requestOrigin, allowedOrigins);
    }

    try {
        const trackEpochFloor = await requireInitializedRevokedBeforeEpoch(env.HLS_REVOCATION_KV, 'track:' + payload.tid);
        const entryEpochFloor = await requireInitializedRevokedBeforeEpoch(env.HLS_REVOCATION_KV, 'entry:' + payload.eid);
        const effectiveFloor = Math.max(trackEpochFloor, entryEpochFloor);
        if (payload.rve < effectiveFloor) {
            return errorResponse(403, 'TOKEN_REVOKED', requestOrigin, allowedOrigins);
        }
    } catch (err) {
        const code = (err && err.code) ? err.code : 'REVOCATION_CHECK_FAILED';
        return errorResponse(403, code, requestOrigin, allowedOrigins);
    }

    if (!env.PRIVATE_HLS_BUCKET || typeof env.PRIVATE_HLS_BUCKET.get !== 'function') {
        return errorResponse(503, 'PRIVATE_BUCKET_UNAVAILABLE', requestOrigin, allowedOrigins);
    }

    const objectKey = payload.pfx + parsedPath.relPath;
    const rangeSpec = parseSingleByteRange(request.headers.get('Range'));
    if (rangeSpec && rangeSpec.invalid) {
        return errorResponse(416, 'INVALID_RANGE', requestOrigin, allowedOrigins);
    }

    const r2Options = rangeSpec ? {
        range: rangeSpec.suffix !== undefined
            ? { suffix: rangeSpec.suffix }
            : (rangeSpec.length !== undefined ? { offset: rangeSpec.offset, length: rangeSpec.length } : { offset: rangeSpec.offset })
    } : undefined;

    const r2Obj = await env.PRIVATE_HLS_BUCKET.get(objectKey, r2Options);
    if (!r2Obj) {
        return errorResponse(404, 'OBJECT_NOT_FOUND', requestOrigin, allowedOrigins);
    }

    const headers = buildSecurityAndCorsHeaders(requestOrigin, allowedOrigins);
    headers.set('Content-Type', contentTypeForRelPath(parsedPath.relPath));
    headers.set('Accept-Ranges', 'bytes');
    if (typeof r2Obj.size === 'number') {
        if (rangeSpec && r2Obj.range) {
            const rStart = r2Obj.range.offset;
            const rLen = r2Obj.range.length;
            if (typeof rStart !== 'number' || typeof rLen !== 'number' || rLen <= 0 || rStart < 0 || rStart >= r2Obj.size) {
                if (r2Obj.body && typeof r2Obj.body.cancel === 'function') {
                    try { await r2Obj.body.cancel(); } catch (_) {}
                }
                const rangeErrHeaders = buildSecurityAndCorsHeaders(requestOrigin, allowedOrigins);
                rangeErrHeaders.set('Content-Range', `bytes */${r2Obj.size}`);
                return new Response(JSON.stringify({ error: 'INVALID_RANGE' }), {
                    status: 416,
                    headers: rangeErrHeaders
                });
            }
            const rEnd = rStart + rLen - 1;
            headers.set('Content-Range', `bytes ${rStart}-${rEnd}/${r2Obj.size}`);
            headers.set('Content-Length', String(rLen));
        } else {
            headers.set('Content-Length', String(r2Obj.size));
        }
    }

    if (request.method === 'HEAD') {
        if (r2Obj.body && typeof r2Obj.body.cancel === 'function') {
            try { await r2Obj.body.cancel(); } catch (_) {}
        }
        return new Response(null, { status: rangeSpec ? 206 : 200, headers });
    }

    const status = rangeSpec ? 206 : 200;
    return new Response(r2Obj.body, { status, headers });
}

export default {
    async fetch(request, env, ctx) {
        return handlePrivateHlsRequest(request, env);
    }
};
