package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
        return hybridPlaybackPort.composeAuthorizedMasterPlaylist(
                ctx.entry().getId(),
                ctx.entry().getVideoMediaAssetId(),
                videoSourceVersionNumber,
                viewerUserId,
                entitledInputs,
                Instant.now()
        );
    }

    public Optional<HybridPlaybackConfigView> getPlaybackConfig(UUID entryId, UUID viewerUserId) {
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

        List<SubtitleView> subtitles = new ArrayList<>();
        for (ScreenEntrySubtitle s : ctx.subtitles()) {
            if (entitlementPort.evaluateSubtitleAccess(ctx.title(), ctx.entry(), s, viewerUserId)
                    == ScreenTrackEntitlementDecision.PUBLIC
                    && trackMediaContractPort.findActiveAssetVersion(s.getSubtitleMediaAssetId(), "DOCUMENT")
                            .map(ActiveAssetVersionInfo::publicVisible)
                            .orElse(false)) {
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
        String sourceIdentity = "hls:" + ctx.entry().getVideoMediaAssetId() + ":v" + videoSourceVersionNumber;
        return Optional.of(new HybridPlaybackConfigView(
                true,
                "/api/screen/entries/" + entryId + "/playback-manifest.m3u8",
                hasEntitledPrivateAudio ? "/api/screen/entries/" + entryId + "/audio-token" : null,
                subtitles,
                sourceIdentity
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
        List<EntitledAudioTrackInput> entitledInputs = new ArrayList<>();
        Map<UUID, Optional<ActiveAssetVersionInfo>> resolvedCache = new HashMap<>();
        for (ScreenEntryAudioTrack track : ctx.audioTracks()) {
            ScreenTrackEntitlementDecision decision = entitlementPort.evaluateAudioTrackAccess(
                    ctx.title(), ctx.entry(), track, viewerUserId
            );
            if (decision != ScreenTrackEntitlementDecision.PUBLIC && decision != ScreenTrackEntitlementDecision.ENTITLED) {
                continue;
            }
            Optional<ActiveAssetVersionInfo> audioVerOpt = resolvedCache.computeIfAbsent(
                    track.getAudioMediaAssetId(),
                    id -> trackMediaContractPort.findActiveAssetVersion(id, "AUDIO")
            );
            if (audioVerOpt.isEmpty()) {
                continue;
            }
            if (decision == ScreenTrackEntitlementDecision.PUBLIC && !audioVerOpt.get().publicVisible()) {
                continue;
            }
            entitledInputs.add(new EntitledAudioTrackInput(
                    track.getId(),
                    track.getAudioMediaAssetId(),
                    audioVerOpt.get().currentVersionNumber(),
                    track.getLanguageCode(),
                    track.getDisplayLabel(),
                    track.isDefault(),
                    decision == ScreenTrackEntitlementDecision.ENTITLED,
                    track.getRevocationEpoch()
            ));
        }
        return entitledInputs;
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

    public record HybridPlaybackConfigView(
            boolean enabled,
            String manifestUrl,
            String tokenRenewalUrl,
            List<SubtitleView> subtitles,
            String sourceIdentity
    ) {
        public HybridPlaybackConfigView(
                boolean enabled,
                String manifestUrl,
                String tokenRenewalUrl,
                List<SubtitleView> subtitles
        ) {
            this(enabled, manifestUrl, tokenRenewalUrl, subtitles, null);
        }
    }
}
