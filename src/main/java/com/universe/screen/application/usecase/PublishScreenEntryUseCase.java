package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.InvalidScreenTitleTotalEpisodeCountException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenPublicationReadinessException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingExpectation;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Transactional
public class PublishScreenEntryUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ClockPort clockPort;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenHybridPackagingPort hybridPackagingPort;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public PublishScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort,
                (ScreenEntryAudioTrackRepositoryPort) null, (ScreenHybridPackagingPort) null, null);
    }

    @Autowired
    public PublishScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            ObjectProvider<ScreenEntryAudioTrackRepositoryPort> audioTrackRepositoryProvider,
            ObjectProvider<ScreenHybridPackagingPort> hybridPackagingPortProvider,
            ObjectProvider<ScreenEntrySubtitleRepositoryPort> subtitleRepositoryProvider
    ) {
        this(
                titleRepository,
                entryRepository,
                mediaVisibilityPort,
                clockPort,
                audioTrackRepositoryProvider != null ? audioTrackRepositoryProvider.getIfAvailable() : null,
                hybridPackagingPortProvider != null ? hybridPackagingPortProvider.getIfAvailable() : null,
                subtitleRepositoryProvider != null ? subtitleRepositoryProvider.getIfAvailable() : null
        );
    }

    public PublishScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort, audioTrackRepository, hybridPackagingPort, null);
    }

    public PublishScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort,
            ScreenEntrySubtitleRepositoryPort subtitleRepository
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.mediaVisibilityPort = Objects.requireNonNull(mediaVisibilityPort, "ScreenMediaVisibilityPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.audioTrackRepository = audioTrackRepository;
        this.hybridPackagingPort = hybridPackagingPort;
        this.subtitleRepository = subtitleRepository;
    }

    public ScreenEntryDTO execute(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");

        // Preliminary read of attached video to enforce global lock order
        Optional<UUID> attachedVideoOpt = entryRepository.findVideoMediaAssetIdById(entryId);
        UUID preliminaryVideoAssetId = attachedVideoOpt.orElse(null);

        // STEP 1: Global Lock Protocol - MediaAsset lock FIRST (if video attached)
        if (preliminaryVideoAssetId != null) {
            mediaVisibilityPort.lockAndValidateActiveVideoAsset(preliminaryVideoAssetId);
        }

        // STEP 2: Global Lock Protocol - ScreenTitle lock SECOND
        ScreenTitle title = titleRepository.findByIdForUpdate(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));

        // STEP 3: Global Lock Protocol - ScreenEntry lock THIRD
        ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));

        if (!entry.getTitleId().equals(titleId)) {
            throw new ScreenEntryNotFoundException(entryId);
        }

        if (title.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException(
                    "Không thể xuất bản Screen Entry thuộc tựa phim đã lưu trữ (ARCHIVED)."
            );
        }

        // STEP 4: P0-C Stale Check - Authoritative locked videoMediaAssetId must match preliminary read
        UUID authoritativeVideoAssetId = entry.getVideoMediaAssetId();
        if (!Objects.equals(preliminaryVideoAssetId, authoritativeVideoAssetId)) {
            throw new ScreenEntryVideoConflictException(
                    entryId,
                    preliminaryVideoAssetId,
                    authoritativeVideoAssetId
            );
        }

        if (authoritativeVideoAssetId != null) {
            mediaVisibilityPort.validateVideoProvenance(authoritativeVideoAssetId, entryId);
            if (mediaVisibilityPort.isLocalFirstHlsOnlyVideo(authoritativeVideoAssetId)) {
                verifyLocalFirstPublicHlsReadiness(
                        entryId,
                        authoritativeVideoAssetId,
                        audioTrackRepository,
                        hybridPackagingPort,
                        "xuất bản công khai tập phim Local-First (HLS-only)"
                );
            }
        }

        if (entry.getType() == ScreenEntryType.EPISODE && entry.getNumber() != null) {
            if (title.getStructure() == ScreenStructure.SERIES && title.getTotalEpisodeCount() != null) {
                if (entry.getNumber() > title.getTotalEpisodeCount()) {
                    throw new InvalidScreenTitleTotalEpisodeCountException(
                            "Không thể xuất bản tập " + entry.getNumber()
                                     + " vượt quá tổng số tập dự kiến (" + title.getTotalEpisodeCount() + ") của Screen Title."
                    );
                }
            }
        }

        Instant publishedAt = clockPort.now();
        entry.publish(publishedAt);

        ScreenEntry saved = entryRepository.save(entry);

        // STEP 5: P0-A Visibility reconciliation with shared-reference protection
        if (authoritativeVideoAssetId != null) {
            if (title.getStatus() == ScreenPublicationStatus.PUBLISHED) {
                mediaVisibilityPort.makeVideoPublic(authoritativeVideoAssetId, entryId);
            } else {
                if (!entryRepository.hasOtherPublishedReference(authoritativeVideoAssetId, entryId)) {
                    mediaVisibilityPort.makeVideoPrivate(authoritativeVideoAssetId, entryId);
                }
            }
        }

        // STEP 6 (AUD-26 Layer A): Promote eligible PUBLISHED PUBLIC subtitles when both title and entry are PUBLISHED
        if (subtitleRepository != null && title.getStatus() == ScreenPublicationStatus.PUBLISHED) {
            for (ScreenEntrySubtitle sub : subtitleRepository.findByScreenEntryId(entryId)) {
                if (sub != null
                        && sub.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED
                        && sub.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                        && sub.getSubtitleMediaAssetId() != null) {
                    mediaVisibilityPort.changeSubtitleMediaVisibility(sub.getSubtitleMediaAssetId(), true);
                }
            }
        }

        return toDTO(saved);
    }

    /**
     * Authoritative LF-03 readiness gate for Local-First (HLS-only) public playback lifecycle:
     * requires a verified READY {@code VIDEO_ONLY} package for the current video source version
     * AND at least one compatible READY {@code PUBLISHED} {@code PUBLIC} {@code AUDIO_ONLY} package
     * in {@code PUBLIC_HLS}. PRIVATE-only audio readiness is explicitly rejected for public publication.
     */
    static void verifyLocalFirstPublicHlsReadiness(
            UUID entryId,
            UUID videoMediaAssetId,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort,
            String actionDescription
    ) {
        if (audioTrackRepository == null || hybridPackagingPort == null) {
            throw new ScreenPublicationReadinessException(
                    "Không thể xác minh trạng thái Hybrid HLS để " + actionDescription + " [" + entryId + "]."
            );
        }
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryIdOrderByIdAscForShare(entryId);
        List<ScreenEntryAudioTrack> nonArchived = tracks.stream()
                .filter(t -> t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED)
                .toList();
        Set<UUID> publishedPublicAudioAssetIds = nonArchived.stream()
                .filter(t -> t.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED
                        && t.getAccessMode() == ScreenTrackAccessMode.PUBLIC)
                .map(ScreenEntryAudioTrack::getAudioMediaAssetId)
                .collect(Collectors.toSet());
        if (publishedPublicAudioAssetIds.isEmpty()) {
            throw new ScreenPublicationReadinessException(
                    "Không thể " + actionDescription
                            + " khi chưa có luồng âm thanh PUBLIC nào được xuất bản (PUBLISHED); âm thanh PRIVATE đơn lẻ không đủ điều kiện phát công khai."
            );
        }
        List<AudioTrackPackagingExpectation> expectations = nonArchived.stream()
                .map(t -> new AudioTrackPackagingExpectation(t.getAudioMediaAssetId(), t.getAccessMode()))
                .toList();
        HybridPackagingStatusView status = hybridPackagingPort.getHybridPackagingStatusForShare(videoMediaAssetId, expectations);
        PublicHlsReadinessAssessment assessment = evaluatePublicHlsReadiness(tracks, status);
        if (!assessment.publicPlaybackReady()) {
            throw new ScreenPublicationReadinessException(
                    "Không thể " + actionDescription
                            + " trước khi gói Hybrid HLS (VIDEO_ONLY và ít nhất một luồng AUDIO_ONLY PUBLIC đã xuất bản tương thích trong PUBLIC_HLS) đạt trạng thái Sẵn sàng (READY)."
            );
        }
    }

    static boolean isReadyCompatiblePublishedPublicAudio(
            ScreenEntryAudioTrack track,
            HybridPackagingStatusView status
    ) {
        if (track == null
                || status == null
                || track.getPublicationStatus() != ScreenTrackPublicationStatus.PUBLISHED
                || track.getAccessMode() != ScreenTrackAccessMode.PUBLIC
                || track.getAudioMediaAssetId() == null) {
            return false;
        }
        List<AudioTrackPackagingStatusView> pkgStatuses = status.audioTracks() != null
                ? status.audioTracks()
                : List.of();
        return pkgStatuses.stream().anyMatch(a ->
                a != null
                        && track.getAudioMediaAssetId().equals(a.audioMediaAssetId())
                        && a.ready()
                        && a.compatibleWithReadyVideo()
                        && a.readyPackageId() != null
                        && a.currentAudioVersionNumber() != null
                        && a.currentAudioVersionNumber() >= 1
                        && "PUBLIC".equalsIgnoreCase(a.accessMode())
                        && "PUBLIC_HLS".equalsIgnoreCase(a.expectedDestination())
        );
    }

    /**
     * Single authoritative backend evaluator for Screen public Hybrid HLS readiness, shared by
     * {@link PublishScreenEntryUseCase} (publication guard), {@link ManageScreenEntryHybridPackagingUseCase}
     * (Admin readiness status API), and {@link ManageScreenEntryTracksUseCase} (live audio archival guard)
     * so UI readiness, publication gating, and live archival protection can never diverge.
     */
    static PublicHlsReadinessAssessment evaluatePublicHlsReadiness(
            List<ScreenEntryAudioTrack> allTracks,
            HybridPackagingStatusView status
    ) {
        List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> states = allTracks == null
                ? List.of()
                : allTracks.stream()
                        .filter(Objects::nonNull)
                        .map(t -> new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                                t.getId(),
                                t.getAudioMediaAssetId(),
                                t.getAccessMode(),
                                t.getPublicationStatus()
                        ))
                        .toList();
        return evaluatePublicHlsReadinessFromStates(states, status);
    }

    static PublicHlsReadinessAssessment evaluatePublicHlsReadinessFromStates(
            List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> allTrackStates,
            HybridPackagingStatusView status
    ) {
        if (status == null || status.videoMediaAssetId() == null) {
            return new PublicHlsReadinessAssessment(false, false, "NO_VIDEO", false, false);
        }

        List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> safeTracks =
                allTrackStates != null ? allTrackStates : List.of();
        List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> nonArchived = safeTracks.stream()
                .filter(t -> t != null && t.publicationStatus() != ScreenTrackPublicationStatus.ARCHIVED)
                .toList();

        List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> publicTracks = nonArchived.stream()
                .filter(t -> t.accessMode() == ScreenTrackAccessMode.PUBLIC)
                .toList();
        Set<UUID> publishedPublicAudioAssetIds = publicTracks.stream()
                .filter(t -> t.publicationStatus() == ScreenTrackPublicationStatus.PUBLISHED)
                .map(ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState::audioMediaAssetId)
                .collect(Collectors.toSet());
        boolean hasUnpublishedPublicAudio = publicTracks.stream()
                .anyMatch(t -> t.publicationStatus() == ScreenTrackPublicationStatus.DRAFT);

        Set<UUID> privateAudioAssetIds = nonArchived.stream()
                .filter(t -> t.accessMode() == ScreenTrackAccessMode.PRIVATE)
                .map(ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState::audioMediaAssetId)
                .collect(Collectors.toSet());

        List<AudioTrackPackagingStatusView> pkgStatuses = status.audioTracks() != null
                ? status.audioTracks()
                : List.of();

        boolean videoReady = status.videoOnlyReady()
                && status.readyVideoPackageId() != null
                && status.currentVideoVersionNumber() != null
                && status.currentVideoVersionNumber() >= 1;

        boolean hasReadyCompatiblePublishedPublicAudio = !publishedPublicAudioAssetIds.isEmpty()
                && pkgStatuses.stream().anyMatch(a ->
                        a != null
                                && a.ready()
                                && a.compatibleWithReadyVideo()
                                && a.readyPackageId() != null
                                && a.currentAudioVersionNumber() != null
                                && a.currentAudioVersionNumber() >= 1
                                && "PUBLIC".equalsIgnoreCase(a.accessMode())
                                && "PUBLIC_HLS".equalsIgnoreCase(a.expectedDestination())
                                && publishedPublicAudioAssetIds.contains(a.audioMediaAssetId())
                );

        boolean hasPendingOrUnreadyPrivateAudio = !privateAudioAssetIds.isEmpty()
                && privateAudioAssetIds.stream().anyMatch(privAssetId ->
                        pkgStatuses.stream().noneMatch(a ->
                                a != null
                                        && privAssetId.equals(a.audioMediaAssetId())
                                        && "PRIVATE".equalsIgnoreCase(a.accessMode())
                                        && "PRIVATE_HLS".equalsIgnoreCase(a.expectedDestination())
                                        && a.ready()
                                        && a.compatibleWithReadyVideo()
                        )
                );

        if (!videoReady) {
            return new PublicHlsReadinessAssessment(
                    false, false, "VIDEO_NOT_READY", hasPendingOrUnreadyPrivateAudio, hasUnpublishedPublicAudio
            );
        }
        if (publicTracks.isEmpty()) {
            return new PublicHlsReadinessAssessment(
                    true, false, "NO_PUBLIC_AUDIO", hasPendingOrUnreadyPrivateAudio, false
            );
        }
        if (publishedPublicAudioAssetIds.isEmpty()) {
            return new PublicHlsReadinessAssessment(
                    true, false, "PUBLIC_AUDIO_UNPUBLISHED", hasPendingOrUnreadyPrivateAudio, true
            );
        }
        if (!hasReadyCompatiblePublishedPublicAudio) {
            return new PublicHlsReadinessAssessment(
                    true, false, "PUBLIC_AUDIO_NOT_READY", hasPendingOrUnreadyPrivateAudio, hasUnpublishedPublicAudio
            );
        }
        return new PublicHlsReadinessAssessment(
                true, true, "READY", hasPendingOrUnreadyPrivateAudio, hasUnpublishedPublicAudio
        );
    }

    record PublicHlsReadinessAssessment(
            boolean videoReady,
            boolean publicPlaybackReady,
            String reason,
            boolean hasPendingOrUnreadyOptionalPrivateAudio,
            boolean hasUnpublishedPublicAudio
    ) {
    }

    private static ScreenEntryDTO toDTO(ScreenEntry entry) {
        return ScreenEntryDTO.from(entry);
    }
}
