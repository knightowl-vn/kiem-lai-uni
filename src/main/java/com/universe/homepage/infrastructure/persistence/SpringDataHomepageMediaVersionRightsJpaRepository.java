package com.universe.homepage.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface SpringDataHomepageMediaVersionRightsJpaRepository
        extends JpaRepository<HomepageMediaVersionRightsJpaEntity, HomepageMediaVersionRightsId> {

    List<HomepageMediaVersionRightsJpaEntity> findByIdMediaAssetIdIn(Collection<String> mediaAssetIds);
}
