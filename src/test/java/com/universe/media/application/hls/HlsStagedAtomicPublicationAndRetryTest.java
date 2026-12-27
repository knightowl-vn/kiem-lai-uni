package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.AudioBindingHistoryRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackPackagingTarget;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackReferenceAssessment;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLadderPlanner.AudioPackagingPlan;
import com.universe.media.infrastructure.hls.HlsLadderPlanner.HlsPackagingPlan;
import com.universe.media.infrastructure.hls.HlsLadderPlanner.ProbedVideoSource;
import com.universe.media.infrastructure.hls.HlsLadderPlanner.VideoTierSpec;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-VIDEO-OPTIMIZATION05B-FIX02 TDD Regression Suite:
 * Reproduces AUDIT01 Blocker #1 (EXPLICIT_DELIVERY_RECOVERY Stage-1-before-Stage-2 activation
 * zero-audio 404 window + unrecoverable retry dead-end + duplicate 4K encode) and Finding #2
 * (INITIAL_OR_FULL premature READY exposure before audio ready).
 */
@DisplayName("MS08-VIDEO-OPTIMIZATION05B-FIX02 Staged Atomic Publication & Retry Tests")
class HlsStagedAtomicPublicationAndRetryTest {

    private static final Instant T0 = Instant.parse("2026-12-25T12:00:00Z");
    private static final ContentHash VIDEO_SHA = ContentHash.of("1".repeat(64));
    private static final ContentHash AUDIO_SHA = ContentHash.of("2".repeat(64));

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Cases A, B, D, E, I, J: EXPLICIT_DELIVERY_RECOVERY keeps legacy package READY during Stage 2 transient failure and retry reuses verified 4K with ZERO duplicate encode")
    void explicitDeliveryRecoveryKeepsLegacyPlayableOnStage2FailureAndReusesVerified4kOnRetry() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        assertThat(h.composePublicPlaybackMaster())
                .as("Legacy playback must be playable before recovery")
                .isPresent();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-4k-only-1"
        );

        // Attempt 1: Stage 1 video succeeds, Stage 2 audio fails transiently (simulated R2 503)
        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());

        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.packages.get(h.legacyVideoPkgId).status())
                .as("Legacy video package MUST remain READY when Stage 2 audio fails")
                .isEqualTo("READY");
        assertThat(h.packages.get(h.legacyAudioPkgId).status())
                .as("Legacy audio package MUST remain READY when Stage 2 audio fails")
                .isEqualTo("READY");
        assertThat(h.composePublicPlaybackMaster())
                .as("Concurrent viewer playback MUST still succeed on legacy package after Stage 2 failure (no 404 window)")
                .isPresent();

        // Attempt 2 (retry): MUST reuse verified 4K candidate with ZERO duplicate 4K encode!
        int videoPutsBeforeRetry = h.videoRenditionPutCount.get();
        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());

        assertThat(out2.status())
                .as("Retry after Stage 2 failure MUST succeed cleanly without StalePackagingLeaseException dead-end; out=" + out2)
                .isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.videoEncodeInvocations.get())
                .as("Verified 4K candidate MUST be reused on retry with ZERO duplicate 4K FFmpeg encode")
                .isEqualTo(1);
        assertThat(h.videoRenditionPutCount.get())
                .as("Verified 4K rendition objects MUST NOT be re-uploaded on retry")
                .isEqualTo(videoPutsBeforeRetry);
        assertThat(h.copyCount.get()).isZero();

        assertThat(h.packages.get(h.legacyVideoPkgId).status()).isEqualTo("SUPERSEDED");
        assertThat(h.packages.get(h.legacyAudioPkgId).status()).isEqualTo("SUPERSEDED");
        TrackPackageRecord activeVideo = h.findReadyVideo().orElseThrow();
        assertThat(activeVideo.id()).isNotEqualTo(h.legacyVideoPkgId);
        assertThat(activeVideo.effectiveStorageLayout()).isEqualTo(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
        assertThat(activeVideo.encodingProfile()).isEqualTo("efficient-h264-v1");
        assertThat(activeVideo.segmentDurationSeconds()).isEqualTo(8);
        TrackPackageRecord activeAudio = h.findReadyPublicAudio().orElseThrow();
        assertThat(activeAudio.targetVideoPackageId()).isEqualTo(activeVideo.id());
        assertThat(h.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        assertThat(h.composePublicPlaybackMaster())
                .as("Playback after atomic cutover MUST serve new immutable video + new verified audio")
                .isPresent()
                .get()
                .asString()
                .contains(activeAudio.entryManifestKey());
    }

    @Test
    @DisplayName("Case C: INITIAL_OR_FULL keeps episode unavailable until required audio is verified and activates atomically")
    void initialOrFullDoesNotExposeReadyVideoBeforeAudioIsVerified() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedFreshDraftEpisodeWithoutPackages();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.INITIAL_OR_FULL,
                "2160p",
                null,
                null,
                "init-4k-only-1"
        );

        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());

        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.findReadyVideo())
                .as("INITIAL_OR_FULL MUST NOT expose a READY VIDEO_ONLY package before required audio is ready")
                .isEmpty();
        assertThat(h.composePublicPlaybackMaster()).isEmpty();

        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());

        assertThat(out2.status())
                .as("INITIAL_OR_FULL retry out=" + out2)
                .isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.findReadyVideo()).isPresent();
        assertThat(h.findReadyPublicAudio()).isPresent();
        assertThat(h.composePublicPlaybackMaster()).isPresent();
    }

    @Test
    @DisplayName("Cases F & G: Worker restart & lease reclaim adopts verified 4K candidate, rotates reservation token, and fences stale worker against activation or abandonment")
    void workerRestartAndLeaseReclaimAdoptsCandidateAndFencesStaleWorker() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-reclaim-1"
        );

        // Worker-1 (g1) stages verified 4K, then fails transiently in Stage 2 (simulating worker crash / R2 outage)
        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        assertThat(lease1.leaseGeneration()).isEqualTo(1L);
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());
        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);

        TrackPackageRecord stagedVideoAfterAttempt1 = h.packages.values().stream()
                .filter(p -> p.packageMode() == HlsPackageMode.VIDEO_ONLY && "PROCESSING".equals(p.status()))
                .findFirst().orElseThrow();
        String staleTokenG1 = IncrementalHlsRenditionCoordinator.buildJobLeaseReservationToken(jobId, 1L);
        assertThat(h.refs).anyMatch(r -> stagedVideoAfterAttempt1.id().equals(r.packageId())
                && r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                && staleTokenG1.equals(r.reservationToken()));

        // Worker-2 (g2) reclaims lease, produces fresh remote verification receipt, and adopts verified candidate (token g1 -> g2)
        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-2");
        assertThat(lease2.leaseGeneration()).isEqualTo(2L);
        String freshTokenG2 = IncrementalHlsRenditionCoordinator.buildJobLeaseReservationToken(jobId, 2L);
        UUID r4kAdoptId = h.refs.stream()
                .filter(r -> stagedVideoAfterAttempt1.id().equals(r.packageId()))
                .findFirst().orElseThrow().renditionId();
        var adoptReceipt = h.remoteVerifier.produceReceipt(h.renditions.get(r4kAdoptId), false, () -> false);
        assertThat(adoptReceipt.isVerified()).isTrue();
        TrackPackageRecord adopted = h.publicationUseCase.adoptVerifiedCandidateVideoPackageForLease(
                h.videoAssetId, jobId, lease2.packageId(), "worker-2", 2L, h.videoVerId, 1,
                stagedVideoAfterAttempt1.id(), staleTokenG1, freshTokenG2, Map.of(r4kAdoptId, adoptReceipt.receipt()), List.of()
        );
        assertThat(adopted.id()).isEqualTo(stagedVideoAfterAttempt1.id());
        assertThat(h.refs).anyMatch(r -> stagedVideoAfterAttempt1.id().equals(r.packageId())
                && freshTokenG2.equals(r.reservationToken()));

        // Case G1: Stale worker-1 (g1) tries to abandon/release worker-2's candidate -> MUST throw IllegalStateException!
        assertThatThrownBy(() -> h.publicationUseCase.releaseFailedCandidateAttempt(
                h.videoAssetId, stagedVideoAfterAttempt1.id(), staleTokenG1, "stale-worker-1-cleanup"
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Stale publication attempt");
        assertThat(h.packages.get(stagedVideoAfterAttempt1.id()).status())
                .as("Stale worker MUST NOT abandon candidate adopted by g2")
                .isEqualTo("PROCESSING");
        assertThat(h.refs).anyMatch(r -> stagedVideoAfterAttempt1.id().equals(r.packageId())
                && freshTokenG2.equals(r.reservationToken()));

        // Case G2: Stale worker-1 (g1) tries to activate with stale leaseGeneration=1 -> MUST throw StalePackagingLeaseException!
        UUID r4kId = h.refs.stream()
                .filter(r -> stagedVideoAfterAttempt1.id().equals(r.packageId()))
                .findFirst().orElseThrow().renditionId();
        assertThatThrownBy(() -> h.publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                h.videoAssetId, jobId, lease1.packageId(), "worker-1", 1L, h.videoVerId, 1,
                h.legacyVideoPkgId, 1L, stagedVideoAfterAttempt1.id(), stagedVideoAfterAttempt1,
                List.of(new RenditionAttachmentSpec(r4kId, 0)), Map.of(), staleTokenG1,
                List.of(), List.of()
        )).isInstanceOf(StalePackagingLeaseException.class);

        // Worker-2 completes processing cleanly with ZERO duplicate 4K encode!
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-2", h.liveGuard());
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.findReadyVideo().orElseThrow().id()).isEqualTo(stagedVideoAfterAttempt1.id());
    }

    @Test
    @DisplayName("Case K: Cancellation before atomic activation abandons staged PROCESSING video+audio candidates, releases IN_PROGRESS_PUBLICATION refs, and preserves legacy READY playback")
    void cancellationBeforeActivationReleasesRefsAndPreservesLegacyReady() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-cancel-1"
        );

        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        assertThat(h.processor.process(lease1, "worker-1", h.liveGuard()).status())
                .isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);

        TrackPackageRecord stagedVideo = h.packages.values().stream()
                .filter(p -> p.packageMode() == HlsPackageMode.VIDEO_ONLY && "PROCESSING".equals(p.status()))
                .findFirst().orElseThrow();
        assertThat(h.refs).anyMatch(r -> stagedVideo.id().equals(r.packageId())
                && r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);

        // Cancel job via production MediaHlsIncrementalRenditionContractService.cancelActiveIncrementalJob!
        boolean cancelled = h.incrementalContractService.cancelActiveIncrementalJob(h.videoAssetId, jobId, "owner cancelled");
        assertThat(cancelled).isTrue();
        assertThat(h.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(h.packages.get(stagedVideo.id()).status())
                .as("Staged PROCESSING video candidate MUST transition to ABANDONED on cancel")
                .isEqualTo("ABANDONED");
        assertThat(h.refs).noneMatch(r -> stagedVideo.id().equals(r.packageId()))
                .as("IN_PROGRESS_PUBLICATION refs MUST be released on cancel so abandoned rendition is not leaked forever");
        assertThat(h.packages.get(h.legacyVideoPkgId).status()).isEqualTo("READY");
        assertThat(h.packages.get(h.legacyAudioPkgId).status()).isEqualTo("READY");
        assertThat(h.composePublicPlaybackMaster()).isPresent();
    }

    @Test
    @DisplayName("Case L: Missing remote objects in staged 4K candidate fail closed without silent reuse and trigger safe clean rebuild")
    void missingCandidateRemoteObjectsFailClosedWithoutSilentReuse() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-missing-obj-1"
        );

        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        assertThat(h.processor.process(lease1, "worker-1", h.liveGuard()).status())
                .isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);

        TrackPackageRecord stagedVideo1 = h.packages.values().stream()
                .filter(p -> p.packageMode() == HlsPackageMode.VIDEO_ONLY && "PROCESSING".equals(p.status()))
                .findFirst().orElseThrow();

        // Simulate accidental R2 deletion of staged rendition segment before retry!
        List<String> keysToDelete = h.remoteObjects.keySet().stream()
                .filter(k -> k.endsWith("seg_00001.m4s"))
                .toList();
        assertThat(keysToDelete).isNotEmpty();
        keysToDelete.forEach(h.remoteObjects::remove);

        // Retry MUST fail closed: detect missing remote object, refuse silent reuse AND refuse silent full re-encode,
        // mark rendition MISSING_UNVERIFIED, abandon broken candidate, and keep legacy READY package intact!
        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());
        assertThat(out2.status())
                .as("Missing remote candidate object MUST fail closed without silent reuse or silent re-encode")
                .isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);
        assertThat(h.videoEncodeInvocations.get())
                .as("Fail-closed missing-object detection MUST NOT silently re-encode 4K")
                .isEqualTo(1);
        assertThat(h.packages.get(stagedVideo1.id()).status()).isEqualTo("ABANDONED");
        assertThat(h.renditions.values()).anyMatch(r -> r.getStatus() == com.universe.media.domain.HlsVideoRenditionStatus.MISSING_UNVERIFIED);
        assertThat(h.packages.get(h.legacyVideoPkgId).status()).isEqualTo("READY");
        assertThat(h.packages.get(h.legacyAudioPkgId).status()).isEqualTo("READY");
        assertThat(h.composePublicPlaybackMaster()).isPresent();
    }

    @Test
    @DisplayName("Case M: Concurrent active video package version drift rejects stale atomic activation without superseding newer READY package")
    void activePackageVersionDriftRejectsStaleActivation() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-drift-1"
        );

        h.failNextAudioUploads.set(1);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        assertThat(h.processor.process(lease1, "worker-1", h.liveGuard()).status())
                .isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);

        // Simulate concurrent active package replacement (version bumped from 1L -> 2L)
        TrackPackageRecord curLeg = h.packages.get(h.legacyVideoPkgId);
        h.packages.put(h.legacyVideoPkgId, new TrackPackageRecord(
                curLeg.id(), curLeg.assetId(), curLeg.sourceVersionId(), curLeg.sourceVersionNumber(),
                curLeg.packageUuid(), curLeg.packageMode(), curLeg.destination(), curLeg.storageProviderId(),
                curLeg.storageBucketName(), curLeg.basePrefix(), curLeg.entryManifestKey(), curLeg.entryManifestSha256(),
                curLeg.targetVideoPackageId(), curLeg.segmentDurationSeconds(), curLeg.durationSeconds(),
                curLeg.sampleRateHz(), curLeg.channels(), curLeg.renditionsJson(), curLeg.artifactsManifestJson(),
                curLeg.totalSizeBytes(), curLeg.objectCount(), curLeg.status(), curLeg.createdAt(),
                curLeg.verifiedAt(), curLeg.readyAt(), curLeg.encodingProfile(), curLeg.effectiveX264Preset(),
                curLeg.storageLayout(), 2L
        ));

        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.STALE_OR_CANCELLED);
        assertThat(h.packages.get(h.legacyVideoPkgId).status())
                .as("Concurrently modified READY package MUST NOT be superseded by stale activation")
                .isEqualTo("READY");
    }

    @Test
    @DisplayName("Case N: Multiple required PUBLIC + optional PRIVATE audio tracks stage independently, reuse verified PUBLIC audio on retry, and activate atomically preserving PRIVATE_HLS isolation")
    void multiplePublicAndPrivateAudioTracksStageAndActivateAtomically() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();
        h.enableOptionalPrivateAudioTrack();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-multi-audio-1"
        );

        // Fail the 2nd audio upload (the PRIVATE optional audio track) after PUBLIC audio succeeds!
        h.failSpecificAudioUploadCall.set(2);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());
        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.audioEncodeInvocations.get()).isEqualTo(2);
        assertThat(h.packages.get(h.legacyVideoPkgId).status()).isEqualTo("READY");

        // Attempt 2: 4K video AND already-verified staged PUBLIC audio are BOTH reused! Only PRIVATE audio runs!
        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.audioEncodeInvocations.get())
                .as("Verified staged PUBLIC audio MUST be reused on retry (total audio encodes = 2 + 1 = 3, not 4)")
                .isEqualTo(3);

        TrackPackageRecord activeVideo = h.findReadyVideo().orElseThrow();
        TrackPackageRecord activePubAud = h.findReadyPublicAudio().orElseThrow();
        TrackPackageRecord activePrivAud = h.findReadyPrivateAudio().orElseThrow();
        assertThat(activePubAud.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
        assertThat(activePubAud.targetVideoPackageId()).isEqualTo(activeVideo.id());
        assertThat(activePrivAud.destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
        assertThat(activePrivAud.targetVideoPackageId()).isEqualTo(activeVideo.id());
    }

    @Test
    @DisplayName("Cases O & P: 4K recovery followed by zero-copy 1080p incremental addition, compatible audio rebinding, protected rollback, and deletion reservation safety")
    void recoveryThenZeroCopy1080pAdditionAndProtectedRollback() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        // Step 1: 4K-only EXPLICIT_DELIVERY_RECOVERY
        UUID recoveryJobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-4k-then-add-1080"
        );
        ClaimedVideoPackagingLease recLease = h.claimJob(recoveryJobId, "worker-1");
        assertThat(h.processor.process(recLease, "worker-1", h.liveGuard()).status())
                .isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);

        TrackPackageRecord p1 = h.findReadyVideo().orElseThrow();
        TrackPackageRecord a1 = h.findReadyPublicAudio().orElseThrow();
        assertThat(p1.effectiveStorageLayout()).isEqualTo(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        int putsAfter4k = h.videoRenditionPutCount.get();

        // Step 2: Enqueue INCREMENTAL_ADD_RENDITIONS for 1080p (target = 2160p + 1080p)
        UUID r4kForReuseId = h.refs.stream().filter(r -> p1.id().equals(r.packageId())).findFirst().orElseThrow().renditionId();
        HlsIncrementalJobIntent incIntent = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"),
                Map.of("2160p", r4kForReuseId), List.of("1080p"),
                "inc-add-1080-tok"
        );
        UUID addJobId = h.enqueueJobWithIntentJson(
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS,
                "2160p,1080p",
                p1.id(),
                p1.persistenceVersion(),
                incIntent.toCanonicalJson(),
                "add-1080-idemp-1"
        );

        int audioEncodesBeforeAdd = h.audioEncodeInvocations.get();
        ClaimedVideoPackagingLease addLease = h.claimJob(addJobId, "worker-1");
        HlsPackagingAttemptOutcome addOut = h.processor.process(addLease, "worker-1", h.liveGuard());
        assertThat(addOut.status())
                .as("ADD_MISSING_RENDITIONS 1080p out=" + addOut)
                .isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);

        // Zero-copy invariants: 4K NOT re-encoded, ONLY 1080p encoded & uploaded, compatible 8s audio REBOUND (0 audio encodes)!
        assertThat(h.encodedTiersHistory).containsExactly(List.of("2160p"), List.of("1080p"));
        assertThat(h.copyCount.get()).isZero();
        assertThat(h.videoRenditionPutCount.get()).isEqualTo(putsAfter4k + 4); // init + 2 segs + playlist for 1080p only
        assertThat(h.audioEncodeInvocations.get()).isEqualTo(audioEncodesBeforeAdd);

        TrackPackageRecord p2 = h.findReadyVideo().orElseThrow();
        assertThat(p2.id()).isNotEqualTo(p1.id());
        assertThat(h.packages.get(p1.id()).status()).isEqualTo("SUPERSEDED");
        assertThat(h.packages.get(a1.id()).targetVideoPackageId()).isEqualTo(p2.id());
        assertThat(h.audioBindingHistory).anyMatch(b -> b.fromVideoPackageId().equals(p1.id())
                && b.toVideoPackageId().equals(p2.id())
                && "INCREMENTAL_ACTIVATION".equals(b.transitionType()));

        // Case P: Deletion reservation MUST reject deleting shared 4K rendition while referenced!
        UUID r4kId = h.refs.stream().filter(r -> p1.id().equals(r.packageId())).findFirst().orElseThrow().renditionId();
        assertThatThrownBy(() -> h.ownershipService.reserveUnreferencedRenditionForDeletion(
                h.videoAssetId, r4kId, "test-purge-fence-1", Duration.ofMinutes(5)
        )).as("Shared 4K rendition referenced by ACTIVE P2 and ROLLBACK_RETAINED P1 MUST NOT be reserved for deletion")
                .isInstanceOf(IllegalStateException.class);

        // Protected rollback P2 -> P1 restores P1 and rebinds audio back to P1 with ZERO FFmpeg and ZERO PUT/COPY!
        int videoEncodesBeforeRollback = h.videoEncodeInvocations.get();
        int putsBeforeRollback = h.videoRenditionPutCount.get();
        RollbackHlsVideoPackageUseCase.RollbackResult rb = h.rollbackUseCase.execute(
                h.videoAssetId, p1.id(), p2.id()
        );
        assertThat(rb.restoredActiveVideoPackage().id()).isEqualTo(p1.id());
        assertThat(h.packages.get(p1.id()).status()).isEqualTo("READY");
        assertThat(h.packages.get(p2.id()).status()).isEqualTo("SUPERSEDED");
        assertThat(h.packages.get(a1.id()).targetVideoPackageId()).isEqualTo(p1.id());
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(videoEncodesBeforeRollback);
        assertThat(h.videoRenditionPutCount.get()).isEqualTo(putsBeforeRollback);
        assertThat(h.copyCount.get()).isZero();
    }

    @Test
    @DisplayName("Case H: Activation failure rolls back without marking job SUCCEEDED and preserves staged candidates for clean retry")
    void activationFailureLeavesJobUnsucceededAndAllowsRetry() throws Exception {
        Harness h = new Harness(tempDir);
        h.seedLegacyPublishedEpisodeWithHealthyAudio();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                "2160p",
                h.legacyVideoPkgId,
                1L,
                "recover-act-fail-1"
        );

        // Inject deterministic failure at audio activation inside atomic cutover
        h.failNextAudioActivation.set(true);
        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());
        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(h.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(h.packages.get(h.legacyVideoPkgId).status()).isEqualTo("READY");
        assertThat(h.packages.get(h.legacyAudioPkgId).status()).isEqualTo("READY");

        // Retry succeeds with ZERO duplicate 4K encode and ZERO duplicate audio encode!
        ClaimedVideoPackagingLease lease2 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out2 = h.processor.process(lease2, "worker-1", h.liveGuard());
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.videoEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.audioEncodeInvocations.get()).isEqualTo(1);
        assertThat(h.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("Case Q: Canonical immutable pipeline stays active even when legacy flag input is false (Gen 2 writer retired)")
    void canonicalImmutablePipelineRemainsActiveWithoutLegacyFallback() throws Exception {
        Harness h = new Harness(tempDir, false);
        h.seedFreshDraftEpisodeWithoutPackages();

        UUID jobId = h.enqueueJob(
                HlsPackagingJobIntent.INITIAL_OR_FULL,
                "2160p",
                null,
                null,
                "canonical-no-legacy-fallback-1"
        );

        ClaimedVideoPackagingLease lease1 = h.claimJob(jobId, "worker-1");
        HlsPackagingAttemptOutcome out1 = h.processor.process(lease1, "worker-1", h.liveGuard());
        assertThat(out1.status())
                .as("Canonical immutable path out=" + out1)
                .isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(h.renditions).isNotEmpty();
        assertThat(h.findReadyVideo().orElseThrow().effectiveStorageLayout())
                .isEqualTo(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
    }

    // -------------------------------------------------------------------------
    // Production-wired in-memory harness
    // -------------------------------------------------------------------------
    private static final class Harness {
        final Path workDir;
        final UUID entryId = UUID.randomUUID();
        final UUID videoAssetId = UUID.randomUUID();
        final UUID videoVerId = UUID.randomUUID();
        final UUID publicAudioAssetId = UUID.randomUUID();
        final UUID publicAudioVerId = UUID.randomUUID();
        final UUID publicTrackId = UUID.randomUUID();
        final UUID privateAudioAssetId = UUID.randomUUID();
        final UUID privateAudioVerId = UUID.randomUUID();
        boolean privateAudioEnabled = false;

        UUID legacyVideoPkgId;
        UUID legacyAudioPkgId;

        final AtomicReference<Instant> clock = new AtomicReference<>(T0);
        final AtomicInteger videoEncodeInvocations = new AtomicInteger(0);
        final AtomicInteger audioEncodeInvocations = new AtomicInteger(0);
        final AtomicInteger videoRenditionPutCount = new AtomicInteger(0);
        final AtomicInteger copyCount = new AtomicInteger(0);
        final AtomicInteger failNextAudioUploads = new AtomicInteger(0);
        final AtomicInteger failSpecificAudioUploadCall = new AtomicInteger(0);
        final AtomicInteger audioUploadCallCounter = new AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean failNextAudioActivation = new java.util.concurrent.atomic.AtomicBoolean(false);
        final List<List<String>> encodedTiersHistory = new ArrayList<>();
        final List<AudioBindingHistoryRecord> audioBindingHistory = new ArrayList<>();
        final AtomicReference<Path> lastEncodedVideoRoot = new AtomicReference<>();

        final Map<UUID, MediaAsset> assets = new LinkedHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new LinkedHashMap<>();
        final Map<UUID, MediaVideoHlsPackage> legacyAttemptPackages = new LinkedHashMap<>();
        final Map<UUID, TrackPackageRecord> packages = new LinkedHashMap<>();
        final Map<UUID, MediaHlsVideoRendition> renditions = new LinkedHashMap<>();
        final List<MediaHlsPackageRenditionRef> refs = new ArrayList<>();
        final Map<String, byte[]> remoteObjects = new ConcurrentHashMap<>();
        final AtomicReference<Path> lastEncodedAudioRoot = new AtomicReference<>();

        final MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        final MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        final MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        final MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        final MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        final HlsDualDestinationStoragePort storagePort = mock(HlsDualDestinationStoragePort.class);
        final LocalFfmpegHlsPackagingEngine engine = mock(LocalFfmpegHlsPackagingEngine.class);
        final FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);

        final HlsRenditionOwnershipService ownershipService;
        final HlsRenditionRemoteVerificationService remoteVerifier;
        final CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
        final HlsPackagingRetentionPolicy retentionPolicy;
        final FailMediaVideoPackagingJobUseCase failJobUseCase;
        final CancelOrSupersedeMediaVideoPackagingUseCase cancelUseCase;
        final RollbackHlsVideoPackageUseCase rollbackUseCase;
        final MediaHlsIncrementalRenditionContractService incrementalContractService;
        final IncrementalHlsRenditionCoordinator incrementalCoordinator;
        final HybridHlsAudioPackagingCoordinator audioCoordinator;
        final ProcessClaimedHybridHlsPackagingLeaseUseCase processor;
        final MediaHlsPlaybackContractService playbackService;

        Harness(Path workDir) throws Exception {
            this(workDir, true);
        }

        Harness(Path workDir, boolean incrementalEnabled) throws Exception {
            this.workDir = workDir;
            wireMocks();

            this.ownershipService = new HlsRenditionOwnershipService(assetRepo, trackPort, rndPort, clock::get);
            this.remoteVerifier = new HlsRenditionRemoteVerificationService(storagePort, clock::get);
            this.publicationUseCase = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                    assetRepo, null, jobRepo, legacyPkgRepo, trackPort, rndPort, ownershipService, remoteVerifier, clock::get
            );
            this.retentionPolicy = new HlsPackagingRetentionPolicy(
                    assetRepo, null, jobRepo, trackPort, clock::get
            );
            this.failJobUseCase = new FailMediaVideoPackagingJobUseCase(
                    assetRepo, jobRepo, legacyPkgRepo, clock::get
            );
            this.cancelUseCase = new CancelOrSupersedeMediaVideoPackagingUseCase(
                    assetRepo, jobRepo, legacyPkgRepo, trackPort, rndPort, clock::get
            );
            this.rollbackUseCase = new RollbackHlsVideoPackageUseCase(
                    assetRepo, jobRepo, trackPort, rndPort, ownershipService, remoteVerifier, clock::get, null
            );
            this.incrementalContractService = new MediaHlsIncrementalRenditionContractService(
                    assetRepo, mock(com.universe.media.application.ports.MediaAssetVersionRepositoryPort.class),
                    jobRepo, trackPort, rndPort,
                    new HlsRenditionStorageAccountingService(rndPort),
                    mock(HlsDeliveryAvailabilityAndRecoveryService.class),
                    rollbackUseCase, clock::get,
                    (org.springframework.transaction.PlatformTransactionManager) null,
                    incrementalEnabled, HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow"
            );
            this.incrementalCoordinator = new IncrementalHlsRenditionCoordinator(
                    engine, storagePort, trackPort, rndPort, remoteVerifier, publicationUseCase, clock::get, HlsStorageKeyFormat.V2
            );
            this.audioCoordinator = new HybridHlsAudioPackagingCoordinator(
                    engine, storagePort, trackPort
            );

            ResolveMediaVideoSourceSnapshotUseCase resolveVideo = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
            when(resolveVideo.resolve(any())).thenReturn(new MediaVideoSourceSnapshot(
                    videoAssetId, videoVerId, 1, StorageProviderId.of("local-source"),
                    StorageKey.of("local/ep1.mp4"), VIDEO_SHA, ContentHashStatus.SERVER_COMPUTED, 1024L, MimeType.of("video/mp4")
            ));
            ResolveMediaAudioSourceSnapshotUseCase resolveAudio = mock(ResolveMediaAudioSourceSnapshotUseCase.class);
            when(resolveAudio.resolveCurrentForDestination(publicAudioAssetId, HlsStorageDestination.PUBLIC_HLS))
                    .thenReturn(new MediaAudioSourceSnapshot(
                            publicAudioAssetId, publicAudioVerId, 1, MediaVisibility.PUBLIC,
                            StorageProviderId.of("local-source"), StorageKey.of("local/ep1-orig.m4a"),
                            AUDIO_SHA, ContentHashStatus.SERVER_COMPUTED, 512L, MimeType.of("audio/mp4")
                    ));
            when(resolveAudio.resolveCurrentForDestination(privateAudioAssetId, HlsStorageDestination.PRIVATE_HLS))
                    .thenReturn(new MediaAudioSourceSnapshot(
                            privateAudioAssetId, privateAudioVerId, 1, MediaVisibility.PRIVATE,
                            StorageProviderId.of("local-source"), StorageKey.of("local/ep1-dub.m4a"),
                            AUDIO_SHA, ContentHashStatus.SERVER_COMPUTED, 512L, MimeType.of("audio/mp4")
                    ));

            Path dummyVideo = Files.writeString(workDir.resolve("ep1.mp4"), "fake-mp4-data");
            Path dummyAudio = Files.writeString(workDir.resolve("ep1.m4a"), "fake-m4a-data");
            MediaVideoSourceDownloadPort videoDl = snapshot -> new SimpleScope(dummyVideo, snapshot, VIDEO_SHA);
            MediaAudioSourceDownloadPort audioDl = snapshot -> new SimpleScope(dummyAudio, snapshot.toDownloadMetadataSnapshot(), AUDIO_SHA);

            MediaHlsAudioTrackTargetProvider provider = new MediaHlsAudioTrackTargetProvider() {
                @Override
                public List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID vidId) {
                    if (!videoAssetId.equals(vidId)) return List.of();
                    List<AudioTrackPackagingTarget> out = new ArrayList<>();
                    out.add(new AudioTrackPackagingTarget(publicAudioAssetId, "PUBLIC", false));
                    if (privateAudioEnabled) {
                        out.add(new AudioTrackPackagingTarget(privateAudioAssetId, "PRIVATE", false));
                    }
                    return out;
                }

                @Override
                public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
                        UUID vidId, UUID jobId, String clientTag, UUID audioId, String accessMode
                ) {
                    boolean matches = videoAssetId.equals(vidId)
                            && (publicAudioAssetId.equals(audioId) || (privateAudioEnabled && privateAudioAssetId.equals(audioId)));
                    return new AudioTrackReferenceAssessment(matches, false, false);
                }

                @Override
                public CandidatePackagingFenceAssessment assessPackagingJobFence(UUID vidId, UUID jobId, String clientTag) {
                    return CandidatePackagingFenceAssessment.notCandidate();
                }
            };

            this.processor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                    resolveVideo, resolveAudio, videoDl, audioDl, audioCoordinator, trackPort,
                    List.of(provider), retentionPolicy, failJobUseCase,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket",
                    HlsPackagingArtifactLimits.defaults(), incrementalCoordinator
            );

            HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
            props.setEnabled(true);
            props.setPublicCdnBaseUrl("https://cdn.example.com");
            HlsPlaybackTokenService tokenService = mock(HlsPlaybackTokenService.class);
            this.playbackService = new MediaHlsPlaybackContractService(props, trackPort, tokenService);
        }

        private void wireMocks() throws Exception {
            when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));

            when(jobRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findActiveBySourceVersionIdForUpdate(any())).thenAnswer(inv -> {
                UUID svId = inv.getArgument(0);
                return jobs.values().stream()
                        .filter(j -> svId.equals(j.getSourceVersionId())
                                && (j.getStatus() == MediaVideoPackagingJobStatus.PENDING
                                || j.getStatus() == MediaVideoPackagingJobStatus.LEASED))
                        .findFirst();
            });
            when(jobRepo.save(any())).thenAnswer(inv -> {
                MediaVideoPackagingJob j = inv.getArgument(0);
                jobs.put(j.getId(), j);
                return j;
            });

            when(legacyPkgRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(legacyAttemptPackages.get(inv.getArgument(0))));
            when(legacyPkgRepo.save(any())).thenAnswer(inv -> {
                MediaVideoHlsPackage p = inv.getArgument(0);
                legacyAttemptPackages.put(p.getId(), p);
                return p;
            });

            when(trackPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(packages.get(inv.getArgument(0))));
            when(trackPort.findByAssetIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()))
                        .sorted(Comparator.comparing(p -> p.id().toString()))
                        .toList();
            });
            when(trackPort.findReadyPackage(any(), anyInt(), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                int ver = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()) && p.sourceVersionNumber() == ver
                                && p.packageMode() == mode && p.destination() == dest && "READY".equals(p.status()))
                        .findFirst();
            });
            when(trackPort.findReadyPackageForUpdate(any(), anyInt(), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                int ver = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()) && p.sourceVersionNumber() == ver
                                && p.packageMode() == mode && p.destination() == dest && "READY".equals(p.status()))
                        .findFirst();
            });
            when(trackPort.saveNewReadyPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.saveNewProcessingPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.sealVerifiedProcessingPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord state = inv.getArgument(1);
                TrackPackageRecord sealed = withStatus(state, "PROCESSING", state.targetVideoPackageId());
                packages.put(id, sealed);
                return sealed;
            });
            when(trackPort.findProcessingPackagesByAssetAndSourceVersion(any(), any(), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                UUID svId = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId())
                                && svId.equals(p.sourceVersionId())
                                && p.packageMode() == mode
                                && p.destination() == dest
                                && "PROCESSING".equals(p.status()))
                        .sorted(Comparator.comparing(TrackPackageRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                        .toList();
            });
            when(trackPort.activateProcessingPackageToReady(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord ready = inv.getArgument(1);
                if (ready.packageMode() == HlsPackageMode.AUDIO_ONLY && failNextAudioActivation.compareAndSet(true, false)) {
                    // Simulate DB TX rollback restoring prior READY packages and PROCESSING candidate video
                    if (legacyVideoPkgId != null && packages.containsKey(legacyVideoPkgId)) {
                        packages.put(legacyVideoPkgId, withStatus(packages.get(legacyVideoPkgId), "READY", null));
                    }
                    if (legacyAudioPkgId != null && packages.containsKey(legacyAudioPkgId)) {
                        packages.put(legacyAudioPkgId, withStatus(packages.get(legacyAudioPkgId), "READY", legacyVideoPkgId));
                    }
                    packages.entrySet().stream()
                            .filter(e -> !e.getKey().equals(legacyVideoPkgId)
                                    && e.getValue().packageMode() == HlsPackageMode.VIDEO_ONLY
                                    && "READY".equals(e.getValue().status()))
                            .toList()
                            .forEach(e -> {
                                packages.put(e.getKey(), withStatus(e.getValue(), "PROCESSING", null));
                                for (int i = 0; i < refs.size(); i++) {
                                    MediaHlsPackageRenditionRef r = refs.get(i);
                                    if (e.getKey().equals(r.packageId())) {
                                        UUID jid = jobs.keySet().iterator().next();
                                        long gen = jobs.get(jid).getLeaseGeneration();
                                        refs.set(i, new MediaHlsPackageRenditionRef(
                                                r.id(), r.packageId(), r.renditionId(), r.assetId(), r.sourceVersionId(),
                                                r.sourceVersionNumber(), r.qualityTier(), r.sortOrder(),
                                                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                                                IncrementalHlsRenditionCoordinator.buildJobLeaseReservationToken(jid, gen),
                                                r.createdAt()
                                        ));
                                    }
                                }
                            });
                    throw new RuntimeException("Simulated DB failure during atomic audio activation");
                }
                TrackPackageRecord activated = withStatus(ready, "READY", ready.targetVideoPackageId());
                packages.put(id, activated);
                return activated;
            });
            when(trackPort.restoreSupersededPackageToReady(any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                TrackPackageRecord restored = withStatus(cur, "READY", cur.targetVideoPackageId());
                packages.put(id, restored);
                return restored;
            });
            org.mockito.Mockito.doAnswer(inv -> {
                UUID audId = inv.getArgument(0);
                UUID fromVidId = inv.getArgument(1);
                UUID toVidId = inv.getArgument(2);
                String transType = inv.getArgument(3);
                UUID jid = inv.getArgument(4);
                Instant ts = inv.getArgument(5);
                TrackPackageRecord cur = packages.get(audId);
                packages.put(audId, withStatus(cur, cur.status(), toVidId));
                audioBindingHistory.add(new AudioBindingHistoryRecord(
                        UUID.randomUUID(), audId, fromVidId, toVidId, transType, jid, ts
                ));
                return null;
            }).when(trackPort).rebindAudioPackageTargetVideo(any(), any(), any(), any(), any(), any());
            when(trackPort.findAudioBindingHistoryByToVideoPackageId(any())).thenAnswer(inv -> {
                UUID toId = inv.getArgument(0);
                return audioBindingHistory.stream().filter(b -> toId.equals(b.toVideoPackageId())).toList();
            });
            org.mockito.Mockito.doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                if (cur != null) packages.put(id, withStatus(cur, "SUPERSEDED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markSupersededWithoutRemoteDelete(any(), any(), any());
            org.mockito.Mockito.doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                if (cur != null) packages.put(id, withStatus(cur, "ABANDONED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markAbandonedWithoutRemoteDelete(any(), any(), any(), any());
            when(trackPort.findReadyAudioPackagesTargetingVideoPackage(any())).thenAnswer(inv -> {
                UUID vidPkgId = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> "READY".equals(p.status()) && p.packageMode() == HlsPackageMode.AUDIO_ONLY
                                && vidPkgId.equals(p.targetVideoPackageId()))
                        .toList();
            });
            when(trackPort.findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID vidPkgId = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> "READY".equals(p.status()) && p.packageMode() == HlsPackageMode.AUDIO_ONLY
                                && vidPkgId.equals(p.targetVideoPackageId()))
                        .sorted(Comparator.comparing(p -> p.id().toString()))
                        .toList();
            });

            when(rndPort.save(any())).thenAnswer(inv -> {
                MediaHlsVideoRendition r = inv.getArgument(0);
                renditions.put(r.getId(), r);
                return r;
            });
            when(rndPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdsForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                List<UUID> ids = inv.getArgument(0);
                return ids.stream().map(renditions::get).filter(java.util.Objects::nonNull).toList();
            });
            when(rndPort.saveRef(any())).thenAnswer(inv -> {
                MediaHlsPackageRenditionRef r = inv.getArgument(0);
                refs.add(r);
                return r;
            });
            when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                return refs.stream().filter(r -> pid.equals(r.packageId()))
                        .sorted(Comparator.comparingInt(MediaHlsPackageRenditionRef::sortOrder)).toList();
            });
            when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                return refs.stream().filter(r -> pid.equals(r.packageId()))
                        .sorted(Comparator.comparingInt(MediaHlsPackageRenditionRef::sortOrder)).toList();
            });
            when(rndPort.updateRefRoleForPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                HlsPackageRenditionRefRole newRole = inv.getArgument(1);
                String newTok = inv.getArgument(2);
                int count = 0;
                for (int i = 0; i < refs.size(); i++) {
                    MediaHlsPackageRenditionRef r = refs.get(i);
                    if (pid.equals(r.packageId())) {
                        refs.set(i, new MediaHlsPackageRenditionRef(
                                r.id(), r.packageId(), r.renditionId(), r.assetId(), r.sourceVersionId(),
                                r.sourceVersionNumber(), r.qualityTier(), r.sortOrder(), newRole, newTok, r.createdAt()
                        ));
                        count++;
                    }
                }
                return count;
            });
            when(rndPort.deleteRefsByPackageId(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                int before = refs.size();
                refs.removeIf(r -> pid.equals(r.packageId()));
                return before - refs.size();
            });
            when(rndPort.findRefsByRenditionIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID rid = inv.getArgument(0);
                return refs.stream().filter(r -> rid.equals(r.renditionId()))
                        .sorted(Comparator.comparing(r -> r.id().toString())).toList();
            });
            when(rndPort.countRefsByRenditionId(any())).thenAnswer(inv -> {
                UUID rid = inv.getArgument(0);
                return refs.stream().filter(r -> rid.equals(r.renditionId())).count();
            });

            when(storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS)).thenReturn("pub-bucket");
            when(storagePort.configuredBucketFor(HlsStorageDestination.PRIVATE_HLS)).thenReturn("priv-bucket");
            when(storagePort.verifyBucketWriteReadDeleteCapability(any(), any())).thenCallRealMethod();
            when(storagePort.resolvePublicCdnBaseUrl()).thenReturn(Optional.of("https://cdn.example.com"));
            when(storagePort.uploadImmutableRendition(any())).thenAnswer(inv -> {
                HlsRenditionUploadCommand cmd = inv.getArgument(0);
                long total = 0L;
                int puts = 0;
                for (RenditionObjectToUpload obj : cmd.objects()) {
                    byte[] data = Files.readAllBytes(obj.localFilePath());
                    remoteObjects.put(obj.objectKey().value(), data);
                    total += data.length;
                    puts++;
                    videoRenditionPutCount.incrementAndGet();
                    if (cmd.onObjectUploaded() != null) {
                        cmd.onObjectUploaded().accept(obj.relativePath(), (long) data.length);
                    }
                }
                ContentHash initSha = cmd.expectedInventory().entries().stream()
                        .filter(e -> e.relativePath().endsWith(".mp4"))
                        .map(e -> e.sha256())
                        .findFirst()
                        .orElseThrow();
                return new HlsRenditionUploadResult(
                        cmd.renditionPrefix(),
                        cmd.expectedInventory().playlistSha256(),
                        initSha,
                        cmd.expectedInventory().canonicalInventoryDigest(),
                        cmd.objects().size(), total,
                        puts, 1, 2, clock.get()
                );
            });
            org.mockito.Mockito.doAnswer(inv -> {
                StorageKey key = inv.getArgument(0);
                byte[] bytes = inv.getArgument(1);
                remoteObjects.put(key.value(), bytes);
                return null;
            }).when(storagePort).putImmutablePublicTextArtifact(any(), any(), any(), any());
            when(storagePort.inspectRemoteObjectDigest(any(), any(), any(), any())).thenAnswer(inv -> {
                StorageKey key = inv.getArgument(2);
                byte[] data = remoteObjects.get(key.value());
                if (data == null) {
                    return new RemoteObjectDigestResult(false, 0L, null, 1, "NOT_FOUND");
                }
                return new RemoteObjectDigestResult(true, (long) data.length, sha256(data), 1, "OK");
            });
            when(storagePort.inspectRemoteRendition(any())).thenAnswer(inv -> {
                HlsRemoteRenditionInspectionCommand cmd = inv.getArgument(0);
                String prefix = cmd.renditionPrefix().value();
                List<String> missing = new ArrayList<>();
                long total = 0L;
                int count = 0;
                ContentHash plSha = null;
                ContentHash initSha = null;
                for (var entry : cmd.expectedInventory().entries()) {
                    byte[] data = remoteObjects.get(prefix + entry.relativePath());
                    if (data == null) {
                        missing.add(entry.relativePath());
                    } else {
                        count++;
                        total += data.length;
                        if ("playlist.m3u8".equals(entry.relativePath())) plSha = sha256(data);
                        if (entry.relativePath().endsWith(".mp4")) initSha = sha256(data);
                    }
                }
                if (!missing.isEmpty()) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.MISSING_OBJECTS, cmd.renditionPrefix(),
                            count, total, false, plSha != null, initSha != null,
                            plSha, initSha, missing, List.of(), List.of(), 1, 2, clock.get(), "MISSING"
                    );
                }
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.COMPLETE_MATCH, cmd.renditionPrefix(),
                        count, total, true, true, true,
                        plSha, initSha, List.of(), List.of(), List.of(), 1, 2, clock.get(), "OK"
                );
            });
            when(storagePort.uploadAndVerifyTypedPackage(any())).thenAnswer(inv -> {
                HlsTypedPackageUploadCommand cmd = inv.getArgument(0);
                var manifest = cmd.expectedManifest();
                boolean isAudioManifest = manifest.orderedArtifacts().stream()
                        .noneMatch(a -> a.objectKey().value().endsWith("master.m3u8"));
                if (isAudioManifest) {
                    int callNo = audioUploadCallCounter.incrementAndGet();
                    if (failNextAudioUploads.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0
                            || (failSpecificAudioUploadCall.get() > 0 && failSpecificAudioUploadCall.compareAndSet(callNo, 0))) {
                        throw new RuntimeException("Simulated transient R2 503 during Stage 2 audio upload #" + callNo);
                    }
                    Path audRoot = lastEncodedAudioRoot.get();
                    for (var art : manifest.orderedArtifacts()) {
                        String key = art.objectKey().value();
                        String rel = key.substring(key.lastIndexOf('/') + 1);
                        byte[] bytes = (audRoot != null && Files.exists(audRoot.resolve(rel)))
                                ? Files.readAllBytes(audRoot.resolve(rel))
                                : ("audio-art-" + rel).getBytes(StandardCharsets.UTF_8);
                        remoteObjects.put(key, bytes);
                    }
                } else {
                    Path vidRoot = lastEncodedVideoRoot.get();
                    for (var art : manifest.orderedArtifacts()) {
                        String key = art.objectKey().value();
                        String rel = art.relativePath();
                        byte[] bytes = (vidRoot != null && Files.exists(vidRoot.resolve(rel)))
                                ? Files.readAllBytes(vidRoot.resolve(rel))
                                : ("video-art-" + rel).getBytes(StandardCharsets.UTF_8);
                        remoteObjects.put(key, bytes);
                    }
                }
                return HlsTypedPackageVerification.fromRemoteVerification(
                        cmd.bucketName(),
                        manifest,
                        new HlsTypedPackageVerification.RemoteVerificationEvidence(
                                HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                                true, true, true, 2,
                                manifest.entryManifestSha256(),
                                manifest.totalSizeBytes(),
                                manifest.objectCount(),
                                clock.get()
                        )
                );
            });

            when(engine.sourceProbe()).thenReturn(probe);
            when(probe.probeHlsMediaPlaylist(any())).thenAnswer(inv -> {
                Path plPath = inv.getArgument(0);
                boolean is1080 = plPath != null && plPath.toString().contains("1080p");
                return new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                        1, "video", "h264",
                        is1080 ? 1920 : 3840, is1080 ? 804 : 1608,
                        0, 0, 16.0, 400, "High", is1080 ? 41 : 51, 25.0, 4, "yuv420p"
                );
            });
            when(engine.packageVideoOnlySource(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        int call = videoEncodeInvocations.incrementAndGet();
                        int segDur = inv.getArgument(1);
                        com.universe.media.domain.HlsRequestedRenditions reqObj = inv.getArgument(4);
                        HlsEncodingProfile prof = inv.getArgument(8);
                        String preset = inv.getArgument(9);
                        List<String> tiersToBuild = (reqObj == null || reqObj.tiers().isEmpty())
                                ? List.of("2160p")
                                : reqObj.tiers().stream().map(t -> t.id()).toList();
                        encodedTiersHistory.add(tiersToBuild);

                        Path pkgRoot = Files.createTempDirectory(workDir, "vid-enc-" + call + "-");
                        List<VideoTierSpec> specs = new ArrayList<>();
                        Map<String, Integer> segCounts = new LinkedHashMap<>();
                        Map<String, List<Double>> extinfs = new LinkedHashMap<>();
                        StringBuilder master = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n");
                        long totalBytes = 0L;
                        int objCount = 0;
                        int plCount = 1;
                        int initCount = 0;
                        for (String tierId : tiersToBuild) {
                            boolean is1080 = "1080p".equals(tierId);
                            int w = is1080 ? 1920 : 3840;
                            int h = is1080 ? 804 : 1608;
                            int bw = is1080 ? 4000 : 8500;
                            int peak = is1080 ? 8000 : 17000;
                            String level = is1080 ? "4.1" : "5.1";
                            String codecs = is1080 ? "avc1.640029" : "avc1.640033";

                            Path tierDir = Files.createDirectories(pkgRoot.resolve(tierId));
                            byte[] initBytes = buildMinimalValidInitMp4(25000);
                            byte[] s1 = buildMinimalValidMediaSegment(0L, 200, 1000);
                            byte[] s2 = buildMinimalValidMediaSegment(200_000L, 200, 1000);
                            String pl = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:" + segDur
                                    + "\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"init.mp4\"\n"
                                    + "#EXTINF:8.000,\nseg_00001.m4s\n#EXTINF:8.000,\nseg_00002.m4s\n#EXT-X-ENDLIST\n";
                            byte[] plBytes = pl.getBytes(StandardCharsets.UTF_8);
                            Files.write(tierDir.resolve("init.mp4"), initBytes);
                            Files.write(tierDir.resolve("seg_00001.m4s"), s1);
                            Files.write(tierDir.resolve("seg_00002.m4s"), s2);
                            Files.write(tierDir.resolve("playlist.m3u8"), plBytes);
                            totalBytes += initBytes.length + s1.length + s2.length + plBytes.length;
                            objCount += 4;
                            plCount++;
                            initCount++;
                            segCounts.put(tierId, 2);
                            extinfs.put(tierId, List.of(8.0, 8.0));
                            specs.add(new VideoTierSpec(tierId, tierId, w, h, 25, bw, peak, level, 4, codecs));
                            master.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(peak * 1000)
                                    .append(",RESOLUTION=").append(w).append('x').append(h)
                                    .append(",CODECS=\"").append(codecs).append("\"\n")
                                    .append(tierId).append("/playlist.m3u8\n");
                        }
                        byte[] masterBytes = master.toString().getBytes(StandardCharsets.UTF_8);
                        Files.write(pkgRoot.resolve("master.m3u8"), masterBytes);
                        totalBytes += masterBytes.length;
                        objCount += 1;
                        lastEncodedVideoRoot.set(pkgRoot);

                        ProbedVideoSource probed = new ProbedVideoSource(
                                3840, 1608, 0, "1:1", "2.39:1", 3840, 1608, "25/1", "25/1", 25.0, 16.0,
                                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", true, 1, "aac", 2, 48000, "zh"
                        );
                        HlsPackagingPlan plan = new HlsPackagingPlan(
                                specs, false, null, null, 0, 0, 0, segDur, segDur * 25, false,
                                HlsPackageMode.VIDEO_ONLY, prof, 25.0, preset
                        );
                        LocalHlsPackageVerifier.LocalHlsVerificationReport vrep = new LocalHlsPackageVerifier.LocalHlsVerificationReport(
                                totalBytes, objCount, plCount, initCount, segCounts, 0,
                                sha256(masterBytes).value(), extinfs, List.of(), "none",
                                "{\"profile\":\"" + prof.id() + "\",\"segDur\":" + segDur + ",\"video\":[{\"tier\":\"" + tiersToBuild.get(0) + "\",\"playlist\":\"" + tiersToBuild.get(0) + "/playlist.m3u8\",\"w\":3840,\"h\":1608,\"codecs\":\"avc1.640033\",\"level\":\"5.1\",\"bandwidth\":17000000,\"avgBandwidth\":8500000}]}"
                        );
                        var ctor = LocalHlsPackagingResult.class.getDeclaredConstructors()[0];
                        ctor.setAccessible(true);
                        Class<?> cleanupType = ctor.getParameterTypes()[7];
                        Object noopCleanup = java.lang.reflect.Proxy.newProxyInstance(
                                cleanupType.getClassLoader(),
                                new Class<?>[]{cleanupType},
                                (proxy, method, args) -> null
                        );
                        return (LocalHlsPackagingResult) ctor.newInstance(
                                pkgRoot, workDir, probed, plan, List.of("ffmpeg", "-fake"), 10L, vrep, noopCleanup, null
                        );
                    });

            when(engine.packageAudioOnlySource(any(), anyInt(), anyInt(), anyDouble(), anyDouble(), any()))
                    .thenAnswer(inv -> {
                        int call = audioEncodeInvocations.incrementAndGet();
                        int segDur = inv.getArgument(1);
                        Path audRoot = Files.createTempDirectory(workDir, "aud-enc-" + call + "-");
                        byte[] audInit = ("aud-init-" + call).getBytes(StandardCharsets.UTF_8);
                        byte[] audSeg1 = ("aud-seg1-" + call).getBytes(StandardCharsets.UTF_8);
                        byte[] audSeg2 = ("aud-seg2-" + call).getBytes(StandardCharsets.UTF_8);
                        Files.write(audRoot.resolve("init.mp4"), audInit);
                        Files.write(audRoot.resolve("seg_00001.m4s"), audSeg1);
                        Files.write(audRoot.resolve("seg_00002.m4s"), audSeg2);
                        String pl = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:" + segDur
                                + "\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:8.000,\nseg_00001.m4s\n#EXTINF:8.000,\nseg_00002.m4s\n#EXT-X-ENDLIST\n";
                        byte[] plBytes = pl.getBytes(StandardCharsets.UTF_8);
                        Files.write(audRoot.resolve("playlist.m3u8"), plBytes);
                        long audTotalBytes = audInit.length + audSeg1.length + audSeg2.length + plBytes.length;
                        lastEncodedAudioRoot.set(audRoot);

                        FfprobeMediaSourceProbe.ProbedAudioSource probed = new FfprobeMediaSourceProbe.ProbedAudioSource(
                                "mp4", false, 1, 0, "aac", 2, 48000, 128_000L, 16.0, 0.0, "zh"
                        );
                        AudioPackagingPlan plan = new AudioPackagingPlan(128, 2, 48000, segDur, 0, "zh", 16.0, 2.0);
                        LocalHlsPackageVerifier.LocalAudioVerificationReport rep = new LocalHlsPackageVerifier.LocalAudioVerificationReport(
                                audTotalBytes, 4, 2, sha256(plBytes).value(),
                                List.of(8.0, 8.0), 16.0, 16.0, 0.0, "aac", "LC", 48000, 2, true,
                                "{\"audio\":{\"bandwidth\":128000,\"avgBandwidth\":128000}}"
                        );
                        var ctor = LocalHlsAudioPackagingResult.class.getDeclaredConstructors()[0];
                        ctor.setAccessible(true);
                        Class<?> cleanupType = ctor.getParameterTypes()[7];
                        Object noopCleanup = java.lang.reflect.Proxy.newProxyInstance(
                                cleanupType.getClassLoader(),
                                new Class<?>[]{cleanupType},
                                (proxy, method, args) -> null
                        );
                        return (LocalHlsAudioPackagingResult) ctor.newInstance(
                                audRoot, workDir, probed, plan, List.of("ffmpeg", "-audio-fake"), 10L, rep, noopCleanup, null
                        );
                    });
        }

        void seedFreshDraftEpisodeWithoutPackages() {
            assets.put(videoAssetId, MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep-draft", T0));
            assets.put(publicAudioAssetId, MediaAsset.registerInitial(publicAudioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "ep-draft-aud", T0));
        }

        void seedLegacyPublishedEpisodeWithHealthyAudio() {
            seedFreshDraftEpisodeWithoutPackages();
            legacyVideoPkgId = UUID.randomUUID();
            UUID legVidUuid = UUID.randomUUID();
            StorageKey legVidPfx = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, legVidUuid, HlsStorageKeyFormat.V2);
            TrackPackageRecord legVid = new TrackPackageRecord(
                    legacyVideoPkgId, videoAssetId, videoVerId, 1, legVidUuid,
                    HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                    legVidPfx.value(), legVidPfx.value() + "master.m3u8", "a".repeat(64), null, 6, 16.0,
                    null, null,
                    "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"video\":[{\"tier\":\"2160p\",\"playlist\":\"video/2160p/playlist.m3u8\",\"w\":3840,\"h\":1608,\"codecs\":\"avc1.640033\",\"bandwidth\":12000000}]}",
                    "{}", 900L, 12, "READY", T0.minusSeconds(3600), T0.minusSeconds(3600), T0.minusSeconds(3600),
                    null, null, HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 1L
            );
            packages.put(legacyVideoPkgId, legVid);

            legacyAudioPkgId = UUID.randomUUID();
            UUID legAudUuid = UUID.randomUUID();
            StorageKey legAudPfx = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, publicAudioAssetId, 1, legAudUuid, HlsStorageKeyFormat.V2);
            TrackPackageRecord legAud = new TrackPackageRecord(
                    legacyAudioPkgId, publicAudioAssetId, publicAudioVerId, 1, legAudUuid,
                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                    legAudPfx.value(), legAudPfx.value() + "playlist.m3u8", "b".repeat(64), legacyVideoPkgId, 6, 16.0,
                    48000, 2, "{\"audio\":{\"bandwidth\":128000}}", "{}", 150L, 4, "READY",
                    T0.minusSeconds(3600), T0.minusSeconds(3600), T0.minusSeconds(3600),
                    null, null, HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 1L
            );
            packages.put(legacyAudioPkgId, legAud);
        }

        void enableOptionalPrivateAudioTrack() {
            privateAudioEnabled = true;
            assets.put(privateAudioAssetId, MediaAsset.registerInitial(privateAudioAssetId, MediaType.AUDIO, MediaVisibility.PRIVATE, "ep-priv-aud", T0));
        }

        UUID enqueueJob(HlsPackagingJobIntent intent, String renditionsCsv, UUID expectedActivePkgId, Long expectedActiveVer, String idempKey) {
            return enqueueJobWithIntentJson(intent, renditionsCsv, expectedActivePkgId, expectedActiveVer, null, idempKey);
        }

        UUID enqueueJobWithIntentJson(HlsPackagingJobIntent intent, String renditionsCsv, UUID expectedActivePkgId, Long expectedActiveVer, String intentJson, String idempKey) {
            UUID jobId = UUID.randomUUID();
            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                    jobId, videoAssetId, videoVerId, 1, MediaVideoPackagingMode.HYBRID, renditionsCsv,
                    HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow",
                    intent, expectedActivePkgId, expectedActiveVer, intentJson, idempKey, 3, clock.get()
            );
            jobs.put(jobId, job);
            return jobId;
        }

        ClaimedVideoPackagingLease claimJob(UUID jobId, String workerId) {
            MediaVideoPackagingJob job = jobs.get(jobId);
            if (job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                    && job.getNextAttemptAt() != null
                    && job.getNextAttemptAt().isAfter(clock.get())) {
                clock.set(job.getNextAttemptAt().plusSeconds(1));
            } else if (job.getStatus() == MediaVideoPackagingJobStatus.LEASED
                    && job.getLeaseExpiresAt() != null
                    && job.getLeaseExpiresAt().isAfter(clock.get())) {
                clock.set(job.getLeaseExpiresAt().plusSeconds(1));
            }
            UUID attemptPkgId = UUID.randomUUID();
            UUID attemptPkgUuid = UUID.randomUUID();
            StorageKey attemptPfx = HlsPackageKeyValidator.buildCanonicalPrefix(videoAssetId, 1, attemptPkgUuid);
            MediaVideoHlsPackage attemptPkg = MediaVideoHlsPackage.startProcessing(
                    attemptPkgId, videoAssetId, videoVerId, 1, attemptPkgUuid, job.getAttemptCount() + 1,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", attemptPfx, job.getEffectiveSegmentDurationSeconds(), clock.get()
            );
            legacyAttemptPackages.put(attemptPkgId, attemptPkg);
            job.claimOrReclaimLease(workerId, attemptPkgId, Duration.ofMinutes(15), clock.get());
            return new ClaimedVideoPackagingLease(
                    job.getId(), videoAssetId, videoVerId, 1, attemptPkgId, attemptPkgUuid,
                    job.getLeaseGeneration(), job.getAttemptCount(), HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                    "pub-bucket", attemptPfx, StorageKey.of(attemptPfx.value() + "master.m3u8"),
                    job.getLeaseExpiresAt(), job.getEffectiveSegmentDurationSeconds(),
                    MediaVideoPackagingMode.HYBRID, job.getRequestedRenditions(),
                    job.effectiveEncodingProfile(), job.getEffectiveX264Preset(),
                    job.effectiveJobIntent(), job.getExpectedActiveVideoPackageId(),
                    job.getExpectedActiveVideoPackageVersion(), job.getIncrementalIntentJson()
            );
        }

        HlsPackagingLeaseGuard liveGuard() {
            return new HlsPackagingLeaseGuard() {
                @Override public boolean isCancelled() { return false; }
                @Override public boolean isLeaseConsideredLive() { return true; }
                @Override public Optional<String> cancellationReason() { return Optional.empty(); }
            };
        }

        Optional<TrackPackageRecord> findReadyVideo() {
            return trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS);
        }

        Optional<TrackPackageRecord> findReadyPublicAudio() {
            return trackPort.findReadyPackage(publicAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS);
        }

        Optional<TrackPackageRecord> findReadyPrivateAudio() {
            return trackPort.findReadyPackage(privateAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS);
        }

        Optional<String> composePublicPlaybackMaster() {
            return playbackService.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                    entryId, videoAssetId, 1, null,
                    List.of(new AudioTrackPlaybackInput(
                            publicTrackId, publicAudioAssetId, 1, "zh", "Gốc", true, false, 1L
                    )),
                    clock.get()
            ));
        }

        private static byte[] box(String type, byte[] payload) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(8 + payload.length);
            dos.writeBytes(type);
            dos.write(payload);
            return baos.toByteArray();
        }

        private static byte[] concat(byte[]... parts) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (byte[] p : parts) baos.write(p);
            return baos.toByteArray();
        }

        private static byte[] buildMinimalValidInitMp4(int timescale) throws IOException {
            // ftyp + moov(trak(mdia(mdhd + minf(stbl(stsd(avc1(avcC)))))))
            ByteArrayOutputStream mdhdBody = new ByteArrayOutputStream();
            DataOutputStream md = new DataOutputStream(mdhdBody);
            md.writeInt(0); // version=0, flags=0
            md.writeInt(0); // creation
            md.writeInt(0); // mod
            md.writeInt(timescale);
            md.writeInt(timescale * 16); // duration
            md.writeInt(0);
            byte[] mdhd = box("mdhd", mdhdBody.toByteArray());

            // Valid High@5.1 SPS with max_num_ref_frames=4
            byte[] sps = new byte[]{
                    0x67, 0x64, 0x00, 0x33, (byte) 0xAC, (byte) 0xD9, 0x40, 0x3C, 0x00, 0x32, 0x68, 0x40
            };
            ByteArrayOutputStream avcCBody = new ByteArrayOutputStream();
            avcCBody.write(1);
            avcCBody.write(0x64);
            avcCBody.write(0x00);
            avcCBody.write(0x33);
            avcCBody.write(0xFF);
            avcCBody.write(0xE1);
            avcCBody.write((sps.length >>> 8) & 0xFF);
            avcCBody.write(sps.length & 0xFF);
            avcCBody.write(sps);
            avcCBody.write(0);
            byte[] avcC = box("avcC", avcCBody.toByteArray());

            byte[] avc1Prefix = new byte[78];
            byte[] avc1 = box("avc1", concat(avc1Prefix, avcC));
            ByteArrayOutputStream stsdBody = new ByteArrayOutputStream();
            DataOutputStream sd = new DataOutputStream(stsdBody);
            sd.writeInt(0);
            sd.writeInt(1);
            sd.write(avc1);
            byte[] stsd = box("stsd", stsdBody.toByteArray());
            byte[] mdia = box("mdia", concat(mdhd, box("minf", box("stbl", stsd))));
            byte[] moov = box("moov", box("trak", mdia));
            byte[] ftyp = box("ftyp", "isom\0\0\0\0isom".getBytes(StandardCharsets.ISO_8859_1));
            return concat(ftyp, moov);
        }

        private static byte[] buildMinimalValidMediaSegment(long baseDecodeTime, int sampleCount, int defaultSampleDuration) throws IOException {
            // moof(traf(tfhd + tfdt + trun)) + mdat
            ByteArrayOutputStream tfhdBody = new ByteArrayOutputStream();
            DataOutputStream tf = new DataOutputStream(tfhdBody);
            tf.writeInt(0x000008 | 0x000020); // default-sample-duration + default-sample-flags present
            tf.writeInt(1); // track_id
            tf.writeInt(defaultSampleDuration);
            tf.writeInt(0x00000000); // sync sample (non-sync bit 0x00010000 = 0)
            byte[] tfhd = box("tfhd", tfhdBody.toByteArray());

            ByteArrayOutputStream tfdtBody = new ByteArrayOutputStream();
            DataOutputStream td = new DataOutputStream(tfdtBody);
            td.writeInt(0x01000000); // version 1
            td.writeLong(baseDecodeTime);
            byte[] tfdt = box("tfdt", tfdtBody.toByteArray());

            ByteArrayOutputStream trunBody = new ByteArrayOutputStream();
            DataOutputStream tr = new DataOutputStream(trunBody);
            tr.writeInt(0); // version 0, flags 0 -> uses tfhd defaults
            tr.writeInt(sampleCount);
            byte[] trun = box("trun", trunBody.toByteArray());

            byte[] moof = box("moof", box("traf", concat(tfhd, tfdt, trun)));
            byte[] mdat = box("mdat", new byte[]{1, 2, 3, 4});
            return concat(moof, mdat);
        }

        private static ContentHash sha256(byte[] data) {
            try {
                return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).toLowerCase(Locale.ROOT));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private static TrackPackageRecord withStatus(TrackPackageRecord c, String status, UUID targetVideoId) {
            return new TrackPackageRecord(
                    c.id(), c.assetId(), c.sourceVersionId(), c.sourceVersionNumber(), c.packageUuid(),
                    c.packageMode(), c.destination(), c.storageProviderId(), c.storageBucketName(),
                    c.basePrefix(), c.entryManifestKey(), c.entryManifestSha256(), targetVideoId,
                    c.segmentDurationSeconds(), c.durationSeconds(), c.sampleRateHz(), c.channels(),
                    c.renditionsJson(), c.artifactsManifestJson(), c.totalSizeBytes(), c.objectCount(),
                    status, c.createdAt(), c.verifiedAt(), c.readyAt(), c.encodingProfile(),
                    c.effectiveX264Preset(), c.storageLayout(), c.persistenceVersion()
            );
        }

        private record SimpleScope(Path sourceFile, MediaVideoSourceSnapshot snapshot, ContentHash verifiedSha256)
                implements DownloadedSourceScope {
            @Override public long verifiedSizeBytes() { return snapshot.expectedSizeBytes(); }
            @Override public boolean isClosed() { return false; }
            @Override public void close() throws IOException {}
        }
    }
}
