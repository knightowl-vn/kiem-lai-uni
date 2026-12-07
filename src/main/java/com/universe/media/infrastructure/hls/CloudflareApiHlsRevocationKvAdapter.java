package com.universe.media.infrastructure.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Dormant Cloudflare Workers KV REST API implementation of {@link HlsRevocationKvTargetPort}.
 *
 * <p><strong>Consistency &amp; Monotonicity Contract (CONS-02 Disclosure):</strong>
 * <ul>
 *     <li>Payload schema matches {@code cloudflare-worker/private-hls-audio-worker/worker.js}:
 *     {@code {"revokedBeforeEpoch": <long >= 1>, "seq": <long >= 1>, "updatedAt": <epochSeconds>}}.</li>
 *     <li>Performs a strictly bounded read-before-write check against KV so sequential replays
 *     never downgrade a higher already-persisted epoch/sequence floor.</li>
 *     <li><strong>Fail-closed on corrupt/untrustworthy existing KV state:</strong> HTTP 200 with
 *     blank, malformed, non-object, missing-field, non-integral, or non-positive epoch/seq
 *     payloads throws {@link CloudflareKvCorruptStateException} without issuing a PUT.</li>
 *     <li><strong>Strict Cloudflare REST v4 PUT acknowledgement:</strong> Requires HTTP 200 with
 *     JSON envelope {@code {"success": true}}. Blank, malformed, or {@code success != true}
 *     responses fail closed.</li>
 *     <li><strong>Bounded I/O and total duration:</strong> Caps HTTP response reads at
 *     {@value #MAX_RESPONSE_BODY_BYTES} bytes and enforces {@code totalOperationTimeout}
 *     (default 15s, max 25s, strictly inside the 30s DB claim lease) across GET + PUT.</li>
 *     <li><strong>ARCHITECTURAL LIMITATION / PRIVATE ACTIVATION BLOCKER:</strong> Cloudflare
 *     Workers KV uses last-write-wins (LWW) with eventual consistency across global edge POPs
 *     (typically up to ~60s) and provides NO atomic compare-and-swap (CAS) or conditional write
 *     precondition. While {@code HlsRevocationOutboxDispatcher} enforces DB head-of-line ordering,
 *     30s claim leases, and fenced DB acknowledgement, an in-flight delayed HTTP PUT from an
 *     expired claim or a stale GET read can still overwrite a newer floor in Workers KV.
 *     Consequently, {@code media.hls.hybrid.revocation-sync.enabled} MUST remain {@code false}
 *     and private HLS revocation activation remains blocked until an owner-approved atomic
 *     monotonic write coordinator is adopted.</li>
 *     <li>Auth failures ({@code 401}/{@code 403}) fail closed via {@link CloudflareKvAuthException}.</li>
 *     <li>Rate-limit / server / network / timeout failures ({@code 429}, {@code 5xx}, I/O) throw
 *     {@link CloudflareKvTransientException} for bounded dispatcher retry.</li>
 *     <li>Never includes API tokens, Authorization headers, or raw untrusted HTTP bodies in
 *     exceptions or logs.</li>
 * </ul>
 */
public class CloudflareApiHlsRevocationKvAdapter implements HlsRevocationKvTargetPort {

    public static final int MAX_RESPONSE_BODY_BYTES = 64 * 1024;

    private static final Logger log = LoggerFactory.getLogger(CloudflareApiHlsRevocationKvAdapter.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern SCOPE_KEY_PATTERN = Pattern.compile(
            "^(track|entry):[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    );

    private final CloudflareHlsRevocationKvProperties properties;
    private final HttpClient httpClient;
    private final Clock clock;

    public CloudflareApiHlsRevocationKvAdapter(CloudflareHlsRevocationKvProperties properties) {
        this(
                properties,
                HttpClient.newBuilder()
                        .connectTimeout(Objects.requireNonNull(properties, "properties cannot be null.").getConnectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                Clock.systemUTC()
        );
    }

    CloudflareApiHlsRevocationKvAdapter(
            CloudflareHlsRevocationKvProperties properties,
            HttpClient httpClient
    ) {
        this(properties, httpClient, Clock.systemUTC());
    }

    CloudflareApiHlsRevocationKvAdapter(
            CloudflareHlsRevocationKvProperties properties,
            HttpClient httpClient,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties cannot be null.");
        this.properties.validateForActiveDispatch();
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient cannot be null.");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
    }

    @Override
    public void upsertRevocationFloorIfNewer(
            String scopeKey,
            long scopeSequence,
            long revokedBeforeEpoch,
            Instant updatedAt
    ) {
        validateInputs(scopeKey, scopeSequence, revokedBeforeEpoch, updatedAt);
        URI keyUri = buildKeyValueUri(scopeKey);
        Instant operationDeadline = clock.instant().plus(properties.getTotalOperationTimeout());

        ExistingFloor existing = readExistingFloor(keyUri, scopeKey, operationDeadline);
        if (existing != null && !shouldUpgrade(existing, scopeSequence, revokedBeforeEpoch)) {
            log.debug(
                    "Skipping Cloudflare KV write for scope={} (existing epoch={}, seq={} >= incoming epoch={}, seq={})",
                    scopeKey, existing.revokedBeforeEpoch(), existing.seq(), revokedBeforeEpoch, scopeSequence
            );
            return;
        }

        long effectiveEpoch = existing != null
                ? Math.max(existing.revokedBeforeEpoch(), revokedBeforeEpoch)
                : revokedBeforeEpoch;
        long effectiveSeq = existing != null
                ? Math.max(existing.seq(), scopeSequence)
                : scopeSequence;

        String payloadJson = encodeFloorPayload(effectiveEpoch, effectiveSeq, updatedAt.getEpochSecond());
        writeFloor(keyUri, scopeKey, payloadJson, operationDeadline);
    }

    private ExistingFloor readExistingFloor(URI keyUri, String scopeKey, Instant operationDeadline) {
        Duration timeout = computeStepTimeout(operationDeadline, "GET", scopeKey);
        HttpRequest req = HttpRequest.newBuilder(keyUri)
                .timeout(timeout)
                .header("Authorization", "Bearer " + properties.getApiToken())
                .header("Accept", "application/json")
                .GET()
                .build();

        BoundedHttpResult resp = sendCheckedBounded(req, "GET", scopeKey);
        int status = resp.statusCode();
        if (status == 404) {
            return null;
        }
        if (status == 200) {
            return parseStrictExistingFloor(resp.body(), scopeKey);
        }
        throw classifyHttpFailure("GET", scopeKey, status);
    }

    private void writeFloor(URI keyUri, String scopeKey, String payloadJson, Instant operationDeadline) {
        Duration timeout = computeStepTimeout(operationDeadline, "PUT", scopeKey);
        HttpRequest req = HttpRequest.newBuilder(keyUri)
                .timeout(timeout)
                .header("Authorization", "Bearer " + properties.getApiToken())
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(payloadJson, StandardCharsets.UTF_8))
                .build();

        BoundedHttpResult resp = sendCheckedBounded(req, "PUT", scopeKey);
        int status = resp.statusCode();
        if (status == 200) {
            verifyCloudflarePutAcknowledgement(resp.body(), scopeKey);
            return;
        }
        throw classifyHttpFailure("PUT", scopeKey, status);
    }

    private Duration computeStepTimeout(Instant operationDeadline, String method, String scopeKey) {
        Duration remaining = Duration.between(clock.instant(), operationDeadline);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new CloudflareKvTransientException(
                    "Cloudflare KV total operation timeout exceeded before " + method + " for scope=" + scopeKey
            );
        }
        Duration stepTimeout = properties.getRequestTimeout();
        return remaining.compareTo(stepTimeout) < 0 ? remaining : stepTimeout;
    }

    private BoundedHttpResult sendCheckedBounded(HttpRequest req, String method, String scopeKey) {
        try {
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            String body = readBoundedBody(resp.body(), method, scopeKey);
            return new BoundedHttpResult(resp.statusCode(), body);
        } catch (CloudflareKvException ex) {
            throw ex;
        } catch (HttpTimeoutException ex) {
            throw new CloudflareKvTransientException(
                    "Cloudflare KV " + method + " timed out for scope=" + scopeKey, ex
            );
        } catch (IOException ex) {
            throw new CloudflareKvTransientException(
                    "Cloudflare KV " + method + " network I/O failure for scope=" + scopeKey, ex
            );
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CloudflareKvTransientException(
                    "Cloudflare KV " + method + " interrupted for scope=" + scopeKey, ex
            );
        }
    }

    private static String readBoundedBody(InputStream inputStream, String method, String scopeKey) throws IOException {
        if (inputStream == null) {
            return "";
        }
        try (InputStream in = inputStream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BODY_BYTES) {
                    throw new CloudflareKvException(
                            "Cloudflare KV " + method + " response body exceeded max allowed size ("
                                    + MAX_RESPONSE_BODY_BYTES + " bytes) for scope=" + scopeKey
                    );
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private RuntimeException classifyHttpFailure(String method, String scopeKey, int status) {
        if (status == 401 || status == 403) {
            return new CloudflareKvAuthException(
                    "Cloudflare KV " + method + " rejected credentials/permissions with HTTP " + status
                            + " for scope=" + scopeKey + " (fail-closed)."
            );
        }
        if (status == 429 || status >= 500) {
            return new CloudflareKvTransientException(
                    "Cloudflare KV " + method + " transient failure HTTP " + status + " for scope=" + scopeKey
            );
        }
        return new CloudflareKvException(
                "Cloudflare KV " + method + " unexpected failure HTTP " + status + " for scope=" + scopeKey
        );
    }

    private static ExistingFloor parseStrictExistingFloor(String body, String scopeKey) {
        if (body == null || body.isBlank()) {
            throw new CloudflareKvCorruptStateException(
                    "Cloudflare KV GET returned blank body for existing scope=" + scopeKey + " (fail-closed)."
            );
        }
        JsonNode root;
        try {
            root = OBJECT_MAPPER.readTree(body);
        } catch (Exception ex) {
            throw new CloudflareKvCorruptStateException(
                    "Cloudflare KV GET returned malformed JSON for existing scope=" + scopeKey + " (fail-closed).", ex
            );
        }
        if (root == null || !root.isObject()) {
            throw new CloudflareKvCorruptStateException(
                    "Cloudflare KV GET returned non-object JSON for existing scope=" + scopeKey + " (fail-closed)."
            );
        }
        JsonNode epochNode = root.get("revokedBeforeEpoch");
        JsonNode seqNode = root.get("seq");
        if (epochNode == null || !epochNode.isIntegralNumber() || !epochNode.canConvertToLong()
                || seqNode == null || !seqNode.isIntegralNumber() || !seqNode.canConvertToLong()) {
            throw new CloudflareKvCorruptStateException(
                    "Cloudflare KV GET payload missing valid integral epoch/seq for scope=" + scopeKey + " (fail-closed)."
            );
        }
        long epoch = epochNode.asLong();
        long seq = seqNode.asLong();
        if (epoch < 1L || seq < 1L) {
            throw new CloudflareKvCorruptStateException(
                    "Cloudflare KV GET payload contained non-positive epoch/seq for scope=" + scopeKey + " (fail-closed)."
            );
        }
        return new ExistingFloor(epoch, seq);
    }

    private static void verifyCloudflarePutAcknowledgement(String body, String scopeKey) {
        if (body == null || body.isBlank()) {
            throw new CloudflareKvException(
                    "Cloudflare KV PUT returned blank acknowledgement body for scope=" + scopeKey + " (fail-closed)."
            );
        }
        JsonNode root;
        try {
            root = OBJECT_MAPPER.readTree(body);
        } catch (Exception ex) {
            throw new CloudflareKvException(
                    "Cloudflare KV PUT returned malformed JSON response for scope=" + scopeKey, ex
            );
        }
        if (root == null || !root.isObject()) {
            throw new CloudflareKvException(
                    "Cloudflare KV PUT returned non-object JSON response for scope=" + scopeKey
            );
        }
        JsonNode successNode = root.get("success");
        if (successNode == null || !successNode.isBoolean() || !successNode.booleanValue()) {
            throw new CloudflareKvException(
                    "Cloudflare KV PUT acknowledgement did not confirm success=true for scope=" + scopeKey
            );
        }
    }

    private static boolean shouldUpgrade(ExistingFloor existing, long incomingSeq, long incomingEpoch) {
        if (incomingEpoch > existing.revokedBeforeEpoch()) {
            return true;
        }
        return incomingEpoch == existing.revokedBeforeEpoch() && incomingSeq > existing.seq();
    }

    private URI buildKeyValueUri(String scopeKey) {
        String encodedAccount = URLEncoder.encode(properties.getAccountId(), StandardCharsets.UTF_8);
        String encodedNamespace = URLEncoder.encode(properties.getNamespaceId(), StandardCharsets.UTF_8);
        String encodedKey = URLEncoder.encode(scopeKey, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(
                properties.getApiBaseUrl()
                        + "/accounts/" + encodedAccount
                        + "/storage/kv/namespaces/" + encodedNamespace
                        + "/values/" + encodedKey
        );
    }

    private static String encodeFloorPayload(long revokedBeforeEpoch, long seq, long updatedAtEpochSeconds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revokedBeforeEpoch", revokedBeforeEpoch);
        payload.put("seq", seq);
        payload.put("updatedAt", updatedAtEpochSeconds);
        try {
            return OBJECT_MAPPER.writeValueAsString(payload);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed serializing Cloudflare KV revocation payload.", ex);
        }
    }

    private static void validateInputs(
            String scopeKey,
            long scopeSequence,
            long revokedBeforeEpoch,
            Instant updatedAt
    ) {
        if (scopeKey == null || !SCOPE_KEY_PATTERN.matcher(scopeKey).matches()) {
            throw new IllegalArgumentException("Invalid revocation KV scopeKey format.");
        }
        if (scopeSequence < 1L) {
            throw new IllegalArgumentException("scopeSequence must be >= 1.");
        }
        if (revokedBeforeEpoch < 1L) {
            throw new IllegalArgumentException("revokedBeforeEpoch must be >= 1.");
        }
        Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
    }

    private record BoundedHttpResult(int statusCode, String body) {
    }

    private record ExistingFloor(long revokedBeforeEpoch, long seq) {
    }

    public static class CloudflareKvException extends RuntimeException {
        public CloudflareKvException(String message) {
            super(message);
        }

        public CloudflareKvException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class CloudflareKvCorruptStateException extends CloudflareKvException {
        public CloudflareKvCorruptStateException(String message) {
            super(message);
        }

        public CloudflareKvCorruptStateException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class CloudflareKvAuthException extends CloudflareKvException {
        public CloudflareKvAuthException(String message) {
            super(message);
        }
    }

    public static final class CloudflareKvTransientException extends CloudflareKvException {
        public CloudflareKvTransientException(String message) {
            super(message);
        }

        public CloudflareKvTransientException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
