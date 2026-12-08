package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataScreenTitleJpaRepository extends JpaRepository<ScreenTitleJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM ScreenTitleJpaEntity t WHERE t.id = :id")
    Optional<ScreenTitleJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Query(value = "SELECT status FROM screen_titles WHERE id = :id LOCK IN SHARE MODE", nativeQuery = true)
    Optional<String> findStatusByIdForShare(@Param("id") String id);

    Optional<ScreenTitleJpaEntity> findBySlug(String slug);

    Optional<ScreenTitleJpaEntity> findByIdAndStatus(String id, String status);

    Optional<ScreenTitleJpaEntity> findBySlugAndStatus(String slug, String status);

    @Query("""
            SELECT t FROM ScreenTitleJpaEntity t, ScreenFranchiseMembershipJpaEntity m
            WHERE m.titleId = t.id AND m.franchiseId = :franchiseId
            ORDER BY m.displayOrder ASC, m.id ASC
            """)
    List<ScreenTitleJpaEntity> findByFranchiseId(@Param("franchiseId") String franchiseId);

    @Query("""
            SELECT t FROM ScreenTitleJpaEntity t, ScreenFranchiseMembershipJpaEntity m
            WHERE m.titleId = t.id AND m.franchiseId = :franchiseId AND t.status = 'PUBLISHED'
            ORDER BY m.displayOrder ASC, m.id ASC
            """)
    List<ScreenTitleJpaEntity> findPublishedByFranchiseId(@Param("franchiseId") String franchiseId);

    @Query("""
            SELECT m.franchiseId, t FROM ScreenTitleJpaEntity t, ScreenFranchiseMembershipJpaEntity m
            WHERE m.titleId = t.id AND m.franchiseId IN :franchiseIds AND t.status = 'PUBLISHED'
            ORDER BY m.franchiseId ASC, m.displayOrder ASC, m.id ASC
            """)
    List<Object[]> findPublishedByFranchiseIds(@Param("franchiseIds") java.util.Collection<String> franchiseIds);

    @Query(
            value = """
                    SELECT t FROM ScreenTitleJpaEntity t
                    WHERE t.status = 'PUBLISHED'
                    ORDER BY t.publishedAt DESC, t.id ASC
                    """,
            countQuery = """
                    SELECT COUNT(t) FROM ScreenTitleJpaEntity t
                    WHERE t.status = 'PUBLISHED'
                    """
    )
    Page<ScreenTitleJpaEntity> findPublishedTitles(Pageable pageable);

    @Query("""
            SELECT t FROM ScreenTitleJpaEntity t
            WHERE t.status = 'PUBLISHED'
              AND (
                  LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd'))
                      LIKE LOWER(CONCAT('%', :escapedFoldedQuery, '%')) ESCAPE '\\'
                  OR (
                      t.originalTitle IS NOT NULL
                      AND LOWER(REPLACE(REPLACE(t.originalTitle, 'Đ', 'd'), 'đ', 'd'))
                          LIKE LOWER(CONCAT('%', :escapedFoldedQuery, '%')) ESCAPE '\\'
                  )
              )
            ORDER BY
              CASE
                WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd')) = LOWER(:foldedQuery) THEN 1
                WHEN t.originalTitle IS NOT NULL
                     AND LOWER(REPLACE(REPLACE(t.originalTitle, 'Đ', 'd'), 'đ', 'd')) = LOWER(:foldedQuery) THEN 2
                WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd'))
                     LIKE LOWER(CONCAT(:escapedFoldedQuery, '%')) ESCAPE '\\' THEN 3
                WHEN t.originalTitle IS NOT NULL
                     AND LOWER(REPLACE(REPLACE(t.originalTitle, 'Đ', 'd'), 'đ', 'd'))
                         LIKE LOWER(CONCAT(:escapedFoldedQuery, '%')) ESCAPE '\\' THEN 4
                WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd'))
                     LIKE LOWER(CONCAT('%', :escapedFoldedQuery, '%')) ESCAPE '\\' THEN 5
                ELSE 6
              END ASC,
              t.publishedAt DESC,
              t.id ASC
            """)
    List<ScreenTitleJpaEntity> findPublishedSearchCandidates(
            @Param("foldedQuery") String foldedQuery,
            @Param("escapedFoldedQuery") String escapedFoldedQuery,
            Pageable pageable
    );

    boolean existsBySlug(String slug);
}
