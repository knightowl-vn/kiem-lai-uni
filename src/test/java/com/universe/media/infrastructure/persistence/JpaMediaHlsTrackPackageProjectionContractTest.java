package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JpaMediaHlsTrackPackageProjectionContractTest {

    @Test
    @DisplayName("AUD-16A: SpringDataMediaHlsTrackPackageJpaRepository.findReadyPackageMetadata JPQL explicitly omits artifactsManifestJson and filters sourceVersionNumber in SQL")
    void findReadyPackageMetadataJpqlExcludesHeavyArtifactsManifestAndFiltersVersion() throws Exception {
        Method method = SpringDataMediaHlsTrackPackageJpaRepository.class.getMethod(
                "findReadyPackageMetadata", String.class, int.class, String.class, String.class
        );
        Query query = method.getAnnotation(Query.class);
        assertThat(query).isNotNull();
        String jpqlLower = query.value().toLowerCase(Locale.ROOT);

        assertThat(jpqlLower)
                .contains("select")
                .contains("p.sourceversionnumber = :sourceversionnumber")
                .contains("p.status = 'ready'")
                .contains("order by p.readyat desc, p.id asc")
                .doesNotContain("artifactsmanifestjson")
                .doesNotContain("artifacts_manifest_json");

        // Projection interface itself MUST NOT declare getArtifactsManifestJson
        List<String> projectionMethods = java.util.Arrays.stream(
                SpringDataMediaHlsTrackPackageJpaRepository.MediaHlsTrackPackageMetadataProjection.class.getMethods()
        ).map(Method::getName).toList();
        assertThat(projectionMethods).doesNotContain("getArtifactsManifestJson");
    }

    @Test
    @DisplayName("AUD-16A: JpaMediaHlsTrackPackageAdapter.findReadyPackage routes strictly to lightweight metadata projection without loading full entity")
    void adapterFindReadyPackageUsesLightweightProjectionOnly() {
        SpringDataMediaHlsTrackPackageJpaRepository pkgRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepo = mock(SpringDataMediaHlsTrackRevocationOutboxJpaRepository.class);
        JpaMediaHlsTrackPackageAdapter adapter = new JpaMediaHlsTrackPackageAdapter(pkgRepo, outboxRepo);

        UUID pkgId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-08T10:00:00Z");

        SpringDataMediaHlsTrackPackageJpaRepository.MediaHlsTrackPackageMetadataProjection proj =
                mock(SpringDataMediaHlsTrackPackageJpaRepository.MediaHlsTrackPackageMetadataProjection.class);
        when(proj.getId()).thenReturn(pkgId.toString());
        when(proj.getAssetId()).thenReturn(assetId.toString());
        when(proj.getSourceVersionId()).thenReturn(verId.toString());
        when(proj.getSourceVersionNumber()).thenReturn(1);
        when(proj.getPackageUuid()).thenReturn(pkgUuid.toString());
        when(proj.getPackageMode()).thenReturn("VIDEO_ONLY");
        when(proj.getStorageDestination()).thenReturn("PUBLIC_HLS");
        when(proj.getStorageProviderId()).thenReturn("cloudflare-r2");
        when(proj.getStorageBucketName()).thenReturn("public-hls");
        when(proj.getBasePrefix()).thenReturn("hls/v/p");
        when(proj.getEntryManifestKey()).thenReturn("hls/v/p/master.m3u8");
        when(proj.getEntryManifestSha256()).thenReturn("a".repeat(64));
        when(proj.getSegmentDurationSeconds()).thenReturn(6);
        when(proj.getDurationSeconds()).thenReturn(1200.0);
        when(proj.getRenditionsJson()).thenReturn("[{\"name\":\"1080p\"}]");
        when(proj.getTotalSizeBytes()).thenReturn(1024000L);
        when(proj.getObjectCount()).thenReturn(120);
        when(proj.getStatus()).thenReturn("READY");
        when(proj.getCreatedAt()).thenReturn(now);
        when(proj.getVerifiedAt()).thenReturn(now);
        when(proj.getReadyAt()).thenReturn(now);

        when(pkgRepo.findReadyPackageMetadata(assetId.toString(), 1, "VIDEO_ONLY", "PUBLIC_HLS"))
                .thenReturn(List.of(proj));

        TrackPackageRecord record = adapter.findReadyPackage(
                assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        ).orElseThrow();

        assertThat(record.id()).isEqualTo(pkgId);
        assertThat(record.entryManifestKey()).isEqualTo("hls/v/p/master.m3u8");
        assertThat(record.renditionsJson()).isEqualTo("[{\"name\":\"1080p\"}]");
        assertThat(record.artifactsManifestJson()).isNull();

        verify(pkgRepo, times(1)).findReadyPackageMetadata(assetId.toString(), 1, "VIDEO_ONLY", "PUBLIC_HLS");
        verify(pkgRepo, never()).findReadyPackages(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("CP03-R3/R4: Batch findReadyPackageMetadataByAssetIds JPQL omits artifactsManifestJson and routes cleanly")
    void batchFindReadyPackageMetadataJpqlExcludesArtifactsManifest() throws Exception {
        Method method = SpringDataMediaHlsTrackPackageJpaRepository.class.getMethod(
                "findReadyPackageMetadataByAssetIds", Collection.class, String.class, String.class
        );
        Query query = method.getAnnotation(Query.class);
        assertThat(query).isNotNull();
        String jpqlLower = query.value().toLowerCase(Locale.ROOT);

        assertThat(jpqlLower)
                .contains("select")
                .contains("p.assetid in :assetids")
                .contains("p.status = 'ready'")
                .contains("order by p.readyat desc, p.id asc")
                .doesNotContain("artifactsmanifestjson")
                .doesNotContain("artifacts_manifest_json");
    }
}
