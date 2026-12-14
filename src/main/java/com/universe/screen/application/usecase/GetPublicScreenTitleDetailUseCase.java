package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenEntryDTO;
import com.universe.screen.application.dto.PublicScreenFranchiseDTO;
import com.universe.screen.application.dto.PublicScreenFranchiseInstallmentDTO;
import com.universe.screen.application.dto.PublicScreenTitleDetailDTO;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseMembershipRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseRepositoryPort;
import com.universe.screen.application.ports.ScreenStageImageDeliveryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenVideoDeliveryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenFranchise;
import com.universe.screen.domain.ScreenFranchiseMembership;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
 * Public query use case for retrieving full details of a published Screen title.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Only {@link com.universe.screen.domain.ScreenPublicationStatus#PUBLISHED} titles resolve;</li>
 *   <li>Unknown, DRAFT, and ARCHIVED titles throw {@link PublishedScreenTitleNotFoundException};</li>
 *   <li>Only {@code PUBLISHED} entries are retrieved;</li>
 *   <li>Entries adhere to deterministic ordering contract;</li>
 *   <li>Franchise navigation queries only {@code PUBLISHED} sibling installments ordered by {@code displayOrder};</li>
 *   <li>Zero exposure of unpublished content, storage keys, or internal infrastructure.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class GetPublicScreenTitleDetailUseCase {

    private final ScreenTitleRepositoryPort titleRepositoryPort;
    private final ScreenEntryRepositoryPort entryRepositoryPort;
    private final ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepositoryPort;
    private final ScreenFranchiseRepositoryPort franchiseRepositoryPort;
    private final ScreenVideoDeliveryPort videoDeliveryPort;
    private final ScreenStageImageDeliveryPort stageImageDeliveryPort;
    private final GetScreenHybridPlaybackUseCase hybridPlaybackUseCase;

    public GetPublicScreenTitleDetailUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepositoryPort,
            ScreenFranchiseRepositoryPort franchiseRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                franchiseMembershipRepositoryPort,
                franchiseRepositoryPort,
                videoDeliveryPort,
                (assetId, targetWidth) -> Optional.empty(),
                (GetScreenHybridPlaybackUseCase) null
        );
    }

    public GetPublicScreenTitleDetailUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepositoryPort,
            ScreenFranchiseRepositoryPort franchiseRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                franchiseMembershipRepositoryPort,
                franchiseRepositoryPort,
                videoDeliveryPort,
                stageImageDeliveryPort,
                (GetScreenHybridPlaybackUseCase) null
        );
    }

    @Autowired
    public GetPublicScreenTitleDetailUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepositoryPort,
            ScreenFranchiseRepositoryPort franchiseRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort,
            ObjectProvider<GetScreenHybridPlaybackUseCase> hybridPlaybackUseCaseProvider
    ) {
        this(
                titleRepositoryPort,
                entryRepositoryPort,
                franchiseMembershipRepositoryPort,
                franchiseRepositoryPort,
                videoDeliveryPort,
                stageImageDeliveryPort,
                hybridPlaybackUseCaseProvider != null ? hybridPlaybackUseCaseProvider.getIfAvailable() : null
        );
    }

    public GetPublicScreenTitleDetailUseCase(
            ScreenTitleRepositoryPort titleRepositoryPort,
            ScreenEntryRepositoryPort entryRepositoryPort,
            ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepositoryPort,
            ScreenFranchiseRepositoryPort franchiseRepositoryPort,
            ScreenVideoDeliveryPort videoDeliveryPort,
            ScreenStageImageDeliveryPort stageImageDeliveryPort,
            GetScreenHybridPlaybackUseCase hybridPlaybackUseCase
    ) {
        this.titleRepositoryPort = Objects.requireNonNull(titleRepositoryPort, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepositoryPort = Objects.requireNonNull(entryRepositoryPort, "ScreenEntryRepositoryPort cannot be null.");
        this.franchiseMembershipRepositoryPort = Objects.requireNonNull(franchiseMembershipRepositoryPort, "ScreenFranchiseMembershipRepositoryPort cannot be null.");
        this.franchiseRepositoryPort = Objects.requireNonNull(franchiseRepositoryPort, "ScreenFranchiseRepositoryPort cannot be null.");
        this.videoDeliveryPort = Objects.requireNonNull(videoDeliveryPort, "ScreenVideoDeliveryPort cannot be null.");
        this.stageImageDeliveryPort = Objects.requireNonNull(stageImageDeliveryPort, "ScreenStageImageDeliveryPort cannot be null.");
        this.hybridPlaybackUseCase = hybridPlaybackUseCase;
    }

    public PublicScreenTitleDetailDTO execute(String titleSlug) {
        if (titleSlug == null || titleSlug.isBlank()) {
            throw new PublishedScreenTitleNotFoundException(titleSlug);
        }

        String normalizedSlug = titleSlug.trim().toLowerCase(Locale.ROOT);
        ScreenTitle title = titleRepositoryPort.findPublishedBySlug(normalizedSlug)
                .orElseThrow(() -> new PublishedScreenTitleNotFoundException(titleSlug));

        List<ScreenEntry> publishedEntries = entryRepositoryPort.findPublishedByTitleId(title.getId());
        Integer latestPublishedEpisodeNumber = title.getStructure() == ScreenStructure.SERIES
                ? computeLatestPublishedEpisodeNumber(publishedEntries)
                : null;
        List<ScreenEntry> sortedScreenEntries = publishedEntries.stream()
                .sorted(ENTRY_ORDER_COMPARATOR)
                .toList();

        // 1. Identify default main entry (used for single-entry fallback only when batch ports are unstubbed in unit tests)
        ScreenEntry defaultMainEntry = sortedScreenEntries.stream()
                .filter(e -> isEligibleMainEntry(title.getStructure(), e))
                .findFirst()
                .orElse(null);

        // 2. Authoritatively resolve truthful playability across ALL published entries in bounded O(1) batched queries
        // (CP03-R3: never fabricate playable = (videoMediaAssetId != null) for non-default entries; zero N+1 queries).
        Set<UUID> playableEntryIds = resolvePlayableEntryIds(title, sortedScreenEntries, defaultMainEntry);

        List<PublicScreenEntryDTO> sortedEntries = sortedScreenEntries.stream()
                .map(e -> toEntryDTO(e, playableEntryIds.contains(e.getId())))
                .toList();

        List<PublicScreenFranchiseDTO> franchises = resolveFranchiseNavigation(title);

        Integer averageDurationMinutes = calculateAverageDurationMinutes(title.getStructure(), publishedEntries);

        String directPosterUrl = null;
        if (title.getPosterMediaAssetId() != null) {
            directPosterUrl = stageImageDeliveryPort
                    .resolvePublicImageUrl(title.getPosterMediaAssetId(), 300, true)
                    .orElse(null);
        }

        String directBackdropUrl = null;
        if (title.getBackdropMediaAssetId() != null) {
            directBackdropUrl = stageImageDeliveryPort
                    .resolvePublicImageUrl(title.getBackdropMediaAssetId(), 1200, true)
                    .orElse(null);
        }

        return new PublicScreenTitleDetailDTO(
                title.getId(),
                title.getSlug(),
                title.getTitle(),
                title.getOriginalTitle(),
                title.getSynopsis(),
                title.getStructure(),
                title.getPresentation(),
                title.getPosterMediaAssetId(),
                title.getBackdropMediaAssetId(),
                title.getPublishedAt(),
                latestPublishedEpisodeNumber,
                title.getTotalEpisodeCount(),
                sortedEntries,
                franchises,
                title.getAiringStatus(),
                title.getReleaseYear(),
                title.getCountry(),
                title.getOriginalAuthor(),
                title.getDirector(),
                title.getProductionStudio(),
                averageDurationMinutes,
                directPosterUrl,
                directBackdropUrl
        );
    }

    /**
     * Dynamically computes the display duration in whole minutes from published entries:
     * <ul>
     *   <li>SERIES: Average of published EPISODE entries with durationSeconds > 0, rounded to nearest whole minute;</li>
     *   <li>FEATURE: Duration of published FEATURE entry with durationSeconds > 0, rounded to nearest whole minute;</li>
     *   <li>SPECIAL and TRAILER entries are strictly excluded;</li>
     *   <li>Returns null if no valid positive duration entry exists.</li>
     * </ul>
     */
    public static Integer calculateAverageDurationMinutes(ScreenStructure structure, List<ScreenEntry> publishedEntries) {
        if (structure == null || publishedEntries == null || publishedEntries.isEmpty()) {
            return null;
        }

        if (structure == ScreenStructure.FEATURE) {
            return publishedEntries.stream()
                    .filter(e -> e.getType() == ScreenEntryType.FEATURE)
                    .map(ScreenEntry::getDurationSeconds)
                    .filter(d -> d != null && d > 0)
                    .findFirst()
                    .map(d -> (int) Math.round(d / 60.0))
                    .orElse(null);
        } else if (structure == ScreenStructure.SERIES) {
            List<Long> episodeDurations = publishedEntries.stream()
                    .filter(e -> e.getType() == ScreenEntryType.EPISODE)
                    .map(ScreenEntry::getDurationSeconds)
                    .filter(d -> d != null && d > 0)
                    .toList();

            if (episodeDurations.isEmpty()) {
                return null;
            }

            double avgSeconds = episodeDurations.stream().mapToLong(Long::longValue).average().orElse(0.0);
            return (int) Math.round(avgSeconds / 60.0);
        }

        return null;
    }

    private List<PublicScreenFranchiseDTO> resolveFranchiseNavigation(ScreenTitle currentTitle) {
        List<ScreenFranchiseMembership> memberships = franchiseMembershipRepositoryPort.findByTitleId(currentTitle.getId());
        if (memberships.isEmpty()) {
            return List.of();
        }

        List<UUID> franchiseIds = memberships.stream()
                .map(ScreenFranchiseMembership::getFranchiseId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        if (franchiseIds.isEmpty()) {
            return List.of();
        }

        Map<UUID, ScreenFranchise> franchisesById = new LinkedHashMap<>();
        if (franchiseRepositoryPort.supportsBatchFindByIds()) {
            Map<UUID, ScreenFranchise> batch = franchiseRepositoryPort.findByIds(franchiseIds);
            if (batch != null) {
                franchisesById.putAll(batch);
            }
        } else {
            for (UUID franchiseId : franchiseIds) {
                franchiseRepositoryPort.findById(franchiseId)
                        .ifPresent(franchise -> franchisesById.put(franchiseId, franchise));
            }
        }

        List<UUID> resolvedFranchiseIds = franchiseIds.stream()
                .filter(franchisesById::containsKey)
                .toList();
        if (resolvedFranchiseIds.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<ScreenTitle>> siblingsByFranchiseId = new LinkedHashMap<>();
        if (titleRepositoryPort.supportsBatchFindPublishedByFranchiseIds()) {
            Map<UUID, List<ScreenTitle>> batch = titleRepositoryPort.findPublishedByFranchiseIds(resolvedFranchiseIds);
            if (batch != null) {
                siblingsByFranchiseId.putAll(batch);
            }
        } else {
            for (UUID franchiseId : resolvedFranchiseIds) {
                siblingsByFranchiseId.put(franchiseId, titleRepositoryPort.findPublishedByFranchiseId(franchiseId));
            }
        }

        List<PublicScreenFranchiseDTO> franchiseDTOs = new ArrayList<>();
        for (UUID franchiseId : resolvedFranchiseIds) {
            ScreenFranchise franchise = franchisesById.get(franchiseId);
            if (franchise == null) {
                continue;
            }

            List<ScreenTitle> siblingTitles = siblingsByFranchiseId.getOrDefault(franchiseId, List.of());

            List<PublicScreenFranchiseInstallmentDTO> installments = siblingTitles.stream()
                    .map(s -> new PublicScreenFranchiseInstallmentDTO(
                            s.getId(),
                            s.getSlug(),
                            s.getTitle(),
                            s.getStructure(),
                            s.getPresentation(),
                            s.getId().equals(currentTitle.getId())
                    ))
                    .toList();

            if (!installments.isEmpty()) {
                franchiseDTOs.add(new PublicScreenFranchiseDTO(
                        franchise.getId(),
                        franchise.getName(),
                        franchise.getSlug(),
                        installments
                ));
            }
        }

        return List.copyOf(franchiseDTOs);
    }

    private Set<UUID> resolvePlayableEntryIds(
            ScreenTitle title,
            List<ScreenEntry> sortedScreenEntries,
            ScreenEntry defaultMainEntry
    ) {
        List<ScreenEntry> entriesWithVideo = sortedScreenEntries.stream()
                .filter(e -> e.getVideoMediaAssetId() != null)
                .toList();
        if (entriesWithVideo.isEmpty()) {
            return Set.of();
        }

        Set<UUID> playableEntryIds = new LinkedHashSet<>();

        // Step A: Progressive MP4 resolution in ONE single batch query (falls back to default entry only on mock ports)
        if (videoDeliveryPort.supportsBatchPlaybackDeliveryLookup()) {
            Set<UUID> videoAssetIds = new LinkedHashSet<>();
            for (ScreenEntry e : entriesWithVideo) {
                videoAssetIds.add(e.getVideoMediaAssetId());
            }
            Map<UUID, com.universe.screen.application.dto.ScreenPlaybackDeliveryInfo> playableMp4 =
                    videoDeliveryPort.resolvePlaybackDeliveries(videoAssetIds);
            if (playableMp4 != null && !playableMp4.isEmpty()) {
                for (ScreenEntry e : entriesWithVideo) {
                    if (playableMp4.containsKey(e.getVideoMediaAssetId())) {
                        playableEntryIds.add(e.getId());
                    }
                }
            }
        } else if (defaultMainEntry != null && defaultMainEntry.getVideoMediaAssetId() != null) {
            if (videoDeliveryPort.resolvePlaybackDelivery(defaultMainEntry.getVideoMediaAssetId()).isPresent()) {
                playableEntryIds.add(defaultMainEntry.getId());
            }
        }

        // Step B: Hybrid HLS-only readiness for remaining entries with attached video (bounded O(1) batched queries)
        List<ScreenEntry> hlsCandidates = entriesWithVideo.stream()
                .filter(e -> !playableEntryIds.contains(e.getId()))
                .toList();
        if (!hlsCandidates.isEmpty() && hybridPlaybackUseCase != null) {
            if (hybridPlaybackUseCase.supportsBatchPublicPlaybackReadiness()) {
                Set<UUID> hlsReady = hybridPlaybackUseCase.findPublicPlaybackReadyEntryIds(title, hlsCandidates);
                if (hlsReady != null) {
                    playableEntryIds.addAll(hlsReady);
                }
            } else if (defaultMainEntry != null
                    && !playableEntryIds.contains(defaultMainEntry.getId())
                    && defaultMainEntry.getVideoMediaAssetId() != null
                    && hybridPlaybackUseCase.isPublicPlaybackReadyForLoadedEntry(title, defaultMainEntry)) {
                playableEntryIds.add(defaultMainEntry.getId());
            }
        }

        return playableEntryIds;
    }

    private static Integer computeLatestPublishedEpisodeNumber(List<ScreenEntry> publishedEntries) {
        if (publishedEntries == null || publishedEntries.isEmpty()) {
            return null;
        }
        return publishedEntries.stream()
                .filter(e -> e.getType() == ScreenEntryType.EPISODE)
                .map(ScreenEntry::getNumber)
                .filter(n -> n != null && n > 0)
                .max(Integer::compareTo)
                .orElse(null);
    }

    private static boolean isEligibleMainEntry(ScreenStructure structure, ScreenEntry entry) {
        if (structure == null || entry == null || entry.getType() == null) {
            return false;
        }
        if (structure == ScreenStructure.SERIES) {
            return entry.getType() == ScreenEntryType.EPISODE;
        } else if (structure == ScreenStructure.FEATURE) {
            return entry.getType() == ScreenEntryType.FEATURE;
        }
        return false;
    }

    private static PublicScreenEntryDTO toEntryDTO(ScreenEntry entry, boolean playable) {
        return new PublicScreenEntryDTO(
                entry.getId(),
                entry.getSlug(),
                entry.getType(),
                entry.getNumber(),
                entry.getTitle(),
                entry.getSynopsis(),
                entry.getDurationSeconds(),
                entry.getThumbnailMediaAssetId(),
                playable
        );
    }

    /**
     * Deterministic total ordering comparator for public entry listing:
     * 1. Entry type grouping: EPISODE/FEATURE (1) -> SPECIAL (2) -> TRAILER (3);
     * 2. Number ascending (nulls last);
     * 3. ID ascending tie-breaker.
     */
    static final Comparator<ScreenEntry> ENTRY_ORDER_COMPARATOR = Comparator
            .comparingInt(GetPublicScreenTitleDetailUseCase::typeOrder)
            .thenComparing(ScreenEntry::getNumber, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ScreenEntry::getId);

    private static int typeOrder(ScreenEntry entry) {
        if (entry.getType() == null) {
            return 99;
        }
        return switch (entry.getType()) {
            case EPISODE, FEATURE -> 1;
            case SPECIAL -> 2;
            case TRAILER -> 3;
        };
    }
}
