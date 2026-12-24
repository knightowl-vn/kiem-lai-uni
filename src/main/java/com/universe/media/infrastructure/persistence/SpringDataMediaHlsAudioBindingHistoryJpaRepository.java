package com.universe.media.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface SpringDataMediaHlsAudioBindingHistoryJpaRepository
        extends JpaRepository<MediaHlsAudioBindingHistoryJpaEntity, String> {

    List<MediaHlsAudioBindingHistoryJpaEntity> findByToVideoPackageIdOrderByTransitionedAtAsc(String toVideoPackageId);

    List<MediaHlsAudioBindingHistoryJpaEntity> findByAudioPackageIdOrderByTransitionedAtAsc(String audioPackageId);
}
