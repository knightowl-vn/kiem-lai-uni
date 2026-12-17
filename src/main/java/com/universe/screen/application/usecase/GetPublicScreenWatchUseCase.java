package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenEntryDTO;
import com.universe.screen.application.dto.PublicScreenSubtitleDTO;
import com.universe.screen.application.dto.PublicScreenWatchDTO;
import com.universe.screen.application.dto.ScreenPlaybackDeliveryInfo;
import com.universe.screen.application.exceptions.PublishedScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenStageImageDeliveryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.application.ports.ScreenVideoDeliveryPort;
import com.universe.screen.domain.EffectiveScreenTimeline;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public query use case for retrieving playback composition and watch-page metadata.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Only {@link com.universe.screen.domain.ScreenPublicationStatus#PUBLISHED} titles resolve;</li>
 *   <li>Only {@code PUBLISHED} entries belonging to the exact title resolve;</li>
 *   <li>Unknown, DRAFT, ARCHIVED, or mismatched titles/entries throw source-consistent exceptions without data leakage;</li>
 *   <li>Playable Media reference is validated against authoritative lifecycle, visibility, and media type rules;</li>
 *   <li>Deterministic SERIES previous/next navigation for EPISODE entries (skips DRAFT/ARCHIVED);</li>
 *   <li>SPECIAL, TRAILER, and FEATURE entries safely omit previous/next episode navigation;</li>
 *   <li>Zero exposure of JPA entities, storage provider keys, or private internal infrastructure.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class GetPublicScreenWatchUseCase {

    private final ScreenTitleRepositoryPort titleRepositoryPort;
    private final ScreenEntryRepositoryPort entryRepositoryPort;
    private final ScreenVideoDeliveryPort videoDeliveryPort;
    private final ScreenStageImageDeliveryPort stageImageDeliveryPort;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepositoryPort;
    private final ScreenTrackMediaContractPort trackMediaContractPort;
    private final GetScreenHybridPlaybackUseCase hybridPlaybackUseCase;

    public GetPublicScreenWatchUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                videoDeliveryPort,
                (assetId, targetWidth) -> Optional.empty(),
                (ScreenEntrySubtitleRepositoryPort) null,
                (ScreenTrackMediaContractPort) null,
                (GetScreenHybridPlaybackUseCase) null
        );
    }

    public GetPublicScreenWatchUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                videoDeliveryPort,
                stageImageDeliveryPort,
                (ScreenEntrySubtitleRepositoryPort) null,
                (ScreenTrackMediaContractPort) null,
                (GetScreenHybridPlaybackUseCase) null
        );
    }

    @Autowired
    public GetPublicScreenWatchUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort,
            ObjectProvider<ScreenEntrySubtitleRepositoryPort> subtitleRepositoryProvider,
            ObjectProvider<ScreenTrackMediaContractPort> trackMediaContractProvider,
            ObjectProvider<GetScreenHybridPlaybackUseCase> hybridPlaybackUseCaseProvider
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                videoDeliveryPort,
                stageImageDeliveryPort,
                subtitleRepositoryProvider != null ? subtitleRepositoryProvider.getIfAvailable() : null,
                trackMediaContractProvider != null ? trackMediaContractProvider.getIfAvailable() : null,
                hybridPlaybackUseCaseProvider != null ? hybridPlaybackUseCaseProvider.getIfAvailable() : null
        );
    }

    public GetPublicScreenWatchUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort,
            ScreenEntrySubtitleRepositoryPort subtitleRepositoryPort,
            ScreenTrackMediaContractPort trackMediaContractPort
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                videoDeliveryPort,
                stageImageDeliveryPort,
                subtitleRepositoryPort,
                trackMediaContractPort,
                null
        );
    }

    public GetPublicScreenWatchUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort,
            ScreenEntrySubtitleRepositoryPort subtitleRepositoryPort,
            ScreenTrackMediaContractPort trackMediaContractPort,
            GetScreenHybridPlaybackUseCase hybridPlaybackUseCase
    ) {
        this.titleRepositoryPort = Objects.requireNonNull(titleRepositoryPort, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepositoryPort = Objects.requireNonNull(entryRepositoryPort, "ScreenEntryRepositoryPort cannot be null.");
        this.videoDeliveryPort = Objects.requireNonNull(videoDeliveryPort, "ScreenVideoDeliveryPort cannot be null.");
        this.stageImageDeliveryPort = Objects.requireNonNull(stageImageDeliveryPort, "ScreenStageImageDeliveryPort cannot be null.");
        this.subtitleRepositoryPort = subtitleRepositoryPort;
        this.trackMediaContractPort = trackMediaContractPort;
        this.hybridPlaybackUseCase = hybridPlaybackUseCase;
    }

    /**
     * Lightweight 2-SQL published existence check used by legacy entry redirects
     * ({@code /screen/{titleSlug}/entries/{entrySlug}}) without building playlist,
     * subtitles, stage images, or Hybrid HLS playback metadata (AUD-16B).
     */
    public void verifyPublishedEntryExists(String titleSlug, String entrySlug) {
        if (titleSlug == null || titleSlug.isBlank()) {
            throw new PublishedScreenTitleNotFoundException(titleSlug);
        }
        if (entrySlug == null || entrySlug.isBlank()) {
            throw new PublishedScreenEntryNotFoundException(entrySlug);
        }
        String normalizedTitleSlug = titleSlug.trim().toLowerCase(Locale.ROOT);
        String normalizedEntrySlug = entrySlug.trim().toLowerCase(Locale.ROOT);
        ScreenTitle title = titleRepositoryPort.findPublishedBySlug(normalizedTitleSlug)
                .orElseThrow(() -> new PublishedScreenTitleNotFoundException(titleSlug));
        entryRepositoryPort.findPublishedByTitleIdAndSlug(title.getId(), normalizedEntrySlug)
                .orElseThrow(() -> new PublishedScreenEntryNotFoundException(entrySlug));
    }

    public PublicScreenWatchDTO execute(String titleSlug, String entrySlug) {
        if (titleSlug == null || titleSlug.isBlank()) {
            throw new PublishedScreenTitleNotFoundException(titleSlug);
        }
        if (entrySlug == null || entrySlug.isBlank()) {
            throw new PublishedScreenEntryNotFoundException(entrySlug);
        }

        String normalizedTitleSlug = titleSlug.trim().toLowerCase(Locale.ROOT);
        String normalizedEntrySlug = entrySlug.trim().toLowerCase(Locale.ROOT);

        ScreenTitle title = titleRepositoryPort.findPublishedBySlug(normalizedTitleSlug)
                .orElseThrow(() -> new PublishedScreenTitleNotFoundException(titleSlug));

        ScreenEntry entry = entryRepositoryPort.findPublishedByTitleIdAndSlug(title.getId(), normalizedEntrySlug)
                .orElseThrow(() -> new PublishedScreenEntryNotFoundException(entrySlug));

        // 1. Playable video reference resolution (MP4-backed OR verified HLS-only)
        boolean isPlayable = false;
        String videoDeliveryUrl = null;
        String videoMimeType = null;
        String videoProgressKey = null;
        String hybridBootstrapManifestUrl = null;
        List<PublicScreenSubtitleDTO> preResolvedSubtitles = null;
        if (entry.getVideoMediaAssetId() != null) {
            Optional<ScreenPlaybackDeliveryInfo> deliveryInfoOpt =
                    videoDeliveryPort.resolvePlaybackDelivery(entry.getVideoMediaAssetId());
            if (deliveryInfoOpt.isPresent()) {
                ScreenPlaybackDeliveryInfo deliveryInfo = deliveryInfoOpt.get();
                isPlayable = true;
                videoDeliveryUrl = deliveryInfo.deliveryUrl();
                videoMimeType = deliveryInfo.mimeType();
                videoProgressKey = "asset:" + entry.getVideoMediaAssetId();
            } else if (hybridPlaybackUseCase != null) {
                Optional<GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView> hybridCfgOpt =
                        hybridPlaybackUseCase.getPlaybackConfigForLoadedEntry(title, entry, null);
                if (hybridCfgOpt == null) {
                    // Fallback strictly for unit-test Mockito mocks that only stub getPlaybackConfig(entryId, null)
                    hybridCfgOpt = hybridPlaybackUseCase.getPlaybackConfig(entry.getId(), null);
                }
                if (hybridCfgOpt != null && hybridCfgOpt.isPresent()) {
                    // HLS-only playback (e.g., Local-First source): playable via Hybrid HLS with ZERO cloud MP4 URL.
                    GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView hybridCfg = hybridCfgOpt.get();
                    isPlayable = true;
                    String sourceIdentity = hybridCfg.sourceIdentity();
                    videoProgressKey = (sourceIdentity != null && !sourceIdentity.isBlank())
                            ? sourceIdentity
                            : "hls:" + entry.getVideoMediaAssetId();
                    // Only bootstrap strictly public, user-neutral manifest URLs pinned to an explicit sourceIdentity.
                    // Never bootstrap when private token renewal is active OR when published PRIVATE audio tracks exist
                    // (ensuring authenticated/private config is never suppressed if private entitlement is enabled).
                    if (hybridCfg.enabled()
                            && hybridCfg.manifestUrl() != null
                            && !hybridCfg.manifestUrl().isBlank()
                            && hybridCfg.tokenRenewalUrl() == null
                            && !hybridCfg.hasPublishedPrivateAudioTracks()
                            && sourceIdentity != null
                            && !sourceIdentity.isBlank()) {
                        hybridBootstrapManifestUrl = pinManifestUrlWithExpectedSource(
                                hybridCfg.manifestUrl(),
                                sourceIdentity
                        );
                    }
                    // Reuse subtitles already validated by Hybrid config resolution to avoid duplicate subtitle queries
                    if (hybridCfg.subtitles() != null) {
                        preResolvedSubtitles = hybridCfg.subtitles().stream()
                                .map(s -> new PublicScreenSubtitleDTO(
                                        s.subtitleId(),
                                        s.languageCode(),
                                        s.displayLabel(),
                                        s.isDefault(),
                                        s.url()
                                ))
                                .toList();
                    }
                }
            }
        }

        // 2. Playlist resolution (all published entries for this title, deterministically ordered)
        List<ScreenEntry> publishedEntries = entryRepositoryPort.findPublishedByTitleId(title.getId());
        List<PublicScreenEntryDTO> playlist = publishedEntries.stream()
                .sorted(GetPublicScreenTitleDetailUseCase.ENTRY_ORDER_COMPARATOR)
                .map(GetPublicScreenWatchUseCase::toEntryDTO)
                .toList();

        // 3. Navigation resolution derived in-memory from publishedEntries (eliminates duplicate episodes SQL)
        PublicScreenEntryDTO previousEntry = null;
        PublicScreenEntryDTO nextEntry = null;

        if (title.getStructure() == ScreenStructure.SERIES && entry.getType() == ScreenEntryType.EPISODE) {
            List<ScreenEntry> publishedEpisodes = publishedEntries.stream()
                    .filter(e -> e.getType() == ScreenEntryType.EPISODE
                            && e.getNumber() != null
                            && e.getNumber() > 0)
                    .sorted(Comparator.comparing(ScreenEntry::getNumber).thenComparing(ScreenEntry::getId))
                    .toList();
            int currentIndex = -1;
            for (int i = 0; i < publishedEpisodes.size(); i++) {
                if (publishedEpisodes.get(i).getId().equals(entry.getId())) {
                    currentIndex = i;
                    break;
                }
            }

            if (currentIndex > 0) {
                previousEntry = toEntryDTO(publishedEpisodes.get(currentIndex - 1));
            }
            if (currentIndex >= 0 && currentIndex < publishedEpisodes.size() - 1) {
                nextEntry = toEntryDTO(publishedEpisodes.get(currentIndex + 1));
            }
        }

        EffectiveScreenTimeline effectiveTimeline = entry.resolveEffectiveTimeline(title);

        // 4. Stage image accelerated direct delivery resolution
        String directStageImageUrl = null;
        if (entry.getThumbnailMediaAssetId() != null) {
            directStageImageUrl = stageImageDeliveryPort
                    .resolvePublicImageUrl(entry.getThumbnailMediaAssetId(), 600)
                    .orElse(null);
        } else if (title.getBackdropMediaAssetId() != null) {
            directStageImageUrl = stageImageDeliveryPort
                    .resolvePublicImageUrl(title.getBackdropMediaAssetId(), null)
                    .orElse(null);
        } else if (title.getPosterMediaAssetId() != null) {
            directStageImageUrl = stageImageDeliveryPort
                    .resolvePublicImageUrl(title.getPosterMediaAssetId(), null)
                    .orElse(null);
        }

        // 5. Public PUBLISHED WebVTT subtitles (fail-closed: PRIVATE/DRAFT/ARCHIVED/non-public Media excluded)
        List<PublicScreenSubtitleDTO> publicSubtitles = preResolvedSubtitles != null
                ? preResolvedSubtitles
                : resolvePublicSubtitles(title, entry);

        return new PublicScreenWatchDTO(
                title.getId(),
                title.getSlug(),
                title.getTitle(),
                title.getStructure(),
                title.getPresentation(),
                title.getPosterMediaAssetId(),
                title.getBackdropMediaAssetId(),
                entry.getId(),
                entry.getSlug(),
                entry.getType(),
                entry.getNumber(),
                entry.getTitle(),
                entry.getSynopsis(),
                entry.getDurationSeconds(),
                entry.getThumbnailMediaAssetId(),
                isPlayable,
                videoDeliveryUrl,
                videoMimeType,
                previousEntry,
                nextEntry,
                playlist,
                effectiveTimeline.introStartSeconds(),
                effectiveTimeline.introEndSeconds(),
                effectiveTimeline.hasIntro(),
                effectiveTimeline.outroStartSeconds(),
                effectiveTimeline.outroEndSeconds(),
                effectiveTimeline.hasOutro(),
                directStageImageUrl,
                publicSubtitles,
                videoProgressKey,
                hybridBootstrapManifestUrl,
                title.getSynopsis(),
                title.getReleaseYear(),
                title.getAiringStatus()
        );
    }

    private static String pinManifestUrlWithExpectedSource(String manifestUrl, String sourceIdentity) {
        String base = manifestUrl.trim();
        if (base.contains("expectedSource=")) {
            return base;
        }
        String sep = base.contains("?") ? "&" : "?";
        return base + sep + "expectedSource=" + URLEncoder.encode(sourceIdentity.trim(), StandardCharsets.UTF_8);
    }

    private List<PublicScreenSubtitleDTO> resolvePublicSubtitles(ScreenTitle title, ScreenEntry entry) {
        if (subtitleRepositoryPort == null || trackMediaContractPort == null) {
            return List.of();
        }
        List<ScreenEntrySubtitle> raw = subtitleRepositoryPort.findByScreenEntryId(entry.getId());
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ScreenEntrySubtitle> publicCandidates = new ArrayList<>();
        Set<UUID> subtitleAssetIds = new LinkedHashSet<>();
        for (ScreenEntrySubtitle sub : raw) {
            if (!sub.isPubliclyAvailable(title, entry) || sub.getSubtitleMediaAssetId() == null) {
                continue;
            }
            publicCandidates.add(sub);
            subtitleAssetIds.add(sub.getSubtitleMediaAssetId());
        }
        if (publicCandidates.isEmpty()) {
            return List.of();
        }

        Map<UUID, ActiveAssetVersionInfo> resolvedAssets;
        if (trackMediaContractPort.supportsBatchActiveAssetVersionLookup()) {
            Map<UUID, ActiveAssetVersionInfo> batched =
                    trackMediaContractPort.findActiveAssetVersions(subtitleAssetIds, "DOCUMENT");
            resolvedAssets = batched != null ? batched : Map.of();
        } else {
            resolvedAssets = new LinkedHashMap<>();
            for (UUID assetId : subtitleAssetIds) {
                trackMediaContractPort.findActiveAssetVersion(assetId, "DOCUMENT")
                        .ifPresent(info -> resolvedAssets.put(assetId, info));
            }
        }

        List<PublicScreenSubtitleDTO> result = new ArrayList<>();
        for (ScreenEntrySubtitle sub : publicCandidates) {
            ActiveAssetVersionInfo info = resolvedAssets.get(sub.getSubtitleMediaAssetId());
            if (info == null || !info.publicVisible()) {
                continue;
            }
            result.add(new PublicScreenSubtitleDTO(
                    sub.getId(),
                    sub.getLanguageCode(),
                    sub.getDisplayLabel(),
                    sub.isDefault(),
                    "/media/assets/" + sub.getSubtitleMediaAssetId() + "/content"
            ));
        }
        return List.copyOf(result);
    }

    private static PublicScreenEntryDTO toEntryDTO(ScreenEntry entry) {
        return new PublicScreenEntryDTO(
                entry.getId(),
                entry.getSlug(),
                entry.getType(),
                entry.getNumber(),
                entry.getTitle(),
                entry.getSynopsis(),
                entry.getDurationSeconds(),
                entry.getThumbnailMediaAssetId(),
                entry.getVideoMediaAssetId() != null
        );
    }
}
