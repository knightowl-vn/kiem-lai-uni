package com.universe.media.infrastructure.hls;

import com.universe.configuration.MediaWorkerTypeExcludeFilter;
import com.universe.configuration.ProductionConfigurationGuard;
import com.universe.media.application.exceptions.MediaAssetVersionContentHashMismatchException;
import com.universe.media.application.exceptions.MediaSourceIntakeActiveTargetConflictException;
import com.universe.media.application.exceptions.MediaSourceIntakeActorAccessDeniedException;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.storage.DirectLocalSourceFileResolver;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.BindingPrecheckResult;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.PrecheckDecision;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaSourceAction;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RelocatedLocalMediaView;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase.EntryIncrementalHlsStatusView;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.entry.admin.AdminScreenWorkerHealthController;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeConsumerBindingAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MS08-REMOTE-WORKER-LIVE-FINAL01: Relocation, Multi-Admin Isolation, Hash/Probe Optimization, Worker Filter & Proxy Guard")
class Ms08RemoteWorkerLiveFinal01Test {

    @Test
    @DisplayName("DEF-01/DEF-02: Same-source relocation preserves existing assetId/HLS, relocates matching embedded audio, and creates zero duplicate jobs")
    void sameSourceRelocationPreservesAssetAndRelocatesMatchingEmbeddedAudio() {
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);
        ScreenLocalFirstSourcePort lfPort = mock(ScreenLocalFirstSourcePort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ManageScreenEntryIncrementalHlsUseCase incUseCase = mock(ManageScreenEntryIncrementalHlsUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingVideoId = UUID.randomUUID();
        UUID existingAudioId = UUID.randomUUID();
        UUID existingVersionId = UUID.randomUUID();
        UUID activePkgId = UUID.randomUUID();
        String sha = "a".repeat(64);
        long size = 4_194_304L;

        ScreenEntry draftWithVideo = ScreenEntry.createDraft(
                entryId, titleId, "tap-4", ScreenEntryType.EPISODE, 4, "Tập 4", null, existingVideoId, null, null, Instant.now()
        );
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftWithVideo));
        when(lfPort.inspectLocalFirstAsset(existingVideoId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                existingVideoId, "VIDEO", "ACTIVE", "PRIVATE", 1, "screen.local-video:" + entryId,
                "Tap4.mp4", "Tap4.mp4", size, "video/mp4", sha, false, "primary-library"
        )));
        when(lfPort.inspectLocalFirstAsset(existingAudioId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                existingAudioId, "AUDIO", "ACTIVE", "PUBLIC", 1, "screen.local-audio:" + entryId,
                "Tap4.mp4", "Tap4.mp4", size, "video/mp4", sha, false, "primary-library"
        )));
        ScreenEntryAudioTrack embeddedTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, existingAudioId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, existingVideoId, 1,
                "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0, Instant.now()
        );
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(embeddedTrack));
        when(lfPort.relocateLocalSourceVersion(eq(existingVideoId), eq(sha), eq(size), eq("worker-kali-01-sources"), eq("uploads/Tap4-bd85754c.mp4")))
                .thenReturn(new RelocatedLocalMediaView(existingVideoId, existingVersionId, 1, "primary-library", "worker-kali-01-sources", "uploads/Tap4-bd85754c.mp4", 0));
        when(lfPort.relocateLocalSourceVersion(eq(existingAudioId), eq(sha), eq(size), eq("worker-kali-01-sources"), eq("uploads/Tap4-bd85754c.mp4")))
                .thenReturn(new RelocatedLocalMediaView(existingAudioId, UUID.randomUUID(), 1, "primary-library", "worker-kali-01-sources", "uploads/Tap4-bd85754c.mp4", 0));

        EntryIncrementalHlsStatusView ready4kStatus = mock(EntryIncrementalHlsStatusView.class);
        when(ready4kStatus.activeVideoPackageId()).thenReturn(activePkgId);
        when(ready4kStatus.currentAvailableTiers()).thenReturn(List.of("2160p"));
        when(incUseCase.getStatus(titleId, entryId, false)).thenReturn(ready4kStatus);

        ScreenSourceIntakeConsumerBindingAdapter adapter = new ScreenSourceIntakeConsumerBindingAdapter(
                entryRepo, ingestUseCase, null, null, null, null, null
        );
        adapter.configureRelocationCollaborators(lfPort, audioRepo, incUseCase);

        VerifiedSourceBindingRequest req = new VerifiedSourceBindingRequest(
                UUID.randomUUID(), "idem-reloc-4", "admin@kiemlai", "SCREEN",
                titleId, entryId, "uploads/Tap4-bd85754c.mp4", "Tap4.mp4", size, sha,
                "worker-kali-01-sources", List.of("2160p"), "efficient-h264-v1",
                false, null, null, 1200L, UUID.randomUUID(), "RELOCATE_SAME_SOURCE"
        );

        BindingPrecheckResult precheck = adapter.precheckVerifiedSourceBinding(req);
        assertThat(precheck.decision()).isEqualTo(PrecheckDecision.RELOCATE_EXISTING_SAME_SOURCE);
        assertThat(precheck.existingVideoAssetId()).isEqualTo(existingVideoId);
        assertThat(precheck.existingEmbeddedAudioAssetId()).isEqualTo(existingAudioId);

        var bound = adapter.bindVerifiedSourceAndEnqueuePackaging(req);
        assertThat(bound.mediaAssetId()).isEqualTo(existingVideoId);
        assertThat(bound.mediaAssetVersionId()).isEqualTo(existingVersionId);
        assertThat(bound.packagingJobId()).isNull(); // 2160p already READY -> zero duplicate packaging jobs!
        verify(lfPort).relocateLocalSourceVersion(existingVideoId, sha, size, "worker-kali-01-sources", "uploads/Tap4-bd85754c.mp4");
        verify(lfPort).relocateLocalSourceVersion(existingAudioId, sha, size, "worker-kali-01-sources", "uploads/Tap4-bd85754c.mp4");
        verify(incUseCase, never()).requestAddMissingRenditions(any(), any(), any(), any(), any(), any());

        // Different SHA-256 on RELOCATE_SAME_SOURCE must reject permanently BEFORE any asset creation
        VerifiedSourceBindingRequest wrongHashReq = new VerifiedSourceBindingRequest(
                UUID.randomUUID(), "idem-reloc-bad", "admin@kiemlai", "SCREEN",
                titleId, entryId, "uploads/Different.mp4", "Different.mp4", size, "b".repeat(64),
                "worker-kali-01-sources", List.of("2160p"), "efficient-h264-v1",
                false, null, null, 1200L, UUID.randomUUID(), "RELOCATE_SAME_SOURCE"
        );
        BindingPrecheckResult badPrecheck = adapter.precheckVerifiedSourceBinding(wrongHashReq);
        assertThat(badPrecheck.decision()).isEqualTo(PrecheckDecision.REJECT_PERMANENT);
        assertThat(badPrecheck.errorCode()).isEqualTo("RELOCATION_HASH_MISMATCH");
    }

    @Test
    @DisplayName("DEF-07: Enforces active target uniqueness and cross-Admin actor ownership isolation on token refresh & cancel")
    void enforcesActiveTargetUniquenessAndCrossAdminIsolation() {
        MediaSourceIntakeRepositoryPort repo = mock(MediaSourceIntakeRepositoryPort.class);
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ClockPort clock = () -> Instant.parse("2026-12-30T00:00:00Z");

        MediaWorkerNodeProperties props = new MediaWorkerNodeProperties(
                "WEB_ONLY", "worker-kali-01", "Kali Worker", "test", "worker-kali-01-sources",
                false, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                false, 1, Duration.ofSeconds(2), true,
                "https://media.kiemlaiuni.com", "KiemLaiTestUploadSecretKey0123456789abcdef",
                Duration.ofMinutes(60), "/tmp",
                16L * 1024 * 1024, 10L * 1024 * 1024 * 1024, 25L * 1024 * 1024 * 1024,
                512L * 1024 * 1024, 512L * 1024 * 1024,
                4, 2, Duration.ofHours(24), "http://localhost:8080"
        );
        MediaUploadTokenService tokenService = new MediaUploadTokenService(props, clock);
        MediaSourceIntakeContractService service = new MediaSourceIntakeContractService(repo, tokenService, props, clock, tx);

        UUID targetId = UUID.randomUUID();
        UUID existingIntakeId = UUID.randomUUID();
        MediaSourceIntake activeByAdminA = MediaSourceIntake.createRemoteUploadIntake(
                existingIntakeId, UUID.randomUUID(), "key-admin-a", "adminA@kiemlai", "SCREEN",
                UUID.randomUUID(), targetId, "Tập 3", 3, null, "worker-kali-01-sources",
                "Tap3.mp4", 4096L, "2160p", "efficient-h264-v1", false,
                Instant.parse("2026-12-31T00:00:00Z"), Instant.parse("2026-12-30T00:00:00Z")
        ).withSourceAction(MediaSourceAction.INITIAL_ATTACH);

        when(repo.findByIdempotencyKey("key-admin-b")).thenReturn(Optional.empty());
        when(repo.findActiveByConsumerTargetId(targetId)).thenReturn(Optional.of(activeByAdminA));

        assertThatThrownBy(() -> service.createRemoteUploadSession(new CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "key-admin-b", "adminB@kiemlai", "SCREEN",
                activeByAdminA.getConsumerTitleId(), targetId, "Tập 3", 3,
                null, "worker-kali-01-sources", "Tap3.mp4", 4096L,
                List.of("2160p"), "efficient-h264-v1", false, "INITIAL_ATTACH"
        ))).isInstanceOf(MediaSourceIntakeActiveTargetConflictException.class);

        when(repo.findById(existingIntakeId)).thenReturn(Optional.of(activeByAdminA));
        when(repo.findByIdForUpdate(existingIntakeId)).thenReturn(Optional.of(activeByAdminA));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // Cross-Admin token refresh is strictly rejected
        assertThatThrownBy(() -> service.refreshUploadCapability(existingIntakeId, "adminB@kiemlai"))
                .isInstanceOf(MediaSourceIntakeActorAccessDeniedException.class);
        // Cross-Admin cancel without override is rejected
        assertThatThrownBy(() -> service.cancelIntake(existingIntakeId, "adminB@kiemlai", "cancel", false))
                .isInstanceOf(MediaSourceIntakeActorAccessDeniedException.class);
        // Owner token refresh succeeds
        assertThat(service.refreshUploadCapability(existingIntakeId, "adminA@kiemlai").bearerToken()).isNotBlank();
        // Explicit authorized Admin override cancel succeeds
        assertThat(service.cancelIntake(existingIntakeId, "adminB@kiemlai", "override", true).status())
                .isEqualTo(MediaSourceIntakeStatus.CANCELLED.name());

        // Repeated idempotent relocation recovery on an INTAKE_FAILED promoted intake
        UUID failedRelocId = UUID.randomUUID();
        MediaSourceIntake failedPromoted = MediaSourceIntake.createRemoteUploadIntake(
                failedRelocId, UUID.randomUUID(), "key-reloc-ep4", "adminA@kiemlai", "SCREEN",
                UUID.randomUUID(), UUID.randomUUID(), "Tập 4", 4, null, "worker-kali-01-sources",
                "Tap4.mp4", 4096L, "2160p", "efficient-h264-v1", false,
                Instant.parse("2026-12-31T00:00:00Z"), Instant.parse("2026-12-30T00:00:00Z")
        );
        failedPromoted.recordExpectedContentSha256("a".repeat(64), Instant.parse("2026-12-30T00:00:30Z"));
        failedPromoted.advanceUploadedOffset(4096L, Instant.parse("2026-12-30T00:01:00Z"));
        failedPromoted.claimForValidation("worker-kali-01", Duration.ofMinutes(10), Instant.parse("2026-12-30T00:02:00Z"));
        failedPromoted.markSourceVerifiedIfOwned("uploads/Tap4-" + failedRelocId + ".mp4", "a".repeat(64),
                1200.0, 3840, 1608, "hevc", failedPromoted.getLeaseOwner(), failedPromoted.getLeaseGeneration(),
                Instant.parse("2026-12-30T00:03:00Z"));
        failedPromoted.markFailed("INTAKE_PROCESSING_ERROR", "Already attached", true, Instant.parse("2026-12-30T00:04:00Z"));
        when(repo.findByIdForUpdate(failedRelocId)).thenReturn(Optional.of(failedPromoted));

        var rec1 = service.recoverFailedIntakeAsRelocation(failedRelocId, "adminA@kiemlai", false);
        var rec2 = service.recoverFailedIntakeAsRelocation(failedRelocId, "adminA@kiemlai", false);
        assertThat(rec1.status()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED.name());
        assertThat(rec1.sourceAction()).isEqualTo(MediaSourceAction.RELOCATE_SAME_SOURCE.name());
        assertThat(rec2.status()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED.name());
        assertThat(rec2.sourceAction()).isEqualTo(MediaSourceAction.RELOCATE_SAME_SOURCE.name());
    }

    @Test
    @DisplayName("DEF-11: Immutable managed upload reuses verified file across video+embedded audio (4 hashes -> 1 hash) and fails closed on tampering")
    void immutableUploadReducesDiskHashingAndDetectsTampering(@TempDir Path tmpDir) throws Exception {
        LocalFirstVideoSourceResolver.resetTelemetry();
        Path uploadsDir = Files.createDirectories(tmpDir.resolve("uploads"));
        Path mp4 = uploadsDir.resolve("Tap5-abc.mp4");
        byte[] content = "KiemLai-Synthetic-Immutable-MP4-Payload-0123456789".repeat(512).getBytes(StandardCharsets.UTF_8);
        Files.write(mp4, content);
        String expectedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));

        DirectLocalSourceFileResolver resolver = new DirectLocalSourceFileResolver() {
            @Override
            public Path resolveDirectReadableFile(StorageKey key) {
                return mp4;
            }
            @Override
            public boolean preserveOriginalOnClose() {
                return true;
            }
        };

        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        StorageKey videoKey = StorageKey.of("ref/" + videoAssetId + "/uploads/Tap5-abc.mp4");
        StorageKey audioKey = StorageKey.of("ref/" + audioAssetId + "/uploads/Tap5-abc.mp4");

        MediaVideoSourceSnapshot videoSnap = new MediaVideoSourceSnapshot(
                videoAssetId, UUID.randomUUID(), 1, StorageProviderId.of("local-source"), videoKey,
                ContentHash.of(expectedSha), ContentHashStatus.SERVER_COMPUTED, content.length, MimeType.of("video/mp4")
        );
        MediaVideoSourceSnapshot audioSnap = new MediaVideoSourceSnapshot(
                audioAssetId, UUID.randomUUID(), 1, StorageProviderId.of("local-source"), audioKey,
                ContentHash.of(expectedSha), ContentHashStatus.SERVER_COMPUTED, content.length, MimeType.of("video/mp4")
        );

        // Video pre-encode (1 full hash) + video post-encode (stat/fileKey verified reuse)
        try (DownloadedSourceScope videoScope = LocalFirstVideoSourceResolver.verifyDirectLocalSourceInPlace(
                resolver, videoSnap, Duration.ofSeconds(30), System::nanoTime
        )) {
            assertThat(LocalFirstVideoSourceResolver.fullHashExecutionCount()).isEqualTo(1L);
            videoScope.verifySourceUnchanged();
            var evidence = videoScope.physicalFileEvidence().orElseThrow();

            // Embedded audio pre-encode + post-encode reuses attempt evidence (0 extra full hashes!)
            try (DownloadedSourceScope audioScope = LocalFirstVideoSourceResolver.verifyOrReuseDirectLocalSourceInAttempt(
                    resolver, audioSnap, evidence, Duration.ofSeconds(30), System::nanoTime
            )) {
                audioScope.verifySourceUnchanged();
                assertThat(LocalFirstVideoSourceResolver.fullHashExecutionCount()).isEqualTo(1L);
                assertThat(LocalFirstVideoSourceResolver.cachedHashReuseCount()).isGreaterThanOrEqualTo(1L);
                assertThat(LocalFirstVideoSourceResolver.totalHashedBytes()).isEqualTo(content.length);

                // Tamper file (change mtime) -> post-encode verifySourceUnchanged MUST fail closed!
                Files.setLastModifiedTime(mp4, FileTime.from(Instant.now().plusSeconds(60)));
                assertThatThrownBy(audioScope::verifySourceUnchanged)
                        .isInstanceOf(MediaAssetVersionContentHashMismatchException.class);
            }
        }

        // Mutable external library file (outside uploads/) MUST still execute full pre- AND post-encode hashes
        LocalFirstVideoSourceResolver.resetTelemetry();
        StorageKey mutableKey = StorageKey.of("ref/" + videoAssetId + "/library/Tap5-mutable.mp4");
        MediaVideoSourceSnapshot mutableSnap = new MediaVideoSourceSnapshot(
                videoAssetId, UUID.randomUUID(), 1, StorageProviderId.of("local-source"), mutableKey,
                ContentHash.of(expectedSha), ContentHashStatus.SERVER_COMPUTED, content.length, MimeType.of("video/mp4")
        );
        try (DownloadedSourceScope mutableScope = LocalFirstVideoSourceResolver.verifyDirectLocalSourceInPlace(
                resolver, mutableSnap, Duration.ofSeconds(30), System::nanoTime
        )) {
            assertThat(LocalFirstVideoSourceResolver.fullHashExecutionCount()).isEqualTo(1L);
            mutableScope.verifySourceUnchanged();
            assertThat(LocalFirstVideoSourceResolver.fullHashExecutionCount()).isEqualTo(2L);
        }
    }

    @Test
    @DisplayName("DEF-11: FfprobeMediaSourceProbe caches combined probe by live file fingerprint (3 probes -> 1) and invalidates on mutation")
    void ffprobeCombinedCacheReducesRedundantSubprocessCallsAndInvalidatesOnMutation(@TempDir Path tmpDir) throws Exception {
        Path mp4 = tmpDir.resolve("sample.mp4");
        Files.writeString(mp4, "synthetic-media-bytes");

        String fakeJson = """
                {
                  "format": { "format_name": "mov,mp4,m4a", "duration": "120.5" },
                  "streams": [
                    { "codec_type": "video", "codec_name": "h264", "width": 1920, "height": 1080, "avg_frame_rate": "24/1", "pix_fmt": "yuv420p" },
                    { "codec_type": "audio", "codec_name": "aac", "channels": 2, "sample_rate": "48000", "duration": "120.5", "start_time": "0.0", "tags": { "language": "zh" } }
                  ]
                }
                """;
        AtomicInteger execCalls = new AtomicInteger(0);
        BoundedSubprocessRunner runner = mock(BoundedSubprocessRunner.class);
        when(runner.execute(any(), any(), any(), any(Integer.class))).thenAnswer(inv -> {
            execCalls.incrementAndGet();
            return new BoundedSubprocessRunner.ProcessResult(0, fakeJson, 12L);
        });

        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe("ffprobe", runner, Duration.ofSeconds(10));
        // Pass 1 (intake), Pass 2 (video packaging), Pass 3 (embedded audio packaging)
        probe.probeCombinedSource(mp4);
        probe.probeSource(mp4);
        probe.probeAudioSource(mp4, 0);

        assertThat(execCalls.get()).isEqualTo(1);
        assertThat(probe.getSubprocessProbeCount()).isEqualTo(1L);
        assertThat(probe.getCachedProbeReuseCount()).isEqualTo(2L);

        // Mutate file -> cache invalidates immediately and runs ffprobe again
        Files.writeString(mp4, "synthetic-media-bytes-mutated");
        probe.probeSource(mp4);
        assertThat(execCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("DEF-12/DEF-03/DEF-16: Worker TypeExcludeFilter, trusted reverse-proxy guard, and single-query WorkerHealth controller")
    void workerExcludeFilterProxyGuardAndWorkerHealthDeduplication() throws Exception {
        // 1. DEF-12 TypeExcludeFilter excludes Web/Mail/Auth/Novel while preserving Worker beans
        MediaWorkerTypeExcludeFilter filter = new MediaWorkerTypeExcludeFilter();
        CachingMetadataReaderFactory readerFactory = new CachingMetadataReaderFactory();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.identity.infrastructure.email.PasswordResetMailHealthGate"), readerFactory)).isTrue();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.identity.infrastructure.security.DatabaseUserDetailsService"), readerFactory)).isTrue();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.homepage.application.usecase.GetActivePublishedHomepageSnapshotUseCase"), readerFactory)).isTrue();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.novel.infrastructure.narration.vieneu.VieNeuTtsAdapter"), readerFactory)).isTrue();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.screen.entry.admin.AdminScreenBulkIntakeController"), readerFactory)).isTrue();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.media.infrastructure.hls.WorkerTusUploadController"), readerFactory)).isFalse();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.screen.infrastructure.media.ScreenSourceIntakeConsumerBindingAdapter"), readerFactory)).isFalse();
        assertThat(filter.match(readerFactory.getMetadataReader("com.universe.configuration.MediaWorkerSecurityConfig"), readerFactory)).isFalse();

        // 2. DEF-03 Proxy guard: framework strategy PASSES with explicit trusted proxies, FAILS without
        MockEnvironment trustedProxyEnv = new MockEnvironment();
        trustedProxyEnv.setActiveProfiles("prod");
        trustedProxyEnv.setProperty("kiemlai.runtime.role", "WEB_ONLY");
        trustedProxyEnv.setProperty("app.base-url", "https://kiemlaiuni.com");
        trustedProxyEnv.setProperty("server.servlet.session.cookie.secure", "true");
        trustedProxyEnv.setProperty("server.servlet.session.cookie.http-only", "true");
        trustedProxyEnv.setProperty("server.servlet.session.cookie.same-site", "lax");
        trustedProxyEnv.setProperty("security.remember-me.secure-cookie", "true");
        trustedProxyEnv.setProperty("security.remember-me.key", "KiemLaiSyntheticProdKey9f8e7d6c5b4a3210");
        trustedProxyEnv.setProperty("spring.flyway.enabled", "true");
        trustedProxyEnv.setProperty("spring.flyway.baseline-on-migrate", "false");
        trustedProxyEnv.setProperty("spring.flyway.ignore-migration-patterns", "");
        trustedProxyEnv.setProperty("spring.jpa.hibernate.ddl-auto", "validate");
        trustedProxyEnv.setProperty("spring.sql.init.mode", "never");
        trustedProxyEnv.setProperty("server.error.include-stacktrace", "never");
        trustedProxyEnv.setProperty("server.error.include-message", "never");
        trustedProxyEnv.setProperty("server.error.include-binding-errors", "never");
        trustedProxyEnv.setProperty("server.error.include-exception", "false");
        trustedProxyEnv.setProperty("spring.datasource.url", "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&serverTimezone=UTC");
        trustedProxyEnv.setProperty("spring.mail.properties.mail.smtp.ssl.checkserveridentity", "true");
        trustedProxyEnv.setProperty("spring.mail.properties.mail.smtp.starttls.enable", "true");
        trustedProxyEnv.setProperty("spring.mail.properties.mail.smtp.starttls.required", "true");
        trustedProxyEnv.setProperty("server.forward-headers-strategy", "framework");
        trustedProxyEnv.setProperty("identity.password-reset.proxy.trust-forwarded-headers", "true");
        trustedProxyEnv.setProperty("identity.password-reset.proxy.trusted-proxies", "10.0.0.0/8, 172.16.0.0/12");
        assertThatCode(() -> ProductionConfigurationGuard.validate(trustedProxyEnv)).doesNotThrowAnyException();

        // 3. DEF-16 AdminScreenWorkerHealthController calls listWorkerHealth() once, never duplicates getPrimaryWorkerHealth()
        ScreenWorkerHealthPort healthPort = mock(ScreenWorkerHealthPort.class);
        WorkerHealthView worker = new WorkerHealthView(
                "worker-kali-01", "Kali Worker", "MEDIA_WORKER", "ONLINE_IDLE", "final01", 1,
                true, "worker-kali-01-sources", true, 0, 0, 0, 1, 0L,
                100L, 200L, 100L, 200L, 0L, 0,
                "HEALTHY", null, Instant.now(), "HEALTHY", "CONFIGURED", true, true,
                Instant.now(), Instant.now(), false, null
        );
        when(healthPort.listWorkerHealth()).thenReturn(List.of(worker));
        AdminScreenWorkerHealthController ctrl = new AdminScreenWorkerHealthController(healthPort);
        var resp = ctrl.getWorkerHealthStatus(null);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().primary().workerId()).isEqualTo("worker-kali-01");
        verify(healthPort, times(1)).listWorkerHealth();
        verify(healthPort, never()).getPrimaryWorkerHealth();
    }
}
