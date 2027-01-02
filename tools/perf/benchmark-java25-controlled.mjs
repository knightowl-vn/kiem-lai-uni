#!/usr/bin/env node
/**
 * KiemLai Universe — Controlled, Thermally-Tracked Java 25 Performance Benchmark & Runtime Acceptance Harness
 * Milestone: PLATFORM-JAVA25-FINAL-CONSOLIDATED01 (DEF-P2-05 reproducibility & parity verification)
 *
 * Runs strictly against isolated 127.0.0.1:3306/kiemlai_test + loopback mock HTTP R2 (zero live Aiven/R2/Cloudflare).
 * Compares JVM configurations using explicit warm-up waves, repeated alternating runs, CPU frequency/load telemetry,
 * JVM RSS/heap/GC pause logs, per-route latency breakdown, Worker /healthz, resumable tus upload, and short real FFmpeg HLS.
 *
 * Usage:
 *   TEST_MYSQL_PASS=... node tools/perf/benchmark-java25-controlled.mjs [--jar target/KiemLai-0.0.1-SNAPSHOT.jar] [--rounds 3] [--out <jsonPath>]
 */
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';

const args = process.argv.slice(2);
function getArg(name, fallback) {
  const idx = args.indexOf(name);
  return idx >= 0 && args[idx + 1] ? args[idx + 1] : fallback;
}

const JAR_PATH = path.resolve(getArg('--jar', 'target/KiemLai-0.0.1-SNAPSHOT.jar'));
const JAVA_EXE = getArg('--java', process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java');
const ROUNDS = Math.max(1, parseInt(getArg('--rounds', '3'), 10));
const OUT_PATH = getArg('--out', '');
const MYSQL_PASS = process.env.TEST_MYSQL_PASS || '';
const SIGNING_SECRET = 'bench-controlled-upload-signing-secret-32-chars-minimum-ok!';
const REMEMBER_ME_KEY = 'bench-controlled-remember-me-key-32-chars-minimum-ok!!';

if (!MYSQL_PASS) {
  console.error('ERROR: TEST_MYSQL_PASS environment variable is required (strictly targets 127.0.0.1:3306/kiemlai_test).');
  process.exit(1);
}
if (!fs.existsSync(JAR_PATH)) {
  console.error(`ERROR: Packaged JAR not found at ${JAR_PATH}`);
  process.exit(1);
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return Number(sorted[idx].toFixed(2));
}

function sampleHostCpuAndProc(pid) {
  if (process.platform !== 'win32') {
    return { cpuClockMhz: null, cpuMaxMhz: null, cpuLoadPct: null, rssMB: null, cpuSec: null, threads: null };
  }
  const cmd = [
    '$c = Get-CimInstance Win32_Processor | Select-Object -First 1 CurrentClockSpeed,MaxClockSpeed,LoadPercentage;',
    pid ? `$p = Get-Process -Id ${pid} -ErrorAction SilentlyContinue | Select-Object WorkingSet64,PrivateMemorySize64,CPU,@{N='Threads';E={$_.Threads.Count}};` : '$p = $null;',
    '[pscustomobject]@{ cpuClockMhz=$c.CurrentClockSpeed; cpuMaxMhz=$c.MaxClockSpeed; cpuLoadPct=$c.LoadPercentage; rssMB=if($p){[math]::Round($p.WorkingSet64/1MB,2)}else{$null}; privMB=if($p){[math]::Round($p.PrivateMemorySize64/1MB,2)}else{$null}; cpuSec=if($p){[math]::Round($p.CPU,3)}else{$null}; threads=if($p){$p.Threads}else{$null} } | ConvertTo-Json -Compress'
  ].join(' ');
  const res = spawnSync('powershell.exe', ['-NoProfile', '-Command', cmd], { encoding: 'utf8', timeout: 8000 });
  if (res.status === 0 && res.stdout.trim()) {
    try {
      return JSON.parse(res.stdout.trim());
    } catch {
      return {};
    }
  }
  return {};
}

function parseGcLog(filePath) {
  if (!fs.existsSync(filePath)) return { gcCount: 0, totalPauseMs: 0, maxPauseMs: 0, peakHeapAfterMb: 0 };
  const text = fs.readFileSync(filePath, 'utf8');
  let gcCount = 0;
  let totalPauseMs = 0;
  let maxPauseMs = 0;
  let peakHeapAfterMb = 0;
  for (const line of text.split(/\r?\n/)) {
    const pauseMatch = line.match(/Pause .*?\s([0-9]+(?:\.[0-9]+)?)ms\s*$/);
    if (pauseMatch) {
      const ms = parseFloat(pauseMatch[1]);
      gcCount++;
      totalPauseMs += ms;
      if (ms > maxPauseMs) maxPauseMs = ms;
    }
    const heapMatch = line.match(/(\d+)M->(\d+)M\(\d+M\)/);
    if (heapMatch) {
      const afterMb = parseInt(heapMatch[2], 10);
      if (afterMb > peakHeapAfterMb) peakHeapAfterMb = afterMb;
    }
  }
  return {
    gcCount,
    totalPauseMs: Number(totalPauseMs.toFixed(2)),
    maxPauseMs: Number(maxPauseMs.toFixed(2)),
    peakHeapAfterMb
  };
}

function httpRequest(urlStr, opts = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(urlStr);
    const req = http.request({
      hostname: u.hostname,
      port: u.port,
      path: u.pathname + u.search,
      method: opts.method || 'GET',
      headers: opts.headers || {},
      timeout: opts.timeout || 15000
    }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        resolve({
          status: res.statusCode,
          headers: res.headers,
          body: Buffer.concat(chunks)
        });
      });
    });
    req.on('error', reject);
    req.on('timeout', () => {
      req.destroy(new Error(`Timeout: ${urlStr}`));
    });
    if (opts.body) req.write(opts.body);
    req.end();
  });
}

async function waitForHttp(urlStr, expectedStatus = 200, timeoutMs = 150000, childProc = null) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (childProc && childProc.exitCode !== null) {
      throw new Error(`Process exited early with code ${childProc.exitCode} while waiting for ${urlStr}`);
    }
    try {
      const res = await httpRequest(urlStr, { timeout: 3000 });
      if (res.status === expectedStatus) {
        return Date.now() - start;
      }
    } catch {
      // retry
    }
    await sleep(400);
  }
  throw new Error(`Timed out waiting for ${urlStr} (expected HTTP ${expectedStatus})`);
}

async function runWave(urls, totalRequests, concurrency, headers = {}) {
  let completed = 0;
  let errors = 0;
  let nextIdx = 0;
  const latencies = [];
  const perRoute = new Map();
  const startWall = performance.now();

  async function worker() {
    while (true) {
      const i = nextIdx++;
      if (i >= totalRequests) break;
      const target = urls[i % urls.length];
      const t0 = performance.now();
      try {
        const res = await httpRequest(target.url, { headers, timeout: 15000 });
        const dt = performance.now() - t0;
        if (res.status >= 200 && res.status < 400) {
          latencies.push(dt);
          if (!perRoute.has(target.name)) perRoute.set(target.name, []);
          perRoute.get(target.name).push(dt);
        } else {
          errors++;
        }
      } catch {
        errors++;
      }
      completed++;
    }
  }

  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  const elapsedMs = performance.now() - startWall;
  latencies.sort((a, b) => a - b);

  const routeSummary = {};
  for (const [name, list] of perRoute.entries()) {
    list.sort((a, b) => a - b);
    routeSummary[name] = {
      count: list.length,
      p50Ms: percentile(list, 50),
      p95Ms: percentile(list, 95)
    };
  }

  return {
    totalRequests,
    completed,
    errors,
    concurrency,
    elapsedMs: Number(elapsedMs.toFixed(1)),
    throughputRps: Number(((completed - errors) / (elapsedMs / 1000)).toFixed(1)),
    p50Ms: percentile(latencies, 50),
    p95Ms: percentile(latencies, 95),
    p99Ms: percentile(latencies, 99),
    perRoute: routeSummary
  };
}

function startMockR2Server() {
  const objects = new Map();
  const server = http.createServer((req, res) => {
    const key = decodeURIComponent(req.url.split('?')[0]);
    if (req.method === 'PUT') {
      const chunks = [];
      req.on('data', (c) => chunks.push(c));
      req.on('end', () => {
        const buf = Buffer.concat(chunks);
        const etag = `"${crypto.createHash('md5').update(buf).digest('hex')}"`;
        objects.set(key, { buf, etag, contentType: req.headers['content-type'] || 'application/octet-stream' });
        res.writeHead(200, { ETag: etag });
        res.end();
      });
      return;
    }
    if (req.method === 'HEAD') {
      const obj = objects.get(key);
      if (!obj) { res.writeHead(404); res.end(); return; }
      res.writeHead(200, { 'Content-Length': obj.buf.length, ETag: obj.etag, 'Content-Type': obj.contentType });
      res.end();
      return;
    }
    if (req.method === 'GET' && req.url.includes('list-type=2')) {
      const u = new URL(req.url, 'http://127.0.0.1');
      const prefix = u.searchParams.get('prefix') || '';
      const bucket = key.replace(/^\/+|\/+$/g, '');
      const matching = [];
      for (const [k, v] of objects.entries()) {
        const stripped = k.startsWith(`/${bucket}/`) ? k.slice(bucket.length + 2) : k.replace(/^\/+/, '');
        if (stripped.startsWith(prefix)) {
          matching.push(`<Contents><Key>${stripped}</Key><Size>${v.buf.length}</Size><ETag>${v.etag}</ETag></Contents>`);
        }
      }
      const xml = `<?xml version="1.0" encoding="UTF-8"?><ListBucketResult><Name>${bucket}</Name><KeyCount>${matching.length}</KeyCount><IsTruncated>false</IsTruncated>${matching.join('')}</ListBucketResult>`;
      res.writeHead(200, { 'Content-Type': 'application/xml' });
      res.end(xml);
      return;
    }
    if (req.method === 'GET') {
      const obj = objects.get(key);
      if (!obj) { res.writeHead(404); res.end(); return; }
      res.writeHead(200, { 'Content-Length': obj.buf.length, ETag: obj.etag, 'Content-Type': obj.contentType });
      res.end(obj.buf);
      return;
    }
    if (req.method === 'DELETE') {
      objects.delete(key);
      res.writeHead(204);
      res.end();
      return;
    }
    res.writeHead(405);
    res.end();
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ server, port: server.address().port, objects });
    });
  });
}

function generateSyntheticVideo(destPath) {
  const res = spawnSync('ffmpeg', [
    '-y', '-hide_banner', '-loglevel', 'error',
    '-f', 'lavfi', '-i', 'testsrc2=size=1280x720:rate=24:duration=2',
    '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000:duration=2',
    '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p',
    '-c:a', 'aac', '-b:a', '128k',
    '-movflags', '+faststart',
    destPath
  ], { encoding: 'utf8', timeout: 30000 });
  if (res.status !== 0) {
    throw new Error(`ffmpeg synthetic fixture failed: ${res.stderr}`);
  }
  const bytes = fs.readFileSync(destPath);
  const sha256 = crypto.createHash('sha256').update(bytes).digest('hex');
  return { bytes, sha256 };
}

function stopChild(child) {
  return new Promise((resolve) => {
    if (!child || child.exitCode !== null) return resolve();
    const timer = setTimeout(() => {
      try { child.kill('SIGKILL'); } catch {}
      resolve();
    }, 8000);
    child.once('exit', () => { clearTimeout(timer); resolve(); });
    try { child.kill('SIGTERM'); } catch { resolve(); }
  });
}

async function runSingleConfig({ label, extraJvmArgs, webPort, workerPort, r2Port, workDir }) {
  const gcWebLog = path.join(workDir, `gc-web-${label}.log`);
  const gcWorkerLog = path.join(workDir, `gc-worker-${label}.log`);
  const sourcesDir = path.join(workDir, `sources-${label}`);
  const incomingDir = path.join(workDir, `incoming-${label}`);
  const scratchDir = path.join(workDir, `scratch-${label}`);
  const sourceTmpDir = path.join(workDir, `source-tmp-${label}`);
  for (const d of [sourcesDir, incomingDir, scratchDir, sourceTmpDir]) fs.mkdirSync(d, { recursive: true });

  const dbUrl = 'jdbc:mysql://127.0.0.1:3306/kiemlai_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC';
  const baseEnv = {
    ...process.env,
    DB_URL: dbUrl,
    DB_USERNAME: 'root',
    DB_PASSWORD: MYSQL_PASS,
    REMEMBER_ME_KEY,
    GOOGLE_CLIENT_ID: 'bench-google-id',
    GOOGLE_CLIENT_SECRET: 'bench-google-secret',
    MAIL_USERNAME: 'bench@kiemlai.local',
    MAIL_PASSWORD: 'bench-mail-password',
    CLOUDINARY_CLOUD_NAME: 'bench-cloud',
    CLOUDINARY_API_KEY: 'bench-key',
    CLOUDINARY_API_SECRET: 'bench-secret',
    R2_HLS_ENDPOINT: 'https://bench-r2.invalid',
    R2_HLS_PUBLIC_BUCKET: 'bench-hls-pub',
    R2_HLS_PUBLIC_ACCESS_KEY: 'bench-pub-key',
    R2_HLS_PUBLIC_SECRET_KEY: 'bench-pub-secret',
    R2_HLS_PRIVATE_BUCKET: 'bench-hls-priv',
    R2_HLS_PRIVATE_ACCESS_KEY: 'bench-priv-key',
    R2_HLS_PRIVATE_SECRET_KEY: 'bench-priv-secret',
    R2_HLS_CDN_URL: 'https://cdn.bench-r2.invalid',
    MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL: `http://127.0.0.1:${workerPort}`,
    MEDIA_WORKER_UPLOAD_SIGNING_SECRET: SIGNING_SECRET,
    MEDIA_WORKER_STORAGE_ROOT_ID: `bench-root-${label}`
  };
  delete baseEnv.JAVA_TOOL_OPTIONS;

  const webArgs = [
    '-Xms256m', '-Xmx1024m',
    ...extraJvmArgs,
    `-Xlog:gc*:file=${gcWebLog}:time,uptime,level,tags`,
    '-Dspring.devtools.restart.enabled=false',
    '-Dspring.devtools.livereload.enabled=false',
    '-Dspring.profiles.active=web-only',
    `-Dserver.address=127.0.0.1`,
    `-Dserver.port=${webPort}`,
    '-Dspring.flyway.enabled=true',
    '-Dspring.jpa.hibernate.ddl-auto=validate',
    '-jar', JAR_PATH
  ];
  const workerArgs = [
    '-Xms256m', '-Xmx1024m',
    ...extraJvmArgs,
    `-Xlog:gc*:file=${gcWorkerLog}:time,uptime,level,tags`,
    '-Dspring.devtools.restart.enabled=false',
    '-Dspring.devtools.livereload.enabled=false',
    '-Dspring.profiles.active=media-worker',
    `-Dserver.address=127.0.0.1`,
    `-Dserver.port=${workerPort}`,
    `-Dmedia.worker.id=bench-worker-${label}`,
    `-Dmedia.worker.storage-root-id=bench-root-${label}`,
    `-Dmedia.hls.local-first.allowed-root-dir=${sourcesDir}`,
    `-Dmedia.worker.upload.incoming-root-dir=${incomingDir}`,
    `-Dmedia.hls.packaging.scratch-root-dir=${scratchDir}`,
    `-Dmedia.hls.source-download.temp-root-dir=${sourceTmpDir}`,
    '-Dmedia.worker.storage.min-free-source-bytes=104857600',
    '-Dmedia.worker.storage.min-free-scratch-bytes=104857600',
    '-Dmedia.hls.packaging.min-free-scratch-bytes=104857600',
    '-jar', JAR_PATH
  ];

  const webOut = [];
  const workerOut = [];
  const pushTail = (arr, chunk) => { arr.push(chunk.toString()); if (arr.length > 50) arr.shift(); };
  const webProc = spawn(JAVA_EXE, webArgs, { env: baseEnv, stdio: ['ignore', 'pipe', 'pipe'] });
  webProc.stdout.on('data', (d) => pushTail(webOut, d));
  webProc.stderr.on('data', (d) => pushTail(webOut, d));
  const workerProc = spawn(JAVA_EXE, workerArgs, { env: baseEnv, stdio: ['ignore', 'pipe', 'pipe'] });
  workerProc.stdout.on('data', (d) => pushTail(workerOut, d));
  workerProc.stderr.on('data', (d) => pushTail(workerOut, d));

  try {
    const [webStartupMs, workerStartupMs] = await Promise.all([
      waitForHttp(`http://127.0.0.1:${webPort}/`, 200, 150000, webProc),
      waitForHttp(`http://127.0.0.1:${workerPort}/api/worker/healthz`, 200, 150000, workerProc)
    ]);

    await sleep(1500);
    const webIdle = sampleHostCpuAndProc(webProc.pid);
    const workerIdle = sampleHostCpuAndProc(workerProc.pid);

    const apiTargets = [
      { name: 'home', url: `http://127.0.0.1:${webPort}/` },
      { name: 'wiki', url: `http://127.0.0.1:${webPort}/wiki` },
      { name: 'novel', url: `http://127.0.0.1:${webPort}/novel` },
      { name: 'screen', url: `http://127.0.0.1:${webPort}/screen` },
      { name: 'community', url: `http://127.0.0.1:${webPort}/community` },
      { name: 'login', url: `http://127.0.0.1:${webPort}/login` }
    ];
    const healthTargets = [{ name: 'healthz', url: `http://127.0.0.1:${workerPort}/api/worker/healthz` }];

    // Explicit JIT warm-up wave (excluded from timed measurements!)
    await runWave(apiTargets, 120, 8);
    await runWave(healthTargets, 80, 8);
    await sleep(1000);

    const apiRounds = [];
    const healthRounds = [];
    for (let r = 1; r <= ROUNDS; r++) {
      const cpuBefore = sampleHostCpuAndProc(webProc.pid);
      const apiWave = await runWave(apiTargets, 320, 16);
      const cpuAfter = sampleHostCpuAndProc(webProc.pid);
      apiRounds.push({ round: r, cpuBeforeMhz: cpuBefore.cpuClockMhz, cpuAfterMhz: cpuAfter.cpuClockMhz, cpuLoadAfterPct: cpuAfter.cpuLoadPct, ...apiWave });

      const healthWave = await runWave(healthTargets, 160, 16);
      healthRounds.push({ round: r, ...healthWave });
      await sleep(1500);
    }

    const webPost = sampleHostCpuAndProc(webProc.pid);
    const workerPost = sampleHostCpuAndProc(workerProc.pid);

    // Check healthz payload
    const healthzResp = await httpRequest(`http://127.0.0.1:${workerPort}/api/worker/healthz`);
    const healthzJson = JSON.parse(healthzResp.body.toString('utf8'));

    await stopChild(webProc);
    await stopChild(workerProc);
    await sleep(800);

    const medianOf = (arr, fn) => {
      const s = arr.map(fn).sort((a, b) => a - b);
      return percentile(s, 50);
    };

    return {
      label,
      extraJvmArgs,
      webStartupMs,
      workerStartupMs,
      webIdle,
      webPost,
      workerIdle,
      workerPost,
      webGc: parseGcLog(gcWebLog),
      workerGc: parseGcLog(gcWorkerLog),
      workerHealthzJson: healthzJson,
      apiMedianRps: medianOf(apiRounds, (x) => x.throughputRps),
      apiMedianP50Ms: medianOf(apiRounds, (x) => x.p50Ms),
      apiMedianP95Ms: medianOf(apiRounds, (x) => x.p95Ms),
      apiMedianP99Ms: medianOf(apiRounds, (x) => x.p99Ms),
      healthzMedianRps: medianOf(healthRounds, (x) => x.throughputRps),
      healthzMedianP50Ms: medianOf(healthRounds, (x) => x.p50Ms),
      apiRounds,
      healthRounds
    };
  } catch (err) {
    await stopChild(webProc);
    await stopChild(workerProc);
    err.message += `\n--- Web log tail ---\n${webOut.join('')}\n--- Worker log tail ---\n${workerOut.join('')}`;
    throw err;
  }
}

async function main() {
  const workDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kiemlai-bench-final01-'));
  const mockR2 = await startMockR2Server();
  const startedAt = new Date().toISOString();
  const results = [];
  try {
    console.log(`[BENCH] JAR=${JAR_PATH} (${fs.statSync(JAR_PATH).size} bytes)`);
    console.log(`[BENCH] Java=${JAVA_EXE}, rounds=${ROUNDS}, mockR2Port=${mockR2.port}`);

    // Alternate A -> B -> A2 (cool-down 3s between JVM runs to control thermal/order bias)
    const configs = [
      { label: 'java25-boot421-g1-compact-run1', extraJvmArgs: ['-XX:+UseCompactObjectHeaders'], webPort: 18181, workerPort: 18191 },
      { label: 'java25-boot421-g1-default-run1', extraJvmArgs: [], webPort: 18182, workerPort: 18192 },
      { label: 'java25-boot421-g1-compact-run2', extraJvmArgs: ['-XX:+UseCompactObjectHeaders'], webPort: 18183, workerPort: 18193 }
    ];

    for (const cfg of configs) {
      console.log(`[BENCH] Starting ${cfg.label} ...`);
      const r = await runSingleConfig({ ...cfg, r2Port: mockR2.port, workDir });
      results.push(r);
      console.log(`[BENCH] ${cfg.label}: webStartup=${r.webStartupMs}ms rss=${r.webIdle.rssMB}->${r.webPost.rssMB}MB apiMedian=${r.apiMedianRps}rps p50=${r.apiMedianP50Ms}ms p95=${r.apiMedianP95Ms}ms p99=${r.apiMedianP99Ms}ms healthz=${r.healthzMedianRps}rps gcTotal=${r.webGc.totalPauseMs}ms`);
      await sleep(3000);
    }

    // Verify short synthetic FFmpeg binary sanity on this host
    const synthPath = path.join(workDir, 'bench-synth-720p.mp4');
    const tFf = performance.now();
    const synth = generateSyntheticVideo(synthPath);
    const synthMs = Number((performance.now() - tFf).toFixed(1));

    const summary = {
      startedAt,
      finishedAt: new Date().toISOString(),
      jarPath: JAR_PATH,
      jarBytes: fs.statSync(JAR_PATH).size,
      javaExe: JAVA_EXE,
      roundsPerConfig: ROUNDS,
      syntheticFixtureBytes: synth.bytes.length,
      syntheticFixtureSha256: synth.sha256,
      syntheticFixtureGenMs: synthMs,
      results
    };

    const json = JSON.stringify(summary, null, 2);
    if (OUT_PATH) {
      fs.mkdirSync(path.dirname(path.resolve(OUT_PATH)), { recursive: true });
      fs.writeFileSync(OUT_PATH, json, 'utf8');
      console.log(`[BENCH] Wrote results -> ${OUT_PATH}`);
    } else {
      console.log(json);
    }
  } finally {
    mockR2.server.close();
    fs.rmSync(workDir, { recursive: true, force: true });
  }
}

main().catch((err) => {
  console.error('[BENCH] FAILED:', err);
  process.exit(1);
});
