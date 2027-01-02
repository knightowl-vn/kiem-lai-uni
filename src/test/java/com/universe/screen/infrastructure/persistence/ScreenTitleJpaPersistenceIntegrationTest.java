package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.ports.ScreenFranchiseMembershipRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.exceptions.ScreenTitleSlugAlreadyExistsException;
import com.universe.screen.domain.ScreenFranchise;
import com.universe.screen.domain.ScreenFranchiseMembership;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
        ScreenTitlePersistenceAdapter.class,
        ScreenFranchisePersistenceAdapter.class,
        ScreenFranchiseMembershipPersistenceAdapter.class
})
@DisplayName("ScreenTitle JPA Real MySQL Persistence Integration Tests")
class ScreenTitleJpaPersistenceIntegrationTest {

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.resetTestDatabase(TestDatabaseSupport.resolveDatabaseName());
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private ScreenTitleRepositoryPort repositoryPort;

    @Autowired
    private ScreenFranchiseRepositoryPort franchiseRepository;

    @Autowired
    private ScreenFranchiseMembershipRepositoryPort membershipRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    @AfterEach
    void cleanUp() {
        jdbcTemplate.execute("DELETE FROM screen_entries");
        jdbcTemplate.execute("DELETE FROM screen_franchise_memberships");
        jdbcTemplate.execute("DELETE FROM screen_titles");
        jdbcTemplate.execute("DELETE FROM screen_franchises");
    }

    @Test
    @DisplayName("Should save, findById, and verify round-trip fidelity with full metadata and media scalar UUIDs")
    void shouldSaveAndFindByIdFullMetadata() {
        UUID id = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID backdropId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-06T10:00:00.123456Z");
        Instant publishedAt = Instant.parse("2026-10-06T11:00:00.654321Z");
        Instant updatedAt = Instant.parse("2026-10-06T12:00:00.999999Z");

        ScreenTitle title = new ScreenTitle(
                id,
                "kiem-lai-season-1",
                "Kiếm Lai Phần 1",
                "The Great Ruler",
                "Hành trình của Trần Bình An",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                posterId,
                backdropId,
                ScreenPublicationStatus.PUBLISHED,
                publishedAt,
                createdAt,
                updatedAt
        );

        ScreenTitle saved = repositoryPort.save(title);
        assertThat(saved).isNotNull();
        assertThat(saved.getId()).isEqualTo(id);
        assertThat(saved.getPosterMediaAssetId()).isEqualTo(posterId);
        assertThat(saved.getBackdropMediaAssetId()).isEqualTo(backdropId);

        Optional<ScreenTitle> found = repositoryPort.findById(id);
        assertThat(found).isPresent();
        ScreenTitle loaded = found.get();
        assertThat(loaded.getId()).isEqualTo(id);
        assertThat(loaded.getSlug()).isEqualTo("kiem-lai-season-1");
        assertThat(loaded.getTitle()).isEqualTo("Kiếm Lai Phần 1");
        assertThat(loaded.getOriginalTitle()).isEqualTo("The Great Ruler");
        assertThat(loaded.getSynopsis()).isEqualTo("Hành trình của Trần Bình An");
        assertThat(loaded.getStructure()).isEqualTo(ScreenStructure.SERIES);
        assertThat(loaded.getPresentation()).isEqualTo(ScreenPresentation.ANIMATION_3D);
        assertThat(loaded.getPosterMediaAssetId()).isEqualTo(posterId);
        assertThat(loaded.getBackdropMediaAssetId()).isEqualTo(backdropId);
        assertThat(loaded.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        assertThat(loaded.getPublishedAt()).isEqualTo(publishedAt);
        assertThat(loaded.getCreatedAt()).isEqualTo(createdAt);
        assertThat(loaded.getUpdatedAt()).isEqualTo(updatedAt);
    }

    @Test
    @DisplayName("Should save minimal DRAFT title with null optional fields and verify nullability round-trip")
    void shouldSaveAndLoadMinimalDraft() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-06T10:00:00.000000Z");

        ScreenTitle draft = ScreenTitle.createDraft(
                id,
                "kiem-lai-movie-1",
                "Kiếm Lai Movie 1",
                ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION,
                now
        );

        repositoryPort.save(draft);

        Optional<ScreenTitle> found = repositoryPort.findById(id);
        assertThat(found).isPresent();
        ScreenTitle loaded = found.get();
        assertThat(loaded.getOriginalTitle()).isNull();
        assertThat(loaded.getSynopsis()).isNull();
        assertThat(loaded.getPosterMediaAssetId()).isNull();
        assertThat(loaded.getBackdropMediaAssetId()).isNull();
        assertThat(loaded.getPublishedAt()).isNull();
        assertThat(loaded.getStatus()).isEqualTo(ScreenPublicationStatus.DRAFT);
        assertThat(loaded.getStructure()).isEqualTo(ScreenStructure.FEATURE);
        assertThat(loaded.getPresentation()).isEqualTo(ScreenPresentation.LIVE_ACTION);
    }

    @Test
    @DisplayName("Should update title details and publish, then verify state in MySQL")
    void shouldUpdateDetailsAndPublish() {
        UUID id = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-06T10:00:00.000000Z");
        Instant updatedAt = Instant.parse("2026-10-06T11:00:00.000000Z");
        Instant publishedAt = Instant.parse("2026-10-06T12:00:00.000000Z");

        ScreenTitle title = ScreenTitle.createDraft(
                id,
                "draft-title",
                "Draft Title",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                createdAt
        );
        repositoryPort.save(title);

        title.update(
                "updated-slug",
                "Updated Title",
                "Original",
                "Synopsis",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                null,
                null,
                updatedAt
        );
        title.publish(publishedAt);

        repositoryPort.save(title);

        Optional<ScreenTitle> found = repositoryPort.findById(id);
        assertThat(found).isPresent();
        ScreenTitle loaded = found.get();
        assertThat(loaded.getSlug()).isEqualTo("updated-slug");
        assertThat(loaded.getTitle()).isEqualTo("Updated Title");
        assertThat(loaded.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        assertThat(loaded.getPublishedAt()).isEqualTo(publishedAt);
        assertThat(loaded.getUpdatedAt()).isEqualTo(publishedAt);
    }

    @Test
    @DisplayName("Should find by slug and verify case normalization")
    void shouldFindBySlug() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-06T10:00:00.000000Z");

        ScreenTitle title = ScreenTitle.createDraft(
                id,
                "kiem-lai-slug-lookup",
                "Title For Slug Lookup",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                now
        );
        repositoryPort.save(title);

        assertThat(repositoryPort.findBySlug("kiem-lai-slug-lookup")).isPresent();
        assertThat(repositoryPort.findBySlug("KIEM-LAI-SLUG-LOOKUP")).isPresent();
        assertThat(repositoryPort.findBySlug("non-existing-slug")).isEmpty();
    }

    @Test
    @DisplayName("Should enforce V87 unique constraint on slug during insert translating to ScreenTitleSlugAlreadyExistsException")
    void shouldEnforceSlugUniqueConstraint() {
        Instant now = Instant.parse("2026-10-06T10:00:00.000000Z");
        ScreenTitle title1 = ScreenTitle.createDraft(
                UUID.randomUUID(), "duplicate-title-slug", "Title 1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenTitle title2 = ScreenTitle.createDraft(
                UUID.randomUUID(), "duplicate-title-slug", "Title 2", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );

        repositoryPort.save(title1);

        assertThatThrownBy(() -> repositoryPort.save(title2))
                .isInstanceOf(ScreenTitleSlugAlreadyExistsException.class)
                .hasMessageContaining("duplicate-title-slug");
    }

    @Test
    @DisplayName("Should enforce V87 unique constraint on slug during update translating to ScreenTitleSlugAlreadyExistsException")
    void shouldEnforceSlugUniqueConstraintOnUpdate() {
        Instant now = Instant.parse("2026-10-06T10:00:00.000000Z");
        ScreenTitle title1 = ScreenTitle.createDraft(
                UUID.randomUUID(), "slug-primary", "Title 1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenTitle title2 = ScreenTitle.createDraft(
                UUID.randomUUID(), "slug-secondary", "Title 2", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );

        repositoryPort.save(title1);
        repositoryPort.save(title2);

        title2.update(
                "slug-primary",
                "Title 2 Updated",
                null,
                null,
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                null,
                null,
                now.plusSeconds(60)
        );

        assertThatThrownBy(() -> repositoryPort.save(title2))
                .isInstanceOf(ScreenTitleSlugAlreadyExistsException.class)
                .hasMessageContaining("slug-primary");
    }

    @Test
    @DisplayName("Should preserve publishedAt timestamp when editing an already published title")
    void shouldPreservePublishedAtWhenEditingPublishedTitle() {
        UUID id = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-10-06T10:00:00.000000Z");
        Instant tPublish = Instant.parse("2026-10-06T11:00:00.000000Z");
        Instant tEdit = Instant.parse("2026-10-06T12:00:00.000000Z");

        ScreenTitle title = ScreenTitle.createDraft(
                id, "title-published-edit", "Original Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        title.publish(tPublish);
        repositoryPort.save(title);

        Optional<ScreenTitle> reloadedBefore = repositoryPort.findById(id);
        assertThat(reloadedBefore).isPresent();
        assertThat(reloadedBefore.get().getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        assertThat(reloadedBefore.get().getPublishedAt()).isEqualTo(tPublish);

        // Edit metadata after publish
        ScreenTitle toUpdate = reloadedBefore.get();
        toUpdate.update(
                "title-published-edit-renamed",
                "Edited Title Name",
                "Original",
                "New Synopsis",
                ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION,
                null,
                null,
                tEdit
        );
        repositoryPort.save(toUpdate);

        Optional<ScreenTitle> reloadedAfter = repositoryPort.findById(id);
        assertThat(reloadedAfter).isPresent();
        ScreenTitle finalTitle = reloadedAfter.get();
        assertThat(finalTitle.getTitle()).isEqualTo("Edited Title Name");
        assertThat(finalTitle.getSlug()).isEqualTo("title-published-edit-renamed");
        assertThat(finalTitle.getStructure()).isEqualTo(ScreenStructure.FEATURE);
        assertThat(finalTitle.getPresentation()).isEqualTo(ScreenPresentation.LIVE_ACTION);
        assertThat(finalTitle.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        assertThat(finalTitle.getPublishedAt()).isEqualTo(tPublish);
    }

    @Test
    @DisplayName("Should preserve publishedAt timestamp when archiving a published title")
    void shouldPreservePublishedAtWhenArchivingPublishedTitle() {
        UUID id = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-10-06T10:00:00.000000Z");
        Instant tPublish = Instant.parse("2026-10-06T11:00:00.000000Z");
        Instant tArchive = Instant.parse("2026-10-06T13:00:00.000000Z");

        ScreenTitle title = ScreenTitle.createDraft(
                id, "title-to-archive", "Title To Archive", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        title.publish(tPublish);
        repositoryPort.save(title);

        ScreenTitle reloaded = repositoryPort.findById(id).orElseThrow();
        reloaded.archive(tArchive);
        repositoryPort.save(reloaded);

        ScreenTitle finalTitle = repositoryPort.findById(id).orElseThrow();
        assertThat(finalTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
        assertThat(finalTitle.getPublishedAt()).isEqualTo(tPublish);
    }

    @Test
    @DisplayName("Should persist clearing of poster and backdrop media IDs to null")
    void shouldClearPosterAndBackdropOnUpdate() {
        UUID id = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID backdropId = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-06T10:00:00.000000Z");

        ScreenTitle title = new ScreenTitle(
                id, "title-with-media", "Title With Media", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, backdropId, ScreenPublicationStatus.DRAFT, null, now, now
        );
        repositoryPort.save(title);

        ScreenTitle loaded = repositoryPort.findById(id).orElseThrow();
        assertThat(loaded.getPosterMediaAssetId()).isEqualTo(posterId);
        assertThat(loaded.getBackdropMediaAssetId()).isEqualTo(backdropId);

        loaded.update(
                "title-with-media", "Title With Media", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, now.plusSeconds(60)
        );
        repositoryPort.save(loaded);

        ScreenTitle cleared = repositoryPort.findById(id).orElseThrow();
        assertThat(cleared.getPosterMediaAssetId()).isNull();
        assertThat(cleared.getBackdropMediaAssetId()).isNull();
    }

    @Test
    @DisplayName("Should find published titles by ID and slug with fail-closed semantics (DRAFT and ARCHIVED excluded)")
    void shouldFindPublishedByIdAndSlugWithFailClosedSemantics() {
        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");
        Instant t1 = Instant.parse("2026-10-06T11:00:00Z");
        Instant t2 = Instant.parse("2026-10-06T12:00:00Z");

        // 1. DRAFT title
        UUID draftId = UUID.randomUUID();
        ScreenTitle draft = ScreenTitle.createDraft(
                draftId, "title-draft", "Draft Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        repositoryPort.save(draft);

        // 2. PUBLISHED title
        UUID publishedId = UUID.randomUUID();
        ScreenTitle published = ScreenTitle.createDraft(
                publishedId, "title-published", "Published Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        published.publish(t1);
        repositoryPort.save(published);

        // 3. ARCHIVED title
        UUID archivedId = UUID.randomUUID();
        ScreenTitle archived = ScreenTitle.createDraft(
                archivedId, "title-archived", "Archived Title", ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, t0
        );
        archived.publish(t1);
        archived.archive(t2);
        repositoryPort.save(archived);

        // Standard identity lookup still finds all titles
        assertThat(repositoryPort.findById(draftId)).isPresent();
        assertThat(repositoryPort.findById(publishedId)).isPresent();
        assertThat(repositoryPort.findById(archivedId)).isPresent();

        // Published-only lookup: DRAFT excluded
        assertThat(repositoryPort.findPublishedById(draftId)).isEmpty();
        assertThat(repositoryPort.findPublishedBySlug("title-draft")).isEmpty();

        // Published-only lookup: PUBLISHED included
        Optional<ScreenTitle> foundPubById = repositoryPort.findPublishedById(publishedId);
        assertThat(foundPubById).isPresent();
        assertThat(foundPubById.get().getId()).isEqualTo(publishedId);
        assertThat(foundPubById.get().getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);

        Optional<ScreenTitle> foundPubBySlug = repositoryPort.findPublishedBySlug("title-published");
        assertThat(foundPubBySlug).isPresent();
        assertThat(foundPubBySlug.get().getId()).isEqualTo(publishedId);

        // Case-insensitive normalized slug lookup
        assertThat(repositoryPort.findPublishedBySlug("TITLE-PUBLISHED")).isPresent();

        // Published-only lookup: ARCHIVED excluded (fail-closed, not just status != DRAFT)
        assertThat(repositoryPort.findPublishedById(archivedId)).isEmpty();
        assertThat(repositoryPort.findPublishedBySlug("title-archived")).isEmpty();
    }

    @Test
    @DisplayName("Should retrieve franchise member titles in deterministic membership order")
    void shouldRetrieveFranchiseMemberTitlesInDeterministicOrder() {
        ScreenFranchise franchise = franchiseRepository.save(
                new ScreenFranchise(UUID.randomUUID(), "franchise-ordered-titles", "Franchise Ordered Titles")
        );

        Instant now = Instant.parse("2026-10-06T10:00:00Z");
        ScreenTitle titleA = repositoryPort.save(ScreenTitle.createDraft(
                UUID.randomUUID(), "title-ord-a", "Title A", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        ));
        ScreenTitle titleB = repositoryPort.save(ScreenTitle.createDraft(
                UUID.randomUUID(), "title-ord-b", "Title B", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        ));
        ScreenTitle titleC = repositoryPort.save(ScreenTitle.createDraft(
                UUID.randomUUID(), "title-ord-c", "Title C", ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, now
        ));

        // Create memberships with out-of-order displayOrder
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), titleB.getId(), 2));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), titleA.getId(), 0));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), titleC.getId(), 1));

        List<ScreenTitle> retrievedTitles = repositoryPort.findByFranchiseId(franchise.getId());
        assertThat(retrievedTitles).hasSize(3);
        assertThat(retrievedTitles).extracting(ScreenTitle::getId)
                .containsExactly(titleA.getId(), titleC.getId(), titleB.getId());
    }

    @Test
    @DisplayName("Should retrieve published franchise member titles excluding DRAFT and ARCHIVED")
    void shouldRetrievePublishedFranchiseMemberTitlesExcludingDraftAndArchived() {
        ScreenFranchise franchise = franchiseRepository.save(
                new ScreenFranchise(UUID.randomUUID(), "franchise-pub-titles", "Franchise Pub Titles")
        );

        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");
        Instant t1 = Instant.parse("2026-10-06T11:00:00Z");
        Instant t2 = Instant.parse("2026-10-06T12:00:00Z");

        // 1. PUBLISHED title (display_order 0)
        ScreenTitle pub1 = ScreenTitle.createDraft(
                UUID.randomUUID(), "pub-1", "Pub 1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        pub1.publish(t1);
        repositoryPort.save(pub1);

        // 2. DRAFT title (display_order 1)
        ScreenTitle draft = ScreenTitle.createDraft(
                UUID.randomUUID(), "draft-2", "Draft 2", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        repositoryPort.save(draft);

        // 3. ARCHIVED title (display_order 2)
        ScreenTitle archived = ScreenTitle.createDraft(
                UUID.randomUUID(), "archived-3", "Archived 3", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        archived.publish(t1);
        archived.archive(t2);
        repositoryPort.save(archived);

        // 4. PUBLISHED title (display_order 3)
        ScreenTitle pub2 = ScreenTitle.createDraft(
                UUID.randomUUID(), "pub-4", "Pub 4", ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, t0
        );
        pub2.publish(t1);
        repositoryPort.save(pub2);

        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), pub1.getId(), 0));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), draft.getId(), 1));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), archived.getId(), 2));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), pub2.getId(), 3));

        // findByFranchiseId returns all 4 in displayOrder
        List<ScreenTitle> allTitles = repositoryPort.findByFranchiseId(franchise.getId());
        assertThat(allTitles).hasSize(4);
        assertThat(allTitles).extracting(ScreenTitle::getId)
                .containsExactly(pub1.getId(), draft.getId(), archived.getId(), pub2.getId());

        // findPublishedByFranchiseId excludes DRAFT and ARCHIVED, preserves displayOrder
        List<ScreenTitle> publishedTitles = repositoryPort.findPublishedByFranchiseId(franchise.getId());
        assertThat(publishedTitles).hasSize(2);
        assertThat(publishedTitles).extracting(ScreenTitle::getId)
                .containsExactly(pub1.getId(), pub2.getId());
    }

    @Test
    @DisplayName("Should order franchise member titles by membership id tie-breaker when displayOrder is equal")
    void shouldOrderFranchiseMemberTitlesByMembershipIdTieBreakerWhenDisplayOrderIsEqual() {
        ScreenFranchise franchise = franchiseRepository.save(
                new ScreenFranchise(UUID.randomUUID(), "franchise-tie-break", "Franchise Tie Break")
        );

        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");
        Instant t1 = Instant.parse("2026-10-06T11:00:00Z");

        // Title for lower membership ID has HIGHER title UUID
        UUID titleHighId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        // Title for higher membership ID has LOWER title UUID
        UUID titleLowId = UUID.fromString("00000000-0000-0000-0000-000000000010");

        ScreenTitle titleAssociatedWithMLow = repositoryPort.save(
                ScreenTitle.createDraft(titleHighId, "title-high-uuid", "Title High UUID", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0)
        );
        titleAssociatedWithMLow.publish(t1);
        repositoryPort.save(titleAssociatedWithMLow);

        ScreenTitle titleAssociatedWithMHigh = repositoryPort.save(
                ScreenTitle.createDraft(titleLowId, "title-low-uuid", "Title Low UUID", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0)
        );
        titleAssociatedWithMHigh.publish(t1);
        repositoryPort.save(titleAssociatedWithMHigh);

        // Controlled membership UUIDs with identical displayOrder
        UUID mLowId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID mHighId = UUID.fromString("00000000-0000-0000-0000-000000000002");

        // Associate mLow with titleHighId, and mHigh with titleLowId
        membershipRepository.save(new ScreenFranchiseMembership(mHighId, franchise.getId(), titleLowId, 1));
        membershipRepository.save(new ScreenFranchiseMembership(mLowId, franchise.getId(), titleHighId, 1));

        // 1. Unfiltered franchise titles: MUST follow m.id ASC, NOT t.id ASC
        List<ScreenTitle> titles = repositoryPort.findByFranchiseId(franchise.getId());
        assertThat(titles).hasSize(2);
        assertThat(titles).extracting(ScreenTitle::getId)
                .containsExactly(titleHighId, titleLowId);

        // 2. Published franchise titles: MUST follow m.id ASC after filtering
        List<ScreenTitle> pubTitles = repositoryPort.findPublishedByFranchiseId(franchise.getId());
        assertThat(pubTitles).hasSize(2);
        assertThat(pubTitles).extracting(ScreenTitle::getId)
                .containsExactly(titleHighId, titleLowId);
    }

    @Test
    @DisplayName("Should verify SQL join query plan in MySQL EXPLAIN for franchise member title retrieval (runtime statement count not measured)")
    void shouldVerifySingleQueryJoinExecutionAndExplainForFranchiseTitles() {
        ScreenFranchise franchise = franchiseRepository.save(
                new ScreenFranchise(UUID.randomUUID(), "franchise-explain-titles", "Franchise Explain Titles")
        );

        Instant now = Instant.parse("2026-10-06T10:00:00Z");
        ScreenTitle title1 = repositoryPort.save(ScreenTitle.createDraft(
                UUID.randomUUID(), "explain-t1", "Explain T1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        ));
        membershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), title1.getId(), 0));

        // EXPLAIN query audit in real MySQL matching unified query shape
        List<Map<String, Object>> explainRows = jdbcTemplate.queryForList("""
                EXPLAIN SELECT t.* FROM screen_titles t
                INNER JOIN screen_franchise_memberships m ON m.title_id = t.id
                WHERE m.franchise_id = ? AND t.status = 'PUBLISHED'
                ORDER BY m.display_order ASC, m.id ASC
                """, franchise.getId().toString());

        assertThat(explainRows).isNotEmpty();
        // Verifies one SQL join shape includes membership (m) + title (t) tables without per-row repository lookups.
        // NOTE: Runtime Hibernate/JPA statement count is not measured by EXPLAIN.
        assertThat(explainRows).extracting(row -> (String) row.get("table"))
                .containsExactlyInAnyOrder("m", "t");
    }

    @Test
    @DisplayName("Should find published titles paged, strictly excluding DRAFT and ARCHIVED from results and count")
    void shouldFindPublishedTitlesPagedExcludingDraftAndArchived() {
        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");
        Instant t1 = Instant.parse("2026-10-06T11:00:00Z");
        Instant t2 = Instant.parse("2026-10-06T12:00:00Z");

        // 1. PUBLISHED title 1
        ScreenTitle pub1 = ScreenTitle.createDraft(
                UUID.randomUUID(), "pub-1", "Pub 1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        pub1.publish(t1);
        repositoryPort.save(pub1);

        // 2. DRAFT title
        ScreenTitle draft = ScreenTitle.createDraft(
                UUID.randomUUID(), "draft-1", "Draft 1", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        repositoryPort.save(draft);

        // 3. ARCHIVED title
        ScreenTitle archived = ScreenTitle.createDraft(
                UUID.randomUUID(), "arch-1", "Archived 1", ScreenStructure.FEATURE, ScreenPresentation.LIVE_ACTION, t0
        );
        archived.publish(t1);
        archived.archive(t2);
        repositoryPort.save(archived);

        // 4. PUBLISHED title 2
        ScreenTitle pub2 = ScreenTitle.createDraft(
                UUID.randomUUID(), "pub-2", "Pub 2", ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, t0
        );
        pub2.publish(t2);
        repositoryPort.save(pub2);

        ScreenTitleRepositoryPort.ScreenTitlePage page = repositoryPort.findPublishedTitles(0, 10);

        assertThat(page.items()).hasSize(2);
        assertThat(page.items()).extracting(ScreenTitle::getId)
                .containsExactly(pub2.getId(), pub1.getId());
        assertThat(page.totalElements()).isEqualTo(2L);
        assertThat(page.totalPages()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should order published titles by publishedAt DESC and use id ASC as deterministic tie-breaker")
    void shouldOrderPublishedTitlesByPublishedAtDescAndIdAscTieBreaker() {
        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");
        Instant tShared = Instant.parse("2026-10-06T12:00:00Z");
        Instant tNewest = Instant.parse("2026-10-06T14:00:00Z");
        Instant tOldest = Instant.parse("2026-10-06T10:30:00Z");

        UUID tieHighId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        UUID tieLowId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        UUID newestId = UUID.fromString("00000000-0000-0000-0000-000000000050");
        UUID oldestId = UUID.fromString("00000000-0000-0000-0000-000000000040");

        // 1. Newest title
        ScreenTitle newest = ScreenTitle.createDraft(
                newestId, "newest-title", "Newest Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        newest.publish(tNewest);
        repositoryPort.save(newest);

        // 2. Tie High ID title (same publishedAt as tieLowId)
        ScreenTitle tieHigh = ScreenTitle.createDraft(
                tieHighId, "tie-high-title", "Tie High Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        tieHigh.publish(tShared);
        repositoryPort.save(tieHigh);

        // 3. Tie Low ID title (same publishedAt as tieHighId)
        ScreenTitle tieLow = ScreenTitle.createDraft(
                tieLowId, "tie-low-title", "Tie Low Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
        );
        tieLow.publish(tShared);
        repositoryPort.save(tieLow);

        // 4. Oldest title
        ScreenTitle oldest = ScreenTitle.createDraft(
                oldestId, "oldest-title", "Oldest Title", ScreenStructure.FEATURE, ScreenPresentation.LIVE_ACTION, t0
        );
        oldest.publish(tOldest);
        repositoryPort.save(oldest);

        ScreenTitleRepositoryPort.ScreenTitlePage page = repositoryPort.findPublishedTitles(0, 10);

        assertThat(page.items()).hasSize(4);
        assertThat(page.items()).extracting(ScreenTitle::getId)
                .containsExactly(newestId, tieLowId, tieHighId, oldestId);
    }

    @Test
    @DisplayName("Should correctly paginate published titles across multiple pages in real database")
    void shouldPaginatePublishedTitlesAcrossMultiplePages() {
        Instant t0 = Instant.parse("2026-10-06T10:00:00Z");

        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID id3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID id4 = UUID.fromString("00000000-0000-0000-0000-000000000004");
        UUID id5 = UUID.fromString("00000000-0000-0000-0000-000000000005");

        // Insert 5 titles published 1 hour apart (id5 newest, id1 oldest)
        for (int i = 1; i <= 5; i++) {
            UUID id = UUID.fromString(String.format("00000000-0000-0000-0000-00000000000%d", i));
            ScreenTitle title = ScreenTitle.createDraft(
                    id, "paged-" + i, "Paged " + i, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0
            );
            title.publish(t0.plusSeconds(i * 3600));
            repositoryPort.save(title);
        }

        // Page 0 (size 2): newest 2 (id5, id4)
        ScreenTitleRepositoryPort.ScreenTitlePage p0 = repositoryPort.findPublishedTitles(0, 2);
        assertThat(p0.items()).hasSize(2);
        assertThat(p0.items()).extracting(ScreenTitle::getId).containsExactly(id5, id4);
        assertThat(p0.totalElements()).isEqualTo(5L);
        assertThat(p0.totalPages()).isEqualTo(3);

        // Page 1 (size 2): middle 2 (id3, id2)
        ScreenTitleRepositoryPort.ScreenTitlePage p1 = repositoryPort.findPublishedTitles(1, 2);
        assertThat(p1.items()).hasSize(2);
        assertThat(p1.items()).extracting(ScreenTitle::getId).containsExactly(id3, id2);

        // Page 2 (size 2): oldest 1 (id1)
        ScreenTitleRepositoryPort.ScreenTitlePage p2 = repositoryPort.findPublishedTitles(2, 2);
        assertThat(p2.items()).hasSize(1);
        assertThat(p2.items()).extracting(ScreenTitle::getId).containsExactly(id1);

        // Page 3 (size 2): out of range -> empty items
        ScreenTitleRepositoryPort.ScreenTitlePage p3 = repositoryPort.findPublishedTitles(3, 2);
        assertThat(p3.items()).isEmpty();
        assertThat(p3.totalElements()).isEqualTo(5L);
    }

    @Test
    @DisplayName("Should persist and rehydrate ScreenTitle with totalEpisodeCount in real MySQL")
    void shouldPersistAndRehydrateTotalEpisodeCountInRealMySql() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-06T10:00:00Z");

        ScreenTitle seriesWithTotal = ScreenTitle.createDraft(
                id, "series-total-mysql", "Series Total MySQL", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null, now, 52
        );
        repositoryPort.save(seriesWithTotal);

        Optional<ScreenTitle> found = repositoryPort.findById(id);
        assertThat(found).isPresent();
        assertThat(found.get().getTotalEpisodeCount()).isEqualTo(52);

        // Update total to null
        found.get().updateDetails("series-total-mysql", "Series Total MySQL", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null, now.plusSeconds(10), null);
        repositoryPort.save(found.get());

        Optional<ScreenTitle> updated = repositoryPort.findById(id);
        assertThat(updated).isPresent();
        assertThat(updated.get().getTotalEpisodeCount()).isNull();
    }

    @Test
    @DisplayName("Should execute findByIdForUpdate with PESSIMISTIC_WRITE lock on real MySQL")
    void shouldFindByIdForUpdateWithPessimisticWriteLockInRealMySql() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-06T10:00:00Z");

        ScreenTitle series = ScreenTitle.createDraft(
                id, "series-lock-mysql", "Series Lock MySQL", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null, now, 24
        );
        repositoryPort.save(series);

        Optional<ScreenTitle> locked = repositoryPort.findByIdForUpdate(id);
        assertThat(locked).isPresent();
        assertThat(locked.get().getId()).isEqualTo(id);
        assertThat(locked.get().getTotalEpisodeCount()).isEqualTo(24);
    }
}
