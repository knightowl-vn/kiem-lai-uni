package com.universe.screen.application.usecase;

import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.infrastructure.media.ScreenTrackMediaContractAdapter;
import com.universe.screen.infrastructure.policy.FailClosedDefaultScreenTrackEntitlementAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScreenTrackModelAndArchitectureTest {

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenTrackMediaContractPort trackMediaContractPort;

    private InMemoryAudioTrackRepository audioTrackRepository;
    private InMemorySubtitleRepository subtitleRepository;
    private ManageScreenEntryTracksUseCase useCase;
    private FailClosedDefaultScreenTrackEntitlementAdapter entitlementAdapter;

    private final UUID titleId = UUID.randomUUID();
    private final UUID entryId = UUID.randomUUID();
    private final Instant t0 = Instant.parse("2026-12-01T10:00:00Z");

    @BeforeEach
    void setUp() {
        audioTrackRepository = new InMemoryAudioTrackRepository();
        subtitleRepository = new InMemorySubtitleRepository();
        useCase = new ManageScreenEntryTracksUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort
        );
        entitlementAdapter = new FailClosedDefaultScreenTrackEntitlementAdapter();
    }

    @Test
    void failClosedEntitlementAdapterReturnsPublicOnlyForPublishedPublicTracksAndDeniesPrivate() {
        ScreenTitle title = publishedTitle();
        ScreenEntry entry = publishedEntry();
        UUID viewerId = UUID.randomUUID();

        ScreenEntryAudioTrack publicTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(),
                entryId,
                UUID.randomUUID(),
                ScreenTrackKind.ORIGINAL,
                "VI-VN",
                "Goc tieng Viet",
                ScreenTrackAccessMode.PUBLIC,
                true,
                0,
                t0
        );
        assertThat(publicTrack.getLanguageCode()).isEqualTo("vi-vn");
        assertThat(entitlementAdapter.evaluateAudioTrackAccess(title, entry, publicTrack, viewerId))
                .isEqualTo(ScreenTrackEntitlementDecision.DENIED);

        publicTrack.publish(t0.plusSeconds(10));
        assertThat(publicTrack.isPubliclyPlayable(title, entry)).isTrue();
        assertThat(entitlementAdapter.evaluateAudioTrackAccess(title, entry, publicTrack, null))
                .isEqualTo(ScreenTrackEntitlementDecision.PUBLIC);

        ScreenEntryAudioTrack privateDub = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(),
                entryId,
                UUID.randomUUID(),
                ScreenTrackKind.DUBBED,
                "vi",
                "Thuyet minh VIP",
                ScreenTrackAccessMode.PRIVATE,
                false,
                1,
                t0
        );
        privateDub.publish(t0.plusSeconds(10));
        assertThat(privateDub.isPubliclyPlayable(title, entry)).isFalse();
        assertThat(entitlementAdapter.evaluateAudioTrackAccess(title, entry, privateDub, viewerId))
                .isEqualTo(ScreenTrackEntitlementDecision.DENIED);

        // Transitioning public -> private clears default and increments revocation epoch
        publicTrack.changeAccessMode(ScreenTrackAccessMode.PRIVATE, t0.plusSeconds(20));
        assertThat(publicTrack.isDefault()).isFalse();
        assertThat(publicTrack.getRevocationEpoch()).isEqualTo(2L);
        assertThat(entitlementAdapter.evaluateAudioTrackAccess(title, entry, publicTrack, viewerId))
                .isEqualTo(ScreenTrackEntitlementDecision.DENIED);
    }

    @Test
    void attachAndPublishAudioTracksClearsPreviousDefaultAndEnforcesPrivateRestrictions() {
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(publishedTitle()));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(com.universe.screen.domain.ScreenPublicationStatus.PUBLISHED));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(publishedEntry()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(publishedEntry()));

        UUID origAssetId = UUID.randomUUID();
        UUID voAssetId = UUID.randomUUID();
        UUID privDubAssetId = UUID.randomUUID();

        when(trackMediaContractPort.lockAndValidateAudioAsset(origAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(origAssetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.lockAndValidateAudioAsset(voAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(voAssetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.lockAndValidateAudioAsset(privDubAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(privDubAssetId, 1, "audio/aac", null, "ACTIVE"));

        // Attach public ORIGINAL as default
        ScreenEntryAudioTrackDTO orig = useCase.attachAudioTrack(
                titleId, entryId, origAssetId, ScreenTrackKind.ORIGINAL, "zh", "Original Mandarin",
                ScreenTrackAccessMode.PUBLIC, true, 0
        );
        assertThat(orig.isDefault()).isTrue();
        assertThat(orig.accessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);

        // Attach idempotently returns existing track
        ScreenEntryAudioTrackDTO retry = useCase.attachAudioTrack(
                titleId, entryId, origAssetId, ScreenTrackKind.ORIGINAL, "zh", "Original Mandarin",
                ScreenTrackAccessMode.PUBLIC, true, 0
        );
        assertThat(retry.id()).isEqualTo(orig.id());

        // Attach public VOICE_OVER as new default -> clears old default
        ScreenEntryAudioTrackDTO vo = useCase.attachAudioTrack(
                titleId, entryId, voAssetId, ScreenTrackKind.VOICE_OVER, "vi", "Thuyet minh",
                ScreenTrackAccessMode.PUBLIC, true, 1
        );
        assertThat(vo.isDefault()).isTrue();
        assertThat(audioTrackRepository.findById(orig.id())).get()
                .extracting(ScreenEntryAudioTrack::isDefault).isEqualTo(false);

        // PRIVATE track cannot be marked public default
        assertThatThrownBy(() -> useCase.attachAudioTrack(
                titleId, entryId, privDubAssetId, ScreenTrackKind.DUBBED, "vi", "Long tieng VIP",
                ScreenTrackAccessMode.PRIVATE, true, 2
        )).isInstanceOf(IllegalArgumentException.class);

        ScreenEntryAudioTrackDTO dub = useCase.attachAudioTrack(
                titleId, entryId, privDubAssetId, ScreenTrackKind.DUBBED, "vi", "Long tieng VIP",
                ScreenTrackAccessMode.PRIVATE, false, 2
        );
        ScreenEntryAudioTrackDTO publishedDub = useCase.publishAudioTrack(titleId, entryId, dub.id());
        assertThat(publishedDub.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(useCase.listTracks(titleId, entryId).audioTracks()).hasSize(3);
    }

    @Test
    void attachAndPublishWebVttSubtitleRejectsInvalidAssetAndEnforcesFormat() {
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(publishedTitle()));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(com.universe.screen.domain.ScreenPublicationStatus.PUBLISHED));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(publishedEntry()));

        UUID badAssetId = UUID.randomUUID();
        UUID vttAssetId = UUID.randomUUID();
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(badAssetId))
                .thenThrow(new InvalidScreenMediaAssetTypeException(badAssetId, "DOCUMENT(text/vtt)", "application/pdf"));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(vttAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(vttAssetId, 1, "text/vtt", null, "ACTIVE"));

        assertThatThrownBy(() -> useCase.attachSubtitle(
                titleId, entryId, badAssetId, "vi", "Tieng Viet", ScreenTrackAccessMode.PUBLIC, true, 0
        )).isInstanceOf(InvalidScreenMediaAssetTypeException.class);

        ScreenEntrySubtitleDTO sub = useCase.attachSubtitle(
                titleId, entryId, vttAssetId, "vi", "Tieng Viet", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        assertThat(sub.format()).isEqualTo(ScreenEntrySubtitle.FORMAT_WEBVTT);
        ScreenEntrySubtitleDTO pubSub = useCase.publishSubtitle(titleId, entryId, sub.id());
        assertThat(pubSub.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
    }

    @Test
    void attachAudioAndSubtitleAcquireMediaAssetLockBeforeScreenEntryLock() {
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(publishedTitle()));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(com.universe.screen.domain.ScreenPublicationStatus.PUBLISHED));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(publishedEntry()));

        UUID audioAssetId = UUID.randomUUID();
        UUID subtitleAssetId = UUID.randomUUID();
        when(trackMediaContractPort.lockAndValidateAudioAsset(audioAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(audioAssetId, 1, "audio/mp4", null, "ACTIVE"));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(subtitleAssetId))
                .thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(subtitleAssetId, 1, "text/vtt", null, "ACTIVE"));

        useCase.attachAudioTrack(
                titleId, entryId, audioAssetId, ScreenTrackKind.ORIGINAL, "zh", "Original",
                ScreenTrackAccessMode.PUBLIC, true, 0
        );
        org.mockito.InOrder audioOrder = org.mockito.Mockito.inOrder(titleRepository, trackMediaContractPort, entryRepository);
        audioOrder.verify(titleRepository).findById(titleId);
        audioOrder.verify(trackMediaContractPort).lockAndValidateAudioAsset(audioAssetId);
        audioOrder.verify(entryRepository).findByIdForUpdate(entryId);

        useCase.attachSubtitle(
                titleId, entryId, subtitleAssetId, "vi", "Tieng Viet",
                ScreenTrackAccessMode.PUBLIC, true, 0
        );
        org.mockito.InOrder subtitleOrder = org.mockito.Mockito.inOrder(titleRepository, trackMediaContractPort, entryRepository);
        subtitleOrder.verify(titleRepository).findById(titleId);
        subtitleOrder.verify(trackMediaContractPort).lockAndValidateWebVttSubtitleAsset(subtitleAssetId);
        subtitleOrder.verify(entryRepository).findByIdForUpdate(entryId);
    }

    @Test
    void migrationV101DeclaresRequiredTablesConstraintsWithoutTouchingEarlierSchema() throws Exception {
        Path v101 = repoResource("db", "migration", "V101__create_screen_hls_tracks_and_media_track_packages.sql");
        String sql = Files.readString(v101, StandardCharsets.UTF_8);

        assertThat(sql)
                .contains("CREATE TABLE screen_entry_audio_tracks")
                .contains("CREATE TABLE screen_entry_subtitles")
                .contains("CREATE TABLE media_hls_track_packages")
                .contains("CREATE TABLE media_hls_track_revocation_outbox")
                .contains("uq_screen_audio_track_one_default_public")
                .contains("uq_hls_track_pkg_one_ready")
                .contains("uq_hls_track_rev_scope_seq")
                .doesNotContain("DROP TABLE")
                .doesNotContain("ALTER TABLE media_video_hls_packages")
                .doesNotContain("ALTER TABLE screen_entries");

        Path v102 = repoResource("db", "migration", "V102__create_screen_track_visibility_transitions.sql");
        String sqlV102 = Files.readString(v102, StandardCharsets.UTF_8);
        assertThat(sqlV102)
                .contains("CREATE TABLE screen_track_visibility_transitions")
                .contains("uq_screen_track_vis_trans_idemp")
                .contains("uq_screen_track_vis_trans_one_inflight")
                .contains("SCREEN_COMMITTED")
                .doesNotContain("DROP TABLE");

        Path v103 = repoResource("db", "migration", "V103__extend_screen_track_visibility_transition_leases.sql");
        String sqlV103 = Files.readString(v103, StandardCharsets.UTF_8);
        assertThat(sqlV103)
                .contains("ALTER TABLE screen_track_visibility_transitions")
                .contains("owner_instance_id")
                .contains("lease_expires_at")
                .contains("target_destination")
                .contains("recovery_note")
                .doesNotContain("DROP TABLE");

        Path v104 = repoResource("db", "migration", "V104__add_screen_track_vis_trans_claim_generation.sql");
        String sqlV104 = Files.readString(v104, StandardCharsets.UTF_8);
        assertThat(sqlV104)
                .contains("ALTER TABLE screen_track_visibility_transitions")
                .contains("claim_generation")
                .contains("chk_screen_track_vis_trans_claim_gen")
                .doesNotContain("DROP TABLE");

        Path appProps = repoResource("application.properties");
        String propsText = Files.readString(appProps, StandardCharsets.UTF_8);
        assertThat(propsText)
                .contains("media.hls.hybrid.transitions.enabled=${MEDIA_HLS_HYBRID_TRANSITIONS_ENABLED:false}")
                .doesNotContain("public-artifact-retirement-authorized")
                .doesNotContain("private-to-public-enabled");

        for (java.lang.reflect.Method m : com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.class.getDeclaredMethods()) {
            assertThat(m.isDefault())
                    .as("MediaHlsTrackPackagePort.%s must be required (no permissive default no-op)", m.getName())
                    .isFalse();
        }
    }

    @Test
    void mediaContractAdapterRejectsArchivedDeletedWrongTypeMissingVersionAndIdentityMismatch() {
        MediaContract mc = org.mockito.Mockito.mock(MediaContract.class);
        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mc);
        UUID audioId = UUID.randomUUID();
        MediaVersionDTO ver1 = new MediaVersionDTO(UUID.randomUUID(), audioId, 1, null, "audio/mp4", 1024L, "a.m4a", t0);

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                audioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, t0, t0, ver1
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO"))
                .contains(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(audioId, 1, false));

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                audioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ARCHIVED, 1, t0, t0, ver1
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO")).isEmpty();

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                audioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.DELETED, 1, t0, t0, ver1
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO")).isEmpty();

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                audioId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, t0, t0, ver1
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO")).isEmpty();

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                audioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, t0, t0, null
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO")).isEmpty();

        when(mc.getAssetDetail(audioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                UUID.randomUUID(), MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, t0, t0, ver1
        )));
        assertThat(adapter.findActiveAssetVersion(audioId, "AUDIO")).isEmpty();
    }

    private static Path repoResource(String... segments) {
        Path path = Path.of("src", "main", "resources");
        for (String segment : segments) {
            path = path.resolve(segment);
        }
        return path;
    }

    private ScreenTitle publishedTitle() {
        ScreenTitle title = ScreenTitle.createDraft(
                titleId,
                "tien-nghich",
                "Tien Nghich",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                t0
        );
        title.publish(t0);
        return title;
    }

    private ScreenEntry publishedEntry() {
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId,
                titleId,
                "tap-1",
                ScreenEntryType.EPISODE,
                1,
                "Tap 1",
                "Mo dau",
                UUID.randomUUID(),
                null,
                1200L,
                t0
        );
        entry.publish(t0);
        return entry;
    }

    private static final class InMemoryAudioTrackRepository implements ScreenEntryAudioTrackRepositoryPort {
        private final Map<UUID, ScreenEntryAudioTrack> store = new LinkedHashMap<>();

        @Override
        public ScreenEntryAudioTrack save(ScreenEntryAudioTrack track) {
            store.put(track.getId(), track);
            return track;
        }

        @Override
        public Optional<ScreenEntryAudioTrack> findById(UUID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public Optional<ScreenEntryAudioTrack> findByIdForUpdate(UUID id) {
            return findById(id);
        }

        @Override
        public List<ScreenEntryAudioTrack> findByScreenEntryId(UUID screenEntryId) {
            return store.values().stream()
                    .filter(t -> screenEntryId.equals(t.getScreenEntryId()))
                    .sorted(Comparator.comparingInt(ScreenEntryAudioTrack::getDisplayOrder).thenComparing(ScreenEntryAudioTrack::getCreatedAt))
                    .toList();
        }

        @Override
        public Optional<ScreenEntryAudioTrack> findByScreenEntryIdAndAudioMediaAssetId(UUID screenEntryId, UUID audioMediaAssetId) {
            return store.values().stream()
                    .filter(t -> screenEntryId.equals(t.getScreenEntryId()) && audioMediaAssetId.equals(t.getAudioMediaAssetId()))
                    .findFirst();
        }

        @Override
        public void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeTrackId) {
            List<ScreenEntryAudioTrack> updated = new ArrayList<>();
            for (ScreenEntryAudioTrack t : store.values()) {
                if (screenEntryId.equals(t.getScreenEntryId()) && (excludeTrackId == null || !excludeTrackId.equals(t.getId())) && t.isDefault()) {
                    t.updatePresentation(t.getDisplayLabel(), false, t.getDisplayOrder(), t.getUpdatedAt());
                    updated.add(t);
                }
            }
            for (ScreenEntryAudioTrack t : updated) {
                store.put(t.getId(), t);
            }
        }

        @Override
        public boolean existsOtherNonArchivedTrackWithAssetAndAccessMode(
                UUID excludeTrackId,
                UUID audioMediaAssetId,
                ScreenTrackAccessMode accessMode
        ) {
            return store.values().stream().anyMatch(t ->
                    !excludeTrackId.equals(t.getId())
                            && audioMediaAssetId.equals(t.getAudioMediaAssetId())
                            && t.getAccessMode() == accessMode
                            && t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED
            );
        }

        @Override
        public List<UUID> findTrackIdsByAudioMediaAssetIdForUpdate(UUID audioMediaAssetId) {
            return findTrackIdsByAudioMediaAssetId(audioMediaAssetId);
        }

        @Override
        public List<UUID> findTrackIdsByAudioMediaAssetId(UUID audioMediaAssetId) {
            if (audioMediaAssetId == null) {
                return List.of();
            }
            return store.values().stream()
                    .filter(t -> audioMediaAssetId.equals(t.getAudioMediaAssetId()))
                    .map(ScreenEntryAudioTrack::getId)
                    .sorted()
                    .toList();
        }
    }

    private static final class InMemorySubtitleRepository implements ScreenEntrySubtitleRepositoryPort {
        private final Map<UUID, ScreenEntrySubtitle> store = new LinkedHashMap<>();

        @Override
        public ScreenEntrySubtitle save(ScreenEntrySubtitle subtitle) {
            store.put(subtitle.getId(), subtitle);
            return subtitle;
        }

        @Override
        public Optional<ScreenEntrySubtitle> findById(UUID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public Optional<ScreenEntrySubtitle> findByIdForUpdate(UUID id) {
            return findById(id);
        }

        @Override
        public List<ScreenEntrySubtitle> findByScreenEntryId(UUID screenEntryId) {
            return store.values().stream()
                    .filter(s -> screenEntryId.equals(s.getScreenEntryId()))
                    .sorted(Comparator.comparingInt(ScreenEntrySubtitle::getDisplayOrder).thenComparing(ScreenEntrySubtitle::getCreatedAt))
                    .toList();
        }

        @Override
        public Optional<ScreenEntrySubtitle> findByScreenEntryIdAndSubtitleMediaAssetId(UUID screenEntryId, UUID subtitleMediaAssetId) {
            return store.values().stream()
                    .filter(s -> screenEntryId.equals(s.getScreenEntryId()) && subtitleMediaAssetId.equals(s.getSubtitleMediaAssetId()))
                    .findFirst();
        }

        @Override
        public void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeSubtitleId) {
            List<ScreenEntrySubtitle> updated = new ArrayList<>();
            for (ScreenEntrySubtitle s : store.values()) {
                if (screenEntryId.equals(s.getScreenEntryId()) && (excludeSubtitleId == null || !excludeSubtitleId.equals(s.getId())) && s.isDefault()) {
                    ScreenEntrySubtitle cleared = ScreenEntrySubtitle.rehydrate(
                            s.getId(), s.getScreenEntryId(), s.getSubtitleMediaAssetId(),
                            s.getLanguageCode(), s.getDisplayLabel(), s.getFormat(),
                            s.getAccessMode(), s.getPublicationStatus(), false,
                            s.getDisplayOrder(), s.getCreatedAt(), s.getUpdatedAt()
                    );
                    updated.add(cleared);
                }
            }
            for (ScreenEntrySubtitle s : updated) {
                store.put(s.getId(), s);
            }
        }

        @Override
        public List<UUID> findSubtitleIdsBySubtitleMediaAssetIdForUpdate(UUID subtitleMediaAssetId) {
            return findSubtitleIdsBySubtitleMediaAssetId(subtitleMediaAssetId);
        }

        @Override
        public List<UUID> findSubtitleIdsBySubtitleMediaAssetId(UUID subtitleMediaAssetId) {
            if (subtitleMediaAssetId == null) {
                return List.of();
            }
            return store.values().stream()
                    .filter(s -> subtitleMediaAssetId.equals(s.getSubtitleMediaAssetId()))
                    .map(ScreenEntrySubtitle::getId)
                    .sorted()
                    .toList();
        }
    }
}
