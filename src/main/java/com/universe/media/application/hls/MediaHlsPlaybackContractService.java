package com.universe.media.application.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.hls.HlsMasterManifestComposer.AudioRendition;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Media-owned implementation of {@link MediaHlsPlaybackContract} enforcing:
 * <ul>
 *     <li>Explicit source-version pinning ({@code >= 1}) for both video and audio packages.</li>
 *     <li>Exact package identity compatibility: every selected {@code AUDIO_ONLY} package MUST have
 *     {@code targetVideoPackageId} equal to the pinned READY {@code VIDEO_ONLY} package UUID.</li>
 *     <li>Fail-closed revocation synchronization gate: private tracks are omitted from manifests and
 *     private tokens are refused whenever track/entry KV revocation floors are uninitialized or lagging.</li>
 * </ul>
 */
@Service
public class MediaHlsPlaybackContractService implements MediaHlsPlaybackContract {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final HybridHlsPlaybackProperties properties;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final HlsPlaybackTokenService tokenService;
    private final HlsMasterManifestComposer manifestComposer;

    public MediaHlsPlaybackContractService(
            HybridHlsPlaybackProperties properties,
            MediaHlsTrackPackagePort trackPackagePort,
            HlsPlaybackTokenService tokenService
    ) {
        this.properties = Objects.requireNonNull(properties, "properties cannot be null.");
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService cannot be null.");
        this.manifestComposer = new HlsMasterManifestComposer();
    }

    @Override
    public boolean isHybridPlaybackEnabled() {
        return properties.isEnabled();
    }

    @Override
    @Transactional(readOnly = true)
    public boolean evaluatePlaybackReadiness(PlaybackReadinessQuery query) {
        Objects.requireNonNull(query, "query cannot be null.");
        if (!properties.isEnabled()) {
            return false;
        }
        String publicCdnBase = properties.getPublicCdnBaseUrl();
        if (publicCdnBase == null || publicCdnBase.isBlank()) {
            return false;
        }
        Optional<TrackPackageRecord> videoPkgOpt = resolvePinnedReadyVideoPackage(
                query.videoMediaAssetId(),
                query.videoSourceVersionNumber()
        );
        if (videoPkgOpt.isEmpty()) {
            return false;
        }
        TrackPackageRecord videoPkg = videoPkgOpt.get();
        if (parseVideoVariants(videoPkg.renditionsJson(), videoPkg.basePrefix(), videoPkg.encodingProfile(), 0L).isEmpty()
                || query.audioTracks() == null) {
            return false;
        }
        for (AudioTrackPlaybackInput track : query.audioTracks()) {
            if (resolveCompatibleReadyAudioPackage(videoPkg, track, query.entryId()).isPresent()) {
                return true;
            }
        }
        return false;
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> evaluateBatchPublicPlaybackReadiness(List<PlaybackReadinessQuery> queries) {
        if (queries == null || queries.isEmpty() || !properties.isEnabled()) {
            return Set.of();
        }
        String publicCdnBase = properties.getPublicCdnBaseUrl();
        if (publicCdnBase == null || publicCdnBase.isBlank()) {
            return Set.of();
        }
        if (!(trackPackagePort instanceof MediaHlsTrackPackageBatchReadPort batchReadPort)) {
            return MediaHlsPlaybackContract.super.evaluateBatchPublicPlaybackReadiness(queries);
        }

        Set<UUID> videoAssetIds = new LinkedHashSet<>();
        for (PlaybackReadinessQuery q : queries) {
            if (q != null && q.entryId() != null && q.videoMediaAssetId() != null
                    && q.videoSourceVersionNumber() >= 1 && q.audioTracks() != null && !q.audioTracks().isEmpty()) {
                videoAssetIds.add(q.videoMediaAssetId());
            }
        }
        if (videoAssetIds.isEmpty()) {
            return Set.of();
        }

        // 1 SQL: All READY VIDEO_ONLY PUBLIC_HLS packages for candidate videos (omitting artifacts_manifest_json)
        List<TrackPackageRecord> videoPkgs = batchReadPort.findReadyPackagesByAssetIds(
                videoAssetIds,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        // Key by (assetId, sourceVersionNumber) preserving first deterministic winner (readyAt DESC, id ASC)
        Map<AssetVersionKey, TrackPackageRecord> readyVideoByKey = new HashMap<>();
        for (TrackPackageRecord rec : videoPkgs) {
            if (isCanonicalPlayableVideoPackage(rec)) {
                readyVideoByKey.putIfAbsent(new AssetVersionKey(rec.assetId(), rec.sourceVersionNumber()), rec);
            }
        }
        if (readyVideoByKey.isEmpty()) {
            return Set.of();
        }

        Map<UUID, TrackPackageRecord> matchedVideoByEntry = new HashMap<>();
        Set<UUID> candidatePublicAudioAssetIds = new LinkedHashSet<>();
        for (PlaybackReadinessQuery q : queries) {
            if (q == null || q.entryId() == null || q.videoMediaAssetId() == null
                    || q.videoSourceVersionNumber() < 1 || q.audioTracks() == null) {
                continue;
            }
            TrackPackageRecord videoPkg = readyVideoByKey.get(
                    new AssetVersionKey(q.videoMediaAssetId(), q.videoSourceVersionNumber())
            );
            if (videoPkg == null
                    || parseVideoVariants(videoPkg.renditionsJson(), videoPkg.basePrefix(), videoPkg.encodingProfile(), 0L).isEmpty()) {
                continue;
            }
            boolean hasPublicAudioCandidate = false;
            for (AudioTrackPlaybackInput track : q.audioTracks()) {
                if (track != null && !track.entitledPrivate()
                        && track.audioMediaAssetId() != null && track.audioSourceVersionNumber() >= 1) {
                    candidatePublicAudioAssetIds.add(track.audioMediaAssetId());
                    hasPublicAudioCandidate = true;
                }
            }
            if (hasPublicAudioCandidate) {
                matchedVideoByEntry.put(q.entryId(), videoPkg);
            }
        }
        if (matchedVideoByEntry.isEmpty() || candidatePublicAudioAssetIds.isEmpty()) {
            return Set.of();
        }

        // 1 SQL: All READY AUDIO_ONLY PUBLIC_HLS packages for candidate public audio tracks (omitting artifacts_manifest_json)
        List<TrackPackageRecord> audioPkgs = batchReadPort.findReadyPackagesByAssetIds(
                candidatePublicAudioAssetIds,
                HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        Map<AssetVersionKey, List<TrackPackageRecord>> readyAudioByKey = new HashMap<>();
        for (TrackPackageRecord rec : audioPkgs) {
            if (rec != null
                    && "READY".equals(rec.status())
                    && rec.packageMode() == HlsPackageMode.AUDIO_ONLY
                    && rec.destination() == HlsStorageDestination.PUBLIC_HLS
                    && rec.assetId() != null
                    && rec.sourceVersionNumber() >= 1) {
                readyAudioByKey
                        .computeIfAbsent(new AssetVersionKey(rec.assetId(), rec.sourceVersionNumber()), k -> new ArrayList<>())
                        .add(rec);
            }
        }

        Set<UUID> readyEntryIds = new LinkedHashSet<>();
        for (PlaybackReadinessQuery q : queries) {
            if (q == null || q.entryId() == null || q.audioTracks() == null) {
                continue;
            }
            TrackPackageRecord videoPkg = matchedVideoByEntry.get(q.entryId());
            if (videoPkg == null) {
                continue;
            }
            for (AudioTrackPlaybackInput track : q.audioTracks()) {
                if (track == null || track.entitledPrivate()
                        || track.audioMediaAssetId() == null || track.audioSourceVersionNumber() < 1) {
                    continue;
                }
                List<TrackPackageRecord> matchingAudioPkgs = readyAudioByKey.get(
                        new AssetVersionKey(track.audioMediaAssetId(), track.audioSourceVersionNumber())
                );
                if (matchingAudioPkgs != null) {
                    // Preserve exact single-entry semantics: inspect the deterministic latest READY winner
                    // for (audioAssetId, audioSourceVersionNumber, AUDIO_ONLY, PUBLIC_HLS).
                    TrackPackageRecord latestAudioPkg = matchingAudioPkgs.get(0);
                    if (isValidCompatibleAudioPackage(videoPkg, latestAudioPkg, track.audioSourceVersionNumber())) {
                        readyEntryIds.add(q.entryId());
                        break;
                    }
                }
            }
        }
        return readyEntryIds;
    }

    private record AssetVersionKey(UUID assetId, int versionNumber) {
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> composeAuthorizedMasterPlaylist(MasterPlaylistCompositionRequest request) {
        Objects.requireNonNull(request, "request cannot be null.");
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        String publicCdnBase = properties.getPublicCdnBaseUrl();
        if (publicCdnBase == null || publicCdnBase.isBlank()) {
            return Optional.empty();
        }

        Optional<TrackPackageRecord> videoPkgOpt = resolvePinnedReadyVideoPackage(
                request.videoMediaAssetId(),
                request.videoSourceVersionNumber()
        );
        if (videoPkgOpt.isEmpty()) {
            return Optional.empty();
        }
        TrackPackageRecord videoPkg = videoPkgOpt.get();
        Instant now = request.now() != null ? request.now() : Instant.now();
        List<AudioRendition> renditions = new ArrayList<>();
        long maxSharedAudioBitrateBps = 0L;
        long maxSharedAudioAvgBitrateBps = 0L;
        if (request.audioTracks() != null) {
            for (AudioTrackPlaybackInput track : request.audioTracks()) {
                Optional<TrackPackageRecord> audioPkgOpt = resolveCompatibleReadyAudioPackage(
                        videoPkg, track, request.entryId()
                );
                if (audioPkgOpt.isEmpty()) {
                    continue;
                }
                TrackPackageRecord audioPkg = audioPkgOpt.get();
                maxSharedAudioBitrateBps = Math.max(maxSharedAudioBitrateBps, extractPeakAudioBitrateBps(audioPkg.renditionsJson()));
                maxSharedAudioAvgBitrateBps = Math.max(maxSharedAudioAvgBitrateBps, extractAverageAudioBitrateBps(audioPkg.renditionsJson()));
                if (track.entitledPrivate()) {
                    var issued = tokenService.issuePrivateAudioToken(
                            request.viewerUserId(),
                            request.entryId(),
                            track.trackId(),
                            track.audioMediaAssetId(),
                            audioPkg.basePrefix(),
                            track.revocationEpoch(),
                            now
                    );
                    renditions.add(new AudioRendition(
                            HlsStorageDestination.PRIVATE_HLS,
                            track.languageCode(),
                            track.displayLabel(),
                            false,
                            false,
                            issued.workerPlaylistUrl()
                    ));
                } else {
                    String publicAudioUri = publicCdnBase + "/" + audioPkg.entryManifestKey();
                    renditions.add(new AudioRendition(
                            HlsStorageDestination.PUBLIC_HLS,
                            track.languageCode(),
                            track.displayLabel(),
                            track.isDefault(),
                            true,
                            publicAudioUri
                    ));
                }
            }
        }
        if (renditions.isEmpty()) {
            return Optional.empty();
        }
        List<VideoVariant> videoVariants = parseVideoVariants(
                videoPkg.renditionsJson(),
                videoPkg.basePrefix(),
                videoPkg.encodingProfile(),
                maxSharedAudioBitrateBps,
                maxSharedAudioAvgBitrateBps
        );
        if (videoVariants.isEmpty()) {
            return Optional.empty();
        }

        return Optional.of(manifestComposer.composeAuthorizedDynamicMaster(
                publicCdnBase,
                videoPkg.basePrefix(),
                videoVariants,
                renditions
        ));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<IssuedAudioTokenDTO> issuePrivateAudioToken(AudioTokenIssueRequest request) {
        Objects.requireNonNull(request, "request cannot be null.");
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        if (request.videoMediaAssetId() == null || request.videoSourceVersionNumber() < 1
                || request.audioSourceVersionNumber() < 1 || request.revocationEpoch() < 1) {
            return Optional.empty();
        }
        Optional<TrackPackageRecord> videoPkgOpt = resolvePinnedReadyVideoPackage(
                request.videoMediaAssetId(),
                request.videoSourceVersionNumber()
        );
        if (videoPkgOpt.isEmpty()) {
            return Optional.empty();
        }
        TrackPackageRecord videoPkg = videoPkgOpt.get();

        // Fail closed if revocation state is not yet synchronized to Worker KV
        if (!trackPackagePort.areTrackAndEntryRevocationsSynchronized(
                request.trackId(),
                request.entryId(),
                request.revocationEpoch()
        )) {
            return Optional.empty();
        }

        Optional<TrackPackageRecord> audioPkgOpt = trackPackagePort.findReadyPackage(
                request.audioMediaAssetId(),
                request.audioSourceVersionNumber(),
                HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PRIVATE_HLS
        );
        if (audioPkgOpt.isEmpty()) {
            return Optional.empty();
        }
        TrackPackageRecord audioPkg = audioPkgOpt.get();
        if (!isValidCompatibleAudioPackage(videoPkg, audioPkg, request.audioSourceVersionNumber())) {
            return Optional.empty();
        }

        Instant now = request.now() != null ? request.now() : Instant.now();
        var issued = tokenService.issuePrivateAudioToken(
                request.viewerUserId(),
                request.entryId(),
                request.trackId(),
                request.audioMediaAssetId(),
                audioPkg.basePrefix(),
                request.revocationEpoch(),
                now
        );
        return Optional.of(new IssuedAudioTokenDTO(
                request.trackId(),
                issued.keyId(),
                issued.expiresAt(),
                issued.workerPlaylistUrl()
        ));
    }

    private Optional<TrackPackageRecord> resolvePinnedReadyVideoPackage(UUID videoAssetId, int videoSourceVersionNumber) {
        if (videoAssetId == null || videoSourceVersionNumber < 1) {
            return Optional.empty();
        }
        Optional<TrackPackageRecord> opt = trackPackagePort.findReadyPackage(
                videoAssetId,
                videoSourceVersionNumber,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        TrackPackageRecord rec = opt.get();
        if (!isCanonicalPlayableVideoPackage(rec) || rec.sourceVersionNumber() != videoSourceVersionNumber) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    private static boolean isCanonicalPlayableVideoPackage(TrackPackageRecord rec) {
        return rec != null
                && "READY".equals(rec.status())
                && rec.packageMode() == HlsPackageMode.VIDEO_ONLY
                && rec.destination() == HlsStorageDestination.PUBLIC_HLS
                && rec.assetId() != null
                && rec.sourceVersionNumber() >= 1
                && rec.effectiveStorageLayout() == HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS
                && rec.basePrefix() != null
                && rec.basePrefix().startsWith("hls/");
    }

    private Optional<TrackPackageRecord> resolveCompatibleReadyAudioPackage(
            TrackPackageRecord videoPkg,
            AudioTrackPlaybackInput track,
            UUID entryId
    ) {
        if (track == null || track.audioMediaAssetId() == null || track.audioSourceVersionNumber() < 1) {
            return Optional.empty();
        }
        HlsStorageDestination lookupDest = track.entitledPrivate()
                ? HlsStorageDestination.PRIVATE_HLS
                : HlsStorageDestination.PUBLIC_HLS;
        if (track.entitledPrivate() && !trackPackagePort.areTrackAndEntryRevocationsSynchronized(
                track.trackId(),
                entryId,
                track.revocationEpoch()
        )) {
            return Optional.empty();
        }
        Optional<TrackPackageRecord> audioPkgOpt = trackPackagePort.findReadyPackage(
                track.audioMediaAssetId(),
                track.audioSourceVersionNumber(),
                HlsPackageMode.AUDIO_ONLY,
                lookupDest
        );
        if (audioPkgOpt.isEmpty()) {
            return Optional.empty();
        }
        TrackPackageRecord audioPkg = audioPkgOpt.get();
        if (!isValidCompatibleAudioPackage(videoPkg, audioPkg, track.audioSourceVersionNumber())) {
            return Optional.empty();
        }
        return Optional.of(audioPkg);
    }

    private static boolean isValidCompatibleAudioPackage(
            TrackPackageRecord videoPkg,
            TrackPackageRecord audioPkg,
            int expectedAudioVersionNumber
    ) {
        return "READY".equals(audioPkg.status())
                && audioPkg.packageMode() == HlsPackageMode.AUDIO_ONLY
                && audioPkg.sourceVersionNumber() == expectedAudioVersionNumber
                && audioPkg.targetVideoPackageId() != null
                && videoPkg.id().equals(audioPkg.targetVideoPackageId());
    }

    static List<VideoVariant> parseVideoVariants(String renditionsJson) {
        return parseVideoVariants(renditionsJson, null, null, 0L);
    }

    static List<VideoVariant> parseVideoVariants(String renditionsJson, String videoBasePrefix) {
        return parseVideoVariants(renditionsJson, videoBasePrefix, null, 0L);
    }

    static final double LEGACY_AUDIO_PEAK_HEADROOM_MULTIPLIER = 1.15;
    static final long DEFAULT_CONSERVATIVE_AUDIO_PEAK_BPS =
            (long) Math.ceil(128_000.0 * LEGACY_AUDIO_PEAK_HEADROOM_MULTIPLIER);

    static List<VideoVariant> parseVideoVariants(
            String renditionsJson,
            String videoBasePrefix,
            String encodingProfileId,
            long sharedAudioBitrateBps
    ) {
        return parseVideoVariants(renditionsJson, videoBasePrefix, encodingProfileId, sharedAudioBitrateBps, 0L);
    }

    static List<VideoVariant> parseVideoVariants(
            String renditionsJson,
            String videoBasePrefix,
            String encodingProfileId,
            long sharedAudioPeakBitrateBps,
            long sharedAudioAvgBitrateBps
    ) {
        if (renditionsJson == null || renditionsJson.isBlank()) {
            return List.of();
        }
        boolean compactPrefix = videoBasePrefix != null && videoBasePrefix.startsWith("hls/v/");
        boolean strictProfile = HlsEncodingProfile.EFFICIENT_H264_V1.id().equals(encodingProfileId);
        try {
            JsonNode root = OBJECT_MAPPER.readTree(renditionsJson);
            if (!strictProfile && root.isObject()) {
                String jsonProfile = textOrNull(root, "profile");
                strictProfile = HlsEncodingProfile.EFFICIENT_H264_V1.id().equals(jsonProfile);
            }
            boolean hasVerifiedProfileEnvelope = root.isObject() && textOrNull(root, "profile") != null;
            JsonNode arrayNode = root.isArray() ? root : root.path("video");
            if (!arrayNode.isArray()) {
                return List.of();
            }
            List<VideoVariant> variants = new ArrayList<>();
            for (JsonNode item : arrayNode) {
                String label = textOrNull(item, "tier");
                if (label == null) {
                    label = textOrNull(item, "label");
                }
                String variantBasePrefix = textOrNull(item, "renditionPrefix");
                if (variantBasePrefix != null) {
                    // Fail closed: reject arbitrary URLs, traversal, or non-canonical prefixes in persisted metadata
                    if (!HlsPackageKeyValidator.isSharedRenditionPrefix(variantBasePrefix)) {
                        return List.of();
                    }
                    HlsPackageKeyValidator.parseAndValidateRenditionPrefix(StorageKey.of(variantBasePrefix));
                }
                String rel = textOrNull(item, "playlist");
                if (variantBasePrefix != null) {
                    if (rel == null) {
                        rel = "playlist.m3u8";
                    } else if (!"playlist.m3u8".equals(rel)) {
                        return List.of();
                    }
                } else if (rel == null && label != null) {
                    rel = (root.isArray() || compactPrefix) ? (label + "/playlist.m3u8") : ("video/" + label + "/playlist.m3u8");
                }
                if (rel == null || rel.isBlank()) {
                    continue;
                }
                boolean hasExplicitBandwidth = item.has("bandwidth") && item.get("bandwidth").isNumber()
                        && item.get("bandwidth").asLong() > 0L;
                long bandwidth;
                Long averageBandwidth = null;
                if (hasExplicitBandwidth) {
                    bandwidth = item.get("bandwidth").asLong();
                    if ((strictProfile || hasVerifiedProfileEnvelope) && sharedAudioPeakBitrateBps > 0L) {
                        bandwidth += sharedAudioPeakBitrateBps;
                    }
                    if (item.has("avgBandwidth") && item.get("avgBandwidth").isNumber()
                            && item.get("avgBandwidth").asLong() > 0L) {
                        long avg = item.get("avgBandwidth").asLong();
                        if ((strictProfile || hasVerifiedProfileEnvelope) && sharedAudioAvgBitrateBps > 0L) {
                            avg += sharedAudioAvgBitrateBps;
                        }
                        averageBandwidth = Math.min(bandwidth, avg);
                    }
                } else if (strictProfile) {
                    // Fail closed: newly verified efficient-h264-v1 packages MUST NOT fall back to stale legacy bitrates
                    return List.of();
                } else {
                    bandwidth = defaultBandwidthForLabel(label);
                }
                String res = textOrNull(item, "resolution");
                if (res == null && item.has("w") && item.has("h")) {
                    res = item.get("w").asInt() + "x" + item.get("h").asInt();
                }
                String codecs = textOrNull(item, "codecs");
                if (codecs == null) {
                    if (strictProfile) {
                        // Fail closed: newly verified efficient-h264-v1 packages MUST NOT fabricate avc1.64001f
                        return List.of();
                    }
                    codecs = "avc1.64001f";
                } else if ((strictProfile || hasVerifiedProfileEnvelope)
                        && sharedAudioPeakBitrateBps > 0L
                        && !codecs.contains("mp4a.")) {
                    codecs = codecs + ",mp4a.40.2";
                }
                Double frameRate = null;
                if (item.has("fps") && item.get("fps").isNumber()) {
                    double parsedFps = item.get("fps").asDouble();
                    if (Double.isFinite(parsedFps) && parsedFps > 0.0) {
                        frameRate = parsedFps;
                    }
                }
                variants.add(new VideoVariant(bandwidth, res, codecs, rel, averageBandwidth, variantBasePrefix, frameRate));
            }
            return variants;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Resolves RFC 8216 §4.3.4.2 peak audio bitrate contribution for combined variant {@code BANDWIDTH}.
     * Uses measured {@code audio.peakBps} when present; for historical AUDIO_ONLY records lacking
     * {@code peakBps}, applies a conservative +15% peak/fMP4-framing headroom over nominal {@code audio.kbps}
     * so aggregate {@code BANDWIDTH} never understates peak segment delivery.
     */
    public static long extractPeakAudioBitrateBps(String audioRenditionsJson) {
        if (audioRenditionsJson == null || audioRenditionsJson.isBlank()) {
            return DEFAULT_CONSERVATIVE_AUDIO_PEAK_BPS;
        }
        try {
            JsonNode audioNode = OBJECT_MAPPER.readTree(audioRenditionsJson).path("audio");
            JsonNode peakNode = audioNode.path("peakBps");
            if (peakNode.isNumber() && peakNode.asLong() > 0L) {
                return peakNode.asLong();
            }
            JsonNode kbpsNode = audioNode.path("kbps");
            if (kbpsNode.isNumber() && kbpsNode.asLong() > 0L) {
                return (long) Math.ceil(kbpsNode.asLong() * 1_000.0 * LEGACY_AUDIO_PEAK_HEADROOM_MULTIPLIER);
            }
        } catch (Exception ignored) {
            // Fall back to conservative peak-safe 128k AAC-LC headroom when legacy audio summary lacks metadata
        }
        return DEFAULT_CONSERVATIVE_AUDIO_PEAK_BPS;
    }

    static long extractAverageAudioBitrateBps(String audioRenditionsJson) {
        if (audioRenditionsJson == null || audioRenditionsJson.isBlank()) {
            return 128_000L;
        }
        try {
            JsonNode audioNode = OBJECT_MAPPER.readTree(audioRenditionsJson).path("audio");
            JsonNode avgNode = audioNode.path("avgBps");
            if (avgNode.isNumber() && avgNode.asLong() > 0L) {
                return avgNode.asLong();
            }
            JsonNode kbpsNode = audioNode.path("kbps");
            if (kbpsNode.isNumber() && kbpsNode.asLong() > 0L) {
                return kbpsNode.asLong() * 1_000L;
            }
        } catch (Exception ignored) {
            // Fall back to nominal AAC-LC 128 kbps average when legacy audio summary lacks avgBps
        }
        return 128_000L;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual() && !child.asText().isBlank()) ? child.asText() : null;
    }

    private static long defaultBandwidthForLabel(String label) {
        if ("2160p".equalsIgnoreCase(label)) {
            return 14_000_000L;
        }
        if ("1080p".equalsIgnoreCase(label)) {
            return 5_000_000L;
        }
        if ("720p".equalsIgnoreCase(label)) {
            return 2_800_000L;
        }
        return 2_000_000L;
    }
}
