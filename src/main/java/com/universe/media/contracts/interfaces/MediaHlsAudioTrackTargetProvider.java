package com.universe.media.contracts.interfaces;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Consumer-neutral SPI implemented by consumer modules (e.g. Screen) to provide
 * authoritative audio track packaging targets associated with a source video asset.
 *
 * <p>Consumers supply logical access modes ({@code "PUBLIC"} or {@code "PRIVATE"}) and
 * scalar audio asset IDs only — never physical storage buckets, endpoints, or object prefixes.
 */
public interface MediaHlsAudioTrackTargetProvider {

    /**
     * Returns authoritative non-archived audio track packaging targets associated with
     * {@code videoMediaAssetId}.
     */
    List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID videoMediaAssetId);

    /**
     * Job-aware audio track target discovery supporting both live entries and candidate-owned
     * staged replacements without ever falling through when a candidate is terminal.
     */
    default List<AudioTrackPackagingTarget> findAudioTrackTargetsForJob(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag
    ) {
        return findAudioTrackTargetsForVideoAsset(videoMediaAssetId);
    }

    /**
     * Authoritative locking fence executed inside Media claim/publish/complete transactions
     * strictly AFTER T1 {@code media_assets} and T2 {@code media_video_packaging_jobs} locks
     * (Global Lock Order: {@code T1 -> T2 -> T5 -> T6 -> T7}).
     */
    default CandidatePackagingFenceAssessment assessPackagingJobFence(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag
    ) {
        return CandidatePackagingFenceAssessment.notCandidate();
    }

    /**
     * Authoritative locking reference assessment executed inside a Media publication transaction
     * after parent {@code MediaAsset FOR UPDATE} locks are held (Global Lock Order:
     * {@code MediaAsset -> Job -> CandidateReplacement -> Consumer track rows}).
     */
    default AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
            UUID videoMediaAssetId,
            UUID audioMediaAssetId,
            String accessMode
    ) {
        if (videoMediaAssetId == null || audioMediaAssetId == null || accessMode == null || accessMode.isBlank()) {
            return AudioTrackReferenceAssessment.ambiguous();
        }
        String normalized = normalizeAccessMode(accessMode);
        boolean eligible = findAudioTrackTargetsForVideoAsset(videoMediaAssetId).stream()
                .anyMatch(t -> t != null
                        && audioMediaAssetId.equals(t.audioMediaAssetId())
                        && normalized.equals(t.accessMode()));
        return new AudioTrackReferenceAssessment(eligible, false, false);
    }

    /**
     * Job-aware locking reference assessment supporting both candidate-owned and live-entry audio tracks.
     */
    default AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
            UUID videoMediaAssetId,
            UUID jobId,
            String videoClientTag,
            UUID audioMediaAssetId,
            String accessMode
    ) {
        return assessAudioTrackReferencesForPublication(videoMediaAssetId, audioMediaAssetId, accessMode);
    }

    /**
     * Post-commit callback notifying consumer modules of a candidate-owned Hybrid job outcome
     * (promotion to {@code READY_FOR_CUTOVER} with truthful optional dub status, or permanent failure).
     */
    default void onHybridJobPackagingOutcome(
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
        // default no-op for consumers without staged replacement workflows
    }

    static String normalizeAccessMode(String accessMode) {
        if (accessMode == null || accessMode.isBlank()) {
            throw new IllegalArgumentException("accessMode cannot be blank.");
        }
        String normalized = accessMode.trim().toUpperCase(Locale.ROOT);
        if (!"PUBLIC".equals(normalized) && !"PRIVATE".equals(normalized)) {
            throw new IllegalArgumentException("Unsupported logical accessMode: " + accessMode);
        }
        return normalized;
    }

    record CandidatePackagingFenceAssessment(
            boolean candidateOwned,
            boolean allowExecution,
            boolean deferWithoutCancelling,
            String reason
    ) {
        public static CandidatePackagingFenceAssessment notCandidate() {
            return new CandidatePackagingFenceAssessment(false, true, false, null);
        }

        public static CandidatePackagingFenceAssessment allowCandidate() {
            return new CandidatePackagingFenceAssessment(true, true, false, null);
        }

        public static CandidatePackagingFenceAssessment deferCandidate(String reason) {
            return new CandidatePackagingFenceAssessment(true, false, true, reason);
        }

        public static CandidatePackagingFenceAssessment rejectTerminalCandidate(String reason) {
            return new CandidatePackagingFenceAssessment(true, false, false, reason);
        }
    }

    record AudioTrackReferenceAssessment(
            boolean targetVideoEligible,
            boolean referencedByOtherActiveVideoTarget,
            boolean ambiguousOrUnattachedReference
    ) {
        public static AudioTrackReferenceAssessment ambiguous() {
            return new AudioTrackReferenceAssessment(false, false, true);
        }

        public boolean isSafeToSupersedePriorTarget() {
            return targetVideoEligible
                    && !referencedByOtherActiveVideoTarget
                    && !ambiguousOrUnattachedReference;
        }
    }

    record AudioTrackPackagingTarget(
            UUID audioMediaAssetId,
            String accessMode,
            boolean optional
    ) {
        public AudioTrackPackagingTarget(UUID audioMediaAssetId, String accessMode) {
            this(audioMediaAssetId, accessMode, false);
        }

        public AudioTrackPackagingTarget {
            Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
            accessMode = normalizeAccessMode(accessMode);
        }
    }
}
