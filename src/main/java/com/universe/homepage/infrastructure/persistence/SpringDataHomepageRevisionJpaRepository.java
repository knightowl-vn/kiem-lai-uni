package com.universe.homepage.infrastructure.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface SpringDataHomepageRevisionJpaRepository extends JpaRepository<HomepageRevisionJpaEntity, String> {

    @Query("SELECT COALESCE(MAX(r.revisionNumber), 0) FROM HomepageRevisionJpaEntity r")
    int findMaxRevisionNumber();

    @Query("SELECT r FROM HomepageRevisionJpaEntity r WHERE r.status IN :statuses ORDER BY r.revisionNumber DESC, r.id ASC")
    List<HomepageRevisionJpaEntity> findByStatusesOrdered(
            @Param("statuses") Collection<String> statuses,
            Pageable pageable
    );

    @Query("SELECT r.id FROM HomepageRevisionJpaEntity r WHERE r.status = :status ORDER BY r.revisionNumber DESC, r.id ASC")
    List<String> findIdsByStatusOrdered(
            @Param("status") String status,
            Pageable pageable
    );

    @Query("SELECT r.id FROM HomepageRevisionJpaEntity r WHERE r.status IN :statuses")
    List<String> findIdsByStatusIn(@Param("statuses") Collection<String> statuses);
}
