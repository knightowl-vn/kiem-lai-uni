package com.universe.media.application.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.hls.HlsMasterManifestComposer.AudioRendition;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import org.springframework.stereotype.Service;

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
        if (parseVideoVariants(videoPkg.renditionsJson()).isEmpty() || query.audioTracks() == null) {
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
            if (rec != null
                    && "READY".equals(rec.status())
                    && rec.packageMode() == HlsPackageMode.VIDEO_ONLY
                    && rec.destination() == HlsStorageDestination.PUBLIC_HLS
                    && rec.assetId() != null
                    && rec.sourceVersionNumber() >= 1) {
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
            if (videoPkg == null || parseVideoVariants(videoPkg.renditionsJson()).isEmpty()) {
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
        List<VideoVariant> videoVariants = parseVideoVariants(videoPkg.renditionsJson(), videoPkg.basePrefix());
        if (videoVariants.isEmpty()) {
            return Optional.empty();
        }

        Instant now = request.now() != null ? request.now() : Instant.now();
        List<AudioRendition> renditions = new ArrayList<>();
        if (request.audioTracks() != null) {
            for (AudioTrackPlaybackInput track : request.audioTracks()) {
                Optional<TrackPackageRecord> audioPkgOpt = resolveCompatibleReadyAudioPackage(
                        videoPkg, track, request.entryId()
                );
                if (audioPkgOpt.isEmpty()) {
                    continue;
                }
                TrackPackageRecord audioPkg = audioPkgOpt.get();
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

        return Optional.of(manifestComposer.composeAuthorizedDynamicMaster(
                publicCdnBase,
                videoPkg.basePrefix(),
                videoVariants,
                renditions
        ));
    }

    @Override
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
        if (!"READY".equals(rec.status())
                || rec.packageMode() != HlsPackageMode.VIDEO_ONLY
                || rec.destination() != HlsStorageDestination.PUBLIC_HLS
                || rec.sourceVersionNumber() != videoSourceVersionNumber) {
            return Optional.empty();
        }
        return Optional.of(rec);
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
        return parseVideoVariants(renditionsJson, null);
    }

    static List<VideoVariant> parseVideoVariants(String renditionsJson, String videoBasePrefix) {
        if (renditionsJson == null || renditionsJson.isBlank()) {
            return List.of();
        }
        boolean compactPrefix = videoBasePrefix != null && videoBasePrefix.startsWith("hls/v/");
        try {
            JsonNode root = OBJECT_MAPPER.readTree(renditionsJson);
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
                String rel = textOrNull(item, "playlist");
                if (rel == null && label != null) {
                    rel = (root.isArray() || compactPrefix) ? (label + "/playlist.m3u8") : ("video/" + label + "/playlist.m3u8");
                }
                if (rel == null || rel.isBlank()) {
                    continue;
                }
                long bandwidth = item.has("bandwidth") && item.get("bandwidth").isNumber()
                        ? item.get("bandwidth").asLong()
                        : defaultBandwidthForLabel(label);
                String res = textOrNull(item, "resolution");
                if (res == null && item.has("w") && item.has("h")) {
                    res = item.get("w").asInt() + "x" + item.get("h").asInt();
                }
                String codecs = textOrNull(item, "codecs");
                if (codecs == null) {
                    codecs = "avc1.64001f";
                }
                variants.add(new VideoVariant(bandwidth, res, codecs, rel));
            }
            return variants;
        } catch (Exception e) {
            return List.of();
        }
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
