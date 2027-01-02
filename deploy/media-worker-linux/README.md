# Kiếm Lai Universe — Simplified Kali Linux Media Worker Deployment Guide

- **Platform:** Java 25 LTS + Spring Boot 4.2.1 (`MS08-REMOTE-WORKER-LIVE-FINAL01`)
- **Target Host:** Kali Linux 2026.2 (`i7-10610U` 4c/8t, 16 GB RAM, NVMe `/opt/kiemlai-worker`)
- **Co-Hosted Services Preserved Untouched:** VieNeu TTS (`:8000`), Ollama (`:11434`), `cloudflared` (`media.kiemlaiuni.com -> 127.0.0.1:8091`)

## Package Contents (Secret-Free)

| File | Purpose |
|---|---|
| `app/kiemlai-media-worker.jar` | Runnable Java 25 Spring Boot 4.2.1 executable JAR (Lombok & unused AWS HTTP5 excluded; `cloudinary-http5:2.8.0`) |
| `install-media-worker.sh` | Idempotent installer/updater (`--preflight`, `--install-only`, `--activate`); safely initializes absent or example-placeholder `media-worker.env` from `--env-source` (with backup) while NEVER overwriting configured real secrets |
| `start-media-worker.sh` | Foreground launcher & preflight validator (supplies minimal-env production defaults; rejects placeholders, typo keys & duplicate `/api/worker/uploads` suffixes) |
| `media-worker.env.example` | Minimal 18-key environment template (tuning defaults live in Spring + launcher) |
| `kiemlai-media-worker.service` | Hardened non-root `systemd` unit (`MemoryHigh=3500M`, `MemoryMax=4500M`, `CPUQuota=400%`, `CPUWeight=50`, `OOMScoreAdjust=300`, `Nice=10`, `IOSchedulingClass=best-effort`, `TimeoutStopSec=45`) |
| `import-aiven-ca.sh` | Helper to import Aiven MySQL CA PEM into a Java PKCS12 truststore for `sslMode=VERIFY_IDENTITY` |
| `update-media-worker-from-release.sh` | Owner-triggered pull-only updater over outbound HTTPS to GitHub Releases with SHA-256 verification, active-job/transfer guard, and automatic rollback |
| `SHA256SUMS.txt` | Package integrity manifest |

---

## Shortest Two-Machine Commands

### 1. Windows PowerShell (Prepare Pairing + Start Default `WEB_ONLY` Web)

```powershell
# Reconcile .env pairing keys (with backup) + generate ACL-protected Kali env & restricted Aiven SQL outside Git:
.\deploy\media-worker\setup-two-machine.ps1 -PrepareFiles

# Start Windows Web (WEB_ONLY is now default; applies Flyway V117/V118; preserves Narration FFmpeg; use -Integrated only as dev fallback):
.\start-web.ps1
```

Apply `%LOCALAPPDATA%\KiemLai-Secrets\worker-kali-01\aiven-worker-grant.sql` (17 tables only, `REQUIRE SSL`, zero DDL, zero `ALL PRIVILEGES`) in Aiven Console/CLI as your Aiven admin user.

### 2. Copy Secret-Free Bundle + Secret Env to Kali (from Windows PowerShell)

```powershell
scp -r D:\KiemLai-deploy\media-worker-linux <kali-user>@<kali-ip>:/tmp/kiemlai-worker-bundle
scp "$env:LOCALAPPDATA\KiemLai-Secrets\worker-kali-01\media-worker.env" <kali-user>@<kali-ip>:/tmp/media-worker.env
```

### 3. Single Idempotent Kali Command (Preflight or Direct Activate)

```bash
# Optional zero-change preflight validating the intended effective env (even if /opt/kiemlai-worker/media-worker.env still has old example placeholders):
sudo bash /tmp/kiemlai-worker-bundle/install-media-worker.sh --preflight --env-source /tmp/media-worker.env

# Install/update JAR + replace example-placeholder env (with backup; preserves valid real secrets on future runs) + enable automatic boot + verify local healthz:
sudo bash /tmp/kiemlai-worker-bundle/install-media-worker.sh --env-source /tmp/media-worker.env --activate && rm -f /tmp/media-worker.env
```

Expected local health check (automatically verified by `--activate`):
```bash
curl -sS http://127.0.0.1:8091/api/worker/healthz
# {"status":"UP","workerId":"worker-kali-01","protocolVersion":1,"acceptingUploads":true,"activeTransfers":0}
```

### Cloudflare Tunnel Route Note (`media.kiemlaiuni.com`)

- If your existing Cloudflare Tunnel ingress forwards only the upload path (e.g. `media.kiemlaiuni.com/api/worker/uploads*` -> `http://127.0.0.1:8091`), direct browser-to-Kali `tus` uploads and Admin Worker Health (`/admin/screen/worker-health`, backed by Aiven DB heartbeats) work immediately with **zero** tunnel changes.
- Public `curl -sS https://media.kiemlaiuni.com/api/worker/healthz` requires either a root hostname route (`media.kiemlaiuni.com` -> `http://127.0.0.1:8091`) or an explicit matching `/api/worker/healthz` ingress rule in Cloudflare Zero Trust.

Open `http://127.0.0.1:8080/admin/screen/worker-health` on Windows `WEB_ONLY` to confirm `worker-kali-01` is `ONLINE`.

---

## Future USB-Free Updates (Pull-Only GitHub Releases), Logs & Rollback

```bash
# Owner-triggered pull-only update from an explicit GitHub Release tag (outbound HTTPS only; refuses update during active FFmpeg or tus transfers; verifies SHA256SUMS.txt; auto-rolls back on failed healthz):
sudo bash /opt/kiemlai-worker/update-media-worker-from-release.sh --version worker-v1.0.0

# Optional offline/local bundle update (existing valid media-worker.env, sources, checkpoints, logs are NEVER touched):
sudo bash /tmp/kiemlai-worker-bundle/install-media-worker.sh --activate

# Live logs & service status:
journalctl -u kiemlai-media-worker.service -f
tail -n 100 /opt/kiemlai-worker/logs/kiemlai-media-worker.log

# Instant rollback to previous JAR backup:
sudo systemctl stop kiemlai-media-worker.service
sudo cp /opt/kiemlai-worker/app/kiemlai-media-worker.jar.prev /opt/kiemlai-worker/app/kiemlai-media-worker.jar
sudo systemctl start kiemlai-media-worker.service
```
