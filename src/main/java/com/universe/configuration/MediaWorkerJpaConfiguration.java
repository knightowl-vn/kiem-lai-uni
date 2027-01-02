package com.universe.configuration;

import com.universe.media.infrastructure.persistence.MediaAssetJpaEntity;
import com.universe.media.infrastructure.persistence.MediaAssetVersionJpaEntity;
import com.universe.media.infrastructure.persistence.MediaHlsAudioBindingHistoryJpaEntity;
import com.universe.media.infrastructure.persistence.MediaHlsPackageRenditionRefJpaEntity;
import com.universe.media.infrastructure.persistence.MediaHlsTrackPackageJpaEntity;
import com.universe.media.infrastructure.persistence.MediaHlsTrackRevocationOutboxJpaEntity;
import com.universe.media.infrastructure.persistence.MediaHlsVideoRenditionJpaEntity;
import com.universe.media.infrastructure.persistence.MediaSourceIntakeJpaEntity;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackageJpaEntity;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobJpaEntity;
import com.universe.media.infrastructure.persistence.MediaWorkerNodeJpaEntity;
import com.universe.media.infrastructure.persistence.StorageKeyAllocationJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntryAudioTrackJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntryJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntrySubtitleJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntryVideoReplacementJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenTitleJpaEntity;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * Worker-scoped JPA repository and entity registration active strictly when
 * {@code kiemlai.runtime.role=MEDIA_WORKER} (DEF-12).
 *
 * <p>Replaces Spring Boot's root-package unscoped scan (which previously instantiated 76 JPA
 * repositories and 72 entities across all monolith modules) with strictly the 17 tables granted
 * to the least-privilege Worker MySQL account while keeping {@code ddl-auto=validate} active.
 */
@Configuration
@Conditional(MediaWorkerRoleCondition.class)
@EntityScan(basePackageClasses = {
        // 12 granted Media tables
        MediaWorkerNodeJpaEntity.class,
        MediaSourceIntakeJpaEntity.class,
        MediaAssetJpaEntity.class,
        MediaAssetVersionJpaEntity.class,
        StorageKeyAllocationJpaEntity.class,
        MediaVideoPackagingJobJpaEntity.class,
        MediaVideoHlsPackageJpaEntity.class,
        MediaHlsTrackPackageJpaEntity.class,
        MediaHlsVideoRenditionJpaEntity.class,
        MediaHlsPackageRenditionRefJpaEntity.class,
        MediaHlsAudioBindingHistoryJpaEntity.class,
        MediaHlsTrackRevocationOutboxJpaEntity.class,
        // 5 granted Screen tables
        ScreenTitleJpaEntity.class,
        ScreenEntryJpaEntity.class,
        ScreenEntryAudioTrackJpaEntity.class,
        ScreenEntrySubtitleJpaEntity.class,
        ScreenEntryVideoReplacementJpaEntity.class
})
@EnableJpaRepositories(
        basePackages = {
                "com.universe.media.infrastructure.persistence",
                "com.universe.screen.infrastructure.persistence"
        },
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = ".*(MediaImageVariant|MediaAssetContentDeliveryQuery|MediaAssetCurrentMetadataQuery|MediaPublicImageBatchDeliveryQuery|ScreenEntryCharacter|ScreenFranchise|ScreenTrackVisibilityTransition).*"
        )
)
public class MediaWorkerJpaConfiguration {
}
