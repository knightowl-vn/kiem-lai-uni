#!/usr/bin/env bash
# ==============================================================================
# KiemLai Universe — Dedicated Media Worker Foreground Launcher (Linux / Kali)
# Platform: Java 25 LTS + Spring Boot 4.2.1 (DEPLOYMENT-FINAL01)
#
# Usage:
#   /opt/kiemlai-worker/start-media-worker.sh [--preflight-only]
#
# Optional overrides:
#   KIEMLAI_WORKER_HOME=/opt/kiemlai-worker
#   KIEMLAI_WORKER_ENV=/opt/kiemlai-worker/media-worker.env
#   KIEMLAI_WORKER_JAR=/opt/kiemlai-worker/app/kiemlai-media-worker.jar
#   KIEMLAI_WORKER_JVM_XMS=256m
#   KIEMLAI_WORKER_JVM_XMX=1024m
#   KIEMLAI_WORKER_MIN_FREE_GB=10
# ==============================================================================
set -euo pipefail

PREFLIGHT_ONLY=false
for arg in "$@"; do
  case "${arg}" in
    --preflight-only) PREFLIGHT_ONLY=true ;;
    -h|--help)
      echo "Usage: $0 [--preflight-only]"
      exit 0
      ;;
    *)
      echo "[ERROR] Unknown argument: ${arg}" >&2
      exit 1
      ;;
  esac
done

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
WORKER_HOME="${KIEMLAI_WORKER_HOME:-${SCRIPT_DIR}}"
ENV_FILE="${KIEMLAI_WORKER_ENV:-${WORKER_HOME}/media-worker.env}"
JAR_FILE="${KIEMLAI_WORKER_JAR:-${WORKER_HOME}/app/kiemlai-media-worker.jar}"
JVM_XMS="${KIEMLAI_WORKER_JVM_XMS:-256m}"
JVM_XMX="${KIEMLAI_WORKER_JVM_XMX:-1024m}"
MIN_FREE_GB="${KIEMLAI_WORKER_MIN_FREE_GB:-10}"

log_info() { printf '[WORKER] %s\n' "$*"; }
log_warn() { printf '[WARN] %s\n' "$*" >&2; }
fail()     { printf '[ERROR] %s\n' "$*" >&2; exit 1; }

# 1. Clear inherited JAVA_TOOL_OPTIONS and retired legacy flags
unset JAVA_TOOL_OPTIONS \
      MEDIA_HLS_LOCAL_FIRST_ALLOWED_ROOT \
      MEDIA_HLS_PACKAGING_STREAMING_SPOOL_ENABLED \
      MEDIA_HLS_HYBRID_PUBLIC_SOURCE_DELIVERY_ENABLED \
      MEDIA_HLS_HYBRID_REQUEST_ENABLED \
      MEDIA_HLS_INCREMENTAL_RENDITIONS_ENABLED \
      MEDIA_STORAGE_ROUTING_MOVIE_R2_ENABLED \
      MEDIA_HLS_STORAGE_R2_ENABLED \
      MEDIA_HLS_LEGACY_ENABLED

# 2. Load ACL-restricted media-worker.env securely without executing shell code or echoing secrets
[ -f "${ENV_FILE}" ] || fail "Missing environment file: ${ENV_FILE}"
[ -r "${ENV_FILE}" ] || fail "Environment file is not readable: ${ENV_FILE}"

# Warn if env file is group/world-readable
ENV_PERM="$(stat -c '%a' "${ENV_FILE}" 2>/dev/null || true)"
if [ -n "${ENV_PERM}" ] && [ $((8#${ENV_PERM} & 8#077)) -ne 0 ]; then
  log_warn "${ENV_FILE} has permissions ${ENV_PERM}; recommended: chmod 600 ${ENV_FILE}"
fi

LOADED_COUNT=0
while IFS= read -r raw_line || [ -n "${raw_line}" ]; do
  line="${raw_line%$'\r'}"
  line="${line#"${line%%[![:space:]]*}"}"
  line="${line%"${line##*[![:space:]]}"}"
  [ -z "${line}" ] && continue
  [[ "${line}" == \#* ]] && continue
  if [[ "${line}" == export[[:space:]]* ]]; then
    line="${line#export}"
    line="${line#"${line%%[![:space:]]*}"}"
  fi
  [[ "${line}" != *=* ]] && continue
  key="${line%%=*}"
  val="${line#*=}"
  key="${key%"${key##*[![:space:]]}"}"
  val="${val#"${val%%[![:space:]]*}"}"
  if [[ ! "${key}" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
    continue
  fi
  if [ "${key}" = "JAVA_TOOL_OPTIONS" ]; then
    continue
  fi
  if [[ "${#val}" -ge 2 ]]; then
    if [[ ( "${val:0:1}" == '"' && "${val: -1}" == '"' ) || ( "${val:0:1}" == "'" && "${val: -1}" == "'" ) ]]; then
      val="${val:1:${#val}-2}"
    fi
  fi
  export "${key}=${val}"
  LOADED_COUNT=$((LOADED_COUNT + 1))
done < "${ENV_FILE}"

# 3. Fail closed on deprecated/mismatched env variable names that Spring Boot would silently ignore
check_deprecated_key() {
  local wrong="$1" correct="$2"
  if [ -n "${!wrong:-}" ]; then
    fail "Deprecated/unbound key '${wrong}' found in ${ENV_FILE}; use '${correct}' instead."
  fi
}
check_deprecated_key MEDIA_WORKER_INCOMING_ROOT_DIR              MEDIA_WORKER_UPLOAD_INCOMING_ROOT_DIR
check_deprecated_key MEDIA_WORKER_UPLOAD_MAX_SOURCE_BYTES        MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES
check_deprecated_key MEDIA_WORKER_UPLOAD_MAX_TOTAL_INCOMING_BYTES MEDIA_WORKER_UPLOAD_MAX_INCOMING_TOTAL_BYTES
check_deprecated_key MEDIA_WORKER_UPLOAD_MIN_FREE_RESERVE_BYTES  MEDIA_WORKER_MIN_FREE_SOURCE_BYTES/MEDIA_WORKER_MIN_FREE_SCRATCH_BYTES
check_deprecated_key MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_GLOBAL   MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS
check_deprecated_key MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_PER_ADMIN MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS_PER_ADMIN

# 4. Enforce non-negotiable dedicated MEDIA_WORKER invariants & sensible host defaults
export KIEMLAI_RUNTIME_ROLE="MEDIA_WORKER"
export SPRING_FLYWAY_ENABLED="false"
export SPRING_DEVTOOLS_RESTART_ENABLED="false"
export SPRING_DEVTOOLS_LIVERELOAD_ENABLED="false"
if [ -z "${SPRING_PROFILES_ACTIVE:-}" ]; then
  export SPRING_PROFILES_ACTIVE="media-worker"
elif [[ ",${SPRING_PROFILES_ACTIVE}," != *",media-worker,"* ]]; then
  export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE},media-worker"
fi

# Apply minimal-env production defaults only when omitted in media-worker.env
export MEDIA_WORKER_ID="${MEDIA_WORKER_ID:-worker-kali-01}"
export MEDIA_WORKER_DISPLAY_NAME="${MEDIA_WORKER_DISPLAY_NAME:-May xu ly chuyen dung Kali 01}"
export MEDIA_WORKER_SOFTWARE_VERSION="${MEDIA_WORKER_SOFTWARE_VERSION:-java25-boot421-closeout}"
export MEDIA_WORKER_STORAGE_ROOT_ID="${MEDIA_WORKER_STORAGE_ROOT_ID:-worker-kali-01-sources}"
export MEDIA_WORKER_UPLOAD_ENABLED="${MEDIA_WORKER_UPLOAD_ENABLED:-true}"
export MEDIA_WORKER_INTAKE_ENABLED="${MEDIA_WORKER_INTAKE_ENABLED:-true}"
export MEDIA_WORKER_INTAKE_MAX_CONCURRENT_VALIDATIONS="${MEDIA_WORKER_INTAKE_MAX_CONCURRENT_VALIDATIONS:-1}"
export MEDIA_WORKER_UPLOAD_CHUNK_SIZE_BYTES="${MEDIA_WORKER_UPLOAD_CHUNK_SIZE_BYTES:-16777216}"
export MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES="${MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES:-21474836480}"
export MEDIA_WORKER_UPLOAD_MAX_INCOMING_TOTAL_BYTES="${MEDIA_WORKER_UPLOAD_MAX_INCOMING_TOTAL_BYTES:-64424509440}"
export MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS="${MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS:-4}"
export MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS_PER_ADMIN="${MEDIA_WORKER_UPLOAD_MAX_CONCURRENT_TRANSFERS_PER_ADMIN:-2}"
export MEDIA_WORKER_UPLOAD_TOKEN_TTL="${MEDIA_WORKER_UPLOAD_TOKEN_TTL:-60m}"
export MEDIA_WORKER_UPLOAD_PARTIAL_RETENTION="${MEDIA_WORKER_UPLOAD_PARTIAL_RETENTION:-24h}"
export MEDIA_WORKER_MIN_FREE_SOURCE_BYTES="${MEDIA_WORKER_MIN_FREE_SOURCE_BYTES:-10737418240}"
export MEDIA_WORKER_MIN_FREE_SCRATCH_BYTES="${MEDIA_WORKER_MIN_FREE_SCRATCH_BYTES:-10737418240}"
export MEDIA_HLS_LOCAL_FIRST_ENABLED="${MEDIA_HLS_LOCAL_FIRST_ENABLED:-true}"
export MEDIA_HLS_HYBRID_STORAGE_ENABLED="${MEDIA_HLS_HYBRID_STORAGE_ENABLED:-true}"
export MEDIA_HLS_HYBRID_PLAYBACK_ENABLED="${MEDIA_HLS_HYBRID_PLAYBACK_ENABLED:-false}"
export MEDIA_HLS_WORKER_ENABLED="${MEDIA_HLS_WORKER_ENABLED:-true}"
export MEDIA_HLS_WORKER_SCHEDULE_ENABLED="${MEDIA_HLS_WORKER_SCHEDULE_ENABLED:-true}"
export MEDIA_HLS_WORKER_SOURCE_LOCALITY_MODE="${MEDIA_HLS_WORKER_SOURCE_LOCALITY_MODE:-LOCAL_FIRST_ONLY}"
export MEDIA_HLS_WORKER_MAX_CONCURRENT_JOBS="${MEDIA_HLS_WORKER_MAX_CONCURRENT_JOBS:-1}"
export MEDIA_HLS_WORKER_MAX_ATTEMPT_DURATION="${MEDIA_HLS_WORKER_MAX_ATTEMPT_DURATION:-120m}"
export MEDIA_HLS_WORKER_EFFICIENT_MAX_ATTEMPT_DURATION="${MEDIA_HLS_WORKER_EFFICIENT_MAX_ATTEMPT_DURATION:-480m}"
export MEDIA_HLS_PACKAGING_ENABLED="${MEDIA_HLS_PACKAGING_ENABLED:-true}"
export MEDIA_HLS_PACKAGING_MAX_CONCURRENT_ENCODES="${MEDIA_HLS_PACKAGING_MAX_CONCURRENT_ENCODES:-1}"
export MEDIA_HLS_PACKAGING_FFMPEG_THREADS="${MEDIA_HLS_PACKAGING_FFMPEG_THREADS:-4}"
export MEDIA_HLS_PACKAGING_ENCODE_TIMEOUT="${MEDIA_HLS_PACKAGING_ENCODE_TIMEOUT:-60m}"
export MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_1_TIER="${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_1_TIER:-300m}"
export MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_2_TIER="${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_2_TIER:-360m}"
export MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_3_TIER="${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_3_TIER:-420m}"
export MEDIA_HLS_PACKAGING_MIN_FREE_SCRATCH_BYTES="${MEDIA_HLS_PACKAGING_MIN_FREE_SCRATCH_BYTES:-10737418240}"
export LOGGING_MAX_FILE_SIZE="${LOGGING_MAX_FILE_SIZE:-20MB}"
export LOGGING_MAX_HISTORY="${LOGGING_MAX_HISTORY:-7}"
export LOGGING_TOTAL_SIZE_CAP="${LOGGING_TOTAL_SIZE_CAP:-150MB}"

BIND_ADDR="${WORKER_SERVER_ADDRESS:-${SERVER_ADDRESS:-127.0.0.1}}"
BIND_PORT="${WORKER_SERVER_PORT:-${PORT:-8091}}"
export WORKER_SERVER_ADDRESS="${BIND_ADDR}"
export WORKER_SERVER_PORT="${BIND_PORT}"
export SERVER_ADDRESS="${BIND_ADDR}"
export PORT="${BIND_PORT}"

# 5. Verify Java 25 LTS, FFmpeg (libx264 + aac), and FFprobe
JAVA_BIN="${JAVA_BIN:-}"
if [ -z "${JAVA_BIN}" ]; then
  if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    JAVA_BIN="${JAVA_HOME}/bin/java"
  else
    JAVA_BIN="$(command -v java || true)"
  fi
fi
[ -n "${JAVA_BIN}" ] && [ -x "${JAVA_BIN}" ] || fail "Java 25+ executable not found in JAVA_HOME or PATH."

JAVA_VER_LINE="$("${JAVA_BIN}" -version 2>&1 | head -n 1)"
JAVA_MAJOR="$(printf '%s\n' "${JAVA_VER_LINE}" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
if [ -z "${JAVA_MAJOR}" ] || [ "${JAVA_MAJOR}" -lt 25 ]; then
  fail "Java 25 LTS or newer is required; found: ${JAVA_VER_LINE} (${JAVA_BIN})"
fi

FFMPEG_BIN="${MEDIA_HLS_PACKAGING_FFMPEG_PATH:-$(command -v ffmpeg || true)}"
FFPROBE_BIN="${MEDIA_HLS_PACKAGING_FFPROBE_PATH:-$(command -v ffprobe || true)}"
[ -n "${FFMPEG_BIN}" ] && [ -x "${FFMPEG_BIN}" ] || fail "ffmpeg executable not found."
[ -n "${FFPROBE_BIN}" ] && [ -x "${FFPROBE_BIN}" ] || fail "ffprobe executable not found."

ENCODERS_OUT="$("${FFMPEG_BIN}" -hide_banner -encoders 2>/dev/null || true)"
grep -Eq '(^|[[:space:]])libx264([[:space:]]|$)' <<< "${ENCODERS_OUT}" || fail "Required FFmpeg encoder libx264 is missing."
grep -Eq '(^|[[:space:]])aac([[:space:]]|$)' <<< "${ENCODERS_OUT}" || fail "Required FFmpeg encoder aac is missing."

# 6. Validate required non-secret & secret presence and reject uninitialized placeholders (never print values!)
reject_placeholder() {
  local label="$1" val="$2"
  if printf '%s' "${val}" | grep -Eq 'REPLACE_WITH|REPLACE_AIVEN_HOST|REPLACE_PORT|REPLACE_ACCOUNT_ID|REPLACE_PUBLIC_HLS_BUCKET|REPLACE_PRIVATE_AUDIO_BUCKET|<REPLACE_|CHANGE_ME'; then
    fail "Configuration key '${label}' in ${ENV_FILE} still contains an example placeholder value. Initialize ${ENV_FILE} with real values before starting."
  fi
}

for req_var in DB_URL DB_USERNAME DB_PASSWORD; do
  [ -n "${!req_var:-}" ] || fail "Missing required configuration key in ${ENV_FILE}: ${req_var}"
  reject_placeholder "${req_var}" "${!req_var}"
done

check_pair() {
  local label="$1" primary="$2" fallback="$3"
  local val="${!primary:-${!fallback:-}}"
  if [ -z "${val}" ]; then
    fail "Missing required R2 configuration key in ${ENV_FILE}: ${label}"
  fi
  reject_placeholder "${label}" "${val}"
}
check_pair "R2_HLS_ENDPOINT"           MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT          R2_HLS_ENDPOINT
check_pair "R2_HLS_PUBLIC_BUCKET"      MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET            R2_HLS_PUBLIC_BUCKET
check_pair "R2_HLS_PUBLIC_ACCESS_KEY"  MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID     R2_HLS_PUBLIC_ACCESS_KEY
check_pair "R2_HLS_PUBLIC_SECRET_KEY"  MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY R2_HLS_PUBLIC_SECRET_KEY
check_pair "R2_HLS_PRIVATE_BUCKET"     MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET           R2_HLS_PRIVATE_BUCKET
check_pair "R2_HLS_PRIVATE_ACCESS_KEY" MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID    R2_HLS_PRIVATE_ACCESS_KEY
check_pair "R2_HLS_PRIVATE_SECRET_KEY" MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY R2_HLS_PRIVATE_SECRET_KEY
check_pair "R2_HLS_CDN_URL"            MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL          R2_HLS_CDN_URL

if [ "${MEDIA_WORKER_UPLOAD_ENABLED:-false}" = "true" ]; then
  UPLOAD_SECRET="${MEDIA_WORKER_UPLOAD_SIGNING_SECRET:-}"
  reject_placeholder "MEDIA_WORKER_UPLOAD_SIGNING_SECRET" "${UPLOAD_SECRET}"
  if [ "${#UPLOAD_SECRET}" -lt 32 ]; then
    fail "MEDIA_WORKER_UPLOAD_SIGNING_SECRET must be at least 32 characters when MEDIA_WORKER_UPLOAD_ENABLED=true."
  fi
  UPLOAD_BASE="${MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL:-}"
  reject_placeholder "MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL" "${UPLOAD_BASE}"
  UPLOAD_BASE_TRIM="${UPLOAD_BASE%/}"
  if [[ "${UPLOAD_BASE_TRIM}" == */api/worker/uploads ]]; then
    fail "MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL must be the origin only (e.g. https://media.kiemlaiuni.com); do NOT include '/api/worker/uploads' because Java appends it automatically."
  fi
fi

# 7. Validate separate storage directories (incoming, sources, scratch, source-tmp)
SOURCES_DIR="${MEDIA_HLS_LOCAL_FIRST_ALLOWED_ROOT_DIR:-${WORKER_HOME}/sources}"
INCOMING_DIR="${MEDIA_WORKER_UPLOAD_INCOMING_ROOT_DIR:-${WORKER_HOME}/incoming}"
SCRATCH_DIR="${MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR:-${WORKER_HOME}/scratch}"
SOURCE_TMP_DIR="${MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR:-${WORKER_HOME}/source-tmp}"
LOG_FILE="${LOGGING_FILE_NAME:-${WORKER_HOME}/logs/kiemlai-media-worker.log}"
LOG_DIR="$(dirname -- "${LOG_FILE}")"

export MEDIA_HLS_LOCAL_FIRST_ALLOWED_ROOT_DIR="${SOURCES_DIR}"
export MEDIA_WORKER_UPLOAD_INCOMING_ROOT_DIR="${INCOMING_DIR}"
export MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR="${SCRATCH_DIR}"
export MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR="${SOURCE_TMP_DIR}"
export LOGGING_FILE_NAME="${LOG_FILE}"

norm_path() { realpath -m -- "$1"; }
S_NORM="$(norm_path "${SOURCES_DIR}")"
I_NORM="$(norm_path "${INCOMING_DIR}")"
C_NORM="$(norm_path "${SCRATCH_DIR}")"
T_NORM="$(norm_path "${SOURCE_TMP_DIR}")"

paths_overlap() {
  local a="$1" b="$2"
  [ "${a}" = "${b}" ] && return 0
  [[ "${b}" == "${a}/"* ]] && return 0
  [[ "${a}" == "${b}/"* ]] && return 0
  return 1
}

paths_overlap "${S_NORM}" "${I_NORM}" && fail "sources (${S_NORM}) and incoming (${I_NORM}) must be separate directories."
paths_overlap "${S_NORM}" "${C_NORM}" && fail "sources (${S_NORM}) and scratch (${C_NORM}) must be separate directories."
paths_overlap "${S_NORM}" "${T_NORM}" && fail "sources (${S_NORM}) and source-tmp (${T_NORM}) must be separate directories."
paths_overlap "${I_NORM}" "${C_NORM}" && fail "incoming (${I_NORM}) and scratch (${C_NORM}) must be separate directories."
paths_overlap "${I_NORM}" "${T_NORM}" && fail "incoming (${I_NORM}) and source-tmp (${T_NORM}) must be separate directories."
paths_overlap "${C_NORM}" "${T_NORM}" && fail "scratch (${C_NORM}) and source-tmp (${T_NORM}) must be separate directories."

# Warn if existing incoming and sources live on different mount devices (would prevent atomic rename)
if [ -d "${S_NORM}" ] && [ -d "${I_NORM}" ]; then
  DEV_S="$(stat -c '%d' "${S_NORM}" 2>/dev/null || true)"
  DEV_I="$(stat -c '%d' "${I_NORM}" 2>/dev/null || true)"
  if [ -n "${DEV_S}" ] && [ -n "${DEV_I}" ] && [ "${DEV_S}" != "${DEV_I}" ]; then
    log_warn "sources (${S_NORM}) and incoming (${I_NORM}) are on different filesystems; place them on the same volume for atomic promotion."
  fi
fi

# Check free disk space on scratch filesystem (or nearest existing parent)
CHECK_DIR="${C_NORM}"
while [ ! -d "${CHECK_DIR}" ] && [ "${CHECK_DIR}" != "/" ]; do
  CHECK_DIR="$(dirname -- "${CHECK_DIR}")"
done
AVAIL_KB="$(df -Pk "${CHECK_DIR}" | awk 'NR==2 {print $4}')"
AVAIL_GB=$(( AVAIL_KB / 1024 / 1024 ))
if [ "${AVAIL_GB}" -lt "${MIN_FREE_GB}" ]; then
  fail "Insufficient free space on ${CHECK_DIR}: ${AVAIL_GB} GiB free, minimum required ${MIN_FREE_GB} GiB."
fi

[ -f "${JAR_FILE}" ] || fail "Runnable JAR not found at: ${JAR_FILE}"

SANITIZED_DB="$(printf '%s' "${DB_URL}" | sed -E 's#^jdbc:mysql://##; s#\?.*$##; s#^.*@##')"

log_info "=== KiemLai Dedicated Media Worker (Linux / Java 25) ==="
log_info "  Role           : ${KIEMLAI_RUNTIME_ROLE} (profiles=${SPRING_PROFILES_ACTIVE}, flyway=false)"
log_info "  Worker Identity: id=${MEDIA_WORKER_ID:-<auto>} | storageRootId=${MEDIA_WORKER_STORAGE_ROOT_ID:-primary-library}"
log_info "  Java           : ${JAVA_VER_LINE} (${JAVA_BIN})"
log_info "  JVM Flags      : -Xms${JVM_XMS} -Xmx${JVM_XMX} -XX:+UseCompactObjectHeaders -XX:+ExitOnOutOfMemoryError"
log_info "  FFmpeg         : ${FFMPEG_BIN} (threads=${MEDIA_HLS_PACKAGING_FFMPEG_THREADS:-4}, maxJobs=${MEDIA_HLS_WORKER_MAX_CONCURRENT_JOBS:-1}, maxEncodes=${MEDIA_HLS_PACKAGING_MAX_CONCURRENT_ENCODES:-1})"
log_info "  Efficient T/O  : attempt=${MEDIA_HLS_WORKER_EFFICIENT_MAX_ATTEMPT_DURATION:-480m} | encode=${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_1_TIER:-300m}/${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_2_TIER:-360m}/${MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_3_TIER:-420m}"
log_info "  Upload Base    : ${MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL:-<none>} -> /api/worker/uploads (chunk=${MEDIA_WORKER_UPLOAD_CHUNK_SIZE_BYTES:-16777216}B, maxFile=${MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES:-10737418240}B)"
log_info "  Bind           : http://${BIND_ADDR}:${BIND_PORT} (loopback for cloudflared tunnel)"
log_info "  DB Target      : ${SANITIZED_DB}"
log_info "  Env Loaded     : ${LOADED_COUNT} keys from ${ENV_FILE} (secrets redacted)"
log_info "  Sources Dir    : ${S_NORM}"
log_info "  Incoming Dir   : ${I_NORM}"
log_info "  Scratch Dir    : ${C_NORM} (${AVAIL_GB} GiB free)"
log_info "  SourceTmpDir   : ${T_NORM}"
log_info "  Log File       : ${LOG_FILE}"
log_info "  JAR            : ${JAR_FILE}"

if [ "${PREFLIGHT_ONLY}" = "true" ]; then
  log_info "PREFLIGHT OK. Exiting without starting JVM."
  exit 0
fi

mkdir -p "${S_NORM}" "${I_NORM}" "${C_NORM}" "${T_NORM}" "${LOG_DIR}"

# Use exec so systemd SIGTERM reaches the JVM directly for graceful shutdown
exec "${JAVA_BIN}" \
  "-Xms${JVM_XMS}" \
  "-Xmx${JVM_XMX}" \
  -XX:+UseCompactObjectHeaders \
  -XX:+ExitOnOutOfMemoryError \
  -Dfile.encoding=UTF-8 \
  -Djava.awt.headless=true \
  -Dspring.devtools.restart.enabled=false \
  -Dspring.devtools.livereload.enabled=false \
  -Dkiemlai.process.role=media-worker \
  -Dkiemlai.runtime.role=MEDIA_WORKER \
  -Dspring.flyway.enabled=false \
  "-Dserver.address=${BIND_ADDR}" \
  "-Dserver.port=${BIND_PORT}" \
  -jar "${JAR_FILE}"
