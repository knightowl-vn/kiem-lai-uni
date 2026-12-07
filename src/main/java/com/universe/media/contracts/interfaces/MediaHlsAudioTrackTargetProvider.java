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
     * Authoritative locking reference assessment executed inside a Media publication transaction
     * after parent {@code MediaAsset FOR UPDATE} locks are held (Global Lock Order:
     * {@code MediaAsset -> Consumer track rows}).
     *
     * <p>Determines whether {@code audioMediaAssetId} is still eligible for {@code videoMediaAssetId}
     * at {@code accessMode}, and whether any other active video target (or ambiguous/unattached track)
     * also depends on {@code (audioMediaAssetId, accessMode)}.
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
            String accessMode
    ) {
        public AudioTrackPackagingTarget {
            Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
            accessMode = normalizeAccessMode(accessMode);
        }
    }
}
