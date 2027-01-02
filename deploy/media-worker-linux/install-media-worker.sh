#!/usr/bin/env bash
# ==============================================================================
# KiemLai Universe — Idempotent Kali Linux Media Worker Installer / Updater
# Platform: Java 25 LTS + Spring Boot 4.2.1 (PLATFORM-JAVA25-FINAL-CONSOLIDATED01)
#
# Safe to run repeatedly on initial setup OR JAR/script updates:
#   - Reuses existing `kiemlai-worker` account and `/opt/kiemlai-worker` directories
#   - Safely initializes missing OR example/placeholder `media-worker.env` from `--env-source`
#     (backing up the replaced placeholder file), while NEVER overwriting valid real secrets
#   - NEVER deletes or modifies `sources/`, `incoming/`, `scratch/`, `source-tmp/`, or `logs/`
#   - Protects JAR, launcher, and systemd unit (`root:kiemlai-worker` / `root:root`) so the
#     unprivileged service account cannot modify its own executable or unit definition
#   - NEVER modifies co-hosted VieNeu TTS, Ollama, or cloudflared services
#
# Usage:
#   sudo ./install-media-worker.sh --preflight [--env-source /tmp/media-worker.env]
#   sudo ./install-media-worker.sh --install-only [--env-source /tmp/media-worker.env]
#   sudo ./install-media-worker.sh --activate [--env-source /tmp/media-worker.env]
#
# Optional flags:
#   --bundle-dir <dir>   Source bundle directory (default: directory of this script)
#   --home <dir>         Install root (default: /opt/kiemlai-worker)
#   --env-source <file>  Initialize target env when absent OR containing example placeholders
#                        (never overwrites an existing env file containing real secrets)
#   --systemd-dir <dir>  systemd unit directory (default: /etc/systemd/system)
#   --service-user <u>   Service user (default: kiemlai-worker)
#   --service-group <g>  Service group (default: kiemlai-worker)
#   --skip-systemd       Skip systemd unit install/reload (useful for dry-run/local tests)
# ==============================================================================
set -euo pipefail

MODE="install-only"
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
BUNDLE_DIR="${SCRIPT_DIR}"
WORKER_HOME="/opt/kiemlai-worker"
ENV_SOURCE=""
SYSTEMD_DIR="/etc/systemd/system"
SERVICE_USER="kiemlai-worker"
SERVICE_GROUP="kiemlai-worker"
SKIP_SYSTEMD=false
HEALTH_TIMEOUT_SEC=60

log_info() { printf '[INSTALL] %s\n' "$*"; }
log_warn() { printf '[WARN] %s\n' "$*" >&2; }
fail()     { printf '[ERROR] %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --preflight|--dry-run) MODE="preflight"; shift ;;
    --install-only)        MODE="install-only"; shift ;;
    --activate)            MODE="activate"; shift ;;
    --bundle-dir)          BUNDLE_DIR="$2"; shift 2 ;;
    --home)                WORKER_HOME="$2"; shift 2 ;;
    --env-source)          ENV_SOURCE="$2"; shift 2 ;;
    --systemd-dir)         SYSTEMD_DIR="$2"; shift 2 ;;
    --service-user)        SERVICE_USER="$2"; shift 2 ;;
    --service-group)       SERVICE_GROUP="$2"; shift 2 ;;
    --skip-systemd)        SKIP_SYSTEMD=true; shift ;;
    -h|--help)
      sed -n '1,30p' "${BASH_SOURCE[0]}"
      exit 0
      ;;
    *) fail "Unknown argument: $1" ;;
  esac
done

SRC_JAR="${BUNDLE_DIR}/app/kiemlai-media-worker.jar"
SRC_LAUNCHER="${BUNDLE_DIR}/start-media-worker.sh"
SRC_ENV_EXAMPLE="${BUNDLE_DIR}/media-worker.env.example"
SRC_SERVICE="${BUNDLE_DIR}/kiemlai-media-worker.service"
SRC_IMPORT_CA="${BUNDLE_DIR}/import-aiven-ca.sh"
SRC_UPDATER="${BUNDLE_DIR}/update-media-worker-from-release.sh"

[ -f "${SRC_JAR}" ]         || fail "Missing bundle JAR: ${SRC_JAR}"
[ -f "${SRC_LAUNCHER}" ]    || fail "Missing bundle launcher: ${SRC_LAUNCHER}"
[ -f "${SRC_ENV_EXAMPLE}" ] || fail "Missing bundle env example: ${SRC_ENV_EXAMPLE}"
[ -f "${SRC_SERVICE}" ]     || fail "Missing bundle systemd unit: ${SRC_SERVICE}"
[ -f "${SRC_IMPORT_CA}" ]   || fail "Missing bundle Aiven CA helper: ${SRC_IMPORT_CA}"
[ -f "${SRC_UPDATER}" ]     || fail "Missing bundle pull-only updater: ${SRC_UPDATER}"

# 1. Verify runtime prerequisites (Java 25+, FFmpeg libx264/aac, FFprobe, >= 10 GiB free)
JAVA_BIN="${JAVA_BIN:-$(command -v java || true)}"
[ -n "${JAVA_BIN}" ] && [ -x "${JAVA_BIN}" ] || fail "Java 25+ not found in PATH."
JAVA_VER_LINE="$("${JAVA_BIN}" -version 2>&1 | head -n 1)"
JAVA_MAJOR="$(printf '%s\n' "${JAVA_VER_LINE}" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
if [ -z "${JAVA_MAJOR}" ] || [ "${JAVA_MAJOR}" -lt 25 ]; then
  fail "Java 25 LTS or newer is required; found: ${JAVA_VER_LINE}"
fi

FFMPEG_BIN="$(command -v ffmpeg || true)"
FFPROBE_BIN="$(command -v ffprobe || true)"
[ -n "${FFMPEG_BIN}" ] && [ -x "${FFMPEG_BIN}" ] || fail "ffmpeg not found."
[ -n "${FFPROBE_BIN}" ] && [ -x "${FFPROBE_BIN}" ] || fail "ffprobe not found."
ENCODERS="$("${FFMPEG_BIN}" -hide_banner -encoders 2>/dev/null || true)"
grep -Eq '(^|[[:space:]])libx264([[:space:]]|$)' <<< "${ENCODERS}" || fail "FFmpeg encoder libx264 missing."
grep -Eq '(^|[[:space:]])aac([[:space:]]|$)' <<< "${ENCODERS}" || fail "FFmpeg encoder aac missing."

CHECK_DISK="${WORKER_HOME}"
while [ ! -d "${CHECK_DISK}" ] && [ "${CHECK_DISK}" != "/" ]; do
  CHECK_DISK="$(dirname -- "${CHECK_DISK}")"
done
AVAIL_KB="$(df -Pk "${CHECK_DISK}" | awk 'NR==2 {print $4}')"
AVAIL_GB=$(( AVAIL_KB / 1024 / 1024 ))
if [ "${AVAIL_GB}" -lt 10 ]; then
  fail "Insufficient free disk space on ${CHECK_DISK}: ${AVAIL_GB} GiB free (minimum 10 GiB)."
fi

TARGET_JAR="${WORKER_HOME}/app/kiemlai-media-worker.jar"
TARGET_LAUNCHER="${WORKER_HOME}/start-media-worker.sh"
TARGET_IMPORT_CA="${WORKER_HOME}/import-aiven-ca.sh"
TARGET_UPDATER="${WORKER_HOME}/update-media-worker-from-release.sh"
TARGET_ENV_EXAMPLE="${WORKER_HOME}/media-worker.env.example"
TARGET_ENV="${WORKER_HOME}/media-worker.env"
TARGET_SERVICE="${SYSTEMD_DIR}/kiemlai-media-worker.service"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

# Returns 0 (true) if an env file contains example/placeholder markers or zero active key=value assignments.
is_placeholder_env_file() {
  local env_path="$1"
  [ -f "${env_path}" ] || return 1
  local active_lines
  active_lines="$(grep -Ev '^[[:space:]]*(#|$)' "${env_path}" | tr -d '\r' || true)"
  if [ -z "${active_lines}" ]; then
    return 0
  fi
  if grep -Eq 'REPLACE_WITH|REPLACE_AIVEN_HOST|REPLACE_PORT|REPLACE_ACCOUNT_ID|REPLACE_PUBLIC_HLS_BUCKET|REPLACE_PRIVATE_AUDIO_BUCKET|<REPLACE_|CHANGE_ME' <<< "${active_lines}"; then
    return 0
  fi
  return 1
}

TARGET_ENV_STATE="absent"
if [ -f "${TARGET_ENV}" ]; then
  if is_placeholder_env_file "${TARGET_ENV}"; then
    TARGET_ENV_STATE="placeholder"
  else
    TARGET_ENV_STATE="configured"
  fi
fi

if [ -n "${ENV_SOURCE}" ]; then
  [ -f "${ENV_SOURCE}" ] || fail "Specified --env-source not found: ${ENV_SOURCE}"
  if [ "${TARGET_ENV_STATE}" != "configured" ] && is_placeholder_env_file "${ENV_SOURCE}"; then
    fail "Specified --env-source (${ENV_SOURCE}) still contains placeholder values (REPLACE_*). Generate a real env file first."
  fi
fi

NEW_JAR_SHA="$(sha256_of "${SRC_JAR}")"
OLD_JAR_SHA=""
[ -f "${TARGET_JAR}" ] && OLD_JAR_SHA="$(sha256_of "${TARGET_JAR}")"

log_info "=== KiemLai Media Worker Installer (mode=${MODE}) ==="
log_info "  Bundle Dir  : ${BUNDLE_DIR}"
log_info "  Worker Home : ${WORKER_HOME} (${AVAIL_GB} GiB free)"
log_info "  Java        : ${JAVA_VER_LINE}"
log_info "  FFmpeg      : ${FFMPEG_BIN} (libx264+aac verified)"
log_info "  Bundle JAR  : sha256=${NEW_JAR_SHA}"
if [ -n "${OLD_JAR_SHA}" ]; then
  if [ "${OLD_JAR_SHA}" = "${NEW_JAR_SHA}" ]; then
    log_info "  Existing JAR: IDENTICAL (no-op update)"
  else
    log_info "  Existing JAR: sha256=${OLD_JAR_SHA} (will back up to .prev and replace atomically)"
  fi
else
  log_info "  Existing JAR: none (fresh install)"
fi
if [ "${TARGET_ENV_STATE}" = "configured" ]; then
  log_info "  Existing Env: CONFIGURED REAL SECRETS (PRESERVED; ${TARGET_ENV} will NOT be overwritten)"
elif [ "${TARGET_ENV_STATE}" = "placeholder" ]; then
  if [ -n "${ENV_SOURCE}" ]; then
    log_info "  Existing Env: EXAMPLE PLACEHOLDER (${TARGET_ENV} will be backed up and initialized from --env-source)"
  else
    log_warn "  Existing Env: EXAMPLE PLACEHOLDER (${TARGET_ENV} still has REPLACE_* markers; pass --env-source to initialize)"
  fi
else
  if [ -n "${ENV_SOURCE}" ]; then
    log_info "  Existing Env: absent (will initialize from --env-source)"
  else
    log_info "  Existing Env: absent"
  fi
fi

if [ "${MODE}" = "preflight" ]; then
  EFFECTIVE_ENV=""
  if [ "${TARGET_ENV_STATE}" = "configured" ]; then
    EFFECTIVE_ENV="${TARGET_ENV}"
    if [ -n "${ENV_SOURCE}" ]; then
      log_info "Note: --env-source ignored because ${TARGET_ENV} already holds valid configured secrets."
    fi
  elif [ -n "${ENV_SOURCE}" ]; then
    EFFECTIVE_ENV="${ENV_SOURCE}"
    log_info "Validating intended effective env from --env-source (${ENV_SOURCE})..."
  elif [ "${TARGET_ENV_STATE}" = "placeholder" ]; then
    fail "${TARGET_ENV} contains only example placeholder values (REPLACE_*). Re-run with '--env-source /tmp/media-worker.env' to validate and initialize it safely."
  fi

  if [ -n "${EFFECTIVE_ENV}" ]; then
    log_info "Running launcher dry-run validation against ${EFFECTIVE_ENV}..."
    KIEMLAI_WORKER_HOME="${WORKER_HOME}" \
      KIEMLAI_WORKER_ENV="${EFFECTIVE_ENV}" \
      KIEMLAI_WORKER_JAR="${SRC_JAR}" \
      bash "${SRC_LAUNCHER}" --preflight-only
  else
    log_warn "No ${TARGET_ENV} and no --env-source provided; skipping live env validation in --preflight mode."
  fi
  log_info "PREFLIGHT / DRY-RUN OK (zero files modified)."
  exit 0
fi

# 2. Reuse existing system account (only create if absent and running as root)
IS_ROOT=false
[ "$(id -u)" -eq 0 ] && IS_ROOT=true
if [ "${IS_ROOT}" = "true" ]; then
  if ! id -u "${SERVICE_USER}" >/dev/null 2>&1; then
    log_info "Creating system user ${SERVICE_USER}..."
    useradd --system --home-dir "${WORKER_HOME}" --shell /usr/sbin/nologin "${SERVICE_USER}"
  else
    log_info "Reusing existing account: ${SERVICE_USER}"
  fi
fi

# 3. Ensure directory layout exists without touching any existing files inside data dirs
mkdir -p \
  "${WORKER_HOME}/app" \
  "${WORKER_HOME}/incoming" \
  "${WORKER_HOME}/sources" \
  "${WORKER_HOME}/scratch" \
  "${WORKER_HOME}/source-tmp" \
  "${WORKER_HOME}/logs"

# 4. Atomically install/update JAR (backup previous JAR when changed; never touch data dirs)
if [ "${OLD_JAR_SHA}" != "${NEW_JAR_SHA}" ]; then
  if [ -f "${TARGET_JAR}" ]; then
    cp -p "${TARGET_JAR}" "${TARGET_JAR}.prev"
    log_info "Backed up previous JAR to ${TARGET_JAR}.prev"
  fi
  TMP_JAR="${TARGET_JAR}.tmp.$$"
  cp "${SRC_JAR}" "${TMP_JAR}"
  chmod 0644 "${TMP_JAR}"
  mv -f "${TMP_JAR}" "${TARGET_JAR}"
  log_info "Installed updated JAR -> ${TARGET_JAR}"
else
  log_info "JAR already up to date -> ${TARGET_JAR}"
fi

# 5. Install launcher, operational helpers, and reference example atomically (never overwrite real media-worker.env!)
TMP_LAUNCHER="${TARGET_LAUNCHER}.tmp.$$"
cp "${SRC_LAUNCHER}" "${TMP_LAUNCHER}"
chmod 0755 "${TMP_LAUNCHER}"
mv -f "${TMP_LAUNCHER}" "${TARGET_LAUNCHER}"

TMP_IMPORT_CA="${TARGET_IMPORT_CA}.tmp.$$"
cp "${SRC_IMPORT_CA}" "${TMP_IMPORT_CA}"
chmod 0755 "${TMP_IMPORT_CA}"
mv -f "${TMP_IMPORT_CA}" "${TARGET_IMPORT_CA}"
log_info "Installed Aiven CA helper -> ${TARGET_IMPORT_CA}"

TMP_UPDATER="${TARGET_UPDATER}.tmp.$$"
cp "${SRC_UPDATER}" "${TMP_UPDATER}"
chmod 0755 "${TMP_UPDATER}"
mv -f "${TMP_UPDATER}" "${TARGET_UPDATER}"
log_info "Installed pull-only updater -> ${TARGET_UPDATER}"

cp "${SRC_ENV_EXAMPLE}" "${TARGET_ENV_EXAMPLE}"
chmod 0644 "${TARGET_ENV_EXAMPLE}"

if [ "${TARGET_ENV_STATE}" = "configured" ]; then
  log_info "Preserved existing configured secrets: ${TARGET_ENV}"
  if [ -n "${ENV_SOURCE}" ]; then
    log_info "Ignored --env-source because ${TARGET_ENV} already holds valid real secrets."
  fi
elif [ "${TARGET_ENV_STATE}" = "placeholder" ]; then
  if [ -n "${ENV_SOURCE}" ]; then
    PLACEHOLDER_BAK="${TARGET_ENV}.placeholder-bak-$(date +%Y%m%d-%H%M%S)"
    cp -p "${TARGET_ENV}" "${PLACEHOLDER_BAK}"
    chmod 0600 "${PLACEHOLDER_BAK}"
    TMP_ENV="${TARGET_ENV}.tmp.$$"
    cp "${ENV_SOURCE}" "${TMP_ENV}"
    chmod 0600 "${TMP_ENV}"
    mv -f "${TMP_ENV}" "${TARGET_ENV}"
    log_info "Backed up placeholder env -> ${PLACEHOLDER_BAK} and initialized ${TARGET_ENV} from --env-source"
  else
    fail "${TARGET_ENV} still contains example placeholder values (REPLACE_*). Re-run with '--env-source /tmp/media-worker.env' to initialize it safely."
  fi
elif [ -n "${ENV_SOURCE}" ]; then
  TMP_ENV="${TARGET_ENV}.tmp.$$"
  cp "${ENV_SOURCE}" "${TMP_ENV}"
  chmod 0600 "${TMP_ENV}"
  mv -f "${TMP_ENV}" "${TARGET_ENV}"
  log_info "Installed initial ${TARGET_ENV} from --env-source"
else
  log_warn "${TARGET_ENV} does not exist yet. Copy your real env file or pass --env-source before --activate."
fi

# 6. Apply least-privilege ownership & permissions:
#    - Binaries/launcher owned by root:<group> (service account cannot self-modify!)
#    - Data directories owned by <user>:<group> (0750)
#    - media-worker.env readable ONLY by root and <group> (0640 root:<group>) or 0600 if non-root
if [ "${IS_ROOT}" = "true" ]; then
  chown root:"${SERVICE_GROUP}" "${WORKER_HOME}" "${WORKER_HOME}/app" "${TARGET_JAR}" "${TARGET_LAUNCHER}" "${TARGET_ENV_EXAMPLE}"
  chown root:root "${TARGET_IMPORT_CA}" "${TARGET_UPDATER}"
  chmod 0755 "${WORKER_HOME}" "${WORKER_HOME}/app" "${TARGET_LAUNCHER}" "${TARGET_IMPORT_CA}" "${TARGET_UPDATER}"
  chmod 0644 "${TARGET_JAR}" "${TARGET_ENV_EXAMPLE}"
  if [ -f "${TARGET_JAR}.prev" ]; then
    chown root:"${SERVICE_GROUP}" "${TARGET_JAR}.prev"
    chmod 0644 "${TARGET_JAR}.prev"
  fi
  chown -R "${SERVICE_USER}:${SERVICE_GROUP}" \
    "${WORKER_HOME}/incoming" \
    "${WORKER_HOME}/sources" \
    "${WORKER_HOME}/scratch" \
    "${WORKER_HOME}/source-tmp" \
    "${WORKER_HOME}/logs"
  chmod 0750 \
    "${WORKER_HOME}/incoming" \
    "${WORKER_HOME}/sources" \
    "${WORKER_HOME}/scratch" \
    "${WORKER_HOME}/source-tmp" \
    "${WORKER_HOME}/logs"
  if [ -f "${TARGET_ENV}" ]; then
    chown root:"${SERVICE_GROUP}" "${TARGET_ENV}"
    chmod 0640 "${TARGET_ENV}"
  fi
else
  if [ -f "${TARGET_ENV}" ]; then
    chmod 0600 "${TARGET_ENV}"
  fi
fi

# 7. Install systemd unit (owned by root:root 0644)
if [ "${SKIP_SYSTEMD}" = "false" ]; then
  mkdir -p "${SYSTEMD_DIR}"
  TMP_SVC="${TARGET_SERVICE}.tmp.$$"
  cp "${SRC_SERVICE}" "${TMP_SVC}"
  chmod 0644 "${TMP_SVC}"
  mv -f "${TMP_SVC}" "${TARGET_SERVICE}"
  if [ "${IS_ROOT}" = "true" ]; then
    chown root:root "${TARGET_SERVICE}"
  fi
  log_info "Installed systemd unit -> ${TARGET_SERVICE}"
fi

# 8. Validate configured env via launcher --preflight-only
if [ -f "${TARGET_ENV}" ]; then
  log_info "Running launcher preflight verification..."
  if [ "${IS_ROOT}" = "true" ] && command -v runuser >/dev/null 2>&1; then
    runuser -u "${SERVICE_USER}" -- env \
      KIEMLAI_WORKER_HOME="${WORKER_HOME}" \
      KIEMLAI_WORKER_ENV="${TARGET_ENV}" \
      KIEMLAI_WORKER_JAR="${TARGET_JAR}" \
      "${TARGET_LAUNCHER}" --preflight-only
  else
    KIEMLAI_WORKER_HOME="${WORKER_HOME}" \
      KIEMLAI_WORKER_ENV="${TARGET_ENV}" \
      KIEMLAI_WORKER_JAR="${TARGET_JAR}" \
      "${TARGET_LAUNCHER}" --preflight-only
  fi
else
  if [ "${MODE}" = "activate" ]; then
    fail "Cannot --activate without ${TARGET_ENV}."
  fi
fi

# 9. Explicit activation & local health verification
if [ "${MODE}" = "activate" ] && [ "${SKIP_SYSTEMD}" = "false" ]; then
  systemctl daemon-reload
  systemctl enable kiemlai-media-worker.service
  systemctl restart kiemlai-media-worker.service

  HEALTH_URL="http://127.0.0.1:8091/api/worker/healthz"
  log_info "Waiting up to ${HEALTH_TIMEOUT_SEC}s for ${HEALTH_URL}..."
  READY=false
  for ((i=1; i<=HEALTH_TIMEOUT_SEC; i++)); do
    if curl -fsS --max-time 2 "${HEALTH_URL}" >/tmp/kiemlai-worker-health.$$ 2>/dev/null; then
      READY=true
      break
    fi
    sleep 1
  done
  if [ "${READY}" = "true" ]; then
    log_info "Local health check PASSED: $(cat /tmp/kiemlai-worker-health.$$)"
    rm -f /tmp/kiemlai-worker-health.$$
  else
    rm -f /tmp/kiemlai-worker-health.$$
    log_warn "Health endpoint did not respond within ${HEALTH_TIMEOUT_SEC}s. Recent journal:"
    journalctl -u kiemlai-media-worker.service -n 40 --no-pager >&2 || true
    fail "Service failed local health verification."
  fi
elif [ "${SKIP_SYSTEMD}" = "false" ]; then
  log_info "Install complete (not started). To enable automatic boot & start now:"
  log_info "  sudo systemctl daemon-reload && sudo systemctl enable --now kiemlai-media-worker.service"
  log_info "  curl -sS http://127.0.0.1:8091/api/worker/healthz"
fi

log_info "DONE."
