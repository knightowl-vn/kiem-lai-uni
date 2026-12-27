package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort.BatchPlaybackReadinessInput;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort.EntitledAudioTrackInput;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort.IssuedPrivateAudioToken;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackEntitlementPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Resolves published entry entitlement, authoritative active source versions, READY HLS package
 * readiness gates, and scoped private audio token renewal across the Media contract boundary.
 *
 * <p>Denied private tracks are completely omitted from public playback configs and manifests
 * (zero private track IDs, labels, or storage prefixes are exposed to unentitled viewers).
 */
@Service
@Transactional(readOnly = true)
public class GetScreenHybridPlaybackUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;
    private final ScreenTrackEntitlementPort entitlementPort;
    private final ScreenHybridPlaybackPort hybridPlaybackPort;
    private final ScreenTrackMediaContractPort trackMediaContractPort;

    public GetScreenHybridPlaybackUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackEntitlementPort entitlementPort,
            ScreenHybridPlaybackPort hybridPlaybackPort,
            ScreenTrackMediaContractPort trackMediaContractPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.subtitleRepository = Objects.requireNonNull(subtitleRepository, "subtitleRepository cannot be null.");
        this.entitlementPort = Objects.requireNonNull(entitlementPort, "entitlementPort cannot be null.");
        this.hybridPlaybackPort = Objects.requireNonNull(hybridPlaybackPort, "hybridPlaybackPort cannot be null.");
        this.trackMediaContractPort = Objects.requireNonNull(trackMediaContractPort, "trackMediaContractPort cannot be null.");
    }

    public boolean isHybridPlaybackEnabled() {
        return hybridPlaybackPort.isHybridPlaybackEnabled();
    }

    public Optional<String> getAuthorizedMasterPlaylist(UUID entryId, UUID viewerUserId) {
        return getAuthorizedMasterPlaylistWithSourceIdentity(entryId, viewerUserId)
                .map(AuthorizedMasterPlaylistView::playlist);
    }

    /**
     * Resolves authenticated Admin video preview availability for a scoped {@code titleId -> entryId}
     * without mutating publication state or exposing drafts publicly (IMP-01).
     * Uses only the entry's current active {@code videoMediaAssetId} (never an un-cutover candidate).
     */
    public AdminPreviewPlaybackView getAdminPreviewPlaybackStatus(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        if (entry.getVideoMediaAssetId() == null) {
            return new AdminPreviewPlaybackView(
                    false,
                    "UNAVAILABLE",
                    null,
                    null,
                    "Tập phim chưa có video hoạt động để xem trước."
            );
        }

        Optional<String> hlsManifest = composeAdminPreviewMasterPlaylist(entry);
        if (hlsManifest.isPresent()) {
            return new AdminPreviewPlaybackView(
                    true,
                    "HLS",
                    "/admin/screen/titles/" + titleId + "/entries/" + entryId + "/tracks/preview-manifest.m3u8",
                    null,
                    null
            );
        }

        return new AdminPreviewPlaybackView(
                false,
                "UNAVAILABLE",
                null,
                null,
                "Video HLS của tập phim chưa hoàn tất đóng gói hoặc chưa có bản xem trước khả dụng."
        );
    }

    /**
     * Composes an authenticated Admin-only HLS master playlist for the entry's active verified video
     * asset (supports both DRAFT and PUBLISHED entries without exposing drafts publicly; IMP-01).
     */
    public Optional<String> getAdminPreviewMasterPlaylist(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        return composeAdminPreviewMasterPlaylist(entry);
    }

    private Optional<String> composeAdminPreviewMasterPlaylist(ScreenEntry entry) {
        if (entry == null || entry.getVideoMediaAssetId() == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Optional.empty();
        }
        Optional<ActiveAssetVersionInfo> videoVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(entry.getVideoMediaAssetId(), "VIDEO");
        if (videoVersionOpt.isEmpty()) {
            return Optional.empty();
        }
        int videoSourceVersionNumber = videoVersionOpt.get().currentVersionNumber();

        List<ScreenEntryAudioTrack> allAudioTracks = audioTrackRepository.findByScreenEntryId(entry.getId());
        if (allAudioTracks == null || allAudioTracks.isEmpty()) {
            return Optional.empty();
        }
        List<ScreenEntryAudioTrack> eligibleAdminPublicTracks = new ArrayList<>();
        Set<UUID> audioAssetIds = new LinkedHashSet<>();
        for (ScreenEntryAudioTrack track : allAudioTracks) {
            if (track == null
                    || track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || track.getAccessMode() != ScreenTrackAccessMode.PUBLIC
                    || track.getAudioMediaAssetId() == null) {
                continue;
            }
            eligibleAdminPublicTracks.add(track);
            audioAssetIds.add(track.getAudioMediaAssetId());
        }
        if (eligibleAdminPublicTracks.isEmpty()) {
            return Optional.empty();
        }

        Map<UUID, ActiveAssetVersionInfo> resolvedAudio = resolveActiveAssetVersions(audioAssetIds, "AUDIO");
        List<EntitledAudioTrackInput> previewAudioInputs = new ArrayList<>(eligibleAdminPublicTracks.size());
        for (ScreenEntryAudioTrack track : eligibleAdminPublicTracks) {
            ActiveAssetVersionInfo audioVer = resolvedAudio.get(track.getAudioMediaAssetId());
            if (audioVer == null) {
                continue;
            }
            previewAudioInputs.add(new EntitledAudioTrackInput(
                    track.getId(),
                    track.getAudioMediaAssetId(),
                    audioVer.currentVersionNumber(),
                    track.getLanguageCode(),
                    track.getDisplayLabel(),
                    track.isDefault(),
                    false,
                    track.getRevocationEpoch()
            ));
        }
        if (previewAudioInputs.isEmpty()) {
            return Optional.empty();
        }

        return hybridPlaybackPort.composeAuthorizedMasterPlaylist(
                entry.getId(),
                entry.getVideoMediaAssetId(),
                videoSourceVersionNumber,
                null,
                previewAudioInputs,
                Instant.now()
        );
    }

    /**
     * Composes the authorized dynamic HLS master playlist alongside its authoritative
     * {@code sourceIdentity} ({@code hls:<videoAssetId>:v<videoSourceVersionNumber>}) so
     * manifest resolution can enforce fail-closed source-identity pinning (CP03-R2).
     */
    public Optional<AuthorizedMasterPlaylistView> getAuthorizedMasterPlaylistWithSourceIdentity(
            UUID entryId,
            UUID viewerUserId
    ) {
        if (entryId == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Optional.empty();
        }
        Optional<PublishedContext> ctxOpt = loadPublishedContext(entryId);
        if (ctxOpt.isEmpty()) {
            return Optional.empty();
        }
        PublishedContext ctx = ctxOpt.get();
        Optional<ActiveAssetVersionInfo> videoVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(ctx.entry().getVideoMediaAssetId(), "VIDEO");
        if (videoVersionOpt.isEmpty()) {
            return Optional.empty();
        }
        int videoSourceVersionNumber = videoVersionOpt.get().currentVersionNumber();

        List<EntitledAudioTrackInput> entitledInputs = buildEntitledAudioInputs(ctx, viewerUserId);
        if (entitledInputs.isEmpty()) {
            return Optional.empty();
        }
        String sourceIdentity = "hls:" + ctx.entry().getVideoMediaAssetId() + ":v" + videoSourceVersionNumber;
        return hybridPlaybackPort.composeAuthorizedMasterPlaylist(
                ctx.entry().getId(),
                ctx.entry().getVideoMediaAssetId(),
                videoSourceVersionNumber,
                viewerUserId,
                entitledInputs,
                Instant.now()
        ).map(playlist -> new AuthorizedMasterPlaylistView(playlist, sourceIdentity));
    }

    public Optional<HybridPlaybackConfigView> getPlaybackConfig(UUID entryId, UUID viewerUserId) {
        if (entryId == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Optional.empty();
        }
        Optional<PublishedContext> ctxOpt = loadPublishedContext(entryId);
        if (ctxOpt.isEmpty()) {
            return Optional.empty();
        }
        return buildPlaybackConfig(ctxOpt.get(), viewerUserId);
    }

    /**
     * Resolves Hybrid HLS playback config reusing already-loaded published {@link ScreenTitle} and
     * {@link ScreenEntry} aggregates (eliminates duplicate title/entry SQL round trips on SSR watch).
     */
    public Optional<HybridPlaybackConfigView> getPlaybackConfigForLoadedEntry(
            ScreenTitle title,
            ScreenEntry entry,
            UUID viewerUserId
    ) {
        if (title == null || entry == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Optional.empty();
        }
        if (title.getStatus() != ScreenPublicationStatus.PUBLISHED
                || entry.getStatus() != ScreenPublicationStatus.PUBLISHED
                || entry.getVideoMediaAssetId() == null) {
            return Optional.empty();
        }
        List<ScreenEntryAudioTrack> audioTracks = audioTrackRepository.findByScreenEntryId(entry.getId());
        List<ScreenEntrySubtitle> subtitles = subtitleRepository.findByScreenEntryId(entry.getId());
        return buildPlaybackConfig(new PublishedContext(title, entry, audioTracks, subtitles), viewerUserId);
    }

    /**
     * Lightweight readiness check for already-loaded published {@link ScreenTitle} and {@link ScreenEntry}
     * (used by Public Title Detail for HLS-only playability without hydrating subtitles or re-querying title/entry).
     */
    public boolean isPublicPlaybackReadyForLoadedEntry(ScreenTitle title, ScreenEntry entry) {
        if (title == null || entry == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return false;
        }
        if (title.getStatus() != ScreenPublicationStatus.PUBLISHED
                || entry.getStatus() != ScreenPublicationStatus.PUBLISHED
                || entry.getVideoMediaAssetId() == null) {
            return false;
        }
        Optional<ActiveAssetVersionInfo> videoVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(entry.getVideoMediaAssetId(), "VIDEO");
        if (videoVersionOpt.isEmpty()) {
            return false;
        }
        List<ScreenEntryAudioTrack> audioTracks = audioTrackRepository.findByScreenEntryId(entry.getId());
        PublishedContext ctx = new PublishedContext(title, entry, audioTracks, List.of());
        List<EntitledAudioTrackInput> entitledInputs = buildEntitledAudioInputs(ctx, null);
        if (entitledInputs.isEmpty()) {
            return false;
        }
        return hybridPlaybackPort.evaluatePlaybackReadiness(
                entry.getId(),
                entry.getVideoMediaAssetId(),
                videoVersionOpt.get().currentVersionNumber(),
                entitledInputs
        );
    }

    /**
     * Indicates whether batch public Hybrid HLS readiness evaluation is supported without N+1 queries (CP03-R3).
     */
    public boolean supportsBatchPublicPlaybackReadiness() {
        return true;
    }

    /**
     * Evaluates public Hybrid HLS playback readiness across ALL supplied published entries of a title
     * in bounded constant batched queries (zero per-episode N+1 lookups; CP03-R3):
     * 1 batch {@code screen_entry_audio_tracks} query, 1 batch VIDEO + 1 batch AUDIO Media metadata lookup,
     * and 1 batch VIDEO_ONLY + 1 batch AUDIO_ONLY lightweight READY package metadata lookup.
     */
    public Set<UUID> findPublicPlaybackReadyEntryIds(ScreenTitle title, List<ScreenEntry> entries) {
        if (title == null || entries == null || entries.isEmpty()
                || title.getStatus() != ScreenPublicationStatus.PUBLISHED
                || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Set.of();
        }
        List<ScreenEntry> candidates = entries.stream()
                .filter(Objects::nonNull)
                .filter(e -> e.getStatus() == ScreenPublicationStatus.PUBLISHED && e.getVideoMediaAssetId() != null)
                .toList();
        if (candidates.isEmpty()) {
            return Set.of();
        }

        List<UUID> candidateEntryIds = candidates.stream().map(ScreenEntry::getId).distinct().toList();
        List<ScreenEntryAudioTrack> allAudioTracks = audioTrackRepository.findByScreenEntryIdIn(candidateEntryIds);
        if (allAudioTracks == null || allAudioTracks.isEmpty()) {
            return Set.of();
        }

        Map<UUID, List<ScreenEntryAudioTrack>> tracksByEntryId = new HashMap<>();
        for (ScreenEntryAudioTrack track : allAudioTracks) {
            if (track != null && track.getScreenEntryId() != null) {
                tracksByEntryId.computeIfAbsent(track.getScreenEntryId(), k -> new ArrayList<>()).add(track);
            }
        }

        // Filter strictly to PUBLIC audio tracks (exclude DRAFT, ARCHIVED, and PRIVATE-only audio)
        Map<UUID, List<ScreenEntryAudioTrack>> publicAudioByEntryId = new HashMap<>();
        Set<UUID> videoAssetIds = new LinkedHashSet<>();
        Set<UUID> audioAssetIds = new LinkedHashSet<>();
        for (ScreenEntry entry : candidates) {
            List<ScreenEntryAudioTrack> entryTracks = tracksByEntryId.getOrDefault(entry.getId(), List.of());
            List<ScreenEntryAudioTrack> publicTracks = new ArrayList<>();
            for (ScreenEntryAudioTrack track : entryTracks) {
                if (entitlementPort.evaluateAudioTrackAccess(title, entry, track, null)
                        == ScreenTrackEntitlementDecision.PUBLIC
                        && track.getAudioMediaAssetId() != null) {
                    publicTracks.add(track);
                    audioAssetIds.add(track.getAudioMediaAssetId());
                }
            }
            if (!publicTracks.isEmpty()) {
                publicAudioByEntryId.put(entry.getId(), publicTracks);
                videoAssetIds.add(entry.getVideoMediaAssetId());
            }
        }
        if (publicAudioByEntryId.isEmpty() || videoAssetIds.isEmpty() || audioAssetIds.isEmpty()) {
            return Set.of();
        }

        Map<UUID, ActiveAssetVersionInfo> videoVersions = resolveActiveAssetVersions(videoAssetIds, "VIDEO");
        if (videoVersions.isEmpty()) {
            return Set.of();
        }
        Map<UUID, ActiveAssetVersionInfo> audioVersions = resolveActiveAssetVersions(audioAssetIds, "AUDIO");
        if (audioVersions.isEmpty()) {
            return Set.of();
        }

        List<BatchPlaybackReadinessInput> batchInputs = new ArrayList<>();
        for (ScreenEntry entry : candidates) {
            List<ScreenEntryAudioTrack> publicTracks = publicAudioByEntryId.get(entry.getId());
            if (publicTracks == null || publicTracks.isEmpty()) {
                continue;
            }
            ActiveAssetVersionInfo videoVer = videoVersions.get(entry.getVideoMediaAssetId());
            if (videoVer == null || videoVer.currentVersionNumber() < 1) {
                continue;
            }
            List<EntitledAudioTrackInput> audioInputs = new ArrayList<>();
            for (ScreenEntryAudioTrack track : publicTracks) {
                ActiveAssetVersionInfo audioVer = audioVersions.get(track.getAudioMediaAssetId());
                if (audioVer == null || !audioVer.publicVisible() || audioVer.currentVersionNumber() < 1) {
                    continue;
                }
                audioInputs.add(new EntitledAudioTrackInput(
                        track.getId(),
                        track.getAudioMediaAssetId(),
                        audioVer.currentVersionNumber(),
                        track.getLanguageCode(),
                        track.getDisplayLabel(),
                        track.isDefault(),
                        false,
                        track.getRevocationEpoch()
                ));
            }
            if (!audioInputs.isEmpty()) {
                batchInputs.add(new BatchPlaybackReadinessInput(
                        entry.getId(),
                        entry.getVideoMediaAssetId(),
                        videoVer.currentVersionNumber(),
                        audioInputs
                ));
            }
        }
        if (batchInputs.isEmpty()) {
            return Set.of();
        }
        if (hybridPlaybackPort.supportsBatchPublicPlaybackReadiness()) {
            Set<UUID> readyIds = hybridPlaybackPort.evaluateBatchPublicPlaybackReadiness(batchInputs);
            return readyIds != null ? readyIds : Set.of();
        }
        Set<UUID> readyIds = new LinkedHashSet<>();
        for (BatchPlaybackReadinessInput input : batchInputs) {
            if (hybridPlaybackPort.evaluatePlaybackReadiness(
                    input.entryId(),
                    input.videoMediaAssetId(),
                    input.videoSourceVersionNumber(),
                    input.audioTracks()
            )) {
                readyIds.add(input.entryId());
            }
        }
        return readyIds;
    }

    private Optional<HybridPlaybackConfigView> buildPlaybackConfig(PublishedContext ctx, UUID viewerUserId) {
        Optional<ActiveAssetVersionInfo> videoVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(ctx.entry().getVideoMediaAssetId(), "VIDEO");
        if (videoVersionOpt.isEmpty()) {
            return Optional.empty();
        }
        int videoSourceVersionNumber = videoVersionOpt.get().currentVersionNumber();

        List<EntitledAudioTrackInput> entitledInputs = buildEntitledAudioInputs(ctx, viewerUserId);
        if (entitledInputs.isEmpty()) {
            return Optional.empty();
        }

        // Readiness gate: only advertise HLS when verified compatible VIDEO_ONLY + AUDIO_ONLY READY packages exist
        boolean hlsReady = hybridPlaybackPort.evaluatePlaybackReadiness(
                ctx.entry().getId(),
                ctx.entry().getVideoMediaAssetId(),
                videoSourceVersionNumber,
                entitledInputs
        );
        if (!hlsReady) {
            return Optional.empty();
        }

        List<ScreenEntrySubtitle> publicCandidateSubtitles = new ArrayList<>();
        Set<UUID> subtitleAssetIds = new LinkedHashSet<>();
        for (ScreenEntrySubtitle s : ctx.subtitles()) {
            if (entitlementPort.evaluateSubtitleAccess(ctx.title(), ctx.entry(), s, viewerUserId)
                    == ScreenTrackEntitlementDecision.PUBLIC
                    && s.getSubtitleMediaAssetId() != null) {
                publicCandidateSubtitles.add(s);
                subtitleAssetIds.add(s.getSubtitleMediaAssetId());
            }
        }
        Map<UUID, ActiveAssetVersionInfo> resolvedSubtitleAssets =
                resolveActiveAssetVersions(subtitleAssetIds, "DOCUMENT");

        List<SubtitleView> subtitles = new ArrayList<>();
        for (ScreenEntrySubtitle s : publicCandidateSubtitles) {
            ActiveAssetVersionInfo info = resolvedSubtitleAssets.get(s.getSubtitleMediaAssetId());
            if (info != null && info.publicVisible()) {
                subtitles.add(new SubtitleView(
                        s.getId(),
                        s.getLanguageCode(),
                        s.getDisplayLabel(),
                        s.isDefault(),
                        "/media/assets/" + s.getSubtitleMediaAssetId() + "/content"
                ));
            }
        }
        // Only expose entitled private track identifiers to viewers who actually hold entitlement (zero metadata leakage for DENIED)
        boolean hasEntitledPrivateAudio = entitledInputs.stream().anyMatch(EntitledAudioTrackInput::entitledPrivate);
        boolean hasPublicAudio = entitledInputs.stream().anyMatch(i -> !i.entitledPrivate());
        boolean hasPublishedPrivateAudioTracks = ctx.audioTracks().stream()
                .anyMatch(t -> t.getAccessMode() == ScreenTrackAccessMode.PRIVATE
                        && t.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED);
        String sourceIdentity = "hls:" + ctx.entry().getVideoMediaAssetId() + ":v" + videoSourceVersionNumber;
        UUID entryId = ctx.entry().getId();
        return Optional.of(new HybridPlaybackConfigView(
                true,
                "/api/screen/entries/" + entryId + "/playback-manifest.m3u8",
                hasEntitledPrivateAudio ? "/api/screen/entries/" + entryId + "/audio-token" : null,
                subtitles,
                sourceIdentity,
                hasPublishedPrivateAudioTracks,
                hasPublicAudio
        ));
    }

    public Optional<IssuedPrivateAudioToken> renewPrivateAudioToken(UUID entryId, UUID trackId, UUID viewerUserId) {
        if (entryId == null || trackId == null || !hybridPlaybackPort.isHybridPlaybackEnabled()) {
            return Optional.empty();
        }
        Optional<PublishedContext> ctxOpt = loadPublishedContext(entryId);
        if (ctxOpt.isEmpty()) {
            return Optional.empty();
        }
        PublishedContext ctx = ctxOpt.get();
        ScreenEntryAudioTrack target = ctx.audioTracks().stream()
                .filter(t -> trackId.equals(t.getId()))
                .findFirst()
                .orElse(null);
        if (target == null || target.getAccessMode() != ScreenTrackAccessMode.PRIVATE) {
            return Optional.empty();
        }
        ScreenTrackEntitlementDecision decision = entitlementPort.evaluateAudioTrackAccess(
                ctx.title(), ctx.entry(), target, viewerUserId
        );
        if (decision != ScreenTrackEntitlementDecision.ENTITLED) {
            throw new PrivateTrackEntitlementDeniedException("Viewer is not entitled to private audio track " + trackId);
        }

        Optional<ActiveAssetVersionInfo> videoVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(ctx.entry().getVideoMediaAssetId(), "VIDEO");
        Optional<ActiveAssetVersionInfo> audioVersionOpt =
                trackMediaContractPort.findActiveAssetVersion(target.getAudioMediaAssetId(), "AUDIO");
        if (videoVersionOpt.isEmpty() || audioVersionOpt.isEmpty()) {
            return Optional.empty();
        }

        return hybridPlaybackPort.issuePrivateAudioToken(
                viewerUserId,
                entryId,
                ctx.entry().getVideoMediaAssetId(),
                videoVersionOpt.get().currentVersionNumber(),
                target.getId(),
                target.getAudioMediaAssetId(),
                audioVersionOpt.get().currentVersionNumber(),
                target.getRevocationEpoch(),
                Instant.now()
        );
    }

    private List<EntitledAudioTrackInput> buildEntitledAudioInputs(PublishedContext ctx, UUID viewerUserId) {
        List<ScreenEntryAudioTrack> eligibleTracks = new ArrayList<>();
        List<ScreenTrackEntitlementDecision> decisions = new ArrayList<>();
        Set<UUID> audioAssetIds = new LinkedHashSet<>();
        for (ScreenEntryAudioTrack track : ctx.audioTracks()) {
            ScreenTrackEntitlementDecision decision = entitlementPort.evaluateAudioTrackAccess(
                    ctx.title(), ctx.entry(), track, viewerUserId
            );
            if (decision != ScreenTrackEntitlementDecision.PUBLIC && decision != ScreenTrackEntitlementDecision.ENTITLED) {
                continue;
            }
            eligibleTracks.add(track);
            decisions.add(decision);
            if (track.getAudioMediaAssetId() != null) {
                audioAssetIds.add(track.getAudioMediaAssetId());
            }
        }
        if (eligibleTracks.isEmpty()) {
            return List.of();
        }
        Map<UUID, ActiveAssetVersionInfo> resolvedAudio = resolveActiveAssetVersions(audioAssetIds, "AUDIO");
        List<EntitledAudioTrackInput> entitledInputs = new ArrayList<>();
        for (int i = 0; i < eligibleTracks.size(); i++) {
            ScreenEntryAudioTrack track = eligibleTracks.get(i);
            ScreenTrackEntitlementDecision decision = decisions.get(i);
            ActiveAssetVersionInfo audioVer = resolvedAudio.get(track.getAudioMediaAssetId());
            if (audioVer == null) {
                continue;
            }
            if (decision == ScreenTrackEntitlementDecision.PUBLIC && !audioVer.publicVisible()) {
                continue;
            }
            entitledInputs.add(new EntitledAudioTrackInput(
                    track.getId(),
                    track.getAudioMediaAssetId(),
                    audioVer.currentVersionNumber(),
                    track.getLanguageCode(),
                    track.getDisplayLabel(),
                    track.isDefault(),
                    decision == ScreenTrackEntitlementDecision.ENTITLED,
                    track.getRevocationEpoch()
            ));
        }
        return entitledInputs;
    }

    private Map<UUID, ActiveAssetVersionInfo> resolveActiveAssetVersions(
            Collection<UUID> assetIds,
            String expectedMediaType
    ) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        if (trackMediaContractPort.supportsBatchActiveAssetVersionLookup()) {
            Map<UUID, ActiveAssetVersionInfo> batched =
                    trackMediaContractPort.findActiveAssetVersions(assetIds, expectedMediaType);
            return batched != null ? batched : Map.of();
        }
        Map<UUID, ActiveAssetVersionInfo> resolved = new HashMap<>();
        for (UUID id : assetIds) {
            if (id != null && !resolved.containsKey(id)) {
                trackMediaContractPort.findActiveAssetVersion(id, expectedMediaType)
                        .ifPresent(info -> resolved.put(id, info));
            }
        }
        return resolved;
    }

    private Optional<PublishedContext> loadPublishedContext(UUID entryId) {
        Optional<ScreenEntry> entryOpt = entryRepository.findPublishedById(entryId);
        if (entryOpt.isEmpty()) {
            return Optional.empty();
        }
        ScreenEntry entry = entryOpt.get();
        if (entry.getVideoMediaAssetId() == null) {
            return Optional.empty();
        }
        Optional<ScreenTitle> titleOpt = titleRepository.findPublishedById(entry.getTitleId());
        if (titleOpt.isEmpty() || titleOpt.get().getStatus() != ScreenPublicationStatus.PUBLISHED) {
            return Optional.empty();
        }
        List<ScreenEntryAudioTrack> audioTracks = audioTrackRepository.findByScreenEntryId(entryId);
        List<ScreenEntrySubtitle> subtitles = subtitleRepository.findByScreenEntryId(entryId);
        return Optional.of(new PublishedContext(titleOpt.get(), entry, audioTracks, subtitles));
    }

    private record PublishedContext(
            ScreenTitle title,
            ScreenEntry entry,
            List<ScreenEntryAudioTrack> audioTracks,
            List<ScreenEntrySubtitle> subtitles
    ) {
    }

    public static final class PrivateTrackEntitlementDeniedException extends RuntimeException {
        public PrivateTrackEntitlementDeniedException(String message) {
            super(message);
        }
    }

    public record SubtitleView(
            UUID subtitleId,
            String languageCode,
            String displayLabel,
            boolean isDefault,
            String url
    ) {
    }

    public record AuthorizedMasterPlaylistView(
            String playlist,
            String sourceIdentity
    ) {
    }

    public record AdminPreviewPlaybackView(
            boolean available,
            String mode,
            String manifestUrl,
            String mp4Url,
            String reason
    ) {
    }

    public record HybridPlaybackConfigView(
            boolean enabled,
            String manifestUrl,
            String tokenRenewalUrl,
            List<SubtitleView> subtitles,
            String sourceIdentity,
            boolean hasPublishedPrivateAudioTracks,
            boolean hasPublicAudio
    ) {
        public HybridPlaybackConfigView(
                boolean enabled,
                String manifestUrl,
                String tokenRenewalUrl,
                List<SubtitleView> subtitles,
                String sourceIdentity,
                boolean hasPublishedPrivateAudioTracks
        ) {
            this(enabled, manifestUrl, tokenRenewalUrl, subtitles, sourceIdentity, hasPublishedPrivateAudioTracks,
                    tokenRenewalUrl == null);
        }

        public HybridPlaybackConfigView(
                boolean enabled,
                String manifestUrl,
                String tokenRenewalUrl,
                List<SubtitleView> subtitles,
                String sourceIdentity
        ) {
            this(enabled, manifestUrl, tokenRenewalUrl, subtitles, sourceIdentity, false, tokenRenewalUrl == null);
        }

        public HybridPlaybackConfigView(
                boolean enabled,
                String manifestUrl,
                String tokenRenewalUrl,
                List<SubtitleView> subtitles
        ) {
            this(enabled, manifestUrl, tokenRenewalUrl, subtitles, null, false, tokenRenewalUrl == null);
        }
    }
}
