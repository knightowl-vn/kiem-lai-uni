package com.universe.screen.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataScreenEntryCharacterJpaRepository
        extends JpaRepository<ScreenEntryCharacterJpaEntity, String> {

    @Query("""
            SELECT c
            FROM ScreenEntryCharacterJpaEntity c
            WHERE c.screenEntryId = :screenEntryId
            ORDER BY c.displayOrder ASC, c.id ASC
            """)
    List<ScreenEntryCharacterJpaEntity> findByScreenEntryIdOrdered(
            @Param("screenEntryId") String screenEntryId
    );

    @Query(
            value = """
                    SELECT
                        id AS id,
                        screen_entry_id AS screenEntryId,
                        wiki_article_id AS wikiArticleId,
                        display_order AS displayOrder,
                        created_at AS createdAt,
                        updated_at AS updatedAt
                    FROM screen_entry_characters
                    WHERE screen_entry_id = :screenEntryId
                    ORDER BY display_order ASC, id ASC
                    FOR UPDATE
                    """,
            nativeQuery = true
    )
    List<ScreenEntryCharacterRowProjection> findByScreenEntryIdForUpdate(
            @Param("screenEntryId") String screenEntryId
    );

    @Query("""
            SELECT c
            FROM ScreenEntryCharacterJpaEntity c
            WHERE c.screenEntryId IN :screenEntryIds
            ORDER BY c.screenEntryId ASC, c.displayOrder ASC, c.id ASC
            """)
    List<ScreenEntryCharacterJpaEntity> findByScreenEntryIdInOrdered(
            @Param("screenEntryIds") Collection<String> screenEntryIds
    );

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("""
            DELETE FROM ScreenEntryCharacterJpaEntity c
            WHERE c.screenEntryId = :screenEntryId
              AND c.id IN :ids
            """)
    int deleteByScreenEntryIdAndIdIn(
            @Param("screenEntryId") String screenEntryId,
            @Param("ids") Collection<String> ids
    );

    @Query(
            value = "SELECT character_revision FROM screen_entries WHERE id = :screenEntryId",
            nativeQuery = true
    )
    Optional<Number> findCharacterRevision(@Param("screenEntryId") String screenEntryId);

    @Query(
            value = "SELECT character_revision FROM screen_entries WHERE id = :screenEntryId FOR UPDATE",
            nativeQuery = true
    )
    Optional<Number> findCharacterRevisionForUpdate(@Param("screenEntryId") String screenEntryId);

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query(
            value = """
                    UPDATE screen_entries
                       SET character_revision = character_revision + 1
                     WHERE id = :screenEntryId
                       AND character_revision = :expectedRevision
                       AND character_revision < 9223372036854775807
                    """,
            nativeQuery = true
    )
    int advanceCharacterRevision(
            @Param("screenEntryId") String screenEntryId,
            @Param("expectedRevision") long expectedRevision
    );
}
