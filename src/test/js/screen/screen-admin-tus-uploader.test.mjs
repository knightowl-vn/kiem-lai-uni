import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import tusMod from '../../../main/resources/static/js/screen/screen-admin-tus-uploader.js';

function createFakeFile(name, totalBytes, mutateTailByte = null) {
    const data = new Uint8Array(totalBytes);
    for (let i = 0; i < totalBytes; i++) data[i] = i & 0xff;
    if (mutateTailByte !== null && totalBytes > 0) {
        data[totalBytes - 1] = mutateTailByte & 0xff;
    }
    return {
        name,
        size: totalBytes,
        _bytes: data,
        slice(start, end) {
            return data.subarray(start, end);
        }
    };
}

test('Stage E tus v1.0.0 uploader: creates resource, uploads multi-chunk with offset headers, and completes cleanly', async () => {
    const file = createFakeFile('凡人修仙传_第02集_4K.mp4', 100);
    let serverOffset = 0;
    const calls = [];
    const progressEvents = [];

    const fetchMock = async (url, init = {}) => {
        const method = init.method || 'GET';
        calls.push({ url, method, headers: init.headers || {} });
        const headersMap = {};
        if (method === 'POST') {
            headersMap['location'] = 'https://media.kiemlaiuni.com/api/worker/uploads/intake-1';
            headersMap['upload-offset'] = '0';
            return { ok: true, status: 201, headers: { get: (k) => headersMap[k.toLowerCase()] || null }, text: async () => '' };
        }
        if (method === 'PATCH') {
            const sentOffset = parseInt(init.headers['Upload-Offset'], 10);
            assert.equal(sentOffset, serverOffset);
            serverOffset += init.body.length;
            headersMap['upload-offset'] = String(serverOffset);
            return { ok: true, status: 204, headers: { get: (k) => headersMap[k.toLowerCase()] || null }, text: async () => '' };
        }
        return { ok: false, status: 404, headers: { get: () => null }, text: async () => '' };
    };

    const up = tusMod.createTusUploadTask({
        file,
        capability: {
            intakeId: 'intake-1',
            uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads',
            bearerToken: 'v1.token.sig',
            chunkSizeBytes: 40,
            currentOffsetBytes: 0
        },
        fetch: fetchMock,
        onProgress: (p) => progressEvents.push(p)
    });
    const res = await up.start();

    assert.equal(res.completed, true);
    assert.equal(res.offset, 100);
    assert.equal(serverOffset, 100);
    assert.equal(calls.filter((c) => c.method === 'POST').length, 1);
    assert.equal(calls.filter((c) => c.method === 'PATCH').length, 3);
    assert.equal(calls[0].headers['Tus-Resumable'], '1.0.0');
    assert.equal(calls[0].headers['Authorization'], 'Bearer v1.token.sig');
    assert.equal(progressEvents[progressEvents.length - 1].percent, 100);
});

test('Stage E tus v1.0.0 uploader: recovers from 401 expired token via refresh and 409 mismatch via HEAD resync', async () => {
    const file = createFakeFile('Tap3_HEVC.mp4', 80);
    let serverOffset = 0;
    let firstPatchRejected401 = false;
    let secondPatchRejected409 = false;
    let refreshCount = 0;
    let headCount = 0;

    const fetchMock = async (url, init = {}) => {
        const method = init.method || 'GET';
        const headersMap = {};
        if (method === 'POST') {
            headersMap['location'] = 'https://media.kiemlaiuni.com/api/worker/uploads/intake-2';
            headersMap['upload-offset'] = '0';
            return { ok: true, status: 201, headers: { get: (k) => headersMap[k.toLowerCase()] || null }, text: async () => '' };
        }
        if (method === 'HEAD') {
            headCount += 1;
            headersMap['upload-offset'] = String(serverOffset);
            return { ok: true, status: 200, headers: { get: (k) => headersMap[k.toLowerCase()] || null }, text: async () => '' };
        }
        if (method === 'PATCH') {
            if (!firstPatchRejected401) {
                firstPatchRejected401 = true;
                return { ok: false, status: 401, headers: { get: () => null }, text: async () => 'expired' };
            }
            if (serverOffset === 40 && !secondPatchRejected409) {
                secondPatchRejected409 = true;
                return { ok: false, status: 409, headers: { get: () => null }, text: async () => 'offset mismatch' };
            }
            serverOffset += init.body.length;
            headersMap['upload-offset'] = String(serverOffset);
            return { ok: true, status: 204, headers: { get: (k) => headersMap[k.toLowerCase()] || null }, text: async () => '' };
        }
        return { ok: false, status: 500, headers: { get: () => null }, text: async () => '' };
    };

    const up = tusMod.createTusUploadTask({
        file,
        capability: {
            intakeId: 'intake-2',
            uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads',
            bearerToken: 'v1.expired.sig',
            chunkSizeBytes: 40,
            currentOffsetBytes: 0
        },
        fetch: fetchMock,
        onRefreshToken: async () => { refreshCount += 1; return { bearerToken: 'v1.refreshed.sig' }; }
    });
    const res = await up.start();

    assert.equal(refreshCount, 1);
    assert.equal(headCount, 1);
    assert.equal(serverOffset, 80);
    assert.equal(res.completed, true);
    assert.equal(res.offset, 80);
});

test('CLOSEOUT Section 1 tus uploader: streaming full-file SHA-256 matches node:crypto and distinguishes same-size files with identical first 1 MiB', async () => {
    // Verify FIPS 180-4 streaming parity across boundary lengths
    for (const len of [0, 1, 55, 56, 63, 64, 65, 128, 1310720]) {
        const f = createFakeFile('vec-' + len + '.mp4', len);
        const expected = crypto.createHash('sha256').update(f._bytes).digest('hex');
        const actual = await tusMod.computeStreamingFullFileSha256Hex(f);
        assert.equal(actual, expected, `Streaming SHA-256 mismatch at length ${len}`);
    }

    // Case A: Two 1.25 MiB files with IDENTICAL first 1 MiB and only 1 different byte at the very end!
    const size = 1024 * 1024 + 262144; // 1.25 MiB
    const fileA = createFakeFile('Tap4_Original.mp4', size, 0x11);
    const fileB = createFakeFile('Tap4_DifferentTail.mp4', size, 0x99);
    assert.deepEqual(fileA.slice(0, 1024 * 1024), fileB.slice(0, 1024 * 1024), 'First 1 MiB must be byte-identical');

    const shaA = await tusMod.computeStreamingFullFileSha256Hex(fileA);
    const shaB = await tusMod.computeStreamingFullFileSha256Hex(fileB);
    assert.notEqual(shaA, shaB, 'Full-file SHA-256 must detect difference beyond 1 MiB');

    const seenContentHeaders = [];
    const progressStates = [];
    let headCalls = 0;

    const fetchMock = async (url, init = {}) => {
        const method = init.method || 'GET';
        if (init.headers && init.headers['X-Upload-Content-Sha256']) {
            seenContentHeaders.push(init.headers['X-Upload-Content-Sha256']);
        }
        if (method === 'HEAD') {
            headCalls += 1;
            if (init.headers['X-Upload-Content-Sha256'] !== shaA) {
                return {
                    ok: false,
                    status: 409,
                    headers: { get: () => null },
                    text: async () => 'RESUME_FILE_MISMATCH'
                };
            }
            return {
                ok: true,
                status: 200,
                headers: { get: (k) => k.toLowerCase() === 'upload-offset' ? '524288' : null },
                text: async () => ''
            };
        }
        return { ok: false, status: 500, headers: { get: () => null }, text: async () => 'unexpected' };
    };

    const up = tusMod.createTusUploadTask({
        file: fileB,
        capability: {
            intakeId: 'intake-tail-mismatch',
            uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads',
            bearerToken: 'v1.token.sig',
            chunkSizeBytes: 262144,
            currentOffsetBytes: 524288
        },
        fetch: fetchMock,
        onProgress: (p) => progressStates.push(p.state)
    });

    await assert.rejects(
        () => up.start(),
        /không khớp mã SHA-256 toàn phần/i
    );
    assert.equal(headCalls, 1, 'Must fail fast without restarting from zero or sending a single byte of File B');
    assert.equal(seenContentHeaders[0], shaB);
    assert.ok(progressStates.includes('HASHING_SOURCE'), 'Must emit truthful lightweight HASHING_SOURCE progress');
});


test('FINAL01 DEF-05/06 tus uploader: retries transient POST 502/503/network outages, honors Retry-After on 429, proactively refreshes token, and reuses cached SHA-256', async () => {
    const file = createFakeFile('Tap5_OutageRecovery.mp4', 96);
    const expectedSha = crypto.createHash('sha256').update(file._bytes).digest('hex');
    let postAttempts = 0;
    let patchAttempts = 0;
    let serverOffset = 0;
    let proactiveRefreshes = 0;
    const sleepDurations = [];
    const states = [];

    const fetchMock = async (url, init = {}) => {
        const method = init.method || 'GET';
        if (method === 'POST') {
            postAttempts += 1;
            if (postAttempts === 1) {
                throw new TypeError('Failed to fetch');
            }
            if (postAttempts === 2) {
                return {
                    ok: false, status: 502,
                    headers: { get: () => null },
                    text: async () => '<!DOCTYPE html><html><body>502 Bad Gateway</body></html>'
                };
            }
            return {
                ok: true, status: 201,
                headers: { get: (k) => k.toLowerCase() === 'upload-offset' ? '0' : null },
                text: async () => ''
            };
        }
        if (method === 'HEAD') {
            return {
                ok: true, status: 200,
                headers: { get: (k) => k.toLowerCase() === 'upload-offset' ? String(serverOffset) : null },
                text: async () => ''
            };
        }
        if (method === 'PATCH') {
            patchAttempts += 1;
            if (patchAttempts === 1) {
                return {
                    ok: false, status: 429,
                    headers: { get: (k) => k.toLowerCase() === 'retry-after' ? '3' : null },
                    text: async () => JSON.stringify({ code: 'ADMIN_CONCURRENCY_LIMIT', message: 'Busy' })
                };
            }
            if (patchAttempts === 2) {
                return {
                    ok: false, status: 504,
                    headers: { get: () => null },
                    text: async () => '<html>Gateway Timeout</html>'
                };
            }
            assert.equal(init.headers['Authorization'], 'Bearer v1.proactive.sig');
            assert.equal(init.headers['X-Upload-Content-Sha256'], expectedSha);
            serverOffset += init.body.length;
            return {
                ok: true, status: 204,
                headers: { get: (k) => k.toLowerCase() === 'upload-offset' ? String(serverOffset) : null },
                text: async () => ''
            };
        }
        return { ok: false, status: 500, headers: { get: () => null }, text: async () => '' };
    };

    const up = tusMod.createTusUploadTask({
        file,
        cachedSha256Hex: expectedSha,
        useWebWorker: false,
        capability: {
            intakeId: 'intake-outage-1',
            uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads',
            bearerToken: 'v1.soon-expiring.sig',
            tokenExpiresAt: new Date(Date.now() + 60_000).toISOString(),
            chunkSizeBytes: 48,
            currentOffsetBytes: 0
        },
        fetch: fetchMock,
        sleep: async (ms) => { sleepDurations.push(ms); },
        onRefreshToken: async () => {
            proactiveRefreshes += 1;
            return {
                bearerToken: 'v1.proactive.sig',
                tokenExpiresAt: new Date(Date.now() + 3_600_000).toISOString()
            };
        },
        onProgress: (p) => states.push(p.state)
    });

    const res = await up.start();
    assert.equal(res.completed, true);
    assert.equal(res.offset, 96);
    assert.equal(postAttempts, 3, 'Must retry POST across network error and 502');
    assert.equal(proactiveRefreshes, 1, 'Must refresh token proactively before expiry');
    assert.ok(!states.includes('HASHING_SOURCE'), 'Must reuse cached SHA-256 without re-hashing');
    assert.ok(sleepDurations.includes(3000), 'Must honor Retry-After: 3 (3000ms) on 429');
    const htmlInfo = tusMod.parseServerErrorInfo(502, '<!DOCTYPE html><html><body>Cloudflare 502</body></html>');
    assert.ok(!htmlInfo.message.includes('<html'), 'Must never leak raw HTML into Vietnamese error message');
});

test('UPLOAD03-4C: computeSha256WithOptionalWebWorker computes exact SHA-256 via Web Worker, falls back safely on worker error, and terminates immediately on abort', async () => {
    const file = createFakeFile('WorkerHash_4K.mp4', 131072);
    const expectedSha = crypto.createHash('sha256').update(file._bytes).digest('hex');

    // 1. Happy path using Web Worker
    let workerCreatedUrl = null;
    let workerTerminated = 0;
    const progressCalls = [];
    class MockSuccessWorker {
        constructor(url) {
            workerCreatedUrl = url;
        }
        postMessage(msg) {
            setTimeout(() => {
                this.onmessage && this.onmessage({ data: { id: msg.id, type: 'progress', hashedBytes: 65536, totalBytes: msg.file.size } });
                const sha = crypto.createHash('sha256').update(msg.file._bytes).digest('hex');
                this.onmessage && this.onmessage({ data: { id: msg.id, type: 'done', sha256Hex: sha } });
            }, 0);
        }
        terminate() { workerTerminated += 1; }
    }
    const workerSha = await tusMod.computeSha256WithOptionalWebWorker(
        file,
        (h, t) => progressCalls.push([h, t]),
        () => false,
        true,
        MockSuccessWorker
    );
    assert.equal(workerCreatedUrl, tusMod.HASH_WORKER_URL);
    assert.equal(workerSha, expectedSha, 'Web Worker SHA-256 must match node:crypto');
    assert.equal(workerTerminated, 1, 'Web Worker must be terminated after completion');
    assert.ok(progressCalls.length >= 1);

    // 2. Fallback path when Web Worker emits error
    let fallbackTerminated = 0;
    class MockErrorWorker {
        postMessage() {
            setTimeout(() => { this.onerror && this.onerror(new Error('CSP blocked')); }, 0);
        }
        terminate() { fallbackTerminated += 1; }
    }
    const fallbackSha = await tusMod.computeSha256WithOptionalWebWorker(
        file,
        null,
        () => false,
        true,
        MockErrorWorker
    );
    assert.equal(fallbackSha, expectedSha, 'Main-thread fallback must produce identical SHA-256');
    assert.equal(fallbackTerminated, 1);

    // 3. Cancellation immediately terminates Web Worker and resolves null
    let aborted = false;
    let abortTerminated = 0;
    class MockSlowWorker {
        postMessage() {}
        terminate() { abortTerminated += 1; }
    }
    const abortPromise = tusMod.computeSha256WithOptionalWebWorker(
        file,
        null,
        () => aborted,
        true,
        MockSlowWorker
    );
    aborted = true;
    const abortResult = await abortPromise;
    assert.equal(abortResult, null);
    assert.equal(abortTerminated, 1, 'Aborted hashing must terminate Web Worker promptly');
});

test('UPLOAD03-4E: classifyUploadError classifies all observable conditions truthfully without guessing CORS/1033/Worker-offline from opaque fetch failures', () => {
    const offline = tusMod.classifyUploadError(new TypeError('Failed to fetch'), null, '', true);
    assert.equal(offline.code, 'BROWSER_OFFLINE');
    assert.equal(offline.shortLabel, 'Thiết bị đang ngoại tuyến');
    assert.equal(offline.observedHttpStatus, null);

    const opaque = tusMod.classifyUploadError(new TypeError('Failed to fetch'), null, '', false);
    assert.equal(opaque.code, 'OPAQUE_FETCH_ERROR');
    assert.equal(opaque.shortLabel, 'Không kết nối được máy xử lý');
    assert.equal(opaque.observedHttpStatus, null);
    assert.doesNotMatch(opaque.detail, /1033|CORS bị sai|Worker đã dừng/i, 'Must not fabricate root cause from opaque fetch error');

    const timeout = tusMod.classifyUploadError({ code: 'REQUEST_TIMEOUT', message: 'timeout' }, null, '', false);
    assert.equal(timeout.code, 'REQUEST_TIMEOUT');
    assert.equal(timeout.shortLabel, 'Kết nối quá chậm');

    const busy429 = tusMod.classifyUploadError(null, 429, 'Busy', false);
    assert.equal(busy429.shortLabel, 'Máy xử lý đang bận');
    assert.equal(busy429.observedHttpStatus, 429);

    const cf530 = tusMod.classifyUploadError(null, 530, 'error code: 1033', false);
    assert.equal(cf530.shortLabel, 'Không kết nối được máy xử lý');
    assert.equal(cf530.observedHttpStatus, 530);

    const gw502 = tusMod.classifyUploadError(null, 502, '<html>502</html>', false);
    assert.equal(gw502.observedHttpStatus, 502);
    assert.doesNotMatch(gw502.shortLabel, /<html/i);

    const disk507 = tusMod.classifyUploadError(null, 507, 'Low disk', false);
    assert.equal(disk507.code, 'INSUFFICIENT_STORAGE');
    assert.equal(disk507.shortLabel, 'Máy xử lý hết dung lượng đĩa');
    assert.equal(disk507.observedHttpStatus, 507);

    const auth401 = tusMod.classifyUploadError({ code: 'SESSION_EXPIRED' }, null, '', false);
    assert.equal(auth401.code, 'SESSION_EXPIRED');
    assert.equal(auth401.shortLabel, 'Phiên đăng nhập hết hạn');

    const gone410 = tusMod.classifyUploadError(null, 410, 'Gone', false);
    assert.equal(gone410.code, 'UPLOAD_GONE');
    assert.equal(gone410.observedHttpStatus, 410);

    const large413 = tusMod.classifyUploadError(null, 413, 'Too large', false);
    assert.equal(large413.code, 'UPLOAD_TOO_LARGE');
    assert.equal(large413.observedHttpStatus, 413);

    const mismatch409 = tusMod.classifyUploadError({ code: 'RESUME_FILE_MISMATCH' }, null, '', false);
    assert.equal(mismatch409.code, 'RESUME_FILE_MISMATCH');
    assert.equal(mismatch409.observedHttpStatus, 409);
});

test('UPLOAD03-4D & CORRECTIVE01: deriveHealthzUrl handles origin-only production config, trailing slashes, uploads paths, localhost dev, and rejects invalid URLs', () => {
    // 1. Actual production origin-only configuration (MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL)
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    // 2. Origin with trailing slash(es)
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com/'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com///'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    // 3. Existing /api/worker/uploads endpoint with & without trailing slash
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com/api/worker/uploads'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com/api/worker/uploads/'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('https://media.kiemlaiuni.com/api/worker/healthz'),
        'https://media.kiemlaiuni.com/api/worker/healthz'
    );
    // 4. Supported localhost development configurations
    assert.equal(
        tusMod.deriveHealthzUrl('http://localhost:8091'),
        'http://localhost:8091/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('http://127.0.0.1:8091/'),
        'http://127.0.0.1:8091/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('http://localhost:8091/api/worker/uploads/'),
        'http://localhost:8091/api/worker/healthz'
    );
    assert.equal(
        tusMod.deriveHealthzUrl('/api/worker/uploads'),
        '/api/worker/healthz'
    );
    // 5. Empty and invalid configurations fail closed to null
    assert.equal(tusMod.deriveHealthzUrl(''), null);
    assert.equal(tusMod.deriveHealthzUrl('   '), null);
    assert.equal(tusMod.deriveHealthzUrl(null), null);
    assert.equal(tusMod.deriveHealthzUrl('not-a-valid-url'), null);
    assert.equal(tusMod.deriveHealthzUrl('ftp://media.kiemlaiuni.com'), null);
    assert.equal(tusMod.deriveHealthzUrl('javascript:alert(1)'), null);
    assert.equal(tusMod.deriveHealthzUrl('https://user:pass@media.kiemlaiuni.com'), null);
});

test('UPLOAD03-4D & CORRECTIVE01: probeUploadConnectivity validates Worker healthz JSON, separates reachability from upload readiness, and handles 404/429/530/opaque truthfully', async () => {
    const validHealthzJson = JSON.stringify({
        status: 'UP',
        workerId: 'worker-kali-01',
        protocolVersion: 1,
        acceptingUploads: true,
        activeTransfers: 0
    });

    // 1. Valid healthy JSON response from origin-only production configuration
    let capturedInit = null;
    const okRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async (url, init) => {
            capturedInit = { url, init };
            return { ok: true, status: 200, type: 'cors', text: async () => validHealthzJson };
        }
    });
    assert.equal(capturedInit.url, 'https://media.kiemlaiuni.com/api/worker/healthz');
    assert.equal(capturedInit.init.mode, 'cors', 'Probe must use CORS mode, never no-cors');
    assert.equal(okRes.reachable, true);
    assert.equal(okRes.validHealthPayload, true);
    assert.equal(okRes.acceptingUploads, true);
    assert.equal(okRes.protocolCompatible, true);
    assert.equal(okRes.readinessState, 'READY');
    assert.equal(okRes.canProceed, true);
    assert.equal(okRes.classification, 'READY');
    assert.equal(okRes.observedHttpStatus, 200);

    // 2. HTTP 200 with acceptingUploads=false MUST NOT display upload readiness or allow proceeding!
    const notAcceptingRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({
            ok: true, status: 200, type: 'cors',
            text: async () => JSON.stringify({ status: 'UP', acceptingUploads: false })
        })
    });
    assert.equal(notAcceptingRes.reachable, true);
    assert.equal(notAcceptingRes.validHealthPayload, true);
    assert.equal(notAcceptingRes.acceptingUploads, false);
    assert.equal(notAcceptingRes.readinessState, 'NOT_ACCEPTING');
    assert.equal(notAcceptingRes.canProceed, false);
    assert.equal(notAcceptingRes.classification, 'WORKER_NOT_ACCEPTING_UPLOADS');

    // 3. HTTP 200 with incompatible protocolVersion MUST fail closed
    const badProtoRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({
            ok: true, status: 200, type: 'cors',
            text: async () => JSON.stringify({ status: 'UP', workerId: 'worker-kali-01', protocolVersion: 99, acceptingUploads: true })
        })
    });
    assert.equal(badProtoRes.reachable, true);
    assert.equal(badProtoRes.protocolCompatible, false);
    assert.equal(badProtoRes.readinessState, 'INCOMPATIBLE');
    assert.equal(badProtoRes.canProceed, false);
    assert.equal(badProtoRes.classification, 'INCOMPATIBLE_PROTOCOL');

    // 4. HTTP 200 HTML, malformed JSON, empty body, or unrelated JSON MUST NOT display upload readiness!
    for (const badBody of ['<!DOCTYPE html><html><body>Cloudflare Access Login</body></html>', '{not-json', '', '{"ok":true}']) {
        const invalidRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
            isOffline: false,
            fetch: async () => ({ ok: true, status: 200, type: 'cors', text: async () => badBody })
        });
        assert.equal(invalidRes.reachable, true);
        assert.equal(invalidRes.validHealthPayload, false);
        assert.equal(invalidRes.readinessState, 'UNKNOWN');
        assert.equal(invalidRes.canProceed, false, `Invalid HTTP 200 body (${badBody.slice(0, 16)}) must NOT set canProceed=true`);
        assert.equal(invalidRes.classification, 'INVALID_HEALTH_RESPONSE');
    }

    // 5. Missing optional public /api/worker/healthz route (HTTP 404) -> unknown readiness, preserves upload compatibility!
    const missingRouteRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({ ok: false, status: 404, type: 'cors', text: async () => 'Not Found' })
    });
    assert.equal(missingRouteRes.reachable, false);
    assert.equal(missingRouteRes.validHealthPayload, false);
    assert.equal(missingRouteRes.readinessState, 'UNKNOWN');
    assert.equal(missingRouteRes.canProceed, true, 'Missing optional /healthz route alone must not block uploads');
    assert.equal(missingRouteRes.classification, 'HEALTH_ROUTE_UNAVAILABLE');
    assert.equal(missingRouteRes.observedHttpStatus, 404);

    // 6. HTTP 429 -> reachable=true, readinessState='BUSY', canProceed=false (distinct semantics!)
    const res429 = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({ ok: false, status: 429, type: 'cors', text: async () => 'Busy' })
    });
    assert.equal(res429.reachable, true);
    assert.equal(res429.acceptingUploads, false);
    assert.equal(res429.readinessState, 'BUSY');
    assert.equal(res429.canProceed, false);
    assert.equal(res429.observedHttpStatus, 429);

    // 7. Opaque response MUST NEVER be treated as healthy or safe to proceed!
    const opaqueRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({ ok: false, status: 0, type: 'opaque' })
    });
    assert.equal(opaqueRes.reachable, false);
    assert.equal(opaqueRes.canProceed, false);
    assert.equal(opaqueRes.classification, 'OPAQUE_RESPONSE');
    assert.equal(opaqueRes.observedHttpStatus, null);

    // 8. Observable HTTP 530
    const res530 = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => ({ ok: false, status: 530, type: 'cors', text: async () => 'error code: 1033' })
    });
    assert.equal(res530.reachable, false);
    assert.equal(res530.canProceed, false);
    assert.equal(res530.readinessState, 'UNAVAILABLE');
    assert.equal(res530.observedHttpStatus, 530);
    assert.equal(res530.shortLabel, 'Không kết nối được máy xử lý');

    // 9. Browser offline (zero network fetch!)
    let fetchCalledOffline = false;
    const offRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: true,
        fetch: async () => { fetchCalledOffline = true; return { ok: true, status: 200, text: async () => validHealthzJson }; }
    });
    assert.equal(offRes.reachable, false);
    assert.equal(offRes.canProceed, false);
    assert.equal(offRes.classification, 'BROWSER_OFFLINE');
    assert.equal(fetchCalledOffline, false);

    // 10. Opaque TypeError('Failed to fetch')
    const netRes = await tusMod.probeUploadConnectivity('https://media.kiemlaiuni.com', {
        isOffline: false,
        fetch: async () => { throw new TypeError('Failed to fetch'); }
    });
    assert.equal(netRes.reachable, false);
    assert.equal(netRes.canProceed, false);
    assert.equal(netRes.classification, 'OPAQUE_FETCH_ERROR');
    assert.equal(netRes.observedHttpStatus, null);
    assert.doesNotMatch(netRes.detail, /1033|Worker đã dừng/i);

    // 11. Invalid non-empty upload endpoint fails closed without fetch
    let fetchCalledInvalid = false;
    const badUrlRes = await tusMod.probeUploadConnectivity('ftp://invalid-scheme', {
        isOffline: false,
        fetch: async () => { fetchCalledInvalid = true; return { ok: true, status: 200 }; }
    });
    assert.equal(badUrlRes.reachable, false);
    assert.equal(badUrlRes.canProceed, false);
    assert.equal(badUrlRes.classification, 'INVALID_UPLOAD_ENDPOINT');
    assert.equal(fetchCalledInvalid, false);
});
