package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceCandidateView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Application orchestrator for opt-in Local-First Hybrid HLS source ingest on {@link ScreenEntry}.
 *
 * <p>Transaction &amp; Performance Design:
 * <ul>
 *   <li>Class-level methods are intentionally non-transactional so local filesystem browsing,
 *       {@code ffprobe} metadata inspection, and streaming SHA-256 hashing never hold database
 *       connections or row locks.</li>
 *   <li>Each state mutation delegates to existing short, lock-ordered use cases
 *       ({@link AttachScreenEntryVideoUseCase}, {@link ReplaceScreenEntryVideoUseCase},
 *       {@link ManageScreenEntryTracksUseCase}, {@link ManageScreenEntryHybridPackagingUseCase}).</li>
 *   <li>Never invokes FFmpeg encoding synchronously inside HTTP requests; packaging always runs
 *       asynchronously through the durable {@code HYBRID} job queue.</li>
 * </ul>
 */
@Service
public class ManageScreenEntryLocalFirstIngestUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenLocalFirstSourcePort localFirstSourcePort;
    private final AttachScreenEntryVideoUseCase attachVideoUseCase;
    private final ReplaceScreenEntryVideoUseCase replaceVideoUseCase;
    private final ManageScreenEntryTracksUseCase manageTracksUseCase;
    private final ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase;

    public ManageScreenEntryLocalFirstIngestUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            AttachScreenEntryVideoUseCase attachVideoUseCase,
            ReplaceScreenEntryVideoUseCase replaceVideoUseCase,
            ManageScreenEntryTracksUseCase manageTracksUseCase,
            ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.localFirstSourcePort = Objects.requireNonNull(localFirstSourcePort, "localFirstSourcePort cannot be null.");
        this.attachVideoUseCase = Objects.requireNonNull(attachVideoUseCase, "attachVideoUseCase cannot be null.");
        this.replaceVideoUseCase = Objects.requireNonNull(replaceVideoUseCase, "replaceVideoUseCase cannot be null.");
        this.manageTracksUseCase = Objects.requireNonNull(manageTracksUseCase, "manageTracksUseCase cannot be null.");
        this.hybridPackagingUseCase = Objects.requireNonNull(hybridPackagingUseCase, "hybridPackagingUseCase cannot be null.");
    }

    public boolean isLocalFirstEnabled() {
        return localFirstSourcePort.isLocalFirstEnabled();
    }

    public Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId) {
        return localFirstSourcePort.inspectLocalFirstAsset(mediaAssetId);
    }

    public List<LocalSourceCandidateView> listLocalSources(UUID titleId, UUID entryId, String mediaKindFilter) {
        requireEnabled();
        validateEntryBelongsToTitle(titleId, entryId);
        return localFirstSourcePort.listLocalSources(mediaKindFilter);
    }

    public LocalVideoProbeView probeLocalVideo(UUID titleId, UUID entryId, String relativePath) {
        requireEnabled();
        validateEntryBelongsToTitle(titleId, entryId);
        return localFirstSourcePort.probeLocalVideo(relativePath);
    }

    public LocalAudioProbeView probeLocalAudio(UUID titleId, UUID entryId, String relativePath) {
        requireEnabled();
        validateEntryBelongsToTitle(titleId, entryId);
        return localFirstSourcePort.probeLocalAudio(relativePath);
    }

    public LocalFirstVideoIngestResult ingestLocalVideo(IngestLocalVideoCommand command) {
        Objects.requireNonNull(command, "IngestLocalVideoCommand cannot be null.");
        requireEnabled();

        ScreenEntry existingEntry = validateEntryBelongsToTitle(command.titleId(), command.entryId());
        validateVideoAttachmentPreconditions(
                existingEntry,
                command.replaceExisting(),
                command.expectedCurrentVideoMediaAssetId()
        );

        // STEP 1: Probe video metadata and validate 3-rendition policy before hashing
        LocalVideoProbeView probe = localFirstSourcePort.probeLocalVideo(command.relativePath());
        if (!probe.eligibleForThreeRenditionPolicy()) {
            throw new IllegalArgumentException(
                    "Video nguồn không đáp ứng chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probe.policyRejectionReason() != null
                                    ? probe.policyRejectionReason()
                                    : "Độ phân giải dưới 720p không được hỗ trợ.")
            );
        }

        // STEP 2: Register local-first VIDEO asset (streaming SHA-256 outside DB tx, zero cloud upload, zero file copy)
        RegisteredLocalMediaView registeredVideo = localFirstSourcePort.registerLocalVideo(
                probe.relativePath(),
                command.entryId()
        );

        // STEP 3: Attach or atomically replace video on ScreenEntry (Global Lock Protocol)
        ScreenEntryDTO updatedEntry;
        if (command.replaceExisting()) {
            updatedEntry = replaceVideoUseCase.execute(
                    command.titleId(),
                    command.entryId(),
                    registeredVideo.assetId(),
                    command.expectedCurrentVideoMediaAssetId()
            );
        } else {
            updatedEntry = attachVideoUseCase.execute(
                    command.titleId(),
                    command.entryId(),
                    registeredVideo.assetId()
            );
        }

        // STEP 4: Optionally register embedded original audio track directly from the same local MP4 (zero file copy!)
        ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack = null;
        if (command.extractEmbeddedOriginalAudio() && probe.hasEmbeddedAudio()) {
            RegisteredLocalMediaView registeredAudio = localFirstSourcePort.registerLocalAudio(
                    probe.relativePath(),
                    ScreenTrackAccessMode.PUBLIC,
                    command.entryId()
            );
            boolean hasExistingDefaultAudio = audioTrackRepository.findByScreenEntryId(command.entryId()).stream()
                    .anyMatch(t -> t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED && t.isDefault());
            String lang = normalizeLanguageCode(command.originalAudioLanguage(), probe.embeddedAudioLanguage());
            String label = (command.originalAudioLabel() != null && !command.originalAudioLabel().isBlank())
                    ? command.originalAudioLabel().trim()
                    : "Âm thanh gốc";
            embeddedOriginalAudioTrack = manageTracksUseCase.attachAudioTrack(
                    command.titleId(),
                    command.entryId(),
                    registeredAudio.assetId(),
                    ScreenTrackKind.ORIGINAL,
                    lang,
                    label,
                    ScreenTrackAccessMode.PUBLIC,
                    !hasExistingDefaultAudio,
                    0
            );
            if (command.publishOriginalAudioTrack()) {
                embeddedOriginalAudioTrack = manageTracksUseCase.publishAudioTrack(
                        command.titleId(),
                        command.entryId(),
                        embeddedOriginalAudioTrack.id()
                );
            }
        }

        // STEP 5: Optionally enqueue asynchronous Hybrid HLS packaging job
        HybridPackagingRequestOutcomeView packagingOutcome = null;
        String packagingNotice = null;
        if (command.enqueueHybridPackaging()) {
            try {
                packagingOutcome = hybridPackagingUseCase.requestHybridPackaging(
                        command.titleId(),
                        command.entryId()
                );
            } catch (ScreenHybridPackagingDisabledException disabledEx) {
                packagingNotice = "Đã gắn nguồn Local-First thành công, nhưng hàng đợi đóng gói Hybrid HLS đang tắt "
                        + "(media.hls.hybrid.request.enabled=false).";
            }
        }

        return new LocalFirstVideoIngestResult(
                updatedEntry.id(),
                registeredVideo.assetId(),
                registeredVideo.relativePath(),
                registeredVideo.originalFilename(),
                registeredVideo.sizeBytes(),
                probe,
                embeddedOriginalAudioTrack,
                packagingOutcome,
                packagingNotice
        );
    }

    public LocalFirstAudioAttachResult attachLocalAudioTrack(AttachLocalAudioCommand command) {
        Objects.requireNonNull(command, "AttachLocalAudioCommand cannot be null.");
        requireEnabled();
        validateEntryBelongsToTitle(command.titleId(), command.entryId());

        ScreenTrackAccessMode effectiveAccessMode = command.accessMode() != null
                ? command.accessMode()
                : ScreenTrackAccessMode.PUBLIC;

        // STEP 1: Probe & register local audio source (streaming SHA-256 outside DB tx, zero cloud upload)
        LocalAudioProbeView probe = localFirstSourcePort.probeLocalAudio(command.relativePath());
        RegisteredLocalMediaView registeredAudio = localFirstSourcePort.registerLocalAudio(
                probe.relativePath(),
                effectiveAccessMode,
                command.entryId()
        );

        // STEP 2: Attach ScreenEntryAudioTrack under Screen's lock order
        ScreenEntryAudioTrackDTO attachedTrack = manageTracksUseCase.attachAudioTrack(
                command.titleId(),
                command.entryId(),
                registeredAudio.assetId(),
                command.trackKind(),
                normalizeLanguageCode(command.languageCode(), probe.language()),
                command.displayLabel(),
                effectiveAccessMode,
                command.isDefault(),
                command.displayOrder()
        );

        // STEP 3: Optionally enqueue asynchronous Hybrid HLS packaging job
        HybridPackagingRequestOutcomeView packagingOutcome = null;
        String packagingNotice = null;
        if (command.enqueueHybridPackaging()) {
            try {
                packagingOutcome = hybridPackagingUseCase.requestHybridPackaging(
                        command.titleId(),
                        command.entryId()
                );
            } catch (ScreenHybridPackagingDisabledException disabledEx) {
                packagingNotice = "Đã gắn luồng âm thanh Local-First thành công, nhưng hàng đợi đóng gói Hybrid HLS đang tắt "
                        + "(media.hls.hybrid.request.enabled=false).";
            }
        }

        return new LocalFirstAudioAttachResult(
                attachedTrack,
                registeredAudio.relativePath(),
                registeredAudio.sizeBytes(),
                probe,
                packagingOutcome,
                packagingNotice
        );
    }

    private void requireEnabled() {
        if (!localFirstSourcePort.isLocalFirstEnabled()) {
            throw new ScreenLocalFirstDisabledException(
                    "Tính năng Local-First chưa được bật trên máy chủ này (media.hls.local-first.enabled=false)."
            );
        }
    }

    private ScreenEntry validateEntryBelongsToTitle(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        return entry;
    }

    private static void validateVideoAttachmentPreconditions(
            ScreenEntry entry,
            boolean replaceExisting,
            UUID expectedCurrentVideoMediaAssetId
    ) {
        if (entry.getVideoMediaAssetId() != null) {
            if (!replaceExisting) {
                throw new ScreenEntryVideoAlreadyAttachedException(entry.getId(), entry.getVideoMediaAssetId());
            }
            if (expectedCurrentVideoMediaAssetId == null) {
                throw new IllegalArgumentException(
                        "expectedCurrentVideoMediaAssetId không được để trống khi thay thế video hiện tại."
                );
            }
            if (!entry.getVideoMediaAssetId().equals(expectedCurrentVideoMediaAssetId)) {
                throw new ScreenEntryVideoConflictException(
                        entry.getId(),
                        expectedCurrentVideoMediaAssetId,
                        entry.getVideoMediaAssetId()
                );
            }
            // LF-03: Fail fast BEFORE hashing/registering when attempting to replace a PUBLISHED entry
            // with a brand-new unpackaged Local-First source (which cannot yet be READY for HLS playback).
            if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED) {
                throw new IllegalStateException(
                        "Không thể thay thế trực tiếp video của tập phim đang PUBLISHED bằng tệp Local-First mới chưa đóng gói Hybrid HLS. "
                                + "Vui lòng lưu trữ (Archive) tập phim trước khi gắn nguồn mới và đóng gói Hybrid HLS, sau đó xuất bản lại khi đã Sẵn sàng (READY)."
                );
            }
        } else if (replaceExisting) {
            throw new ScreenEntryVideoNotAttachedException(entry.getId());
        } else if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED) {
            throw new IllegalStateException(
                    "Không thể gắn trực tiếp tệp Local-First mới chưa đóng gói Hybrid HLS vào tập phim đang PUBLISHED."
            );
        }
    }

    private static String normalizeLanguageCode(String requested, String probed) {
        String candidate = (requested != null && !requested.isBlank()) ? requested.trim() : probed;
        if (candidate == null || candidate.isBlank() || "und".equalsIgnoreCase(candidate)) {
            return "und";
        }
        String normalized = candidate.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 16) {
            return normalized.substring(0, 16);
        }
        return normalized;
    }

    public record IngestLocalVideoCommand(
            UUID titleId,
            UUID entryId,
            String relativePath,
            boolean replaceExisting,
            UUID expectedCurrentVideoMediaAssetId,
            boolean extractEmbeddedOriginalAudio,
            String originalAudioLanguage,
            String originalAudioLabel,
            boolean publishOriginalAudioTrack,
            boolean enqueueHybridPackaging
    ) {
    }

    public record LocalFirstVideoIngestResult(
            UUID entryId,
            UUID videoMediaAssetId,
            String relativePath,
            String originalFilename,
            long sizeBytes,
            LocalVideoProbeView probe,
            ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack,
            HybridPackagingRequestOutcomeView packagingOutcome,
            String packagingNotice
    ) {
    }

    public record AttachLocalAudioCommand(
            UUID titleId,
            UUID entryId,
            String relativePath,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder,
            boolean enqueueHybridPackaging
    ) {
    }

    public record LocalFirstAudioAttachResult(
            ScreenEntryAudioTrackDTO audioTrack,
            String relativePath,
            long sizeBytes,
            LocalAudioProbeView probe,
            HybridPackagingRequestOutcomeView packagingOutcome,
            String packagingNotice
    ) {
    }
}
