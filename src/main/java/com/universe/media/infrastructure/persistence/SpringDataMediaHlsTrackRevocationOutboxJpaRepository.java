package com.universe.media.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataMediaHlsTrackRevocationOutboxJpaRepository extends JpaRepository<MediaHlsTrackRevocationOutboxJpaEntity, String> {

    Optional<MediaHlsTrackRevocationOutboxJpaEntity> findByIdempotencyKey(String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM MediaHlsTrackRevocationOutboxJpaEntity e WHERE e.eventId = :eventId")
    Optional<MediaHlsTrackRevocationOutboxJpaEntity> findByEventIdForUpdate(@Param("eventId") String eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT e FROM MediaHlsTrackRevocationOutboxJpaEntity e
             WHERE e.scopeKey = :scopeKey
             ORDER BY e.scopeSequence DESC
            """)
    List<MediaHlsTrackRevocationOutboxJpaEntity> findLatestByScopeKeyForUpdate(
            @Param("scopeKey") String scopeKey,
            Pageable pageable
    );

    boolean existsByScopeKeyAndStatusIn(String scopeKey, java.util.Collection<String> statuses);

    boolean existsByScopeKeyAndScopeSequenceLessThanAndStatusIn(
            String scopeKey,
            long scopeSequence,
            java.util.Collection<String> statuses
    );

    Optional<MediaHlsTrackRevocationOutboxJpaEntity> findFirstByScopeKeyAndStatusOrderByScopeSequenceDesc(
            String scopeKey,
            String status
    );

    @Query("""
            SELECT e FROM MediaHlsTrackRevocationOutboxJpaEntity e
             WHERE e.scopeKey = :scopeKey
             ORDER BY e.scopeSequence DESC
            """)
    List<MediaHlsTrackRevocationOutboxJpaEntity> findByScopeKeyOrderByScopeSequenceDesc(@Param("scopeKey") String scopeKey);

    @Query("""
            SELECT e FROM MediaHlsTrackRevocationOutboxJpaEntity e
             WHERE e.status = 'PENDING'
               AND e.nextAttemptAt <= :now
               AND NOT EXISTS (
                   SELECT 1 FROM MediaHlsTrackRevocationOutboxJpaEntity older
                    WHERE older.scopeKey = e.scopeKey
                      AND older.scopeSequence < e.scopeSequence
                      AND older.status IN ('PENDING', 'FAILED')
               )
             ORDER BY e.scopeKey ASC, e.scopeSequence ASC
            """)
    List<MediaHlsTrackRevocationOutboxJpaEntity> findPendingDueOrdered(
            @Param("now") Instant now,
            Pageable pageable
    );
}
