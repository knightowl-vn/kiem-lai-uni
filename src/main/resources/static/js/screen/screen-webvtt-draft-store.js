/**
 * Versioned Local Draft Persistence, Atomic Conflict Control & JSON Backup Module
 * for Kiem Lai Universe Subtitle Studio (MS08-H5-SUBTITLE-DRAFT-RECOVERY01).
 *
 * Responsibilities:
 * - Strict account, title, entry, subtitle-track / local-create-draft isolation
 *   (refuses shared anonymous namespace for authenticated persistence).
 * - Synchronous pure-JS SHA-256 source content fingerprinting (works on HTTP, HTTPS, Node.js).
 * - Atomic IndexedDB readwrite transactions with revision compare-and-swap (prevents
 *   silent last-writer-wins concurrent-tab overwrites).
 * - Untrusted payload validation & sanitization for both IndexedDB records and JSON backups.
 * - Bounded payload size (4 MiB) and bounded per-account draft retention (50 drafts).
 * - Optional BroadcastChannel advisory notifications (never the sole correctness mechanism).
 * - Zero backend requests, zero external dependencies, UMD-compatible for browser & Node.js.
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(
            require('./screen-webvtt-formatter-core.js'),
            require('./screen-webvtt-editing-core.js')
        );
    } else {
        root.ScreenWebVttDraftStore = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenWebVttEditingCore
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (FormatterCore, EditingCore) {
    'use strict';

    var DRAFT_SCHEMA_VERSION = 1;
    var BACKUP_FORMAT = 'kiemlai.subtitle.draft.backup';
    var BACKUP_SCHEMA_VERSION = 1;

    var DB_NAME = 'kiemlai-subtitle-studio-drafts';
    var DB_VERSION = 1;
    var STORE_NAME = 'subtitle_drafts_v1';
    var INDEX_ENTRY_ACCOUNT = 'by_entry_account';
    var INDEX_ACCOUNT_SAVED_AT = 'by_account_savedAt';
    var BROADCAST_CHANNEL_NAME = 'kiemlai-subtitle-studio-drafts-v1';

    var MAX_DRAFT_PAYLOAD_BYTES = 4 * 1024 * 1024; // 4 MiB
    var MAX_ORIGINAL_RAW_VTT_BYTES = (FormatterCore && FormatterCore.MAX_WEBVTT_BYTES) || (2 * 1024 * 1024);
    var MAX_PENDING_TEXT_BYTES = 64 * 1024; // 64 KiB
    var MAX_DRAFTS_PER_ACCOUNT = 50;

    var SAFE_SCOPE_TOKEN_RE = /^[a-zA-Z0-9._-]{1,128}$/;
    var SHA256_FINGERPRINT_RE = /^sha256:[0-9a-f]{64}$/;
    var DANGEROUS_KEYS = { __proto__: true, constructor: true, prototype: true };

    // Precomputed SHA-256 round constants (FIPS 180-4)
    var SHA256_K = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    ];

    var localIdCounter = 0;

    function isPlainObject(val) {
        if (!val || typeof val !== 'object' || Array.isArray(val)) return false;
        var proto = Object.getPrototypeOf(val);
        return proto === Object.prototype || proto === null;
    }

    function hasOwn(obj, key) {
        return Object.prototype.hasOwnProperty.call(obj, key);
    }

    function encodeUtf8Bytes(str) {
        if (typeof TextEncoder !== 'undefined') {
            return new TextEncoder().encode(str);
        }
        var bytes = [];
        for (var i = 0; i < str.length; i++) {
            var code = str.charCodeAt(i);
            if (code >= 0xd800 && code <= 0xdbff && i + 1 < str.length) {
                var low = str.charCodeAt(i + 1);
                if (low >= 0xdc00 && low <= 0xdfff) {
                    code = 0x10000 + ((code - 0xd800) << 10) + (low - 0xdc00);
                    i++;
                }
            }
            if (code < 0x80) {
                bytes.push(code);
            } else if (code < 0x800) {
                bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f));
            } else if (code < 0x10000) {
                bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f));
            } else {
                bytes.push(
                    0xf0 | (code >> 18),
                    0x80 | ((code >> 12) & 0x3f),
                    0x80 | ((code >> 6) & 0x3f),
                    0x80 | (code & 0x3f)
                );
            }
        }
        return new Uint8Array(bytes);
    }

    function computeUtf8ByteLength(str) {
        if (typeof str !== 'string') return 0;
        if (FormatterCore && typeof FormatterCore.computeUtf8ByteLength === 'function') {
            return FormatterCore.computeUtf8ByteLength(str);
        }
        return encodeUtf8Bytes(str).length;
    }

    /**
     * Pure synchronous SHA-256 fingerprint over UTF-8 text (`sha256:<64 hex chars>`).
     * Works identically on HTTP, HTTPS, and Node.js without WebCrypto secure-context dependency.
     */
    function computeContentFingerprint(rawText) {
        var text = typeof rawText === 'string' ? rawText : '';
        var bytes = encodeUtf8Bytes(text);
        var bitLen = bytes.length * 8;

        // Pad message to 64-byte blocks: append 0x80, zero bytes, 64-bit big-endian bit length
        var paddedLen = (((bytes.length + 9 + 63) >> 6) << 6);
        var padded = new Uint8Array(paddedLen);
        padded.set(bytes);
        padded[bytes.length] = 0x80;

        var bitLenHi = Math.floor(bitLen / 0x100000000);
        var bitLenLo = bitLen >>> 0;
        padded[paddedLen - 8] = (bitLenHi >>> 24) & 0xff;
        padded[paddedLen - 7] = (bitLenHi >>> 16) & 0xff;
        padded[paddedLen - 6] = (bitLenHi >>> 8) & 0xff;
        padded[paddedLen - 5] = bitLenHi & 0xff;
        padded[paddedLen - 4] = (bitLenLo >>> 24) & 0xff;
        padded[paddedLen - 3] = (bitLenLo >>> 16) & 0xff;
        padded[paddedLen - 2] = (bitLenLo >>> 8) & 0xff;
        padded[paddedLen - 1] = bitLenLo & 0xff;

        var h0 = 0x6a09e667;
        var h1 = 0xbb67ae85;
        var h2 = 0x3c6ef372;
        var h3 = 0xa54ff53a;
        var h4 = 0x510e527f;
        var h5 = 0x9b05688c;
        var h6 = 0x1f83d9ab;
        var h7 = 0x5be0cd19;

        var w = new Int32Array(64);

        for (var offset = 0; offset < paddedLen; offset += 64) {
            for (var i = 0; i < 16; i++) {
                var j = offset + (i << 2);
                w[i] = ((padded[j] << 24) | (padded[j + 1] << 16) | (padded[j + 2] << 8) | padded[j + 3]) | 0;
            }
            for (var i2 = 16; i2 < 64; i2++) {
                var w15 = w[i2 - 15];
                var s0 = ((w15 >>> 7) | (w15 << 25)) ^ ((w15 >>> 18) | (w15 << 14)) ^ (w15 >>> 3);
                var w2 = w[i2 - 2];
                var s1 = ((w2 >>> 17) | (w2 << 15)) ^ ((w2 >>> 19) | (w2 << 13)) ^ (w2 >>> 10);
                w[i2] = (w[i2 - 16] + s0 + w[i2 - 7] + s1) | 0;
            }

            var a = h0;
            var b = h1;
            var c = h2;
            var d = h3;
            var e = h4;
            var f = h5;
            var g = h6;
            var h = h7;

            for (var r = 0; r < 64; r++) {
                var S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
                var ch = (e & f) ^ ((~e) & g);
                var temp1 = (h + S1 + ch + SHA256_K[r] + w[r]) | 0;
                var S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
                var maj = (a & b) ^ (a & c) ^ (b & c);
                var temp2 = (S0 + maj) | 0;

                h = g;
                g = f;
                f = e;
                e = (d + temp1) | 0;
                d = c;
                c = b;
                b = a;
                a = (temp1 + temp2) | 0;
            }

            h0 = (h0 + a) | 0;
            h1 = (h1 + b) | 0;
            h2 = (h2 + c) | 0;
            h3 = (h3 + d) | 0;
            h4 = (h4 + e) | 0;
            h5 = (h5 + f) | 0;
            h6 = (h6 + g) | 0;
            h7 = (h7 + h) | 0;
        }

        function toHex32(val) {
            return ('00000000' + (val >>> 0).toString(16)).slice(-8);
        }

        return 'sha256:' + toHex32(h0) + toHex32(h1) + toHex32(h2) + toHex32(h3)
            + toHex32(h4) + toHex32(h5) + toHex32(h6) + toHex32(h7);
    }

    function normalizeScopeToken(val) {
        if (val === null || val === undefined) return null;
        var s = String(val).trim();
        if (!s || !SAFE_SCOPE_TOKEN_RE.test(s) || DANGEROUS_KEYS[s]) return null;
        return s;
    }

    function generateRandomSuffix() {
        localIdCounter++;
        var hex = '';
        try {
            if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
                var arr = new Uint8Array(6);
                crypto.getRandomValues(arr);
                for (var i = 0; i < arr.length; i++) {
                    hex += ('0' + arr[i].toString(16)).slice(-2);
                }
                return hex;
            }
        } catch (_) {
            // Fall through to deterministic-safe fallback
        }
        return Math.floor(Math.random() * 0xffffffff).toString(16) + '_' + localIdCounter;
    }

    function generateLocalDraftId() {
        return 'ld_' + Date.now().toString(36) + '_' + generateRandomSuffix();
    }

    function generateTabId() {
        return 'tab_' + Date.now().toString(36) + '_' + generateRandomSuffix();
    }

    function buildEntryAccountScope(accountId, titleId, entryId) {
        var acct = normalizeScopeToken(accountId);
        var title = normalizeScopeToken(titleId);
        var entry = normalizeScopeToken(entryId);
        if (!acct || !title || !entry) return null;
        return 'v1|acct:' + acct + '|title:' + title + '|entry:' + entry;
    }

    function buildExistingDraftKey(params) {
        if (!params) return null;
        var scope = buildEntryAccountScope(params.accountId, params.titleId, params.entryId);
        var sub = normalizeScopeToken(params.subtitleId);
        if (!scope || !sub) return null;
        return scope + '|sub:' + sub;
    }

    function buildCreateDraftKey(params) {
        if (!params) return null;
        var scope = buildEntryAccountScope(params.accountId, params.titleId, params.entryId);
        var localId = normalizeScopeToken(params.localDraftId);
        if (!scope || !localId) return null;
        return scope + '|create:' + localId;
    }

    function sanitizeShortString(val, maxLen, allowNewlines) {
        if (val === null || val === undefined) return null;
        if (typeof val !== 'string') return undefined;
        if (val.indexOf('\0') >= 0) return undefined;
        if (!allowNewlines && /[\r\n]/.test(val)) return undefined;
        if (val.length > maxLen) return undefined;
        return val;
    }

    function validatePendingInputs(rawPending, cueByKey) {
        if (rawPending === null || rawPending === undefined) {
            return { valid: true, value: null };
        }
        if (!isPlainObject(rawPending)) {
            return { valid: false, error: 'Trạng thái dữ liệu đang nhập trong bản nháp không hợp lệ.' };
        }
        var allowedKeys = {
            cueKey: true,
            textDirty: true,
            textValue: true,
            hasInvalidTextDraft: true,
            textError: true,
            timingDirty: true,
            startValue: true,
            endValue: true,
            hasInvalidTimingDraft: true,
            timingError: true
        };
        var keys = Object.keys(rawPending);
        for (var k = 0; k < keys.length; k++) {
            if (DANGEROUS_KEYS[keys[k]] || !allowedKeys[keys[k]]) {
                return { valid: false, error: 'Trạng thái dữ liệu đang nhập chứa trường không được hỗ trợ.' };
            }
        }

        var cueKey = null;
        if (rawPending.cueKey !== null && rawPending.cueKey !== undefined) {
            if (typeof rawPending.cueKey !== 'string' || !cueByKey[rawPending.cueKey]) {
                return { valid: false, error: 'Dữ liệu đang nhập tham chiếu câu phụ đề không tồn tại.' };
            }
            cueKey = rawPending.cueKey;
        }

        var textDirty = !!rawPending.textDirty;
        var hasInvalidTextDraft = !!rawPending.hasInvalidTextDraft;
        var timingDirty = !!rawPending.timingDirty;
        var hasInvalidTimingDraft = !!rawPending.hasInvalidTimingDraft;

        var textValue = '';
        if (rawPending.textValue !== undefined && rawPending.textValue !== null) {
            if (typeof rawPending.textValue !== 'string' || rawPending.textValue.indexOf('\0') >= 0
                || computeUtf8ByteLength(rawPending.textValue) > MAX_PENDING_TEXT_BYTES) {
                return { valid: false, error: 'Lời thoại đang nhập trong bản nháp không hợp lệ hoặc quá lớn.' };
            }
            textValue = rawPending.textValue;
        }

        var textError = '';
        if (rawPending.textError !== undefined && rawPending.textError !== null) {
            var checkedTextErr = sanitizeShortString(rawPending.textError, 512, false);
            if (checkedTextErr === undefined) {
                return { valid: false, error: 'Thông báo lỗi lời thoại trong bản nháp không hợp lệ.' };
            }
            textError = checkedTextErr || '';
        }

        var startValue = '';
        if (rawPending.startValue !== undefined && rawPending.startValue !== null) {
            var checkedStart = sanitizeShortString(rawPending.startValue, 64, false);
            if (checkedStart === undefined) {
                return { valid: false, error: 'Mốc bắt đầu đang nhập trong bản nháp không hợp lệ.' };
            }
            startValue = checkedStart || '';
        }

        var endValue = '';
        if (rawPending.endValue !== undefined && rawPending.endValue !== null) {
            var checkedEnd = sanitizeShortString(rawPending.endValue, 64, false);
            if (checkedEnd === undefined) {
                return { valid: false, error: 'Mốc kết thúc đang nhập trong bản nháp không hợp lệ.' };
            }
            endValue = checkedEnd || '';
        }

        var timingError = '';
        if (rawPending.timingError !== undefined && rawPending.timingError !== null) {
            var checkedTimingErr = sanitizeShortString(rawPending.timingError, 512, false);
            if (checkedTimingErr === undefined) {
                return { valid: false, error: 'Thông báo lỗi mốc thời gian trong bản nháp không hợp lệ.' };
            }
            timingError = checkedTimingErr || '';
        }

        if (!textDirty && !hasInvalidTextDraft && !timingDirty && !hasInvalidTimingDraft) {
            return { valid: true, value: null };
        }

        return {
            valid: true,
            value: {
                cueKey: cueKey,
                textDirty: textDirty,
                textValue: textValue,
                hasInvalidTextDraft: hasInvalidTextDraft,
                textError: textError,
                timingDirty: timingDirty,
                startValue: startValue,
                endValue: endValue,
                hasInvalidTimingDraft: hasInvalidTimingDraft,
                timingError: timingError
            }
        };
    }

    function validateCreateMeta(rawMeta) {
        if (rawMeta === null || rawMeta === undefined) {
            return { valid: true, value: null };
        }
        if (!isPlainObject(rawMeta)) {
            return { valid: false, error: 'Thông tin tạo mới phụ đề trong bản nháp không hợp lệ.' };
        }
        var allowedKeys = {
            language: true,
            label: true,
            accessMode: true,
            isDefault: true,
            displayOrder: true,
            filename: true
        };
        var keys = Object.keys(rawMeta);
        for (var k = 0; k < keys.length; k++) {
            if (DANGEROUS_KEYS[keys[k]] || !allowedKeys[keys[k]]) {
                return { valid: false, error: 'Thông tin tạo mới phụ đề chứa trường không hợp lệ.' };
            }
        }
        var language = sanitizeShortString(rawMeta.language !== undefined ? rawMeta.language : 'vi', 32, false);
        var label = sanitizeShortString(rawMeta.label !== undefined ? rawMeta.label : '', 160, false);
        var filename = sanitizeShortString(rawMeta.filename !== undefined ? rawMeta.filename : 'subtitle.vtt', 255, false);
        if (language === undefined || label === undefined || filename === undefined) {
            return { valid: false, error: 'Giá trị thông tin tạo mới phụ đề trong bản nháp không hợp lệ.' };
        }

        // Strict accessMode validation: only PUBLIC or PRIVATE; preserve null for older payloads
        // missing accessMode (NEVER silently infer PUBLIC!).
        var accessMode = null;
        if (rawMeta.accessMode !== undefined && rawMeta.accessMode !== null) {
            if (rawMeta.accessMode !== 'PUBLIC' && rawMeta.accessMode !== 'PRIVATE') {
                return { valid: false, error: 'Quyền truy cập phụ đề (accessMode) trong bản nháp không hợp lệ (chỉ hỗ trợ PUBLIC hoặc PRIVATE).' };
            }
            accessMode = rawMeta.accessMode;
        }

        // Strict displayOrder validation matching UI/backend integer range 0..999; preserve null if absent in older payloads
        var displayOrder = null;
        if (rawMeta.displayOrder !== undefined && rawMeta.displayOrder !== null) {
            if (typeof rawMeta.displayOrder !== 'number' || !Number.isInteger(rawMeta.displayOrder)
                || rawMeta.displayOrder < 0 || rawMeta.displayOrder > 999) {
                return { valid: false, error: 'Thứ tự hiển thị (displayOrder) trong bản nháp không hợp lệ (số nguyên từ 0 đến 999).' };
            }
            displayOrder = rawMeta.displayOrder;
        }

        // Preserve PRIVATE/default-track invariant: only explicitly PUBLIC tracks may be marked default
        var isDefault = (accessMode === 'PUBLIC') ? !!rawMeta.isDefault : false;

        return {
            valid: true,
            value: {
                language: (language || 'vi').trim() || 'vi',
                label: (label || '').trim(),
                accessMode: accessMode,
                isDefault: isDefault,
                displayOrder: displayOrder,
                filename: (filename || 'subtitle.vtt').trim() || 'subtitle.vtt'
            }
        };
    }

    function validateSourceContext(rawCtx, mode) {
        if (!isPlainObject(rawCtx)) {
            return { valid: false, error: 'Thông tin ngữ cảnh nguồn của bản nháp không hợp lệ.' };
        }
        var allowedKeys = {
            sourceMediaAssetId: true,
            sourceUpdatedAt: true,
            sourceContentHash: true,
            sourceFilename: true,
            originalRawVtt: true
        };
        var keys = Object.keys(rawCtx);
        for (var k = 0; k < keys.length; k++) {
            if (DANGEROUS_KEYS[keys[k]] || !allowedKeys[keys[k]]) {
                return { valid: false, error: 'Ngữ cảnh nguồn bản nháp chứa thuộc tính không hợp lệ.' };
            }
        }

        var sourceMediaAssetId = null;
        if (rawCtx.sourceMediaAssetId !== null && rawCtx.sourceMediaAssetId !== undefined && rawCtx.sourceMediaAssetId !== '') {
            var checkedAssetId = normalizeScopeToken(rawCtx.sourceMediaAssetId);
            if (!checkedAssetId) {
                return { valid: false, error: 'Mã tài sản nguồn (sourceMediaAssetId) trong bản nháp không hợp lệ.' };
            }
            sourceMediaAssetId = checkedAssetId;
        }

        var sourceUpdatedAt = null;
        if (rawCtx.sourceUpdatedAt !== null && rawCtx.sourceUpdatedAt !== undefined && rawCtx.sourceUpdatedAt !== '') {
            var checkedUpdated = sanitizeShortString(String(rawCtx.sourceUpdatedAt), 64, false);
            if (checkedUpdated === undefined) {
                return { valid: false, error: 'Mốc cập nhật nguồn trong bản nháp không hợp lệ.' };
            }
            sourceUpdatedAt = checkedUpdated;
        }

        var sourceContentHash = null;
        if (rawCtx.sourceContentHash !== null && rawCtx.sourceContentHash !== undefined && rawCtx.sourceContentHash !== '') {
            if (typeof rawCtx.sourceContentHash !== 'string' || !SHA256_FINGERPRINT_RE.test(rawCtx.sourceContentHash)) {
                return { valid: false, error: 'Mã kiểm tra nội dung nguồn (SHA-256) trong bản nháp không hợp lệ.' };
            }
            sourceContentHash = rawCtx.sourceContentHash;
        }

        var sourceFilename = null;
        if (rawCtx.sourceFilename !== null && rawCtx.sourceFilename !== undefined && rawCtx.sourceFilename !== '') {
            var checkedFilename = sanitizeShortString(rawCtx.sourceFilename, 255, false);
            if (checkedFilename === undefined) {
                return { valid: false, error: 'Tên tệp nguồn trong bản nháp không hợp lệ.' };
            }
            sourceFilename = checkedFilename;
        }

        var originalRawVtt = null;
        if (rawCtx.originalRawVtt !== null && rawCtx.originalRawVtt !== undefined) {
            if (typeof rawCtx.originalRawVtt !== 'string' || rawCtx.originalRawVtt.indexOf('\0') >= 0) {
                return { valid: false, error: 'Nội dung WebVTT gốc trong bản nháp không hợp lệ.' };
            }
            if (computeUtf8ByteLength(rawCtx.originalRawVtt) > MAX_ORIGINAL_RAW_VTT_BYTES) {
                return { valid: false, error: 'Nội dung WebVTT gốc trong bản nháp vượt quá giới hạn 2 MiB.' };
            }
            try {
                var parsedOrig = FormatterCore.parseWebVtt(rawCtx.originalRawVtt);
                if (parsedOrig && parsedOrig.hasUnsupportedConstructs) {
                    return { valid: false, error: 'Nội dung WebVTT gốc trong bản nháp chứa thẻ không được hỗ trợ.' };
                }
            } catch (parseErr) {
                return {
                    valid: false,
                    error: 'Nội dung WebVTT gốc trong bản nháp không hợp lệ: '
                        + ((parseErr && parseErr.message) ? parseErr.message : 'lỗi phân tích WebVTT.')
                };
            }
            originalRawVtt = rawCtx.originalRawVtt;
        } else if (mode === 'create') {
            return { valid: false, error: 'Bản nháp tạo mới thiếu nội dung WebVTT gốc để khôi phục an toàn.' };
        }

        return {
            valid: true,
            value: {
                sourceMediaAssetId: sourceMediaAssetId,
                sourceUpdatedAt: sourceUpdatedAt,
                sourceContentHash: sourceContentHash,
                sourceFilename: sourceFilename,
                originalRawVtt: originalRawVtt
            }
        };
    }

    /**
     * Strictly validates a draft record (for IndexedDB storage, IndexedDB read, or JSON backup).
     */
    function validateDraftRecord(rawRecord, options) {
        options = options || {};
        var forBackup = !!options.forBackup;
        var maxPayloadBytes = options.maxPayloadBytes || MAX_DRAFT_PAYLOAD_BYTES;

        if (!isPlainObject(rawRecord)) {
            return { valid: false, error: 'Bản ghi nháp không đúng định dạng đối tượng.' };
        }
        if (rawRecord.schemaVersion !== DRAFT_SCHEMA_VERSION) {
            return {
                valid: false,
                error: 'Phiên bản schema bản nháp không được hỗ trợ (nhận: '
                    + String(rawRecord.schemaVersion) + ', hỗ trợ: ' + DRAFT_SCHEMA_VERSION + ').'
            };
        }

        var allowedKeys = {
            schemaVersion: true,
            draftKey: true,
            entryAccountScope: true,
            accountId: true,
            titleId: true,
            entryId: true,
            mode: true,
            subtitleId: true,
            localDraftId: true,
            language: true,
            displayLabel: true,
            draftRevision: true,
            savedAt: true,
            writerTabId: true,
            sourceContext: true,
            createMeta: true,
            snapshot: true,
            pendingInputs: true
        };
        var rawKeys = Object.keys(rawRecord);
        for (var rk = 0; rk < rawKeys.length; rk++) {
            if (DANGEROUS_KEYS[rawKeys[rk]] || !allowedKeys[rawKeys[rk]]) {
                return { valid: false, error: 'Bản ghi nháp chứa thuộc tính không được phép (' + rawKeys[rk] + ').' };
            }
        }

        var mode = rawRecord.mode;
        if (mode !== 'format' && mode !== 'create') {
            return { valid: false, error: 'Chế độ biên tập trong bản nháp không hợp lệ.' };
        }

        var accountId = normalizeScopeToken(rawRecord.accountId);
        if (!forBackup && !accountId) {
            return { valid: false, error: 'Thiếu mã tài khoản xác thực để lưu bản nháp cục bộ.' };
        }
        var titleId = normalizeScopeToken(rawRecord.titleId);
        var entryId = normalizeScopeToken(rawRecord.entryId);
        if (!forBackup && (!titleId || !entryId)) {
            return { valid: false, error: 'Thiếu mã tác phẩm hoặc tập phim cho bản nháp cục bộ.' };
        }

        var subtitleId = null;
        var localDraftId = null;
        if (mode === 'format') {
            subtitleId = normalizeScopeToken(rawRecord.subtitleId);
            if (!forBackup && !subtitleId) {
                return { valid: false, error: 'Thiếu mã track phụ đề (subtitleId) cho bản nháp.' };
            }
        } else {
            localDraftId = normalizeScopeToken(rawRecord.localDraftId);
            if (!forBackup && !localDraftId) {
                return { valid: false, error: 'Thiếu mã định danh bản nháp tạo mới (localDraftId).' };
            }
        }

        var expectedDraftKey = null;
        var expectedEntryAccountScope = null;
        if (!forBackup) {
            expectedEntryAccountScope = buildEntryAccountScope(accountId, titleId, entryId);
            expectedDraftKey = mode === 'format'
                ? buildExistingDraftKey({ accountId: accountId, titleId: titleId, entryId: entryId, subtitleId: subtitleId })
                : buildCreateDraftKey({ accountId: accountId, titleId: titleId, entryId: entryId, localDraftId: localDraftId });
            if (rawRecord.draftKey !== expectedDraftKey) {
                return { valid: false, error: 'Khóa định danh bản nháp (draftKey) không khớp với phạm vi tài khoản/tập phim.' };
            }
        }

        var language = sanitizeShortString(rawRecord.language !== undefined ? rawRecord.language : '', 32, false);
        var displayLabel = sanitizeShortString(rawRecord.displayLabel !== undefined ? rawRecord.displayLabel : '', 160, false);
        var writerTabId = sanitizeShortString(rawRecord.writerTabId !== undefined ? rawRecord.writerTabId : '', 128, false);
        if (language === undefined || displayLabel === undefined || writerTabId === undefined) {
            return { valid: false, error: 'Siêu dữ liệu ngôn ngữ hoặc nhãn bản nháp không hợp lệ.' };
        }

        var draftRevision = 0;
        if (rawRecord.draftRevision !== undefined) {
            if (!Number.isInteger(rawRecord.draftRevision) || rawRecord.draftRevision < 0) {
                return { valid: false, error: 'Số phiên bản bản nháp (draftRevision) không hợp lệ.' };
            }
            draftRevision = rawRecord.draftRevision;
        }

        var savedAt = Date.now();
        if (rawRecord.savedAt !== undefined && rawRecord.savedAt !== null) {
            if (typeof rawRecord.savedAt !== 'number' || !Number.isFinite(rawRecord.savedAt) || rawRecord.savedAt < 0) {
                return { valid: false, error: 'Thời điểm lưu bản nháp (savedAt) không hợp lệ.' };
            }
            savedAt = Math.round(rawRecord.savedAt);
        }

        var srcCheck = validateSourceContext(rawRecord.sourceContext, mode);
        if (!srcCheck.valid) return { valid: false, error: srcCheck.error };

        var createMetaCheck = validateCreateMeta(rawRecord.createMeta);
        if (!createMetaCheck.valid) return { valid: false, error: createMetaCheck.error };

        if (!EditingCore || typeof EditingCore.validateStudioSnapshot !== 'function') {
            return { valid: false, error: 'Thiếu bộ kiểm tra bản chụp biên tập (EditingCore).' };
        }
        var snapCheck = EditingCore.validateStudioSnapshot(rawRecord.snapshot);
        if (!snapCheck.valid) return { valid: false, error: snapCheck.error };

        var cueByKey = Object.create(null);
        for (var i = 0; i < snapCheck.snapshot.cues.length; i++) {
            cueByKey[snapCheck.snapshot.cues[i].cueKey] = true;
        }
        var pendingCheck = validatePendingInputs(rawRecord.pendingInputs, cueByKey);
        if (!pendingCheck.valid) return { valid: false, error: pendingCheck.error };

        var cleanRecord = {
            schemaVersion: DRAFT_SCHEMA_VERSION,
            draftKey: forBackup ? (sanitizeShortString(rawRecord.draftKey, 512, false) || null) : expectedDraftKey,
            entryAccountScope: forBackup ? null : expectedEntryAccountScope,
            accountId: forBackup ? null : accountId,
            titleId: titleId,
            entryId: entryId,
            mode: mode,
            subtitleId: subtitleId,
            localDraftId: localDraftId,
            language: language || '',
            displayLabel: displayLabel || '',
            draftRevision: draftRevision,
            savedAt: savedAt,
            writerTabId: forBackup ? null : (writerTabId || ''),
            sourceContext: srcCheck.value,
            createMeta: createMetaCheck.value,
            snapshot: snapCheck.snapshot,
            pendingInputs: pendingCheck.value
        };

        var jsonStr;
        try {
            jsonStr = JSON.stringify(cleanRecord);
        } catch (_) {
            return { valid: false, error: 'Không thể tuần tự hóa dữ liệu bản nháp.' };
        }
        var payloadBytes = computeUtf8ByteLength(jsonStr);
        if (payloadBytes > maxPayloadBytes) {
            return {
                valid: false,
                error: 'Kích thước bản nháp (' + Math.ceil(payloadBytes / 1024) + ' KiB) vượt quá giới hạn cho phép ('
                    + Math.floor(maxPayloadBytes / 1024) + ' KiB).'
            };
        }

        return {
            valid: true,
            record: cleanRecord,
            payloadBytes: payloadBytes
        };
    }

    function compareSourceVersion(draftRecord, currentSource) {
        currentSource = currentSource || {};
        if (!draftRecord || draftRecord.mode !== 'format') {
            return { isStale: false, reasons: [] };
        }
        var src = draftRecord.sourceContext || {};
        var reasons = [];
        var curAssetId = normalizeScopeToken(currentSource.sourceMediaAssetId);
        var curHash = (typeof currentSource.sourceContentHash === 'string' && SHA256_FINGERPRINT_RE.test(currentSource.sourceContentHash))
            ? currentSource.sourceContentHash
            : null;

        if (src.sourceMediaAssetId && curAssetId && src.sourceMediaAssetId !== curAssetId) {
            reasons.push('Phiên bản tệp phụ đề trên máy chủ đã thay đổi so với lúc tạo bản nháp.');
        } else if (src.sourceContentHash && curHash && src.sourceContentHash !== curHash) {
            reasons.push('Nội dung tệp phụ đề gốc trên máy chủ đã thay đổi so với lúc tạo bản nháp.');
        }

        return {
            isStale: reasons.length > 0,
            reasons: reasons
        };
    }

    function buildBackupEnvelope(draftRecord, options) {
        var checked = validateDraftRecord(draftRecord, {
            forBackup: true,
            maxPayloadBytes: (options && options.maxPayloadBytes) || MAX_DRAFT_PAYLOAD_BYTES
        });
        if (!checked.valid) {
            return { ok: false, error: checked.error };
        }

        var backupDraft = Object.assign({}, checked.record, {
            draftKey: null,
            entryAccountScope: null,
            accountId: null,
            writerTabId: null
        });

        var envelope = {
            format: BACKUP_FORMAT,
            schemaVersion: BACKUP_SCHEMA_VERSION,
            exportedAt: new Date().toISOString(),
            draft: backupDraft
        };
        var jsonText = JSON.stringify(envelope, null, 2);
        var byteLength = computeUtf8ByteLength(jsonText);
        if (byteLength > ((options && options.maxPayloadBytes) || MAX_DRAFT_PAYLOAD_BYTES)) {
            return {
                ok: false,
                error: 'Bản sao lưu vượt quá giới hạn dung lượng cho phép.'
            };
        }

        var safeLang = (backupDraft.language || (backupDraft.createMeta && backupDraft.createMeta.language) || 'sub')
            .replace(/[^a-zA-Z0-9_-]/g, '_');
        var safeTag = backupDraft.mode === 'format' && backupDraft.subtitleId
            ? ('track-' + backupDraft.subtitleId.slice(0, 8))
            : ('create-' + (backupDraft.localDraftId ? backupDraft.localDraftId.slice(0, 12) : 'draft'));
        var filename = 'subtitle-draft-backup-' + safeLang + '-' + safeTag + '.json';

        return {
            ok: true,
            envelope: envelope,
            jsonText: jsonText,
            byteLength: byteLength,
            filename: filename
        };
    }

    function parseAndValidateBackupJson(rawJsonText, currentContext, options) {
        options = options || {};
        var maxPayloadBytes = options.maxPayloadBytes || MAX_DRAFT_PAYLOAD_BYTES;

        if (typeof rawJsonText !== 'string' || rawJsonText.trim() === '') {
            return { ok: false, error: 'Tệp sao lưu trống hoặc không hợp lệ.' };
        }
        var rawBytes = computeUtf8ByteLength(rawJsonText);
        if (rawBytes > maxPayloadBytes) {
            return {
                ok: false,
                error: 'Tệp sao lưu quá lớn (' + Math.ceil(rawBytes / 1024) + ' KiB; giới hạn '
                    + Math.floor(maxPayloadBytes / 1024) + ' KiB).'
            };
        }

        var parsed;
        try {
            parsed = JSON.parse(rawJsonText);
        } catch (_) {
            return { ok: false, error: 'Tệp sao lưu không phải JSON hợp lệ hoặc đã bị hỏng.' };
        }

        if (!isPlainObject(parsed)) {
            return { ok: false, error: 'Cấu trúc tệp sao lưu không hợp lệ.' };
        }
        if (parsed.format !== BACKUP_FORMAT) {
            return {
                ok: false,
                error: 'Tệp này không phải bản sao lưu bản nháp Subtitle Studio hợp lệ.'
            };
        }
        if (parsed.schemaVersion !== BACKUP_SCHEMA_VERSION) {
            return {
                ok: false,
                error: 'Phiên bản bản sao lưu không được hỗ trợ (nhận: '
                    + String(parsed.schemaVersion) + ', hỗ trợ: ' + BACKUP_SCHEMA_VERSION + ').'
            };
        }

        var checked = validateDraftRecord(parsed.draft, {
            forBackup: true,
            maxPayloadBytes: maxPayloadBytes
        });
        if (!checked.valid) {
            return { ok: false, error: checked.error };
        }

        var draft = checked.record;
        var ctx = currentContext || {};
        var warnings = [];
        var entryMismatch = false;
        var trackMismatch = false;
        var sourceStale = false;

        var curTitleId = normalizeScopeToken(ctx.titleId);
        var curEntryId = normalizeScopeToken(ctx.entryId);
        var curSubtitleId = normalizeScopeToken(ctx.subtitleId);

        if (curTitleId && draft.titleId && draft.titleId !== curTitleId) {
            entryMismatch = true;
        }
        if (curEntryId && draft.entryId && draft.entryId !== curEntryId) {
            entryMismatch = true;
        }
        if (entryMismatch) {
            warnings.push('Bản sao lưu này được tạo từ một tập phim / tác phẩm khác.');
        }

        if (ctx.mode === 'format' && curSubtitleId) {
            if (draft.mode !== 'format' || (draft.subtitleId && draft.subtitleId !== curSubtitleId)) {
                trackMismatch = true;
                warnings.push('Bản sao lưu này không khớp với track phụ đề đang mở.');
            } else {
                var staleCheck = compareSourceVersion(draft, ctx);
                if (staleCheck.isStale) {
                    sourceStale = true;
                    for (var i = 0; i < staleCheck.reasons.length; i++) {
                        warnings.push(staleCheck.reasons[i]);
                    }
                }
            }
        } else if (ctx.mode === 'create' && draft.mode === 'format') {
            trackMismatch = true;
            warnings.push('Bản sao lưu này thuộc một track đã tồn tại trên máy chủ (đang mở chế độ tạo mới).');
        }

        return {
            ok: true,
            draft: draft,
            exportedAt: typeof parsed.exportedAt === 'string' ? parsed.exportedAt : null,
            analysis: {
                entryMismatch: entryMismatch,
                trackMismatch: trackMismatch,
                sourceStale: sourceStale,
                hasMismatch: entryMismatch || trackMismatch || sourceStale,
                warnings: warnings
            }
        };
    }

    function classifyIdbError(err) {
        var name = err && err.name ? String(err.name) : '';
        var msg = err && err.message ? String(err.message) : '';
        if (name === 'QuotaExceededError' || /quota/i.test(msg)) {
            return {
                code: 'QUOTA_EXCEEDED',
                error: 'Bộ nhớ trình duyệt đã đầy, không thể lưu bản nháp cục bộ. Hãy dùng "Xuất bản sao lưu" để giữ lại công việc.'
            };
        }
        if (name === 'SecurityError' || name === 'InvalidStateError' || name === 'NotAllowedError') {
            return {
                code: 'STORAGE_UNAVAILABLE',
                error: 'Trình duyệt đang chặn hoặc không hỗ trợ lưu bản nháp cục bộ (chế độ ẩn danh / hạn chế lưu trữ). Hãy dùng "Xuất bản sao lưu".'
            };
        }
        return {
            code: 'TRANSACTION_ERROR',
            error: 'Không thể lưu bản nháp cục bộ vào trình duyệt' + (msg ? (' (' + msg + ')') : '') + '. Hãy dùng "Xuất bản sao lưu".'
        };
    }

    /**
     * Creates an IndexedDB-backed local draft store with atomic revision compare-and-swap.
     * Supports injecting `indexedDB` and `BroadcastChannel` for deterministic unit tests.
     */
    function createDraftStore(options) {
        options = options || {};
        var idbFactory = hasOwn(options, 'indexedDB')
            ? options.indexedDB
            : (typeof indexedDB !== 'undefined' ? indexedDB : null);
        var BroadcastChannelCtor = hasOwn(options, 'BroadcastChannel')
            ? options.BroadcastChannel
            : (typeof BroadcastChannel !== 'undefined' ? BroadcastChannel : null);
        var dbName = options.dbName || DB_NAME;
        var maxDraftsPerAccount = (typeof options.maxDraftsPerAccount === 'number' && options.maxDraftsPerAccount >= 1)
            ? Math.floor(options.maxDraftsPerAccount)
            : MAX_DRAFTS_PER_ACCOUNT;
        var maxPayloadBytes = (typeof options.maxPayloadBytes === 'number' && options.maxPayloadBytes >= 1024)
            ? Math.floor(options.maxPayloadBytes)
            : MAX_DRAFT_PAYLOAD_BYTES;

        var dbPromise = null;

        function openDb() {
            if (!idbFactory || typeof idbFactory.open !== 'function') {
                return Promise.reject({
                    name: 'SecurityError',
                    message: 'IndexedDB is unavailable'
                });
            }
            if (dbPromise) return dbPromise;

            dbPromise = new Promise(function (resolve, reject) {
                var req;
                try {
                    req = idbFactory.open(dbName, DB_VERSION);
                } catch (openErr) {
                    dbPromise = null;
                    reject(openErr);
                    return;
                }
                req.onupgradeneeded = function (evt) {
                    var db = evt.target.result;
                    var store;
                    if (!db.objectStoreNames.contains(STORE_NAME)) {
                        store = db.createObjectStore(STORE_NAME, { keyPath: 'draftKey' });
                    } else {
                        store = evt.target.transaction.objectStore(STORE_NAME);
                    }
                    if (!store.indexNames.contains(INDEX_ENTRY_ACCOUNT)) {
                        store.createIndex(INDEX_ENTRY_ACCOUNT, 'entryAccountScope', { unique: false });
                    }
                    if (!store.indexNames.contains(INDEX_ACCOUNT_SAVED_AT)) {
                        store.createIndex(INDEX_ACCOUNT_SAVED_AT, ['accountId', 'savedAt'], { unique: false });
                    }
                };
                req.onsuccess = function () {
                    var db = req.result;
                    if (db && typeof db.onversionchange !== 'undefined') {
                        db.onversionchange = function () {
                            try { db.close(); } catch (_) { /* ignore */ }
                            dbPromise = null;
                        };
                    }
                    resolve(db);
                };
                req.onerror = function () {
                    dbPromise = null;
                    reject(req.error || new Error('IndexedDB open failed'));
                };
                req.onblocked = function () {
                    dbPromise = null;
                    reject({ name: 'InvalidStateError', message: 'IndexedDB open blocked' });
                };
            });

            return dbPromise;
        }

        function close() {
            if (!dbPromise) return Promise.resolve();
            var p = dbPromise;
            dbPromise = null;
            return p.then(function (db) {
                try { if (db && typeof db.close === 'function') db.close(); } catch (_) { /* ignore */ }
            }).catch(function () { /* ignore */ });
        }

        function pruneAccountDrafts(accountId, keepDraftKey) {
            var acct = normalizeScopeToken(accountId);
            if (!acct) return Promise.resolve({ pruned: 0 });

            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (_) {
                        resolve({ pruned: 0 });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var items = [];
                    var getAllReq;
                    try {
                        if (typeof store.getAll === 'function') {
                            getAllReq = store.getAll();
                        } else {
                            resolve({ pruned: 0 });
                            return;
                        }
                    } catch (_) {
                        resolve({ pruned: 0 });
                        return;
                    }
                    getAllReq.onsuccess = function () {
                        var all = Array.isArray(getAllReq.result) ? getAllReq.result : [];
                        for (var i = 0; i < all.length; i++) {
                            if (all[i] && all[i].accountId === acct) {
                                items.push(all[i]);
                            }
                        }
                        if (items.length <= maxDraftsPerAccount) {
                            resolve({ pruned: 0 });
                            return;
                        }
                        items.sort(function (a, b) {
                            return (b.savedAt || 0) - (a.savedAt || 0);
                        });
                        var pruned = 0;
                        var kept = 0;
                        for (var j = 0; j < items.length; j++) {
                            var rec = items[j];
                            if (rec.draftKey === keepDraftKey) {
                                kept++;
                                continue;
                            }
                            if (kept < maxDraftsPerAccount) {
                                kept++;
                            } else {
                                try {
                                    store.delete(rec.draftKey);
                                    pruned++;
                                } catch (_) { /* ignore */ }
                            }
                        }
                        tx.oncomplete = function () { resolve({ pruned: pruned }); };
                    };
                    getAllReq.onerror = function () { resolve({ pruned: 0 }); };
                    tx.onerror = function () { resolve({ pruned: 0 }); };
                    tx.onabort = function () { resolve({ pruned: 0 }); };
                });
            }).catch(function () {
                return { pruned: 0 };
            });
        }

        function saveDraftAtomic(rawRecord, saveOpts) {
            saveOpts = saveOpts || {};
            var checked = validateDraftRecord(rawRecord, {
                forBackup: false,
                maxPayloadBytes: maxPayloadBytes
            });
            if (!checked.valid) {
                return Promise.resolve({
                    ok: false,
                    code: 'INVALID_PAYLOAD',
                    error: checked.error
                });
            }

            var cleanRecord = checked.record;
            var payloadBytes = checked.payloadBytes;
            var expectedRevision = saveOpts.expectedRevision;
            var allowTakeover = !!saveOpts.allowTakeover;

            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (txErr) {
                        var cErr = classifyIdbError(txErr);
                        resolve({ ok: false, code: cErr.code, error: cErr.error });
                        return;
                    }

                    var store = tx.objectStore(STORE_NAME);
                    var outcome = null;
                    var getReq;
                    try {
                        getReq = store.get(cleanRecord.draftKey);
                    } catch (getErr) {
                        var cgErr = classifyIdbError(getErr);
                        resolve({ ok: false, code: cgErr.code, error: cgErr.error });
                        return;
                    }

                    getReq.onsuccess = function () {
                        var existing = getReq.result || null;
                        if (existing && !allowTakeover) {
                            var existingRev = Number.isInteger(existing.draftRevision) ? existing.draftRevision : 0;
                            var hasExpected = Number.isInteger(expectedRevision);
                            var revMismatch = hasExpected
                                ? (existingRev !== expectedRevision)
                                : (existingRev > 0 && existing.writerTabId && existing.writerTabId !== cleanRecord.writerTabId);
                            if (revMismatch) {
                                outcome = {
                                    ok: false,
                                    code: 'CONCURRENT_TAB_CONFLICT',
                                    error: 'Phát hiện tab khác vừa cập nhật bản nháp này. Hệ thống đã tạm dừng tự động lưu để tránh ghi đè công việc.',
                                    existingRecord: existing,
                                    existingRevision: existingRev
                                };
                                return;
                            }
                        }

                        var baseRev = existing && Number.isInteger(existing.draftRevision)
                            ? existing.draftRevision
                            : (Number.isInteger(expectedRevision) && expectedRevision > 0 ? expectedRevision : 0);
                        var nextRevision = baseRev + 1;
                        var now = Date.now();
                        var recordToStore = Object.assign({}, cleanRecord, {
                            draftRevision: nextRevision,
                            savedAt: now
                        });

                        try {
                            store.put(recordToStore);
                            outcome = {
                                ok: true,
                                draftKey: recordToStore.draftKey,
                                draftRevision: nextRevision,
                                savedAt: now,
                                payloadBytes: payloadBytes,
                                record: recordToStore
                            };
                        } catch (putErr) {
                            var cpErr = classifyIdbError(putErr);
                            outcome = { ok: false, code: cpErr.code, error: cpErr.error };
                            try { tx.abort(); } catch (_) { /* ignore */ }
                        }
                    };

                    getReq.onerror = function () {
                        var ce = classifyIdbError(getReq.error);
                        outcome = { ok: false, code: ce.code, error: ce.error };
                    };

                    tx.oncomplete = function () {
                        if (outcome && outcome.ok) {
                            // Best-effort account retention pruning after durable commit
                            pruneAccountDrafts(cleanRecord.accountId, cleanRecord.draftKey);
                        }
                        resolve(outcome || {
                            ok: false,
                            code: 'TRANSACTION_ERROR',
                            error: 'Giao dịch lưu bản nháp kết thúc không rõ trạng thái.'
                        });
                    };

                    tx.onerror = function () {
                        var ce = classifyIdbError(tx.error || (getReq && getReq.error));
                        resolve({ ok: false, code: ce.code, error: ce.error });
                    };

                    tx.onabort = function () {
                        if (outcome && outcome.ok === false) {
                            resolve(outcome);
                            return;
                        }
                        var ce = classifyIdbError(tx.error);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                    };
                });
            }).catch(function (err) {
                var ce = classifyIdbError(err);
                return { ok: false, code: ce.code, error: ce.error };
            });
        }

        function getDraft(draftKey) {
            if (typeof draftKey !== 'string' || !draftKey) {
                return Promise.resolve({ ok: true, found: false, record: null });
            }
            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readonly');
                    } catch (txErr) {
                        var cErr = classifyIdbError(txErr);
                        resolve({ ok: false, code: cErr.code, error: cErr.error });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var req = store.get(draftKey);
                    req.onsuccess = function () {
                        var raw = req.result;
                        if (!raw) {
                            resolve({ ok: true, found: false, record: null });
                            return;
                        }
                        var checked = validateDraftRecord(raw, {
                            forBackup: false,
                            maxPayloadBytes: maxPayloadBytes
                        });
                        if (!checked.valid) {
                            resolve({
                                ok: false,
                                code: 'CORRUPTED_DRAFT',
                                found: true,
                                error: 'Bản nháp cục bộ bị hỏng hoặc không tương thích: ' + checked.error
                            });
                            return;
                        }
                        resolve({
                            ok: true,
                            found: true,
                            record: checked.record,
                            payloadBytes: checked.payloadBytes
                        });
                    };
                    req.onerror = function () {
                        var ce = classifyIdbError(req.error);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                    };
                });
            }).catch(function (err) {
                var ce = classifyIdbError(err);
                return { ok: false, code: ce.code, error: ce.error };
            });
        }

        function listEntryDrafts(accountId, titleId, entryId) {
            var scope = buildEntryAccountScope(accountId, titleId, entryId);
            if (!scope) {
                return Promise.resolve({ ok: true, drafts: [], corruptedCount: 0 });
            }
            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readonly');
                    } catch (txErr) {
                        var cErr = classifyIdbError(txErr);
                        resolve({ ok: false, code: cErr.code, error: cErr.error, drafts: [], corruptedCount: 0 });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var idx = store.index(INDEX_ENTRY_ACCOUNT);
                    var req = idx.getAll(scope);
                    req.onsuccess = function () {
                        var rows = Array.isArray(req.result) ? req.result : [];
                        var validDrafts = [];
                        var corruptedCount = 0;
                        for (var i = 0; i < rows.length; i++) {
                            var checked = validateDraftRecord(rows[i], {
                                forBackup: false,
                                maxPayloadBytes: maxPayloadBytes
                            });
                            if (checked.valid) {
                                validDrafts.push(checked.record);
                            } else {
                                corruptedCount++;
                            }
                        }
                        validDrafts.sort(function (a, b) {
                            return (b.savedAt || 0) - (a.savedAt || 0);
                        });
                        resolve({
                            ok: true,
                            drafts: validDrafts,
                            corruptedCount: corruptedCount
                        });
                    };
                    req.onerror = function () {
                        var ce = classifyIdbError(req.error);
                        resolve({ ok: false, code: ce.code, error: ce.error, drafts: [], corruptedCount: 0 });
                    };
                });
            }).catch(function (err) {
                var ce = classifyIdbError(err);
                return { ok: false, code: ce.code, error: ce.error, drafts: [], corruptedCount: 0 };
            });
        }

        function deleteDraft(draftKey, deleteOpts) {
            deleteOpts = deleteOpts || {};
            if (typeof draftKey !== 'string' || !draftKey) {
                return Promise.resolve({ ok: true, deleted: false });
            }
            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (txErr) {
                        var cErr = classifyIdbError(txErr);
                        resolve({ ok: false, code: cErr.code, error: cErr.error });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var outcome = { ok: true, deleted: false };
                    var getReq = store.get(draftKey);
                    getReq.onsuccess = function () {
                        var existing = getReq.result;
                        if (!existing) {
                            outcome = { ok: true, deleted: false };
                            return;
                        }
                        var existingRev = Number.isInteger(existing.draftRevision) ? existing.draftRevision : 0;
                        if (deleteOpts.corruptedOnly) {
                            var validCheck = validateDraftRecord(existing, {
                                forBackup: false,
                                maxPayloadBytes: maxPayloadBytes
                            });
                            if (validCheck.valid) {
                                outcome = {
                                    ok: false,
                                    code: 'CONCURRENT_TAB_CONFLICT',
                                    deleted: false,
                                    preservedNewerRevision: existingRev,
                                    existingRecord: validCheck.record,
                                    error: 'Không thể xóa vì một tab khác vừa lưu bản nháp hợp lệ mới (phiên bản #' + existingRev + '). Dữ liệu mới đã được giữ lại.'
                                };
                                return;
                            }
                        } else if (Number.isInteger(deleteOpts.maxRevision) && existingRev > deleteOpts.maxRevision) {
                            var isOwnInFlightWrite = Boolean(
                                deleteOpts.allowOwnTabId
                                && existing.writerTabId
                                && existing.writerTabId === deleteOpts.allowOwnTabId
                            );
                            if (!isOwnInFlightWrite) {
                                if (deleteOpts.conflictOnNewer) {
                                    outcome = {
                                        ok: false,
                                        code: 'CONCURRENT_TAB_CONFLICT',
                                        deleted: false,
                                        preservedNewerRevision: existingRev,
                                        existingRecord: existing,
                                        error: 'Không thể xóa bản nháp vì một tab khác vừa cập nhật phiên bản mới hơn (phiên bản #' + existingRev + '). Dữ liệu mới đã được giữ lại.'
                                    };
                                } else {
                                    outcome = {
                                        ok: true,
                                        deleted: false,
                                        preservedNewerRevision: existingRev
                                    };
                                }
                                return;
                            }
                        }
                        store.delete(draftKey);
                        outcome = {
                            ok: true,
                            deleted: true,
                            deletedRevision: existingRev
                        };
                    };
                    getReq.onerror = function () {
                        var ce = classifyIdbError(getReq.error);
                        outcome = { ok: false, code: ce.code, error: ce.error };
                    };
                    tx.oncomplete = function () {
                        resolve(outcome);
                    };
                    tx.onerror = function () {
                        var ce = classifyIdbError(tx.error);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                    };
                    tx.onabort = function () {
                        var ce = classifyIdbError(tx.error);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                    };
                });
            }).catch(function (err) {
                var ce = classifyIdbError(err);
                return { ok: false, code: ce.code, error: ce.error };
            });
        }

        function createTabSyncChannel(onMessage) {
            if (typeof BroadcastChannelCtor !== 'function') {
                return {
                    available: false,
                    postMessage: function () {},
                    close: function () {}
                };
            }
            try {
                var ch = new BroadcastChannelCtor(BROADCAST_CHANNEL_NAME);
                ch.onmessage = function (evt) {
                    if (typeof onMessage === 'function' && evt && evt.data) {
                        onMessage(evt.data);
                    }
                };
                return {
                    available: true,
                    postMessage: function (payload) {
                        try { ch.postMessage(payload); } catch (_) { /* ignore */ }
                    },
                    close: function () {
                        try { ch.close(); } catch (_) { /* ignore */ }
                    }
                };
            } catch (_) {
                return {
                    available: false,
                    postMessage: function () {},
                    close: function () {}
                };
            }
        }

        return {
            saveDraftAtomic: saveDraftAtomic,
            getDraft: getDraft,
            listEntryDrafts: listEntryDrafts,
            deleteDraft: deleteDraft,
            pruneAccountDrafts: pruneAccountDrafts,
            createTabSyncChannel: createTabSyncChannel,
            close: close
        };
    }

    return {
        DRAFT_SCHEMA_VERSION: DRAFT_SCHEMA_VERSION,
        BACKUP_FORMAT: BACKUP_FORMAT,
        BACKUP_SCHEMA_VERSION: BACKUP_SCHEMA_VERSION,
        DB_NAME: DB_NAME,
        DB_VERSION: DB_VERSION,
        STORE_NAME: STORE_NAME,
        MAX_DRAFT_PAYLOAD_BYTES: MAX_DRAFT_PAYLOAD_BYTES,
        MAX_ORIGINAL_RAW_VTT_BYTES: MAX_ORIGINAL_RAW_VTT_BYTES,
        MAX_DRAFTS_PER_ACCOUNT: MAX_DRAFTS_PER_ACCOUNT,
        computeContentFingerprint: computeContentFingerprint,
        computeUtf8ByteLength: computeUtf8ByteLength,
        normalizeScopeToken: normalizeScopeToken,
        generateLocalDraftId: generateLocalDraftId,
        generateTabId: generateTabId,
        buildEntryAccountScope: buildEntryAccountScope,
        buildExistingDraftKey: buildExistingDraftKey,
        buildCreateDraftKey: buildCreateDraftKey,
        validateDraftRecord: validateDraftRecord,
        compareSourceVersion: compareSourceVersion,
        buildBackupEnvelope: buildBackupEnvelope,
        parseAndValidateBackupJson: parseAndValidateBackupJson,
        createDraftStore: createDraftStore
    };
}));
