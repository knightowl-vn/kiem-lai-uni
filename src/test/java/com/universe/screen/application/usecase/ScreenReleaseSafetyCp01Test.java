package com.universe.screen.application.usecase;

import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVisibility;
import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.commands.UpdateScreenTitleCommand;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO;
import com.universe.screen.application.exceptions.InvalidScreenTitleStructureChangeException;
import com.universe.screen.application.exceptions.ScreenEntrySlugAlreadyExistsException;
import com.universe.screen.application.exceptions.ScreenPublicationReadinessException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryVideoBinding;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoTierView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Focused regression suite for MS08-RELEASE-SAFETY-FIX01 (CP-01):
 * AUD-02 (deterministic CHAR(36) lock ordering), AUD-07 (truthful guidance),
 * AUD-08 (public audio readiness preservation on archive), AUD-09 (truthful LF-03 title errors),
 * AUD-22 (detach/re-attach original-audio consistency), and AUD-23 (structural & terminal invariants).
 */
@DisplayName("MS08 Release Safety CP-01 Regression Tests")
class ScreenReleaseSafetyCp01Test {

    private static final Instant NOW = Instant.parse("2026-12-08T03:00:00Z");

    /**
     * Boundary UUID pair where signed {@link UUID#compareTo(UUID)} disagrees with unsigned
     * {@code CHAR(36)} lexicographical {@link String#compareTo(String)}:
     * {@code UUID_8000.compareTo(UUID_7FFF) < 0}, while
     * {@code UUID_7FFF.toString().compareTo(UUID_8000.toString()) < 0}.
     */
    private static final UUID UUID_7FFF = UUID.fromString("7fffffff-ffff-4fff-8fff-ffffffffffff");
    private static final UUID UUID_8000 = UUID.fromString("80000000-0000-4000-8000-000000000001");

    @Nested
    @DisplayName("AUD-02: Deterministic Multi-Asset Lock Ordering (UUID::toString / CHAR(36))")
    class Aud02LockOrderingTests {

        @Test
        @DisplayName("Boundary UUID pair proves signed UUID.compareTo disagrees with CHAR(36) UUID.toString().compareTo")
        void boundaryUuidsDisagreeBetweenSignedCompareToAndChar36StringCompareTo() {
            assertThat(UUID_8000.compareTo(UUID_7FFF)).isNegative();
            assertThat(UUID_7FFF.toString().compareTo(UUID_8000.toString())).isNegative();
        }

        @Test
        @DisplayName("ReplaceScreenEntryVideoUseCase locks MediaAssets in UUID::toString order in both replacement directions")
        void replaceVideoLocksAssetsInStringOrderRegardlessOfDirection() {
            for (boolean replace8000With7fff : new boolean[]{true, false}) {
                UUID currentId = replace8000With7fff ? UUID_8000 : UUID_7FFF;
                UUID incomingId = replace8000With7fff ? UUID_7FFF : UUID_8000;

                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaValidationPort validationPort = mock(ScreenMediaValidationPort.class);
                ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);

                UUID titleId = UUID.randomUUID();
                UUID entryId = UUID.randomUUID();
                ScreenTitle title = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
                ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, currentId, null, 1200L, NOW);

                List<UUID> lockOrder = new ArrayList<>();
                when(titleRepo.existsById(titleId)).thenReturn(true);
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
                when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(currentId));
                doAnswer(inv -> {
                    lockOrder.add(inv.getArgument(0));
                    return null;
                }).when(visibilityPort).lockAndValidateActiveVideoAsset(any(UUID.class));
                when(visibilityPort.lockAndInspectVideoMediaAsset(any(UUID.class))).thenAnswer(inv -> {
                    UUID id = inv.getArgument(0);
                    lockOrder.add(id);
                    return new ScreenMediaAssetInspectionDTO(id, "VIDEO", "ACTIVE");
                });
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
                when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));

                ReplaceScreenEntryVideoUseCase useCase = new ReplaceScreenEntryVideoUseCase(
                        titleRepo, entryRepo, validationPort, visibilityPort, () -> NOW
                );
                useCase.execute(titleId, entryId, incomingId, currentId);

                assertThat(lockOrder).containsExactly(UUID_7FFF, UUID_8000);
            }
        }

        @Test
        @DisplayName("PublishScreenTitleUseCase and ArchiveScreenTitleUseCase lock MediaAssets in UUID::toString order")
        void publishAndArchiveTitleLockAssetsInStringOrder() {
            UUID titleId = UUID.randomUUID();
            UUID ep1Id = UUID.randomUUID();
            UUID ep2Id = UUID.randomUUID();

            // PublishScreenTitleUseCase
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);

                ScreenTitle draftTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
                ScreenEntry ep1 = ScreenEntry.createDraft(ep1Id, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, UUID_8000, null, 1200L, NOW);
                ScreenEntry ep2 = ScreenEntry.createDraft(ep2Id, titleId, "ep-2", ScreenEntryType.EPISODE, 2, "Ep 2", null, UUID_7FFF, null, 1200L, NOW);
                ep1.publish(NOW);
                ep2.publish(NOW);

                List<UUID> lockOrder = new ArrayList<>();
                when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(ep1, ep2));
                doAnswer(inv -> {
                    lockOrder.add(inv.getArgument(0));
                    return null;
                }).when(visibilityPort).lockAndValidateActiveVideoAsset(any(UUID.class));
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
                when(entryRepo.findPublishedEntryVideoBindingsByTitleIdCurrentRead(titleId)).thenReturn(List.of(
                        new EntryVideoBinding(ep1Id, UUID_8000),
                        new EntryVideoBinding(ep2Id, UUID_7FFF)
                ));
                when(titleRepo.save(any(ScreenTitle.class))).thenAnswer(inv -> inv.getArgument(0));

                PublishScreenTitleUseCase publishTitleUseCase = new PublishScreenTitleUseCase(
                        titleRepo, entryRepo, visibilityPort, () -> NOW
                );
                publishTitleUseCase.execute(titleId);

                assertThat(lockOrder).containsExactly(UUID_7FFF, UUID_8000);
            }

            // ArchiveScreenTitleUseCase
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);

                ScreenTitle pubTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
                pubTitle.publish(NOW);
                ScreenEntry ep1 = ScreenEntry.createDraft(ep1Id, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, UUID_8000, null, 1200L, NOW);
                ScreenEntry ep2 = ScreenEntry.createDraft(ep2Id, titleId, "ep-2", ScreenEntryType.EPISODE, 2, "Ep 2", null, UUID_7FFF, null, 1200L, NOW);
                ep1.publish(NOW);
                ep2.publish(NOW);

                List<UUID> lockOrder = new ArrayList<>();
                when(entryRepo.findByTitleId(titleId)).thenReturn(List.of(ep1, ep2));
                when(visibilityPort.lockAndInspectVideoMediaAsset(any(UUID.class))).thenAnswer(inv -> {
                    UUID id = inv.getArgument(0);
                    lockOrder.add(id);
                    return new ScreenMediaAssetInspectionDTO(id, "VIDEO", "ACTIVE");
                });
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(pubTitle));
                when(entryRepo.findEntryVideoBindingsByTitleIdCurrentRead(titleId)).thenReturn(List.of(
                        new EntryVideoBinding(ep1Id, UUID_8000),
                        new EntryVideoBinding(ep2Id, UUID_7FFF)
                ));
                when(titleRepo.save(any(ScreenTitle.class))).thenAnswer(inv -> inv.getArgument(0));

                ArchiveScreenTitleUseCase archiveTitleUseCase = new ArchiveScreenTitleUseCase(
                        titleRepo, entryRepo, visibilityPort, () -> NOW
                );
                archiveTitleUseCase.execute(titleId);

                assertThat(lockOrder).containsExactly(UUID_7FFF, UUID_8000);
            }
        }

        @Test
        @DisplayName("HlsPackagingRetentionPolicy matches the exact same UUID::toString lock order")
        void hybridCompletionLocksVideoAndAudioAssetsInSameStringOrder() {
            MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
            MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
            MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);

            UUID jobId = UUID.randomUUID();
            UUID attemptPkgId = UUID.randomUUID();
            UUID targetVideoPkgId = UUID.randomUUID();
            UUID audioVerId = UUID.randomUUID();

            MediaAsset videoAsset = MediaAsset.registerInitial(UUID_8000, MediaType.VIDEO, MediaVisibility.PRIVATE, NOW);
            MediaAsset audioAsset = MediaAsset.registerInitial(UUID_7FFF, MediaType.AUDIO, MediaVisibility.PRIVATE, NOW);
            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(jobId, UUID_8000, UUID.randomUUID(), 1, 3, NOW);
            job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(5), NOW);

            List<UUID> lockOrder = new ArrayList<>();
            when(assetRepo.findByIdForUpdate(any(UUID.class))).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                lockOrder.add(id);
                return id.equals(UUID_8000) ? Optional.of(videoAsset) : Optional.of(audioAsset);
            });
            when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));

            HlsPackagingRetentionPolicy retentionPolicy = new HlsPackagingRetentionPolicy(
                    assetRepo, jobRepo, trackPkgPort, () -> NOW.plusSeconds(10)
            );

            TrackPackageRecord candidate = new TrackPackageRecord(
                    UUID.randomUUID(), UUID_7FFF, audioVerId, 1, UUID.randomUUID(),
                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                    "r2-hls", "hls-pub", "objects/hls/a/", "objects/hls/a/audio.m3u8",
                    "1".repeat(64), targetVideoPkgId, 6, 12.0, 48000, 2, "{}", "{}", 2048L, 4, "READY", NOW, NOW, NOW
            );

            // Even if downstream fencing rejects due to empty target providers, STEP 1 asset lock order is already captured
            assertThatThrownBy(() -> retentionPolicy.publishVerifiedAudioOnlyReadyPackage(
                    UUID_8000, jobId, attemptPkgId, "worker-1", 1L, 1,
                    targetVideoPkgId, UUID_7FFF, audioVerId, 1,
                    HlsStorageDestination.PUBLIC_HLS, candidate, List.of()
            )).isInstanceOf(RuntimeException.class);

            assertThat(lockOrder).containsExactly(UUID_7FFF, UUID_8000);
        }
    }

    @Nested
    @DisplayName("AUD-07: Truthful PUBLISHED Replacement Guidance")
    class Aud07GuidanceTests {

        @Test
        @DisplayName("Local-First PUBLISHED refusal copy never recommends Archiving or mentions V106")
        void publishedLocalFirstRefusalNeverRecommendsArchive() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);

            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID existingVideoId = UUID.randomUUID();
            ScreenTitle title = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            title.publish(NOW);
            ScreenEntry pubEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, existingVideoId, null, 1200L, NOW);
            pubEntry.publish(NOW);

            when(localPort.isLocalFirstEnabled()).thenReturn(true);
            when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
            when(entryRepo.findById(entryId)).thenReturn(Optional.of(pubEntry));

            ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                    titleRepo, entryRepo, audioRepo, localPort,
                    mock(AttachScreenEntryVideoUseCase.class),
                    mock(ReplaceScreenEntryVideoUseCase.class),
                    mock(ManageScreenEntryTracksUseCase.class),
                    mock(ManageScreenEntryHybridPackagingUseCase.class)
            );

            IngestLocalVideoCommand cmd = new IngestLocalVideoCommand(
                    titleId, entryId, "ep01-new.mp4", true, existingVideoId,
                    true, "zh", "Âm thanh gốc", true, true
            );

            assertThatThrownBy(() -> useCase.ingestLocalVideo(cmd))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Đã xuất bản (PUBLISHED)")
                    .hasMessageNotContaining("Lưu trữ (Archive)")
                    .hasMessageNotContaining("Archive")
                    .hasMessageNotContaining("V106");
        }
    }

    @Nested
    @DisplayName("AUD-08: Protect Live Public Audio Readiness on Audio Track Archival")
    class Aud08AudioArchiveProtectionTests {

        @Test
        @DisplayName("Blocks archiving the last compatible READY PUBLISHED PUBLIC audio on a live PUBLISHED Local-First entry")
        void blocksArchivingLastReadyPublishedPublicAudioOnPublishedLocalFirstEntry() {
            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID videoId = UUID.randomUUID();
            UUID publicAudio1Id = UUID.randomUUID();
            UUID privateDubId = UUID.randomUUID();
            UUID draftPublicId = UUID.randomUUID();
            UUID unreadyPublicId = UUID.randomUUID();

            ScreenEntryAudioTrack pubReadyTrack = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, publicAudio1Id, ScreenTrackKind.ORIGINAL, "zh", "Original",
                    ScreenTrackAccessMode.PUBLIC, true, 0, NOW
            );
            pubReadyTrack.publish(NOW);

            ScreenEntryAudioTrack privateDub = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, privateDubId, ScreenTrackKind.DUBBED, "vi", "Private Dub",
                    ScreenTrackAccessMode.PRIVATE, false, 1, NOW
            );
            privateDub.publish(NOW);

            ScreenEntryAudioTrack draftPublic = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, draftPublicId, ScreenTrackKind.DUBBED, "vi", "Draft Public",
                    ScreenTrackAccessMode.PUBLIC, false, 2, NOW
            );

            ScreenEntryAudioTrack unreadyPublic = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, unreadyPublicId, ScreenTrackKind.DUBBED, "en", "Unready Public",
                    ScreenTrackAccessMode.PUBLIC, false, 3, NOW
            );
            unreadyPublic.publish(NOW);

            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
            ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);
            ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
            ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

            ScreenTitle pubTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            pubTitle.publish(NOW);
            ScreenEntry pubEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            pubEntry.publish(NOW);

            when(titleRepo.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
            when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(pubEntry));
            when(audioRepo.findByIdForUpdate(pubReadyTrack.getId())).thenReturn(Optional.of(pubReadyTrack));
            when(audioRepo.findByIdForUpdate(privateDub.getId())).thenReturn(Optional.of(privateDub));
            when(audioRepo.findByIdForUpdate(draftPublic.getId())).thenReturn(Optional.of(draftPublic));
            when(audioRepo.findByScreenEntryId(entryId))
                    .thenReturn(List.of(pubReadyTrack, privateDub, draftPublic, unreadyPublic));
            for (ScreenEntryAudioTrack t : List.of(pubReadyTrack, privateDub, draftPublic, unreadyPublic)) {
                when(audioRepo.findCurrentReadStateByIdForShare(t.getId())).thenAnswer(inv -> Optional.of(
                        new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                                t.getId(), t.getAudioMediaAssetId(), t.getAccessMode(), t.getPublicationStatus()
                        )
                ));
            }
            when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);
            when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                    videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                    List.of(
                            new AudioTrackPackagingStatusView(publicAudio1Id, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                            new AudioTrackPackagingStatusView(privateDubId, "PRIVATE", "PRIVATE_HLS", 1, true, true, UUID.randomUUID()),
                            new AudioTrackPackagingStatusView(draftPublicId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                            new AudioTrackPackagingStatusView(unreadyPublicId, "PUBLIC", "PUBLIC_HLS", 1, false, false, null)
                    ),
                    true
            ));

            ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                    titleRepo, entryRepo, audioRepo, subRepo, trackMedia,
                    mock(com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.class),
                    null, visibilityPort, hybridPort
            );

            // Archiving the ONLY compatible READY PUBLISHED PUBLIC audio must be blocked even though PRIVATE, DRAFT, and unready PUBLIC exist
            assertThatThrownBy(() -> useCase.archiveAudioTrack(titleId, entryId, pubReadyTrack.getId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("luồng âm thanh công khai");
            assertThat(pubReadyTrack.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
            verify(audioRepo, never()).save(pubReadyTrack);

            // Archiving optional PRIVATE dub or DRAFT public audio on the SAME live PUBLISHED entry MUST remain allowed
            when(audioRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            ScreenEntryAudioTrackDTO archivedPrivate = useCase.archiveAudioTrack(titleId, entryId, privateDub.getId());
            assertThat(archivedPrivate.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);

            ScreenEntryAudioTrackDTO archivedDraft = useCase.archiveAudioTrack(titleId, entryId, draftPublic.getId());
            assertThat(archivedDraft.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        }

        @Test
        @DisplayName("Allows archiving a PUBLISHED PUBLIC audio when another compatible READY PUBLISHED PUBLIC audio remains, and allows legacy MP4 / idempotent already-archived")
        void allowsArchivingWhenBackupReadyPublicAudioExistsOrLegacyMp4OrAlreadyArchived() {
            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID videoId = UUID.randomUUID();
            UUID audio1Id = UUID.randomUUID();
            UUID audio2Id = UUID.randomUUID();

            ScreenEntryAudioTrack track1 = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, audio1Id, ScreenTrackKind.ORIGINAL, "zh", "Original",
                    ScreenTrackAccessMode.PUBLIC, true, 0, NOW
            );
            track1.publish(NOW);
            ScreenEntryAudioTrack track2 = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, audio2Id, ScreenTrackKind.DUBBED, "vi", "Public Dub",
                    ScreenTrackAccessMode.PUBLIC, false, 1, NOW
            );
            track2.publish(NOW);

            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
            ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);
            ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
            ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

            ScreenTitle pubTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            pubTitle.publish(NOW);
            ScreenEntry pubEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            pubEntry.publish(NOW);

            when(titleRepo.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
            when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(pubEntry));
            when(audioRepo.findByIdForUpdate(track1.getId())).thenReturn(Optional.of(track1));
            when(audioRepo.findByIdForUpdate(track2.getId())).thenReturn(Optional.of(track2));
            when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(track1, track2));
            when(audioRepo.findCurrentReadStateByIdForShare(track1.getId())).thenAnswer(inv -> Optional.of(
                    new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                            track1.getId(), track1.getAudioMediaAssetId(), track1.getAccessMode(), track1.getPublicationStatus()
                    )
            ));
            when(audioRepo.findCurrentReadStateByIdForShare(track2.getId())).thenAnswer(inv -> Optional.of(
                    new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                            track2.getId(), track2.getAudioMediaAssetId(), track2.getAccessMode(), track2.getPublicationStatus()
                    )
            ));
            when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);
            when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                    videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                    List.of(
                            new AudioTrackPackagingStatusView(audio1Id, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                            new AudioTrackPackagingStatusView(audio2Id, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())
                    ),
                    true
            ));
            when(audioRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

            ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                    titleRepo, entryRepo, audioRepo, subRepo, trackMedia,
                    mock(com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.class),
                    null, visibilityPort, hybridPort
            );

            // 1. Allowed because track2 is another compatible READY PUBLISHED PUBLIC audio
            ScreenEntryAudioTrackDTO archived1 = useCase.archiveAudioTrack(titleId, entryId, track1.getId());
            assertThat(archived1.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);

            // 2. Idempotent call on already-archived track1 succeeds without error
            ScreenEntryAudioTrackDTO idempotent = useCase.archiveAudioTrack(titleId, entryId, track1.getId());
            assertThat(idempotent.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);

            // 3. Now archiving track2 is blocked (it is the LAST surviving compatible READY PUBLISHED PUBLIC track)
            assertThatThrownBy(() -> useCase.archiveAudioTrack(titleId, entryId, track2.getId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("luồng âm thanh công khai");

            // 4. Legacy MP4 entry (isLocalFirstHlsOnlyVideo == false) allows archiving track2
            when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(false);
            ScreenEntryAudioTrackDTO archivedLegacy = useCase.archiveAudioTrack(titleId, entryId, track2.getId());
            assertThat(archivedLegacy.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        }

        @Test
        @DisplayName("CP01-R1: archiveAudioTrack uses PRIMARY id ASC LOCK IN SHARE MODE current-read (immune to stale findByScreenEntryId snapshot) and never calls non-locking titleRepo.findById")
        void archiveAudioTrackUsesPrimaryKeyIdAscCurrentReadAndRejectsStaleSnapshot() {
            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID videoId = UUID.randomUUID();
            UUID audio1Id = UUID.randomUUID();
            UUID audio2Id = UUID.randomUUID();

            // Force deterministic track1Id < track2Id in CHAR(36) UUID::toString order
            UUID track1Id = UUID.fromString("11111111-1111-4111-8111-111111111111");
            UUID track2Id = UUID.fromString("99999999-9999-4999-8999-999999999999");

            // Stale MVCC snapshot returned by non-locking findByScreenEntryId still shows BOTH tracks PUBLISHED
            ScreenEntryAudioTrack staleTrack1 = ScreenEntryAudioTrack.createDraft(
                    track1Id, entryId, audio1Id, ScreenTrackKind.ORIGINAL, "zh", "Original",
                    ScreenTrackAccessMode.PUBLIC, true, 0, NOW
            );
            staleTrack1.publish(NOW);
            ScreenEntryAudioTrack track2 = ScreenEntryAudioTrack.createDraft(
                    track2Id, entryId, audio2Id, ScreenTrackKind.DUBBED, "vi", "Public Dub",
                    ScreenTrackAccessMode.PUBLIC, false, 1, NOW
            );
            track2.publish(NOW);

            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
            ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);
            ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
            ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

            ScreenEntry pubEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            pubEntry.publish(NOW);

            List<String> lockTrace = new ArrayList<>();
            when(titleRepo.findStatusByIdForShare(titleId)).thenAnswer(inv -> {
                lockTrace.add("TITLE_SHARE:" + titleId);
                return Optional.of(ScreenPublicationStatus.PUBLISHED);
            });
            when(entryRepo.findByIdForUpdate(entryId)).thenAnswer(inv -> {
                lockTrace.add("ENTRY_X:" + entryId);
                return Optional.of(pubEntry);
            });
            when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(track2, staleTrack1));
            // Current-read reveals track1 was ALREADY committed as ARCHIVED by another transaction!
            when(audioRepo.findCurrentReadStateByIdForShare(track1Id)).thenAnswer(inv -> {
                lockTrace.add("TRACK_SHARE:" + track1Id);
                return Optional.of(new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                        track1Id, audio1Id, ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.ARCHIVED
                ));
            });
            when(audioRepo.findByIdForUpdate(track2Id)).thenAnswer(inv -> {
                lockTrace.add("TRACK_X:" + track2Id);
                return Optional.of(track2);
            });
            when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);
            when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                    videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                    List.of(
                            new AudioTrackPackagingStatusView(audio1Id, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                            new AudioTrackPackagingStatusView(audio2Id, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())
                    ),
                    true
            ));

            ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                    titleRepo, entryRepo, audioRepo, subRepo, trackMedia,
                    mock(com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.class),
                    null, visibilityPort, hybridPort
            );

            assertThatThrownBy(() -> useCase.archiveAudioTrack(titleId, entryId, track2Id))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("luồng âm thanh công khai")
                    .hasMessageContaining("PUBLISHED")
                    .hasMessageContaining("READY");

            verify(titleRepo, never()).findById(any());
            verify(audioRepo, never()).save(any());
            assertThat(lockTrace).containsExactly(
                    "TITLE_SHARE:" + titleId,
                    "ENTRY_X:" + entryId,
                    "TRACK_SHARE:" + track1Id,
                    "TRACK_X:" + track2Id
            );
        }
    }

    @Nested
    @DisplayName("AUD-09: Truthful Title Publication LF-03 Readiness Errors")
    class Aud09TitlePublishReadinessTests {

        @Test
        @DisplayName("PublishScreenTitleUseCase throws ScreenPublicationReadinessException when a PUBLISHED Local-First child entry fails LF-03 readiness")
        void publishTitleThrowsActionableReadinessException() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID videoId = UUID.randomUUID();

            ScreenTitle draftTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry pubEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            pubEntry.publish(NOW);

            when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(pubEntry));
            when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
            when(entryRepo.findPublishedEntryVideoBindingsByTitleIdCurrentRead(titleId))
                    .thenReturn(List.of(new EntryVideoBinding(entryId, videoId)));
            when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);
            when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());

            PublishScreenTitleUseCase useCase = new PublishScreenTitleUseCase(
                    titleRepo, entryRepo, visibilityPort, () -> NOW, null, audioRepo, hybridPort
            );

            assertThatThrownBy(() -> useCase.execute(titleId))
                    .isInstanceOf(ScreenPublicationReadinessException.class)
                    .hasMessageContaining("Local-First (HLS-only)")
                    .hasMessageContaining("luồng âm thanh PUBLIC");
        }
    }

    @Nested
    @DisplayName("AUD-22: Detach & Re-Attach Original Audio Consistency")
    class Aud22ReattachConsistencyTests {

        @Test
        @DisplayName("Re-attach after detach archives entry-owned stale embedded ORIGINAL audio and preserves manual standalone audio")
        void reattachArchivesStaleEntryOwnedEmbeddedOriginalAndPreservesStandalone() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
            AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
            ReplaceScreenEntryVideoUseCase replaceUseCase = mock(ReplaceScreenEntryVideoUseCase.class);
            ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
            ManageScreenEntryHybridPackagingUseCase packagingUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID newVideoId = UUID.randomUUID();
            UUID newAudioId = UUID.randomUUID();
            UUID staleEmbeddedAudioId = UUID.randomUUID();
            UUID manualStandaloneAudioId = UUID.randomUUID();

            ScreenTitle title = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry detachedEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 1200L, NOW);

            ScreenEntryAudioTrack staleEmbeddedTrack = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, staleEmbeddedAudioId, ScreenTrackKind.ORIGINAL, "zh", "Old Embedded",
                    ScreenTrackAccessMode.PUBLIC, true, 0, NOW
            );
            ScreenEntryAudioTrack manualStandaloneTrack = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, manualStandaloneAudioId, ScreenTrackKind.ORIGINAL, "zh", "Manual FLAC",
                    ScreenTrackAccessMode.PUBLIC, false, 1, NOW
            );

            when(localPort.isLocalFirstEnabled()).thenReturn(true);
            when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
            when(entryRepo.findById(entryId)).thenReturn(Optional.of(detachedEntry));
            when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(staleEmbeddedTrack, manualStandaloneTrack));
            when(localPort.probeLocalVideo("ep01-v2.mp4")).thenReturn(sampleVideoProbe("ep01-v2.mp4"));
            when(localPort.inspectLocalFirstAsset(staleEmbeddedAudioId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                    staleEmbeddedAudioId, "AUDIO", "ACTIVE", "PRIVATE", 1,
                    "screen.local-audio:" + entryId, "ep01-v1.mp4", "ep01-v1.mp4", 40000L, "video/mp4", "hash-v1"
            )));
            when(localPort.inspectLocalFirstAsset(manualStandaloneAudioId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                    manualStandaloneAudioId, "AUDIO", "ACTIVE", "PRIVATE", 1,
                    "screen.local-audio:" + entryId, "manual.m4a", "manual.m4a", 15000L, "audio/mp4", "hash-manual"
            )));
            when(localPort.registerLocalVideo("ep01-v2.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                    newVideoId, 1, "VIDEO", "PRIVATE", "ep01-v2.mp4", "ep01-v2.mp4", 50000L, "hash-v2", "video/mp4"
            ));
            when(localPort.registerLocalAudio("ep01-v2.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                    newAudioId, 1, "AUDIO", "PRIVATE", "ep01-v2.mp4", "ep01-v2.mp4", 50000L, "hash-v2", "video/mp4"
            ));
            when(attachUseCase.execute(titleId, entryId, newVideoId)).thenReturn(ScreenEntryDTO.from(detachedEntry));
            when(tracksUseCase.attachAudioTrack(
                    eq(titleId), eq(entryId), eq(newAudioId), any(),
                    eq(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION), eq(newVideoId), eq(1),
                    anyString(), anyString(), any(), anyBoolean(), anyInt()
            ))
                    .thenReturn(new ScreenEntryAudioTrackDTO(
                            UUID.randomUUID(), entryId, newAudioId, ScreenTrackKind.ORIGINAL, "zh", "Âm thanh gốc",
                            ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.DRAFT, true, 0, 1L, NOW, NOW
                    ));
            when(tracksUseCase.publishAudioTrack(eq(titleId), eq(entryId), any())).thenAnswer(inv -> new ScreenEntryAudioTrackDTO(
                    inv.getArgument(2), entryId, newAudioId, ScreenTrackKind.ORIGINAL, "zh", "Âm thanh gốc",
                    ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
            ));
            when(packagingUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                    "ENQUEUED", UUID.randomUUID(), "PENDING", newVideoId, 1, null
            ));

            com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                    mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
            when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
            when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenReturn(
                    new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                            "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                            newVideoId, 1, List.of("1080p"), List.of("1080p"), List.of(), "Enqueued"
                    )
            );
            ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                    titleRepo, entryRepo, audioRepo, localPort, attachUseCase, replaceUseCase, tracksUseCase, packagingUseCase, incrementalPort
            );

            useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                    titleId, entryId, "ep01-v2.mp4", false, null,
                    true, "zh", "Âm thanh gốc", true, true
            ));

            // Stale entry-owned embedded ORIGINAL audio WAS archived; manual standalone audio WAS preserved!
            verify(tracksUseCase).archiveAudioTrack(titleId, entryId, staleEmbeddedTrack.getId());
            verify(tracksUseCase, never()).archiveAudioTrack(titleId, entryId, manualStandaloneTrack.getId());
        }

        @Test
        @DisplayName("Re-attach fails closed when an ambiguous untagged local .mp4 ORIGINAL default track exists")
        void reattachFailsClosedOnAmbiguousUntaggedMp4OriginalDefaultTrack() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
            AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
            ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);

            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID untaggedAudioId = UUID.randomUUID();

            ScreenTitle title = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry detachedEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, null, null, 1200L, NOW);
            ScreenEntryAudioTrack untaggedDefaultMp4 = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, untaggedAudioId, ScreenTrackKind.ORIGINAL, "zh", "Untagged MP4 Audio",
                    ScreenTrackAccessMode.PUBLIC, true, 0, NOW
            );

            when(localPort.isLocalFirstEnabled()).thenReturn(true);
            when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
            when(entryRepo.findById(entryId)).thenReturn(Optional.of(detachedEntry));
            when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(untaggedDefaultMp4));
            when(localPort.probeLocalVideo("ep01-v2.mp4")).thenReturn(sampleVideoProbe("ep01-v2.mp4"));
            // clientTag == null -> provenance cannot be proven to belong exclusively to this entry's prior embedded audio!
            when(localPort.inspectLocalFirstAsset(untaggedAudioId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                    untaggedAudioId, "AUDIO", "ACTIVE", "PRIVATE", 1,
                    null, "unknown.mp4", "unknown.mp4", 40000L, "video/mp4", "hash-unknown"
            )));

            ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                    titleRepo, entryRepo, audioRepo, localPort, attachUseCase,
                    mock(ReplaceScreenEntryVideoUseCase.class), tracksUseCase, mock(ManageScreenEntryHybridPackagingUseCase.class)
            );

            assertThatThrownBy(() -> useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                    titleId, entryId, "ep01-v2.mp4", false, null,
                    true, "zh", "Âm thanh gốc", true, true
            )))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("không rõ nguồn gốc");

            // Must fail BEFORE registering/attaching/archiving anything!
            verify(localPort, never()).registerLocalVideo(any(), any());
            verify(attachUseCase, never()).execute(any(), any(), any());
            verify(tracksUseCase, never()).archiveAudioTrack(any(), any(), any());
        }

        private LocalVideoProbeView sampleVideoProbe(String path) {
            return new LocalVideoProbeView(
                    path, path, 50000L, 1920, 1080, 1920, 1080, 1200.0, "h264",
                    true, 1, "aac", 2, 48000, "zh",
                    List.of(new LocalVideoTierView("1080p", "1080p", 1920, 1080, 21, 5000)),
                    true, null
            );
        }
    }

    @Nested
    @DisplayName("AUD-23: Structural & Terminal Lifecycle Invariants")
    class Aud23InvariantsTests {

        @Test
        @DisplayName("UpdateScreenTitleUseCase rejects incompatible SERIES <-> FEATURE structure changes when child entries exist")
        void updateTitleRejectsIncompatibleStructureChangeWithExistingEntries() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            ScreenMediaValidationPort mediaValidation = mock(ScreenMediaValidationPort.class);

            UUID titleId = UUID.randomUUID();
            ScreenTitle seriesTitle = ScreenTitle.createDraft(titleId, "t1", "Series", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry episode = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", NOW);

            when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(seriesTitle));
            when(entryRepo.findByTitleId(titleId)).thenReturn(List.of(episode));

            UpdateScreenTitleUseCase useCase = new UpdateScreenTitleUseCase(titleRepo, mediaValidation, () -> NOW, entryRepo);

            UpdateScreenTitleCommand toFeatureCmd = new UpdateScreenTitleCommand(
                    titleId, "t1", "Series", null, null, ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, null, null, null
            );

            assertThatThrownBy(() -> useCase.execute(toFeatureCmd))
                    .isInstanceOf(InvalidScreenTitleStructureChangeException.class)
                    .hasMessageContaining("FEATURE")
                    .hasMessageContaining("EPISODE");
            verify(titleRepo, never()).save(any());

            // FEATURE -> SERIES with FEATURE entry must also fail
            ScreenTitle featureTitle = ScreenTitle.createDraft(titleId, "t2", "Movie", ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry featureEntry = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "movie", ScreenEntryType.FEATURE, null, "Full Movie", NOW);
            when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(featureTitle));
            when(entryRepo.findByTitleId(titleId)).thenReturn(List.of(featureEntry));

            UpdateScreenTitleCommand toSeriesCmd = new UpdateScreenTitleCommand(
                    titleId, "t2", "Movie", null, null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null, null
            );

            assertThatThrownBy(() -> useCase.execute(toSeriesCmd))
                    .isInstanceOf(InvalidScreenTitleStructureChangeException.class)
                    .hasMessageContaining("SERIES")
                    .hasMessageContaining("FEATURE");
        }

        @Test
        @DisplayName("CreateScreenEntryUseCase normalizes slug before duplicate check and rejects ARCHIVED title via findByIdForUpdate")
        void createEntryNormalizesSlugBeforeDuplicateCheckAndRejectsArchivedTitle() {
            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);

            UUID titleId = UUID.randomUUID();
            ScreenTitle draftTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
            when(entryRepo.existsByTitleIdAndSlug(titleId, "tap-1")).thenReturn(true);

            CreateScreenEntryUseCase useCase = new CreateScreenEntryUseCase(titleRepo, entryRepo, () -> NOW);

            // 1. Mixed-case + padded slug is normalized to "tap-1" BEFORE existsByTitleIdAndSlug!
            CreateScreenEntryCommand dupCmd = new CreateScreenEntryCommand(
                    titleId, "  Tap-1  ", ScreenEntryType.EPISODE, 1, "Tập 1", null, 1200L
            );
            assertThatThrownBy(() -> useCase.execute(dupCmd))
                    .isInstanceOf(ScreenEntrySlugAlreadyExistsException.class);
            verify(entryRepo).existsByTitleIdAndSlug(titleId, "tap-1");
            verify(entryRepo, never()).save(any());

            // 2. ARCHIVED title rejected fail-closed
            ScreenTitle archivedTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            archivedTitle.archive(NOW);
            when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(archivedTitle));

            assertThatThrownBy(() -> useCase.execute(new CreateScreenEntryCommand(
                    titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null, 1200L
            )))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ARCHIVED");
        }

        @Test
        @DisplayName("PublishEntry, AttachVideo, ReplaceVideo, LocalFirstIngest, HybridPackaging, and Track mutations reject ARCHIVED title/entry while preserving read-only inspection & archive cleanup")
        void terminalArchivedTargetsRejectMutationsYetPreserveInspectionAndCleanup() {
            UUID titleId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID videoId = UUID.randomUUID();
            UUID newVideoId = UUID.randomUUID();

            ScreenTitle archivedTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            archivedTitle.archive(NOW);
            ScreenTitle draftTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
            ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            ScreenEntry archivedEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);
            archivedEntry.archive(NOW);

            // 1. PublishScreenEntryUseCase rejects ARCHIVED parent title
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
                when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(videoId));
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(archivedTitle));
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));

                PublishScreenEntryUseCase publishEntry = new PublishScreenEntryUseCase(titleRepo, entryRepo, visibilityPort, () -> NOW);
                assertThatThrownBy(() -> publishEntry.execute(titleId, entryId))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
            }

            // 2. AttachScreenEntryVideoUseCase rejects ARCHIVED entry
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaValidationPort valPort = mock(ScreenMediaValidationPort.class);
                ScreenMediaVisibilityPort visPort = mock(ScreenMediaVisibilityPort.class);
                ScreenEntry archivedNoVideo = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", NOW);
                archivedNoVideo.archive(NOW);
                when(titleRepo.existsById(titleId)).thenReturn(true);
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(archivedNoVideo));

                AttachScreenEntryVideoUseCase attach = new AttachScreenEntryVideoUseCase(titleRepo, entryRepo, valPort, visPort, () -> NOW);
                assertThatThrownBy(() -> attach.execute(titleId, entryId, newVideoId))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
            }

            // 3. ReplaceScreenEntryVideoUseCase rejects ARCHIVED entry
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenMediaValidationPort valPort = mock(ScreenMediaValidationPort.class);
                ScreenMediaVisibilityPort visPort = mock(ScreenMediaVisibilityPort.class);
                when(titleRepo.existsById(titleId)).thenReturn(true);
                when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
                when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(videoId));
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(archivedEntry));

                ReplaceScreenEntryVideoUseCase replace = new ReplaceScreenEntryVideoUseCase(titleRepo, entryRepo, valPort, visPort, () -> NOW);
                assertThatThrownBy(() -> replace.execute(titleId, entryId, newVideoId, videoId))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
            }

            // 4. ManageScreenEntryHybridPackagingUseCase rejects requestHybridPackaging on ARCHIVED, yet preserves getHybridPackagingStatus!
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
                ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);
                when(titleRepo.findById(titleId)).thenReturn(Optional.of(draftTitle));
                when(entryRepo.findById(entryId)).thenReturn(Optional.of(archivedEntry));
                when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
                when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                        videoId, 1, false, null, null, "NONE", 0, 3, null, null, List.of(), false
                ));

                ManageScreenEntryHybridPackagingUseCase pkg = new ManageScreenEntryHybridPackagingUseCase(titleRepo, entryRepo, audioRepo, hybridPort);
                assertThatThrownBy(() -> pkg.requestHybridPackaging(titleId, entryId))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
                // Read-only status inspection remains allowed on ARCHIVED entry
                assertThat(pkg.getHybridPackagingStatus(titleId, entryId)).isNotNull();
            }

            // 5. ManageScreenEntryTracksUseCase rejects attachAudioTrack on ARCHIVED, yet preserves listTracks & archiveSubtitle cleanup!
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
                ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
                ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);

                ScreenEntrySubtitle sub = ScreenEntrySubtitle.createDraft(
                        UUID.randomUUID(), entryId, UUID.randomUUID(), "vi", "Tiếng Việt",
                        ScreenTrackAccessMode.PUBLIC, false, 0, NOW
                );
                when(titleRepo.findById(titleId)).thenReturn(Optional.of(draftTitle));
                when(titleRepo.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.DRAFT));
                when(titleRepo.existsById(titleId)).thenReturn(true);
                when(entryRepo.findById(entryId)).thenReturn(Optional.of(archivedEntry));
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(archivedEntry));
                when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
                when(subRepo.findByScreenEntryId(entryId)).thenReturn(List.of(sub));
                when(subRepo.findByIdForUpdate(sub.getId())).thenReturn(Optional.of(sub));
                when(subRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

                ManageScreenEntryTracksUseCase tracks = new ManageScreenEntryTracksUseCase(
                        titleRepo, entryRepo, audioRepo, subRepo, trackMedia
                );
                assertThatThrownBy(() -> tracks.attachAudioTrack(
                        titleId, entryId, UUID.randomUUID(), ScreenTrackKind.DUBBED, "vi", "Dub",
                        ScreenTrackAccessMode.PRIVATE, false, 1
                ))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");

                // Read-only listTracks and archiveSubtitle cleanup remain permitted on ARCHIVED entry
                assertThat(tracks.listTracks(titleId, entryId).subtitles()).hasSize(1);
                assertThat(tracks.archiveSubtitle(titleId, entryId, sub.getId()).publicationStatus())
                        .isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
            }

            // 6. CP01-R1 Item #10: attachAudioTrack & publishAudioTrack observe freshly ARCHIVED parent title
            //    via LOCK IN SHARE MODE current-read (findStatusByIdForShare) even when findById saw stale PUBLISHED
            {
                ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
                ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
                ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
                ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
                ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);

                ScreenTitle stalePublishedTitle = ScreenTitle.createDraft(titleId, "t1", "T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
                stalePublishedTitle.publish(NOW);
                ScreenEntry activeEntry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", null, videoId, null, 1200L, NOW);

                when(titleRepo.findById(titleId)).thenReturn(Optional.of(stalePublishedTitle));
                when(titleRepo.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.ARCHIVED));
                when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(activeEntry));

                ManageScreenEntryTracksUseCase tracks = new ManageScreenEntryTracksUseCase(
                        titleRepo, entryRepo, audioRepo, subRepo, trackMedia
                );
                assertThatThrownBy(() -> tracks.attachAudioTrack(
                        titleId, entryId, UUID.randomUUID(), ScreenTrackKind.DUBBED, "vi", "Dub",
                        ScreenTrackAccessMode.PRIVATE, false, 1
                ))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
                assertThatThrownBy(() -> tracks.publishAudioTrack(titleId, entryId, UUID.randomUUID()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ARCHIVED");
            }
        }

        @Test
        @DisplayName("CP01-R2: Spring wiring for MediaHlsHybridPackagingContractService + CreateMediaVideoPackagingJobUseCase + PurgeMediaAssetMetadataService + CancelOrSupersedeMediaVideoPackagingUseCase initializes cleanly")
        void springWiringForMySqlIntegrationBeansInitializesCleanly() {
            new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                    .withUserConfiguration(
                            com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase.class,
                            com.universe.media.application.hls.MediaHlsHybridPackagingContractService.class,
                            com.universe.screen.infrastructure.media.ScreenHybridPackagingAdapter.class,
                            com.universe.media.application.asset.PurgeMediaAssetMetadataService.class,
                            com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase.class
                    )
                    .withBean(com.universe.media.application.ports.MediaAssetRepositoryPort.class,
                            () -> mock(com.universe.media.application.ports.MediaAssetRepositoryPort.class))
                    .withBean(com.universe.media.application.ports.MediaAssetVersionRepositoryPort.class,
                            () -> mock(com.universe.media.application.ports.MediaAssetVersionRepositoryPort.class))
                    .withBean(com.universe.media.application.ports.MediaImageVariantRepositoryPort.class,
                            () -> mock(com.universe.media.application.ports.MediaImageVariantRepositoryPort.class))
                    .withBean(com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort.class,
                            () -> mock(com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort.class))
                    .withBean(com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.class,
                            () -> mock(com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.class))
                    .withBean(com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.class,
                            () -> mock(com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.class))
                    .withBean(com.universe.shared.time.ClockPort.class, () -> () -> NOW)
                    .withPropertyValues("media.hls.hybrid.request.enabled=true")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx).hasSingleBean(com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase.class);
                        assertThat(ctx).hasSingleBean(com.universe.media.application.hls.MediaHlsHybridPackagingContractService.class);
                        assertThat(ctx).hasSingleBean(com.universe.screen.application.ports.ScreenHybridPackagingPort.class);
                        assertThat(ctx).hasSingleBean(com.universe.media.application.asset.PurgeMediaAssetMetadataService.class);
                        assertThat(ctx).hasSingleBean(com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase.class);
                    });
        }
    }
}
