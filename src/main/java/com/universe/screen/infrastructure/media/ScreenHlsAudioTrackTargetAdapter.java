package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryVideoBinding;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Screen-owned adapter implementing {@link MediaHlsAudioTrackTargetProvider}.
 *
 * <p>Supports both ordinary live-entry audio track discovery and candidate-owned staged
 * replacement discovery/fencing across active AND terminal states (CP04-B B5), preserving
 * strict Global Lock Order ({@code T1 MediaAsset -> T2 Job -> T5 Replacement -> T6 AudioTrack -> T7 Package}).
 */
@Component
public class ScreenHlsAudioTrackTargetAdapter implements MediaHlsAudioTrackTargetProvider {

    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ObjectProvider<ManageScreenEntryVideoReplacementUseCase> replacementUseCaseProvider;
    private final boolean stagedReplacementEnabled;

    public ScreenHlsAudioTrackTargetAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository
    ) {
        this(entryRepository, audioTrackRepository, null, null, false);
    }

    @Autowired
    public ScreenHlsAudioTrackTargetAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            @Autowired(required = false) ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ObjectProvider<ManageScreenEntryVideoReplacementUseCase> replacementUseCaseProvider,
            @Value("${media.hls.local-first.staged-replacement.enabled:false}") boolean stagedReplacementEnabled
    ) {
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(
                audioTrackRepository, "ScreenEntryAudioTrackRepositoryPort cannot be null."
        );
        this.replacementRepository = replacementRepository;
        this.replacementUseCaseProvider = replacementUseCaseProvider;
        this.stagedReplacementEnabled = stagedReplacementEnabled;
    }

    public ScreenHlsAudioTrackTargetAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            boolean stagedReplacementEnabled
    ) {
        this(entryRepository, audioTrackRepository, replacementRepository, null, stagedReplacementEnabled);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID videoMediaAssetId) {
        return findAudioTrackTargetsForJob(videoMediaAssetId, null, null);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AudioTrackPackagingTarget> findAudioTrackTargetsForJob(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag
    ) {
        if (videoMediaAssetId == null) {
            return List.of();
        }

        // B5: Unconditional candidate recognition across active AND terminal states.
        // Never falls through to ordinary live-entry processing when a candidate job is terminal or disabled!
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> replOpt =
                    replacementRepository.findByCandidateVideoMediaAssetId(videoMediaAssetId);
            if (replOpt.isPresent()) {
                ScreenEntryVideoReplacement repl = replOpt.get();
                // Legitimate post-cutover live packaging creates a NEW jobId != historical replacement.packagingJobId
                boolean isPostCutoverLiveJob = repl.getStatus() == ScreenVideoReplacementStatus.CUTOVER_COMMITTED
                        && (jobId == null || !jobId.equals(repl.getPackagingJobId()));
                if (!isPostCutoverLiveJob) {
                    if (!stagedReplacementEnabled
                            || repl.getStatus() != ScreenVideoReplacementStatus.PACKAGING
                            || (jobId != null && !jobId.equals(repl.getPackagingJobId()))) {
                        return List.of();
                    }
                    List<AudioTrackPackagingTarget> candidateTargets = new ArrayList<>();
                    candidateTargets.add(new AudioTrackPackagingTarget(
                            repl.getCandidateOriginalAudioMediaAssetId(),
                            "PUBLIC",
                            false
                    ));
                    if (repl.hasOptionalDub()) {
                        candidateTargets.add(new AudioTrackPackagingTarget(
                                repl.getCandidateDubbedAudioMediaAssetId(),
                                "PRIVATE",
                                true
                        ));
                    }
                    return List.copyOf(candidateTargets);
                }
            } else if (isReplacementClientTag(videoClientTag)) {
                return List.of();
            }
        } else if (isReplacementClientTag(videoClientTag)) {
            return List.of();
        }

        List<UUID> entryIds = entryRepository.findEntryIdsByVideoMediaAssetId(videoMediaAssetId);
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryIdIn(entryIds);
        if (tracks == null || tracks.isEmpty()) {
            return List.of();
        }
        Map<String, AudioTrackPackagingTarget> deduplicated = new LinkedHashMap<>();
        for (ScreenEntryAudioTrack track : tracks) {
            if (track == null || track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
                continue;
            }
            String mode = track.getAccessMode().name();
            String key = track.getAudioMediaAssetId() + ":" + mode;
            deduplicated.putIfAbsent(
                    key,
                    new AudioTrackPackagingTarget(track.getAudioMediaAssetId(), mode, false)
            );
        }
        return List.copyOf(deduplicated.values());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public CandidatePackagingFenceAssessment assessPackagingJobFence(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag
    ) {
        if (videoMediaAssetId == null) {
            return CandidatePackagingFenceAssessment.notCandidate();
        }
        if (replacementRepository == null) {
            if (isReplacementClientTag(videoClientTag)) {
                return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                        "Candidate replacement repository unavailable for replacement-tagged video [" + videoMediaAssetId + "]."
                );
            }
            return CandidatePackagingFenceAssessment.notCandidate();
        }

        // T5 lock strictly AFTER caller's T1 MediaAsset and T2 Job locks
        Optional<ScreenEntryVideoReplacement> replOpt =
                replacementRepository.findByCandidateVideoMediaAssetIdForUpdate(videoMediaAssetId);
        if (replOpt.isEmpty()) {
            if (isReplacementClientTag(videoClientTag)) {
                return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                        "Replacement-tagged video [" + videoMediaAssetId + "] has no owning replacement record."
                );
            }
            return CandidatePackagingFenceAssessment.notCandidate();
        }

        ScreenEntryVideoReplacement repl = replOpt.get();

        // B5.1: Post-cutover legitimate live-media packaging uses a NEW jobId != repl.packagingJobId
        // (including null during request admission for a fresh post-cutover live job).
        if (repl.getStatus() == ScreenVideoReplacementStatus.CUTOVER_COMMITTED) {
            if (jobId == null || !jobId.equals(repl.getPackagingJobId())) {
                return CandidatePackagingFenceAssessment.notCandidate();
            }
            return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                    "Candidate replacement [" + repl.getId() + "] already CUTOVER_COMMITTED; stale job [" + jobId + "] fenced."
            );
        }

        if (repl.getStatus().isTerminal()) {
            return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                    "Candidate replacement [" + repl.getId() + "] is terminal (" + repl.getStatus() + ")."
            );
        }

        if (jobId == null || !jobId.equals(repl.getPackagingJobId())) {
            return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                    "Job [" + jobId + "] does not match authoritative packagingJobId [" + repl.getPackagingJobId()
                            + "] of replacement [" + repl.getId() + "]."
            );
        }

        if (!stagedReplacementEnabled) {
            return CandidatePackagingFenceAssessment.deferCandidate(
                    "Staged replacement feature disabled (media.hls.local-first.staged-replacement.enabled=false)."
            );
        }

        if (repl.getStatus() != ScreenVideoReplacementStatus.PACKAGING) {
            return CandidatePackagingFenceAssessment.rejectTerminalCandidate(
                    "Candidate replacement [" + repl.getId() + "] is not in PACKAGING state (actual=" + repl.getStatus() + ")."
            );
        }

        return CandidatePackagingFenceAssessment.allowCandidate();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
            UUID videoMediaAssetId,
            UUID audioMediaAssetId,
            String accessMode
    ) {
        return assessAudioTrackReferencesForPublication(videoMediaAssetId, null, null, audioMediaAssetId, accessMode);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag,
            UUID audioMediaAssetId,
            String accessMode
    ) {
        if (videoMediaAssetId == null || audioMediaAssetId == null) {
            return AudioTrackReferenceAssessment.ambiguous();
        }
        String normalizedMode = MediaHlsAudioTrackTargetProvider.normalizeAccessMode(accessMode);

        // STEP 1 (T5): Lock candidate replacement FIRST (strict T1 -> T2 -> T5 -> T6 order)
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> replOpt =
                    replacementRepository.findByCandidateAudioMediaAssetIdForUpdate(audioMediaAssetId);
            if (replOpt.isPresent()) {
                ScreenEntryVideoReplacement repl = replOpt.get();
                boolean isPostCutoverLiveJob = repl.getStatus() == ScreenVideoReplacementStatus.CUTOVER_COMMITTED
                        && (jobId == null || !jobId.equals(repl.getPackagingJobId()));
                if (!isPostCutoverLiveJob) {
                    if (!stagedReplacementEnabled
                            || repl.getStatus() != ScreenVideoReplacementStatus.PACKAGING
                            || !videoMediaAssetId.equals(repl.getCandidateVideoMediaAssetId())
                            || (jobId != null && !jobId.equals(repl.getPackagingJobId()))) {
                        return new AudioTrackReferenceAssessment(false, false, false);
                    }
                    boolean matchesOrig = audioMediaAssetId.equals(repl.getCandidateOriginalAudioMediaAssetId())
                            && "PUBLIC".equals(normalizedMode);
                    boolean matchesDub = repl.hasOptionalDub()
                            && audioMediaAssetId.equals(repl.getCandidateDubbedAudioMediaAssetId())
                            && "PRIVATE".equals(normalizedMode);
                    return new AudioTrackReferenceAssessment(matchesOrig || matchesDub, false, false);
                }
            }
        }

        // STEP 2 (T6): Lock live ScreenEntryAudioTrack rows in id ASC order via IDX-01
        List<ScreenEntryAudioTrack> lockedTracks =
                audioTrackRepository.findByAudioMediaAssetIdOrderByIdAscForUpdate(audioMediaAssetId);
        if (lockedTracks == null || lockedTracks.isEmpty()) {
            return new AudioTrackReferenceAssessment(false, false, false);
        }

        List<ScreenEntryAudioTrack> activeMatchingTracks = lockedTracks.stream()
                .filter(t -> t != null
                        && t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED
                        && normalizedMode.equals(t.getAccessMode().name()))
                .toList();
        if (activeMatchingTracks.isEmpty()) {
            return new AudioTrackReferenceAssessment(false, false, false);
        }

        Set<UUID> entryIds = new LinkedHashSet<>();
        for (ScreenEntryAudioTrack track : activeMatchingTracks) {
            entryIds.add(track.getScreenEntryId());
        }

        Map<UUID, UUID> entryToVideo = new HashMap<>();
        List<EntryVideoBinding> bindings = entryRepository.findEntryVideoBindingsByEntryIds(entryIds);
        if (bindings != null) {
            for (EntryVideoBinding binding : bindings) {
                if (binding != null) {
                    entryToVideo.put(binding.entryId(), binding.videoMediaAssetId());
                }
            }
        }

        boolean targetVideoEligible = false;
        boolean referencedByOtherActiveVideoTarget = false;
        boolean ambiguousOrUnattachedReference = false;

        for (ScreenEntryAudioTrack track : activeMatchingTracks) {
            UUID boundVideoId = entryToVideo.get(track.getScreenEntryId());
            if (boundVideoId == null) {
                ambiguousOrUnattachedReference = true;
            } else if (videoMediaAssetId.equals(boundVideoId)) {
                targetVideoEligible = true;
            } else {
                referencedByOtherActiveVideoTarget = true;
            }
        }

        return new AudioTrackReferenceAssessment(
                targetVideoEligible,
                referencedByOtherActiveVideoTarget,
                ambiguousOrUnattachedReference
        );
    }

    @Override
    public void onHybridJobPackagingOutcome(
            UUID videoMediaAssetId,
            UUID jobId,
            boolean videoAndRequiredAudioReady,
            boolean hasOptionalDub,
            boolean optionalDubReady,
            String optionalDubFailureReason,
            boolean jobPermanentlyFailed,
            String failureCode,
            String failureReason
    ) {
        ManageScreenEntryVideoReplacementUseCase useCase = replacementUseCaseProvider != null
                ? replacementUseCaseProvider.getIfAvailable()
                : null;
        if (useCase == null) {
            return;
        }
        useCase.handleWorkerPackagingOutcome(
                videoMediaAssetId,
                jobId,
                videoAndRequiredAudioReady,
                hasOptionalDub,
                optionalDubReady,
                optionalDubFailureReason,
                jobPermanentlyFailed,
                failureCode,
                failureReason
        );
    }

    private static boolean isReplacementClientTag(String clientTag) {
        return clientTag != null && (clientTag.startsWith(ScreenLocalFirstSourceAdapter.REPL_VIDEO_CLIENT_TAG_PREFIX)
                || clientTag.startsWith(ScreenLocalFirstSourceAdapter.REPL_AUDIO_CLIENT_TAG_PREFIX)
                || clientTag.startsWith(ScreenLocalFirstSourceAdapter.REPL_DUB_CLIENT_TAG_PREFIX));
    }
}
