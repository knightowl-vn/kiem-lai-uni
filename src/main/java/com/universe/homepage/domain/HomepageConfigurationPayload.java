package com.universe.homepage.domain;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Immutable 6-scene Homepage revision payload (`schemaVersion = 2`).
 */
public final class HomepageConfigurationPayload {

    public static final int CURRENT_SCHEMA_VERSION = 2;

    private final int schemaVersion;
    private final Map<HomepageSceneKey, HomepageSceneConfig> scenes;

    public HomepageConfigurationPayload(
            int schemaVersion,
            Map<HomepageSceneKey, HomepageSceneConfig> scenes
    ) {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        Objects.requireNonNull(scenes, "scenes must not be null");
        EnumMap<HomepageSceneKey, HomepageSceneConfig> copy = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig cfg = scenes.get(key);
            if (cfg == null) {
                throw new IllegalArgumentException("Missing required homepage scene: " + key);
            }
            if (cfg.sceneKey() != key) {
                throw new IllegalArgumentException("Scene key mismatch for " + key + ": " + cfg.sceneKey());
            }
            copy.put(key, cfg);
        }
        this.schemaVersion = schemaVersion;
        this.scenes = Map.copyOf(copy);
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public HomepageSceneConfig scene(HomepageSceneKey key) {
        Objects.requireNonNull(key, "key must not be null");
        return scenes.get(key);
    }

    public Map<HomepageSceneKey, HomepageSceneConfig> scenes() {
        return scenes;
    }

    public Map<HomepageSceneKey, HomepageSceneConfig> getScenes() {
        return scenes;
    }

    public List<HomepageSceneConfig> orderedScenes() {
        List<HomepageSceneConfig> ordered = new ArrayList<>(HomepageSceneKey.values().length);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            ordered.add(scenes.get(key));
        }
        return List.copyOf(ordered);
    }

    public List<HomepageAssetVersionRef> extractAssetVersionRefs() {
        List<HomepageAssetVersionRef> refs = new ArrayList<>();
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig s = scenes.get(key);
            if (s.desktopImageAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(key, HomepageMediaSlotKey.DESKTOP_IMAGE, s.desktopImageAssetId(), s.desktopImageVersionId()));
            }
            if (s.mobileImageAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(key, HomepageMediaSlotKey.MOBILE_IMAGE, s.mobileImageAssetId(), s.mobileImageVersionId()));
            }
            if (s.desktopVideoEnabled() && s.desktopVideoAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(key, HomepageMediaSlotKey.DESKTOP_VIDEO, s.desktopVideoAssetId(), s.desktopVideoVersionId()));
            }
            if (s.mobileVideoEnabled() && s.mobileVideoAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(key, HomepageMediaSlotKey.MOBILE_VIDEO, s.mobileVideoAssetId(), s.mobileVideoVersionId()));
            }
        }
        return List.copyOf(refs);
    }

    /**
     * Returns all distinct referenced media asset IDs sorted deterministically in ascending UUID order
     * for deadlock-free lock acquisition.
     */
    public List<UUID> sortedDistinctAssetIds() {
        Set<UUID> sorted = new TreeSet<>();
        for (HomepageAssetVersionRef ref : extractAssetVersionRefs()) {
            sorted.add(ref.mediaAssetId());
        }
        return List.copyOf(sorted);
    }
}
