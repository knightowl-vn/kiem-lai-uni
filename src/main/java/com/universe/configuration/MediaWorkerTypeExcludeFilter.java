package com.universe.configuration;

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Component-scan exclusion filter registered strictly when {@code kiemlai.runtime.role=MEDIA_WORKER}
 * (DEF-12). Eliminates Web/Auth/SMTP/Homepage/Novel/Narration/Wiki/Community/Interaction/Admin
 * controllers, schedulers, external clients, and thread pools from the dedicated Worker JVM while
 * preserving 100% of Media + Screen Worker callback beans, shared Clock/UUID ports, and zero impact
 * on {@code WEB_ONLY} or {@code LOCAL_DEV_INTEGRATED}.
 */
public class MediaWorkerTypeExcludeFilter extends TypeExcludeFilter {

    private static final List<String> EXCLUDED_PREFIXES = List.of(
            // Non-Worker bounded contexts
            "com.universe.admin.",
            "com.universe.community.",
            "com.universe.homepage.",
            "com.universe.identity.",
            "com.universe.interaction.",
            "com.universe.notification.",
            "com.universe.novel.",
            "com.universe.search.",
            "com.universe.wiki.",
            // Web-only controllers and non-Worker adapters inside shared/media/screen
            "com.universe.shared.entry.",
            "com.universe.shared.configuration.CloudinaryConfig",
            "com.universe.shared.infrastructure.cloudinary.",
            "com.universe.shared.messaging.",
            "com.universe.shared.outbox.",
            "com.universe.shared.web.",
            "com.universe.media.entry.",
            "com.universe.media.application.variant.",
            "com.universe.media.application.image.",
            "com.universe.media.application.video.",
            "com.universe.media.infrastructure.maintenance.",
            "com.universe.media.infrastructure.storage.cloudinary.",
            "com.universe.media.infrastructure.storage.r2homepage.",
            "com.universe.screen.entry.",
            "com.universe.screen.infrastructure.wiki.",
            "com.universe.screen.infrastructure.contract."
    );

    private static final List<String> EXCLUDED_CLASS_MARKERS = List.of(
            "MediaImageVariant",
            "MediaAssetContentDeliveryQuery",
            "MediaAssetCurrentMetadataQuery",
            "MediaPublicImageBatchDeliveryQuery",
            "GetMediaAssetContentUseCase",
            "GetMediaAssetCurrentMetadataUseCase",
            "PurgeDeletedMediaAssetUseCase",
            "PurgeExpiredDeletedMediaAssetsUseCase",
            "PurgeMediaAssetMetadataService",
            "ScreenEntryCharacter",
            "ScreenFranchise",
            "ScreenTrackVisibilityTransition",
            "TrackVisibilityTransition",
            "ScreenTrackTransitionHeartbeatSupervisor",
            "GetAvailableScreenTitlesUseCase",
            "GetPublicScreen",
            "GetScreenHybridPlaybackUseCase",
            "GetScreenEntryDetailUseCase",
            "GetScreenEntryListUseCase",
            "GetScreenTitleDetailUseCase",
            "GetScreenTitleListUseCase",
            "ListPublicScreen",
            "SearchPublishedScreenTitlesUseCase",
            "SearchScreenAdminWikiCharactersUseCase",
            "PublicScreenCharacter",
            "GetAdminScreenEntryCharactersUseCase",
            "ReplaceScreenEntryCharactersUseCase",
            "ScreenImageMediaAdapter",
            "ScreenCatalogImageDeliveryAdapter",
            "ScreenStageImageDeliveryAdapter",
            "ManageScreenFranchise",
            "ManageScreenEntryCharacters",
            "ManageScreenBulkEpisodeIntakeUseCase",
            "ManageScreenMediaOperationsUseCase",
            "AdminScreen",
            "PublicScreen"
    );

    @Override
    public boolean match(MetadataReader metadataReader, MetadataReaderFactory metadataReaderFactory)
            throws IOException {
        String className = metadataReader.getClassMetadata().getClassName();
        if (className == null || !className.startsWith("com.universe.")) {
            return false;
        }
        for (String prefix : EXCLUDED_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        if (className.startsWith("com.universe.media.") || className.startsWith("com.universe.screen.")) {
            for (String marker : EXCLUDED_CLASS_MARKERS) {
                if (className.contains(marker)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        return o != null && getClass() == o.getClass();
    }

    @Override
    public int hashCode() {
        return Objects.hash(getClass());
    }
}
