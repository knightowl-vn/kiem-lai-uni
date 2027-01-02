#!/usr/bin/env bash
# ==============================================================================
# KiemLai Hosted Web (WEB_ONLY) Container Entrypoint
# Optionally imports Aiven custom CA PEM into an isolated runtime JVM truststore
# so JDBC sslMode=VERIFY_IDENTITY succeeds without running as root.
# ==============================================================================
set -euo pipefail

TRUSTSTORE_ARGS=()
AIVEN_CA_FILE="${AIVEN_CA_CERT_PATH:-/etc/kiemlai/aiven-ca.pem}"
TMP_CA_FILE=""

if [ -n "${AIVEN_CA_PEM_BASE64:-}" ]; then
  TMP_CA_FILE="/tmp/aiven-ca-runtime.pem"
  printf '%s' "${AIVEN_CA_PEM_BASE64}" | base64 -d > "${TMP_CA_FILE}"
  chmod 0600 "${TMP_CA_FILE}"
  AIVEN_CA_FILE="${TMP_CA_FILE}"
fi

if [ -f "${AIVEN_CA_FILE}" ]; then
  CUSTOM_TRUSTSTORE="/app/truststore/cacerts-aiven.jks"
  BASE_CACERTS="${JAVA_HOME}/lib/security/cacerts"
  cp "${BASE_CACERTS}" "${CUSTOM_TRUSTSTORE}"
  chmod 0600 "${CUSTOM_TRUSTSTORE}"
  keytool -importcert -noprompt \
    -alias "aiven-project-ca" \
    -file "${AIVEN_CA_FILE}" \
    -keystore "${CUSTOM_TRUSTSTORE}" \
    -storepass changeit >/dev/null
  TRUSTSTORE_ARGS=(
    "-Djavax.net.ssl.trustStore=${CUSTOM_TRUSTSTORE}"
    "-Djavax.net.ssl.trustStorePassword=changeit"
  )
  [ -n "${TMP_CA_FILE}" ] && rm -f "${TMP_CA_FILE}"
fi

# shellcheck disable=SC2086
exec java ${JAVA_OPTS:-"-Xms256m -Xmx768m -XX:+UseCompactObjectHeaders -XX:+ExitOnOutOfMemoryError"} \
  "${TRUSTSTORE_ARGS[@]}" \
  -jar /app/kiemlai-web.jar "$@"
