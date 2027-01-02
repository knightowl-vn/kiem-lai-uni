package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenLocalFirstPartialIngestException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceCandidateView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private final ScreenIncrementalHlsPort incrementalHlsPort;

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
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                localFirstSourcePort,
                attachVideoUseCase,
                replaceVideoUseCase,
                manageTracksUseCase,
                hybridPackagingUseCase,
                null
        );
    }

    @Autowired
    public ManageScreenEntryLocalFirstIngestUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            AttachScreenEntryVideoUseCase attachVideoUseCase,
            ReplaceScreenEntryVideoUseCase replaceVideoUseCase,
            ManageScreenEntryTracksUseCase manageTracksUseCase,
            ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase,
            @Autowired(required = false) ScreenIncrementalHlsPort incrementalHlsPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.localFirstSourcePort = Objects.requireNonNull(localFirstSourcePort, "localFirstSourcePort cannot be null.");
        this.attachVideoUseCase = Objects.requireNonNull(attachVideoUseCase, "attachVideoUseCase cannot be null.");
        this.replaceVideoUseCase = Objects.requireNonNull(replaceVideoUseCase, "replaceVideoUseCase cannot be null.");
        this.manageTracksUseCase = Objects.requireNonNull(manageTracksUseCase, "manageTracksUseCase cannot be null.");
        this.hybridPackagingUseCase = Objects.requireNonNull(hybridPackagingUseCase, "hybridPackagingUseCase cannot be null.");
        this.incrementalHlsPort = incrementalHlsPort;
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
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "ingestLocalVideo() must execute outside an active database transaction (invokes FFprobe and streaming SHA-256)."
            );
        }

        // =========================================================================
        // PHASE 1: UPFRONT VALIDATION & PROBING (strictly outside DB tx, 0 writes)
        // Fail-fast preconditions (LF-03 PUBLISHED guard, missing/stale expected asset)
        // execute BEFORE any ffprobe subprocess or filesystem I/O. All selected source
        // files are then probed BEFORE any MediaAsset registration or Screen DB write.
        // =========================================================================
        ScreenEntry existingEntry = validateEntryBelongsToTitle(command.titleId(), command.entryId());

        // 1A.0. Validate optional explicit video renditions & encoding profile syntax fail-fast BEFORE probing/disk I/O
        List<String> canonicalRequestedRenditions = normalizeRequestedRenditionsOrNull(command.requestedVideoRenditions());
        String normalizedEncodingProfile = normalizeEncodingProfileOrNull(command.encodingProfile());

        // 1A. Fail-fast LF-03 & structural preconditions BEFORE invoking ffprobe
        if (existingEntry.getStatus() == ScreenPublicationStatus.PUBLISHED) {
            validateVideoAttachmentPreconditions(
                    existingEntry,
                    command.replaceExisting(),
                    command.expectedCurrentVideoMediaAssetId()
            );
        }
        if (existingEntry.getVideoMediaAssetId() == null || command.replaceExisting()) {
            validateVideoAttachmentPreconditions(
                    existingEntry,
                    command.replaceExisting(),
                    command.expectedCurrentVideoMediaAssetId()
            );
        }

        // 1B. Probe video metadata and enforce 3-rendition policy before hashing/mutations
        LocalVideoProbeView probe = localFirstSourcePort.probeLocalVideo(command.relativePath());
        if (!probe.eligibleForThreeRenditionPolicy()) {
            throw new IllegalArgumentException(
                    "Video nguồn không đáp ứng chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probe.policyRejectionReason() != null
                                    ? probe.policyRejectionReason()
                                    : "Độ phân giải dưới 720p không được hỗ trợ.")
            );
        }
        validateRequestedRenditionsAgainstProbe(canonicalRequestedRenditions, probe);

        // 1C. Probe optional dubbed audio upfront against target video duration (AUD-31)
        // so invalid/drifted/incompatible dub NEVER causes an earlier video registration or DB mutation
        boolean hasOptionalDub = command.dubbedAudioRelativePath() != null
                && !command.dubbedAudioRelativePath().isBlank();
        LocalAudioProbeView dubbedAudioProbe = null;
        if (hasOptionalDub) {
            String dubRelPath = command.dubbedAudioRelativePath().trim();
            Double targetVideoDuration = (Double.isFinite(probe.durationSeconds()) && probe.durationSeconds() > 0.0)
                    ? probe.durationSeconds()
                    : null;
            dubbedAudioProbe = probeLocalAudioWithOptionalVideoDuration(dubRelPath, targetVideoDuration);
        }

        // 1D. Check safe retry reconciliation against an already-attached identical video source
        // (verified by relativePath + sizeBytes + exact SHA-256 contentHash; changed files are NEVER reused)
        boolean reconciledExistingVideo = false;
        LocalFirstAssetSnapshot reconciledVideoSnapshot = null;
        LocalFirstAssetSnapshot priorAttachedVideoSnapshot = null;
        String cachedVideoContentHash = null;
        if (existingEntry.getVideoMediaAssetId() != null) {
            Optional<LocalFirstAssetSnapshot> attachedSnapshotOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(existingEntry.getVideoMediaAssetId());
            if (attachedSnapshotOpt.isPresent()) {
                priorAttachedVideoSnapshot = attachedSnapshotOpt.get();
                if (matchesPathAndSize(priorAttachedVideoSnapshot, probe.relativePath(), probe.sizeBytes())
                        && hasNonBlankHash(priorAttachedVideoSnapshot)) {
                    cachedVideoContentHash = localFirstSourcePort.computeLocalSourceContentHash(probe.relativePath());
                    if (cachedVideoContentHash != null
                            && cachedVideoContentHash.equalsIgnoreCase(priorAttachedVideoSnapshot.contentHash())) {
                        if (!command.replaceExisting()
                                || existingEntry.getVideoMediaAssetId().equals(command.expectedCurrentVideoMediaAssetId())) {
                            reconciledExistingVideo = true;
                            reconciledVideoSnapshot = priorAttachedVideoSnapshot;
                        }
                    }
                }
            }
        }

        if (!reconciledExistingVideo) {
            validateVideoAttachmentPreconditions(
                    existingEntry,
                    command.replaceExisting(),
                    command.expectedCurrentVideoMediaAssetId()
            );
        }

        // =========================================================================
        // PHASE 2: STREAMING HASHING & MEDIA REGISTRATION (0 Screen DB mutations!)
        // Every long-running file hash / MediaAsset write finishes BEFORE mutating
        // ScreenEntry or ScreenEntryAudioTrack. Any file/hash/registration error
        // leaves the episode's attached media completely untouched.
        // =========================================================================
        List<ScreenEntryAudioTrack> existingTracks = audioTrackRepository.findByScreenEntryId(command.entryId());

        // AUD-22 fail-fast before any multi-GB hashing or MediaAsset registration:
        // reject ambiguous untagged historical local .mp4 ORIGINAL default tracks upfront.
        if (command.extractEmbeddedOriginalAudio() && probe.hasEmbeddedAudio()) {
            rejectAmbiguousUntaggedOriginalAudioConflict(
                    existingTracks,
                    probe.relativePath(),
                    probe.sizeBytes(),
                    reconciledExistingVideo ? null : priorAttachedVideoSnapshot
            );
        }

        // 2A & 2B. Register video and optional embedded original audio in a single SHA-256 pass (AUD-15 / CP03-R1)
        // bound to the Phase 1B server-side source fingerprint, or reconcile existing attachments safely on retry.
        RegisteredLocalMediaView registeredVideo = null;
        LocalVideoProbeView effectiveVideoProbe = probe;
        boolean embeddedAudioMissing = false;
        ScreenEntryAudioTrack reconciledOriginalTrack = null;
        RegisteredLocalMediaView registeredOriginalAudio = null;
        if (!reconciledExistingVideo) {
            boolean includeEmbeddedAudio = command.extractEmbeddedOriginalAudio() && probe.hasEmbeddedAudio();
            if (command.extractEmbeddedOriginalAudio() && !probe.hasEmbeddedAudio()) {
                embeddedAudioMissing = true;
            }
            ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView bundle =
                    probe.sourceFingerprint() != null
                            ? localFirstSourcePort.registerLocalVideoWithOptionalEmbeddedAudio(
                                    probe.relativePath(),
                                    command.entryId(),
                                    includeEmbeddedAudio,
                                    ScreenTrackAccessMode.PUBLIC,
                                    probe.sourceFingerprint()
                            )
                            : null;
            if (bundle == null) {
                bundle = localFirstSourcePort.registerLocalVideoWithOptionalEmbeddedAudio(
                        probe.relativePath(),
                        command.entryId(),
                        includeEmbeddedAudio,
                        ScreenTrackAccessMode.PUBLIC
                );
            }
            if (bundle != null && bundle.video() != null) {
                registeredVideo = bundle.video();
                registeredOriginalAudio = bundle.embeddedAudio();
                if (bundle.verifiedProbe() != null) {
                    effectiveVideoProbe = bundle.verifiedProbe();
                    if (command.extractEmbeddedOriginalAudio() && !effectiveVideoProbe.hasEmbeddedAudio()) {
                        embeddedAudioMissing = true;
                    }
                }
            } else {
                registeredVideo = localFirstSourcePort.registerLocalVideo(
                        probe.relativePath(),
                        command.entryId()
                );
                if (includeEmbeddedAudio) {
                    registeredOriginalAudio = localFirstSourcePort.registerLocalAudio(
                            probe.relativePath(),
                            ScreenTrackAccessMode.PUBLIC,
                            command.entryId()
                    );
                }
            }
            cachedVideoContentHash = registeredVideo.contentHash();

            // CP03-R1: If an authoritative registration probe reported a different duration (e.g. same-size/same-mtime
            // in-place rewrite), re-validate optional dubbed audio compatibility BEFORE any Screen DB mutations!
            if (hasOptionalDub
                    && bundle != null
                    && bundle.verifiedProbe() != null
                    && Double.isFinite(effectiveVideoProbe.durationSeconds())
                    && effectiveVideoProbe.durationSeconds() > 0.0
                    && (!Double.isFinite(probe.durationSeconds())
                            || Math.abs(effectiveVideoProbe.durationSeconds() - probe.durationSeconds()) > 0.001)) {
                dubbedAudioProbe = probeLocalAudioWithOptionalVideoDuration(
                        command.dubbedAudioRelativePath().trim(),
                        effectiveVideoProbe.durationSeconds()
                );
            }
        } else if (command.extractEmbeddedOriginalAudio()) {
            if (probe.hasEmbeddedAudio()) {
                reconciledOriginalTrack = findMatchingActiveAudioTrack(
                        existingTracks,
                        ScreenTrackKind.ORIGINAL,
                        ScreenTrackAccessMode.PUBLIC,
                        probe.relativePath(),
                        probe.sizeBytes(),
                        cachedVideoContentHash
                );
                if (reconciledOriginalTrack == null) {
                    registeredOriginalAudio = localFirstSourcePort.registerLocalAudio(
                            probe.relativePath(),
                            ScreenTrackAccessMode.PUBLIC,
                            command.entryId()
                    );
                }
            } else {
                embeddedAudioMissing = true;
            }
        }

        // 2C. Prepare optional dubbed audio (reconcile if exact same DUBBED PRIVATE source already attached!)
        ScreenEntryAudioTrack reconciledDubbedTrack = null;
        RegisteredLocalMediaView registeredDubbedAudio = null;
        if (dubbedAudioProbe != null) {
            reconciledDubbedTrack = findMatchingActiveAudioTrack(
                    existingTracks,
                    ScreenTrackKind.DUBBED,
                    ScreenTrackAccessMode.PRIVATE,
                    dubbedAudioProbe.relativePath(),
                    dubbedAudioProbe.sizeBytes(),
                    null
            );
            if (reconciledDubbedTrack == null) {
                registeredDubbedAudio = localFirstSourcePort.registerLocalAudio(
                        dubbedAudioProbe.relativePath(),
                        ScreenTrackAccessMode.PRIVATE,
                        command.entryId()
                );
            }
        }

        // 2D. Identify superseded local-first video-derived ORIGINAL audio tracks strictly outside DB write TX.
        // Runs on replace, resumed retry, AND attach/re-attach after detach when extracting embedded original audio.
        // Uses authoritative source identity (relativePath + sizeBytes + contentHash) plus entry-scoped provenance:
        // - Resumed retries after partial archival failure STILL complete cleanup of stale embedded ORIGINAL tracks.
        // - Detach -> re-attach cleans up entry-owned prior video-derived ORIGINAL tracks.
        // - Ambiguous historical untagged local video-container ORIGINAL default tracks fail closed rather than
        //   archiving uncertain content blindly.
        // - Unrelated manually managed standalone audio tracks (.m4a/.mp3/cloud uploads) are NEVER blindly archived.
        boolean shouldReconcileSupersededOriginals = command.replaceExisting()
                || reconciledExistingVideo
                || (command.extractEmbeddedOriginalAudio() && probe.hasEmbeddedAudio());
        List<ScreenEntryAudioTrack> supersededOriginalTracks = shouldReconcileSupersededOriginals
                ? findSupersededEmbeddedOriginalAudioTracks(
                        command.entryId(),
                        existingTracks,
                        probe.relativePath(),
                        probe.sizeBytes(),
                        cachedVideoContentHash,
                        reconciledOriginalTrack != null ? reconciledOriginalTrack.getId() : null,
                        reconciledExistingVideo ? null : priorAttachedVideoSnapshot,
                        command.extractEmbeddedOriginalAudio() && probe.hasEmbeddedAudio()
                )
                : List.of();

        // =========================================================================
        // PHASE 3: BOUNDED SCREEN METADATA MUTATIONS + TRUTHFUL PARTIAL REPORTING
        // Each mutation delegates to short lock-ordered use cases (Global Lock Protocol).
        // Failures after video attachment report exact completed steps truthfully
        // without deleting original files or remote packages.
        // =========================================================================
        UUID effectiveVideoAssetId;
        String effectiveVideoRelPath;
        String effectiveVideoFilename;
        long effectiveVideoSizeBytes;
        ScreenEntryDTO updatedEntry;

        Long probedDurationSeconds = resolveProbedDurationSeconds(effectiveVideoProbe);
        Long autoPopulateDuration = existingEntry.getDurationSeconds() == null ? probedDurationSeconds : null;

        if (reconciledExistingVideo) {
            // Re-verify current entry state right before Phase 3 mutations to detect concurrent swaps or publication
            ScreenEntry latestEntry = entryRepository.findById(command.entryId())
                    .orElseThrow(() -> new ScreenEntryNotFoundException(command.entryId()));
            if (!reconciledVideoSnapshot.assetId().equals(latestEntry.getVideoMediaAssetId())) {
                throw new ScreenEntryVideoConflictException(
                        command.entryId(),
                        reconciledVideoSnapshot.assetId(),
                        latestEntry.getVideoMediaAssetId()
                );
            }
            if (latestEntry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                throw new IllegalStateException(
                        "Không thể gắn hoặc xử lý video cho tập phim đã lưu trữ (ARCHIVED)."
                );
            }
            if (latestEntry.getStatus() == ScreenPublicationStatus.PUBLISHED) {
                validateVideoAttachmentPreconditions(
                        latestEntry,
                        command.replaceExisting(),
                        command.expectedCurrentVideoMediaAssetId()
                );
            }
            effectiveVideoAssetId = reconciledVideoSnapshot.assetId();
            effectiveVideoRelPath = reconciledVideoSnapshot.relativePath();
            effectiveVideoFilename = reconciledVideoSnapshot.originalFilename();
            effectiveVideoSizeBytes = reconciledVideoSnapshot.sizeBytes();
            updatedEntry = ScreenEntryDTO.from(latestEntry);
        } else {
            if (command.replaceExisting()) {
                updatedEntry = autoPopulateDuration != null
                        ? replaceVideoUseCase.execute(
                                command.titleId(),
                                command.entryId(),
                                registeredVideo.assetId(),
                                command.expectedCurrentVideoMediaAssetId(),
                                autoPopulateDuration
                        )
                        : null;
                if (updatedEntry == null) {
                    updatedEntry = replaceVideoUseCase.execute(
                            command.titleId(),
                            command.entryId(),
                            registeredVideo.assetId(),
                            command.expectedCurrentVideoMediaAssetId()
                    );
                }
            } else {
                updatedEntry = autoPopulateDuration != null
                        ? attachVideoUseCase.execute(
                                command.titleId(),
                                command.entryId(),
                                registeredVideo.assetId(),
                                autoPopulateDuration
                        )
                        : null;
                if (updatedEntry == null) {
                    updatedEntry = attachVideoUseCase.execute(
                            command.titleId(),
                            command.entryId(),
                            registeredVideo.assetId()
                    );
                }
            }
            effectiveVideoAssetId = registeredVideo.assetId();
            effectiveVideoRelPath = registeredVideo.relativePath();
            effectiveVideoFilename = registeredVideo.originalFilename();
            effectiveVideoSizeBytes = registeredVideo.sizeBytes();
        }

        boolean videoCommitted = true;
        boolean originalAudioDone = false;
        boolean dubbedAudioDone = false;
        ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack = null;
        ScreenEntryAudioTrackDTO dubbedAudioTrack = null;

        // 3B. Archive superseded embedded ORIGINAL audio tracks (resumable across partial-failure retries)
        // so stale incompatible original audio is NEVER retained as active/default for the new video.
        if (!supersededOriginalTracks.isEmpty()) {
            try {
                for (ScreenEntryAudioTrack prior : supersededOriginalTracks) {
                    manageTracksUseCase.archiveAudioTrack(command.titleId(), command.entryId(), prior.getId());
                }
            } catch (RuntimeException ex) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ARCHIVE_SUPERSEDED_ORIGINAL_AUDIO",
                        videoCommitted,
                        effectiveVideoAssetId,
                        false,
                        false,
                        false,
                        true,
                        "Video mới đã được gắn vào tập phim, nhưng không thể lưu trữ luồng âm thanh gốc cũ: "
                                + safeErrorDetail(ex)
                                + ". Hãy làm mới trang và thử lại thao tác để đồng bộ âm thanh.",
                        ex
                );
            }
        }

        // 3C. Attach / reconcile / publish embedded original audio track
        if (command.extractEmbeddedOriginalAudio() && !embeddedAudioMissing) {
            try {
                if (reconciledOriginalTrack != null) {
                    embeddedOriginalAudioTrack = ScreenEntryAudioTrackDTO.fromDomain(reconciledOriginalTrack);
                    if (command.publishOriginalAudioTrack()
                            && reconciledOriginalTrack.getPublicationStatus() != ScreenTrackPublicationStatus.PUBLISHED) {
                        embeddedOriginalAudioTrack = manageTracksUseCase.publishAudioTrack(
                                command.titleId(),
                                command.entryId(),
                                reconciledOriginalTrack.getId()
                        );
                    }
                } else if (registeredOriginalAudio != null) {
                    boolean hasRemainingDefaultAudio = audioTrackRepository.findByScreenEntryId(command.entryId()).stream()
                            .anyMatch(t -> t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED && t.isDefault());
                    String lang = normalizeOriginalAudioLanguage(command.originalAudioLanguage(), effectiveVideoProbe.embeddedAudioLanguage());
                    String label = (command.originalAudioLabel() != null && !command.originalAudioLabel().isBlank())
                            ? command.originalAudioLabel().trim()
                            : ScreenEntryMediaDisplayNamePolicy.originalAudioDisplayName(existingEntry);
                    int effectiveVideoVersion = registeredVideo != null && registeredVideo.versionNumber() >= 1
                            ? registeredVideo.versionNumber()
                            : (priorAttachedVideoSnapshot != null && priorAttachedVideoSnapshot.currentVersionNumber() >= 1
                                    ? priorAttachedVideoSnapshot.currentVersionNumber()
                                    : 1);
                    embeddedOriginalAudioTrack = manageTracksUseCase.attachAudioTrack(
                            command.titleId(),
                            command.entryId(),
                            registeredOriginalAudio.assetId(),
                            ScreenTrackKind.ORIGINAL,
                            ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION,
                            effectiveVideoAssetId,
                            effectiveVideoVersion,
                            lang,
                            label,
                            ScreenTrackAccessMode.PUBLIC,
                            !hasRemainingDefaultAudio,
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
                originalAudioDone = embeddedOriginalAudioTrack != null;
            } catch (RuntimeException ex) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ATTACH_ORIGINAL_AUDIO",
                        videoCommitted,
                        effectiveVideoAssetId,
                        false,
                        false,
                        false,
                        true,
                        "Video đã được gắn vào tập phim, nhưng quá trình gắn/xuất bản âm thanh gốc gặp sự cố: "
                                + safeErrorDetail(ex)
                                + ". Hệ thống đã đồng bộ lại trạng thái; bạn có thể nhấn Lưu và xử lý lại cùng tệp để hoàn tất mà không tạo trùng lặp.",
                        ex
                );
            }
        }

        // 3D. Attach / reconcile optional PRIVATE dubbed audio track BEFORE enqueueing ONE Hybrid job
        if (dubbedAudioProbe != null) {
            try {
                if (reconciledDubbedTrack != null) {
                    dubbedAudioTrack = ScreenEntryAudioTrackDTO.fromDomain(reconciledDubbedTrack);
                } else if (registeredDubbedAudio != null) {
                    dubbedAudioTrack = attachRegisteredPrivateDubbedAudio(
                            existingEntry,
                            command.titleId(),
                            registeredDubbedAudio.assetId(),
                            dubbedAudioProbe,
                            command.dubbedAudioLanguage(),
                            command.dubbedAudioLabel()
                    );
                }
                dubbedAudioDone = dubbedAudioTrack != null;
            } catch (RuntimeException ex) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ATTACH_DUBBED_AUDIO",
                        videoCommitted,
                        effectiveVideoAssetId,
                        originalAudioDone,
                        false,
                        false,
                        true,
                        "Video" + (originalAudioDone ? " và âm thanh gốc đã được gắn" : " đã được gắn")
                                + ", nhưng quá trình gắn file lồng tiếng riêng tư gặp sự cố: "
                                + safeErrorDetail(ex)
                                + ". Bạn có thể dùng 'Thêm file lồng tiếng' hoặc thử lại an toàn.",
                        ex
                );
            }
        }

        // 3E. Enqueue canonical asynchronous immutable HLS publication job (idempotent on retries).
        // Initial creation routes EXCLUSIVELY through ScreenIncrementalHlsPort.requestInitialImmutablePublication()
        // so an INITIAL_OR_FULL immutable shared-rendition job is admitted with zero legacy fallback.
        HybridPackagingRequestOutcomeView packagingOutcome = null;
        String packagingNotice = null;
        String admittedJobIntent = null;
        String admittedStorageLayoutMode = null;
        if (command.enqueueHybridPackaging()) {
            if (incrementalHlsPort == null || !incrementalHlsPort.isIncrementalRenditionsEnabled()) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ENQUEUE_PACKAGING",
                        videoCommitted,
                        effectiveVideoAssetId,
                        originalAudioDone,
                        dubbedAudioDone,
                        false,
                        true,
                        "Video"
                                + (originalAudioDone ? ", âm thanh gốc" : "")
                                + (dubbedAudioDone ? " và file lồng tiếng" : "")
                                + " đã được lưu vào tập phim, nhưng dịch vụ xuất bản HLS bất biến chưa sẵn sàng trên máy chủ.",
                        new ScreenIncrementalHlsDisabledException("Canonical immutable HLS publication port is unavailable.")
                );
            }
            try {
                List<String> effectiveInitialRenditions = canonicalRequestedRenditions != null
                        ? canonicalRequestedRenditions
                        : resolveEligibleTierNamesFromProbe(effectiveVideoProbe);
                IncrementalJobRequestOutcomeView immutableOutcome =
                        command.preallocatedPackagingJobId() != null
                                ? incrementalHlsPort.requestInitialImmutablePublication(
                                        effectiveVideoAssetId,
                                        effectiveInitialRenditions,
                                        normalizedEncodingProfile,
                                        normalizeIdempotencyKeyOrNull(command.idempotencyKey()),
                                        command.preallocatedPackagingJobId()
                                )
                                : incrementalHlsPort.requestInitialImmutablePublication(
                                        effectiveVideoAssetId,
                                        effectiveInitialRenditions,
                                        normalizedEncodingProfile,
                                        normalizeIdempotencyKeyOrNull(command.idempotencyKey())
                                );
                HybridPackagingStatusView statusSnapshot = null;
                try {
                    statusSnapshot = hybridPackagingUseCase.getHybridPackagingStatus(
                            command.titleId(), command.entryId()
                    );
                } catch (RuntimeException ignored) {
                    // Best-effort status enrichment; admission already committed durably
                }
                packagingOutcome = new HybridPackagingRequestOutcomeView(
                        immutableOutcome.outcome(),
                        immutableOutcome.jobId(),
                        immutableOutcome.jobStatus(),
                        immutableOutcome.videoAssetId(),
                        immutableOutcome.sourceVersionNumber(),
                        statusSnapshot
                );
                admittedJobIntent = immutableOutcome.jobIntent() != null
                        ? immutableOutcome.jobIntent()
                        : "INITIAL_OR_FULL";
                admittedStorageLayoutMode = "SHARED_IMMUTABLE_RENDITIONS";
            } catch (ScreenIncrementalHlsDisabledException disabledEx) {
                packagingNotice = "Đã gắn nguồn Local-First thành công, nhưng hàng đợi xuất bản HLS bất biến hiện chưa sẵn sàng.";
            } catch (RuntimeException ex) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ENQUEUE_PACKAGING",
                        videoCommitted,
                        effectiveVideoAssetId,
                        originalAudioDone,
                        dubbedAudioDone,
                        false,
                        true,
                        "Video"
                                + (originalAudioDone ? ", âm thanh gốc" : "")
                                + (dubbedAudioDone ? " và file lồng tiếng" : "")
                                + " đã được lưu vào tập phim, nhưng chưa thể khởi tạo tác vụ xuất bản HLS bất biến: "
                                + safeErrorDetail(ex)
                                + ". Vui lòng thử lại hoặc dùng mục 'Quản lý chất lượng HLS' (không cần gắn lại tệp gốc).",
                        ex
                );
            }
        }
        if (embeddedAudioMissing) {
            String missingAudioGuidance = "Video nguồn không có luồng âm thanh nhúng sẵn. "
                    + "Tập phim cần ít nhất một luồng âm thanh công khai (PUBLIC) đã xuất bản và sẵn sàng trước khi có thể phát công khai "
                    + "(file lồng tiếng riêng tư đơn lẻ không thay thế được âm thanh công khai).";
            packagingNotice = (packagingNotice == null || packagingNotice.isBlank())
                    ? missingAudioGuidance
                    : packagingNotice + " " + missingAudioGuidance;
        }

        return new LocalFirstVideoIngestResult(
                updatedEntry.id(),
                effectiveVideoAssetId,
                effectiveVideoRelPath,
                effectiveVideoFilename,
                effectiveVideoSizeBytes,
                effectiveVideoProbe,
                embeddedOriginalAudioTrack,
                packagingOutcome,
                packagingNotice,
                dubbedAudioTrack,
                embeddedAudioMissing,
                ScreenEntryMediaDisplayNamePolicy.videoDisplayName(existingEntry),
                reconciledExistingVideo,
                updatedEntry.durationSeconds(),
                admittedJobIntent,
                admittedStorageLayoutMode
        );
    }

    /**
     * Simplified owner-facing workflow for adding a protected dubbed audio track without re-encoding
     * an unchanged video. Enforces server-side policy: {@code DUBBED} kind, {@code PRIVATE} access mode
     * (routed exclusively to {@code PRIVATE_HLS}), never public default, Vietnamese default language,
     * episode-derived display label, automatic display order, safe retry deduplication by source
     * content hash, and automatic Hybrid packaging enqueue.
     */
    public LocalFirstAudioAttachResult addDubbedAudioTrack(AddDubbedLocalAudioCommand command) {
        Objects.requireNonNull(command, "AddDubbedLocalAudioCommand cannot be null.");
        requireEnabled();
        ScreenEntry entry = validateEntryBelongsToTitle(command.titleId(), command.entryId());

        // STEP 1: Probe & validate dubbed audio strictly outside any DB transaction (AUD-31)
        Double targetVideoDuration = resolveReferenceVideoDurationSeconds(entry);
        LocalAudioProbeView probe = probeLocalAudioWithOptionalVideoDuration(command.relativePath(), targetVideoDuration);

        // STEP 2: Check existing active DUBBED PRIVATE tracks for exact source identity (path + size + SHA-256)
        // so an ambiguous retry NEVER duplicates the dubbed track, while a modified file on disk IS registered fresh.
        List<ScreenEntryAudioTrack> existingTracks = audioTrackRepository.findByScreenEntryId(entry.getId());
        ScreenEntryAudioTrack reconciledDub = findMatchingActiveAudioTrack(
                existingTracks,
                ScreenTrackKind.DUBBED,
                ScreenTrackAccessMode.PRIVATE,
                probe.relativePath(),
                probe.sizeBytes(),
                null
        );

        boolean reconciledExisting = reconciledDub != null;
        ScreenEntryAudioTrackDTO attachedTrack;
        if (reconciledExisting) {
            attachedTrack = ScreenEntryAudioTrackDTO.fromDomain(reconciledDub);
        } else {
            // Hash & register MediaAsset strictly outside Screen DB mutations
            RegisteredLocalMediaView registeredAudio = localFirstSourcePort.registerLocalAudio(
                    probe.relativePath(),
                    ScreenTrackAccessMode.PRIVATE,
                    entry.getId()
            );
            attachedTrack = attachRegisteredPrivateDubbedAudio(
                    entry,
                    command.titleId(),
                    registeredAudio.assetId(),
                    probe,
                    command.languageCode(),
                    command.displayLabel()
            );
        }

        // STEP 3: Auto-enqueue idempotent Hybrid packaging job (reuses existing READY video without re-encoding)
        HybridPackagingRequestOutcomeView packagingOutcome = null;
        String packagingNotice = null;
        if (entry.getVideoMediaAssetId() != null) {
            try {
                packagingOutcome = hybridPackagingUseCase.requestHybridPackaging(
                        command.titleId(),
                        command.entryId()
                );
            } catch (ScreenHybridPackagingDisabledException disabledEx) {
                packagingNotice = "Đã thêm tệp lồng tiếng thành công, nhưng hàng đợi xử lý nền đang tắt "
                        + "(media.hls.hybrid.request.enabled=false).";
            } catch (RuntimeException ex) {
                throw new ScreenLocalFirstPartialIngestException(
                        "ENQUEUE_PACKAGING",
                        true,
                        entry.getVideoMediaAssetId(),
                        false,
                        true,
                        false,
                        true,
                        "Đã lưu file lồng tiếng '" + attachedTrack.displayLabel()
                                + "' ở chế độ riêng tư, nhưng chưa thể đưa vào hàng đợi xử lý nền: "
                                + safeErrorDetail(ex)
                                + ". Nhấn 'Thử xử lý lại' để xử lý lồng tiếng (bản phát công khai không bị ảnh hưởng).",
                        ex
                );
            }
        } else {
            packagingNotice = "Đã thêm tệp lồng tiếng. Tệp sẽ tự động được xử lý cùng video khi bạn chọn video gốc.";
        }

        return new LocalFirstAudioAttachResult(
                attachedTrack,
                probe.relativePath(),
                probe.sizeBytes(),
                probe,
                packagingOutcome,
                packagingNotice,
                reconciledExisting
        );
    }

    private ScreenEntryAudioTrackDTO attachRegisteredPrivateDubbedAudio(
            ScreenEntry entry,
            UUID titleId,
            UUID registeredAudioAssetId,
            LocalAudioProbeView probe,
            String requestedLanguage,
            String requestedLabel
    ) {
        List<ScreenEntryAudioTrack> currentTracks = audioTrackRepository.findByScreenEntryId(entry.getId());
        int existingDubCount = 0;
        int maxOrder = 0;
        for (ScreenEntryAudioTrack t : currentTracks) {
            if (t.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
                continue;
            }
            if (t.getTrackKind() == ScreenTrackKind.DUBBED || t.getTrackKind() == ScreenTrackKind.VOICE_OVER) {
                existingDubCount++;
            }
            if (t.getDisplayOrder() > maxOrder) {
                maxOrder = t.getDisplayOrder();
            }
        }

        String lang = normalizeDubbedAudioLanguage(requestedLanguage, probe.language());
        String label = (requestedLabel != null && !requestedLabel.isBlank())
                ? requestedLabel.trim()
                : ScreenEntryMediaDisplayNamePolicy.dubbedAudioDisplayName(entry, existingDubCount);
        int nextDisplayOrder = Math.max(1, maxOrder + 1);

        // Server-side policy: Dubbed audio is ALWAYS DUBBED + PRIVATE (PRIVATE_HLS) and NEVER public default
        return manageTracksUseCase.attachAudioTrack(
                titleId,
                entry.getId(),
                registeredAudioAssetId,
                ScreenTrackKind.DUBBED,
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL,
                null,
                null,
                lang,
                label,
                ScreenTrackAccessMode.PRIVATE,
                false,
                nextDisplayOrder
        );
    }

    private void rejectAmbiguousUntaggedOriginalAudioConflict(
            List<ScreenEntryAudioTrack> existingTracks,
            String targetVideoRelativePath,
            long targetVideoSizeBytes,
            LocalFirstAssetSnapshot supersededVideoSnapshot
    ) {
        if (existingTracks == null || existingTracks.isEmpty()) {
            return;
        }
        for (ScreenEntryAudioTrack prior : existingTracks) {
            if (prior == null
                    || prior.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || prior.getTrackKind() != ScreenTrackKind.ORIGINAL
                    || !prior.isDefault()) {
                continue;
            }
            Optional<LocalFirstAssetSnapshot> snapOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(prior.getAudioMediaAssetId());
            if (snapOpt.isEmpty()) {
                continue;
            }
            LocalFirstAssetSnapshot snap = snapOpt.get();
            if (matchesPathAndSize(snap, targetVideoRelativePath, targetVideoSizeBytes)) {
                continue;
            }
            boolean matchesSupersededVideo = supersededVideoSnapshot != null
                    && matchesSourceIdentity(
                            snap,
                            supersededVideoSnapshot.relativePath(),
                            supersededVideoSnapshot.sizeBytes(),
                            supersededVideoSnapshot.contentHash()
                    );
            if (!matchesSupersededVideo
                    && isVideoContainerRelativePath(snap.relativePath())
                    && snap.clientTag() == null) {
                throw new IllegalStateException(
                        "Phát hiện luồng âm thanh gốc mặc định hiện có không rõ nguồn gốc tách từ video trước đó. "
                                + "Hệ thống không tự động lưu trữ luồng âm thanh không chắc chắn; vui lòng kiểm tra và lưu trữ thủ công luồng âm thanh gốc cũ trước khi gắn video mới."
                );
            }
        }
    }

    private List<ScreenEntryAudioTrack> findSupersededEmbeddedOriginalAudioTracks(
            UUID entryId,
            List<ScreenEntryAudioTrack> existingTracks,
            String targetVideoRelativePath,
            long targetVideoSizeBytes,
            String targetVideoContentHash,
            UUID reconciledOriginalTrackId,
            LocalFirstAssetSnapshot supersededVideoSnapshot,
            boolean attachingNewEmbeddedOriginalAudio
    ) {
        if (existingTracks == null || existingTracks.isEmpty()) {
            return List.of();
        }
        String expectedLocalAudioTag = "screen.local-audio:" + entryId;
        java.util.ArrayList<ScreenEntryAudioTrack> superseded = new java.util.ArrayList<>();
        for (ScreenEntryAudioTrack prior : existingTracks) {
            if (prior == null
                    || prior.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || prior.getTrackKind() != ScreenTrackKind.ORIGINAL) {
                continue;
            }
            if (reconciledOriginalTrackId != null && reconciledOriginalTrackId.equals(prior.getId())) {
                continue;
            }
            Optional<LocalFirstAssetSnapshot> snapOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(prior.getAudioMediaAssetId());
            if (snapOpt.isEmpty()) {
                // Non-local-first (manually uploaded) audio track: never blindly archive
                continue;
            }
            LocalFirstAssetSnapshot snap = snapOpt.get();
            // Never archive an ORIGINAL track that already matches the intended target video's exact source identity
            if (matchesSourceIdentity(snap, targetVideoRelativePath, targetVideoSizeBytes, targetVideoContentHash)) {
                continue;
            }
            // Authoritatively identify superseded embedded original audio:
            // (a) matches the superseded video's exact source identity directly, OR
            // (b) carries explicit entry-scoped local-audio provenance ("screen.local-audio:<entryId>")
            //     pointing to a different local video container (never inferred from extension alone).
            boolean matchesSupersededVideo = supersededVideoSnapshot != null
                    && matchesSourceIdentity(
                            snap,
                            supersededVideoSnapshot.relativePath(),
                            supersededVideoSnapshot.sizeBytes(),
                            supersededVideoSnapshot.contentHash()
                    );
            boolean hasEntryBoundVideoContainerProvenance = isVideoContainerRelativePath(snap.relativePath())
                    && expectedLocalAudioTag.equals(snap.clientTag());
            if (matchesSupersededVideo || hasEntryBoundVideoContainerProvenance) {
                superseded.add(prior);
            } else if (isVideoContainerRelativePath(snap.relativePath())
                    && snap.clientTag() == null
                    && prior.isDefault()
                    && attachingNewEmbeddedOriginalAudio) {
                // Ambiguous untagged historical local .mp4 ORIGINAL default track: fail closed rather than
                // blindly archiving uncertain content or letting an incompatible track stay public default.
                throw new IllegalStateException(
                        "Phát hiện luồng âm thanh gốc mặc định hiện có không rõ nguồn gốc tách từ video trước đó. "
                                + "Hệ thống không tự động lưu trữ luồng âm thanh không chắc chắn; vui lòng kiểm tra và lưu trữ thủ công luồng âm thanh gốc cũ trước khi gắn video mới."
                );
            }
        }
        return List.copyOf(superseded);
    }

    private static boolean matchesSourceIdentity(
            LocalFirstAssetSnapshot snapshot,
            String expectedRelativePath,
            long expectedSizeBytes,
            String expectedContentHash
    ) {
        if (!matchesPathAndSize(snapshot, expectedRelativePath, expectedSizeBytes)) {
            return false;
        }
        if (hasNonBlankHash(snapshot) && expectedContentHash != null && !expectedContentHash.isBlank()) {
            return expectedContentHash.equalsIgnoreCase(snapshot.contentHash());
        }
        return false;
    }

    private static boolean isVideoContainerRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        return relativePath.trim().toLowerCase(Locale.ROOT).endsWith(".mp4");
    }

    private ScreenEntryAudioTrack findMatchingActiveAudioTrack(
            List<ScreenEntryAudioTrack> existingTracks,
            ScreenTrackKind requiredKind,
            ScreenTrackAccessMode requiredAccessMode,
            String normalizedRelativePath,
            long expectedSizeBytes,
            String precomputedContentHash
    ) {
        if (existingTracks == null || existingTracks.isEmpty() || normalizedRelativePath == null) {
            return null;
        }
        String computedHash = precomputedContentHash;
        for (ScreenEntryAudioTrack track : existingTracks) {
            if (track == null
                    || track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || track.getTrackKind() != requiredKind
                    || track.getAccessMode() != requiredAccessMode) {
                continue;
            }
            Optional<LocalFirstAssetSnapshot> snapOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(track.getAudioMediaAssetId());
            if (snapOpt.isEmpty()) {
                continue;
            }
            LocalFirstAssetSnapshot snap = snapOpt.get();
            if (!matchesPathAndSize(snap, normalizedRelativePath, expectedSizeBytes) || !hasNonBlankHash(snap)) {
                continue;
            }
            if (computedHash == null) {
                computedHash = localFirstSourcePort.computeLocalSourceContentHash(normalizedRelativePath);
            }
            if (computedHash != null && computedHash.equalsIgnoreCase(snap.contentHash())) {
                return track;
            }
        }
        return null;
    }

    private static boolean matchesPathAndSize(
            LocalFirstAssetSnapshot snapshot,
            String expectedRelativePath,
            long expectedSizeBytes
    ) {
        return snapshot != null
                && snapshot.relativePath() != null
                && expectedRelativePath != null
                && snapshot.relativePath().equals(expectedRelativePath)
                && snapshot.sizeBytes() == expectedSizeBytes
                && (snapshot.status() == null || "ACTIVE".equalsIgnoreCase(snapshot.status()));
    }

    private static boolean hasNonBlankHash(LocalFirstAssetSnapshot snapshot) {
        return snapshot != null && snapshot.contentHash() != null && !snapshot.contentHash().isBlank();
    }

    private static String safeErrorDetail(RuntimeException ex) {
        if (ex == null || ex.getMessage() == null || ex.getMessage().isBlank()) {
            return "Lỗi xử lý nội bộ.";
        }
        String msg = ex.getMessage().trim();
        return msg.length() > 220 ? msg.substring(0, 220) + "..." : msg;
    }

    public LocalFirstAudioAttachResult attachLocalAudioTrack(AttachLocalAudioCommand command) {
        Objects.requireNonNull(command, "AttachLocalAudioCommand cannot be null.");
        requireEnabled();
        ScreenEntry entry = validateEntryBelongsToTitle(command.titleId(), command.entryId());

        ScreenTrackAccessMode effectiveAccessMode = command.accessMode() != null
                ? command.accessMode()
                : ScreenTrackAccessMode.PUBLIC;

        // STEP 1: Probe, validate & register local audio source (streaming SHA-256 outside DB tx, zero cloud upload)
        Double targetVideoDuration = resolveReferenceVideoDurationSeconds(entry);
        LocalAudioProbeView probe = probeLocalAudioWithOptionalVideoDuration(command.relativePath(), targetVideoDuration);
        RegisteredLocalMediaView registeredAudio = localFirstSourcePort.registerLocalAudio(
                probe.relativePath(),
                effectiveAccessMode,
                command.entryId()
        );

        // STEP 2: Attach ScreenEntryAudioTrack under Screen's lock order with STANDALONE_LOCAL provenance (B9)
        ScreenEntryAudioTrackDTO attachedTrack = manageTracksUseCase.attachAudioTrack(
                command.titleId(),
                command.entryId(),
                registeredAudio.assetId(),
                command.trackKind(),
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL,
                null,
                null,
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

    private LocalAudioProbeView probeLocalAudioWithOptionalVideoDuration(
            String relativePath,
            Double targetVideoDurationSeconds
    ) {
        LocalAudioProbeView probe = localFirstSourcePort.probeLocalAudio(relativePath, targetVideoDurationSeconds);
        if (probe == null) {
            probe = localFirstSourcePort.probeLocalAudio(relativePath);
        }
        return probe;
    }

    private Double resolveReferenceVideoDurationSeconds(ScreenEntry entry) {
        if (entry == null) {
            return null;
        }
        if (entry.getVideoMediaAssetId() != null) {
            Optional<LocalFirstAssetSnapshot> localVideoOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(entry.getVideoMediaAssetId());
            if (localVideoOpt.isPresent()
                    && localVideoOpt.get().relativePath() != null
                    && !localVideoOpt.get().relativePath().isBlank()) {
                try {
                    LocalVideoProbeView videoProbe = localFirstSourcePort.probeLocalVideo(localVideoOpt.get().relativePath());
                    if (videoProbe != null && Double.isFinite(videoProbe.durationSeconds()) && videoProbe.durationSeconds() > 0.0) {
                        return videoProbe.durationSeconds();
                    }
                } catch (RuntimeException ignored) {
                    // Fallback to persisted entry durationSeconds if local source probe is temporarily unavailable
                }
            }
        }
        if (entry.getDurationSeconds() != null && entry.getDurationSeconds() > 0L) {
            return entry.getDurationSeconds().doubleValue();
        }
        return null;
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
        com.universe.screen.domain.ScreenTitle title = titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        if (title.getStatus() == ScreenPublicationStatus.ARCHIVED
                || entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException(
                    "Không thể gắn hoặc xử lý media Local-First cho tập phim hoặc tựa phim đã lưu trữ (ARCHIVED)."
            );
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
                        "Tập phim này đang ở trạng thái Đã xuất bản (PUBLISHED). Hiện tạm thời chưa hỗ trợ thay thế trực tiếp video Local-First trên tập đã xuất bản để tránh gián đoạn phát sóng; video hiện tại vẫn được giữ nguyên."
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

    private static String normalizeOriginalAudioLanguage(String requested, String probed) {
        if (requested != null && !requested.isBlank() && !"und".equalsIgnoreCase(requested.trim())) {
            return normalizeLanguageCode(requested, null);
        }
        if (probed != null && !probed.isBlank() && !"und".equalsIgnoreCase(probed.trim())) {
            return normalizeLanguageCode(probed, null);
        }
        return ScreenEntryMediaDisplayNamePolicy.DEFAULT_ORIGINAL_AUDIO_LANGUAGE;
    }

    private static String normalizeDubbedAudioLanguage(String requested, String probed) {
        if (requested != null && !requested.isBlank() && !"und".equalsIgnoreCase(requested.trim())) {
            return normalizeLanguageCode(requested, null);
        }
        if (probed != null && !probed.isBlank() && !"und".equalsIgnoreCase(probed.trim())) {
            return normalizeLanguageCode(probed, null);
        }
        return ScreenEntryMediaDisplayNamePolicy.DEFAULT_DUBBED_AUDIO_LANGUAGE;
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

    private static void validateRequestedRenditionsAgainstProbe(
            List<String> canonicalRequestedRenditions,
            LocalVideoProbeView probe
    ) {
        if (canonicalRequestedRenditions == null || probe == null || probe.eligibleTiers().isEmpty()) {
            return;
        }
        List<String> supported = probe.eligibleTiers().stream()
                .map(ScreenLocalFirstSourcePort.LocalVideoTierView::tierName)
                .filter(Objects::nonNull)
                .toList();
        if (supported.isEmpty()) {
            return;
        }
        List<String> unsupported = canonicalRequestedRenditions.stream()
                .filter(req -> !supported.contains(req))
                .toList();
        if (!unsupported.isEmpty()) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    "Video nguồn (" + probe.displayWidth() + "x" + probe.displayHeight()
                            + ") không hỗ trợ mức chất lượng đã chọn: " + String.join(", ", unsupported)
                            + ". Mức được hỗ trợ cho tệp này: " + String.join(", ", supported) + ".",
                    canonicalRequestedRenditions,
                    supported
            );
        }
    }

    private static String normalizeEncodingProfileOrNull(String rawProfile) {
        if (rawProfile == null || rawProfile.isBlank()) {
            return null;
        }
        String normalized = rawProfile.trim().toLowerCase(Locale.ROOT);
        if (!"efficient-h264-v1".equals(normalized) && !"compat-h264-v1".equals(normalized)) {
            throw new IllegalArgumentException(
                    "Chế độ mã hóa không được hỗ trợ: " + rawProfile + ". Hỗ trợ: efficient-h264-v1, compat-h264-v1."
            );
        }
        return normalized;
    }

    private static String normalizeIdempotencyKeyOrNull(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return null;
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > 128) {
            throw new IllegalArgumentException("Khóa idempotencyKey vượt quá độ dài tối đa 128 ký tự.");
        }
        return trimmed;
    }

    private static List<String> resolveEligibleTierNamesFromProbe(LocalVideoProbeView probe) {
        if (probe == null || probe.eligibleTiers() == null || probe.eligibleTiers().isEmpty()) {
            return List.of("2160p", "1080p", "720p");
        }
        List<String> names = probe.eligibleTiers().stream()
                .map(ScreenLocalFirstSourcePort.LocalVideoTierView::tierName)
                .filter(Objects::nonNull)
                .toList();
        return names.isEmpty() ? List.of("2160p", "1080p", "720p") : names;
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
            boolean enqueueHybridPackaging,
            String dubbedAudioRelativePath,
            String dubbedAudioLanguage,
            String dubbedAudioLabel,
            List<String> requestedVideoRenditions,
            String encodingProfile,
            String idempotencyKey,
            UUID preallocatedPackagingJobId
    ) {
        public IngestLocalVideoCommand(
                UUID titleId,
                UUID entryId,
                String relativePath,
                boolean replaceExisting,
                UUID expectedCurrentVideoMediaAssetId,
                boolean extractEmbeddedOriginalAudio,
                String originalAudioLanguage,
                String originalAudioLabel,
                boolean publishOriginalAudioTrack,
                boolean enqueueHybridPackaging,
                String dubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                List<String> requestedVideoRenditions,
                String encodingProfile,
                String idempotencyKey
        ) {
            this(
                    titleId, entryId, relativePath, replaceExisting, expectedCurrentVideoMediaAssetId,
                    extractEmbeddedOriginalAudio, originalAudioLanguage, originalAudioLabel,
                    publishOriginalAudioTrack, enqueueHybridPackaging, dubbedAudioRelativePath,
                    dubbedAudioLanguage, dubbedAudioLabel, requestedVideoRenditions, encodingProfile,
                    idempotencyKey, null
            );
        }
        public IngestLocalVideoCommand(
                UUID titleId,
                UUID entryId,
                String relativePath,
                boolean replaceExisting,
                UUID expectedCurrentVideoMediaAssetId,
                boolean extractEmbeddedOriginalAudio,
                String originalAudioLanguage,
                String originalAudioLabel,
                boolean publishOriginalAudioTrack,
                boolean enqueueHybridPackaging,
                String dubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                List<String> requestedVideoRenditions,
                String encodingProfile
        ) {
            this(
                    titleId, entryId, relativePath, replaceExisting, expectedCurrentVideoMediaAssetId,
                    extractEmbeddedOriginalAudio, originalAudioLanguage, originalAudioLabel,
                    publishOriginalAudioTrack, enqueueHybridPackaging, dubbedAudioRelativePath,
                    dubbedAudioLanguage, dubbedAudioLabel, requestedVideoRenditions, encodingProfile, null
            );
        }

        public IngestLocalVideoCommand(
                UUID titleId,
                UUID entryId,
                String relativePath,
                boolean replaceExisting,
                UUID expectedCurrentVideoMediaAssetId,
                boolean extractEmbeddedOriginalAudio,
                String originalAudioLanguage,
                String originalAudioLabel,
                boolean publishOriginalAudioTrack,
                boolean enqueueHybridPackaging,
                String dubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                List<String> requestedVideoRenditions
        ) {
            this(
                    titleId, entryId, relativePath, replaceExisting, expectedCurrentVideoMediaAssetId,
                    extractEmbeddedOriginalAudio, originalAudioLanguage, originalAudioLabel,
                    publishOriginalAudioTrack, enqueueHybridPackaging, dubbedAudioRelativePath,
                    dubbedAudioLanguage, dubbedAudioLabel, requestedVideoRenditions, null, null
            );
        }

        public IngestLocalVideoCommand(
                UUID titleId,
                UUID entryId,
                String relativePath,
                boolean replaceExisting,
                UUID expectedCurrentVideoMediaAssetId,
                boolean extractEmbeddedOriginalAudio,
                String originalAudioLanguage,
                String originalAudioLabel,
                boolean publishOriginalAudioTrack,
                boolean enqueueHybridPackaging,
                String dubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel
        ) {
            this(
                    titleId, entryId, relativePath, replaceExisting, expectedCurrentVideoMediaAssetId,
                    extractEmbeddedOriginalAudio, originalAudioLanguage, originalAudioLabel,
                    publishOriginalAudioTrack, enqueueHybridPackaging, dubbedAudioRelativePath,
                    dubbedAudioLanguage, dubbedAudioLabel, null, null, null
            );
        }

        public IngestLocalVideoCommand(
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
            this(
                    titleId, entryId, relativePath, replaceExisting, expectedCurrentVideoMediaAssetId,
                    extractEmbeddedOriginalAudio, originalAudioLanguage, originalAudioLabel,
                    publishOriginalAudioTrack, enqueueHybridPackaging, null, null, null, null, null, null
            );
        }
    }

    private static Long resolveProbedDurationSeconds(LocalVideoProbeView probe) {
        if (probe == null) {
            return null;
        }
        double duration = probe.durationSeconds();
        if (!Double.isFinite(duration) || duration < 0.5) {
            return null;
        }
        return Math.max(1L, Math.round(duration));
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
            String packagingNotice,
            ScreenEntryAudioTrackDTO dubbedAudioTrack,
            boolean embeddedAudioMissing,
            String videoDisplayName,
            boolean reconciledExistingVideo,
            Long updatedDurationSeconds,
            String packagingJobIntent,
            String packagingStorageLayoutMode
    ) {
        public LocalFirstVideoIngestResult(
                UUID entryId,
                UUID videoMediaAssetId,
                String relativePath,
                String originalFilename,
                long sizeBytes,
                LocalVideoProbeView probe,
                ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack,
                HybridPackagingRequestOutcomeView packagingOutcome,
                String packagingNotice,
                ScreenEntryAudioTrackDTO dubbedAudioTrack,
                boolean embeddedAudioMissing,
                String videoDisplayName,
                boolean reconciledExistingVideo,
                Long updatedDurationSeconds
        ) {
            this(
                    entryId, videoMediaAssetId, relativePath, originalFilename, sizeBytes, probe,
                    embeddedOriginalAudioTrack, packagingOutcome, packagingNotice, dubbedAudioTrack,
                    embeddedAudioMissing, videoDisplayName, reconciledExistingVideo, updatedDurationSeconds,
                    null, null
            );
        }

        public LocalFirstVideoIngestResult(
                UUID entryId,
                UUID videoMediaAssetId,
                String relativePath,
                String originalFilename,
                long sizeBytes,
                LocalVideoProbeView probe,
                ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack,
                HybridPackagingRequestOutcomeView packagingOutcome,
                String packagingNotice,
                ScreenEntryAudioTrackDTO dubbedAudioTrack,
                boolean embeddedAudioMissing,
                String videoDisplayName,
                boolean reconciledExistingVideo
        ) {
            this(
                    entryId, videoMediaAssetId, relativePath, originalFilename, sizeBytes, probe,
                    embeddedOriginalAudioTrack, packagingOutcome, packagingNotice, dubbedAudioTrack,
                    embeddedAudioMissing, videoDisplayName, reconciledExistingVideo, null, null, null
            );
        }
        public LocalFirstVideoIngestResult(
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
            this(
                    entryId,
                    videoMediaAssetId,
                    relativePath,
                    originalFilename,
                    sizeBytes,
                    probe,
                    embeddedOriginalAudioTrack,
                    packagingOutcome,
                    packagingNotice,
                    null,
                    false,
                    null,
                    false
            );
        }

        public LocalFirstVideoIngestResult(
                UUID entryId,
                UUID videoMediaAssetId,
                String relativePath,
                String originalFilename,
                long sizeBytes,
                LocalVideoProbeView probe,
                ScreenEntryAudioTrackDTO embeddedOriginalAudioTrack,
                HybridPackagingRequestOutcomeView packagingOutcome,
                String packagingNotice,
                ScreenEntryAudioTrackDTO dubbedAudioTrack,
                boolean embeddedAudioMissing,
                String videoDisplayName
        ) {
            this(
                    entryId,
                    videoMediaAssetId,
                    relativePath,
                    originalFilename,
                    sizeBytes,
                    probe,
                    embeddedOriginalAudioTrack,
                    packagingOutcome,
                    packagingNotice,
                    dubbedAudioTrack,
                    embeddedAudioMissing,
                    videoDisplayName,
                    false
            );
        }
    }

    public record AddDubbedLocalAudioCommand(
            UUID titleId,
            UUID entryId,
            String relativePath,
            String languageCode,
            String displayLabel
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
            String packagingNotice,
            boolean reconciledExisting
    ) {
        public LocalFirstAudioAttachResult(
                ScreenEntryAudioTrackDTO audioTrack,
                String relativePath,
                long sizeBytes,
                LocalAudioProbeView probe,
                HybridPackagingRequestOutcomeView packagingOutcome,
                String packagingNotice
        ) {
            this(audioTrack, relativePath, sizeBytes, probe, packagingOutcome, packagingNotice, false);
        }
    }
}
