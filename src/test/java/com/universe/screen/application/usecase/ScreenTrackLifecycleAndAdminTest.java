package com.universe.screen.application.usecase;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.HlsRevocationOutboxDispatcher;
import com.universe.media.application.hls.HlsTypedPackageManifestJsonCodec;
import com.universe.media.application.hls.HybridHlsTrackLifecycleCoordinator;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.RevocationOutboxRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.HlsTrackTransitionRequestDTO;
import com.universe.media.contracts.dto.HlsTrackTransitionResultDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.entry.admin.AdminScreenEntryTrackController;
import com.universe.screen.infrastructure.media.ScreenHlsTrackTransitionAdapter;
import com.universe.screen.infrastructure.policy.FailClosedDefaultScreenTrackEntitlementAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScreenTrackLifecycleAndAdminTest {

    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");

    @Mock
    private MediaHlsTrackPackagePort trackPackagePort;

    @Mock
    private HlsDualDestinationStoragePort dualStoragePort;

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    @Mock
    private ScreenTrackMediaContractPort trackMediaContractPort;

    @Mock
    private ScreenHlsTrackTransitionPort screenHlsTrackTransitionPort;

    @Mock
    private ManageScreenEntryTracksUseCase tracksUseCase;

    private final Instant t0 = Instant.parse("2026-12-01T12:00:00Z");

    @Test
    void privateToPublicPromotesNonDestructivelyOnlyAfterManifestVerifiedCopy() {
        UUID trackId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();
        UUID privPkgUuid = UUID.randomUUID();

        HlsTypedPackageManifest srcManifest = sampleAudioManifest(assetId, 1, privPkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
        String manifestJson = HlsTypedPackageManifestJsonCodec.serialize(srcManifest);
        String privPrefix = srcManifest.identity().basePrefix().value();

        TrackPackageRecord privPkg = new TrackPackageRecord(
                privPkgId, assetId, versionId, 1, privPkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", privPrefix, privPrefix + "playlist.m3u8",
                srcManifest.entryManifestSha256().value(), null, 6, 120.0, 48000, 2,
                "[]", manifestJson, srcManifest.totalSizeBytes(), srcManifest.objectCount(), "READY", t0, t0, t0
        );

        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());
        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(privPkg));
        when(dualStoragePort.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(assetId, 1, parsed.packageUuid(), HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcManifest.orderedArtifacts().stream()
                                    .map(d -> new HlsTypedArtifactDescriptor(
                                            HlsPackageMode.AUDIO_ONLY,
                                            d.relativePath(),
                                            HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                            d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage()))
                                    .toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(30)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });
        when(trackPackagePort.saveNewReadyPackage(any())).thenAnswer(inv -> inv.getArgument(0));

        HybridHlsTrackLifecycleCoordinator defaultDormantCoordinator =
                new HybridHlsTrackLifecycleCoordinator(trackPackagePort, dualStoragePort, null);
        assertThat(defaultDormantCoordinator.isVisibilityTransitionsEnabled()).isFalse();
        assertThat(defaultDormantCoordinator.hasVerifiedPublicArtifactRetirement(assetId, 1)).isFalse();
        assertThat(defaultDormantCoordinator.hasVerifiedAtomicPublicPublicationBoundary(assetId, 1)).isFalse();
        HlsTrackTransitionResultDTO dormantRes = defaultDormantCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PUBLIC", 1L, t0.plusSeconds(30))
        );
        assertThat(dormantRes.transitioned()).isFalse();
        assertThat(dormantRes.transitionStatus()).isEqualTo("BLOCKED");
        assertThat(dormantRes.errorCode()).isEqualTo("TRANSITIONS_DISABLED");

        // Test-only coordinator subclass verifying offline contract flow (production unconditionally returns false)
        HybridHlsTrackLifecycleCoordinator coordinator =
                offlineContractCoordinator(trackPackagePort, dualStoragePort, null, new AtomicBoolean(false));

        HlsTrackTransitionResultDTO res = coordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PUBLIC", 1L, t0.plusSeconds(30))
        );

        assertThat(res.transitioned()).isTrue();
        assertThat(res.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(res.resolvedDestination()).isEqualTo("PUBLIC_HLS");
        assertThat(res.revocationOutboxEnqueued()).isFalse();
        // Preserve-source policy (Section 5): NEVER supersede global reusable AUDIO_ONLY source packages during transitions!
        verify(trackPackagePort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPackagePort, never()).enqueueRevocationIdempotent(any(), any(), any(), any(Long.class), any());
    }

    @Test
    void failedCopyDuringPrivateToPublicLeavesSourcePackageReadyAndScreenTrackPrivate() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();
        UUID privPkgUuid = UUID.randomUUID();

        HlsTypedPackageManifest srcManifest = sampleAudioManifest(assetId, 1, privPkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
        String manifestJson = HlsTypedPackageManifestJsonCodec.serialize(srcManifest);
        TrackPackageRecord privPkg = new TrackPackageRecord(
                privPkgId, assetId, versionId, 1, privPkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", srcManifest.identity().basePrefix().value(),
                srcManifest.identity().entryManifestKey().value(), srcManifest.entryManifestSha256().value(),
                null, 6, 120.0, 48000, 2, "[]", manifestJson, srcManifest.totalSizeBytes(), srcManifest.objectCount(), "READY", t0, t0, t0
        );

        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());
        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(privPkg));
        doThrow(new StorageException("Simulated verification mismatch"))
                .when(dualStoragePort)
                .copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any());

        HybridHlsTrackLifecycleCoordinator coordinator =
                offlineContractCoordinator(trackPackagePort, dualStoragePort, null, new AtomicBoolean(false));

        assertThatThrownBy(() -> coordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PUBLIC", 1L, t0.plusSeconds(30))
        )).isInstanceOf(StorageException.class);
        // Critical: old PRIVATE package must NEVER be marked superseded and no PUBLIC package saved on failure!
        verify(trackPackagePort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPackagePort, never()).saveNewReadyPackage(any());

        // Also verify ScreenTrackVisibilityTransitionUseCase preserves PRIVATE state when storage fails
        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        ScreenEntryAudioTrack privTrack = ScreenEntryAudioTrack.createDraft(
                trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub",
                ScreenTrackAccessMode.PRIVATE, false, 1, t0
        );
        privTrack.publish(t0.plusSeconds(1));

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(audioTrackRepository.findSnapshotById(trackId))
                .thenReturn(Optional.of(new ScreenEntryAudioTrackRepositoryPort.LockedAudioTrackSnapshot(privTrack, 0L)));
        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(screenHlsTrackTransitionPort.isVisibilityTransitionsEnabled()).thenReturn(true);
        when(screenHlsTrackTransitionPort.hasVerifiedAtomicPublicPublicationBoundary(assetId, 1)).thenReturn(true);
        doThrow(new StorageException("Simulated verification mismatch"))
                .when(screenHlsTrackTransitionPort)
                .transitionTrackStorage(any(ScreenHlsTrackTransitionPort.TransitionCommand.class));

        ManageScreenTrackVisibilityTransitionUseCase transitionUseCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, audioTrackRepository, trackMediaContractPort, screenHlsTrackTransitionPort,
                new InMemoryDurableTransitionJournal(), (org.springframework.transaction.support.TransactionTemplate) null
        );

        assertThatThrownBy(() -> transitionUseCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC))
                .isInstanceOf(StorageException.class);
        verify(audioTrackRepository, never()).saveWithExpectedVersion(any(), any(Long.class));
        assertThat(privTrack.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);

        // And when no READY package exists yet, transition MUST fail closed (never flip Screen mode silently)
        when(screenHlsTrackTransitionPort.transitionTrackStorage(any(ScreenHlsTrackTransitionPort.TransitionCommand.class)))
                .thenReturn(new ScreenHlsTrackTransitionPort.TransitionOutcome(
                        false, "BLOCKED", "NONE", null, null, null, false, false, false,
                        "NO_COMPATIBLE_READY_PACKAGE", "No READY package found"
                ));
        assertThatThrownBy(() -> transitionUseCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("NO_COMPATIBLE_READY_PACKAGE");
        assertThat(privTrack.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
    }

    @Test
    void publicToPrivateIsBlockedWithoutPublicArtifactRetirementAndNeverClaimsPrivateProtection() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID pubPkgId = UUID.randomUUID();
        UUID pubPkgUuid = UUID.randomUUID();

        HlsTypedPackageManifest srcManifest = sampleAudioManifest(assetId, 1, pubPkgUuid, HlsStorageDestination.PUBLIC_HLS, "kiemlai-pub");
        String manifestJson = HlsTypedPackageManifestJsonCodec.serialize(srcManifest);
        TrackPackageRecord pubPkg = new TrackPackageRecord(
                pubPkgId, assetId, versionId, 1, pubPkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", srcManifest.identity().basePrefix().value(),
                srcManifest.identity().entryManifestKey().value(), srcManifest.entryManifestSha256().value(),
                null, 6, 120.0, 48000, 2, "[]", manifestJson, srcManifest.totalSizeBytes(), srcManifest.objectCount(), "READY", t0, t0, t0
        );

        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(pubPkg));

        // 1. Both flags false -> TRANSITIONS_DISABLED
        HybridHlsTrackLifecycleCoordinator bothFalseCoordinator =
                new HybridHlsTrackLifecycleCoordinator(trackPackagePort, dualStoragePort, null, false, false);
        HlsTrackTransitionResultDTO bothFalseBlocked = bothFalseCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PRIVATE", 2L, t0.plusSeconds(60), "k0", pubPkgId, true, true)
        );
        assertThat(bothFalseBlocked.transitioned()).isFalse();
        assertThat(bothFalseBlocked.errorCode()).isEqualTo("TRANSITIONS_DISABLED");

        // 2. Transitions enabled, retirement flag false -> PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED
        HybridHlsTrackLifecycleCoordinator coordinator =
                new HybridHlsTrackLifecycleCoordinator(trackPackagePort, dualStoragePort, null, true);
        HlsTrackTransitionResultDTO blocked = coordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PRIVATE", 2L, t0.plusSeconds(60), "k1", pubPkgId, true, true)
        );
        assertThat(blocked.transitioned()).isFalse();
        assertThat(blocked.transitionStatus()).isEqualTo("BLOCKED");
        assertThat(blocked.errorCode()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");
        assertThat(blocked.priorPublicUrlsRemainAccessible()).isTrue();

        // 3. BOTH flags true WITHOUT verified retirement evidence -> STILL unconditionally blocked!
        HybridHlsTrackLifecycleCoordinator bothTrueNoVerifier =
                new HybridHlsTrackLifecycleCoordinator(trackPackagePort, dualStoragePort, null, true, true);
        HlsTrackTransitionResultDTO blockedDespiteFlags = bothTrueNoVerifier.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PRIVATE", 2L, t0.plusSeconds(60), "k2", pubPkgId, true, true)
        );
        assertThat(blockedDespiteFlags.transitioned()).isFalse();
        assertThat(blockedDespiteFlags.transitionStatus()).isEqualTo("BLOCKED");
        assertThat(blockedDespiteFlags.errorCode()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");
        assertThat(blockedDespiteFlags.priorPublicUrlsRemainAccessible()).isTrue();

        // 4. Superseded historical public package (READY absent, hasAnyPublicPackageExposure=true) -> STILL blocked!
        when(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());
        when(trackPackagePort.hasAnyPublicPackageExposure(assetId)).thenReturn(true);
        HlsTrackTransitionResultDTO blockedHistorical = bothTrueNoVerifier.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PRIVATE", 2L, t0.plusSeconds(60), "k3", null, true, false)
        );
        assertThat(blockedHistorical.transitioned()).isFalse();
        assertThat(blockedHistorical.errorCode()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");
        assertThat(blockedHistorical.priorPublicUrlsRemainAccessible()).isTrue();

        verify(dualStoragePort, never()).copyTypedPackageNonDestructively(any(), any(), any(), any());
        verify(trackPackagePort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPackagePort, never()).saveNewReadyPackage(any());

        // End-to-end Screen UseCase + Controller reject PUBLIC -> PRIVATE with HTTP 409 and full explicit state
        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        ScreenEntryAudioTrack pubTrack = ScreenEntryAudioTrack.createDraft(
                trackId, entryId, assetId, ScreenTrackKind.ORIGINAL, "vi", "Public Voice",
                ScreenTrackAccessMode.PUBLIC, true, 0, t0
        );
        pubTrack.publish(t0.plusSeconds(5));

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(audioTrackRepository.findSnapshotById(trackId))
                .thenReturn(Optional.of(new ScreenEntryAudioTrackRepositoryPort.LockedAudioTrackSnapshot(pubTrack, 0L)));
        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));

        ManageScreenTrackVisibilityTransitionUseCase transitionUseCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, audioTrackRepository, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(bothTrueNoVerifier), new InMemoryDurableTransitionJournal(), (TransactionTemplate) null
        );
        AdminScreenEntryTrackController controller = new AdminScreenEntryTrackController(tracksUseCase, transitionUseCase);

        assertThatThrownBy(() -> controller.changeAudioTrackAccessMode(
                titleId, entryId, trackId,
                new AdminScreenEntryTrackController.ChangeTrackAccessModeRequest(ScreenTrackAccessMode.PRIVATE)
        )).isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .satisfies(ex -> {
                    var blockedEx = (ScreenTrackTransitionBlockedException) ex;
                    var errResp = controller.handleTransitionBlocked(blockedEx);
                    assertThat(errResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(errResp.getBody().code()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");
                    assertThat(errResp.getBody().transitionStatus()).isEqualTo("BLOCKED");
                    assertThat(errResp.getBody().effectiveAccessMode()).isEqualTo("PUBLIC");
                    assertThat(errResp.getBody().requestedAccessMode()).isEqualTo("PRIVATE");
                    assertThat(errResp.getBody().priorPublicUrlsRemainAccessible()).isTrue();
                });

        verify(audioTrackRepository, never()).saveWithExpectedVersion(any(), any(Long.class));
        assertThat(pubTrack.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(pubTrack.getRevocationEpoch()).isEqualTo(1L);
    }

    @Test
    void enforcesCrossContextAtomicityConcurrencyRevalidationAndIdempotencyWithoutHoldingTxOverIo() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID otherEntryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();

        // Real in-memory transactional, durable-journal & version-checked fixtures shared across "restarts"
        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal durableJournal = new InMemoryDurableTransitionJournal();
        PlatformTransactionManager txManager = new SimpleLocalTxManager();
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        title.publish(t0.plusSeconds(1));
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        entry.publish(t0.plusSeconds(1));
        ScreenEntry otherEntry = ScreenEntry.createDraft(otherEntryId, titleId, "ep2", ScreenEntryType.EPISODE, 2, "Ep 2", null, null, null, 60L, t0);
        otherEntry.publish(t0.plusSeconds(1));
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findById(otherEntryId)).thenReturn(Optional.of(otherEntry));

        java.util.concurrent.atomic.AtomicReference<Optional<ScreenTrackMediaContractPort.ActiveAssetVersionInfo>> activeAssetOverride =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger activeAssetVersion = new java.util.concurrent.atomic.AtomicInteger(1);
        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId)).thenAnswer(inv ->
                new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, activeAssetVersion.get(), "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO")).thenAnswer(inv -> {
            var override = activeAssetOverride.get();
            if (override != null) {
                return override;
            }
            return Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, activeAssetVersion.get(), false));
        });

        AtomicBoolean sawActiveTxDuringCopy = new AtomicBoolean(false);
        AtomicReference<Runnable> duringCopyHook = new AtomicReference<>();

        HlsDualDestinationStoragePort storageStub = org.mockito.Mockito.mock(HlsDualDestinationStoragePort.class);
        when(storageStub.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    if (TransactionSynchronizationManager.isActualTransactionActive()) {
                        sawActiveTxDuringCopy.set(true);
                    }
                    Runnable hook = duringCopyHook.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(30)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        AtomicBoolean failNextFinalize = new AtomicBoolean(false);
        HybridHlsTrackLifecycleCoordinator coordinator =
                offlineContractCoordinator(pkgStore, storageStub, txTemplate, failNextFinalize);
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordinator), durableJournal, txTemplate
        );
        ManageScreenTrackVisibilityTransitionUseCase restartedInstance = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordinator), durableJournal, txTemplate
        );

        java.util.function.Supplier<UUID> resetState = () -> {
            ScreenEntryAudioTrack resetTrack = ScreenEntryAudioTrack.createDraft(
                    trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub",
                    ScreenTrackAccessMode.PRIVATE, false, 1, t0
            );
            resetTrack.publish(t0.plusSeconds(1));
            trackStore.reset(resetTrack);
            activeAssetVersion.set(1);
            activeAssetOverride.set(null);
            durableJournal.clear();
            UUID pkgId = UUID.randomUUID();
            UUID pkgUuid = UUID.randomUUID();
            HlsTypedPackageManifest m = sampleAudioManifest(assetId, 1, pkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
            pkgStore.reset(new TrackPackageRecord(
                    pkgId, assetId, versionId, 1, pkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                    "r2-hls", "kiemlai-priv", m.identity().basePrefix().value(), m.identity().entryManifestKey().value(),
                    m.entryManifestSha256().value(), null, 6, 120.0, 48000, 2, "[]",
                    HlsTypedPackageManifestJsonCodec.serialize(m), m.totalSizeBytes(), m.objectCount(), "READY", t0, t0, t0
            ));
            return pkgId;
        };

        // 1. Storage copy succeeds -> Screen DB save fails -> journal marked BLOCKED (never cached success!), PRIVATE_HLS stays READY!
        UUID priv1 = resetState.get();
        trackStore.failNextSaveWithConflict = true;
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-save-fail", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("CONCURRENT_STATE_MISMATCH");
        assertThat(sawActiveTxDuringCopy.get()).isFalse();
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(pkgStore.byId.get(priv1).status()).isEqualTo("READY");
        assertThat(durableJournal.findByIdempotencyKey("k-save-fail").orElseThrow().phase())
                .isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.BLOCKED);
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-save-fail", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class);

        // 2. Crash immediately AFTER Screen commits (post-commit finalization throws once) -> SCREEN_COMMITTED persisted durably!
        failNextFinalize.set(true);
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", ScreenTrackAccessMode.PRIVATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Simulated Media finalization crash");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(pkgStore.byId.get(priv1).status()).isEqualTo("READY");
        assertThat(durableJournal.findByIdempotencyKey("k-crash-post-commit").orElseThrow().phase())
                .isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        // Restarted instance (zero shared JVM memory): transient retry failure leaves SCREEN_COMMITTED recoverable!
        failNextFinalize.set(true);
        assertThatThrownBy(() -> restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(durableJournal.findByIdempotencyKey("k-crash-post-commit").orElseThrow().phase())
                .isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        // Retry with no key while Screen=PUBLIC & SCREEN_COMMITTED pending reconciles cleanly and preserves source package READY!
        var reconciled = restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC);
        assertThat(reconciled.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(reconciled.storageOutcome().note()).contains("preserved source package");
        assertThat(pkgStore.byId.get(priv1).status()).isEqualTo("READY");
        assertThat(durableJournal.findByIdempotencyKey("k-crash-post-commit").orElseThrow().phase())
                .isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.COMPLETED);

        // Identical key replay across restart succeeds cleanly, validates live state, zero duplicate supersession
        int supCountBefore = pkgStore.supersededCallCount;
        var replay = restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", null);
        assertThat(replay.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(pkgStore.supersededCallCount).isEqualTo(supCountBefore);

        // Incompatible key reuses: same key with different mode, same key with different entry, after version change, after archive!
        assertThatThrownBy(() -> restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PRIVATE, "k-crash-post-commit", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThatThrownBy(() -> restartedInstance.transitionAudioTrackAccessMode(titleId, otherEntryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("IDEMPOTENCY_KEY_SCOPE_MISMATCH");

        activeAssetVersion.set(2);
        assertThatThrownBy(() -> restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("SOURCE_ASSET_VERSION_CHANGED");
        activeAssetVersion.set(1);

        var archivedNow = trackStore.findById(trackId).orElseThrow();
        archivedNow.archive(t0.plusSeconds(45));
        trackStore.save(archivedNow);
        assertThatThrownBy(() -> restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-crash-post-commit", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TRACK_ARCHIVED");

        // 3. P0 MANDATORY MediaAsset version validation: archived / deleted / wrong type / missing version DURING copy MUST FAIL!
        UUID privMissingVer = resetState.get();
        duringCopyHook.set(() -> activeAssetOverride.set(Optional.empty()));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-missing-ver", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("SOURCE_ASSET_VERSION_UNAVAILABLE");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(pkgStore.byId.get(privMissingVer).status()).isEqualTo("READY");

        // 4. MediaAsset active version changed DURING copy -> fails closed, keeps PRIVATE_HLS v1 READY
        UUID privVerChanged = resetState.get();
        duringCopyHook.set(() -> activeAssetVersion.set(2));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("SOURCE_ASSET_VERSION_CHANGED");
        assertThat(pkgStore.byId.get(privVerChanged).status()).isEqualTo("READY");

        // 5. Revocation epoch bumped DURING copy -> aborts flip and keeps PRIVATE_HLS READY
        UUID privEpoch = resetState.get();
        duringCopyHook.set(() -> {
            var cur = trackStore.findById(trackId).orElseThrow();
            cur.bumpRevocationEpoch(t0.plusSeconds(11));
            trackStore.save(cur);
        });
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("CONCURRENT_STATE_MISMATCH");
        assertThat(pkgStore.byId.get(privEpoch).status()).isEqualTo("READY");

        // 6. Two backend instances processing the same transition with barrier -> durable one-inflight constraint blocks duplicate R2 work
        resetState.get();
        CountDownLatch oneEnteredCopy = new CountDownLatch(1);
        CountDownLatch releaseCopy = new CountDownLatch(1);
        when(storageStub.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    oneEnteredCopy.countDown();
                    releaseCopy.await(5, TimeUnit.SECONDS);
                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(30)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> tA = pool.submit(() -> {
                try {
                    return useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "inst-a", ScreenTrackAccessMode.PRIVATE).transitionStatus();
                } catch (RuntimeException ex) {
                    return "ERR:" + ((ex instanceof ScreenTrackTransitionBlockedException b) ? b.getErrorCode() : ex.getClass().getSimpleName());
                }
            });
            oneEnteredCopy.await(5, TimeUnit.SECONDS);
            Future<String> tB = pool.submit(() -> {
                try {
                    return restartedInstance.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "inst-b", ScreenTrackAccessMode.PRIVATE).transitionStatus();
                } catch (RuntimeException ex) {
                    return "ERR:" + ((ex instanceof ScreenTrackTransitionBlockedException b) ? b.getErrorCode() : ex.getClass().getSimpleName());
                }
            });
            String outB = tB.get(5, TimeUnit.SECONDS);
            releaseCopy.countDown();
            String outA = tA.get(5, TimeUnit.SECONDS);
            assertThat(outA).isEqualTo("COMPLETED");
            assertThat(outB).isEqualTo("ERR:CONCURRENT_TRANSITION_IN_PROGRESS");
            assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void archivingPrivateAudioTrackEnqueuesRevocationStopsNewTokensRollsBackAtomicallyAndRejectsOldTokensAtKv() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID privTrackId = UUID.randomUUID();
        UUID otherTrackId = UUID.randomUUID();
        UUID privAssetId = UUID.randomUUID();
        UUID otherAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        title.publish(t0.plusSeconds(1));
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        entry.publish(t0.plusSeconds(1));

        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        ScreenEntryAudioTrack privTrack = ScreenEntryAudioTrack.createDraft(
                privTrackId, entryId, privAssetId, ScreenTrackKind.DUBBED, "vi", "VIP Dub",
                ScreenTrackAccessMode.PRIVATE, false, 1, t0
        );
        privTrack.publish(t0.plusSeconds(2));
        ScreenEntryAudioTrack unrelatedTrack = ScreenEntryAudioTrack.createDraft(
                otherTrackId, entryId, otherAssetId, ScreenTrackKind.ORIGINAL, "zh", "Original",
                ScreenTrackAccessMode.PUBLIC, true, 0, t0
        );
        unrelatedTrack.publish(t0.plusSeconds(2));
        trackStore.putTrack(privTrack);
        trackStore.putTrack(unrelatedTrack);

        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        var initTrackRev = pkgStore.enqueueRevocationIdempotent("track:" + privTrackId + ":epoch:1", "TRACK", "track:" + privTrackId, 1L, t0.plusSeconds(2));
        var initEntryRev = pkgStore.enqueueRevocationIdempotent("entry:" + entryId + ":init", "ENTRY", "entry:" + entryId, 1L, t0.plusSeconds(2));
        pkgStore.seedAcknowledgedForTest(initTrackRev.eventId(), t0.plusSeconds(3));
        pkgStore.seedAcknowledgedForTest(initEntryRev.eventId(), t0.plusSeconds(3));
        InMemoryMonotonicKv kv = new InMemoryMonotonicKv();
        kv.upsertRevocationFloorIfNewer("track:" + privTrackId, 1L, 1L, t0.plusSeconds(3));
        kv.upsertRevocationFloorIfNewer("entry:" + entryId, 1L, 1L, t0.plusSeconds(3));

        HybridHlsPlaybackProperties playProps = new HybridHlsPlaybackProperties();
        playProps.setEnabled(true);
        playProps.setActiveKeyId("k1");
        playProps.setSigningKeys(Map.of("k1", "archive-test-secret-0123456789abcdef"));
        playProps.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");
        playProps.setTokenTtl(Duration.ofSeconds(180));
        HlsPlaybackTokenService tokenService = new HlsPlaybackTokenService(playProps);

        String pfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, privAssetId, 1, UUID.randomUUID(),
                com.universe.media.application.ports.storage.HlsStorageKeyFormat.V2
        ).value();
        var epoch1Token = tokenService.issuePrivateAudioToken(UUID.randomUUID(), entryId, privTrackId, privAssetId, pfx, 1L, t0.plusSeconds(5));
        assertThat(tokenService.verifyToken(epoch1Token.compactToken(), 1L, t0.plusSeconds(10)).revocationEpoch()).isEqualTo(1L);

        HybridHlsTrackLifecycleCoordinator coordinator = new HybridHlsTrackLifecycleCoordinator(pkgStore, dualStoragePort, null);
        ManageScreenEntryTracksUseCase tracksUseCaseReal = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, trackStore, org.mockito.Mockito.mock(ScreenEntrySubtitleRepositoryPort.class),
                trackMediaContractPort, new ScreenHlsTrackTransitionAdapter(coordinator)
        );

        // Archive rollback test: if outbox enqueue fails inside archive, track archive MUST NOT persist committed state
        pkgStore.failNextEnqueue = true;
        assertThatThrownBy(() -> trackStore.runAtomic(() -> tracksUseCaseReal.archiveAudioTrack(titleId, entryId, privTrackId)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(trackStore.findById(privTrackId).orElseThrow().getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(trackStore.findById(privTrackId).orElseThrow().getRevocationEpoch()).isEqualTo(1L);
        assertThat(pkgStore.outbox).hasSize(2);

        // Archive succeeds: bumps epoch 1->2, enqueues track:<tid>:epoch:2 cleanly, stops new issuance immediately!
        ScreenEntryAudioTrackDTO archivedDto = tracksUseCaseReal.archiveAudioTrack(titleId, entryId, privTrackId);
        assertThat(archivedDto.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(archivedDto.revocationEpoch()).isEqualTo(2L);
        assertThat(pkgStore.outbox.values()).anyMatch(r -> ("track:" + privTrackId + ":epoch:2").equals(r.idempotencyKey()) && r.revokedBeforeEpoch() == 2L);

        // New token issuance / entitlement stops immediately from DB state even before KV sync!
        FailClosedDefaultScreenTrackEntitlementAdapter entitlement = new FailClosedDefaultScreenTrackEntitlementAdapter();
        assertThat(entitlement.evaluateAudioTrackAccess(title, entry, trackStore.findById(privTrackId).orElseThrow(), UUID.randomUUID()))
                .isEqualTo(ScreenTrackEntitlementDecision.DENIED);

        // Duplicate archive request is idempotent: epoch stays 2, unrelated track unaffected
        ScreenEntryAudioTrackDTO dupArchive = tracksUseCaseReal.archiveAudioTrack(titleId, entryId, privTrackId);
        assertThat(dupArchive.revocationEpoch()).isEqualTo(2L);
        assertThat(trackStore.findById(otherTrackId).orElseThrow().getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(trackStore.findById(otherTrackId).orElseThrow().getRevocationEpoch()).isEqualTo(1L);

        // Simulate outbox dispatch to KV -> once KV receives floor 2, old epoch-1 token is rejected!
        HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(pkgStore, kv, 5);
        dispatcher.dispatchDueBatch(10, Instant.now().plusSeconds(30));
        long kvFloor = kv.floors.get("track:" + privTrackId);
        assertThat(kvFloor).isEqualTo(2L);
        assertThatThrownBy(() -> tokenService.verifyToken(epoch1Token.compactToken(), kvFloor, t0.plusSeconds(31)))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void adminControllerDelegatesTrackOperationsAndMapsValidationErrorsCleanly() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();

        ScreenEntryAudioTrackDTO sampleDto = new ScreenEntryAudioTrackDTO(
                trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Long tieng VIP",
                ScreenTrackAccessMode.PRIVATE, com.universe.screen.domain.ScreenTrackPublicationStatus.DRAFT,
                false, 1, 1L, t0, t0
        );
        ManageScreenTrackVisibilityTransitionUseCase transitionUseCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, audioTrackRepository, trackMediaContractPort, screenHlsTrackTransitionPort,
                new InMemoryDurableTransitionJournal(), (org.springframework.transaction.support.TransactionTemplate) null
        );
        AdminScreenEntryTrackController controller = new AdminScreenEntryTrackController(tracksUseCase, transitionUseCase);

        when(tracksUseCase.attachAudioTrack(titleId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Long tieng VIP", ScreenTrackAccessMode.PRIVATE, false, 1))
                .thenReturn(sampleDto);

        var resp = controller.attachAudioTrack(
                titleId, entryId,
                new AdminScreenEntryTrackController.AttachAudioTrackRequest(
                        assetId, ScreenTrackKind.DUBBED, "vi", "Long tieng VIP", ScreenTrackAccessMode.PRIVATE, false, 1
                )
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().accessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);

        var errResp = controller.handleBadRequest(new IllegalArgumentException("bad track"));
        assertThat(errResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void enforcesExactTargetReadyPackageValidationBeforeScreenCommitAndSourceSupersession() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();
        UUID targetPkgUuid = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal();
        AtomicReference<ScreenHlsTrackTransitionPort.OptionalPackageSummary> targetSummaryRef = new AtomicReference<>();
        AtomicReference<Optional<ScreenTrackMediaContractPort.ActiveAssetVersionInfo>> activeAssetRef = new AtomicReference<>();
        AtomicReference<ScreenHlsTrackTransitionPort.TransitionOutcome> storageOutcomeRef = new AtomicReference<>();
        AtomicBoolean supersedeCalled = new AtomicBoolean(false);

        ScreenHlsTrackTransitionPort port = new ScreenHlsTrackTransitionPort() {
            @Override
            public TransitionOutcome transitionTrackStorage(UUID tId, UUID eId, UUID aId, int ver, ScreenTrackAccessMode mode, long ep, Instant req) {
                return storageOutcomeRef.get();
            }

            @Override
            public boolean isVisibilityTransitionsEnabled() {
                return true;
            }

            @Override
            public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber) {
                return true;
            }

            @Override
            public boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber) {
                return false;
            }

            @Override
            public boolean hasAnyPublicPackageExposure(UUID audioAssetId) {
                return false;
            }

            @Override
            public OptionalPackageSummary findReadyPackage(UUID aId, int ver, String dest) {
                if ("PRIVATE_HLS".equals(dest)) {
                    return new OptionalPackageSummary(privPkgId, UUID.randomUUID(), assetId, 1, "PRIVATE_HLS", "READY", null);
                }
                return targetSummaryRef.get();
            }

            @Override
            public boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt) {
                supersedeCalled.set(true);
                return true;
            }

            @Override
            public void ensurePrivateTrackRevocationInitialized(UUID tId, UUID eId, long rev, Instant now) {
            }
        };

        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO")).thenAnswer(inv -> activeAssetRef.get());

        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort, port, journal, null,
                java.time.Clock.fixed(t0, java.time.ZoneOffset.UTC), "test-inst-1"
        );

        Runnable reset = () -> {
            ScreenEntryAudioTrack t = ScreenEntryAudioTrack.createDraft(
                    trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0
            );
            t.publish(t0.plusSeconds(1));
            trackStore.reset(t);
            journal.clear();
            supersedeCalled.set(false);
            activeAssetRef.set(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 1, false)));
            storageOutcomeRef.set(new ScreenHlsTrackTransitionPort.TransitionOutcome(
                    true, "COMPLETED", "PUBLIC_HLS", targetPkgUuid, privPkgId,
                    "objects/hls/audio/" + assetId + "/v1/" + targetPkgUuid + "/", true, true, false, null, "ok"
            ));
            targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                    UUID.randomUUID(), targetPkgUuid, assetId, 1, "PUBLIC_HLS", "READY", null
            ));
        };

        // Case 1: Target missing
        reset.run();
        targetSummaryRef.set(null);
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-missing", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_MISSING");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(supersedeCalled.get()).isFalse();

        // Case 2: Target UUID missing in storage outcome
        reset.run();
        storageOutcomeRef.set(new ScreenHlsTrackTransitionPort.TransitionOutcome(
                true, "COMPLETED", "PUBLIC_HLS", null, privPkgId, "objects/hls/audio/x/", true, true, false, null, "missing uuid"
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-null-uuid", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_UUID_MISSING");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(supersedeCalled.get()).isFalse();

        // Case 3: Target UUID mismatch
        reset.run();
        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                UUID.randomUUID(), UUID.randomUUID(), assetId, 1, "PUBLIC_HLS", "READY", null
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-uuid-mismatch", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_IDENTITY_MISMATCH");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(supersedeCalled.get()).isFalse();

        // Case 4: Target superseded during copy
        reset.run();
        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                UUID.randomUUID(), targetPkgUuid, assetId, 1, "PUBLIC_HLS", "SUPERSEDED", null
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-sup", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_NOT_READY");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(supersedeCalled.get()).isFalse();

        // Case 5: Target wrong destination
        reset.run();
        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                UUID.randomUUID(), targetPkgUuid, assetId, 1, "PRIVATE_HLS", "READY", null
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-wrong-dest", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_DESTINATION_MISMATCH");
        assertThat(supersedeCalled.get()).isFalse();

        // Case 6: Target wrong asset
        reset.run();
        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                UUID.randomUUID(), targetPkgUuid, UUID.randomUUID(), 1, "PUBLIC_HLS", "READY", null
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-wrong-asset", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_ASSET_MISMATCH");
        assertThat(supersedeCalled.get()).isFalse();

        // Case 7: Target wrong version
        reset.run();
        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                UUID.randomUUID(), targetPkgUuid, assetId, 2, "PUBLIC_HLS", "READY", null
        ));
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-wrong-ver", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TARGET_PACKAGE_VERSION_MISMATCH");
        assertThat(supersedeCalled.get()).isFalse();

        // Case 8: Source MediaAsset archived during copy
        reset.run();
        activeAssetRef.set(Optional.empty());
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-archived-asset", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("SOURCE_ASSET_VERSION_UNAVAILABLE");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(supersedeCalled.get()).isFalse();

        // Case 9: Valid exact READY target succeeds and flips track + supersedes source
        reset.run();
        var ok = useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "s1-ok", null);
        assertThat(ok.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(supersedeCalled.get()).isTrue();
    }

    @Test
    void reconcilesScreenCommittedSafelyWithTargetRevalidationAndConcurrencyFencing() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();
        UUID pubPkgUuid = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal();
        AtomicReference<ScreenHlsTrackTransitionPort.OptionalPackageSummary> targetSummaryRef = new AtomicReference<>();
        AtomicReference<Optional<ScreenTrackMediaContractPort.ActiveAssetVersionInfo>> activeAssetRef = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger supersedeCalls = new java.util.concurrent.atomic.AtomicInteger();
        AtomicBoolean returnFalseOnSupersede = new AtomicBoolean(false);
        AtomicReference<CountDownLatch> enteredSupersedeLatch = new AtomicReference<>();
        AtomicReference<CountDownLatch> releaseSupersedeLatch = new AtomicReference<>();

        ScreenHlsTrackTransitionPort port = new ScreenHlsTrackTransitionPort() {
            @Override
            public TransitionOutcome transitionTrackStorage(UUID tId, UUID eId, UUID aId, int ver, ScreenTrackAccessMode mode, long ep, Instant req) {
                return new TransitionOutcome(
                        true, "COMPLETED", "PUBLIC_HLS", pubPkgUuid, privPkgId,
                        "objects/hls/audio/" + assetId + "/v1/" + pubPkgUuid + "/", true, true, false, null, "ok"
                );
            }

            @Override
            public boolean isVisibilityTransitionsEnabled() { return true; }

            @Override
            public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber) { return true; }

            @Override
            public boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber) { return false; }

            @Override
            public boolean hasAnyPublicPackageExposure(UUID audioAssetId) { return false; }

            @Override
            public OptionalPackageSummary findReadyPackage(UUID aId, int ver, String dest) {
                if ("PRIVATE_HLS".equals(dest)) {
                    return new OptionalPackageSummary(privPkgId, UUID.randomUUID(), assetId, 1, "PRIVATE_HLS", "READY", null);
                }
                return targetSummaryRef.get();
            }

            @Override
            public boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt) {
                CountDownLatch entered = enteredSupersedeLatch.get();
                if (entered != null) entered.countDown();
                CountDownLatch release = releaseSupersedeLatch.get();
                if (release != null) {
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                }
                if (returnFalseOnSupersede.getAndSet(false)) {
                    return false;
                }
                supersedeCalls.incrementAndGet();
                return true;
            }

            @Override
            public void ensurePrivateTrackRevocationInitialized(UUID tId, UUID eId, long rev, Instant now) {}
        };

        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO")).thenAnswer(inv -> activeAssetRef.get());

        ManageScreenTrackVisibilityTransitionUseCase reconcilerA = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort, port, journal, null,
                java.time.Clock.fixed(t0.plusSeconds(10), java.time.ZoneOffset.UTC), "rec-A"
        );
        ManageScreenTrackVisibilityTransitionUseCase reconcilerB = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort, port, journal, null,
                java.time.Clock.fixed(t0.plusSeconds(10), java.time.ZoneOffset.UTC), "rec-B"
        );

        java.util.function.Consumer<String> seedScreenCommitted = key -> {
            ScreenEntryAudioTrack committedTrack = ScreenEntryAudioTrack.rehydrate(
                    trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub",
                    ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, false, 1, 1L, t0, t0.plusSeconds(5)
            );
            trackStore.reset(committedTrack);
            journal.clear();
            supersedeCalls.set(0);
            returnFalseOnSupersede.set(false);
            enteredSupersedeLatch.set(null);
            releaseSupersedeLatch.set(null);
            activeAssetRef.set(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 1, true)));
            targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(
                    UUID.randomUUID(), pubPkgUuid, assetId, 1, "PUBLIC_HLS", "READY", null
            ));
            var rec = journal.beginStagedTransition(
                    key, titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC, privPkgId, "PUBLIC_HLS", "origin", t0.plusSeconds(120), t0
            );
            journal.markScreenCommittedInCurrentTx(rec.transitionId(), "origin", rec.claimGeneration(), privPkgId, pubPkgUuid, "objects/hls/audio/" + assetId + "/v1/" + pubPkgUuid + "/", t0.plusSeconds(5));
        };

        // 1-4: Missing target, UUID mismatch, superseded target, source version changed -> ALL block without superseding or marking COMPLETED!
        seedScreenCommitted.accept("rec-missing");
        targetSummaryRef.set(null);
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("TARGET_PACKAGE_MISSING");
        assertThat(supersedeCalls.get()).isZero();
        assertThat(journal.findByIdempotencyKey("rec-missing").orElseThrow().phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(UUID.randomUUID(), UUID.randomUUID(), assetId, 1, "PUBLIC_HLS", "READY", null));
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("TARGET_PACKAGE_IDENTITY_MISMATCH");

        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(UUID.randomUUID(), pubPkgUuid, assetId, 1, "PUBLIC_HLS", "SUPERSEDED", null));
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("TARGET_PACKAGE_NOT_READY");

        targetSummaryRef.set(new ScreenHlsTrackTransitionPort.OptionalPackageSummary(UUID.randomUUID(), pubPkgUuid, assetId, 1, "PUBLIC_HLS", "READY", null));
        activeAssetRef.set(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 2, true)));
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("SOURCE_ASSET_VERSION_CHANGED");
        assertThat(supersedeCalls.get()).isZero();

        // 5-7: Finalization returns false -> stays SCREEN_COMMITTED -> markCompleted fails -> retry succeeds idempotently with zero duplicate supersession
        seedScreenCommitted.accept("rec-retry");
        returnFalseOnSupersede.set(true);
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("SOURCE_SUPERSESSION_FAILED");
        assertThat(journal.findByIdempotencyKey("rec-retry").orElseThrow().phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        journal.failNextMarkCompleted = true;
        assertThatThrownBy(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(IllegalStateException.class);
        assertThat(journal.findByIdempotencyKey("rec-retry").orElseThrow().phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        var done = reconcilerA.reconcilePendingTransition(titleId, entryId, trackId);
        assertThat(done.transitionStatus()).isEqualTo("COMPLETED");
        int callsAfterDone = supersedeCalls.get();
        var dupRetry = reconcilerA.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "rec-retry", null);
        assertThat(dupRetry.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(supersedeCalls.get()).isEqualTo(callsAfterDone);

        // 8: Two concurrent reconcilers: ONLY ONE calls finalizeSourcePackageSupersession!
        seedScreenCommitted.accept("rec-concurrent");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        enteredSupersedeLatch.set(entered);
        releaseSupersedeLatch.set(release);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> fA = pool.submit(() -> reconcilerA.reconcilePendingTransition(titleId, entryId, trackId).transitionStatus());
            entered.await(5, TimeUnit.SECONDS);
            Future<String> fB = pool.submit(() -> {
                try {
                    return reconcilerB.reconcilePendingTransition(titleId, entryId, trackId).transitionStatus();
                } catch (ScreenTrackTransitionBlockedException ex) {
                    return "BLOCKED:" + ex.getErrorCode();
                }
            });
            String bOut = fB.get(5, TimeUnit.SECONDS);
            release.countDown();
            assertThat(fA.get(5, TimeUnit.SECONDS)).isEqualTo("COMPLETED");
            assertThat(bOut).isEqualTo("BLOCKED:CONCURRENT_TRANSITION_IN_PROGRESS");
            assertThat(supersedeCalls.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void preservesSharedMediaAssetAcrossMultipleScreenEntriesAndConcurrentTransitions() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entry1Id = UUID.randomUUID();
        UUID entry2Id = UUID.randomUUID();
        UUID track1Id = UUID.randomUUID();
        UUID track2Id = UUID.randomUUID();
        UUID sharedAudioAssetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID video1AssetId = UUID.randomUUID();
        UUID video2AssetId = UUID.randomUUID();
        UUID sharedVideoPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        title.publish(t0);
        ScreenEntry entry1 = ScreenEntry.createDraft(entry1Id, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, video1AssetId, null, 60L, t0);
        entry1.publish(t0);
        ScreenEntry entry2 = ScreenEntry.createDraft(entry2Id, titleId, "ep2", ScreenEntryType.EPISODE, 2, "Ep 2", null, video2AssetId, null, 60L, t0);
        entry2.publish(t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entry1Id)).thenReturn(Optional.of(entry1));
        when(entryRepository.findById(entry2Id)).thenReturn(Optional.of(entry2));
        when(entryRepository.findPublishedById(entry2Id)).thenReturn(Optional.of(entry2));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal();
        PlatformTransactionManager txManager = new SimpleLocalTxManager();
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        UUID privPkgId = UUID.randomUUID();
        UUID privPkgUuid = UUID.randomUUID();
        HlsTypedPackageManifest privManifest = sampleAudioManifest(sharedAudioAssetId, 1, privPkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
        pkgStore.reset(new TrackPackageRecord(
                privPkgId, sharedAudioAssetId, versionId, 1, privPkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", privManifest.identity().basePrefix().value(), privManifest.identity().entryManifestKey().value(),
                privManifest.entryManifestSha256().value(), sharedVideoPkgId, 6, 120.0, 48000, 2, "[]",
                HlsTypedPackageManifestJsonCodec.serialize(privManifest), privManifest.totalSizeBytes(), privManifest.objectCount(), "READY", t0, t0, t0
        ));
        UUID sharedVideoPkgUuid = UUID.randomUUID();
        String sharedVideoPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, video2AssetId, 1, sharedVideoPkgUuid,
                com.universe.media.application.ports.storage.HlsStorageKeyFormat.V2
        ).value();
        pkgStore.saveNewReadyPackage(new TrackPackageRecord(
                sharedVideoPkgId, video2AssetId, UUID.randomUUID(), 1, sharedVideoPkgUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", sharedVideoPfx,
                sharedVideoPfx + "master.m3u8", "b".repeat(64),
                null, 6, 60.0, null, null, "[{\"tier\":\"720p\",\"bandwidth\":2000000}]", null, 5000L, 4, "READY", t0, t0, t0,
                null, null, com.universe.media.domain.HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        ));

        java.util.concurrent.atomic.AtomicInteger audioVer = new java.util.concurrent.atomic.AtomicInteger(1);
        when(trackMediaContractPort.lockAndValidateAudioAsset(sharedAudioAssetId)).thenAnswer(inv ->
                new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(sharedAudioAssetId, audioVer.get(), "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(sharedAudioAssetId, "AUDIO")).thenAnswer(inv ->
                Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(sharedAudioAssetId, audioVer.get(), true)));
        when(trackMediaContractPort.findActiveAssetVersion(video2AssetId, "VIDEO")).thenReturn(
                Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(video2AssetId, 1, true)));

        ScreenEntryAudioTrack t1 = ScreenEntryAudioTrack.createDraft(track1Id, entry1Id, sharedAudioAssetId, ScreenTrackKind.DUBBED, "vi", "Dub 1", ScreenTrackAccessMode.PRIVATE, false, 1, t0);
        t1.publish(t0.plusSeconds(1));
        ScreenEntryAudioTrack t2 = ScreenEntryAudioTrack.createDraft(track2Id, entry2Id, sharedAudioAssetId, ScreenTrackKind.DUBBED, "vi", "Dub 2", ScreenTrackAccessMode.PRIVATE, false, 1, t0);
        t2.publish(t0.plusSeconds(1));
        trackStore.putTrack(t1);
        trackStore.putTrack(t2);

        // Revocation ACK initialized for Entry 2 private track
        var rT2 = pkgStore.enqueueRevocationIdempotent("track:" + track2Id + ":epoch:1", "TRACK", "track:" + track2Id, 1L, t0);
        var rE2 = pkgStore.enqueueRevocationIdempotent("entry:" + entry2Id + ":init", "ENTRY", "entry:" + entry2Id, 1L, t0);
        pkgStore.seedAcknowledgedForTest(rT2.eventId(), t0.plusSeconds(1));
        pkgStore.seedAcknowledgedForTest(rE2.eventId(), t0.plusSeconds(1));

        HlsDualDestinationStoragePort storageStub = org.mockito.Mockito.mock(HlsDualDestinationStoragePort.class);
        when(storageStub.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(20)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        HybridHlsTrackLifecycleCoordinator coordinator =
                offlineContractCoordinator(pkgStore, storageStub, txTemplate, new AtomicBoolean(false));
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordinator), journal, txTemplate
        );

        // 1. Entry 1 transitions PRIVATE -> PUBLIC: Entry 2 is STILL PRIVATE, so shared PRIVATE_HLS package MUST stay READY!
        var res1 = useCase.transitionAudioTrackAccessMode(titleId, entry1Id, track1Id, ScreenTrackAccessMode.PUBLIC, "shared-e1", null);
        assertThat(res1.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(trackStore.findById(track1Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(trackStore.findById(track2Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(pkgStore.byId.get(privPkgId).status()).isEqualTo("READY");
        assertThat(pkgStore.findReadyPackage(sharedAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isPresent();

        // 2. Entry 2 retains valid authorized private playback!
        HybridHlsPlaybackProperties playProps = new HybridHlsPlaybackProperties();
        playProps.setEnabled(true);
        playProps.setActiveKeyId("k1");
        playProps.setSigningKeys(Map.of("k1", "shared-test-signing-key-0123456789ab"));
        playProps.setPublicCdnBaseUrl("https://cdn.kiemlai.vn");
        playProps.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");
        com.universe.media.application.hls.MediaHlsPlaybackContractService playbackSvc =
                new com.universe.media.application.hls.MediaHlsPlaybackContractService(playProps, pkgStore, new HlsPlaybackTokenService(playProps));
        UUID entitledUser = UUID.randomUUID();
        com.universe.screen.application.ports.ScreenTrackEntitlementPort entitlement = new com.universe.screen.application.ports.ScreenTrackEntitlementPort() {
            @Override
            public ScreenTrackEntitlementDecision evaluateAudioTrackAccess(ScreenTitle t, ScreenEntry e, ScreenEntryAudioTrack tr, UUID viewer) {
                if (tr.getAccessMode() == ScreenTrackAccessMode.PUBLIC) return ScreenTrackEntitlementDecision.PUBLIC;
                return entitledUser.equals(viewer) ? ScreenTrackEntitlementDecision.ENTITLED : ScreenTrackEntitlementDecision.DENIED;
            }
            @Override
            public ScreenTrackEntitlementDecision evaluateSubtitleAccess(ScreenTitle t, ScreenEntry e, com.universe.screen.domain.ScreenEntrySubtitle s, UUID viewer) {
                return ScreenTrackEntitlementDecision.PUBLIC;
            }
        };
        GetScreenHybridPlaybackUseCase playbackUseCase = new GetScreenHybridPlaybackUseCase(
                titleRepository, entryRepository, trackStore, org.mockito.Mockito.mock(ScreenEntrySubtitleRepositoryPort.class),
                entitlement, new com.universe.screen.infrastructure.media.ScreenHybridPlaybackAdapter(playbackSvc), trackMediaContractPort
        );
        assertThat(playbackUseCase.getAuthorizedMasterPlaylist(entry2Id, entitledUser)).isPresent()
                .get().asString().contains("https://audio.kiemlai.vn/t/");

        // 3. Replacing MediaAsset version v1 -> v2 does not silently remap Entry 2 (remains PRIVATE v1 track config) and prevents stale v1 playback
        audioVer.set(2);
        assertThat(playbackUseCase.getAuthorizedMasterPlaylist(entry2Id, entitledUser)).isEmpty();
        assertThat(trackStore.findById(track2Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        audioVer.set(1);

        // 4. Failed transition on Entry 1 preserves BOTH Entry 1 & Entry 2 (PRIVATE_HLS stays READY)
        trackStore.failNextSaveWithConflict = true;
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entry2Id, track2Id, ScreenTrackAccessMode.PUBLIC, "shared-fail", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class);
        assertThat(trackStore.findById(track2Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(pkgStore.byId.get(privPkgId).status()).isEqualTo("READY");

        // 5. Concurrent transitions involving two tracks on the SAME shared audio asset stay safe & finalize supersession when last PRIVATE completes
        ScreenEntryAudioTrack t1Reset = ScreenEntryAudioTrack.createDraft(track1Id, entry1Id, sharedAudioAssetId, ScreenTrackKind.DUBBED, "vi", "Dub 1", ScreenTrackAccessMode.PRIVATE, false, 1, t0);
        t1Reset.publish(t0.plusSeconds(1));
        ScreenEntryAudioTrack t2Reset = ScreenEntryAudioTrack.createDraft(track2Id, entry2Id, sharedAudioAssetId, ScreenTrackKind.DUBBED, "vi", "Dub 2", ScreenTrackAccessMode.PRIVATE, false, 1, t0);
        t2Reset.publish(t0.plusSeconds(1));
        trackStore.putTrack(t1Reset);
        trackStore.putTrack(t2Reset);
        journal.clear();
        pkgStore.reset(new TrackPackageRecord(
                privPkgId, sharedAudioAssetId, versionId, 1, privPkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", privManifest.identity().basePrefix().value(), privManifest.identity().entryManifestKey().value(),
                privManifest.entryManifestSha256().value(), sharedVideoPkgId, 6, 120.0, 48000, 2, "[]",
                HlsTypedPackageManifestJsonCodec.serialize(privManifest), privManifest.totalSizeBytes(), privManifest.objectCount(), "READY", t0, t0, t0
        ));

        CountDownLatch sharedReady = new CountDownLatch(2);
        CountDownLatch sharedGo = new CountDownLatch(1);
        var sharedPool = Executors.newFixedThreadPool(2);
        try {
            Future<String> c1 = sharedPool.submit(() -> {
                sharedReady.countDown();
                sharedGo.await(5, TimeUnit.SECONDS);
                return useCase.transitionAudioTrackAccessMode(titleId, entry1Id, track1Id, ScreenTrackAccessMode.PUBLIC, "conc-e1", null).transitionStatus();
            });
            Future<String> c2 = sharedPool.submit(() -> {
                sharedReady.countDown();
                sharedGo.await(5, TimeUnit.SECONDS);
                return useCase.transitionAudioTrackAccessMode(titleId, entry2Id, track2Id, ScreenTrackAccessMode.PUBLIC, "conc-e2", null).transitionStatus();
            });
            sharedReady.await(5, TimeUnit.SECONDS);
            sharedGo.countDown();
            assertThat(c1.get(5, TimeUnit.SECONDS)).isEqualTo("COMPLETED");
            assertThat(c2.get(5, TimeUnit.SECONDS)).isEqualTo("COMPLETED");
        } finally {
            sharedPool.shutdownNow();
        }
        assertThat(trackStore.findById(track1Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(trackStore.findById(track2Id).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        // Preserve-source policy (Section 5): global READY PRIVATE_HLS package stays READY and immutable!
        assertThat(pkgStore.byId.get(privPkgId).status()).isEqualTo("READY");
        verify(storageStub, never()).verifyRemoteTypedPackage(any());

        // Archived track referencing same shared audio asset NEVER breaks sibling entry playback!
        ScreenEntryAudioTrack archivedCheck = trackStore.findById(track2Id).orElseThrow();
        archivedCheck.archive(t0.plusSeconds(40));
        trackStore.putTrack(archivedCheck);
        assertThat(pkgStore.findReadyPackage(sharedAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isPresent();
        assertThat(pkgStore.byId.get(privPkgId).status()).isEqualTo("READY");
    }

    @Test
    void recoversInterruptedStagedCopyLeasesSafelyWithoutStealingOrDeleting() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal(t0);
        TransactionTemplate txTemplate = new TransactionTemplate(new SimpleLocalTxManager());

        java.util.concurrent.atomic.AtomicReference<Instant> clockNow = new java.util.concurrent.atomic.AtomicReference<>(t0);
        java.time.Clock mutableClock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() {
                Instant cur = clockNow.get();
                journal.clockNow = cur;
                return cur;
            }
        };

        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO"))
                .thenReturn(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 1, false)));

        HlsDualDestinationStoragePort storageStub = org.mockito.Mockito.mock(HlsDualDestinationStoragePort.class);
        when(storageStub.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(30)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        HybridHlsTrackLifecycleCoordinator coordinator =
                offlineContractCoordinator(pkgStore, storageStub, txTemplate, new AtomicBoolean(false));
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordinator), journal, txTemplate, mutableClock, "worker-A"
        );

        Runnable resetTrackAndPriv = () -> {
            ScreenEntryAudioTrack t = ScreenEntryAudioTrack.createDraft(
                    trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0
            );
            t.publish(t0.plusSeconds(1));
            trackStore.reset(t);
            journal.clear();
            clockNow.set(t0);
            journal.clockNow = t0;
            UUID privPkgUuid = UUID.randomUUID();
            HlsTypedPackageManifest m = sampleAudioManifest(assetId, 1, privPkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
            pkgStore.reset(new TrackPackageRecord(
                    privPkgId, assetId, versionId, 1, privPkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                    "r2-hls", "kiemlai-priv", m.identity().basePrefix().value(), m.identity().entryManifestKey().value(),
                    m.entryManifestSha256().value(), null, 6, 120.0, 48000, 2, "[]",
                    HlsTypedPackageManifestJsonCodec.serialize(m), m.totalSizeBytes(), m.objectCount(), "READY", t0, t0, t0
            ));
        };

        // 1. Active STAGED_COPY lease MUST NOT be stolen by duplicate key, new key, or reconcilePendingTransition
        resetTrackAndPriv.run();
        journal.beginStagedTransition(
                "active-copy", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                privPkgId, "PUBLIC_HLS", "worker-active", t0.plusSeconds(120), t0
        );
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "active-copy", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("CONCURRENT_TRANSITION_IN_PROGRESS");
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "brand-new-key", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("CONCURRENT_TRANSITION_IN_PROGRESS");
        assertThatThrownBy(() -> useCase.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("CONCURRENT_TRANSITION_IN_PROGRESS");

        // 2. Lease expired during incomplete PUBLIC copy -> reconcilePendingTransition moves cleanly to BLOCKED with priorPublic=true, no COMPLETED, no auto-publish
        clockNow.set(t0.plusSeconds(180));
        journal.clockNow = t0.plusSeconds(180);
        var diag = useCase.reconcilePendingTransition(titleId, entryId, trackId);
        assertThat(diag.transitionStatus()).isEqualTo("BLOCKED");
        assertThat(diag.errorCode()).isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");
        assertThat(diag.priorPublicUrlsRemainAccessible()).isTrue();
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);

        // Retrying the SAME interrupted key after lease expiry remains cleanly BLOCKED (never marks COMPLETED)
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "active-copy", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode()).isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");

        // Fresh authorized key now succeeds cleanly because BLOCKED released one-inflight lock!
        var retryFresh = useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "retry-fresh-ok", null);
        assertThat(retryFresh.transitionStatus()).isEqualTo("COMPLETED");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);

        // 3. Crash AFTER remote verification (target READY in DB) before Screen commit + expired lease -> BLOCKED (no auto-publish!), fresh retry still works
        resetTrackAndPriv.run();
        UUID stagedTargetUuid = UUID.randomUUID();
        HlsTypedPackageManifest pubM = sampleAudioManifest(assetId, 1, stagedTargetUuid, HlsStorageDestination.PUBLIC_HLS, "kiemlai-pub");
        pkgStore.saveNewReadyPackage(new TrackPackageRecord(
                UUID.randomUUID(), assetId, versionId, 1, stagedTargetUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", pubM.identity().basePrefix().value(), pubM.identity().entryManifestKey().value(),
                pubM.entryManifestSha256().value(), null, 6, 120.0, 48000, 2, "[]",
                HlsTypedPackageManifestJsonCodec.serialize(pubM), pubM.totalSizeBytes(), pubM.objectCount(), "READY", t0, t0, t0
        ));
        var crashedPostVerify = journal.beginStagedTransition(
                "post-verify-crash", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                privPkgId, "PUBLIC_HLS", "worker-crashed", t0.plusSeconds(60), t0
        );
        journal.recordStagedTargetOutcome(crashedPostVerify.transitionId(), "worker-crashed", crashedPostVerify.claimGeneration(), privPkgId, stagedTargetUuid, pubM.identity().basePrefix().value(), "PUBLIC_HLS", t0.plusSeconds(10));
        clockNow.set(t0.plusSeconds(120));
        journal.clockNow = t0.plusSeconds(120);
        var diagPostVerify = useCase.reconcilePendingTransition(titleId, entryId, trackId);
        assertThat(diagPostVerify.transitionStatus()).isEqualTo("BLOCKED");
        assertThat(diagPostVerify.errorCode()).isEqualTo("STAGED_COPY_ABANDONED_UNCOMMITTED");
        assertThat(diagPostVerify.storageOutcome().activePackageUuid()).isEqualTo(stagedTargetUuid);
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);

        // 4. Concurrent recovery attempts on expired STAGED_COPY: only one recovers cleanly, concurrent loser fails closed
        resetTrackAndPriv.run();
        journal.beginStagedTransition(
                "conc-rec-key", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                privPkgId, "PUBLIC_HLS", "worker-crashed", t0.plusSeconds(30), t0
        );
        clockNow.set(t0.plusSeconds(60));
        journal.clockNow = t0.plusSeconds(60);
        CountDownLatch recReady = new CountDownLatch(2);
        CountDownLatch recGo = new CountDownLatch(1);
        var recPool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r1 = recPool.submit(() -> {
                recReady.countDown();
                recGo.await(5, TimeUnit.SECONDS);
                try {
                    return useCase.reconcilePendingTransition(titleId, entryId, trackId).transitionStatus();
                } catch (ScreenTrackTransitionBlockedException ex) {
                    return "ERR:" + ex.getErrorCode();
                }
            });
            Future<String> r2 = recPool.submit(() -> {
                recReady.countDown();
                recGo.await(5, TimeUnit.SECONDS);
                try {
                    return useCase.reconcilePendingTransition(titleId, entryId, trackId).transitionStatus();
                } catch (ScreenTrackTransitionBlockedException ex) {
                    return "ERR:" + ex.getErrorCode();
                }
            });
            recReady.await(5, TimeUnit.SECONDS);
            recGo.countDown();
            List<String> recOutcomes = List.of(r1.get(5, TimeUnit.SECONDS), r2.get(5, TimeUnit.SECONDS));
            long blockedCount = recOutcomes.stream().filter("BLOCKED"::equals).count();
            List<String> rejectedOutcomes = recOutcomes.stream().filter(o -> !"BLOCKED".equals(o)).toList();
            assertThat(blockedCount)
                    .as("Exactly one concurrent recovery worker must complete recovery to BLOCKED, got: %s", recOutcomes)
                    .isEqualTo(1L);
            assertThat(rejectedOutcomes)
                    .as("Losing concurrent recovery worker must fail closed with a contractually valid error code, got: %s", recOutcomes)
                    .hasSize(1)
                    .allMatch(code -> "ERR:NO_INCOMPLETE_TRANSITION".equals(code)
                            || "ERR:CONCURRENT_TRANSITION_IN_PROGRESS".equals(code));
        } finally {
            recPool.shutdown();
            if (!recPool.awaitTermination(5, TimeUnit.SECONDS)) {
                recPool.shutdownNow();
                assertThat(recPool.awaitTermination(5, TimeUnit.SECONDS))
                        .as("Concurrent recovery worker executor must terminate cleanly")
                        .isTrue();
            }
        }

        // Verify final track and journal state after concurrent recovery race (no visibility flip, single recovery transition)
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        var finalRec = journal.findByIdempotencyKey("conc-rec-key").orElseThrow();
        assertThat(finalRec.phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.BLOCKED);
        assertThat(finalRec.errorCode()).isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");
        assertThat(finalRec.leaseExpiresAt()).isNull();
        assertThat(finalRec.claimGeneration()).isEqualTo(3L);
        assertThat(journal.findLatestIncompleteForTrack(trackId)).isEmpty();
        assertThatThrownBy(() -> useCase.reconcilePendingTransition(titleId, entryId, trackId))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("NO_INCOMPLETE_TRANSITION");

        // 5. Verify ZERO S3 DELETE methods were ever invoked on storageStub
        org.mockito.Mockito.verifyNoMoreInteractions(storageStub);
    }

    @Test
    void enforcesPublicDestinationPublicationBoundaryForDefaultDraftAndAbortedCommits() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal();
        HlsDualDestinationStoragePort storageStub = org.mockito.Mockito.mock(HlsDualDestinationStoragePort.class);

        UUID privPkgUuid = UUID.randomUUID();
        HlsTypedPackageManifest m = sampleAudioManifest(assetId, 1, privPkgUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
        pkgStore.reset(new TrackPackageRecord(
                privPkgId, assetId, versionId, 1, privPkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", m.identity().basePrefix().value(), m.identity().entryManifestKey().value(),
                m.entryManifestSha256().value(), null, 6, 120.0, 48000, 2, "[]",
                HlsTypedPackageManifestJsonCodec.serialize(m), m.totalSizeBytes(), m.objectCount(), "READY", t0, t0, t0
        ));

        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO"))
                .thenReturn(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 1, false)));

        // 1. Default transitionsEnabled=true -> PRIVATE -> PUBLIC ALSO blocked unconditionally without verified atomic publication boundary!
        HybridHlsTrackLifecycleCoordinator defaultPublicBlockedCoord =
                new HybridHlsTrackLifecycleCoordinator(pkgStore, storageStub, null, true);
        ManageScreenTrackVisibilityTransitionUseCase blockedUseCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(defaultPublicBlockedCoord), journal, null
        );
        ScreenEntryAudioTrack pubPrivTrack = ScreenEntryAudioTrack.createDraft(
                trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0
        );
        pubPrivTrack.publish(t0.plusSeconds(1));
        trackStore.reset(pubPrivTrack);
        assertThatThrownBy(() -> blockedUseCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "b-default-off", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("PRIVATE_TO_PUBLIC_PUBLICATION_BOUNDARY_UNVERIFIED");

        // 2. DRAFT track cannot copy/expose to PUBLIC_HLS even in offline contract harness!
        HybridHlsTrackLifecycleCoordinator testCoord =
                offlineContractCoordinator(pkgStore, storageStub, null, new AtomicBoolean(false));
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(testCoord), journal, null
        );
        ScreenEntryAudioTrack draftTrack = ScreenEntryAudioTrack.createDraft(
                trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Draft Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0
        );
        trackStore.reset(draftTrack);
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "b-draft", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TRACK_NOT_PUBLISHED");
        verify(storageStub, never()).copyTypedPackageNonDestructively(any(), any(), any(), any());

        // 3. Aborted Screen commit AFTER staged PUBLIC_HLS copy preserves staged target evidence & reports priorPublicUrlsRemainAccessible=true!
        trackStore.reset(pubPrivTrack);
        when(storageStub.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(30)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });
        trackStore.failNextSaveWithConflict = true;
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "b-abort-after-stage", null))
                .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .satisfies(ex -> {
                    var blocked = (ScreenTrackTransitionBlockedException) ex;
                    assertThat(blocked.isPriorPublicUrlsRemainAccessible()).isTrue();
                    assertThat(blocked.getResolvedDestination()).isEqualTo("PUBLIC_HLS");
                });
        var auditRec = journal.findByIdempotencyKey("b-abort-after-stage").orElseThrow();
        assertThat(auditRec.phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.BLOCKED);
        assertThat(auditRec.targetPackageUuid()).isNotNull();
        assertThat(auditRec.targetDestination()).isEqualTo("PUBLIC_HLS");
        assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(pkgStore.byId.get(privPkgId).status()).isEqualTo("READY");
    }

    @Test
    void enforcesStagedCopyLeaseRenewalAndFencingAcrossWorkersAndRecovery() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 60L, t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(trackMediaContractPort.lockAndValidateAudioAsset(assetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.findActiveAssetVersion(assetId, "AUDIO"))
                .thenReturn(Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(assetId, 1, false)));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal(t0);
        TransactionTemplate txTemplate = new TransactionTemplate(new SimpleLocalTxManager());

        java.util.concurrent.atomic.AtomicReference<Instant> clockNow = new java.util.concurrent.atomic.AtomicReference<>(t0);
        java.time.Clock fakeClock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() {
                Instant c = clockNow.get();
                journal.clockNow = c;
                return c;
            }
        };

        // Scenario 1-3: Copy lasts > 2 minutes -> Worker A renews lease via heartbeat -> Recovery B CANNOT steal!
        CountDownLatch copyEntered = new CountDownLatch(1);
        CountDownLatch proceedRenew = new CountDownLatch(1);
        HlsDualDestinationStoragePort storageRenew = org.mockito.Mockito.mock(HlsDualDestinationStoragePort.class);
        when(storageRenew.copyTypedPackageNonDestructively(any(), eq(HlsStorageDestination.PUBLIC_HLS), any(), any()))
                .thenAnswer(inv -> {
                    java.util.function.BooleanSupplier keepAlive = inv.getArgument(3);
                    copyEntered.countDown();
                    proceedRenew.await(5, TimeUnit.SECONDS);
                    // Advance past initial 2m lease cleanly? First beat BEFORE 2m at t0+90s extends lease to t0+210s,
                    // then at t0+150s (past original 2m!), Worker A renews AGAIN cleanly and finishes at t0+180s!
                    clockNow.set(t0.plusSeconds(90));
                    journal.clockNow = t0.plusSeconds(90);
                    assertThat(keepAlive.getAsBoolean()).isTrue();

                    clockNow.set(t0.plusSeconds(150));
                    journal.clockNow = t0.plusSeconds(150);
                    assertThat(keepAlive.getAsBoolean()).isTrue();

                    HlsTypedPackageManifest srcM = inv.getArgument(0);
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            new HlsTypedPackageIdentity(srcM.identity().assetId(), srcM.identity().versionNumber(), parsed.packageUuid(),
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, R2_HLS, parsed.basePrefix(), parsed.entryManifestKey()),
                            srcM.orderedArtifacts().stream().map(d -> new HlsTypedArtifactDescriptor(
                                    HlsPackageMode.AUDIO_ONLY, d.relativePath(),
                                    HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), d.relativePath()),
                                    d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType(), d.uploadStage())).toList(),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), t0.plusSeconds(180)
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        HybridHlsTrackLifecycleCoordinator coordRenew = offlineContractCoordinator(pkgStore, storageRenew, txTemplate, new AtomicBoolean(false));
        ManageScreenTrackVisibilityTransitionUseCase workerA = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordRenew), journal, txTemplate, fakeClock, "worker-A"
        );
        ManageScreenTrackVisibilityTransitionUseCase recoveryB = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, trackStore, trackMediaContractPort,
                new ScreenHlsTrackTransitionAdapter(coordRenew), journal, txTemplate, fakeClock, "recovery-B"
        );

        Runnable resetAll = () -> {
            ScreenEntryAudioTrack t = ScreenEntryAudioTrack.createDraft(trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0);
            t.publish(t0.plusSeconds(1));
            trackStore.reset(t);
            journal.clear();
            clockNow.set(t0);
            journal.clockNow = t0;
            UUID pUuid = UUID.randomUUID();
            HlsTypedPackageManifest m = sampleAudioManifest(assetId, 1, pUuid, HlsStorageDestination.PRIVATE_HLS, "kiemlai-priv");
            pkgStore.reset(new TrackPackageRecord(
                    privPkgId, assetId, versionId, 1, pUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                    "r2-hls", "kiemlai-priv", m.identity().basePrefix().value(), m.identity().entryManifestKey().value(),
                    m.entryManifestSha256().value(), null, 6, 120.0, 48000, 2, "[]",
                    HlsTypedPackageManifestJsonCodec.serialize(m), m.totalSizeBytes(), m.objectCount(), "READY", t0, t0, t0
            ));
        };

        resetAll.run();
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> fA = pool.submit(() -> workerA.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-long-renew", null).transitionStatus());
            copyEntered.await(5, TimeUnit.SECONDS);
            // Recovery B checks at t0 (cannot steal!) and proceedRenew releases Worker A's >2m renewed execution!
            assertThatThrownBy(() -> recoveryB.reconcilePendingTransition(titleId, entryId, trackId))
                    .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                    .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                    .isEqualTo("CONCURRENT_TRANSITION_IN_PROGRESS");
            proceedRenew.countDown();
            assertThat(fA.get(5, TimeUnit.SECONDS)).isEqualTo("COMPLETED");
            // Scenarios 3 & 10: Duplicate recovery after renewal completion stays idempotent cleanly
            assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);

            // Scenario 4-7 & 11: Worker A lease expires (fails renewal), Recovery B claims expired STAGED_COPY and marks BLOCKED without DELETE;
            // Stale Worker A subsequently attempts recordStagedTargetOutcome & Screen commit -> BOTH rejected, stale write cannot overwrite B's evidence!
            resetAll.run();
            var recA = journal.beginStagedTransition(
                    "k-expired-fence", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                    privPkgId, "PUBLIC_HLS", "worker-A", t0.plusSeconds(120), t0
            );
            long genA = recA.claimGeneration();
            clockNow.set(t0.plusSeconds(200));
            journal.clockNow = t0.plusSeconds(200);

            // Renewal by Worker A FAILS closed cleanly!
            assertThat(journal.renewStagedCopyLease(recA.transitionId(), "worker-A", genA, t0.plusSeconds(320), t0.plusSeconds(200))).isFalse();

            // Recovery B claims expired transition -> bumps claimGeneration & changes owner -> moves cleanly to BLOCKED without DELETE
            var diagB = recoveryB.reconcilePendingTransition(titleId, entryId, trackId);
            assertThat(diagB.transitionStatus()).isEqualTo("BLOCKED");
            assertThat(diagB.errorCode()).isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");
            // Duplicate recovery attempt sees no incomplete row (idempotent cleanup)
            assertThatThrownBy(() -> recoveryB.reconcilePendingTransition(titleId, entryId, trackId))
                    .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                    .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                    .isEqualTo("NO_INCOMPLETE_TRANSITION");

            // Stale Worker A attempts recordStagedTargetOutcome -> REJECTED!
            UUID fakeTargetUuid = UUID.randomUUID();
            assertThatThrownBy(() -> journal.recordStagedTargetOutcome(
                    recA.transitionId(), "worker-A", genA, privPkgId, fakeTargetUuid, "objects/hls/audio/x/", "PUBLIC_HLS", t0.plusSeconds(205)
            )).isInstanceOf(ScreenTrackConcurrentModificationException.class);

            // Stale Worker A attempts markScreenCommittedInCurrentTx -> REJECTED!
            assertThatThrownBy(() -> journal.markScreenCommittedInCurrentTx(
                    recA.transitionId(), "worker-A", genA, privPkgId, fakeTargetUuid, "objects/hls/audio/x/", t0.plusSeconds(205)
            )).isInstanceOf(ScreenTrackConcurrentModificationException.class);

            // Stale Worker A attempts markBlockedWithEvidenceIfClaimHeld -> REJECTED (preserves Recovery B's journal evidence!)
            assertThat(journal.markBlockedWithEvidenceIfClaimHeld(
                    recA.transitionId(), "worker-A", genA, fakeTargetUuid, "objects/hls/audio/stale/", "PUBLIC_HLS",
                    "STALE_ERROR", "stale note", t0.plusSeconds(205)
            )).isEmpty();
            var preserved = journal.findByIdempotencyKey("k-expired-fence").orElseThrow();
            assertThat(preserved.errorCode()).isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");
            assertThat(preserved.targetBasePrefix()).isNull();

            // Scenario 8-9: Race between Recovery B claim & Worker A Screen commit on SAME row with barrier!
            // Sub-case A: Recovery B wins tryClaimExpiredStagedCopyForRecovery first -> Worker A's markScreenCommittedInCurrentTx rejects & preserves PRIVATE!
            resetAll.run();
            var raceRec = journal.beginStagedTransition(
                    "k-race-lost-commit", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                    privPkgId, "PUBLIC_HLS", "worker-A", t0.plusSeconds(120), t0
            );
            clockNow.set(t0.plusSeconds(150));
            journal.clockNow = t0.plusSeconds(150);
            var claimedByB = journal.tryClaimExpiredStagedCopyForRecovery(
                    raceRec.transitionId(), "recovery-B", t0.plusSeconds(180), t0.plusSeconds(150)
            );
            assertThat(claimedByB).isPresent();
            assertThatThrownBy(() -> journal.markScreenCommittedInCurrentTx(
                    raceRec.transitionId(), "worker-A", raceRec.claimGeneration(), privPkgId, UUID.randomUUID(), "objects/hls/audio/a/", t0.plusSeconds(150)
            )).isInstanceOf(ScreenTrackConcurrentModificationException.class);
            assertThat(trackStore.findById(trackId).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);

            // Sub-case B: Worker A commits SCREEN_COMMITTED while still holding valid lease -> Recovery B CANNOT steal or overwrite committed journal!
            resetAll.run();
            var raceWin = journal.beginStagedTransition(
                    "k-race-won-commit", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                    privPkgId, "PUBLIC_HLS", "worker-A", t0.plusSeconds(120), t0
            );
            var committedByA = journal.markScreenCommittedInCurrentTx(
                    raceWin.transitionId(), "worker-A", raceWin.claimGeneration(), privPkgId, UUID.randomUUID(), "objects/hls/audio/win/", t0.plusSeconds(10)
            );
            assertThat(committedByA.phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);
            assertThat(journal.tryClaimExpiredStagedCopyForRecovery(
                    raceWin.transitionId(), "recovery-B", t0.plusSeconds(300), t0.plusSeconds(200)
            )).isEmpty();
            // Scenario 12: Active owner failure during copy preserves recoverable BLOCKED evidence and leaves source READY!
            verify(storageRenew, never()).verifyRemoteTypedPackage(any());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enforcesScreenCommittedCompletionFencingAndProductionActivationBlock() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();
        UUID pubPkgUuid = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        title.publish(t0);
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        org.mockito.Mockito.lenient().when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));

        InMemoryVersionedTrackStore trackStore = new InMemoryVersionedTrackStore();
        InMemoryMediaPackageStore pkgStore = new InMemoryMediaPackageStore();
        InMemoryDurableTransitionJournal journal = new InMemoryDurableTransitionJournal(t0);

        ScreenEntryAudioTrack track = ScreenEntryAudioTrack.rehydrate(
                trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, false, 1, 1L, t0, t0.plusSeconds(5)
        );
        trackStore.reset(track);

        var rec0 = journal.beginStagedTransition(
                "fence-comp-1", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                privPkgId, "PUBLIC_HLS", "worker-init", t0.plusSeconds(120), t0
        );
        var recCommitted = journal.markScreenCommittedInCurrentTx(
                rec0.transitionId(), "worker-init", rec0.claimGeneration(), privPkgId, pubPkgUuid, "objects/hls/audio/" + assetId + "/v1/" + pubPkgUuid + "/", t0.plusSeconds(5)
        );

        // 1. Stale claim or expired reconciliation lease CANNOT mark COMPLETED!
        journal.clockNow = t0.plusSeconds(10);
        var claim1 = journal.tryClaimScreenCommittedForReconciliation(recCommitted.transitionId(), "rec-1", t0.plusSeconds(40), t0.plusSeconds(10)).orElseThrow();
        // Expire claim1 cleanly before completion
        journal.clockNow = t0.plusSeconds(45);
        assertThatThrownBy(() -> journal.markCompletedIfClaimHeld(recCommitted.transitionId(), "rec-1", claim1.claimGeneration(), t0.plusSeconds(45)))
                .isInstanceOf(ScreenTrackConcurrentModificationException.class);
        assertThat(journal.findByIdempotencyKey("fence-comp-1").orElseThrow().phase())
                .isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.SCREEN_COMMITTED);

        // 2. Worker 2 claims expired SCREEN_COMMITTED; Worker 1's late releaseReconciliationLeaseIfClaimHeld MUST NOT erase Worker 2's lease!
        var claim2 = journal.tryClaimScreenCommittedForReconciliation(recCommitted.transitionId(), "rec-2", t0.plusSeconds(80), t0.plusSeconds(45)).orElseThrow();
        journal.releaseReconciliationLeaseIfClaimHeld(recCommitted.transitionId(), "rec-1", claim1.claimGeneration(), t0.plusSeconds(46));
        assertThat(journal.findByIdempotencyKey("fence-comp-1").orElseThrow().leaseExpiresAt()).isEqualTo(t0.plusSeconds(80));
        // Wrong owner / old claim cannot mark COMPLETED either!
        assertThatThrownBy(() -> journal.markCompletedIfClaimHeld(recCommitted.transitionId(), "rec-1", claim1.claimGeneration(), t0.plusSeconds(50)))
                .isInstanceOf(ScreenTrackConcurrentModificationException.class);
        // Active Worker 2 holding valid claim marks COMPLETED cleanly!
        var done = journal.markCompletedIfClaimHeld(recCommitted.transitionId(), "rec-2", claim2.claimGeneration(), t0.plusSeconds(50));
        assertThat(done.phase()).isEqualTo(ScreenTrackTransitionJournalPort.TransitionPhase.COMPLETED);

        // 3. Section 6: Production HybridHlsTrackLifecycleCoordinator ALWAYS blocks BOTH PUBLIC -> PRIVATE and PRIVATE -> PUBLIC (even with transitionsEnabled=true)
        HybridHlsTrackLifecycleCoordinator prodCoordinator = new HybridHlsTrackLifecycleCoordinator(pkgStore, dualStoragePort, null, true);
        assertThat(prodCoordinator.hasVerifiedAtomicPublicPublicationBoundary(assetId, 1)).isFalse();
        assertThat(prodCoordinator.hasVerifiedPublicArtifactRetirement(assetId, 1)).isFalse();
        assertThat(prodCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PUBLIC", 1L, t0)
        ).errorCode()).isEqualTo("PRIVATE_TO_PUBLIC_PUBLICATION_BOUNDARY_UNVERIFIED");
        assertThat(prodCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trackId, entryId, assetId, 1, "PRIVATE", 2L, t0)
        ).errorCode()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");

        // 4. Blocking transitions MUST NOT block ordinary attach + publish of initial PUBLIC or PRIVATE tracks!
        UUID freshEntryId = UUID.randomUUID();
        ScreenEntry freshEntry = ScreenEntry.createDraft(freshEntryId, titleId, "ep-fresh", ScreenEntryType.EPISODE, 2, "Ep Fresh", null, null, null, 60L, t0);
        freshEntry.publish(t0);
        when(entryRepository.findByIdForUpdate(freshEntryId)).thenReturn(Optional.of(freshEntry));
        UUID pubAsset = UUID.randomUUID();
        UUID privAsset = UUID.randomUUID();
        when(trackMediaContractPort.lockAndValidateAudioAsset(pubAsset))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(pubAsset, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.lockAndValidateAudioAsset(privAsset))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(privAsset, 1, "audio/mp4", null, "ACTIVE"));

        ManageScreenEntryTracksUseCase entryTracksUseCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, trackStore, org.mockito.Mockito.mock(ScreenEntrySubtitleRepositoryPort.class),
                trackMediaContractPort, new ScreenHlsTrackTransitionAdapter(prodCoordinator)
        );
        var pubDto = entryTracksUseCase.attachAudioTrack(titleId, freshEntryId, pubAsset, ScreenTrackKind.ORIGINAL, "zh", "Original", ScreenTrackAccessMode.PUBLIC, true, 0);
        var privDto = entryTracksUseCase.attachAudioTrack(titleId, freshEntryId, privAsset, ScreenTrackKind.DUBBED, "vi", "VIP Dub", ScreenTrackAccessMode.PRIVATE, false, 1);
        assertThat(entryTracksUseCase.publishAudioTrack(titleId, freshEntryId, pubDto.id()).publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(entryTracksUseCase.publishAudioTrack(titleId, freshEntryId, privDto.id()).publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(pkgStore.outbox.values()).anyMatch(o -> ("track:" + privDto.id() + ":epoch:1").equals(o.idempotencyKey()));
    }

    private static HybridHlsTrackLifecycleCoordinator offlineContractCoordinator(
            MediaHlsTrackPackagePort pkgPort,
            HlsDualDestinationStoragePort storagePort,
            TransactionTemplate txTemplate,
            AtomicBoolean failNextFinalize
    ) {
        return new HybridHlsTrackLifecycleCoordinator(pkgPort, storagePort, txTemplate, true) {
            @Override
            public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber) {
                return true;
            }

            @Override
            public boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt) {
                if (failNextFinalize.getAndSet(false)) {
                    throw new IllegalStateException("Simulated Media finalization crash");
                }
                return super.finalizeSourcePackageSupersession(sourcePackageId, supersededAt);
            }
        };
    }

    private static HlsTypedPackageManifest sampleAudioManifest(
            UUID assetId, int ver, UUID pkgUuid, HlsStorageDestination dest, String bucket
    ) {
        StorageKey base = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, assetId, ver, pkgUuid,
                com.universe.media.application.ports.storage.HlsStorageKeyFormat.V2
        );
        StorageKey entryManifest = HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, base, "playlist.m3u8");
        var id = new HlsTypedPackageIdentity(assetId, ver, pkgUuid, HlsPackageMode.AUDIO_ONLY, dest, R2_HLS, base, entryManifest);
        var sha = ContentHash.of("a".repeat(64));
        var descriptors = List.of(
                new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "init.mp4", HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, base, "init.mp4"), 128L, sha, HlsArtifactType.INIT_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "seg_00000.m4s", HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, base, "seg_00000.m4s"), 256L, sha, HlsArtifactType.MEDIA_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "playlist.m3u8", entryManifest, 64L, sha, HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS)
        );
        return new HlsTypedPackageManifest(id, descriptors, "[]");
    }

    private static final class InMemoryVersionedTrackStore implements ScreenEntryAudioTrackRepositoryPort {
        private final Map<UUID, ScreenEntryAudioTrack> map = new LinkedHashMap<>();
        private final Map<UUID, Long> versions = new LinkedHashMap<>();
        boolean failNextSaveWithConflict = false;

        synchronized void reset(ScreenEntryAudioTrack track) {
            map.clear();
            versions.clear();
            failNextSaveWithConflict = false;
            putTrack(track);
        }

        synchronized void putTrack(ScreenEntryAudioTrack track) {
            map.put(track.getId(), copyTrack(track));
            versions.put(track.getId(), versions.getOrDefault(track.getId(), 0L));
        }

        synchronized void runAtomic(Runnable action) {
            Map<UUID, ScreenEntryAudioTrack> backupMap = new LinkedHashMap<>();
            map.forEach((k, v) -> backupMap.put(k, copyTrack(v)));
            Map<UUID, Long> backupVer = new LinkedHashMap<>(versions);
            try {
                action.run();
            } catch (RuntimeException ex) {
                map.clear();
                map.putAll(backupMap);
                versions.clear();
                versions.putAll(backupVer);
                throw ex;
            }
        }

        @Override
        public synchronized ScreenEntryAudioTrack save(ScreenEntryAudioTrack track) {
            putTrack(track);
            versions.put(track.getId(), versions.getOrDefault(track.getId(), 0L) + 1L);
            return copyTrack(track);
        }

        @Override
        public synchronized ScreenEntryAudioTrack saveWithExpectedVersion(ScreenEntryAudioTrack track, long expectedPersistenceVersion) {
            if (failNextSaveWithConflict) {
                failNextSaveWithConflict = false;
                throw new ScreenTrackConcurrentModificationException(track.getId(), "Simulated DB lock conflict");
            }
            long actual = versions.getOrDefault(track.getId(), 0L);
            if (actual != expectedPersistenceVersion) {
                throw new ScreenTrackConcurrentModificationException(track.getId(), "Version mismatch");
            }
            putTrack(track);
            versions.put(track.getId(), actual + 1L);
            return copyTrack(track);
        }

        @Override
        public synchronized Optional<ScreenEntryAudioTrack> findById(UUID id) {
            return Optional.ofNullable(map.get(id)).map(InMemoryVersionedTrackStore::copyTrack);
        }

        @Override
        public synchronized Optional<ScreenEntryAudioTrack> findByIdForUpdate(UUID id) {
            return findById(id);
        }

        @Override
        public synchronized Optional<LockedAudioTrackSnapshot> findSnapshotById(UUID id) {
            ScreenEntryAudioTrack t = map.get(id);
            return t == null ? Optional.empty() : Optional.of(new LockedAudioTrackSnapshot(copyTrack(t), versions.getOrDefault(id, 0L)));
        }

        @Override
        public synchronized Optional<LockedAudioTrackSnapshot> findSnapshotByIdForUpdate(UUID id) {
            return findSnapshotById(id);
        }

        @Override
        public synchronized List<ScreenEntryAudioTrack> findByScreenEntryId(UUID screenEntryId) {
            return map.values().stream().filter(t -> screenEntryId.equals(t.getScreenEntryId())).map(InMemoryVersionedTrackStore::copyTrack).toList();
        }

        @Override
        public synchronized Optional<ScreenEntryAudioTrack> findByScreenEntryIdAndAudioMediaAssetId(UUID screenEntryId, UUID audioMediaAssetId) {
            return map.values().stream()
                    .filter(t -> screenEntryId.equals(t.getScreenEntryId()) && audioMediaAssetId.equals(t.getAudioMediaAssetId()))
                    .findFirst()
                    .map(InMemoryVersionedTrackStore::copyTrack);
        }

        @Override
        public synchronized void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeTrackId) {
        }

        @Override
        public synchronized List<UUID> findTrackIdsByAudioMediaAssetIdForUpdate(UUID audioMediaAssetId) {
            return findTrackIdsByAudioMediaAssetId(audioMediaAssetId);
        }

        @Override
        public synchronized List<UUID> findTrackIdsByAudioMediaAssetId(UUID audioMediaAssetId) {
            if (audioMediaAssetId == null) {
                return List.of();
            }
            return map.values().stream()
                    .filter(t -> audioMediaAssetId.equals(t.getAudioMediaAssetId()))
                    .map(ScreenEntryAudioTrack::getId)
                    .sorted()
                    .toList();
        }

        @Override
        public synchronized boolean existsOtherNonArchivedTrackWithAssetAndAccessMode(
                UUID excludeTrackId,
                UUID audioMediaAssetId,
                ScreenTrackAccessMode accessMode
        ) {
            return map.values().stream().anyMatch(t ->
                    !excludeTrackId.equals(t.getId())
                            && audioMediaAssetId.equals(t.getAudioMediaAssetId())
                            && t.getAccessMode() == accessMode
                            && t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED
            );
        }

        private static ScreenEntryAudioTrack copyTrack(ScreenEntryAudioTrack src) {
            return ScreenEntryAudioTrack.rehydrate(
                    src.getId(), src.getScreenEntryId(), src.getAudioMediaAssetId(), src.getTrackKind(),
                    src.getLanguageCode(), src.getDisplayLabel(), src.getAccessMode(), src.getPublicationStatus(),
                    src.isDefault(), src.getDisplayOrder(), src.getRevocationEpoch(), src.getCreatedAt(), src.getUpdatedAt()
            );
        }
    }

    private static final class InMemoryMediaPackageStore implements MediaHlsTrackPackagePort {
        final Map<UUID, TrackPackageRecord> byId = new LinkedHashMap<>();
        final Map<UUID, RevocationOutboxRecord> outbox = new LinkedHashMap<>();
        final Map<String, UUID> idempMap = new LinkedHashMap<>();
        boolean failNextEnqueue = false;
        boolean failNextSupersede = false;
        int supersededCallCount = 0;

        synchronized void reset(TrackPackageRecord initial) {
            byId.clear();
            byId.put(initial.id(), initial);
            failNextEnqueue = false;
            failNextSupersede = false;
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackage(UUID assetId, int sourceVersionNumber, HlsPackageMode packageMode, HlsStorageDestination destination) {
            return byId.values().stream()
                    .filter(r -> assetId.equals(r.assetId())
                            && r.sourceVersionNumber() == sourceVersionNumber
                            && r.packageMode() == packageMode
                            && r.destination() == destination
                            && "READY".equals(r.status()))
                    .findFirst();
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findById(UUID packageId) {
            return Optional.ofNullable(byId.get(packageId));
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackageForUpdate(UUID assetId, int sourceVersionNumber, HlsPackageMode packageMode, HlsStorageDestination destination) {
            return findReadyPackage(assetId, sourceVersionNumber, packageMode, destination);
        }

        @Override
        public synchronized boolean hasAnyPublicPackageExposure(UUID assetId) {
            return byId.values().stream()
                    .anyMatch(r -> assetId.equals(r.assetId())
                            && r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && r.destination() == HlsStorageDestination.PUBLIC_HLS
                            && ("READY".equals(r.status()) || "SUPERSEDED".equals(r.status()) || "PURGING".equals(r.status())));
        }

        @Override
        public synchronized boolean existsByAssetId(UUID assetId) {
            return byId.values().stream().anyMatch(r -> assetId.equals(r.assetId()));
        }

        @Override
        public synchronized boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) {
            return byId.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && r.targetVideoPackageId() != null
                            && byId.values().stream().anyMatch(v ->
                                    v.id().equals(r.targetVideoPackageId()) && videoAssetId.equals(v.assetId())));
        }

        @Override
        public synchronized boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
            return targetVideoPackageId != null && byId.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && "READY".equals(r.status())
                            && targetVideoPackageId.equals(r.targetVideoPackageId()));
        }

        @Override
        public synchronized List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return byId.values().stream()
                    .filter(r -> assetId.equals(r.assetId()))
                    .sorted(java.util.Comparator.comparing(r -> r.id().toString()))
                    .toList();
        }

        @Override
        public synchronized void markAbandonedWithoutRemoteDelete(UUID packageId, String failureReason, Instant abandonedAt, Instant purgeAfter) {
        }

        @Override
        public synchronized TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) {
            if ("READY".equals(record.status())) {
                boolean alreadyReady = byId.values().stream().anyMatch(r ->
                        r.sourceVersionId().equals(record.sourceVersionId())
                                && r.packageMode() == record.packageMode()
                                && r.destination() == record.destination()
                                && "READY".equals(r.status())
                );
                if (alreadyReady) {
                    throw new org.springframework.dao.DataIntegrityViolationException("Simulated uq_hls_track_pkg_one_ready");
                }
            }
            byId.put(record.id(), record);
            return record;
        }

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

        @Override
        public synchronized void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
            if (failNextSupersede) {
                failNextSupersede = false;
                throw new IllegalStateException("Simulated Media supersession crash");
            }
            TrackPackageRecord r = byId.get(packageId);
            if (r != null) {
                if ("SUPERSEDED".equals(r.status())) {
                    return;
                }
                supersededCallCount++;
                byId.put(packageId, new TrackPackageRecord(
                        r.id(), r.assetId(), r.sourceVersionId(), r.sourceVersionNumber(), r.packageUuid(),
                        r.packageMode(), r.destination(), r.storageProviderId(), r.storageBucketName(),
                        r.basePrefix(), r.entryManifestKey(), r.entryManifestSha256(), r.targetVideoPackageId(),
                        r.segmentDurationSeconds(), r.durationSeconds(), r.sampleRateHz(), r.channels(),
                        r.renditionsJson(), r.artifactsManifestJson(), r.totalSizeBytes(), r.objectCount(),
                        "SUPERSEDED", r.createdAt(), r.verifiedAt(), r.readyAt()
                ));
            }
        }

        @Override
        public synchronized RevocationOutboxRecord enqueueRevocationIdempotent(String idempotencyKey, String scopeType, String scopeKey, long revokedBeforeEpoch, Instant now) {
            if (failNextEnqueue) {
                failNextEnqueue = false;
                throw new IllegalStateException("Simulated outbox persistence error");
            }
            UUID existing = idempMap.get(idempotencyKey);
            if (existing != null) {
                return outbox.get(existing);
            }
            long maxSeq = outbox.values().stream().filter(e -> scopeKey.equals(e.scopeKey())).mapToLong(RevocationOutboxRecord::scopeSequence).max().orElse(0L);
            RevocationOutboxRecord rec = new RevocationOutboxRecord(UUID.randomUUID(), idempotencyKey, scopeType, scopeKey, maxSeq + 1L, revokedBeforeEpoch, "PENDING", 0, now, 0L);
            outbox.put(rec.eventId(), rec);
            idempMap.put(idempotencyKey, rec.eventId());
            return rec;
        }

        @Override
        public synchronized boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence) {
            return outbox.values().stream().anyMatch(e ->
                    scopeKey.equals(e.scopeKey())
                            && e.scopeSequence() < scopeSequence
                            && ("PENDING".equals(e.status()) || "FAILED".equals(e.status())));
        }

        @Override
        public synchronized List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit) {
            return outbox.values().stream()
                    .filter(e -> "PENDING".equals(e.status()) && !e.nextAttemptAt().isAfter(now))
                    .sorted(Comparator.comparing(RevocationOutboxRecord::scopeKey).thenComparingLong(RevocationOutboxRecord::scopeSequence))
                    .limit(limit)
                    .toList();
        }

        @Override
        public synchronized DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || !"PENDING".equals(r.status()) || r.nextAttemptAt().isAfter(now)) {
                return DispatchClaimOutcome.skipped();
            }
            RevocationOutboxRecord claimed = new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), r.status(), r.attemptCount(), leaseUntil, r.claimVersion() + 1L
            );
            outbox.put(eventId, claimed);
            return DispatchClaimOutcome.claimed(claimed);
        }

        synchronized void seedAcknowledgedForTest(UUID eventId, Instant acknowledgedAt) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r != null) {
                outbox.put(eventId, new RevocationOutboxRecord(r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(), r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L));
            }
        }

        @Override
        public synchronized boolean markOutboxAcknowledgedIfClaimHeld(UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion, Instant acknowledgedAt) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || !"PENDING".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null && !expectedLeaseUntil.equals(r.nextAttemptAt())) {
                return false;
            }
            outbox.put(eventId, new RevocationOutboxRecord(r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(), r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L));
            return true;
        }

        @Override
        public synchronized boolean markOutboxRetryOrFailedIfClaimHeld(UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion, int nextAttemptCount, Instant nextAttemptAt, boolean terminalFailed, String lastError, Instant now) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || "ACKNOWLEDGED".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null && !expectedLeaseUntil.equals(r.nextAttemptAt())) {
                return false;
            }
            outbox.put(eventId, new RevocationOutboxRecord(r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(), r.revokedBeforeEpoch(), terminalFailed ? "FAILED" : "PENDING", nextAttemptCount, nextAttemptAt, r.claimVersion() + 1L));
            return true;
        }

        @Override
        public synchronized boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch) {
            return isScopeAck("track:" + trackId, requiredTrackEpoch) && isScopeAck("entry:" + entryId, 1L);
        }

        private boolean isScopeAck(String scopeKey, long minEpoch) {
            List<RevocationOutboxRecord> list = outbox.values().stream().filter(r -> scopeKey.equals(r.scopeKey())).toList();
            return !list.isEmpty()
                    && list.stream().allMatch(r -> "ACKNOWLEDGED".equals(r.status()))
                    && list.stream().anyMatch(r -> r.revokedBeforeEpoch() >= minEpoch);
        }
    }

    private static final class InMemoryMonotonicKv implements HlsRevocationKvTargetPort {
        final Map<String, Long> floors = new LinkedHashMap<>();

        @Override
        public void upsertRevocationFloorIfNewer(String scopeKey, long scopeSequence, long revokedBeforeEpoch, Instant updatedAt) {
            floors.merge(scopeKey, revokedBeforeEpoch, Math::max);
        }
    }

    private static final class InMemoryDurableTransitionJournal implements ScreenTrackTransitionJournalPort {
        private final Map<String, ScreenTrackTransitionRecord> byIdemp = new LinkedHashMap<>();
        private final Map<UUID, ScreenTrackTransitionRecord> byId = new LinkedHashMap<>();
        boolean failNextMarkCompleted = false;
        Instant clockNow;

        InMemoryDurableTransitionJournal() {
            this(Instant.parse("2026-12-01T12:00:00Z"));
        }

        InMemoryDurableTransitionJournal(Instant initialNow) {
            this.clockNow = initialNow;
        }

        synchronized void clear() {
            byIdemp.clear();
            byId.clear();
            failNextMarkCompleted = false;
        }

        @Override
        public synchronized Optional<ScreenTrackTransitionRecord> findByIdempotencyKey(String idempotencyKey) {
            return Optional.ofNullable(byIdemp.get(idempotencyKey));
        }

        @Override
        public synchronized Optional<ScreenTrackTransitionRecord> findLatestIncompleteForTrack(UUID trackId) {
            return byId.values().stream()
                    .filter(r -> trackId.equals(r.trackId())
                            && (r.phase() == TransitionPhase.SCREEN_COMMITTED || r.phase() == TransitionPhase.STAGED_COPY))
                    .max(Comparator.comparing(ScreenTrackTransitionRecord::updatedAt));
        }

        @Override
        public synchronized ScreenTrackTransitionRecord beginStagedTransition(
                String idempotencyKey,
                UUID titleId,
                UUID entryId,
                UUID trackId,
                UUID audioMediaAssetId,
                int sourceVersionNumber,
                ScreenTrackAccessMode requestedAccessMode,
                UUID sourcePackageId,
                String targetDestination,
                String ownerInstanceId,
                Instant leaseExpiresAt,
                Instant now
        ) {
            ScreenTrackTransitionRecord existing = byIdemp.get(idempotencyKey);
            if (existing != null) {
                return existing;
            }
            if (findLatestIncompleteForTrack(trackId).isPresent()) {
                throw new ScreenTrackConcurrentModificationException(trackId, "uq_screen_track_vis_trans_one_inflight");
            }
            ScreenTrackTransitionRecord rec = new ScreenTrackTransitionRecord(
                    UUID.randomUUID(), idempotencyKey, titleId, entryId, trackId,
                    audioMediaAssetId, sourceVersionNumber, requestedAccessMode,
                    TransitionPhase.STAGED_COPY, ownerInstanceId, leaseExpiresAt, 1L,
                    sourcePackageId, null, targetDestination, null, null, null, now, now
            );
            byIdemp.put(idempotencyKey, rec);
            byId.put(rec.transitionId(), rec);
            return rec;
        }

        @Override
        public synchronized boolean renewStagedCopyLease(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                Instant newLeaseExpiresAt,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null
                    || cur.phase() != TransitionPhase.STAGED_COPY
                    || !expectedOwnerId.equals(cur.ownerInstanceId())
                    || cur.claimGeneration() != expectedClaimGeneration
                    || cur.leaseExpiresAt() == null
                    || now.isAfter(cur.leaseExpiresAt())) {
                return false;
            }
            ScreenTrackTransitionRecord renewed = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    cur.phase(), cur.ownerInstanceId(), newLeaseExpiresAt, cur.claimGeneration(),
                    cur.sourcePackageId(), cur.targetPackageUuid(), cur.targetDestination(), cur.targetBasePrefix(),
                    cur.errorCode(), cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, renewed);
            byIdemp.put(renewed.idempotencyKey(), renewed);
            return true;
        }

        @Override
        public synchronized ScreenTrackTransitionRecord recordStagedTargetOutcome(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                UUID sourcePackageId,
                UUID targetPackageUuid,
                String targetBasePrefix,
                String targetDestination,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null
                    || cur.phase() != TransitionPhase.STAGED_COPY
                    || !expectedOwnerId.equals(cur.ownerInstanceId())
                    || cur.claimGeneration() != expectedClaimGeneration
                    || cur.leaseExpiresAt() == null
                    || now.isAfter(cur.leaseExpiresAt())) {
                throw new ScreenTrackConcurrentModificationException(transitionId, "STAGED_COPY claim expired or superseded.");
            }
            ScreenTrackTransitionRecord updated = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    cur.phase(), cur.ownerInstanceId(), cur.leaseExpiresAt(), cur.claimGeneration(),
                    sourcePackageId != null ? sourcePackageId : cur.sourcePackageId(),
                    targetPackageUuid, targetDestination != null ? targetDestination : cur.targetDestination(),
                    targetBasePrefix, cur.errorCode(), cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, updated);
            byIdemp.put(updated.idempotencyKey(), updated);
            return updated;
        }

        @Override
        public synchronized ScreenTrackTransitionRecord markScreenCommittedInCurrentTx(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                UUID sourcePackageId,
                UUID targetPackageUuid,
                String targetBasePrefix,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null
                    || cur.phase() != TransitionPhase.STAGED_COPY
                    || !expectedOwnerId.equals(cur.ownerInstanceId())
                    || cur.claimGeneration() != expectedClaimGeneration
                    || cur.leaseExpiresAt() == null
                    || now.isAfter(cur.leaseExpiresAt())) {
                throw new ScreenTrackConcurrentModificationException(transitionId, "STAGED_COPY claim expired or superseded on commit.");
            }
            ScreenTrackTransitionRecord updated = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    TransitionPhase.SCREEN_COMMITTED, cur.ownerInstanceId(), null, cur.claimGeneration() + 1L,
                    sourcePackageId != null ? sourcePackageId : cur.sourcePackageId(),
                    targetPackageUuid, cur.targetDestination(), targetBasePrefix, null, cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, updated);
            byIdemp.put(updated.idempotencyKey(), updated);
            return updated;
        }

        @Override
        public synchronized Optional<ScreenTrackTransitionRecord> tryClaimExpiredStagedCopyForRecovery(
                UUID transitionId,
                String recoveryOwnerId,
                Instant leaseUntil,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null || cur.phase() != TransitionPhase.STAGED_COPY) {
                return Optional.empty();
            }
            if (cur.leaseExpiresAt() != null && !now.isAfter(cur.leaseExpiresAt())) {
                return Optional.empty();
            }
            ScreenTrackTransitionRecord claimed = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    cur.phase(), recoveryOwnerId, leaseUntil, cur.claimGeneration() + 1L, cur.sourcePackageId(), cur.targetPackageUuid(),
                    cur.targetDestination(), cur.targetBasePrefix(), cur.errorCode(), cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, claimed);
            byIdemp.put(claimed.idempotencyKey(), claimed);
            return Optional.of(claimed);
        }

        @Override
        public synchronized Optional<ScreenTrackTransitionRecord> tryClaimScreenCommittedForReconciliation(
                UUID transitionId,
                String reconciliationOwnerId,
                Instant leaseUntil,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null || cur.phase() != TransitionPhase.SCREEN_COMMITTED) {
                return Optional.empty();
            }
            if (cur.leaseExpiresAt() != null && !now.isAfter(cur.leaseExpiresAt())) {
                return Optional.empty();
            }
            ScreenTrackTransitionRecord claimed = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    cur.phase(), reconciliationOwnerId, leaseUntil, cur.claimGeneration() + 1L, cur.sourcePackageId(), cur.targetPackageUuid(),
                    cur.targetDestination(), cur.targetBasePrefix(), cur.errorCode(), cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, claimed);
            byIdemp.put(claimed.idempotencyKey(), claimed);
            return Optional.of(claimed);
        }

        @Override
        public synchronized void releaseReconciliationLeaseIfClaimHeld(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur != null
                    && cur.phase() == TransitionPhase.SCREEN_COMMITTED
                    && expectedOwnerId.equals(cur.ownerInstanceId())
                    && cur.claimGeneration() == expectedClaimGeneration) {
                ScreenTrackTransitionRecord released = new ScreenTrackTransitionRecord(
                        cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                        cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                        cur.phase(), cur.ownerInstanceId(), null, cur.claimGeneration(), cur.sourcePackageId(), cur.targetPackageUuid(),
                        cur.targetDestination(), cur.targetBasePrefix(), cur.errorCode(), cur.recoveryNote(), cur.createdAt(), now
                );
                byId.put(transitionId, released);
                byIdemp.put(released.idempotencyKey(), released);
            }
        }

        @Override
        public synchronized ScreenTrackTransitionRecord markCompletedIfClaimHeld(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                Instant now
        ) {
            if (failNextMarkCompleted) {
                failNextMarkCompleted = false;
                throw new IllegalStateException("Simulated DB failure on markCompleted");
            }
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null
                    || cur.phase() != TransitionPhase.SCREEN_COMMITTED
                    || !expectedOwnerId.equals(cur.ownerInstanceId())
                    || cur.claimGeneration() != expectedClaimGeneration
                    || cur.leaseExpiresAt() == null
                    || now.isAfter(cur.leaseExpiresAt())) {
                throw new ScreenTrackConcurrentModificationException(transitionId, "Reconciliation claim expired or superseded on COMPLETED.");
            }
            ScreenTrackTransitionRecord updated = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    TransitionPhase.COMPLETED, cur.ownerInstanceId(), null, cur.claimGeneration() + 1L,
                    cur.sourcePackageId(), cur.targetPackageUuid(),
                    cur.targetDestination(), cur.targetBasePrefix(), null, cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, updated);
            byIdemp.put(updated.idempotencyKey(), updated);
            return updated;
        }

        @Override
        public synchronized Optional<ScreenTrackTransitionRecord> markBlockedWithEvidenceIfClaimHeld(
                UUID transitionId,
                String expectedOwnerId,
                long expectedClaimGeneration,
                UUID targetPackageUuid,
                String targetBasePrefix,
                String targetDestination,
                String errorCode,
                String recoveryNote,
                Instant now
        ) {
            ScreenTrackTransitionRecord cur = byId.get(transitionId);
            if (cur == null
                    || cur.phase() != TransitionPhase.STAGED_COPY
                    || !expectedOwnerId.equals(cur.ownerInstanceId())
                    || cur.claimGeneration() != expectedClaimGeneration
                    || cur.leaseExpiresAt() == null
                    || now.isAfter(cur.leaseExpiresAt())) {
                return Optional.empty();
            }
            ScreenTrackTransitionRecord updated = new ScreenTrackTransitionRecord(
                    cur.transitionId(), cur.idempotencyKey(), cur.titleId(), cur.entryId(), cur.trackId(),
                    cur.audioMediaAssetId(), cur.sourceVersionNumber(), cur.requestedAccessMode(),
                    TransitionPhase.BLOCKED, cur.ownerInstanceId(), null, cur.claimGeneration() + 1L,
                    cur.sourcePackageId(),
                    targetPackageUuid != null ? targetPackageUuid : cur.targetPackageUuid(),
                    targetDestination != null ? targetDestination : cur.targetDestination(),
                    targetBasePrefix != null ? targetBasePrefix : cur.targetBasePrefix(),
                    errorCode, recoveryNote != null ? recoveryNote : cur.recoveryNote(), cur.createdAt(), now
            );
            byId.put(transitionId, updated);
            byIdemp.put(updated.idempotencyKey(), updated);
            return Optional.of(updated);
        }
    }

    private static final class SimpleLocalTxManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }
}
