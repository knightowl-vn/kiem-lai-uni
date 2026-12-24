package com.universe.screen.application.usecase;

import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService;
import com.universe.media.application.hls.MediaHlsIncrementalRenditionContractService;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaHlsVideoRendition.VerifiedRenditionEvidence;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenLocalFirstPartialIngestException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoTierView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.infrastructure.media.ScreenIncrementalHlsAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Integrated regression test for MS08-VIDEO-OPTIMIZATION05-ACCEPTANCE-FIX01 proving the ACTUAL
 * production owner-facing initial creation chain:
 *
 * <pre>
 * ManageScreenEntryLocalFirstIngestUseCase.ingestLocalVideo()
 *   -> local source attachment (zero R2 master upload)
 *   -> ScreenIncrementalHlsAdapter.requestInitialImmutablePublication()
 *   -> MediaHlsIncrementalRenditionContractService.requestInitialImmutablePublication()
 *   -> persisted MediaVideoPackagingJob (INITIAL_OR_FULL, efficient-h264-v1, selected renditions, idempotencyKey)
 *   -> published SHARED_IMMUTABLE_RENDITIONS package
 *   -> ManageScreenEntryIncrementalHlsUseCase.requestAddMissingRenditions(1080p)
 *   -> persisted INCREMENTAL_ADD_RENDITIONS job (encodeOnly=[1080p], reuse=[2160p])
 * </pre>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MS08-VIDEO-OPTIMIZATION05-ACCEPTANCE-FIX01 Integrated Initial Immutable Publication & Incremental Chain (Scenarios A-J)")
class ScreenInitialImmutablePublicationIntegratedTest {

    private static final Instant T0 = Instant.parse("2026-12-25T00:00:00Z");
    private static final String SOURCE_SHA256 = "a".repeat(64);
    private static final String PLAYLIST_BODY = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXT-X-ENDLIST\n";
    private static final String INIT_BYTES = "ftypisom-init-segment";

    @Mock
    private ScreenTitleRepositoryPort titleRepository;
    @Mock
    private ScreenEntryRepositoryPort entryRepository;
    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Mock
    private ScreenLocalFirstSourcePort localFirstSourcePort;
    @Mock
    private AttachScreenEntryVideoUseCase attachVideoUseCase;
    @Mock
    private ReplaceScreenEntryVideoUseCase replaceVideoUseCase;
    @Mock
    private ManageScreenEntryTracksUseCase manageTracksUseCase;
    @Mock
    private ManageScreenEntryHybridPackagingUseCase legacyHybridPackagingUseCase;

    // Media persistence ports used by REAL MediaHlsIncrementalRenditionContractService
    @Mock
    private MediaAssetRepositoryPort mediaAssetRepo;
    @Mock
    private MediaAssetVersionRepositoryPort mediaVersionRepo;
    @Mock
    private MediaVideoPackagingJobRepositoryPort packagingJobRepo;
    @Mock
    private MediaHlsTrackPackagePort trackPackagePort;
    @Mock
    private MediaHlsVideoRenditionPort renditionPort;
    @Mock
    private HlsDualDestinationStoragePort storagePort;
    @Mock
    private RollbackHlsVideoPackageUseCase rollbackUseCase;

    private UUID titleId;
    private UUID entryId;
    private UUID videoAssetId;
    private UUID embeddedAudioAssetId;
    private UUID sourceVersionId;
    private MediaAsset videoAsset;
    private MediaAssetVersion videoVersion;
    private Map<UUID, MediaVideoPackagingJob> savedJobs;
    private AtomicReference<ScreenEntry> currentEntryRef;
    private ClockPort clock;

    @BeforeEach
    void setUp() {
        titleId = UUID.randomUUID();
        entryId = UUID.randomUUID();
        videoAssetId = UUID.randomUUID();
        embeddedAudioAssetId = UUID.randomUUID();
        sourceVersionId = UUID.randomUUID();
        savedJobs = new LinkedHashMap<>();
        clock = () -> T0;

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        title.publish(T0);

        ScreenEntry initialDraft = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", null, null, 1500L, T0
        );
        currentEntryRef = new AtomicReference<>(initialDraft);

        lenient().when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        lenient().when(entryRepository.findById(entryId)).thenAnswer(inv -> Optional.of(currentEntryRef.get()));
        lenient().when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        lenient().when(localFirstSourcePort.isLocalFirstEnabled()).thenReturn(true);

        // Real MediaAsset + MediaAssetVersion for the attached local-first video
        videoAsset = MediaAsset.registerInitial(
                videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "screen.local-video:" + entryId, T0
        );
        videoVersion = MediaAssetVersion.create(
                sourceVersionId, videoAssetId, 1,
                new StorageLocation(StorageProviderId.of("local-source"), StorageKey.of("kiem-lai/ep01-4k.mp4")),
                null, ContentHash.of(SOURCE_SHA256), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), 3_200_000_000L, "kiem-lai-ep01-4k.mp4", T0
        );
        lenient().when(mediaAssetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        lenient().when(mediaAssetRepo.findById(videoAssetId)).thenReturn(Optional.of(videoAsset));
        lenient().when(mediaVersionRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(videoVersion));
        lenient().when(mediaVersionRepo.findById(sourceVersionId)).thenReturn(Optional.of(videoVersion));

        // In-memory job store backing real MediaHlsIncrementalRenditionContractService
        lenient().when(packagingJobRepo.save(any(MediaVideoPackagingJob.class))).thenAnswer(inv -> {
            MediaVideoPackagingJob j = inv.getArgument(0);
            savedJobs.put(j.getId(), j);
            return j;
        });
        lenient().when(packagingJobRepo.findActiveBySourceVersionIdForUpdate(sourceVersionId)).thenAnswer(inv ->
                savedJobs.values().stream()
                        .filter(j -> sourceVersionId.equals(j.getSourceVersionId()))
                        .filter(j -> j.getStatus() == MediaVideoPackagingJobStatus.PENDING
                                || j.getStatus() == MediaVideoPackagingJobStatus.LEASED)
                        .findFirst()
        );
        lenient().when(packagingJobRepo.findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(eq(sourceVersionId), anyString()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(1);
                    return savedJobs.values().stream()
                            .filter(j -> sourceVersionId.equals(j.getSourceVersionId()))
                            .filter(j -> key.equals(j.getRequestIdempotencyKey()))
                            .findFirst();
                });
        lenient().when(trackPackagePort.findReadyPackageForUpdate(eq(videoAssetId), eq(1), eq(HlsPackageMode.VIDEO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS)))
                .thenReturn(Optional.empty());
        lenient().when(trackPackagePort.findReadyPackage(eq(videoAssetId), eq(1), eq(HlsPackageMode.VIDEO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS)))
                .thenReturn(Optional.empty());
        lenient().when(renditionPort.summarizeStorageByAssetId(videoAssetId))
                .thenReturn(new MediaHlsVideoRenditionPort.AssetRenditionStorageSnapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
    }

    private ManageScreenEntryLocalFirstIngestUseCase buildIngestUseCase(boolean incrementalEnabled) {
        MediaHlsIncrementalRenditionContractService mediaService = buildRealMediaIncrementalService(incrementalEnabled);
        ScreenIncrementalHlsAdapter adapter = new ScreenIncrementalHlsAdapter(mediaService, incrementalEnabled);
        return new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                localFirstSourcePort,
                attachVideoUseCase,
                replaceVideoUseCase,
                manageTracksUseCase,
                legacyHybridPackagingUseCase,
                adapter
        );
    }

    private MediaHlsIncrementalRenditionContractService buildRealMediaIncrementalService(boolean incrementalEnabled) {
        HlsRenditionRemoteVerificationService remoteVerify = new HlsRenditionRemoteVerificationService(storagePort, clock);
        HlsDeliveryAvailabilityAndRecoveryService recoveryService = new HlsDeliveryAvailabilityAndRecoveryService(
                mediaAssetRepo, mediaVersionRepo, trackPackagePort, renditionPort, remoteVerify
        );
        HlsRenditionStorageAccountingService storageAccounting = new HlsRenditionStorageAccountingService(renditionPort);
        return new MediaHlsIncrementalRenditionContractService(
                mediaAssetRepo,
                mediaVersionRepo,
                packagingJobRepo,
                trackPackagePort,
                renditionPort,
                storageAccounting,
                recoveryService,
                rollbackUseCase,
                clock,
                null,
                incrementalEnabled,
                HlsEncodingProfile.COMPAT_H264_V1,
                6,
                "veryfast"
        );
    }

    private void stubSuccessfulLocalVideoProbeAndAttach() {
        LocalVideoProbeView probe = new LocalVideoProbeView(
                "kiem-lai/ep01-4k.mp4", "ep01-4k.mp4", 3_200_000_000L,
                3840, 1608, 3840, 1608, 1500.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(
                        new LocalVideoTierView("2160p", "4K", 3840, 1608, 22, 12000),
                        new LocalVideoTierView("1080p", "1080p", 1920, 804, 22, 4500),
                        new LocalVideoTierView("720p", "720p", 1280, 536, 23, 2400)
                ),
                true, null,
                new LocalSourceFileFingerprint("kiem-lai/ep01-4k.mp4", 3_200_000_000L, T0, "fk-1"),
                24.0
        );
        when(localFirstSourcePort.probeLocalVideo("kiem-lai/ep01-4k.mp4")).thenReturn(probe);
        lenient().when(localFirstSourcePort.registerLocalVideoWithOptionalEmbeddedAudio(
                eq("kiem-lai/ep01-4k.mp4"), eq(entryId), eq(true), eq(ScreenTrackAccessMode.PUBLIC), any()
        )).thenReturn(new RegisteredLocalVideoAndEmbeddedAudioView(
                new RegisteredLocalMediaView(videoAssetId, 1, "VIDEO", "PUBLIC", "ep01-4k.mp4", "kiem-lai/ep01-4k.mp4", 3_200_000_000L, SOURCE_SHA256, "video/mp4"),
                new RegisteredLocalMediaView(embeddedAudioAssetId, 1, "AUDIO", "PUBLIC", "ep01-4k.mp4", "kiem-lai/ep01-4k.mp4", 3_200_000_000L, SOURCE_SHA256, "video/mp4"),
                probe
        ));
        lenient().when(attachVideoUseCase.execute(eq(titleId), eq(entryId), eq(videoAssetId))).thenAnswer(inv -> {
            ScreenEntry attached = ScreenEntry.createDraft(
                    entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                    "Synopsis", videoAssetId, null, 1500L, T0
            );
            currentEntryRef.set(attached);
            return new ScreenEntryDTO(
                    entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                    "Synopsis", videoAssetId, null, 1500L, ScreenPublicationStatus.DRAFT, null, T0, T0
            );
        });
        lenient().when(attachVideoUseCase.execute(eq(titleId), eq(entryId), eq(videoAssetId), any())).thenAnswer(inv -> {
            ScreenEntry attached = ScreenEntry.createDraft(
                    entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                    "Synopsis", videoAssetId, null, 1500L, T0
            );
            currentEntryRef.set(attached);
            return new ScreenEntryDTO(
                    entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                    "Synopsis", videoAssetId, null, 1500L, ScreenPublicationStatus.DRAFT, null, T0, T0
            );
        });
        lenient().when(manageTracksUseCase.attachAudioTrack(
                eq(titleId), eq(entryId), eq(embeddedAudioAssetId), eq(ScreenTrackKind.ORIGINAL),
                eq(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION), eq(videoAssetId), eq(1),
                anyString(), anyString(), eq(ScreenTrackAccessMode.PUBLIC), anyBoolean(), anyInt()
        )).thenReturn(new ScreenEntryAudioTrackDTO(
                UUID.randomUUID(), entryId, embeddedAudioAssetId, ScreenTrackKind.ORIGINAL,
                "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.DRAFT,
                true, 0, 0L, T0, T0
        ));
        lenient().when(manageTracksUseCase.publishAudioTrack(eq(titleId), eq(entryId), any(UUID.class)))
                .thenAnswer(inv -> new ScreenEntryAudioTrackDTO(
                        inv.getArgument(2), entryId, embeddedAudioAssetId, ScreenTrackKind.ORIGINAL,
                        "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED,
                        true, 0, 0L, T0, T0
                ));
    }

    @Test
    @DisplayName("Scenarios A & H: Enabled flag + efficient-h264-v1 + 4K-only routes exclusively to INITIAL_OR_FULL immutable job with zero legacy job and attaches original + dubbed audio")
    void scenarioAAndH_enabledFlagEfficient4kOnlyAdmitsImmutableJobOnly() {
        stubSuccessfulLocalVideoProbeAndAttach();
        // Optional private dubbed audio probe & registration (Scenario H)
        when(localFirstSourcePort.probeLocalAudio("kiem-lai/ep01-dub.m4a", 1500.0)).thenReturn(
                new LocalAudioProbeView("kiem-lai/ep01-dub.m4a", "ep01-dub.m4a", 45_000_000L, "aac", 2, 48000, 1500.0, "vi", false,
                        new LocalSourceFileFingerprint("kiem-lai/ep01-dub.m4a", 45_000_000L, T0, "fk-dub"))
        );
        UUID dubAssetId = UUID.randomUUID();
        when(localFirstSourcePort.registerLocalAudio("kiem-lai/ep01-dub.m4a", ScreenTrackAccessMode.PRIVATE, entryId))
                .thenReturn(new RegisteredLocalMediaView(dubAssetId, 1, "AUDIO", "PRIVATE", "ep01-dub.m4a", "kiem-lai/ep01-dub.m4a", 45_000_000L, "b".repeat(64), "audio/mp4"));
        when(manageTracksUseCase.attachAudioTrack(
                eq(titleId), eq(entryId), eq(dubAssetId), eq(ScreenTrackKind.DUBBED),
                eq(ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL), isNull(), isNull(),
                anyString(), anyString(), eq(ScreenTrackAccessMode.PRIVATE), eq(false), anyInt()
        )).thenReturn(new ScreenEntryAudioTrackDTO(
                UUID.randomUUID(), entryId, dubAssetId, ScreenTrackKind.DUBBED,
                "vi", "Lồng tiếng", ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.DRAFT,
                false, 1, 0L, T0, T0
        ));

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = buildIngestUseCase(true);
        LocalFirstVideoIngestResult result = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "kiem-lai/ep01-4k.mp4", false, null,
                true, "zh", "Âm thanh gốc", true, true,
                "kiem-lai/ep01-dub.m4a", "vi", "Lồng tiếng",
                List.of("2160p"), "efficient-h264-v1", "init-4k-only-key"
        ));

        // Authoritative immutable admission assertions
        assertThat(result.packagingJobIntent()).isEqualTo("INITIAL_OR_FULL");
        assertThat(result.packagingStorageLayoutMode()).isEqualTo("SHARED_IMMUTABLE_RENDITIONS");
        assertThat(result.packagingOutcome()).isNotNull();
        assertThat(result.packagingOutcome().outcome()).isEqualTo("ENQUEUED");
        assertThat(result.embeddedOriginalAudioTrack()).isNotNull();
        assertThat(result.dubbedAudioTrack()).isNotNull();

        // Exactly ONE persisted job, with INITIAL_OR_FULL + EFFICIENT_H264_V1 + 2160p + idempotencyKey
        assertThat(savedJobs).hasSize(1);
        MediaVideoPackagingJob persisted = savedJobs.values().iterator().next();
        assertThat(persisted.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);
        assertThat(persisted.effectiveJobIntent()).isEqualTo(HlsPackagingJobIntent.INITIAL_OR_FULL);
        assertThat(persisted.effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(persisted.getRequestedRenditions()).isEqualTo("2160p");
        assertThat(persisted.getRequestIdempotencyKey()).isEqualTo("init-4k-only-key");

        // ZERO legacy hybrid packaging job created alongside immutable job!
        verify(legacyHybridPackagingUseCase, never()).requestHybridPackaging(any(), any());
        verify(legacyHybridPackagingUseCase, never()).requestHybridPackaging(any(), any(), any());
        verify(legacyHybridPackagingUseCase, never()).requestHybridPackaging(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Scenario B: Enabled flag + 4K + 1080p admits INITIAL_OR_FULL immutable job with both tiers")
    void scenarioB_enabledFlag4kPlus1080p() {
        stubSuccessfulLocalVideoProbeAndAttach();
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = buildIngestUseCase(true);

        LocalFirstVideoIngestResult result = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "kiem-lai/ep01-4k.mp4", false, null,
                true, "zh", "Âm thanh gốc", true, true,
                null, null, null,
                List.of("2160p", "1080p"), "efficient-h264-v1", "init-4k-1080"
        ));

        assertThat(result.packagingJobIntent()).isEqualTo("INITIAL_OR_FULL");
        assertThat(result.packagingStorageLayoutMode()).isEqualTo("SHARED_IMMUTABLE_RENDITIONS");
        assertThat(savedJobs).hasSize(1);
        MediaVideoPackagingJob persisted = savedJobs.values().iterator().next();
        assertThat(persisted.getRequestedRenditions()).isEqualTo("2160p,1080p");
        assertThat(persisted.effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        verify(legacyHybridPackagingUseCase, never()).requestHybridPackaging(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Scenario C: Disabled flag preserves legacy hybrid packaging workflow without creating immutable job")
    void scenarioC_disabledFlagPreservesLegacyWorkflow() {
        stubSuccessfulLocalVideoProbeAndAttach();
        UUID legacyJobId = UUID.randomUUID();
        when(legacyHybridPackagingUseCase.requestHybridPackaging(titleId, entryId, List.of("2160p"), "efficient-h264-v1"))
                .thenReturn(new HybridPackagingRequestOutcomeView("ENQUEUED", legacyJobId, "PENDING", videoAssetId, 1, null));

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = buildIngestUseCase(false);
        LocalFirstVideoIngestResult result = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "kiem-lai/ep01-4k.mp4", false, null,
                true, "zh", "Âm thanh gốc", true, true,
                null, null, null,
                List.of("2160p"), "efficient-h264-v1", "ignored-when-disabled"
        ));

        assertThat(result.packagingJobIntent()).isEqualTo("LEGACY_HYBRID");
        assertThat(result.packagingStorageLayoutMode()).isEqualTo("LEGACY_EXCLUSIVE_PACKAGE");
        assertThat(result.packagingOutcome().jobId()).isEqualTo(legacyJobId);
        assertThat(savedJobs).isEmpty();
        verify(legacyHybridPackagingUseCase, times(1))
                .requestHybridPackaging(titleId, entryId, List.of("2160p"), "efficient-h264-v1");
    }

    @Test
    @DisplayName("Scenarios D, E & F: Partial failure after source attach does NOT fall back to legacy; retry reconciles same source without duplicate attach and idempotency key replays cleanly")
    void scenariosD_E_F_partialFailureRetryAndIdempotentReplay() {
        stubSuccessfulLocalVideoProbeAndAttach();

        // Scenario D: Conflicting active job blocks immutable admission AFTER video attach
        MediaVideoPackagingJob conflictingActive = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), videoAssetId, sourceVersionId, 1,
                MediaVideoPackagingMode.LEGACY, null, HlsEncodingProfile.COMPAT_H264_V1,
                6, "veryfast", HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null, null, 3, T0
        );
        savedJobs.put(conflictingActive.getId(), conflictingActive);

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = buildIngestUseCase(true);
        IngestLocalVideoCommand cmd = new IngestLocalVideoCommand(
                titleId, entryId, "kiem-lai/ep01-4k.mp4", false, null,
                true, "zh", "Âm thanh gốc", true, true,
                null, null, null,
                List.of("2160p"), "efficient-h264-v1", "init-retry-key"
        );

        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(cmd))
                .isInstanceOf(ScreenLocalFirstPartialIngestException.class)
                .satisfies(ex -> {
                    ScreenLocalFirstPartialIngestException pe = (ScreenLocalFirstPartialIngestException) ex;
                    assertThat(pe.getFailedStage()).isEqualTo("ENQUEUE_PACKAGING");
                    assertThat(pe.isVideoAttached()).isTrue();
                    assertThat(pe.getVideoMediaAssetId()).isEqualTo(videoAssetId);
                    assertThat(pe.isRecoverableByRetry()).isTrue();
                });

        // Must NEVER silently fall back to legacy hybrid packaging
        verify(legacyHybridPackagingUseCase, never()).requestHybridPackaging(any(), any(), any(), any());

        // Scenario E: Clear conflicting job & retry -> reconciles existing attached video (ZERO duplicate registration!)
        savedJobs.clear();
        when(localFirstSourcePort.inspectLocalFirstAsset(videoAssetId)).thenReturn(Optional.of(
                new LocalFirstAssetSnapshot(videoAssetId, "VIDEO", "ACTIVE", "PUBLIC", 1,
                        "screen.local-video:" + entryId, "ep01-4k.mp4", "kiem-lai/ep01-4k.mp4",
                        3_200_000_000L, "video/mp4", SOURCE_SHA256)
        ));
        when(localFirstSourcePort.computeLocalSourceContentHash("kiem-lai/ep01-4k.mp4")).thenReturn(SOURCE_SHA256);

        LocalFirstVideoIngestResult retryRes = ingestUseCase.ingestLocalVideo(cmd);
        assertThat(retryRes.reconciledExistingVideo()).isTrue();
        assertThat(retryRes.packagingOutcome().outcome()).isEqualTo("ENQUEUED");
        assertThat(retryRes.packagingJobIntent()).isEqualTo("INITIAL_OR_FULL");
        assertThat(savedJobs).hasSize(1);
        UUID admittedJobId = retryRes.packagingOutcome().jobId();
        // Registration happened only ONCE (initial attempt), NOT duplicated on retry
        verify(localFirstSourcePort, times(1)).registerLocalVideoWithOptionalEmbeddedAudio(any(), any(), anyBoolean(), any(), any());

        // Scenario F: Duplicate click / replay with identical idempotencyKey -> returns REPLAYED_BY_IDEMPOTENCY_KEY, same jobId
        LocalFirstVideoIngestResult replayRes = ingestUseCase.ingestLocalVideo(cmd);
        assertThat(replayRes.packagingOutcome().outcome()).isEqualTo("REPLAYED_BY_IDEMPOTENCY_KEY");
        assertThat(replayRes.packagingOutcome().jobId()).isEqualTo(admittedJobId);
        assertThat(savedJobs).hasSize(1);
    }

    @Test
    @DisplayName("Scenarios G, I & J: Published SHARED_IMMUTABLE_RENDITIONS 4K package supports zero-copy add-1080p, rejects stale version, and returns RECOVERY_REQUIRED when R2 objects are missing")
    void scenariosG_I_J_subsequentAdd1080pStaleVersionAndMissingR2() throws Exception {
        // Setup attached video on entry + real ScreenIncrementalHlsAdapter + ManageScreenEntryIncrementalHlsUseCase
        ScreenEntry publishedEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", videoAssetId, null, 1500L, T0
        );
        publishedEntry.publish(T0);
        currentEntryRef.set(publishedEntry);

        UUID pkg4kId = UUID.randomUUID();
        UUID pkg4kUuid = UUID.randomUUID();
        UUID rendition4kId = UUID.randomUUID();
        UUID rendition4kUuid = UUID.randomUUID();
        ContentHash playlistSha = ContentHash.of(sha256Hex(PLAYLIST_BODY));
        ContentHash initSha = ContentHash.of(sha256Hex(INIT_BYTES));
        ContentHash segSha = ContentHash.of("c".repeat(64));
        ContentHash timelineSha = ContentHash.of("d".repeat(64));
        HlsRenditionObjectInventory inv4k = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", PLAYLIST_BODY.length(), playlistSha),
                new HlsRenditionObjectInventory.Entry("init.mp4", INIT_BYTES.length(), initSha),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1024L, segSha)
        ));
        StorageKey pkgPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, pkg4kUuid, HlsStorageKeyFormat.V2
        );
        StorageKey canonicalPrefix = HlsPackageKeyValidator.buildRenditionPrefix(
                videoAssetId, 1, rendition4kUuid, HlsStorageKeyFormat.V2
        );
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(canonicalPrefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(canonicalPrefix, "init.mp4");

        TrackPackageRecord active4kPkg = new TrackPackageRecord(
                pkg4kId, videoAssetId, sourceVersionId, 1, pkg4kUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(), "pub-bucket",
                pkgPrefix.value(), pkgPrefix.value() + "master.m3u8", "a".repeat(64),
                null, 4, 1500.0, null, null,
                "{\"profile\":\"efficient-h264-v1\",\"segDur\":4,\"video\":[{\"tier\":\"2160p\"}]}",
                "{}", 4096L, 4, "READY", T0, T0, T0,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow",
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 2L
        );
        MediaHlsVideoRendition verified4k = MediaHlsVideoRendition.createStaging(
                rendition4kId, rendition4kUuid, videoAssetId, sourceVersionId, 1,
                ContentHash.of(SOURCE_SHA256), "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 4,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket",
                canonicalPrefix, playlistKey, initKey, "att-1", T0
        );
        verified4k.markVerifiedAvailable("att-1", new VerifiedRenditionEvidence(
                initSha, "avc1.640033", 3840, 1608, 24.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"space\":\"bt709\"}",
                1, 4.0, timelineSha, inv4k.canonicalInventoryDigest(),
                10_000_000L, 8_000_000L, inv4k.totalSizeBytes(), inv4k.objectCount(), inv4k.toCanonicalJson(), T0
        ), T0);
        MediaHlsPackageRenditionRef ref4k = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), pkg4kId, rendition4kId, videoAssetId, sourceVersionId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, T0
        );

        when(trackPackagePort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(active4kPkg));
        when(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(active4kPkg));
        when(trackPackagePort.findById(pkg4kId)).thenReturn(Optional.of(active4kPkg));
        when(renditionPort.findRefsByPackageIdOrderBySortOrderAsc(pkg4kId)).thenReturn(List.of(ref4k));
        when(renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(pkg4kId)).thenReturn(List.of(ref4k));
        when(renditionPort.findByIdsForUpdateOrderByIdAsc(List.of(rendition4kId))).thenReturn(List.of(verified4k));
        when(renditionPort.findById(rendition4kId)).thenReturn(Optional.of(verified4k));
        when(renditionPort.findVerifiedByAssetAndSourceVersion(videoAssetId, sourceVersionId)).thenReturn(List.of(verified4k));

        MediaHlsIncrementalRenditionContractService mediaService = buildRealMediaIncrementalService(true);
        ScreenIncrementalHlsAdapter adapter = new ScreenIncrementalHlsAdapter(mediaService, true);
        ManageScreenEntryIncrementalHlsUseCase incUseCase = new ManageScreenEntryIncrementalHlsUseCase(
                titleRepository, entryRepository, audioTrackRepository, adapter, localFirstSourcePort
        );

        // Scenario G: Stale active package version (expected 99 != actual 2) -> rejected fail-closed (409 conflict)
        assertThatThrownBy(() -> incUseCase.requestAddMissingRenditions(
                titleId, entryId, pkg4kId, 99L, List.of("1080p"), "stale-ver-key"
        )).isInstanceOf(ScreenIncrementalHlsConflictException.class);

        // Scenario G2: Stale source version on explicit recovery -> rejected fail-closed
        assertThatThrownBy(() -> incUseCase.requestExplicitDeliveryRecovery(
                titleId, entryId, UUID.randomUUID(), List.of("2160p"), "efficient-h264-v1", "stale-sv-key"
        )).isInstanceOf(ScreenIncrementalHlsConflictException.class);

        // Scenario J: Missing R2 objects (Empty R2 bucket) -> explicit remote verification returns
        // EXPLICIT_DELIVERY_REBUILD_REQUIRED with safeForZeroCopyReuse=false (NO remote I/O under DB write locks, NO silent rebuild!)
        when(storagePort.inspectRemoteRendition(any()))
                .thenReturn(new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.MISSING_OBJECTS,
                        canonicalPrefix,
                        0, 0L, false, false, false,
                        null, null,
                        List.of("playlist.m3u8", "init.mp4", "seg_00001.m4s"),
                        List.of(), List.of(),
                        1, 0, T0, "Simulated empty R2 bucket"
                ));
        var missingStatus = incUseCase.getStatus(titleId, entryId, true);
        assertThat(missingStatus.recoveryAssessment().physicalAvailabilityState()).isEqualTo("MISSING_IN_REMOTE_STORAGE");
        assertThat(missingStatus.recoveryAssessment().decision()).isEqualTo("EXPLICIT_DELIVERY_REBUILD_REQUIRED");
        assertThat(missingStatus.recoveryAssessment().safeForZeroCopyReuse()).isFalse();
        assertThat(missingStatus.recoveryAssessment().eligibleForExplicitDeliveryRebuild()).isTrue();
        assertThat(savedJobs).isEmpty();

        // Scenario J2: Legacy EXCLUSIVE_PACKAGE_PREFIX rejected on add-renditions with RECOVERY_REQUIRED (zero silent full re-encode!)
        UUID legacyPkgId = UUID.randomUUID();
        TrackPackageRecord legacyPkg = new TrackPackageRecord(
                legacyPkgId, videoAssetId, sourceVersionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(), "pub-bucket",
                pkgPrefix.value(), pkgPrefix.value() + "master.m3u8", "a".repeat(64),
                null, 4, 1500.0, null, null, "[\"2160p\"]", "{}", 4096L, 4, "READY", T0, T0, T0,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow",
                HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 1L
        );
        when(trackPackagePort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyPkg));
        IncrementalJobRequestOutcomeView legacyBlocked = incUseCase.requestAddMissingRenditions(
                titleId, entryId, legacyPkgId, 1L, List.of("1080p"), "add-on-legacy"
        );
        assertThat(legacyBlocked.outcome()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(legacyBlocked.jobId()).isNull();
        assertThat(savedJobs).isEmpty();

        // Restore active SHARED_IMMUTABLE_RENDITIONS package for Scenario I
        when(trackPackagePort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(active4kPkg));

        // Scenario I: Verified present R2 objects -> remote status confirms SAFE_TO_REUSE_FOR_INCREMENTAL
        // and add-renditions admits INCREMENTAL_ADD_RENDITIONS encoding ONLY 1080p and reusing 2160p!
        when(storagePort.inspectRemoteRendition(any()))
                .thenReturn(new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.COMPLETE_MATCH,
                        canonicalPrefix,
                        3, inv4k.totalSizeBytes(), true, true, true,
                        playlistSha, initSha,
                        List.of(), List.of(), List.of(),
                        1, 2, T0, "Verified complete match"
                ));
        var verifiedStatus = incUseCase.getStatus(titleId, entryId, true);
        assertThat(verifiedStatus.recoveryAssessment().physicalAvailabilityState()).isEqualTo("VERIFIED_PRESENT");
        assertThat(verifiedStatus.recoveryAssessment().safeForZeroCopyReuse()).isTrue();

        IncrementalJobRequestOutcomeView add1080Res = incUseCase.requestAddMissingRenditions(
                titleId, entryId, pkg4kId, 2L, List.of("1080p"), "add-1080p-key"
        );
        assertThat(add1080Res.outcome()).isEqualTo("ENQUEUED");
        assertThat(add1080Res.jobIntent()).isEqualTo("INCREMENTAL_ADD_RENDITIONS");
        assertThat(add1080Res.targetRenditions()).containsExactly("2160p", "1080p");
        assertThat(add1080Res.encodeOnlyTiers()).containsExactly("1080p");
        assertThat(add1080Res.reuseTiers()).containsExactly("2160p");
        assertThat(savedJobs).hasSize(1);
        MediaVideoPackagingJob incJob = savedJobs.get(add1080Res.jobId());
        assertThat(incJob.effectiveJobIntent()).isEqualTo(HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS);
        assertThat(incJob.getExpectedActiveVideoPackageId()).isEqualTo(pkg4kId);
        assertThat(incJob.getExpectedActiveVideoPackageVersion()).isEqualTo(2L);
    }

    private static String sha256Hex(String content) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(content.getBytes(StandardCharsets.UTF_8)));
    }
}
