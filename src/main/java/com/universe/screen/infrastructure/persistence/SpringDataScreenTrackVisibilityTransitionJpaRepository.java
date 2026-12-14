package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;

@Repository
public interface SpringDataScreenTrackVisibilityTransitionJpaRepository
        extends JpaRepository<ScreenTrackVisibilityTransitionJpaEntity, String> {

    Optional<ScreenTrackVisibilityTransitionJpaEntity> findByIdempotencyKey(String idempotencyKey);

    Optional<ScreenTrackVisibilityTransitionJpaEntity> findFirstByTrackIdAndPhaseInOrderByUpdatedAtDesc(
            String trackId,
            Collection<String> phases
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM ScreenTrackVisibilityTransitionJpaEntity t WHERE t.transitionId = :transitionId")
    Optional<ScreenTrackVisibilityTransitionJpaEntity> findByTransitionIdForUpdate(
            @Param("transitionId") String transitionId
    );
}
