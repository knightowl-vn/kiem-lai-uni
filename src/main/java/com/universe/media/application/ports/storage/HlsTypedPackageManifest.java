package com.universe.media.application.ports.storage;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.StorageKey;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Mode-aware immutable manifest of locally verified HLS artifacts ordered by upload stage:
 * Stage 1 (init + media segments) -> Stage 2 (media playlists) -> optional Stage 3 master.m3u8.
 * Audio-only rendition packages forbid Stage 3 master manifests; video-only and combined packages require one.
 */
public final class HlsTypedPackageManifest {

    public static final int MIN_AUDIO_ONLY_OBJECT_COUNT = 3;
    public static final int MIN_MASTER_PACKAGE_OBJECT_COUNT = 4;

    private final HlsTypedPackageIdentity identity;
    private final List<HlsTypedArtifactDescriptor> stage1BinaryArtifacts;
    private final List<HlsTypedArtifactDescriptor> stage2MediaPlaylists;
    private final HlsTypedArtifactDescriptor stage3MasterManifest;
    private final List<HlsTypedArtifactDescriptor> orderedArtifacts;
    private final ContentHash entryManifestSha256;
    private final long totalSizeBytes;
    private final int objectCount;
    private final String renditionsSummaryJson;

    public HlsTypedPackageManifest(
            HlsTypedPackageIdentity identity,
            List<HlsTypedArtifactDescriptor> artifacts,
            String renditionsSummaryJson
    ) {
        this.identity = Objects.requireNonNull(identity, "identity cannot be null.");
        Objects.requireNonNull(artifacts, "artifacts cannot be null.");
        HlsPackageMode mode = identity.packageMode();
        int minObjects = mode == HlsPackageMode.AUDIO_ONLY
                ? MIN_AUDIO_ONLY_OBJECT_COUNT
                : MIN_MASTER_PACKAGE_OBJECT_COUNT;
        if (artifacts.size() < minObjects) {
            throw new IllegalArgumentException(
                    "HLS package mode " + mode + " must contain at least " + minObjects
                            + " artifacts, got: " + artifacts.size()
            );
        }
        if (renditionsSummaryJson == null || renditionsSummaryJson.isBlank()) {
            throw new IllegalArgumentException("renditionsSummaryJson cannot be blank.");
        }
        this.renditionsSummaryJson = renditionsSummaryJson;

        List<HlsTypedArtifactDescriptor> s1 = new ArrayList<>();
        List<HlsTypedArtifactDescriptor> s2 = new ArrayList<>();
        HlsTypedArtifactDescriptor s3Master = null;

        Set<String> seenRelativePaths = new HashSet<>();
        Set<StorageKey> seenObjectKeys = new HashSet<>();
        long computedTotalBytes = 0L;

        for (HlsTypedArtifactDescriptor artifact : artifacts) {
            Objects.requireNonNull(artifact, "artifact entry cannot be null.");
            if (artifact.packageMode() != mode) {
                throw new IllegalArgumentException(
                        "Artifact packageMode " + artifact.packageMode() + " mismatches manifest mode " + mode
                );
            }
            HlsPackageKeyValidator.validateExactObjectKey(
                    mode,
                    identity.basePrefix(),
                    artifact.relativePath(),
                    artifact.objectKey()
            );
            if (!seenRelativePaths.add(artifact.relativePath())) {
                throw new IllegalArgumentException("Duplicate HLS artifact relative path: " + artifact.relativePath());
            }
            if (!seenObjectKeys.add(artifact.objectKey())) {
                throw new IllegalArgumentException("Duplicate HLS artifact objectKey: " + artifact.objectKey().value());
            }
            computedTotalBytes = Math.addExact(computedTotalBytes, artifact.sizeBytes());

            switch (artifact.uploadStage()) {
                case STAGE_1_INIT_AND_SEGMENTS -> s1.add(artifact);
                case STAGE_2_MEDIA_PLAYLISTS -> s2.add(artifact);
                case STAGE_3_MASTER_MANIFEST -> {
                    if (mode == HlsPackageMode.AUDIO_ONLY) {
                        throw new IllegalArgumentException("AUDIO_ONLY package must not contain STAGE_3 master manifest.");
                    }
                    if (s3Master != null) {
                        throw new IllegalArgumentException("Duplicate STAGE_3 master manifest entry.");
                    }
                    s3Master = artifact;
                }
            }
        }

        if (mode == HlsPackageMode.AUDIO_ONLY) {
            if (s1.size() < 2 || s2.size() != 1) {
                throw new IllegalArgumentException(
                        "Incomplete AUDIO_ONLY HLS stage structure: stage1=" + s1.size() + ", stage2=" + s2.size()
                );
            }
            if (!identity.entryManifestKey().equals(s2.get(0).objectKey())) {
                throw new IllegalArgumentException("Audio playlist key mismatch against package identity.");
            }
        } else {
            if (s1.size() < 2 || s2.isEmpty() || s3Master == null) {
                throw new IllegalArgumentException(
                        "Incomplete HLS stage structure: stage1=" + s1.size()
                                + ", stage2=" + s2.size() + ", hasMaster=" + (s3Master != null)
                );
            }
            if (!identity.entryManifestKey().equals(s3Master.objectKey())) {
                throw new IllegalArgumentException("Master manifest key mismatch against package identity.");
            }
        }

        s1.sort(Comparator.comparing(HlsTypedArtifactDescriptor::relativePath));
        s2.sort(Comparator.comparing(HlsTypedArtifactDescriptor::relativePath));

        List<HlsTypedArtifactDescriptor> combined = new ArrayList<>(s1.size() + s2.size() + (s3Master != null ? 1 : 0));
        combined.addAll(s1);
        combined.addAll(s2);
        if (s3Master != null) {
            combined.add(s3Master);
        }

        this.stage1BinaryArtifacts = List.copyOf(s1);
        this.stage2MediaPlaylists = List.copyOf(s2);
        this.stage3MasterManifest = s3Master;
        this.orderedArtifacts = List.copyOf(combined);
        this.entryManifestSha256 = s3Master != null ? s3Master.sha256() : s2.get(0).sha256();
        this.totalSizeBytes = computedTotalBytes;
        this.objectCount = combined.size();
    }

    public HlsTypedPackageIdentity identity() {
        return identity;
    }

    public List<HlsTypedArtifactDescriptor> stage1BinaryArtifacts() {
        return stage1BinaryArtifacts;
    }

    public List<HlsTypedArtifactDescriptor> stage2MediaPlaylists() {
        return stage2MediaPlaylists;
    }

    public Optional<HlsTypedArtifactDescriptor> stage3MasterManifest() {
        return Optional.ofNullable(stage3MasterManifest);
    }

    public List<HlsTypedArtifactDescriptor> orderedArtifacts() {
        return orderedArtifacts;
    }

    public ContentHash entryManifestSha256() {
        return entryManifestSha256;
    }

    public long totalSizeBytes() {
        return totalSizeBytes;
    }

    public int objectCount() {
        return objectCount;
    }

    public String renditionsSummaryJson() {
        return renditionsSummaryJson;
    }
}
