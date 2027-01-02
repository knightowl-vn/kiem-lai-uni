package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingExpectation;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Application use case allowing Admin workflows to request asynchronous Hybrid HLS packaging
 * and inspect durable job/package readiness for a {@link ScreenEntry} without executing FFmpeg
 * synchronously or exposing storage credentials/buckets.
 */
@Service
public class ManageScreenEntryHybridPackagingUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenHybridPackagingPort hybridPackagingPort;

    public ManageScreenEntryHybridPackagingUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(
                audioTrackRepository, "ScreenEntryAudioTrackRepositoryPort cannot be null."
        );
        this.hybridPackagingPort = Objects.requireNonNull(
                hybridPackagingPort, "ScreenHybridPackagingPort cannot be null."
        );
    }

    /**
     * Requests asynchronous Hybrid HLS packaging for the entry's attached video asset and all
     * authoritative non-archived audio tracks. Keeps Screen metadata lookup and Media job enqueue
     * cleanly separated across bounded transactions.
     */
    public HybridPackagingRequestOutcomeView requestHybridPackaging(UUID titleId, UUID entryId) {
        return requestHybridPackaging(titleId, entryId, null);
    }

    /**
     * Requests asynchronous Hybrid HLS packaging with optional explicit video renditions
     * ({@code null} preserves legacy auto-ladder).
     */
    public HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID titleId,
            UUID entryId,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackaging(titleId, entryId, requestedVideoRenditions, null);
    }

    /**
     * Requests asynchronous Hybrid HLS packaging with optional explicit video renditions
     * and optional explicit encoding profile ({@code efficient-h264-v1} or {@code compat-h264-v1}).
     */
    public HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID titleId,
            UUID entryId,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return doRequestHybridPackaging(null, titleId, entryId, requestedVideoRenditions, requestedEncodingProfileOrNull);
    }

    /**
     * Durable preallocated-job-ID Hybrid HLS packaging request used by fenced background intake handoff
     * so retries and crash recovery reconcile deterministically against the exact primary key.
     */
    public HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID titleId,
            UUID entryId,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return doRequestHybridPackaging(
                preallocatedJobId, titleId, entryId, requestedVideoRenditions, requestedEncodingProfileOrNull
        );
    }

    private HybridPackagingRequestOutcomeView doRequestHybridPackaging(
            UUID preallocatedJobIdOrNull,
            UUID titleId,
            UUID entryId,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        List<String> canonicalRenditions = normalizeRequestedRenditionsOrNull(requestedVideoRenditions);
        String normalizedProfile = normalizeEncodingProfileOrNull(requestedEncodingProfileOrNull);
        EntryPackagingContext context = loadEntryContext(titleId, entryId);
        if (context.titleStatus() == ScreenPublicationStatus.ARCHIVED
                || context.entryStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException(
                    "Không thể gửi yêu cầu đóng gói Hybrid HLS cho tập phim hoặc tựa phim đã lưu trữ (ARCHIVED)."
            );
        }
        if (context.videoMediaAssetId() == null) {
            throw new IllegalStateException(
                    "ScreenEntry [" + entryId + "] has no attached video media asset for Hybrid HLS packaging."
            );
        }
        HybridPackagingRequestOutcomeView rawOutcome;
        if (preallocatedJobIdOrNull != null) {
            rawOutcome = hybridPackagingPort.requestHybridPackagingWithJobId(
                    preallocatedJobIdOrNull,
                    context.videoMediaAssetId(),
                    context.audioExpectations(),
                    canonicalRenditions,
                    normalizedProfile
            );
        } else if (normalizedProfile != null) {
            rawOutcome = hybridPackagingPort.requestHybridPackaging(
                    context.videoMediaAssetId(),
                    context.audioExpectations(),
                    canonicalRenditions,
                    normalizedProfile
            );
        } else {
            rawOutcome = canonicalRenditions != null
                    ? hybridPackagingPort.requestHybridPackaging(
                            context.videoMediaAssetId(),
                            context.audioExpectations(),
                            canonicalRenditions
                    )
                    : hybridPackagingPort.requestHybridPackaging(
                            context.videoMediaAssetId(),
                            context.audioExpectations()
                    );
        }
        if (rawOutcome == null || rawOutcome.status() == null) {
            return rawOutcome;
        }
        return new HybridPackagingRequestOutcomeView(
                rawOutcome.outcome(),
                rawOutcome.jobId(),
                rawOutcome.jobStatus(),
                rawOutcome.videoMediaAssetId(),
                rawOutcome.videoSourceVersionNumber(),
                enrichWithAuthoritativePublicReadiness(context.allTracks(), rawOutcome.status())
        );
    }

    private static String normalizeEncodingProfileOrNull(String rawProfile) {
        if (rawProfile == null || rawProfile.isBlank()) {
            return null;
        }
        String normalized = rawProfile.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"efficient-h264-v1".equals(normalized) && !"compat-h264-v1".equals(normalized)) {
            throw new IllegalArgumentException(
                    "Chế độ mã hóa không được hỗ trợ: " + rawProfile + ". Hỗ trợ: efficient-h264-v1, compat-h264-v1."
            );
        }
        return normalized;
    }

    private static List<String> normalizeRequestedRenditionsOrNull(List<String> requestedVideoRenditions) {
        if (requestedVideoRenditions == null) {
            return null;
        }
        try {
            String csv = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(requestedVideoRenditions);
            return ScreenRequestedRenditions.toCanonicalListOrNull(csv);
        } catch (IllegalArgumentException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    ex.getMessage(),
                    requestedVideoRenditions,
                    ScreenRequestedRenditions.CANONICAL_DESCENDING_ORDER,
                    ex
            );
        }
    }

    @Transactional(readOnly = true)
    public HybridPackagingStatusView getHybridPackagingStatus(UUID titleId, UUID entryId) {
        EntryPackagingContext context = loadEntryContext(titleId, entryId);
        if (context.videoMediaAssetId() == null) {
            return new HybridPackagingStatusView(
                    null, null, false, null,
                    null, "NONE", 0, 0, null, null,
                    List.of(), false,
                    false, "NO_VIDEO", false, false
            );
        }
        HybridPackagingStatusView rawStatus = hybridPackagingPort.getHybridPackagingStatus(
                context.videoMediaAssetId(),
                context.audioExpectations()
        );
        return enrichWithAuthoritativePublicReadiness(context.allTracks(), rawStatus);
    }

    private static HybridPackagingStatusView enrichWithAuthoritativePublicReadiness(
            List<ScreenEntryAudioTrack> allTracks,
            HybridPackagingStatusView rawStatus
    ) {
        if (rawStatus == null) {
            return null;
        }
        PublishScreenEntryUseCase.PublicHlsReadinessAssessment assessment =
                PublishScreenEntryUseCase.evaluatePublicHlsReadiness(allTracks, rawStatus);
        return rawStatus.withPublicReadiness(
                assessment.publicPlaybackReady(),
                assessment.reason(),
                assessment.hasPendingOrUnreadyOptionalPrivateAudio(),
                assessment.hasUnpublishedPublicAudio()
        );
    }

    private EntryPackagingContext loadEntryContext(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        ScreenTitle title = titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId);
        List<AudioTrackPackagingExpectation> expectations = tracks.stream()
                .filter(t -> t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED)
                .map(t -> new AudioTrackPackagingExpectation(t.getAudioMediaAssetId(), t.getAccessMode()))
                .toList();
        return new EntryPackagingContext(
                title.getStatus(),
                entry.getStatus(),
                entry.getVideoMediaAssetId(),
                tracks,
                expectations
        );
    }

    private record EntryPackagingContext(
            ScreenPublicationStatus titleStatus,
            ScreenPublicationStatus entryStatus,
            UUID videoMediaAssetId,
            List<ScreenEntryAudioTrack> allTracks,
            List<AudioTrackPackagingExpectation> audioExpectations
    ) {
    }
}
