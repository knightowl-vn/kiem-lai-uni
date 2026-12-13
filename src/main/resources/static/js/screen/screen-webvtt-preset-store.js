/**
 * Reusable Named Formatting Preset Persistence & Validated JSON Backup Module
 * for Kiem Lai Universe Subtitle Studio (MS08-H6-SUBTITLE-PRODUCTIVITY01).
 *
 * Responsibilities:
 * - Stores user-managed named style/placement presets across episodes within the
 *   same authenticated local account namespace (IndexedDB database decoupled from
 *   H5 subtitle drafts so draft cleanup/discard never deletes presets).
 * - Reuses EditingCore style & placement validators (no duplicated validation logic).
 * - Stores ONLY supported formatting attributes and preset metadata (zero cue dialogue,
 *   timestamps, track IDs, publication data, media URLs, or credentials).
 * - Enforces strict untrusted validation, size/count bounds, duplicate ID/name conflict
 *   protection, and truthful storage-error reporting.
 * - Zero backend requests, zero external dependencies, UMD-compatible for browser & Node.js.
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(
            require('./screen-webvtt-formatter-core.js'),
            require('./screen-webvtt-editing-core.js')
        );
    } else {
        root.ScreenWebVttPresetStore = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenWebVttEditingCore
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (FormatterCore, EditingCore) {
    'use strict';

    var PRESET_SCHEMA_VERSION = 1;
    var PRESET_BACKUP_FORMAT = 'kiemlai.subtitle.style.presets';
    var PRESET_BACKUP_SCHEMA_VERSION = 1;

    var DB_NAME = 'kiemlai-subtitle-studio-presets';
    var DB_VERSION = 1;
    var STORE_NAME = 'style_presets_v1';
    var INDEX_ACCOUNT = 'by_account';

    var MAX_PRESETS_PER_ACCOUNT = 100;
    var MAX_PRESET_NAME_LENGTH = 80;
    var MAX_PRESET_DESCRIPTION_LENGTH = 200;
    var MAX_PRESET_BACKUP_BYTES = 512 * 1024; // 512 KiB

    var SAFE_TOKEN_RE = /^[a-zA-Z0-9._-]{1,128}$/;
    var DANGEROUS_KEYS = { __proto__: true, constructor: true, prototype: true };
    var UNSAFE_CSS_OR_HTML_RE = /(?:javascript\s*:|vbscript\s*:|expression\s*\(|@import\b|url\s*\(|<\s*\/?\s*(?:script|iframe|object|embed|style)\b|<[^>]*\bon[a-z]+\s*=)/i;

    var presetIdCounter = 0;

    function isPlainObject(val) {
        if (!val || typeof val !== 'object' || Array.isArray(val)) return false;
        var proto = Object.getPrototypeOf(val);
        return proto === Object.prototype || proto === null;
    }

    function hasOwn(obj, key) {
        return Object.prototype.hasOwnProperty.call(obj, key);
    }

    function clonePlain(obj) {
        return JSON.parse(JSON.stringify(obj));
    }

    function computeUtf8ByteLength(str) {
        if (typeof str !== 'string') return 0;
        if (FormatterCore && typeof FormatterCore.computeUtf8ByteLength === 'function') {
            return FormatterCore.computeUtf8ByteLength(str);
        }
        if (typeof TextEncoder !== 'undefined') {
            return new TextEncoder().encode(str).length;
        }
        return str.length * 3;
    }

    function normalizeScopeToken(val) {
        if (val === null || val === undefined) return null;
        var s = String(val).trim();
        if (!s || !SAFE_TOKEN_RE.test(s) || DANGEROUS_KEYS[s]) return null;
        return s;
    }

    function generatePresetId() {
        presetIdCounter++;
        var hex = '';
        try {
            if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
                var arr = new Uint8Array(6);
                crypto.getRandomValues(arr);
                for (var i = 0; i < arr.length; i++) {
                    hex += ('0' + arr[i].toString(16)).slice(-2);
                }
                return 'up_' + Date.now().toString(36) + '_' + hex;
            }
        } catch (_) {
            // Fallback below
        }
        return 'up_' + Date.now().toString(36) + '_' + Math.floor(Math.random() * 0xffffffff).toString(16) + '_' + presetIdCounter;
    }

    function buildPresetStorageKey(accountId, presetId) {
        var acct = normalizeScopeToken(accountId);
        var pid = normalizeScopeToken(presetId);
        if (!acct || !pid) return null;
        return 'v1|acct:' + acct + '|preset:' + pid;
    }

    function normalizePresetNameKey(name) {
        return String(name || '').trim().toLowerCase().replace(/\s+/g, ' ');
    }

    function validatePresetText(val, label, maxLen, required) {
        if (val === undefined || val === null) {
            if (required) return { valid: false, error: label + ' không được để trống.' };
            return { valid: true, value: '' };
        }
        if (typeof val !== 'string') {
            return { valid: false, error: label + ' phải là chuỗi văn bản hợp lệ.' };
        }
        if (/[\r\n\0]/.test(val)) {
            return { valid: false, error: label + ' không được chứa ký tự xuống dòng hoặc ký tự điều khiển.' };
        }
        var trimmed = val.trim();
        if (required && !trimmed) {
            return { valid: false, error: label + ' không được để trống.' };
        }
        if (trimmed.length > maxLen) {
            return { valid: false, error: label + ' vượt quá ' + maxLen + ' ký tự.' };
        }
        if (UNSAFE_CSS_OR_HTML_RE.test(trimmed) || (FormatterCore && FormatterCore.UNSAFE_PAYLOAD_RE && FormatterCore.UNSAFE_PAYLOAD_RE.test(trimmed))) {
            return { valid: false, error: label + ' chứa nội dung HTML/script không an toàn.' };
        }
        return { valid: true, value: trimmed };
    }

    /**
     * Strictly validates a user preset definition (for storage, read, or JSON backup import).
     * Reuses EditingCore.validateStyleFields and EditingCore.validatePlacementFields.
     */
    function validatePresetDefinition(rawPreset, options) {
        options = options || {};
        var forStorage = !!options.forStorage;

        if (!isPlainObject(rawPreset)) {
            return { valid: false, error: 'Định nghĩa mẫu định dạng không phải đối tượng hợp lệ.' };
        }

        var allowedKeys = {
            schemaVersion: true,
            storageKey: true,
            accountId: true,
            presetId: true,
            name: true,
            description: true,
            style: true,
            placement: true,
            effect: true,
            createdAt: true,
            updatedAt: true
        };
        var rawKeys = Object.keys(rawPreset);
        for (var k = 0; k < rawKeys.length; k++) {
            if (DANGEROUS_KEYS[rawKeys[k]] || !allowedKeys[rawKeys[k]]) {
                return { valid: false, error: 'Mẫu định dạng chứa thuộc tính không được phép (' + rawKeys[k] + ').' };
            }
        }

        if (rawPreset.schemaVersion !== undefined && rawPreset.schemaVersion !== PRESET_SCHEMA_VERSION) {
            return {
                valid: false,
                error: 'Phiên bản mẫu định dạng không được hỗ trợ (nhận: ' + String(rawPreset.schemaVersion) + ').'
            };
        }

        var presetId = normalizeScopeToken(rawPreset.presetId);
        if (!presetId) {
            return { valid: false, error: 'Mã mẫu định dạng (presetId) không hợp lệ.' };
        }

        var accountId = null;
        var storageKey = null;
        if (forStorage) {
            accountId = normalizeScopeToken(rawPreset.accountId);
            if (!accountId) {
                return { valid: false, error: 'Thiếu mã tài khoản xác thực cho mẫu định dạng.' };
            }
            storageKey = buildPresetStorageKey(accountId, presetId);
            if (rawPreset.storageKey !== storageKey) {
                return { valid: false, error: 'Khóa lưu trữ mẫu định dạng không khớp với tài khoản.' };
            }
        }

        var nameCheck = validatePresetText(rawPreset.name, 'Tên mẫu định dạng', MAX_PRESET_NAME_LENGTH, true);
        if (!nameCheck.valid) return { valid: false, error: nameCheck.error };

        var descCheck = validatePresetText(rawPreset.description, 'Mô tả mẫu định dạng', MAX_PRESET_DESCRIPTION_LENGTH, false);
        if (!descCheck.valid) return { valid: false, error: descCheck.error };

        if (!EditingCore || typeof EditingCore.validateStyleFields !== 'function' || typeof EditingCore.validatePlacementFields !== 'function') {
            return { valid: false, error: 'Thiếu bộ kiểm tra thuộc tính định dạng từ EditingCore.' };
        }

        var cleanStyle = null;
        if (rawPreset.style !== undefined && rawPreset.style !== null) {
            var sCheck = EditingCore.validateStyleFields(rawPreset.style, true);
            if (!sCheck.valid) return { valid: false, error: sCheck.error };
            if (Object.keys(sCheck.value).length > 0) cleanStyle = sCheck.value;
        }

        var cleanPlacement = null;
        if (rawPreset.placement !== undefined && rawPreset.placement !== null) {
            var pCheck = EditingCore.validatePlacementFields(rawPreset.placement, true);
            if (!pCheck.valid) return { valid: false, error: pCheck.error };
            if (Object.keys(pCheck.value).length > 0) cleanPlacement = pCheck.value;
        }

        var cleanEffect = null;
        if (rawPreset.effect !== undefined && rawPreset.effect !== null) {
            if (typeof EditingCore.validateEffectFields !== 'function') {
                return { valid: false, error: 'Thiếu bộ kiểm tra thuộc tính hiệu ứng từ EditingCore.' };
            }
            var eCheck = EditingCore.validateEffectFields(rawPreset.effect, true);
            if (!eCheck.valid) return { valid: false, error: eCheck.error };
            if (Object.keys(eCheck.value).length > 0) cleanEffect = eCheck.value;
        }

        if (!cleanStyle && !cleanPlacement && !cleanEffect) {
            return { valid: false, error: 'Mẫu định dạng phải chứa ít nhất một thuộc tính kiểu chữ, vị trí hoặc hiệu ứng.' };
        }

        var now = Date.now();
        var createdAt = (typeof rawPreset.createdAt === 'number' && Number.isFinite(rawPreset.createdAt) && rawPreset.createdAt >= 0)
            ? Math.round(rawPreset.createdAt)
            : now;
        var updatedAt = (typeof rawPreset.updatedAt === 'number' && Number.isFinite(rawPreset.updatedAt) && rawPreset.updatedAt >= 0)
            ? Math.round(rawPreset.updatedAt)
            : createdAt;

        var cleanPreset = {
            schemaVersion: PRESET_SCHEMA_VERSION,
            presetId: presetId,
            name: nameCheck.value,
            description: descCheck.value,
            style: cleanStyle,
            placement: cleanPlacement,
            createdAt: createdAt,
            updatedAt: updatedAt
        };
        if (cleanEffect) {
            cleanPreset.effect = cleanEffect;
        }
        if (forStorage) {
            cleanPreset.storageKey = storageKey;
            cleanPreset.accountId = accountId;
        }

        return { valid: true, preset: cleanPreset };
    }

    function buildPresetBackupEnvelope(presetsList) {
        if (!Array.isArray(presetsList) || presetsList.length === 0) {
            return { ok: false, error: 'Chưa có mẫu định dạng người dùng nào để xuất sao lưu.' };
        }
        if (presetsList.length > MAX_PRESETS_PER_ACCOUNT) {
            return { ok: false, error: 'Số lượng mẫu định dạng vượt quá giới hạn cho phép (' + MAX_PRESETS_PER_ACCOUNT + ').' };
        }
        var cleanItems = [];
        var seenIds = Object.create(null);
        for (var i = 0; i < presetsList.length; i++) {
            var check = validatePresetDefinition(presetsList[i], { forStorage: false });
            if (!check.valid) {
                return { ok: false, error: 'Mẫu #' + (i + 1) + ': ' + check.error };
            }
            if (seenIds[check.preset.presetId]) {
                return { ok: false, error: 'Danh sách xuất chứa mã mẫu trùng lặp (' + check.preset.presetId + ').' };
            }
            seenIds[check.preset.presetId] = true;
            cleanItems.push(check.preset);
        }

        var envelope = {
            format: PRESET_BACKUP_FORMAT,
            schemaVersion: PRESET_BACKUP_SCHEMA_VERSION,
            exportedAt: new Date().toISOString(),
            presets: cleanItems
        };
        var jsonText = JSON.stringify(envelope, null, 2);
        var byteLength = computeUtf8ByteLength(jsonText);
        if (byteLength > MAX_PRESET_BACKUP_BYTES) {
            return {
                ok: false,
                error: 'Kích thước bộ mẫu sao lưu vượt quá giới hạn ' + Math.floor(MAX_PRESET_BACKUP_BYTES / 1024) + ' KiB.'
            };
        }

        return {
            ok: true,
            envelope: envelope,
            jsonText: jsonText,
            byteLength: byteLength,
            count: cleanItems.length,
            filename: 'subtitle-style-presets-backup.json'
        };
    }

    function parseAndValidatePresetBackupJson(rawJsonText) {
        if (typeof rawJsonText !== 'string' || rawJsonText.trim() === '') {
            return { ok: false, error: 'Tệp bộ mẫu định dạng trống hoặc không hợp lệ.' };
        }
        var rawBytes = computeUtf8ByteLength(rawJsonText);
        if (rawBytes > MAX_PRESET_BACKUP_BYTES) {
            return {
                ok: false,
                error: 'Tệp bộ mẫu vượt quá giới hạn dung lượng (' + Math.ceil(rawBytes / 1024) + ' KiB; tối đa '
                    + Math.floor(MAX_PRESET_BACKUP_BYTES / 1024) + ' KiB).'
            };
        }
        var parsed;
        try {
            parsed = JSON.parse(rawJsonText);
        } catch (_) {
            return { ok: false, error: 'Tệp bộ mẫu không phải JSON hợp lệ hoặc đã bị hỏng.' };
        }
        if (!isPlainObject(parsed)) {
            return { ok: false, error: 'Cấu trúc tệp bộ mẫu không hợp lệ.' };
        }
        if (parsed.format !== PRESET_BACKUP_FORMAT) {
            return { ok: false, error: 'Tệp này không phải tệp sao lưu bộ mẫu định dạng Subtitle Studio hợp lệ.' };
        }
        if (parsed.schemaVersion !== PRESET_BACKUP_SCHEMA_VERSION) {
            return {
                ok: false,
                error: 'Phiên bản tệp bộ mẫu không được hỗ trợ (nhận: ' + String(parsed.schemaVersion) + ').'
            };
        }
        if (!Array.isArray(parsed.presets) || parsed.presets.length === 0) {
            return { ok: false, error: 'Tệp sao lưu không chứa mẫu định dạng nào.' };
        }
        if (parsed.presets.length > MAX_PRESETS_PER_ACCOUNT) {
            return {
                ok: false,
                error: 'Tệp sao lưu chứa quá nhiều mẫu (' + parsed.presets.length + '; tối đa ' + MAX_PRESETS_PER_ACCOUNT + ').'
            };
        }

        var cleanPresets = [];
        var seenIds = Object.create(null);
        var seenNames = Object.create(null);
        for (var i = 0; i < parsed.presets.length; i++) {
            var checked = validatePresetDefinition(parsed.presets[i], { forStorage: false });
            if (!checked.valid) {
                return { ok: false, error: 'Mẫu #' + (i + 1) + ' trong tệp sao lưu không hợp lệ: ' + checked.error };
            }
            if (seenIds[checked.preset.presetId]) {
                return { ok: false, error: 'Tệp sao lưu chứa mã mẫu bị trùng lặp (' + checked.preset.presetId + ').' };
            }
            var nKey = normalizePresetNameKey(checked.preset.name);
            if (seenNames[nKey]) {
                return { ok: false, error: 'Tệp sao lưu chứa tên mẫu bị trùng lặp ("' + checked.preset.name + '").' };
            }
            seenIds[checked.preset.presetId] = true;
            seenNames[nKey] = true;
            cleanPresets.push(checked.preset);
        }

        return {
            ok: true,
            presets: cleanPresets,
            exportedAt: typeof parsed.exportedAt === 'string' ? parsed.exportedAt : null
        };
    }

    function classifyIdbError(err) {
        var name = err && err.name ? String(err.name) : '';
        var msg = err && err.message ? String(err.message) : '';
        if (name === 'QuotaExceededError' || /quota/i.test(msg)) {
            return {
                code: 'QUOTA_EXCEEDED',
                error: 'Bộ nhớ trình duyệt đã đầy, không thể lưu mẫu định dạng. Hãy xuất bộ mẫu JSON để sao lưu.'
            };
        }
        if (name === 'SecurityError' || name === 'InvalidStateError' || name === 'NotAllowedError') {
            return {
                code: 'STORAGE_UNAVAILABLE',
                error: 'Trình duyệt đang chặn hoặc không hỗ trợ lưu trữ cục bộ cho bộ mẫu định dạng.'
            };
        }
        return {
            code: 'TRANSACTION_ERROR',
            error: 'Không thể truy cập kho lưu trữ mẫu định dạng cục bộ' + (msg ? (' (' + msg + ')') : '') + '.'
        };
    }

    function createUniqueName(baseName, existingNameMap, suffixWord) {
        var cleanBase = String(baseName || 'Mẫu định dạng').trim();
        var suffix = suffixWord || 'bản sao';
        var candidate = cleanBase + ' (' + suffix + ')';
        if (candidate.length > MAX_PRESET_NAME_LENGTH) {
            candidate = cleanBase.slice(0, MAX_PRESET_NAME_LENGTH - suffix.length - 4).trim() + ' (' + suffix + ')';
        }
        if (!existingNameMap[normalizePresetNameKey(candidate)]) {
            return candidate;
        }
        for (var n = 2; n <= 999; n++) {
            var numbered = cleanBase + ' (' + suffix + ' ' + n + ')';
            if (numbered.length > MAX_PRESET_NAME_LENGTH) {
                var extra = ' (' + suffix + ' ' + n + ')';
                numbered = cleanBase.slice(0, MAX_PRESET_NAME_LENGTH - extra.length).trim() + extra;
            }
            if (!existingNameMap[normalizePresetNameKey(numbered)]) {
                return numbered;
            }
        }
        return cleanBase.slice(0, MAX_PRESET_NAME_LENGTH - 8) + ' ' + Date.now().toString(36).slice(-6);
    }

    function createPresetStore(options) {
        options = options || {};
        var idbFactory = hasOwn(options, 'indexedDB')
            ? options.indexedDB
            : (typeof indexedDB !== 'undefined' ? indexedDB : null);
        var dbName = options.dbName || DB_NAME;
        var maxPresetsPerAccount = (typeof options.maxPresetsPerAccount === 'number' && options.maxPresetsPerAccount >= 1)
            ? Math.floor(options.maxPresetsPerAccount)
            : MAX_PRESETS_PER_ACCOUNT;

        var dbPromise = null;

        function openDb() {
            if (!idbFactory || typeof idbFactory.open !== 'function') {
                return Promise.reject({ name: 'SecurityError', message: 'IndexedDB is unavailable' });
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
                        store = db.createObjectStore(STORE_NAME, { keyPath: 'storageKey' });
                    } else {
                        store = evt.target.transaction.objectStore(STORE_NAME);
                    }
                    if (!store.indexNames.contains(INDEX_ACCOUNT)) {
                        store.createIndex(INDEX_ACCOUNT, 'accountId', { unique: false });
                    }
                };
                req.onsuccess = function () {
                    var db = req.result;
                    if (db && typeof db.onversionchange !== 'undefined') {
                        db.onversionchange = function () {
                            try { db.close(); } catch (_) {}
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
                try { if (db && typeof db.close === 'function') db.close(); } catch (_) {}
            }).catch(function () {});
        }

        function listPresets(accountId) {
            var acct = normalizeScopeToken(accountId);
            if (!acct) {
                return Promise.resolve({
                    ok: false,
                    code: 'NO_AUTHENTICATED_SCOPE',
                    error: 'Thiếu mã tài khoản xác thực để đọc mẫu định dạng cục bộ.',
                    presets: [],
                    corruptedCount: 0
                });
            }
            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readonly');
                    } catch (txErr) {
                        var ce = classifyIdbError(txErr);
                        resolve({ ok: false, code: ce.code, error: ce.error, presets: [], corruptedCount: 0 });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var idx = store.index(INDEX_ACCOUNT);
                    var req = idx.getAll(acct);
                    req.onsuccess = function () {
                        var rows = Array.isArray(req.result) ? req.result : [];
                        var validList = [];
                        var corruptedCount = 0;
                        for (var i = 0; i < rows.length; i++) {
                            var checked = validatePresetDefinition(rows[i], { forStorage: true });
                            if (checked.valid && checked.preset.accountId === acct) {
                                validList.push(checked.preset);
                            } else {
                                corruptedCount++;
                            }
                        }
                        validList.sort(function (a, b) {
                            return (b.updatedAt || 0) - (a.updatedAt || 0);
                        });
                        resolve({ ok: true, presets: validList, corruptedCount: corruptedCount });
                    };
                    req.onerror = function () {
                        var ce = classifyIdbError(req.error);
                        resolve({ ok: false, code: ce.code, error: ce.error, presets: [], corruptedCount: 0 });
                    };
                });
            }).catch(function (err) {
                var ce = classifyIdbError(err);
                return { ok: false, code: ce.code, error: ce.error, presets: [], corruptedCount: 0 };
            });
        }

        function savePreset(accountId, presetInput, saveOpts) {
            saveOpts = saveOpts || {};
            var acct = normalizeScopeToken(accountId);
            if (!acct) {
                return Promise.resolve({
                    ok: false,
                    code: 'NO_AUTHENTICATED_SCOPE',
                    error: 'Thiếu mã tài khoản xác thực để lưu mẫu định dạng cục bộ.'
                });
            }
            if (!isPlainObject(presetInput)) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: 'Dữ liệu mẫu định dạng không hợp lệ.' });
            }

            var presetId = normalizeScopeToken(presetInput.presetId) || generatePresetId();
            var now = Date.now();
            var candidate = Object.assign({}, presetInput, {
                schemaVersion: PRESET_SCHEMA_VERSION,
                accountId: acct,
                presetId: presetId,
                storageKey: buildPresetStorageKey(acct, presetId),
                createdAt: presetInput.createdAt !== undefined ? presetInput.createdAt : now,
                updatedAt: now
            });
            var checked = validatePresetDefinition(candidate, { forStorage: true });
            if (!checked.valid) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: checked.error });
            }
            var cleanPreset = checked.preset;

            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (txErr) {
                        var ce = classifyIdbError(txErr);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var idx = store.index(INDEX_ACCOUNT);
                    var outcome = null;
                    var req = idx.getAll(acct);

                    req.onsuccess = function () {
                        var rows = Array.isArray(req.result) ? req.result : [];
                        var existingSameId = null;
                        var targetNameKey = normalizePresetNameKey(cleanPreset.name);
                        var validCount = 0;

                        for (var i = 0; i < rows.length; i++) {
                            var r = rows[i];
                            if (!r || r.accountId !== acct) continue;
                            validCount++;
                            if (r.presetId === cleanPreset.presetId) {
                                existingSameId = r;
                                continue;
                            }
                            if (normalizePresetNameKey(r.name) === targetNameKey) {
                                outcome = {
                                    ok: false,
                                    code: 'NAME_CONFLICT',
                                    error: 'Đã tồn tại mẫu định dạng mang tên "' + cleanPreset.name + '". Vui lòng chọn tên khác.'
                                };
                                return;
                            }
                        }

                        if (existingSameId && !saveOpts.allowOverwriteId) {
                            outcome = {
                                ok: false,
                                code: 'ID_CONFLICT',
                                error: 'Mã mẫu định dạng "' + cleanPreset.presetId + '" đã tồn tại.'
                            };
                            return;
                        }
                        if (!existingSameId && validCount >= maxPresetsPerAccount) {
                            outcome = {
                                ok: false,
                                code: 'LIMIT_EXCEEDED',
                                error: 'Đã đạt giới hạn tối đa ' + maxPresetsPerAccount + ' mẫu định dạng cho tài khoản này.'
                            };
                            return;
                        }

                        var recordToStore = Object.assign({}, cleanPreset, {
                            createdAt: existingSameId && typeof existingSameId.createdAt === 'number'
                                ? existingSameId.createdAt
                                : cleanPreset.createdAt,
                            updatedAt: Date.now()
                        });
                        try {
                            store.put(recordToStore);
                            outcome = { ok: true, preset: recordToStore };
                        } catch (putErr) {
                            var pe = classifyIdbError(putErr);
                            outcome = { ok: false, code: pe.code, error: pe.error };
                            try { tx.abort(); } catch (_) {}
                        }
                    };
                    req.onerror = function () {
                        var ce = classifyIdbError(req.error);
                        outcome = { ok: false, code: ce.code, error: ce.error };
                    };
                    tx.oncomplete = function () {
                        resolve(outcome || { ok: false, code: 'TRANSACTION_ERROR', error: 'Giao dịch lưu mẫu định dạng thất bại.' });
                    };
                    tx.onerror = function () {
                        var ce = classifyIdbError(tx.error || req.error);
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

        function renamePreset(accountId, presetId, newName) {
            var acct = normalizeScopeToken(accountId);
            var pid = normalizeScopeToken(presetId);
            if (!acct || !pid) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: 'Thiếu mã tài khoản hoặc mã mẫu cần đổi tên.' });
            }
            var nameCheck = validatePresetText(newName, 'Tên mẫu định dạng', MAX_PRESET_NAME_LENGTH, true);
            if (!nameCheck.valid) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: nameCheck.error });
            }

            return listPresets(acct).then(function (listRes) {
                if (!listRes.ok) return listRes;
                var found = null;
                for (var i = 0; i < listRes.presets.length; i++) {
                    if (listRes.presets[i].presetId === pid) {
                        found = listRes.presets[i];
                        break;
                    }
                }
                if (!found) {
                    return { ok: false, code: 'NOT_FOUND', error: 'Không tìm thấy mẫu định dạng cần đổi tên.' };
                }
                var updated = Object.assign({}, found, { name: nameCheck.value });
                return savePreset(acct, updated, { allowOverwriteId: true });
            });
        }

        function duplicatePreset(accountId, presetId) {
            var acct = normalizeScopeToken(accountId);
            var pid = normalizeScopeToken(presetId);
            if (!acct || !pid) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: 'Thiếu mã tài khoản hoặc mã mẫu cần nhân bản.' });
            }
            return listPresets(acct).then(function (listRes) {
                if (!listRes.ok) return listRes;
                var found = null;
                var nameMap = Object.create(null);
                for (var i = 0; i < listRes.presets.length; i++) {
                    var p = listRes.presets[i];
                    nameMap[normalizePresetNameKey(p.name)] = true;
                    if (p.presetId === pid) found = p;
                }
                if (!found) {
                    return { ok: false, code: 'NOT_FOUND', error: 'Không tìm thấy mẫu định dạng cần nhân bản.' };
                }
                var copyName = createUniqueName(found.name, nameMap, 'bản sao');
                return savePreset(acct, {
                    presetId: generatePresetId(),
                    name: copyName,
                    description: found.description,
                    style: found.style ? clonePlain(found.style) : null,
                    placement: found.placement ? clonePlain(found.placement) : null,
                    effect: found.effect ? clonePlain(found.effect) : null
                }, { allowOverwriteId: false });
            });
        }

        function deletePreset(accountId, presetId) {
            var storageKey = buildPresetStorageKey(accountId, presetId);
            if (!storageKey) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: 'Thiếu mã tài khoản hoặc mã mẫu cần xóa.' });
            }
            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (txErr) {
                        var ce = classifyIdbError(txErr);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var outcome = { ok: true, deleted: false };
                    var getReq = store.get(storageKey);
                    getReq.onsuccess = function () {
                        if (!getReq.result) {
                            outcome = { ok: true, deleted: false };
                            return;
                        }
                        store.delete(storageKey);
                        outcome = { ok: true, deleted: true };
                    };
                    getReq.onerror = function () {
                        var ce = classifyIdbError(getReq.error);
                        outcome = { ok: false, code: ce.code, error: ce.error };
                    };
                    tx.oncomplete = function () { resolve(outcome); };
                    tx.onerror = function () {
                        var ce = classifyIdbError(tx.error || getReq.error);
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

        function importPresetBackup(accountId, rawJsonText, importOpts) {
            importOpts = importOpts || {};
            var conflictStrategy = importOpts.conflictStrategy || 'reject'; // 'reject' | 'skip' | 'duplicate' | 'overwrite'
            var acct = normalizeScopeToken(accountId);
            if (!acct) {
                return Promise.resolve({
                    ok: false,
                    code: 'NO_AUTHENTICATED_SCOPE',
                    error: 'Thiếu mã tài khoản xác thực để nhập bộ mẫu định dạng.'
                });
            }

            var parsed = parseAndValidatePresetBackupJson(rawJsonText);
            if (!parsed.ok) {
                return Promise.resolve({ ok: false, code: 'INVALID_PAYLOAD', error: parsed.error });
            }

            return openDb().then(function (db) {
                return new Promise(function (resolve) {
                    var tx;
                    try {
                        tx = db.transaction(STORE_NAME, 'readwrite');
                    } catch (txErr) {
                        var ce = classifyIdbError(txErr);
                        resolve({ ok: false, code: ce.code, error: ce.error });
                        return;
                    }
                    var store = tx.objectStore(STORE_NAME);
                    var idx = store.index(INDEX_ACCOUNT);
                    var outcome = null;
                    var req = idx.getAll(acct);

                    req.onsuccess = function () {
                        var existingRows = Array.isArray(req.result) ? req.result : [];
                        var byId = Object.create(null);
                        var byName = Object.create(null);
                        var existingCount = 0;

                        for (var i = 0; i < existingRows.length; i++) {
                            var er = existingRows[i];
                            if (!er || er.accountId !== acct) continue;
                            existingCount++;
                            byId[er.presetId] = er;
                            byName[normalizePresetNameKey(er.name)] = er;
                        }

                        var conflicts = [];
                        var toWrite = [];
                        var skippedCount = 0;
                        var overwrittenCount = 0;
                        var duplicatedCount = 0;

                        for (var j = 0; j < parsed.presets.length; j++) {
                            var incoming = parsed.presets[j];
                            var idHit = byId[incoming.presetId] || null;
                            var nameHit = byName[normalizePresetNameKey(incoming.name)] || null;
                            var hasConflict = Boolean(idHit || nameHit);

                            if (hasConflict) {
                                conflicts.push({
                                    presetId: incoming.presetId,
                                    name: incoming.name,
                                    idConflict: !!idHit,
                                    nameConflict: !!nameHit
                                });
                                if (conflictStrategy === 'reject') {
                                    continue;
                                }
                                if (conflictStrategy === 'skip') {
                                    skippedCount++;
                                    continue;
                                }
                                if (conflictStrategy === 'duplicate') {
                                    var dupName = createUniqueName(incoming.name, byName, 'nhập');
                                    var dupId = generatePresetId();
                                    var dupRec = Object.assign({}, incoming, {
                                        presetId: dupId,
                                        name: dupName,
                                        accountId: acct,
                                        storageKey: buildPresetStorageKey(acct, dupId),
                                        updatedAt: Date.now()
                                    });
                                    byId[dupRec.presetId] = dupRec;
                                    byName[normalizePresetNameKey(dupRec.name)] = dupRec;
                                    toWrite.push({ record: dupRec, isNew: true });
                                    duplicatedCount++;
                                    continue;
                                }
                                if (conflictStrategy === 'overwrite') {
                                    var targetId = idHit ? idHit.presetId : (nameHit ? nameHit.presetId : incoming.presetId);
                                    var owRec = Object.assign({}, incoming, {
                                        presetId: targetId,
                                        accountId: acct,
                                        storageKey: buildPresetStorageKey(acct, targetId),
                                        updatedAt: Date.now()
                                    });
                                    // If both an idHit and a different nameHit exist, keep unique name cleanly
                                    if (idHit && nameHit && idHit.presetId !== nameHit.presetId) {
                                        owRec.name = createUniqueName(incoming.name, byName, 'nhập');
                                    }
                                    toWrite.push({ record: owRec, isNew: false });
                                    overwrittenCount++;
                                    continue;
                                }
                            } else {
                                var freshRec = Object.assign({}, incoming, {
                                    accountId: acct,
                                    storageKey: buildPresetStorageKey(acct, incoming.presetId),
                                    updatedAt: Date.now()
                                });
                                byId[freshRec.presetId] = freshRec;
                                byName[normalizePresetNameKey(freshRec.name)] = freshRec;
                                toWrite.push({ record: freshRec, isNew: true });
                            }
                        }

                        if (conflictStrategy === 'reject' && conflicts.length > 0) {
                            outcome = {
                                ok: false,
                                code: 'PRESET_CONFLICT',
                                conflicts: conflicts,
                                incomingCount: parsed.presets.length,
                                error: 'Phát hiện ' + conflicts.length + ' mẫu bị trùng mã hoặc tên với bộ mẫu hiện có. Không tự động ghi đè.'
                            };
                            return;
                        }

                        var netAdded = toWrite.filter(function (w) { return w.isNew; }).length;
                        if (existingCount + netAdded > maxPresetsPerAccount) {
                            outcome = {
                                ok: false,
                                code: 'LIMIT_EXCEEDED',
                                error: 'Nhập thêm sẽ vượt quá giới hạn tối đa ' + maxPresetsPerAccount + ' mẫu định dạng cho tài khoản này.'
                            };
                            return;
                        }

                        try {
                            for (var w = 0; w < toWrite.length; w++) {
                                store.put(toWrite[w].record);
                            }
                            outcome = {
                                ok: true,
                                importedCount: toWrite.length,
                                skippedCount: skippedCount,
                                overwrittenCount: overwrittenCount,
                                duplicatedCount: duplicatedCount,
                                conflicts: conflicts
                            };
                        } catch (putErr) {
                            var pe = classifyIdbError(putErr);
                            outcome = { ok: false, code: pe.code, error: pe.error };
                            try { tx.abort(); } catch (_) {}
                        }
                    };
                    req.onerror = function () {
                        var ce = classifyIdbError(req.error);
                        outcome = { ok: false, code: ce.code, error: ce.error };
                    };
                    tx.oncomplete = function () {
                        resolve(outcome || { ok: false, code: 'TRANSACTION_ERROR', error: 'Nhập bộ mẫu định dạng thất bại.' });
                    };
                    tx.onerror = function () {
                        var ce = classifyIdbError(tx.error || req.error);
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

        return {
            listPresets: listPresets,
            savePreset: savePreset,
            renamePreset: renamePreset,
            duplicatePreset: duplicatePreset,
            deletePreset: deletePreset,
            importPresetBackup: importPresetBackup,
            close: close
        };
    }

    return {
        PRESET_SCHEMA_VERSION: PRESET_SCHEMA_VERSION,
        PRESET_BACKUP_FORMAT: PRESET_BACKUP_FORMAT,
        PRESET_BACKUP_SCHEMA_VERSION: PRESET_BACKUP_SCHEMA_VERSION,
        DB_NAME: DB_NAME,
        DB_VERSION: DB_VERSION,
        STORE_NAME: STORE_NAME,
        MAX_PRESETS_PER_ACCOUNT: MAX_PRESETS_PER_ACCOUNT,
        MAX_PRESET_NAME_LENGTH: MAX_PRESET_NAME_LENGTH,
        MAX_PRESET_DESCRIPTION_LENGTH: MAX_PRESET_DESCRIPTION_LENGTH,
        MAX_PRESET_BACKUP_BYTES: MAX_PRESET_BACKUP_BYTES,
        normalizeScopeToken: normalizeScopeToken,
        generatePresetId: generatePresetId,
        buildPresetStorageKey: buildPresetStorageKey,
        validatePresetDefinition: validatePresetDefinition,
        buildPresetBackupEnvelope: buildPresetBackupEnvelope,
        parseAndValidatePresetBackupJson: parseAndValidatePresetBackupJson,
        createPresetStore: createPresetStore
    };
}));
