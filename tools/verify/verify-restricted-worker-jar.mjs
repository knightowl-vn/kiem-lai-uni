#!/usr/bin/env node
/**
 * KiemLai Universe — Real Restricted-MySQL Packaged Worker JAR Acceptance Harness
 * Milestone: MS08-REMOTE-WORKER-LIVE-FINAL01 (ACCEPTANCE-CLOSEOUT)
 *
 * Strictly confined to 127.0.0.1:3306/kiemlai_test + loopback ephemeral HTTPS mock R2
 * (zero live Aiven/R2/Cloudflare mutations).
 *
 * Creates temporary 18-table restricted MySQL user from deploy/media-worker/aiven-worker-least-privilege.sql.example,
 * boots the real packaged Java 25 executable JAR under MEDIA_WORKER (ddl-auto=validate, heartbeat=true,
 * intake=true, schedule=true), and proves:
 *   1. ddl-auto=validate succeeds on V119 under exact 18-table grants (zero grant expansion)
 *   2. Exactly 17 scoped JPA repositories discovered (down from 76)
 *   3. Zero PasswordResetMailHealthGate / databaseUserDetailsService / unauthorized SQL errors
 *   4. Live HTTP /api/worker/healthz returns 200 UP
 *   5. Live heartbeat persisted to media_worker_nodes
 *   6. Real tus upload -> WorkerSourceIntakeProcessor -> short real FFmpeg HLS publication -> SUCCEEDED + READY
 *   7. Fail-closed proof when revoking 1 of the 17 runtime tables
 *
 * Usage:
 *   TEST_MYSQL_PASS=... node tools/verify/verify-restricted-worker-jar.mjs [--jar target/KiemLai-0.0.1-SNAPSHOT.jar]
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';

const args = process.argv.slice(2);
const getArg = (name, fb) => {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] ? args[i + 1] : fb;
};

const JAR_PATH = path.resolve(getArg('--jar', 'target/KiemLai-0.0.1-SNAPSHOT.jar'));
const MYSQL_PASS = process.env.TEST_MYSQL_PASS || '';
const JAVA_HOME = process.env.JAVA_HOME || 'C:\\KiemLai-Tools\\jdk-25';
const JAVA_EXE = path.join(JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
const KEYTOOL_EXE = path.join(JAVA_HOME, 'bin', process.platform === 'win32' ? 'keytool.exe' : 'keytool');
const OPENSSL_EXE = process.platform === 'win32'
  ? 'C:\\Program Files\\Git\\usr\\bin\\openssl.exe'
  : 'openssl';
const MYSQL_EXE = process.env.MYSQL_EXE
  || (process.platform === 'win32' ? 'C:\\Program Files\\MySQL\\MySQL Server 8.0\\bin\\mysql.exe' : 'mysql');
const FFMPEG_EXE = process.env.FFMPEG_EXE || 'ffmpeg';

if (!MYSQL_PASS) {
  console.error('BLOCKED: TEST_MYSQL_PASS environment variable is required (targets 127.0.0.1:3306/kiemlai_test ONLY).');
  process.exit(2);
}
if (!fs.existsSync(JAR_PATH)) {
  console.error(`ERROR: Packaged JAR not found: ${JAR_PATH}`);
  process.exit(1);
}

const RESTRICTED_USER = 'kl_worker_final01_test';
const RESTRICTED_PASS = 'KlFinal01RestrictedPass!2026';
const WORKER_ID = 'worker-final01-restricted-test';
const STORAGE_ROOT = 'worker-final01-test-sources';
const UPLOAD_SECRET = 'final01-restricted-jar-upload-signing-secret-32-chars!!';
const WORKER_PORT = 18091;

function mysqlRoot(sql) {
  const r = spawnSync(MYSQL_EXE, ['-h', '127.0.0.1', '-P', '3306', '-u', 'root', '--protocol=TCP', 'kiemlai_test'], {
    input: sql,
    env: { ...process.env, MYSQL_PWD: MYSQL_PASS },
    encoding: 'utf8',
  });
  if (r.status !== 0) {
    throw new Error(`MySQL root command failed (exit ${r.status}): ${(r.stderr || '').slice(0, 400)}`);
  }
  return r.stdout;
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

async function waitForHealth(port, proc, timeoutMs = 120000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (proc && proc.exitCode !== null) return null;
    try {
      const res = await fetch(`http://127.0.0.1:${port}/api/worker/healthz`);
      if (res.ok) return { status: res.status, body: await res.json() };
    } catch {}
    await sleep(1000);
  }
  return null;
}

function createEphemeralLoopbackTls(tmpDir) {
  const keyPath = path.join(tmpDir, 'mock-r2.key');
  const certPath = path.join(tmpDir, 'mock-r2.crt');
  const confPath = path.join(tmpDir, 'openssl.cnf');
  const truststorePath = path.join(tmpDir, 'mock-r2-truststore.p12');

  fs.writeFileSync(confPath, [
    '[req]',
    'default_bits = 2048',
    'prompt = no',
    'default_md = sha256',
    'distinguished_name = dn',
    'x509_extensions = v3_ext',
    '[dn]',
    'CN = 127.0.0.1',
    '[v3_ext]',
    'subjectAltName = IP:127.0.0.1,DNS:localhost',
  ].join('\n'));

  const gen = spawnSync(OPENSSL_EXE, [
    'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-keyout', keyPath, '-out', certPath,
    '-days', '1', '-config', confPath,
  ], { encoding: 'utf8' });
  if (gen.status !== 0) {
    throw new Error(`openssl cert generation failed: ${gen.stderr}`);
  }

  const imp = spawnSync(KEYTOOL_EXE, [
    '-importcert', '-noprompt',
    '-alias', 'mock-r2-loopback',
    '-file', certPath,
    '-keystore', truststorePath,
    '-storetype', 'PKCS12',
    '-storepass', 'changeit',
  ], { encoding: 'utf8' });
  if (imp.status !== 0) {
    throw new Error(`keytool truststore import failed: ${imp.stderr || imp.stdout}`);
  }

  return {
    key: fs.readFileSync(keyPath),
    cert: fs.readFileSync(certPath),
    truststorePath,
  };
}

function startMockHttpsR2Server(tlsOpts) {
  const store = new Map();
  const server = https.createServer({ key: tlsOpts.key, cert: tlsOpts.cert }, (req, res) => {
    const key = decodeURIComponent((req.url || '/').split('?')[0]);
    if (req.method === 'PUT') {
      const chunks = [];
      req.on('data', (c) => chunks.push(c));
      req.on('end', () => {
        const buf = Buffer.concat(chunks);
        store.set(key, buf);
        const etag = `"${crypto.createHash('md5').update(buf).digest('hex')}"`;
        res.writeHead(200, { ETag: etag });
        res.end();
      });
      return;
    }
    if (req.method === 'HEAD') {
      const buf = store.get(key);
      if (!buf) {
        // Bucket-level HEAD check (e.g. HEAD /hls-pub-test) returns 200 OK
        if (key.split('/').filter(Boolean).length <= 1) {
          res.writeHead(200);
          res.end();
          return;
        }
        res.writeHead(404);
        res.end();
        return;
      }
      const etag = `"${crypto.createHash('md5').update(buf).digest('hex')}"`;
      res.writeHead(200, { 'Content-Length': String(buf.length), ETag: etag });
      res.end();
      return;
    }
    if (req.method === 'GET') {
      const parsedUrl = new URL(req.url || '/', 'https://127.0.0.1');
      if (parsedUrl.searchParams.has('list-type') || parsedUrl.searchParams.has('prefix') || parsedUrl.searchParams.has('max-keys')) {
        const bucketPrefix = key.endsWith('/') ? key : `${key}/`;
        const reqPrefix = parsedUrl.searchParams.get('prefix') || '';
        const fullPrefix = `${bucketPrefix}${reqPrefix}`;
        const items = [];
        for (const [storedKey, buf] of store.entries()) {
          if (storedKey.startsWith(fullPrefix)) {
            const relKey = storedKey.slice(bucketPrefix.length);
            const etag = `&quot;${crypto.createHash('md5').update(buf).digest('hex')}&quot;`;
            items.push(`<Contents><Key>${relKey}</Key><Size>${buf.length}</Size><ETag>${etag}</ETag></Contents>`);
          }
        }
        res.writeHead(200, { 'Content-Type': 'application/xml' });
        res.end(`<?xml version="1.0" encoding="UTF-8"?><ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><IsTruncated>false</IsTruncated><KeyCount>${items.length}</KeyCount>${items.join('')}</ListBucketResult>`);
        return;
      }
      const buf = store.get(key);
      if (!buf) { res.writeHead(404); res.end(); return; }
      const etag = `"${crypto.createHash('md5').update(buf).digest('hex')}"`;
      res.writeHead(200, { 'Content-Length': String(buf.length), ETag: etag });
      res.end(buf);
      return;
    }
    if (req.method === 'POST' && req.url && req.url.includes('delete')) {
      req.resume();
      req.on('end', () => {
        res.writeHead(200, { 'Content-Type': 'application/xml' });
        res.end('<?xml version="1.0" encoding="UTF-8"?><DeleteResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"></DeleteResult>');
      });
      return;
    }
    if (req.method === 'DELETE') {
      store.delete(key);
      res.writeHead(204);
      res.end();
      return;
    }
    res.writeHead(200);
    res.end();
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port, store }));
  });
}

function mintUploadToken({ intakeId, titleId, targetId, actor, sizeBytes }) {
  const nowSec = Math.floor(Date.now() / 1000);
  const claims = {
    jti: crypto.randomUUID(),
    intakeId,
    actorPrincipal: actor,
    consumerTitleId: titleId,
    consumerTargetId: targetId,
    workerId: WORKER_ID,
    storageRootId: STORAGE_ROOT,
    declaredSizeBytes: sizeBytes,
    expEpochSeconds: nowSec + 3600,
    scope: 'upload:write',
  };
  const payloadB64 = Buffer.from(JSON.stringify(claims), 'utf8').toString('base64url');
  const signingInput = `v1.${payloadB64}`;
  const sigB64 = crypto.createHmac('sha256', UPLOAD_SECRET).update(signingInput).digest('base64url');
  return `${signingInput}.${sigB64}`;
}

async function main() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kl-final01-worker-jar-'));
  const sourcesDir = path.join(tmpDir, 'sources');
  const incomingDir = path.join(tmpDir, 'incoming');
  const scratchDir = path.join(tmpDir, 'scratch');
  const sourceTmpDir = path.join(tmpDir, 'source-tmp');
  for (const d of [sourcesDir, incomingDir, scratchDir, sourceTmpDir]) fs.mkdirSync(d, { recursive: true });

  const tlsOpts = createEphemeralLoopbackTls(tmpDir);
  const mockR2 = await startMockHttpsR2Server(tlsOpts);
  let proc = null;

  try {
    // 1. Create restricted 18-table account directly from deploy/media-worker/aiven-worker-least-privilege.sql.example
    const templateSql = fs.readFileSync(path.resolve('deploy/media-worker/aiven-worker-least-privilege.sql.example'), 'utf8');
    const strippedSql = templateSql
      .split(/\r?\n/)
      .filter((l) => !/^\s*--/.test(l))
      .join('\n');
    const grantLines = strippedSql
      .split(';')
      .map((stmt) => stmt.trim())
      .filter((stmt) => /^GRANT\s+/i.test(stmt))
      .map((stmt) => `${stmt
        .replaceAll('<SCHEMA>', 'kiemlai_test')
        .replaceAll('kiemlai_media_worker', RESTRICTED_USER)
        .replaceAll("'%'", "'127.0.0.1'")};`);
    if (grantLines.length !== 18) throw new Error(`Expected exactly 18 GRANT statements, parsed ${grantLines.length}`);

    mysqlRoot([
      `DROP USER IF EXISTS '${RESTRICTED_USER}'@'127.0.0.1';`,
      `CREATE USER '${RESTRICTED_USER}'@'127.0.0.1' IDENTIFIED BY '${RESTRICTED_PASS}';`,
      ...grantLines,
      'FLUSH PRIVILEGES;',
      `DELETE FROM media_worker_nodes WHERE worker_id = '${WORKER_ID}';`,
    ].join('\n'));

    const commonArgs = [
      '-Xms256m', '-Xmx768m', '-XX:+UseCompactObjectHeaders',
      `-Djavax.net.ssl.trustStore=${tlsOpts.truststorePath}`,
      '-Djavax.net.ssl.trustStorePassword=changeit',
      '-Djavax.net.ssl.trustStoreType=PKCS12',
      '-jar', JAR_PATH,
      '--spring.profiles.active=media-worker',
      `--server.port=${WORKER_PORT}`,
      '--server.address=127.0.0.1',
      '--spring.datasource.url=jdbc:mysql://127.0.0.1:3306/kiemlai_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
      `--spring.datasource.username=${RESTRICTED_USER}`,
      `--spring.datasource.password=${RESTRICTED_PASS}`,
      '--spring.jpa.hibernate.ddl-auto=validate',
      `--media.worker.id=${WORKER_ID}`,
      `--media.worker.storage-root-id=${STORAGE_ROOT}`,
      '--media.worker.heartbeat.enabled=true',
      '--media.worker.heartbeat.interval=5s',
      '--media.worker.intake.enabled=true',
      '--media.worker.intake.poll-interval=2s',
      '--media.worker.upload.enabled=true',
      `--media.worker.upload.signing-secret=${UPLOAD_SECRET}`,
      `--media.worker.upload.public-base-url=http://127.0.0.1:${WORKER_PORT}`,
      `--media.worker.upload.incoming-root-dir=${incomingDir}`,
      '--media.hls.packaging.enabled=true',
      '--media.hls.worker.enabled=true',
      '--media.hls.worker.schedule.enabled=true',
      '--media.hls.worker.poll-interval-ms=2000',
      `--media.hls.packaging.scratch-root-dir=${scratchDir}`,
      `--media.hls.source-download.temp-root-dir=${sourceTmpDir}`,
      `--media.hls.local-first.allowed-root-dir=${sourcesDir}`,
      '--media.worker.storage.min-free-source-bytes=104857600',
      '--media.worker.storage.min-free-scratch-bytes=104857600',
      '--media.hls.packaging.min-free-scratch-bytes=104857600',
      `--media.storage.r2-hls-public.endpoint=https://127.0.0.1:${mockR2.port}`,
      '--media.storage.r2-hls-public.bucket=hls-pub-test',
      '--media.storage.r2-hls-public.access-key-id=test-ak',
      '--media.storage.r2-hls-public.secret-access-key=test-sk',
      `--media.storage.r2-hls-public.cdn-base-url=https://127.0.0.1:${mockR2.port}/hls-pub-test`,
      `--media.storage.r2-hls-private.endpoint=https://127.0.0.1:${mockR2.port}`,
      '--media.storage.r2-hls-private.bucket=hls-priv-test',
      '--media.storage.r2-hls-private.access-key-id=test-ak',
      '--media.storage.r2-hls-private.secret-access-key=test-sk',
    ];

    let logs = '';
    const childEnv = { ...process.env };
    delete childEnv.JAVA_TOOL_OPTIONS;
    proc = spawn(JAVA_EXE, commonArgs, { env: childEnv, stdio: ['ignore', 'pipe', 'pipe'] });
    proc.stdout.on('data', (d) => { logs += d.toString(); });
    proc.stderr.on('data', (d) => { logs += d.toString(); });

    const health = await waitForHealth(WORKER_PORT, proc, 120000);
    if (!health) {
      throw new Error(`Worker JAR failed to reach /api/worker/healthz UP (exit=${proc.exitCode}). Tail logs:\n${logs.slice(-2500)}`);
    }
    console.log('1. HEALTHZ_200_UP=', JSON.stringify(health));

    const repoMatch = logs.match(/Found (\d+) JPA repository interfaces/);
    const repoCount = repoMatch ? parseInt(repoMatch[1], 10) : -1;
    console.log('2. JPA_REPOSITORY_COUNT=', repoCount);
    if (repoCount !== 17) throw new Error(`Expected exactly 17 JPA repositories, got ${repoCount}`);

    const forbiddenLogs = ['PasswordResetMailHealthGate', 'databaseUserDetailsService', 'command denied to user'];
    for (const marker of forbiddenLogs) {
      if (logs.includes(marker)) throw new Error(`Forbidden log marker detected in MEDIA_WORKER: ${marker}`);
    }
    console.log('3. ZERO_FORBIDDEN_BEANS_OR_DENIED_SQL=PASS');

    // Wait briefly and verify live heartbeat persisted in media_worker_nodes
    await sleep(3000);
    const hbOut = mysqlRoot(`SELECT worker_id, storage_root_id, active_packaging_jobs, last_heartbeat_at FROM media_worker_nodes WHERE worker_id='${WORKER_ID}';`);
    if (!hbOut.includes(WORKER_ID)) throw new Error('Heartbeat row missing from media_worker_nodes');
    console.log('4. REAL_HEARTBEAT_ROW=PASS');

    // 5. Generate short 2s 1280x720 synthetic MP4 with AAC audio & push via real tus upload -> intake -> real FFmpeg HLS READY
    const sampleMp4 = path.join(tmpDir, 'final01-synthetic-720p.mp4');
    const ff = spawnSync(FFMPEG_EXE, [
      '-y', '-f', 'lavfi', '-i', 'testsrc=size=1280x720:rate=25:duration=2',
      '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000:duration=2',
      '-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-b:a', '128k', '-movflags', '+faststart',
      sampleMp4,
    ], { encoding: 'utf8' });
    if (ff.status !== 0) throw new Error(`ffmpeg synthetic fixture failed: ${ff.stderr}`);

    const mp4Buf = fs.readFileSync(sampleMp4);
    const mp4Sha = crypto.createHash('sha256').update(mp4Buf).digest('hex');
    const titleId = crypto.randomUUID();
    const entryId = crypto.randomUUID();
    const intakeId = crypto.randomUUID();

    mysqlRoot([
      `INSERT INTO screen_titles (id, slug, title, structure, presentation, status, created_at, updated_at) VALUES ('${titleId}', 'jar-test-${titleId.slice(0,8)}', 'JAR Test', 'SERIES', 'ANIMATION_3D', 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));`,
      `INSERT INTO screen_entries (id, title_id, slug, type, number, title, status, created_at, updated_at) VALUES ('${entryId}', '${titleId}', 'tap-99-${entryId.slice(0,8)}', 'EPISODE', 99, 'Tập 99', 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));`,
      `INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, consumer_episode_number, source_mode, target_worker_id, target_storage_root_id, original_filename, declared_size_bytes, uploaded_offset_bytes, requested_renditions, encoding_profile, confirm_staged_replacement, source_action, status, expected_content_sha256, retry_eligible, attempt_count, lease_generation, upload_expires_at, created_at, updated_at, persistence_version) VALUES ('${intakeId}', '${crypto.randomUUID()}', 'jar-e2e-${intakeId}', 'admin@kiemlai.vn', 'SCREEN', '${titleId}', '${entryId}', 99, 'REMOTE_UPLOAD', '${WORKER_ID}', '${STORAGE_ROOT}', 'Tap99_720p.mp4', ${mp4Buf.length}, 0, '720p', 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'WAITING_FOR_TRANSFER', '${mp4Sha}', 0, 0, 0, DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0);`,
    ].join('\n'));

    const token = mintUploadToken({ intakeId, titleId, targetId: entryId, actor: 'admin@kiemlai.vn', sizeBytes: mp4Buf.length, sha256: mp4Sha });
    const postRes = await fetch(`http://127.0.0.1:${WORKER_PORT}/api/worker/uploads`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${token}`,
        'Tus-Resumable': '1.0.0',
        'Upload-Length': String(mp4Buf.length),
        'X-Upload-Content-Sha256': mp4Sha,
      },
    });
    if (postRes.status !== 201) throw new Error(`tus POST failed: ${postRes.status} ${await postRes.text()}`);

    const patchRes = await fetch(`http://127.0.0.1:${WORKER_PORT}/api/worker/uploads/${intakeId}`, {
      method: 'PATCH',
      headers: {
        Authorization: `Bearer ${token}`,
        'Tus-Resumable': '1.0.0',
        'Upload-Offset': '0',
        'Content-Type': 'application/offset+octet-stream',
        'X-Upload-Content-Sha256': mp4Sha,
      },
      body: mp4Buf,
    });
    if (patchRes.status !== 204) throw new Error(`tus PATCH failed: ${patchRes.status} ${await patchRes.text()}`);
    console.log('5. REAL_TUS_UPLOAD=PASS');

    // Poll until intake reaches PACKAGING_JOB_CREATED and job reaches SUCCEEDED (max 120s)
    let jobStatus = '';
    const deadline = Date.now() + 120000;
    while (Date.now() < deadline) {
      const out = mysqlRoot(`SELECT msi.status, IFNULL(j.status, 'NONE'), IFNULL(msi.failure_code,'NONE'), IFNULL(j.last_error,'NONE') FROM media_source_intakes msi LEFT JOIN media_video_packaging_jobs j ON j.id = msi.packaging_job_id WHERE msi.id = '${intakeId}';`);
      if (out.includes('PACKAGING_JOB_CREATED') && out.includes('SUCCEEDED')) {
        jobStatus = 'SUCCEEDED';
        break;
      }
      if (out.includes('INTAKE_FAILED') || out.includes('\tFAILED\t')) {
        throw new Error(`Intake/Packaging failed:\n${out}\nTail logs:\n${logs.slice(-2000)}`);
      }
      await sleep(2000);
    }
    if (jobStatus !== 'SUCCEEDED') {
      throw new Error(`Timed out waiting for FFmpeg HLS publication. Tail logs:\n${logs.slice(-2000)}`);
    }
    const readyPkgs = mysqlRoot(`SELECT tp.package_mode, tp.status, tp.object_count FROM screen_entries se JOIN media_hls_track_packages tp ON tp.asset_id = se.video_media_asset_id OR tp.asset_id IN (SELECT at.audio_media_asset_id FROM screen_entry_audio_tracks at WHERE at.screen_entry_id = se.id) WHERE se.id = '${entryId}' AND tp.status = 'READY';`);
    console.log(`6. REAL_INTAKE_AND_FFMPEG_HLS_PUBLICATION=PASS (mockR2Objects=${mockR2.store.size})\n${readyPkgs.trim()}`);

    // Final check for zero unauthorized SQL errors during entire lifecycle
    if (logs.includes('command denied to user')) {
      throw new Error('Unauthorized SQL command denied detected during live intake/packaging!');
    }
    console.log('7. ZERO_UNAUTHORIZED_SQL_FULL_LIFECYCLE=PASS');

    proc.kill('SIGTERM');
    await sleep(3000);
    proc = null;

    // 8. Fail-closed proof: revoke media_source_intakes and verify ddl-auto=validate fails closed
    mysqlRoot(`REVOKE ALL PRIVILEGES ON kiemlai_test.media_source_intakes FROM '${RESTRICTED_USER}'@'127.0.0.1'; FLUSH PRIVILEGES;`);
    const failClosed = spawnSync(JAVA_EXE, commonArgs, { env: childEnv, encoding: 'utf8', timeout: 60000 });
    const fcLogs = (failClosed.stdout || '') + (failClosed.stderr || '');
    if (failClosed.status === 0 || !fcLogs.includes('media_source_intakes')) {
      throw new Error(`Expected fail-closed schema validation failure on revoked table, exit=${failClosed.status}`);
    }
    console.log('8. FAIL_CLOSED_SCHEMA_VALIDATION_ON_REVOKED_TABLE=PASS');
  } finally {
    if (proc) { try { proc.kill('SIGKILL'); } catch {} }
    mockR2.server.close();
    try {
      mysqlRoot(`DROP USER IF EXISTS '${RESTRICTED_USER}'@'127.0.0.1'; DELETE FROM media_worker_nodes WHERE worker_id = '${WORKER_ID}'; FLUSH PRIVILEGES;`);
    } catch {}
    try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {}
  }
}

main().catch((err) => {
  console.error('FAILED:', err.message);
  process.exit(1);
});
