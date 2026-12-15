package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface SpringDataHomepageConfigStateJpaRepository extends JpaRepository<HomepageConfigStateJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM HomepageConfigStateJpaEntity s WHERE s.configKey = :configKey")
    Optional<HomepageConfigStateJpaEntity> findByConfigKeyForUpdate(@Param("configKey") String configKey);
}
