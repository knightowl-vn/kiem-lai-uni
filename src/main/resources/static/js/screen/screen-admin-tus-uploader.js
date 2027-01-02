/**
 * Lightweight vanilla-JS tus v1.0.0 resumable direct-to-Worker upload client
 * (MS08-NEXT05-06 Stage E + MS08-REMOTE-WORKER-LIVE-FINAL01).
 *
 * Security, Resilience & Integrity Invariants:
 * - Computes complete streaming full-file SHA-256 over bounded 4 MiB File.slice() chunks (O(1) memory),
 *   preferring a dedicated Web Worker off the UI thread with automatic main-thread fallback.
 * - Reuses cached SHA-256 when retrying/resuming the exact same retained in-memory File object;
 *   always re-hashes newly selected files after reload/restart.
 * - Sends mandatory X-Upload-Content-Sha256 on POST, HEAD, and PATCH.
 * - Bounded exponential backoff with jitter, Retry-After support, online-event wakeup, and per-request
 *   AbortController timeouts across POST, HEAD, AND PATCH (never stalls at 0 bytes on temporary outages).
 * - Proactively refreshes short-lived Bearer capability tokens before expiry and reactively on HTTP 401.
 * - Reconciles HTTP 409 offset conflicts and transient failures via authoritative HEAD Upload-Offset lookup.
 * - Never concatenates raw HTML or verbose error blobs into user-facing Vietnamese status messages.
 */
(function (root) {
    'use strict';

    var TUS_VERSION = '1.0.0';
    var DEFAULT_CHUNK_BYTES = 16 * 1024 * 1024;
    var HASH_SLICE_BYTES = 4 * 1024 * 1024;
    var DEFAULT_MAX_RETRIES = 8;
    var DEFAULT_REQUEST_TIMEOUT_MS = 90000;
    var DEFAULT_PROBE_TIMEOUT_MS = 6000;
    var EXPECTED_WORKER_PROTOCOL_VERSION = 1;
    var TOKEN_REFRESH_MARGIN_MS = 5 * 60 * 1000;
    var RETRY_DELAYS_MS = [1000, 2000, 4000, 8000, 15000, 25000, 30000, 30000];
    var MAX_RETRY_AFTER_MS = 60000;
    var HASH_WORKER_URL = '/js/screen/screen-admin-sha256-worker.js';

    // Standard FIPS 180-4 SHA-256 round constants
    var SHA256_K = new Uint32Array([
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    ]);

    function createStreamingSha256() {
        var h0 = 0x6a09e667, h1 = 0xbb67ae85, h2 = 0x3c6ef372, h3 = 0xa54ff53a;
        var h4 = 0x510e527f, h5 = 0x9b05688c, h6 = 0x1f83d9ab, h7 = 0x5be0cd19;
        var block = new Uint8Array(64);
        var blockLen = 0;
        var totalBytesLow = 0;
        var totalBytesHigh = 0;
        var w = new Uint32Array(64);

        function compress(buf, offset) {
            var i, s0, s1, ch, maj, t1, t2;
            for (i = 0; i < 16; i++) {
                var j = offset + (i << 2);
                w[i] = ((buf[j] << 24) | (buf[j + 1] << 16) | (buf[j + 2] << 8) | buf[j + 3]) >>> 0;
            }
            for (i = 16; i < 64; i++) {
                var w15 = w[i - 15];
                var w2 = w[i - 2];
                s0 = ((w15 >>> 7) | (w15 << 25)) ^ ((w15 >>> 18) | (w15 << 14)) ^ (w15 >>> 3);
                s1 = ((w2 >>> 17) | (w2 << 15)) ^ ((w2 >>> 19) | (w2 << 13)) ^ (w2 >>> 10);
                w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
            }
            var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
            for (i = 0; i < 64; i++) {
                s1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
                ch = (e & f) ^ ((~e) & g);
                t1 = (h + s1 + ch + SHA256_K[i] + w[i]) >>> 0;
                s0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
                maj = (a & b) ^ (a & c) ^ (b & c);
                t2 = (s0 + maj) >>> 0;
                h = g; g = f; f = e; e = (d + t1) >>> 0;
                d = c; c = b; b = a; a = (t1 + t2) >>> 0;
            }
            h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
            h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
        }

        function update(bytes) {
            var len = bytes.length;
            if (len === 0) return;
            var nextLow = totalBytesLow + len;
            if (nextLow >= 0x100000000) {
                totalBytesHigh += Math.floor(nextLow / 0x100000000);
                totalBytesLow = nextLow >>> 0;
            } else {
                totalBytesLow = nextLow >>> 0;
            }
            var pos = 0;
            if (blockLen > 0) {
                var take = Math.min(64 - blockLen, len);
                block.set(bytes.subarray(0, take), blockLen);
                blockLen += take;
                pos += take;
                if (blockLen === 64) {
                    compress(block, 0);
                    blockLen = 0;
                }
            }
            while (pos + 64 <= len) {
                compress(bytes, pos);
                pos += 64;
            }
            if (pos < len) {
                var rem = len - pos;
                block.set(bytes.subarray(pos), 0);
                blockLen = rem;
            }
        }

        function digestHex() {
            var bitHigh = ((totalBytesHigh << 3) | (totalBytesLow >>> 29)) >>> 0;
            var bitLow = (totalBytesLow << 3) >>> 0;

            block[blockLen++] = 0x80;
            if (blockLen > 56) {
                block.fill(0, blockLen, 64);
                compress(block, 0);
                blockLen = 0;
            }
            block.fill(0, blockLen, 56);
            block[56] = (bitHigh >>> 24) & 0xff;
            block[57] = (bitHigh >>> 16) & 0xff;
            block[58] = (bitHigh >>> 8) & 0xff;
            block[59] = bitHigh & 0xff;
            block[60] = (bitLow >>> 24) & 0xff;
            block[61] = (bitLow >>> 16) & 0xff;
            block[62] = (bitLow >>> 8) & 0xff;
            block[63] = bitLow & 0xff;
            compress(block, 0);

            var out = [h0, h1, h2, h3, h4, h5, h6, h7];
            var hex = '';
            for (var i = 0; i < 8; i++) {
                hex += out[i].toString(16).padStart(8, '0');
            }
            return hex;
        }

        return { update: update, digestHex: digestHex };
    }

    function parseRetryAfterMs(headerVal) {
        if (!headerVal) return null;
        var trimmed = String(headerVal).trim();
        if (/^\d+$/.test(trimmed)) {
            var sec = parseInt(trimmed, 10);
            if (isFinite(sec) && sec >= 0) {
                return Math.min(MAX_RETRY_AFTER_MS, Math.max(500, sec * 1000));
            }
        }
        var dateMs = Date.parse(trimmed);
        if (isFinite(dateMs)) {
            return Math.min(MAX_RETRY_AFTER_MS, Math.max(500, dateMs - Date.now()));
        }
        return null;
    }

    function parseServerErrorInfo(status, rawBody) {
        var text = (rawBody || '').trim();
        var code = null;
        var parsedMessage = null;
        if (text && text.charAt(0) === '{') {
            try {
                var obj = JSON.parse(text);
                if (obj && typeof obj === 'object') {
                    if (obj.code) code = String(obj.code);
                    if (obj.message) parsedMessage = String(obj.message);
                }
            } catch (_) {
                // Ignore non-JSON body
            }
        }
        var looksLikeHtml = /<\s*(?:!doctype|html|head|body)\b/i.test(text);
        if (status === 429) {
            return { code: code || 'TOO_MANY_CONCURRENT_TRANSFERS', message: 'Máy xử lý đang bận', detail: 'Đang nhận đủ luồng tải lên (HTTP 429).', observedHttpStatus: 429 };
        }
        if (status === 502 || status === 503 || status === 504 || status === 524 || status === 530 || status >= 500) {
            if (status === 507) {
                return { code: code || 'INSUFFICIENT_STORAGE', message: 'Máy xử lý hết dung lượng đĩa', detail: 'HTTP 507 — Không đủ dung lượng trống để nhận thêm tệp.', observedHttpStatus: 507 };
            }
            return { code: code || ('HTTP_' + status), message: 'Không kết nối được máy xử lý', detail: 'HTTP ' + status, observedHttpStatus: status };
        }
        if (status === 401) {
            return { code: code || 'UNAUTHORIZED_UPLOAD_TOKEN', message: 'Phiên đăng nhập hết hạn', detail: 'HTTP 401 — Mã xác thực tải lên đã hết hạn.', observedHttpStatus: 401 };
        }
        if (status === 410) {
            return { code: code || 'UPLOAD_GONE', message: 'Phiên tải lên đã hết hạn', detail: 'HTTP 410 — Phiên đã bị hủy hoặc hết hạn trên máy xử lý.', observedHttpStatus: 410 };
        }
        if (status === 413) {
            return { code: code || 'UPLOAD_TOO_LARGE', message: 'Tệp vượt giới hạn dung lượng', detail: 'HTTP 413', observedHttpStatus: 413 };
        }
        if (parsedMessage) {
            return { code: code || ('HTTP_' + status), message: parsedMessage.slice(0, 200), detail: 'HTTP ' + status, observedHttpStatus: status };
        }
        if (looksLikeHtml || !text) {
            return { code: code || ('HTTP_' + status), message: 'Không kết nối được máy xử lý', detail: 'HTTP ' + status, observedHttpStatus: status };
        }
        return { code: code || ('HTTP_' + status), message: text.slice(0, 180), detail: 'HTTP ' + status, observedHttpStatus: status };
    }

    /**
     * Classifies an upload or preflight failure strictly from observable browser/HTTP evidence.
     * Never guesses Cloudflare 1033, CORS misconfiguration, or Worker process shutdown from an
     * opaque browser "Failed to fetch" TypeError alone.
     */
    function classifyUploadError(err, observedStatus, rawBody, isBrowserOffline) {
        var offline = typeof isBrowserOffline === 'boolean'
            ? isBrowserOffline
            : (typeof navigator !== 'undefined' && navigator && navigator.onLine === false);
        if (offline) {
            return {
                code: 'BROWSER_OFFLINE',
                shortLabel: 'Thiết bị đang ngoại tuyến',
                detail: 'Trình duyệt báo mất kết nối mạng.',
                observedHttpStatus: null,
                retryable: true,
                fatal: false
            };
        }
        if (typeof observedStatus === 'number' && isFinite(observedStatus) && observedStatus > 0) {
            var info = parseServerErrorInfo(observedStatus, rawBody || '');
            var isRetryable = observedStatus === 408 || observedStatus === 429 || observedStatus === 499
                || (observedStatus >= 500 && observedStatus !== 507);
            return {
                code: info.code,
                shortLabel: info.message,
                detail: info.detail || ('HTTP ' + observedStatus),
                observedHttpStatus: observedStatus,
                retryable: isRetryable,
                fatal: !isRetryable
            };
        }
        var errCode = err && err.code ? String(err.code) : '';
        var errName = err && err.name ? String(err.name) : '';
        var errMsg = err && err.message ? String(err.message) : '';
        if (errCode === 'SESSION_EXPIRED' || errCode === 'TOKEN_REFRESH_UNAVAILABLE') {
            return {
                code: errCode,
                shortLabel: 'Phiên đăng nhập hết hạn',
                detail: errMsg || 'Đăng nhập lại ở tab mới rồi thử tiếp tục.',
                observedHttpStatus: err && typeof err.status === 'number' ? err.status : null,
                retryable: false,
                fatal: true
            };
        }
        if (errCode === 'RESUME_FILE_MISMATCH') {
            return {
                code: 'RESUME_FILE_MISMATCH',
                shortLabel: 'Tệp không khớp bản gốc đang tải dở',
                detail: errMsg || 'Chọn lại đúng tệp MP4 ban đầu để tiếp tục.',
                observedHttpStatus: 409,
                retryable: false,
                fatal: true
            };
        }
        if (errCode === 'REQUEST_TIMEOUT' || errName === 'AbortError') {
            return {
                code: 'REQUEST_TIMEOUT',
                shortLabel: 'Kết nối quá chậm',
                detail: 'Quá thời gian phản hồi từ cổng tải lên.',
                observedHttpStatus: null,
                retryable: true,
                fatal: false
            };
        }
        if (err && typeof err.status === 'number' && isFinite(err.status) && err.status > 0) {
            return classifyUploadError(null, err.status, errMsg, false);
        }
        var looksOpaqueFetch = errName === 'TypeError'
            || /failed to fetch|networkerror|load failed|fetch failed|network request failed/i.test(errMsg);
        if (looksOpaqueFetch) {
            return {
                code: 'OPAQUE_FETCH_ERROR',
                shortLabel: 'Không kết nối được máy xử lý',
                detail: 'Trình duyệt không nhận được phản hồi hợp lệ (có thể mất mạng, cổng truyền tải gián đoạn hoặc bị chặn CORS — trình duyệt ẩn mã HTTP thực tế).',
                observedHttpStatus: null,
                retryable: true,
                fatal: false
            };
        }
        return {
            code: errCode || 'UPLOAD_INTERRUPTED',
            shortLabel: errMsg ? errMsg.slice(0, 120) : 'Gián đoạn kết nối',
            detail: errMsg || '',
            observedHttpStatus: null,
            retryable: !(err && err.fatal),
            fatal: !!(err && err.fatal)
        };
    }

    function deriveHealthzUrl(uploadEndpointUrl) {
        if (!uploadEndpointUrl || typeof uploadEndpointUrl !== 'string') return null;
        var raw = uploadEndpointUrl.trim();
        if (!raw) return null;

        // Support same-origin relative paths (e.g. "/api/worker/uploads", "/api/worker")
        if (raw.charAt(0) === '/' && raw.charAt(1) !== '/') {
            if (/\s/.test(raw)) return null;
            var relClean = raw.split(/[?#]/)[0].replace(/\/+$/, '');
            if (!relClean) return null;
            if (/\/api\/worker\/healthz$/i.test(relClean)) return relClean;
            if (/\/api\/worker\/uploads$/i.test(relClean)) return relClean.replace(/\/uploads$/i, '/healthz');
            if (/\/api\/worker$/i.test(relClean)) return relClean + '/healthz';
            return relClean + '/api/worker/healthz';
        }

        var parsed;
        try {
            parsed = new URL(raw);
        } catch (_) {
            return null;
        }
        if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
        if (!parsed.hostname) return null;
        if (parsed.username || parsed.password) return null;

        var pathname = (parsed.pathname || '').replace(/\/+$/, '');
        var targetPath;
        if (!pathname) {
            targetPath = '/api/worker/healthz';
        } else if (/\/api\/worker\/healthz$/i.test(pathname)) {
            targetPath = pathname;
        } else if (/\/api\/worker\/uploads$/i.test(pathname)) {
            targetPath = pathname.replace(/\/uploads$/i, '/healthz');
        } else if (/\/api\/worker$/i.test(pathname)) {
            targetPath = pathname + '/healthz';
        } else {
            targetPath = pathname + '/api/worker/healthz';
        }
        return parsed.origin + targetPath;
    }

    function parseWorkerHealthzResponse(status, rawText) {
        var text = typeof rawText === 'string' ? rawText.trim() : '';
        var parsed = null;
        if (text && text.charAt(0) === '{') {
            try {
                parsed = JSON.parse(text);
            } catch (_) {
                parsed = null;
            }
        }
        var isPlainObject = !!(parsed && typeof parsed === 'object' && !Array.isArray(parsed));
        if (!isPlainObject || typeof parsed.status !== 'string' || typeof parsed.acceptingUploads !== 'boolean') {
            return {
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: 'UNKNOWN',
                canProceed: false,
                classification: 'INVALID_HEALTH_RESPONSE',
                shortLabel: 'Phản hồi máy xử lý không hợp lệ',
                detail: 'HTTP ' + status + ' nhưng không phải JSON trạng thái máy xử lý hợp lệ.'
            };
        }

        var statusUpper = parsed.status.trim().toUpperCase();
        var hasWorkerId = typeof parsed.workerId === 'string' && parsed.workerId.trim().length > 0;
        var hasProto = typeof parsed.protocolVersion === 'number' && isFinite(parsed.protocolVersion);
        var protoCompatible = hasProto ? (parsed.protocolVersion === EXPECTED_WORKER_PROTOCOL_VERSION) : null;
        var activeTransfers = (typeof parsed.activeTransfers === 'number' && isFinite(parsed.activeTransfers) && parsed.activeTransfers >= 0)
            ? parsed.activeTransfers
            : null;
        var workerId = hasWorkerId ? parsed.workerId.trim() : null;

        if (statusUpper !== 'UP') {
            return {
                validHealthPayload: true,
                acceptingUploads: parsed.acceptingUploads,
                protocolVersion: hasProto ? parsed.protocolVersion : null,
                protocolCompatible: protoCompatible,
                workerId: workerId,
                activeTransfers: activeTransfers,
                readinessState: 'UNAVAILABLE',
                canProceed: false,
                classification: 'WORKER_UNHEALTHY',
                shortLabel: 'Máy xử lý chưa sẵn sàng',
                detail: 'HTTP ' + status + ' · status=' + statusUpper
            };
        }
        if (parsed.acceptingUploads === false) {
            return {
                validHealthPayload: true,
                acceptingUploads: false,
                protocolVersion: hasProto ? parsed.protocolVersion : null,
                protocolCompatible: protoCompatible,
                workerId: workerId,
                activeTransfers: activeTransfers,
                readinessState: 'NOT_ACCEPTING',
                canProceed: false,
                classification: 'WORKER_NOT_ACCEPTING_UPLOADS',
                shortLabel: 'Máy xử lý đang tạm ngưng nhận video',
                detail: 'HTTP ' + status + ' · acceptingUploads=false'
            };
        }
        if (hasProto && !protoCompatible) {
            return {
                validHealthPayload: true,
                acceptingUploads: true,
                protocolVersion: parsed.protocolVersion,
                protocolCompatible: false,
                workerId: workerId,
                activeTransfers: activeTransfers,
                readinessState: 'INCOMPATIBLE',
                canProceed: false,
                classification: 'INCOMPATIBLE_PROTOCOL',
                shortLabel: 'Phiên bản máy xử lý không tương thích',
                detail: 'HTTP ' + status + ' · protocolVersion=' + parsed.protocolVersion
            };
        }
        if (!hasWorkerId || !hasProto) {
            return {
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: hasProto ? parsed.protocolVersion : null,
                protocolCompatible: protoCompatible,
                workerId: workerId,
                activeTransfers: activeTransfers,
                readinessState: 'UNKNOWN',
                canProceed: false,
                classification: 'INVALID_HEALTH_RESPONSE',
                shortLabel: 'Phản hồi máy xử lý không đầy đủ',
                detail: 'HTTP ' + status + ' · Thiếu thông tin định danh hoặc phiên bản máy xử lý.'
            };
        }
        return {
            validHealthPayload: true,
            acceptingUploads: true,
            protocolVersion: parsed.protocolVersion,
            protocolCompatible: true,
            workerId: workerId,
            activeTransfers: activeTransfers,
            readinessState: 'READY',
            canProceed: true,
            classification: 'READY',
            shortLabel: 'Cổng kiểm tra: OK',
            detail: 'HTTP ' + status + ' · Máy xử lý đang mở cổng nhận tải lên (chưa kiểm tra phiên tus).'
        };
    }

    /**
     * Bounded, on-demand browser-side preflight check against the Worker's CORS-enabled
     * /api/worker/healthz route. Distinguishes HTTP reachability, valid Worker JSON health
     * payload, acceptingUploads, protocol compatibility, and unknown/optional-route states.
     * Never uses mode:'no-cors' as proof of health and never runs on a continuous timer.
     */
    async function probeUploadConnectivity(uploadEndpointUrl, options) {
        var opts = options || {};
        var fetchFn = opts.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var timeoutMs = typeof opts.timeoutMs === 'number' && opts.timeoutMs > 0 ? opts.timeoutMs : DEFAULT_PROBE_TIMEOUT_MS;
        var offline = typeof opts.isOffline === 'boolean'
            ? opts.isOffline
            : (typeof navigator !== 'undefined' && navigator && navigator.onLine === false);
        var checkedAt = new Date().toISOString();
        var rawInput = typeof uploadEndpointUrl === 'string' ? uploadEndpointUrl.trim() : '';

        if (offline) {
            var offClass = classifyUploadError(null, null, null, true);
            return {
                checkedAt: checkedAt,
                healthzUrl: null,
                reachable: false,
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: 'UNAVAILABLE',
                canProceed: false,
                classification: offClass.code,
                observedHttpStatus: null,
                shortLabel: offClass.shortLabel,
                detail: offClass.detail
            };
        }
        var healthzUrl = deriveHealthzUrl(rawInput);
        if (!healthzUrl) {
            var isInvalidNonEmpty = rawInput.length > 0;
            return {
                checkedAt: checkedAt,
                healthzUrl: null,
                reachable: false,
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: isInvalidNonEmpty ? 'UNAVAILABLE' : 'UNKNOWN',
                canProceed: !isInvalidNonEmpty,
                classification: isInvalidNonEmpty ? 'INVALID_UPLOAD_ENDPOINT' : 'UNCONFIGURED',
                observedHttpStatus: null,
                shortLabel: isInvalidNonEmpty ? 'Địa chỉ cổng tải lên không hợp lệ' : 'Chưa xác minh cổng tải lên',
                detail: ''
            };
        }
        if (!fetchFn) {
            return {
                checkedAt: checkedAt,
                healthzUrl: healthzUrl,
                reachable: false,
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: 'UNKNOWN',
                canProceed: true,
                classification: 'UNCONFIGURED',
                observedHttpStatus: null,
                shortLabel: 'Chưa xác minh cổng tải lên',
                detail: ''
            };
        }

        var controller = typeof AbortController === 'function' ? new AbortController() : null;
        var timedOut = false;
        var timerId = null;
        if (controller) {
            timerId = setTimeout(function () {
                timedOut = true;
                try { controller.abort(); } catch (_) {}
            }, timeoutMs);
        }
        try {
            var init = {
                method: 'GET',
                mode: 'cors',
                cache: 'no-store',
                headers: { 'Accept': 'application/json' }
            };
            if (controller) init.signal = controller.signal;
            var res = await fetchFn(healthzUrl, init);
            if (res && res.type === 'opaque') {
                return {
                    checkedAt: checkedAt,
                    healthzUrl: healthzUrl,
                    reachable: false,
                    validHealthPayload: false,
                    acceptingUploads: null,
                    protocolVersion: null,
                    protocolCompatible: null,
                    workerId: null,
                    activeTransfers: null,
                    readinessState: 'UNKNOWN',
                    canProceed: false,
                    classification: 'OPAQUE_RESPONSE',
                    observedHttpStatus: null,
                    shortLabel: 'Không xác minh được cổng tải lên',
                    detail: 'Phản hồi bị ẩn (opaque) — không dùng làm bằng chứng kết nối hợp lệ.'
                };
            }
            var status = res && typeof res.status === 'number' ? res.status : 0;
            if (res && res.ok) {
                var okBody = '';
                try {
                    if (typeof res.text === 'function') {
                        okBody = await res.text();
                    } else if (typeof res.json === 'function') {
                        okBody = JSON.stringify(await res.json());
                    }
                } catch (_) {
                    okBody = '';
                }
                var evaluated = parseWorkerHealthzResponse(status || 200, okBody);
                return Object.assign({
                    checkedAt: checkedAt,
                    healthzUrl: healthzUrl,
                    reachable: true,
                    observedHttpStatus: status || 200
                }, evaluated);
            }
            // Optional public /api/worker/healthz route may not be forwarded on tunnels exposing only /api/worker/uploads*
            if (status === 404 || status === 405) {
                return {
                    checkedAt: checkedAt,
                    healthzUrl: healthzUrl,
                    reachable: false,
                    validHealthPayload: false,
                    acceptingUploads: null,
                    protocolVersion: null,
                    protocolCompatible: null,
                    workerId: null,
                    activeTransfers: null,
                    readinessState: 'UNKNOWN',
                    canProceed: true,
                    classification: 'HEALTH_ROUTE_UNAVAILABLE',
                    observedHttpStatus: status,
                    shortLabel: 'Chưa xác minh cổng tải lên',
                    detail: 'Cổng kiểm tra sức khỏe công khai không khả dụng (HTTP ' + status + '); cổng tải lên có thể vẫn hoạt động.'
                };
            }
            var body = '';
            try { body = res && typeof res.text === 'function' ? await res.text() : ''; } catch (_) {}
            var cErr = classifyUploadError(null, status, body, false);
            if (status === 429) {
                return {
                    checkedAt: checkedAt,
                    healthzUrl: healthzUrl,
                    reachable: true,
                    validHealthPayload: false,
                    acceptingUploads: false,
                    protocolVersion: null,
                    protocolCompatible: null,
                    workerId: null,
                    activeTransfers: null,
                    readinessState: 'BUSY',
                    canProceed: false,
                    classification: cErr.code,
                    observedHttpStatus: 429,
                    shortLabel: cErr.shortLabel,
                    detail: cErr.detail
                };
            }
            return {
                checkedAt: checkedAt,
                healthzUrl: healthzUrl,
                reachable: false,
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: 'UNAVAILABLE',
                canProceed: false,
                classification: cErr.code,
                observedHttpStatus: cErr.observedHttpStatus,
                shortLabel: cErr.shortLabel,
                detail: cErr.detail
            };
        } catch (err) {
            var effectiveErr = timedOut ? Object.assign(new Error('Timeout'), { code: 'REQUEST_TIMEOUT' }) : err;
            var classified = classifyUploadError(effectiveErr, null, null, false);
            return {
                checkedAt: checkedAt,
                healthzUrl: healthzUrl,
                reachable: false,
                validHealthPayload: false,
                acceptingUploads: null,
                protocolVersion: null,
                protocolCompatible: null,
                workerId: null,
                activeTransfers: null,
                readinessState: 'UNAVAILABLE',
                canProceed: false,
                classification: classified.code,
                observedHttpStatus: classified.observedHttpStatus,
                shortLabel: classified.shortLabel,
                detail: classified.detail
            };
        } finally {
            if (timerId !== null) clearTimeout(timerId);
        }
    }

    function computeRetryDelayMs(attempt, retryAfterMs, retryDelaysOverride, randomFn) {
        if (typeof retryAfterMs === 'number' && isFinite(retryAfterMs) && retryAfterMs > 0) {
            return retryAfterMs;
        }
        var table = Array.isArray(retryDelaysOverride) && retryDelaysOverride.length > 0
            ? retryDelaysOverride
            : RETRY_DELAYS_MS;
        var base = table[Math.min(Math.max(0, attempt - 1), table.length - 1)];
        var rand = typeof randomFn === 'function' ? randomFn() : Math.random();
        var jitterFactor = 0.85 + (Math.max(0, Math.min(1, rand)) * 0.30);
        return Math.max(50, Math.round(base * jitterFactor));
    }

    async function readSliceAsUint8Array(slice) {
        if (!slice) return new Uint8Array(0);
        if (slice instanceof Uint8Array) return slice;
        if (typeof slice.arrayBuffer === 'function') {
            var ab = await slice.arrayBuffer();
            return new Uint8Array(ab);
        }
        if (typeof FileReader === 'function') {
            return await new Promise(function (resolve, reject) {
                var reader = new FileReader();
                reader.onload = function () { resolve(new Uint8Array(reader.result)); };
                reader.onerror = function () { reject(new Error('Không thể đọc dữ liệu tệp gốc để tính mã xác thực.')); };
                reader.readAsArrayBuffer(slice);
            });
        }
        throw new Error('Trình duyệt không hỗ trợ đọc từng phần tệp gốc.');
    }

    /**
     * Streams the entire source file in bounded 4 MiB slices to compute complete FIPS 180-4 SHA-256
     * without loading multi-GB files into memory, reporting truthful progress.
     */
    async function computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn) {
        if (!file || typeof file.slice !== 'function') {
            throw new Error('Không thể đọc tệp gốc để tính mã xác thực SHA-256.');
        }
        var total = Number(file.size) || 0;
        var hasher = createStreamingSha256();
        var offset = 0;
        if (typeof onHashProgress === 'function') {
            onHashProgress(0, total);
        }
        while (offset < total) {
            if (typeof isAbortedFn === 'function' && isAbortedFn()) {
                return null;
            }
            var end = Math.min(total, offset + HASH_SLICE_BYTES);
            var chunk = await readSliceAsUint8Array(file.slice(offset, end));
            hasher.update(chunk);
            offset = end;
            if (typeof onHashProgress === 'function') {
                onHashProgress(offset, total);
            }
        }
        return hasher.digestHex();
    }

    function computeSha256WithOptionalWebWorker(file, onHashProgress, isAbortedFn, useWebWorker, customWorkerCtor) {
        var WorkerImpl = typeof customWorkerCtor === 'function'
            ? customWorkerCtor
            : (typeof Worker === 'function' ? Worker : null);
        var isBrowserBlob = typeof Blob !== 'undefined' && file instanceof Blob;
        var canUseWorker = useWebWorker !== false
            && typeof WorkerImpl === 'function'
            && (typeof customWorkerCtor === 'function' || (typeof window !== 'undefined' && isBrowserBlob));
        if (!canUseWorker) {
            return computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn);
        }
        if (typeof isAbortedFn === 'function' && isAbortedFn()) {
            return Promise.resolve(null);
        }
        return new Promise(function (resolve, reject) {
            var worker;
            try {
                worker = new WorkerImpl(HASH_WORKER_URL);
            } catch (_) {
                computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn).then(resolve, reject);
                return;
            }
            var reqId = String(Date.now()) + '-' + Math.random().toString(36).slice(2, 8);
            var settled = false;
            var cleanup = function () {
                clearInterval(pollAbort);
                try {
                    if (worker && typeof worker.terminate === 'function') worker.terminate();
                } catch (_) {}
            };
            var pollAbort = setInterval(function () {
                if (!settled && typeof isAbortedFn === 'function' && isAbortedFn()) {
                    settled = true;
                    cleanup();
                    resolve(null);
                }
            }, 80);

            worker.onmessage = function (ev) {
                if (settled) return;
                if (typeof isAbortedFn === 'function' && isAbortedFn()) {
                    settled = true;
                    cleanup();
                    resolve(null);
                    return;
                }
                var msg = ev && ev.data ? ev.data : {};
                if (msg.id !== reqId) return;
                if (msg.type === 'progress') {
                    if (typeof onHashProgress === 'function') {
                        onHashProgress(msg.hashedBytes, msg.totalBytes);
                    }
                } else if (msg.type === 'done') {
                    settled = true;
                    cleanup();
                    resolve(msg.sha256Hex);
                } else if (msg.type === 'error') {
                    settled = true;
                    cleanup();
                    computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn).then(resolve, reject);
                }
            };
            worker.onerror = function () {
                if (settled) return;
                settled = true;
                cleanup();
                computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn).then(resolve, reject);
            };
            try {
                worker.postMessage({ id: reqId, file: file, sliceBytes: HASH_SLICE_BYTES });
            } catch (_) {
                settled = true;
                cleanup();
                computeStreamingFullFileSha256Hex(file, onHashProgress, isAbortedFn).then(resolve, reject);
            }
        });
    }

    function createTusUploadTask(options) {
        if (!options || !options.file || !options.capability) {
            throw new Error('createTusUploadTask requires file and capability.');
        }
        var file = options.file;
        var cap = Object.assign({}, options.capability);
        var fetchFn = options.fetch || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        if (!fetchFn) {
            throw new Error('Fetch API is unavailable.');
        }
        var chunkSize = Math.max(16, Number(cap.chunkSizeBytes) || DEFAULT_CHUNK_BYTES);
        var maxRetries = typeof options.maxRetries === 'number' ? options.maxRetries : DEFAULT_MAX_RETRIES;
        var requestTimeoutMs = typeof options.requestTimeoutMs === 'number' && options.requestTimeoutMs > 0
            ? options.requestTimeoutMs
            : DEFAULT_REQUEST_TIMEOUT_MS;
        var retryDelaysOverride = Array.isArray(options.retryDelaysMs) ? options.retryDelaysMs : null;
        var randomFn = typeof options.random === 'function' ? options.random : Math.random;
        var nowFn = typeof options.now === 'function' ? options.now : Date.now;
        var sleepFn = typeof options.sleep === 'function'
            ? options.sleep
            : function (ms) {
                return new Promise(function (resolve) {
                    var done = false;
                    var finish = function () {
                        if (done) return;
                        done = true;
                        clearTimeout(timer);
                        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
                            window.removeEventListener('online', onOnline);
                        }
                        resolve();
                    };
                    var onOnline = function () { finish(); };
                    var timer = setTimeout(finish, ms);
                    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
                        window.addEventListener('online', onOnline, { once: true });
                    }
                });
            };
        var onProgress = typeof options.onProgress === 'function' ? options.onProgress : function () {};
        var onRefreshToken = typeof options.onRefreshToken === 'function' ? options.onRefreshToken : null;
        var cachedSha256Hex = (typeof options.cachedSha256Hex === 'string' && /^[0-9a-f]{64}$/i.test(options.cachedSha256Hex.trim()))
            ? options.cachedSha256Hex.trim().toLowerCase()
            : null;
        var useWebWorker = options.useWebWorker !== false;
        var customWorkerCtor = typeof options.Worker === 'function' ? options.Worker : null;

        var aborted = false;
        var paused = false;
        var activeController = null;
        var startedMs = 0;
        var bytesTransferredThisRun = 0;
        var contentSha256Hex = cachedSha256Hex;

        function buildBaseEndpoint() {
            return String(cap.uploadEndpointUrl || '/api/worker/uploads').replace(/\/+$/, '');
        }

        function buildItemUrl() {
            return buildBaseEndpoint() + '/' + encodeURIComponent(cap.intakeId);
        }

        function authHeaders(extra) {
            var base = {
                'Tus-Resumable': TUS_VERSION,
                'Authorization': 'Bearer ' + cap.bearerToken
            };
            if (contentSha256Hex) {
                base['X-Upload-Content-Sha256'] = contentSha256Hex;
            }
            return Object.assign(base, extra || {});
        }

        function isTokenNearExpiry() {
            if (!cap.tokenExpiresAt) return false;
            var expMs = Date.parse(cap.tokenExpiresAt);
            if (!isFinite(expMs)) return false;
            return (expMs - nowFn()) <= TOKEN_REFRESH_MARGIN_MS;
        }

        async function refreshTokenIfPossible() {
            if (!onRefreshToken) {
                var noRefreshErr = new Error('Phiên tải lên đã hết hạn mã xác thực và không thể làm mới.');
                noRefreshErr.fatal = true;
                noRefreshErr.code = 'TOKEN_REFRESH_UNAVAILABLE';
                throw noRefreshErr;
            }
            var refreshed = await onRefreshToken(cap.intakeId);
            if (!refreshed || !refreshed.bearerToken) {
                var err = new Error('Phiên đăng nhập quản trị đã hết hạn. Đăng nhập lại ở tab mới rồi bấm "Tiếp tục" (không cần chọn lại tệp).');
                err.fatal = true;
                err.code = 'SESSION_EXPIRED';
                throw err;
            }
            cap.bearerToken = refreshed.bearerToken;
            if (refreshed.tokenExpiresAt) cap.tokenExpiresAt = refreshed.tokenExpiresAt;
            if (typeof refreshed.currentOffsetBytes === 'number' && isFinite(refreshed.currentOffsetBytes)) {
                cap.currentOffsetBytes = Math.max(Number(cap.currentOffsetBytes) || 0, refreshed.currentOffsetBytes);
            }
            return cap.bearerToken;
        }

        async function fetchWithTimeout(url, init) {
            var controller = typeof AbortController === 'function' ? new AbortController() : null;
            activeController = controller;
            var timedOut = false;
            var timeoutId = null;
            if (controller && requestTimeoutMs > 0) {
                timeoutId = setTimeout(function () {
                    timedOut = true;
                    try { controller.abort(); } catch (_) {}
                }, requestTimeoutMs);
            }
            try {
                var effectiveInit = Object.assign({}, init);
                if (controller) {
                    effectiveInit.signal = controller.signal;
                }
                return await fetchFn(url, effectiveInit);
            } catch (err) {
                if (timedOut) {
                    var tErr = new Error('Kết nối tới máy xử lý bị quá thời gian phản hồi.');
                    tErr.transient = true;
                    tErr.code = 'REQUEST_TIMEOUT';
                    throw tErr;
                }
                throw err;
            } finally {
                if (timeoutId !== null) clearTimeout(timeoutId);
                if (activeController === controller) activeController = null;
            }
        }

        async function sendWithTokenRefresh(url, init) {
            if (isTokenNearExpiry() && onRefreshToken) {
                await refreshTokenIfPossible();
                init = Object.assign({}, init, {
                    headers: Object.assign({}, init.headers, { 'Authorization': 'Bearer ' + cap.bearerToken })
                });
            }
            var res = await fetchWithTimeout(url, init);
            if (res.status === 401 && onRefreshToken) {
                await refreshTokenIfPossible();
                var retryInit = Object.assign({}, init, {
                    headers: Object.assign({}, init.headers, { 'Authorization': 'Bearer ' + cap.bearerToken })
                });
                res = await fetchWithTimeout(url, retryInit);
            }
            return res;
        }

        function isRetryableStatus(status) {
            return status === 408 || status === 429 || status === 499
                || status === 500 || status === 502 || status === 503 || status === 504 || status === 524 || status === 530;
        }

        async function initializeOrDiscoverOffsetOnce() {
            if (Number(cap.currentOffsetBytes) > 0) {
                var headRes = await sendWithTokenRefresh(buildItemUrl(), {
                    method: 'HEAD',
                    headers: authHeaders()
                });
                if (headRes.status === 409) {
                    var headMismatchErr = new Error(
                        'Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đang tải dở — vui lòng chọn đúng tệp MP4 ban đầu để tiếp tục.'
                    );
                    headMismatchErr.fatal = true;
                    headMismatchErr.code = 'RESUME_FILE_MISMATCH';
                    throw headMismatchErr;
                }
                if (headRes.ok) {
                    var headOff = Number(headRes.headers.get('Upload-Offset'));
                    if (isFinite(headOff) && headOff >= 0) {
                        return headOff;
                    }
                } else if (isRetryableStatus(headRes.status)) {
                    var hInfo = parseServerErrorInfo(headRes.status, '');
                    var hErr = new Error(hInfo.message);
                    hErr.transient = true;
                    hErr.status = headRes.status;
                    hErr.retryAfterMs = parseRetryAfterMs(headRes.headers && headRes.headers.get ? headRes.headers.get('Retry-After') : null);
                    throw hErr;
                }
            }
            var postRes = await sendWithTokenRefresh(buildBaseEndpoint(), {
                method: 'POST',
                headers: authHeaders({ 'Upload-Length': String(file.size) })
            });
            if (postRes.status === 409) {
                var postMismatchErr = new Error(
                    'Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đã đăng ký.'
                );
                postMismatchErr.fatal = true;
                postMismatchErr.code = 'RESUME_FILE_MISMATCH';
                throw postMismatchErr;
            }
            if (!postRes.ok) {
                var errTxt = '';
                try { errTxt = await postRes.text(); } catch (_) {}
                var info = parseServerErrorInfo(postRes.status, errTxt);
                var err = new Error(info.message);
                err.status = postRes.status;
                err.code = info.code;
                if (isRetryableStatus(postRes.status)) {
                    err.transient = true;
                    err.retryAfterMs = parseRetryAfterMs(postRes.headers && postRes.headers.get ? postRes.headers.get('Retry-After') : null);
                } else {
                    err.fatal = true;
                }
                throw err;
            }
            var off = Number(postRes.headers.get('Upload-Offset'));
            return isFinite(off) && off >= 0 ? off : 0;
        }

        async function initializeOrDiscoverOffsetWithRetry() {
            var attempt = 0;
            while (true) {
                if (aborted) return null;
                if (paused) return null;
                try {
                    return await initializeOrDiscoverOffsetOnce();
                } catch (err) {
                    if (aborted || paused) return null;
                    if (err && err.fatal) throw err;
                    attempt += 1;
                    if (attempt > maxRetries) throw err;
                    var delay = computeRetryDelayMs(attempt, err && err.retryAfterMs, retryDelaysOverride, randomFn);
                    var classifiedInit = classifyUploadError(err, err && err.status, err && err.message);
                    emitProgress(Number(cap.currentOffsetBytes) || 0, 'WAITING_RETRY', {
                        retryAttempt: attempt,
                        maxRetries: maxRetries,
                        retryDelayMs: delay,
                        retryReason: classifiedInit.shortLabel,
                        retryCode: classifiedInit.code,
                        retryDetail: classifiedInit.detail,
                        observedHttpStatus: classifiedInit.observedHttpStatus
                    });
                    await sleepFn(delay);
                }
            }
        }

        async function queryAuthoritativeOffset() {
            var res = await sendWithTokenRefresh(buildItemUrl(), {
                method: 'HEAD',
                headers: authHeaders()
            });
            if (res.status === 409) {
                var mismatchErr = new Error('Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đang tải dở — vui lòng chọn đúng tệp MP4 ban đầu để tiếp tục.');
                mismatchErr.fatal = true;
                mismatchErr.code = 'RESUME_FILE_MISMATCH';
                throw mismatchErr;
            }
            if (!res.ok) {
                var info = parseServerErrorInfo(res.status, '');
                var err = new Error(info.message);
                err.status = res.status;
                err.retryAfterMs = parseRetryAfterMs(res.headers && res.headers.get ? res.headers.get('Retry-After') : null);
                if (!isRetryableStatus(res.status)) err.fatal = true;
                throw err;
            }
            var off = Number(res.headers.get('Upload-Offset'));
            if (!isFinite(off) || off < 0) {
                throw new Error('Máy xử lý không trả về vị trí truyền tệp hợp lệ.');
            }
            return off;
        }

        function emitProgress(offset, stateName, extra) {
            var elapsedSec = startedMs > 0 ? Math.max(0.25, (nowFn() - startedMs) / 1000) : 0;
            var speedBps = (elapsedSec > 0 && bytesTransferredThisRun > 0) ? (bytesTransferredThisRun / elapsedSec) : 0;
            var pct = file.size > 0 ? Math.min(100, Math.round((offset * 100) / file.size)) : 100;
            onProgress(Object.assign({
                intakeId: cap.intakeId,
                uploadedBytes: offset,
                totalBytes: file.size,
                percent: pct,
                speedBytesPerSec: speedBps,
                state: stateName,
                contentSha256: contentSha256Hex
            }, extra || {}));
        }

        async function start() {
            aborted = false;
            paused = false;

            // Step 1: Compute streaming full-file SHA-256 ONCE per retained File object (reuse on retry/resume)
            if (!contentSha256Hex) {
                contentSha256Hex = await computeSha256WithOptionalWebWorker(
                    file,
                    function (hashedBytes, totalBytes) {
                        var hashPct = totalBytes > 0 ? Math.min(100, Math.round((hashedBytes * 100) / totalBytes)) : 100;
                        onProgress({
                            intakeId: cap.intakeId,
                            state: 'HASHING_SOURCE',
                            hashedBytes: hashedBytes,
                            uploadedBytes: Number(cap.currentOffsetBytes) || 0,
                            totalBytes: totalBytes,
                            percent: hashPct,
                            speedBytesPerSec: 0
                        });
                    },
                    function () { return aborted || paused; },
                    useWebWorker,
                    customWorkerCtor
                );
                if (!contentSha256Hex) {
                    return { intakeId: cap.intakeId, completed: false, cancelled: aborted, paused: paused, offset: Number(cap.currentOffsetBytes) || 0 };
                }
            }

            // Step 2: Initialize or discover authoritative offset WITH bounded retries (fixes 0-byte outage stall)
            startedMs = nowFn();
            bytesTransferredThisRun = 0;
            var offset = await initializeOrDiscoverOffsetWithRetry();
            if (offset === null) {
                return { intakeId: cap.intakeId, completed: false, cancelled: aborted, paused: paused, offset: Number(cap.currentOffsetBytes) || 0, contentSha256: contentSha256Hex };
            }
            cap.currentOffsetBytes = offset;
            emitProgress(offset, offset >= file.size ? 'SOURCE_RECEIVED' : 'RECEIVING_SOURCE');

            while (offset < file.size) {
                if (aborted) {
                    emitProgress(offset, 'CANCELLED');
                    return { intakeId: cap.intakeId, completed: false, cancelled: true, offset: offset, contentSha256: contentSha256Hex };
                }
                if (paused) {
                    emitProgress(offset, 'INTERRUPTED_RESUMABLE');
                    return { intakeId: cap.intakeId, completed: false, paused: true, offset: offset, contentSha256: contentSha256Hex };
                }

                var end = Math.min(file.size, offset + chunkSize);
                var slice = file.slice(offset, end);
                var attempt = 0;
                var chunkDone = false;

                while (!chunkDone) {
                    if (aborted) {
                        emitProgress(offset, 'CANCELLED');
                        return { intakeId: cap.intakeId, completed: false, cancelled: true, offset: offset, contentSha256: contentSha256Hex };
                    }
                    try {
                        var res = await sendWithTokenRefresh(buildItemUrl(), {
                            method: 'PATCH',
                            headers: authHeaders({
                                'Content-Type': 'application/offset+octet-stream',
                                'Upload-Offset': String(offset)
                            }),
                            body: slice
                        });

                        if (res.status === 204 || res.ok) {
                            var serverOff = Number(res.headers.get('Upload-Offset'));
                            var nextOffset = isFinite(serverOff) && serverOff >= offset ? serverOff : end;
                            bytesTransferredThisRun += Math.max(0, nextOffset - offset);
                            offset = nextOffset;
                            cap.currentOffsetBytes = offset;
                            emitProgress(offset, offset >= file.size ? 'SOURCE_RECEIVED' : 'RECEIVING_SOURCE');
                            chunkDone = true;
                        } else if (res.status === 409) {
                            var conflictBody = '';
                            try { conflictBody = await res.text(); } catch (_) {}
                            if (conflictBody && (conflictBody.indexOf('RESUME_FILE_MISMATCH') >= 0 || conflictBody.indexOf('MISSING_CONTENT_IDENTITY') >= 0)) {
                                var mismatchErr = new Error('Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đang tải dở — vui lòng chọn đúng tệp MP4 ban đầu để tiếp tục.');
                                mismatchErr.fatal = true;
                                mismatchErr.code = 'RESUME_FILE_MISMATCH';
                                throw mismatchErr;
                            }
                            offset = await queryAuthoritativeOffset();
                            cap.currentOffsetBytes = offset;
                            chunkDone = true;
                        } else if (!isRetryableStatus(res.status)) {
                            var fatalTxt = '';
                            try { fatalTxt = await res.text(); } catch (_) {}
                            var fatalInfo = parseServerErrorInfo(res.status, fatalTxt);
                            var fatalErr = new Error(fatalInfo.message);
                            fatalErr.fatal = true;
                            fatalErr.status = res.status;
                            fatalErr.code = fatalInfo.code;
                            throw fatalErr;
                        } else {
                            var transientTxt = '';
                            try { transientTxt = await res.text(); } catch (_) {}
                            var tInfo = parseServerErrorInfo(res.status, transientTxt);
                            var transientErr = new Error(tInfo.message);
                            transientErr.transient = true;
                            transientErr.status = res.status;
                            transientErr.code = tInfo.code;
                            transientErr.retryAfterMs = parseRetryAfterMs(res.headers && res.headers.get ? res.headers.get('Retry-After') : null);
                            throw transientErr;
                        }
                    } catch (err) {
                        if (aborted || paused) {
                            break;
                        }
                        if (err && err.fatal) {
                            emitProgress(offset, 'INTERRUPTED_RESUMABLE');
                            throw err;
                        }
                        attempt += 1;
                        if (attempt > maxRetries) {
                            emitProgress(offset, 'INTERRUPTED_RESUMABLE');
                            throw err;
                        }
                        var delay = computeRetryDelayMs(attempt, err && err.retryAfterMs, retryDelaysOverride, randomFn);
                        var classifiedPatch = classifyUploadError(err, err && err.status, err && err.message);
                        emitProgress(offset, 'WAITING_RETRY', {
                            retryAttempt: attempt,
                            maxRetries: maxRetries,
                            retryDelayMs: delay,
                            retryReason: classifiedPatch.shortLabel,
                            retryCode: classifiedPatch.code,
                            retryDetail: classifiedPatch.detail,
                            observedHttpStatus: classifiedPatch.observedHttpStatus
                        });
                        await sleepFn(delay);
                        try {
                            offset = await queryAuthoritativeOffset();
                            cap.currentOffsetBytes = offset;
                            if (offset >= end) {
                                chunkDone = true;
                            } else {
                                slice = file.slice(offset, Math.min(file.size, offset + chunkSize));
                            }
                        } catch (resyncErr) {
                            if (resyncErr && resyncErr.fatal) {
                                emitProgress(offset, 'INTERRUPTED_RESUMABLE');
                                throw resyncErr;
                            }
                        }
                    }
                }
            }

            emitProgress(offset, 'SOURCE_RECEIVED');
            return { intakeId: cap.intakeId, completed: true, offset: offset, contentSha256: contentSha256Hex };
        }

        function pause() {
            paused = true;
            if (activeController) {
                try { activeController.abort(); } catch (_) {}
            }
        }

        async function cancelAndDelete() {
            aborted = true;
            if (activeController) {
                try { activeController.abort(); } catch (_) {}
            }
            try {
                await sendWithTokenRefresh(buildItemUrl(), {
                    method: 'DELETE',
                    headers: authHeaders()
                });
            } catch (_) {
                // Best-effort remote partial deletion; DB cancel remains authoritative
            }
        }

        return {
            start: start,
            pause: pause,
            cancelAndDelete: cancelAndDelete
        };
    }

    var api = {
        TUS_VERSION: TUS_VERSION,
        DEFAULT_CHUNK_BYTES: DEFAULT_CHUNK_BYTES,
        HASH_SLICE_BYTES: HASH_SLICE_BYTES,
        DEFAULT_MAX_RETRIES: DEFAULT_MAX_RETRIES,
        HASH_WORKER_URL: HASH_WORKER_URL,
        parseRetryAfterMs: parseRetryAfterMs,
        parseServerErrorInfo: parseServerErrorInfo,
        classifyUploadError: classifyUploadError,
        deriveHealthzUrl: deriveHealthzUrl,
        probeUploadConnectivity: probeUploadConnectivity,
        createStreamingSha256: createStreamingSha256,
        computeStreamingFullFileSha256Hex: computeStreamingFullFileSha256Hex,
        computeSha256WithOptionalWebWorker: computeSha256WithOptionalWebWorker,
        createTusUploadTask: createTusUploadTask
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = api;
    }
    if (root) {
        root.ScreenAdminTusUploader = api;
    }
})(typeof window !== 'undefined' ? window : globalThis);
