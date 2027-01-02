#!/usr/bin/env bash
# ==============================================================================
# KiemLai Media Worker — Aiven Custom CA Truststore Importer (Kali Linux)
# Creates an isolated JVM truststore (/opt/kiemlai-worker/truststore/cacerts-aiven.jks)
# containing default Java 25 cacerts + Aiven project CA so sslMode=VERIFY_IDENTITY
# passes fail-closed under SPRING_PROFILES_ACTIVE=prod,media-worker.
# ==============================================================================
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "Usage: sudo $0 <path-to-aiven-ca.pem> [--home /opt/kiemlai-worker]" >&2
  exit 1
fi

CA_PEM="$1"
shift
WORKER_HOME="/opt/kiemlai-worker"
while [ $# -gt 0 ]; do
  case "$1" in
    --home) WORKER_HOME="$2"; shift 2 ;;
    *) echo "Unknown arg: $1" >&2; exit 1 ;;
  esac
done

[ -f "${CA_PEM}" ] || { echo "[ERROR] CA PEM not found: ${CA_PEM}" >&2; exit 1; }
JAVA_BIN="${JAVA_BIN:-$(command -v java || true)}"
[ -n "${JAVA_BIN}" ] || { echo "[ERROR] java not found." >&2; exit 1; }
JAVA_HOME_DIR="$(dirname "$(dirname "$(readlink -f "${JAVA_BIN}")")")"
BASE_CACERTS="${JAVA_HOME_DIR}/lib/security/cacerts"
[ -f "${BASE_CACERTS}" ] || { echo "[ERROR] Base cacerts not found: ${BASE_CACERTS}" >&2; exit 1; }

TS_DIR="${WORKER_HOME}/truststore"
TS_FILE="${TS_DIR}/cacerts-aiven.jks"
mkdir -p "${TS_DIR}"
TMP_TS="$(mktemp)"
trap 'rm -f "${TMP_TS}"' EXIT

cp "${BASE_CACERTS}" "${TMP_TS}"
keytool -importcert -noprompt \
  -alias "aiven-project-ca" \
  -file "${CA_PEM}" \
  -keystore "${TMP_TS}" \
  -storepass changeit

install -o root -g kiemlai-worker -m 0640 "${TMP_TS}" "${TS_FILE}"
echo "[OK] Installed Aiven truststore at ${TS_FILE}"
echo "[INFO] Add to systemd drop-in or launcher JAVA_OPTS:"
echo "       -Djavax.net.ssl.trustStore=${TS_FILE} -Djavax.net.ssl.trustStorePassword=changeit"
