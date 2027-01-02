#!/usr/bin/env bash
# ==============================================================================
# KiemLai Media Worker — Owner-Triggered Pull-Only Release Updater (DEF-04 / Section 4F)
#
# Security & Reliability Design:
#   - Outbound HTTPS (443) ONLY to GitHub API/Releases — zero inbound ports, zero
#     public management endpoints, zero SSH exposure on media.kiemlaiuni.com.
#   - Explicit release tag selection required (--version <tag>); never auto-pulls latest.
#   - Supports private GitHub repositories via a fine-grained READ-ONLY Contents PAT
#     stored in /etc/kiemlai-worker-update.env (mode 0600, owned by root:root).
#   - Enforces SHA256SUMS.txt integrity verification before touching /opt/kiemlai-worker.
#   - Refuses to restart/update while FFmpeg is encoding or tus transfers are active
#     (checked via local /api/worker/healthz + pgrep ffmpeg).
#   - Atomic swap via existing install-media-worker.sh --activate with automatic rollback
#     to kiemlai-media-worker.jar.prev if post-restart /api/worker/healthz fails.
#   - Preserves media-worker.env, sources/, incoming/, scratch/, checkpoints, and systemd.
#
# Usage:
#   sudo ./update-media-worker-from-release.sh --version worker-v1.2.0 [--repo owner/repo]
#   sudo ./update-media-worker-from-release.sh --local-dir /tmp/verified-bundle [--skip-systemd]
# ==============================================================================
set -euo pipefail

REPO="${KIEMLAI_UPDATE_REPO:-knightowl-vn/kiem-lai-uni}"
RELEASE_TAG=""
LOCAL_DIR=""
WORKER_HOME="/opt/kiemlai-worker"
HEALTH_URL="http://127.0.0.1:8091/api/worker/healthz"
TOKEN_ENV_FILE="/etc/kiemlai-worker-update.env"
SKIP_SYSTEMD=false
DRY_RUN=false
FORCE_ALLOW_ACTIVE=false

log_info() { printf '[UPDATE] %s\n' "$*"; }
log_warn() { printf '[WARN] %s\n' "$*" >&2; }
fail()     { printf '[ERROR] %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --version)        RELEASE_TAG="$2"; shift 2 ;;
    --repo)           REPO="$2"; shift 2 ;;
    --local-dir)      LOCAL_DIR="$2"; shift 2 ;;
    --home)           WORKER_HOME="$2"; shift 2 ;;
    --health-url)     HEALTH_URL="$2"; shift 2 ;;
    --token-env)      TOKEN_ENV_FILE="$2"; shift 2 ;;
    --skip-systemd)   SKIP_SYSTEMD=true; shift ;;
    --dry-run)        DRY_RUN=true; shift ;;
    --allow-active)   FORCE_ALLOW_ACTIVE=true; shift ;;
    -h|--help)        sed -n '1,26p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *)                fail "Unknown argument: $1" ;;
  esac
done

if [ -z "${RELEASE_TAG}" ] && [ -z "${LOCAL_DIR}" ]; then
  fail "Explicit --version <release-tag> (or --local-dir <dir> for offline test) is required."
fi

# 1. Safety guard: refuse update during active FFmpeg encoding or active tus transfers
check_worker_idle() {
  if [ "${FORCE_ALLOW_ACTIVE}" = true ]; then
    log_warn "--allow-active specified; bypassing active-job safety check."
    return 0
  fi
  if pgrep -u kiemlai-worker -x ffmpeg >/dev/null 2>&1; then
    fail "Active FFmpeg process detected under kiemlai-worker. Wait for encoding to finish before updating."
  fi
  local tmp_health
  tmp_health="$(mktemp)"
  if curl -fsS --max-time 3 "${HEALTH_URL}" >"${tmp_health}" 2>/dev/null; then
    local active_transfers
    active_transfers="$(sed -nE 's/.*"activeTransfers"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p' "${tmp_health}" | head -n 1)"
    rm -f "${tmp_health}"
    if [ -n "${active_transfers}" ] && [ "${active_transfers}" -gt 0 ]; then
      fail "Worker reports ${active_transfers} active tus transfer(s). Wait for uploads to finish before updating."
    fi
  else
    rm -f "${tmp_health}"
    log_info "Worker health endpoint not currently responding (worker may already be stopped)."
  fi
}

check_worker_idle

STAGE_DIR="$(mktemp -d /tmp/kiemlai-worker-update.XXXXXX)"
cleanup() { rm -rf "${STAGE_DIR}"; }
trap cleanup EXIT

if [ -n "${LOCAL_DIR}" ]; then
  [ -d "${LOCAL_DIR}" ] || fail "Local bundle directory not found: ${LOCAL_DIR}"
  cp -a "${LOCAL_DIR}/." "${STAGE_DIR}/"
else
  # Load optional private-repo read-only PAT (never printed or logged)
  if [ -f "${TOKEN_ENV_FILE}" ]; then
    # shellcheck disable=SC1090
    source "${TOKEN_ENV_FILE}"
  fi
  AUTH_HEADERS=()
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    AUTH_HEADERS=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
  fi

  API_URL="https://api.github.com/repos/${REPO}/releases/tags/${RELEASE_TAG}"
  log_info "Fetching release metadata for ${REPO}@${RELEASE_TAG}..."
  RELEASE_JSON="${STAGE_DIR}/release.json"
  curl --fail --silent --show-error --location \
    -H "Accept: application/vnd.github+json" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    "${AUTH_HEADERS[@]}" \
    "${API_URL}" -o "${RELEASE_JSON}" || fail "Unable to fetch release ${RELEASE_TAG} from ${REPO}."

  mkdir -p "${STAGE_DIR}/app"
  download_asset() {
    local asset_name="$1"
    local dest_path="$2"
    local asset_url
    asset_url="$(python3 -c '
import json, sys
data = json.load(open(sys.argv[1]))
name = sys.argv[2]
for a in data.get("assets", []):
    if a.get("name") == name:
        print(a.get("url", ""))
        break
' "${RELEASE_JSON}" "${asset_name}")"
    [ -n "${asset_url}" ] || fail "Required release asset missing: ${asset_name}"
    log_info "Downloading ${asset_name}..."
    curl --fail --silent --show-error --location \
      -H "Accept: application/octet-stream" \
      "${AUTH_HEADERS[@]}" \
      "${asset_url}" -o "${dest_path}" || fail "Download failed for ${asset_name}"
  }

  download_asset "SHA256SUMS.txt"               "${STAGE_DIR}/SHA256SUMS.txt"
  # Download every file listed in SHA256SUMS.txt (strictly rejecting path traversal)
  while IFS= read -r line; do
    [ -z "${line}" ] && continue
    rel_path="$(printf '%s\n' "${line}" | awk '{print $2}' | tr -d '\r')"
    [ -z "${rel_path}" ] && continue
    case "${rel_path}" in
      /*|*..*|*\\*) fail "Unsafe relative path in SHA256SUMS.txt: ${rel_path}" ;;
    esac
    asset_name="$(basename -- "${rel_path}")"
    mkdir -p "${STAGE_DIR}/$(dirname -- "${rel_path}")"
    download_asset "${asset_name}" "${STAGE_DIR}/${rel_path}"
  done < "${STAGE_DIR}/SHA256SUMS.txt"
  rm -f "${RELEASE_JSON}"
fi

# 2. Fail-closed cryptographic integrity verification
[ -f "${STAGE_DIR}/SHA256SUMS.txt" ] || fail "Bundle missing SHA256SUMS.txt — refusing unverified update."
[ -f "${STAGE_DIR}/app/kiemlai-media-worker.jar" ] || fail "Bundle missing app/kiemlai-media-worker.jar."
[ -f "${STAGE_DIR}/install-media-worker.sh" ] || fail "Bundle missing install-media-worker.sh."
chmod +x "${STAGE_DIR}/install-media-worker.sh" "${STAGE_DIR}/start-media-worker.sh"

log_info "Verifying SHA-256 checksums..."
(cd "${STAGE_DIR}" && sha256sum -c SHA256SUMS.txt) || fail "SHA-256 checksum verification FAILED! Aborting without modifying ${WORKER_HOME}."

if [ "${DRY_RUN}" = true ]; then
  log_info "Dry-run checksum verification PASSED. Stopping before install."
  exit 0
fi

# 3. Record previous JAR backup for automatic rollback
TARGET_JAR="${WORKER_HOME}/app/kiemlai-media-worker.jar"
PREV_JAR="${WORKER_HOME}/app/kiemlai-media-worker.jar.prev"
HAD_PREV_JAR=false
if [ -f "${TARGET_JAR}" ]; then
  HAD_PREV_JAR=true
fi

INSTALL_ARGS=(--bundle-dir "${STAGE_DIR}" --home "${WORKER_HOME}")
if [ "${SKIP_SYSTEMD}" = true ]; then
  INSTALL_ARGS+=(--install-only --skip-systemd)
else
  INSTALL_ARGS+=(--activate)
fi

log_info "Applying atomic update via install-media-worker.sh..."
if "${STAGE_DIR}/install-media-worker.sh" "${INSTALL_ARGS[@]}"; then
  log_info "Update succeeded and health check passed."
  exit 0
fi

# 4. Automatic rollback on failed startup / failed healthz
log_warn "Update activation FAILED! Initiating automatic rollback..."
if [ "${HAD_PREV_JAR}" = true ] && [ -f "${PREV_JAR}" ]; then
  if [ "$(id -u)" -eq 0 ]; then
    install -o root -g kiemlai-worker -m 0644 "${PREV_JAR}" "${TARGET_JAR}"
  else
    cp -p "${PREV_JAR}" "${TARGET_JAR}"
    chmod 0644 "${TARGET_JAR}"
  fi
  if [ "${SKIP_SYSTEMD}" != true ]; then
    systemctl restart kiemlai-media-worker.service || true
    for _ in $(seq 1 30); do
      if curl -fsS --max-time 2 "${HEALTH_URL}" >/dev/null 2>&1; then
        log_warn "Rollback complete: previous Worker JAR is UP and healthy."
        exit 1
      fi
      sleep 1
    done
  fi
  fail "Rollback restored previous JAR, but health check did not recover within 30s."
fi
fail "Update failed and no previous JAR backup was available for rollback."
