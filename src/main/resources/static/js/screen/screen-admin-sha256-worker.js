/**
 * Dedicated Web Worker computing streaming FIPS 180-4 SHA-256 over bounded 4 MiB File.slice()
 * buffers off the main browser UI thread (O(1) heap memory, zero main-thread UI stalls, DEF-08/DEF-11).
 */
'use strict';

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
            block.set(bytes.subarray(pos), 0);
            blockLen = len - pos;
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

self.onmessage = async function (ev) {
    var msg = ev && ev.data ? ev.data : {};
    var id = msg.id;
    var file = msg.file;
    var sliceBytes = Math.max(256 * 1024, Number(msg.sliceBytes) || (4 * 1024 * 1024));
    try {
        if (!file || typeof file.slice !== 'function') {
            throw new Error('Không thể đọc tệp gốc trong tiến trình nền.');
        }
        var total = Number(file.size) || 0;
        var hasher = createStreamingSha256();
        var offset = 0;
        var lastReportMs = 0;
        self.postMessage({ id: id, type: 'progress', hashedBytes: 0, totalBytes: total, percent: 0 });
        while (offset < total) {
            var end = Math.min(total, offset + sliceBytes);
            var ab = await file.slice(offset, end).arrayBuffer();
            hasher.update(new Uint8Array(ab));
            offset = end;
            var now = Date.now();
            if (offset >= total || (now - lastReportMs) >= 120) {
                lastReportMs = now;
                var pct = total > 0 ? Math.min(100, Math.round((offset * 100) / total)) : 100;
                self.postMessage({ id: id, type: 'progress', hashedBytes: offset, totalBytes: total, percent: pct });
            }
        }
        self.postMessage({ id: id, type: 'done', sha256Hex: hasher.digestHex() });
    } catch (err) {
        self.postMessage({ id: id, type: 'error', message: (err && err.message) || 'Lỗi tính mã SHA-256.' });
    }
};
