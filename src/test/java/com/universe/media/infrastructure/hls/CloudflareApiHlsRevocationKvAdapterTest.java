package com.universe.media.infrastructure.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.universe.media.application.hls.HlsRevocationOutboxDispatcher;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.infrastructure.hls.CloudflareApiHlsRevocationKvAdapter.CloudflareKvAuthException;
import com.universe.media.infrastructure.hls.CloudflareApiHlsRevocationKvAdapter.CloudflareKvCorruptStateException;
import com.universe.media.infrastructure.hls.CloudflareApiHlsRevocationKvAdapter.CloudflareKvException;
import com.universe.media.infrastructure.hls.CloudflareApiHlsRevocationKvAdapter.CloudflareKvTransientException;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deterministic 100% offline tests for {@link CloudflareApiHlsRevocationKvAdapter}
 * using an ephemeral loopback {@link HttpServer} (zero external network calls).
 *
 * <p>Covers both adapter safety invariants (fail-closed corrupt state, strict PUT envelope,
 * bounded body &amp; total operation duration, credential redaction) and deterministic
 * modeled Workers KV last-write-wins / stale-read / lease-expiry overlap scenarios.
 */
class CloudflareApiHlsRevocationKvAdapterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_ACCOUNT_ID = "acct-test-1234";
    private static final String TEST_NS_ID = "ns-test-5678";
    private static final String TEST_TOKEN = "cf_secret_token_never_log_1234567890";

    private HttpServer server;
    private Map<String, String> kvStore;
    private AtomicInteger getCalls;
    private AtomicInteger putCalls;
    private AtomicReference<Integer> forcedStatus;
    private AtomicReference<Integer> forcedPutStatus;
    private AtomicReference<Long> artificialDelayMs;
    private AtomicReference<String> forcedGetBody;
    private AtomicReference<String> forcedPutBody;
    private AtomicReference<String> lastAuthHeader;
    private AtomicReference<Runnable> onPutHook;
    private CloudflareApiHlsRevocationKvAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        kvStore = new ConcurrentHashMap<>();
        getCalls = new AtomicInteger();
        putCalls = new AtomicInteger();
        forcedStatus = new AtomicReference<>(null);
        forcedPutStatus = new AtomicReference<>(null);
        artificialDelayMs = new AtomicReference<>(0L);
        forcedGetBody = new AtomicReference<>(null);
        forcedPutBody = new AtomicReference<>(null);
        lastAuthHeader = new AtomicReference<>(null);
        onPutHook = new AtomicReference<>(null);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/client/v4/accounts/" + TEST_ACCOUNT_ID + "/storage/kv/namespaces/" + TEST_NS_ID + "/values/", this::handleKvRequest);
        server.start();

        adapter = new CloudflareApiHlsRevocationKvAdapter(defaultProps());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private CloudflareHlsRevocationKvProperties defaultProps() {
        CloudflareHlsRevocationKvProperties props = new CloudflareHlsRevocationKvProperties();
        props.setApiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/client/v4");
        props.setAccountId(TEST_ACCOUNT_ID);
        props.setNamespaceId(TEST_NS_ID);
        props.setApiToken(TEST_TOKEN);
        props.setConnectTimeout(Duration.ofSeconds(2));
        props.setRequestTimeout(Duration.ofSeconds(2));
        props.setTotalOperationTimeout(Duration.ofSeconds(5));
        return props;
    }

    private void handleKvRequest(HttpExchange exchange) throws IOException {
        lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
        long delay = artificialDelayMs.get();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String rawPath = exchange.getRequestURI().getRawPath();
        String encodedKey = rawPath.substring(rawPath.lastIndexOf('/') + 1);
        String key = java.net.URLDecoder.decode(encodedKey, StandardCharsets.UTF_8);

        Integer override = forcedStatus.get();
        if (override != null) {
            sendResponse(exchange, override, "{\"success\":false,\"errors\":[{\"code\":9999}]}");
            return;
        }

        if ("GET".equals(exchange.getRequestMethod())) {
            getCalls.incrementAndGet();
            String forcedGet = forcedGetBody.get();
            if (forcedGet != null) {
                sendResponse(exchange, 200, forcedGet);
                return;
            }
            String val = kvStore.get(key);
            if (val == null) {
                sendResponse(exchange, 404, "{\"success\":false}");
            } else {
                sendResponse(exchange, 200, val);
            }
            return;
        }
        if ("PUT".equals(exchange.getRequestMethod())) {
            putCalls.incrementAndGet();
            Runnable hook = onPutHook.get();
            if (hook != null) {
                hook.run();
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            kvStore.put(key, body);
            int status = forcedPutStatus.get() != null ? forcedPutStatus.get() : 200;
            String respBody = forcedPutBody.get() != null ? forcedPutBody.get() : "{\"success\":true,\"errors\":[],\"messages\":[],\"result\":{}}";
            sendResponse(exchange, status, respBody);
            return;
        }
        sendResponse(exchange, 405, "{}");
    }

    private static void sendResponse(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void initializesMissingKeyAndUpgradesMonotonicallyWithoutDowngradingHigherFloor() throws Exception {
        String key = "track:" + UUID.randomUUID();
        Instant t1 = Instant.parse("2026-12-06T10:00:00Z");

        // 1. Missing key (GET 404 -> PUT 200)
        adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, t1);
        assertThat(getCalls.get()).isEqualTo(1);
        assertThat(putCalls.get()).isEqualTo(1);
        assertThat(lastAuthHeader.get()).isEqualTo("Bearer " + TEST_TOKEN);

        JsonNode written1 = MAPPER.readTree(kvStore.get(key));
        assertThat(written1.get("revokedBeforeEpoch").asLong()).isEqualTo(1L);
        assertThat(written1.get("seq").asLong()).isEqualTo(1L);
        assertThat(written1.get("updatedAt").asLong()).isEqualTo(t1.getEpochSecond());

        // 2. Monotonic upgrade (epoch 1 -> 3, seq 1 -> 2)
        Instant t2 = t1.plusSeconds(30);
        adapter.upsertRevocationFloorIfNewer(key, 2L, 3L, t2);
        assertThat(putCalls.get()).isEqualTo(2);
        JsonNode written2 = MAPPER.readTree(kvStore.get(key));
        assertThat(written2.get("revokedBeforeEpoch").asLong()).isEqualTo(3L);
        assertThat(written2.get("seq").asLong()).isEqualTo(2L);

        // 3. Sequential stale replay must NOT downgrade existing floor
        adapter.upsertRevocationFloorIfNewer(key, 5L, 2L, t2.plusSeconds(10));
        adapter.upsertRevocationFloorIfNewer(key, 1L, 3L, t2.plusSeconds(20));
        assertThat(putCalls.get()).isEqualTo(2);
        JsonNode unchanged = MAPPER.readTree(kvStore.get(key));
        assertThat(unchanged.get("revokedBeforeEpoch").asLong()).isEqualTo(3L);
        assertThat(unchanged.get("seq").asLong()).isEqualTo(2L);
    }

    @Test
    void failsClosedOnMalformedBlankOrInvalidExistingKvRecordsWithoutOverwriting() {
        Instant now = Instant.parse("2026-12-07T01:15:00Z");
        List<String> invalidPayloads = List.of(
                "",
                "   ",
                "corrupt-non-json-payload",
                "[]",
                "\"string-value\"",
                "{}",
                "{\"revokedBeforeEpoch\":5}",
                "{\"seq\":5}",
                "{\"revokedBeforeEpoch\":0,\"seq\":1}",
                "{\"revokedBeforeEpoch\":1,\"seq\":0}",
                "{\"revokedBeforeEpoch\":-2,\"seq\":1}",
                "{\"revokedBeforeEpoch\":2.5,\"seq\":1}",
                "{\"revokedBeforeEpoch\":\"5\",\"seq\":\"2\"}",
                "<html><body>proxy 200 error page</body></html>"
        );

        for (String corruptPayload : invalidPayloads) {
            String key = "entry:" + UUID.randomUUID();
            kvStore.put(key, corruptPayload);
            assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 2L, 2L, now))
                    .isInstanceOf(CloudflareKvCorruptStateException.class)
                    .hasMessageContaining("fail-closed")
                    .hasMessageNotContaining(TEST_TOKEN);
            assertThat(kvStore.get(key)).isEqualTo(corruptPayload);
        }
        assertThat(putCalls.get()).isZero();
    }

    @Test
    void failsClosedOn401And403WithoutLeakingApiToken() {
        String key = "track:" + UUID.randomUUID();
        Instant now = Instant.now();

        forcedStatus.set(401);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvAuthException.class)
                .hasMessageContaining("HTTP 401")
                .hasMessageNotContaining(TEST_TOKEN);

        forcedStatus.set(403);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvAuthException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining(TEST_TOKEN);
    }

    @Test
    void classifies429And500AndTimeoutsAsRetryableTransientFailures() {
        String key = "track:" + UUID.randomUUID();
        Instant now = Instant.now();

        forcedStatus.set(429);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvTransientException.class)
                .hasMessageContaining("HTTP 429");

        forcedStatus.set(503);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvTransientException.class)
                .hasMessageContaining("HTTP 503");

        // Per-request timeout test with short 1s timeout and 1600ms server delay
        forcedStatus.set(null);
        artificialDelayMs.set(1600L);
        CloudflareHlsRevocationKvProperties shortProps = defaultProps();
        shortProps.setConnectTimeout(Duration.ofSeconds(1));
        shortProps.setRequestTimeout(Duration.ofSeconds(1));
        shortProps.setTotalOperationTimeout(Duration.ofSeconds(2));
        var shortAdapter = new CloudflareApiHlsRevocationKvAdapter(shortProps);

        assertThatThrownBy(() -> shortAdapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvTransientException.class)
                .hasMessageContaining("timed out");
    }

    @Test
    void enforcesTotalOperationTimeoutBudgetAcrossGetAndPut() {
        String key = "track:" + UUID.randomUUID();
        Instant now = Instant.parse("2026-12-07T01:20:00Z");

        // Controllable clock: GET advances elapsed time beyond totalOperationTimeout -> PUT MUST NOT be sent
        AtomicReference<Instant> clockNow = new AtomicReference<>(now);
        Clock stepClock = new Clock() {
            int ticks = 0;

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                ticks++;
                // 1st call: compute deadline (t+5s); 2nd call: GET budget (t); 3rd call: PUT budget (t+6s -> expired)
                if (ticks >= 3) {
                    return clockNow.get().plusSeconds(6);
                }
                return clockNow.get();
            }
        };

        CloudflareHlsRevocationKvProperties props = defaultProps();
        props.setTotalOperationTimeout(Duration.ofSeconds(5));
        var boundedAdapter = new CloudflareApiHlsRevocationKvAdapter(
                props,
                HttpClient.newBuilder().connectTimeout(props.getConnectTimeout()).build(),
                stepClock
        );

        assertThatThrownBy(() -> boundedAdapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvTransientException.class)
                .hasMessageContaining("total operation timeout exceeded before PUT");
        assertThat(getCalls.get()).isEqualTo(1);
        assertThat(putCalls.get()).isZero();
    }

    @Test
    void validatesCloudflareRestPutAcknowledgementStrictlyAndBoundsResponseSize() {
        String key = "track:" + UUID.randomUUID();
        Instant now = Instant.now();

        for (String invalidPutResp : List.of(
                "",
                "   ",
                "{}",
                "[]",
                "{\"success\":\"true\"}",
                "{\"success\":false,\"errors\":[{\"code\":10000}]}",
                "{not-json"
        )) {
            kvStore.remove(key);
            forcedPutBody.set(invalidPutResp);
            assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                    .isInstanceOf(CloudflareKvException.class);
        }

        // Non-200 2xx (e.g., 204 No Content) does not match Cloudflare REST v4 200 envelope contract
        kvStore.remove(key);
        forcedPutBody.set("");
        forcedPutStatus.set(204);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvException.class)
                .hasMessageContaining("HTTP 204");
        forcedPutStatus.set(null);
        forcedPutBody.set(null);

        // Oversized response body (> 64 KiB) fails closed without unbounded buffering
        String hugePayload = "{\"revokedBeforeEpoch\":1,\"seq\":1,\"pad\":\""
                + "x".repeat(CloudflareApiHlsRevocationKvAdapter.MAX_RESPONSE_BODY_BYTES + 128) + "\"}";
        forcedGetBody.set(hugePayload);
        assertThatThrownBy(() -> adapter.upsertRevocationFloorIfNewer(key, 1L, 1L, now))
                .isInstanceOf(CloudflareKvException.class)
                .hasMessageContaining("exceeded max allowed size");
        forcedGetBody.set(null);
    }

    @Test
    void modelsWorkersKvDelayedWriteAfterClaimExpiryAndStaleReadLwwRegressionLimitation() throws Exception {
        // SCENARIO A: Delayed prior HTTP PUT after 30s claim-lease expiry & reclaim.
        // Proves DB fencing rejects Worker A's late ACK, while LWW Workers KV WITHOUT CAS still regresses epoch 2 -> 1.
        String scopeKey = "track:" + UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-07T02:00:00Z");

        SimpleOutboxStore outbox = new SimpleOutboxStore();
        outbox.enqueueRevocationIdempotent("k-1", "TRACK", scopeKey, 1L, t0);
        outbox.enqueueRevocationIdempotent("k-2", "TRACK", scopeKey, 2L, t0);

        CountDownLatch workerAReachedPut = new CountDownLatch(1);
        CountDownLatch releaseWorkerAPut = new CountDownLatch(1);
        AtomicInteger putSeq = new AtomicInteger(0);
        onPutHook.set(() -> {
            if (putSeq.incrementAndGet() == 1) {
                // Worker A's PUT for (epoch=1, seq=1) stalls in flight across claim lease expiry
                workerAReachedPut.countDown();
                try {
                    releaseWorkerAPut.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        CloudflareHlsRevocationKvProperties props = defaultProps();
        props.setRequestTimeout(Duration.ofSeconds(10));
        props.setTotalOperationTimeout(Duration.ofSeconds(15));
        var adapterA = new CloudflareApiHlsRevocationKvAdapter(props);
        var adapterB = new CloudflareApiHlsRevocationKvAdapter(props);

        HlsRevocationOutboxDispatcher workerA = new HlsRevocationOutboxDispatcher(outbox, adapterA, 3);
        HlsRevocationOutboxDispatcher workerB = new HlsRevocationOutboxDispatcher(outbox, adapterB, 3);

        var pool = Executors.newSingleThreadExecutor();
        try {
            // Worker A claims seq=1 (lease until t0+30s), gets 404, stalls inside PUT(epoch=1, seq=1)
            Future<HlsRevocationOutboxDispatcher.DispatchBatchResult> workerAFuture =
                    pool.submit(() -> workerA.dispatchDueBatch(10, t0.plusSeconds(1)));

            assertThat(workerAReachedPut.await(5, TimeUnit.SECONDS)).isTrue();

            // 35s elapse -> Worker A's 30s DB claim lease expires.
            // Worker B reclaims seq=1, writes epoch=1 and ACKs seq=1, then claims & writes seq=2 (epoch=2) and ACKs seq=2!
            var bPass1 = workerB.dispatchDueBatch(10, t0.plusSeconds(35));
            assertThat(bPass1.acknowledgedCount()).isEqualTo(1);
            var bPass2 = workerB.dispatchDueBatch(10, t0.plusSeconds(36));
            assertThat(bPass2.acknowledgedCount()).isEqualTo(1);
            assertThat(MAPPER.readTree(kvStore.get(scopeKey)).get("revokedBeforeEpoch").asLong()).isEqualTo(2L);

            // Now Worker A's delayed in-flight PUT(epoch=1, seq=1) finally lands at LWW Workers KV!
            releaseWorkerAPut.countDown();
            var aRes = workerAFuture.get(10, TimeUnit.SECONDS);

            // DB claim fencing cleanly rejects Worker A's stale ACK:
            assertThat(aRes.acknowledgedCount()).isZero();
            // YET because Workers KV has NO atomic CAS, the delayed LWW PUT regressed KV floor 2 -> 1!
            assertThat(MAPPER.readTree(kvStore.get(scopeKey)).get("revokedBeforeEpoch").asLong()).isEqualTo(1L);
        } finally {
            onPutHook.set(null);
            pool.shutdownNow();
        }

        // SCENARIO B: Stale eventually-consistent GET read returning epoch=1 while central KV holds epoch=3.
        String staleKey = "track:" + UUID.randomUUID();
        kvStore.put(staleKey, "{\"revokedBeforeEpoch\":3,\"seq\":3,\"updatedAt\":1765070000}");
        forcedGetBody.set("{\"revokedBeforeEpoch\":1,\"seq\":1,\"updatedAt\":1765069900}");
        try {
            adapter.upsertRevocationFloorIfNewer(staleKey, 2L, 2L, t0.plusSeconds(40));
            // Without server-side CAS, local max(stale=1, incoming=2)=2 overwrites central KV 3 -> 2!
            assertThat(MAPPER.readTree(kvStore.get(staleKey)).get("revokedBeforeEpoch").asLong()).isEqualTo(2L);
        } finally {
            forcedGetBody.set(null);
        }
    }

    @Test
    void remainsDormantByDefaultWhenRevocationSyncIsDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(HybridHlsConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(HlsRevocationKvTargetPort.class);
                });
    }

    @Test
    void propertiesRedactSecretsRejectInsecureBaseUrlAndBoundTimeoutsInsideClaimLease() {
        CloudflareHlsRevocationKvProperties props = new CloudflareHlsRevocationKvProperties();
        props.setAccountId("acct-1");
        props.setNamespaceId("ns-1");
        props.setApiToken(TEST_TOKEN);
        assertThat(props.toString()).doesNotContain(TEST_TOKEN);
        assertThat(props.toString()).contains("[REDACTED]");

        assertThatThrownBy(() -> props.setApiBaseUrl("http://api.cloudflare.com/client/v4"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("https://");

        assertThatThrownBy(() -> props.setTotalOperationTimeout(Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("25s");

        props.setRequestTimeout(Duration.ofSeconds(15));
        props.setTotalOperationTimeout(Duration.ofSeconds(10));
        assertThatThrownBy(props::validateForActiveDispatch)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requestTimeout cannot exceed totalOperationTimeout");
    }

    private static final class SimpleOutboxStore implements MediaHlsTrackPackagePort {
        private final Map<UUID, RevocationOutboxRecord> events = new LinkedHashMap<>();
        private final Map<String, UUID> byIdemp = new LinkedHashMap<>();

        @Override public Optional<TrackPackageRecord> findReadyPackage(UUID assetId, int ver, HlsPackageMode mode, HlsStorageDestination dest) { return Optional.empty(); }
        @Override public Optional<TrackPackageRecord> findById(UUID packageId) { return Optional.empty(); }
        @Override public Optional<TrackPackageRecord> findReadyPackageForUpdate(UUID assetId, int ver, HlsPackageMode mode, HlsStorageDestination dest) { return Optional.empty(); }
        @Override public boolean hasAnyPublicPackageExposure(UUID assetId) { return false; }
        @Override public boolean existsByAssetId(UUID assetId) { return false; }
        @Override public boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) { return false; }
        @Override public boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) { return false; }
        @Override public List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) { return List.of(); }
        @Override public TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) { return record; }
        @Override public TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord sealVerifiedProcessingPackage(UUID packageId, TrackPackageRecord verifiedProcessingState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findProcessingPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId, HlsPackageMode packageMode, HlsStorageDestination destination) { return List.of(); }
        @Override public TrackPackageRecord activateProcessingPackageToReady(UUID packageId, TrackPackageRecord verifiedReadyState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findProcessingAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) { return List.of(); }
        @Override public void rebindAudioPackageTargetVideo(UUID audioPackageId, UUID expectedFromVideoPackageId, UUID toVideoPackageId, String transitionType, UUID jobId, Instant transitionedAt) { throw new UnsupportedOperationException(); }
        @Override public List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) { return List.of(); }
        @Override public void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {}
        @Override public void markAbandonedWithoutRemoteDelete(UUID packageId, String failureReason, Instant abandonedAt, Instant purgeAfter) {}
        @Override public boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch) { return false; }

        @Override
        public synchronized RevocationOutboxRecord enqueueRevocationIdempotent(String idempotencyKey, String scopeType, String scopeKey, long revokedBeforeEpoch, Instant now) {
            UUID existingId = byIdemp.get(idempotencyKey);
            if (existingId != null) return events.get(existingId);
            long maxSeq = events.values().stream()
                    .filter(e -> scopeKey.equals(e.scopeKey()))
                    .mapToLong(RevocationOutboxRecord::scopeSequence).max().orElse(0L);
            RevocationOutboxRecord rec = new RevocationOutboxRecord(
                    UUID.randomUUID(), idempotencyKey, scopeType, scopeKey, maxSeq + 1L, revokedBeforeEpoch,
                    "PENDING", 0, JpaMediaHlsTrackPackageAdapter.toDbMicros(now), 0L
            );
            events.put(rec.eventId(), rec);
            byIdemp.put(idempotencyKey, rec.eventId());
            return rec;
        }

        @Override
        public synchronized boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence) {
            return events.values().stream().anyMatch(e ->
                    scopeKey.equals(e.scopeKey())
                            && e.scopeSequence() < scopeSequence
                            && ("PENDING".equals(e.status()) || "FAILED".equals(e.status()))
            );
        }

        @Override
        public synchronized List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit) {
            Instant nowMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            return events.values().stream()
                    .filter(e -> "PENDING".equals(e.status()) && !e.nextAttemptAt().isAfter(nowMicros))
                    .filter(e -> !hasUnacknowledgedOlderOutboxEvent(e.scopeKey(), e.scopeSequence()))
                    .sorted(Comparator.comparing(RevocationOutboxRecord::scopeKey).thenComparingLong(RevocationOutboxRecord::scopeSequence))
                    .limit(limit)
                    .toList();
        }

        @Override
        public synchronized DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil) {
            Instant nowMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            Instant leaseMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(leaseUntil);
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null || !"PENDING".equals(r.status()) || r.nextAttemptAt().isAfter(nowMicros)
                    || hasUnacknowledgedOlderOutboxEvent(r.scopeKey(), r.scopeSequence())) {
                return DispatchClaimOutcome.skipped();
            }
            RevocationOutboxRecord claimed = new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(),
                    r.scopeSequence(), r.revokedBeforeEpoch(), r.status(), r.attemptCount(),
                    leaseMicros, r.claimVersion() + 1L
            );
            events.put(eventId, claimed);
            return DispatchClaimOutcome.claimed(claimed);
        }

        @Override
        public synchronized boolean markOutboxAcknowledgedIfClaimHeld(UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion, Instant acknowledgedAt) {
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null || !"PENDING".equals(r.status())) return false;
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) return false;
            if (expectedLeaseUntil != null && !JpaMediaHlsTrackPackageAdapter.toDbMicros(expectedLeaseUntil).equals(r.nextAttemptAt())) return false;
            events.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L
            ));
            return true;
        }

        @Override
        public synchronized boolean markOutboxRetryOrFailedIfClaimHeld(
                UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion,
                int nextAttemptCount, Instant nextAttemptAt, boolean terminalFailed, String lastError, Instant now
        ) {
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null || "ACKNOWLEDGED".equals(r.status())) return false;
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) return false;
            if (expectedLeaseUntil != null && !JpaMediaHlsTrackPackageAdapter.toDbMicros(expectedLeaseUntil).equals(r.nextAttemptAt())) return false;
            events.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), terminalFailed ? "FAILED" : "PENDING", nextAttemptCount,
                    JpaMediaHlsTrackPackageAdapter.toDbMicros(nextAttemptAt), r.claimVersion() + 1L
            ));
            return true;
        }
    }
}
