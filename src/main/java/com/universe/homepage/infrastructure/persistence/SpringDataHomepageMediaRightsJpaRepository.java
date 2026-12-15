package com.universe.homepage.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface SpringDataHomepageMediaRightsJpaRepository extends JpaRepository<HomepageMediaRightsJpaEntity, String> {

    List<HomepageMediaRightsJpaEntity> findByMediaAssetIdIn(Collection<String> mediaAssetIds);
}
