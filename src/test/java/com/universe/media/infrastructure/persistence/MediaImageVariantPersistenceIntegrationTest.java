package com.universe.media.infrastructure.persistence;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ImageVariantSpec;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaImageVariant;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageLocation;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        MediaAssetPersistenceAdapter.class,
        MediaAssetVersionPersistenceAdapter.class,
        MediaImageVariantPersistenceAdapter.class
})
class MediaImageVariantPersistenceIntegrationTest {

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MediaAssetPersistenceAdapter assetAdapter;

    @Autowired
    private MediaAssetVersionPersistenceAdapter versionAdapter;

    @Autowired
    private MediaImageVariantPersistenceAdapter variantAdapter;

    @Autowired
    private SpringDataMediaAssetVersionJpaRepository versionRepository;

    private final List<UUID> createdAssetIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (UUID assetId : createdAssetIds) {
            jdbcTemplate.update("DELETE FROM media_image_variants WHERE version_id IN (SELECT id FROM media_asset_versions WHERE asset_id = ?)", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
        }
        createdAssetIds.clear();
    }

    @Test
    @DisplayName("persists and retrieves MediaImageVariant via adapter with full roundtrip mapping")
    void shouldPersistAndRetrieveMediaImageVariantViaAdapter() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        Instant now = Instant.now();

        // 1. Seed parent asset and version
        MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now);
        assetAdapter.save(asset);

        MediaAssetVersion version = MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                StorageLocation.of("local", "objects/source-1.jpg"),
                null,
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/jpeg"),
                100000L,
                "cover.jpg",
                now
        );
        versionAdapter.save(version);

        // 2. Persist derivative variant
        ImageVariantSpec spec = ImageVariantSpec.of(300);
        StorageLocation variantLocation = StorageLocation.of("local", "objects/variants/w300.jpg");
        ContentHash variantHash = ContentHash.of("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2");
        MimeType variantMime = MimeType.of("image/jpeg");

        MediaImageVariant variant = MediaImageVariant.create(
                variantId,
                versionId,
                spec,
                variantLocation,
                variantHash,
                variantMime,
                25000L,
                300,
                450,
                now
        );

        MediaImageVariant saved = variantAdapter.save(variant);
        assertThat(saved).isNotNull();

        // 3. Find by versionId and variantKey
        Optional<MediaImageVariant> found = variantAdapter.findByVersionIdAndVariantKey(versionId, "w300");
        assertThat(found).isPresent();
        MediaImageVariant loaded = found.get();
        assertThat(loaded.getId()).isEqualTo(variantId);
        assertThat(loaded.getVersionId()).isEqualTo(versionId);
        assertThat(loaded.getVariantKey()).isEqualTo("w300");
        assertThat(loaded.getTargetWidth()).isEqualTo(300);
        assertThat(loaded.getStorageLocation()).isEqualTo(variantLocation);
        assertThat(loaded.getContentHash()).isEqualTo(variantHash);
        assertThat(loaded.getMimeType()).isEqualTo(variantMime);
        assertThat(loaded.getSizeBytes()).isEqualTo(25000L);
        assertThat(loaded.getWidth()).isEqualTo(300);
        assertThat(loaded.getHeight()).isEqualTo(450);

        // 4. Check existence queries
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, "w300")).isTrue();
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, "w800")).isFalse();
        assertThat(variantAdapter.existsByStorageLocation(variantLocation)).isTrue();
        assertThat(variantAdapter.existsByStorageLocation(StorageLocation.of("local", "objects/variants/nonexistent.jpg"))).isFalse();
    }

    @Test
    @DisplayName("persists and retrieves variant with actual width smaller than targetWidth (proportional resize)")
    void shouldPersistAndRetrieveVariantWithActualWidthSmallerThanTargetWidth() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        Instant now = Instant.now();

        assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now));
        versionAdapter.save(MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                StorageLocation.of("local", "objects/source-smaller.jpg"),
                null,
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/jpeg"),
                100000L,
                "cover.jpg",
                now
        ));

        // Create variant with targetWidth 800 and actual width 640
        ImageVariantSpec spec = ImageVariantSpec.of(800);
        StorageLocation variantLocation = StorageLocation.of("local", "objects/variants/w800.jpg");
        ContentHash variantHash = ContentHash.of("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2");
        MimeType variantMime = MimeType.of("image/jpeg");

        MediaImageVariant variant = MediaImageVariant.create(
                variantId,
                versionId,
                spec,
                variantLocation,
                variantHash,
                variantMime,
                40000L,
                640,
                960,
                now
        );

        MediaImageVariant saved = variantAdapter.save(variant);
        assertThat(saved).isNotNull();

        Optional<MediaImageVariant> found = variantAdapter.findByVersionIdAndVariantKey(versionId, "w800");
        assertThat(found).isPresent();
        MediaImageVariant loaded = found.get();
        assertThat(loaded.getId()).isEqualTo(variantId);
        assertThat(loaded.getTargetWidth()).isEqualTo(800);
        assertThat(loaded.getWidth()).isEqualTo(640);
        assertThat(loaded.getHeight()).isEqualTo(960);
    }

    @Test
    @DisplayName("enforces UNIQUE(version_id, variant_key) constraint in database")
    void shouldEnforceUniqueVersionAndVariantKeyConstraint() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now();

        assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now));
        versionAdapter.save(MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                StorageLocation.of("local", "objects/source-2.jpg"),
                null,
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/jpeg"),
                100000L,
                "cover.jpg",
                now
        ));

        // Save first variant with w300
        variantAdapter.save(MediaImageVariant.create(
                UUID.randomUUID(),
                versionId,
                ImageVariantSpec.of(300),
                StorageLocation.of("local", "objects/variants/w300-1.jpg"),
                ContentHash.of("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"),
                MimeType.of("image/jpeg"),
                20000L,
                300,
                450,
                now
        ));

        // Try to save second variant for SAME version with same w300 key
        MediaImageVariant duplicateKeyVariant = MediaImageVariant.create(
                UUID.randomUUID(),
                versionId,
                ImageVariantSpec.of(300),
                StorageLocation.of("local", "objects/variants/w300-2.jpg"),
                ContentHash.of("b1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"),
                MimeType.of("image/jpeg"),
                21000L,
                300,
                450,
                now
        );

        assertThatThrownBy(() -> variantAdapter.save(duplicateKeyVariant))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("allows multiple virtual variants to be persisted with NULL storage provider/key and independent public URLs")
    void shouldAllowMultipleVirtualVariantsWithNullStorageLocation() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now();

        assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now));
        StorageLocation sourceLocation = StorageLocation.of("cloudinary", "kiemlai/wiki/covers/great-ruler");
        versionAdapter.save(MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                sourceLocation,
                "https://res.cloudinary.com/test/image/upload/v1/kiemlai/wiki/covers/great-ruler.webp",
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/webp"),
                100000L,
                "cover.webp",
                now
        ));

        // Save variant w300 with publicUrl and null storage location
        UUID v1Id = UUID.randomUUID();
        String url300 = "https://res.cloudinary.com/test/image/upload/c_scale,w_300/kiemlai/wiki/covers/great-ruler.webp";
        MediaImageVariant var300 = MediaImageVariant.createExternal(
                v1Id,
                versionId,
                ImageVariantSpec.of(300),
                url300,
                MimeType.of("image/webp"),
                now
        );
        MediaImageVariant saved300 = variantAdapter.save(var300);
        assertThat(saved300).isNotNull();

        // Save variant w800 with publicUrl and null storage location
        UUID v2Id = UUID.randomUUID();
        String url800 = "https://res.cloudinary.com/test/image/upload/c_scale,w_800/kiemlai/wiki/covers/great-ruler.webp";
        MediaImageVariant var800 = MediaImageVariant.createExternal(
                v2Id,
                versionId,
                ImageVariantSpec.of(800),
                url800,
                MimeType.of("image/webp"),
                now
        );
        MediaImageVariant saved800 = variantAdapter.save(var800);
        assertThat(saved800).isNotNull();

        // Verify both variants round-trip with their respective publicUrl and NULL storageLocation
        Optional<MediaImageVariant> loaded300 = variantAdapter.findByVersionIdAndVariantKey(versionId, "w300");
        assertThat(loaded300).isPresent();
        assertThat(loaded300.get().getPublicUrl()).isEqualTo(url300);
        assertThat(loaded300.get().getStorageLocation()).isNull();
        assertThat(loaded300.get().isVirtual()).isTrue();
        assertThat(loaded300.get().getContentHash()).isNull();
        assertThat(loaded300.get().getSizeBytes()).isNull();

        Optional<MediaImageVariant> loaded800 = variantAdapter.findByVersionIdAndVariantKey(versionId, "w800");
        assertThat(loaded800).isPresent();
        assertThat(loaded800.get().getPublicUrl()).isEqualTo(url800);
        assertThat(loaded800.get().getStorageLocation()).isNull();
        assertThat(loaded800.get().isVirtual()).isTrue();
    }

    @Test
    @DisplayName("enforces foreign key ON DELETE RESTRICT from media_asset_versions")
    void shouldEnforceForeignKeyRestrictOnParentVersionDelete() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now();

        assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now));
        versionAdapter.save(MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                StorageLocation.of("local", "objects/source-3.jpg"),
                null,
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/jpeg"),
                100000L,
                "cover.jpg",
                now
        ));

        variantAdapter.save(MediaImageVariant.create(
                UUID.randomUUID(),
                versionId,
                ImageVariantSpec.of(300),
                StorageLocation.of("local", "objects/variants/w300-3.jpg"),
                ContentHash.of("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"),
                MimeType.of("image/jpeg"),
                20000L,
                300,
                450,
                now
        ));

        // Attempting to delete the parent version directly via repository must fail with FK restriction
        assertThatThrownBy(() -> versionRepository.deleteById(versionId.toString()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("enforces exact, case-sensitive and whitespace-sensitive variant_key lookup in database")
    void shouldEnforceExactCaseSensitiveAndWhitespaceSensitiveVariantKeyLookup() {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now();

        assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, now));
        versionAdapter.save(MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                StorageLocation.of("local", "objects/source-exact.jpg"),
                null,
                ContentHash.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                MimeType.of("image/jpeg"),
                100000L,
                "cover.jpg",
                now
        ));

        // Persist variant with canonical key "w300"
        variantAdapter.save(MediaImageVariant.create(
                UUID.randomUUID(),
                versionId,
                ImageVariantSpec.of(300),
                StorageLocation.of("local", "objects/variants/w300-exact.jpg"),
                ContentHash.of("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"),
                MimeType.of("image/jpeg"),
                20000L,
                300,
                450,
                now
        ));

        // 1. Exact match finds the variant
        Optional<MediaImageVariant> exactMatch = variantAdapter.findByVersionIdAndVariantKey(versionId, "w300");
        assertThat(exactMatch).isPresent();
        assertThat(exactMatch.get().getVariantKey()).isEqualTo("w300");
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, "w300")).isTrue();

        // 2. Uppercase "W300" must NOT match
        assertThat(variantAdapter.findByVersionIdAndVariantKey(versionId, "W300")).isEmpty();
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, "W300")).isFalse();

        // 3. Leading space " w300" must NOT match
        assertThat(variantAdapter.findByVersionIdAndVariantKey(versionId, " w300")).isEmpty();
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, " w300")).isFalse();

        // 4. Trailing space "w300 " must NOT match
        assertThat(variantAdapter.findByVersionIdAndVariantKey(versionId, "w300 ")).isEmpty();
        assertThat(variantAdapter.existsByVersionIdAndVariantKey(versionId, "w300 ")).isFalse();
    }
}
