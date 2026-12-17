package com.universe.homepage.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Immutable Homepage revision payload supporting the 6 mandatory core scenes plus up to
 * {@link #MAX_CUSTOM_SCENES} controlled custom scenes ({@code schemaVersion = 3}, backward-compatible
 * with legacy 6-scene {@code schemaVersion = 2} revisions).
 */
public final class HomepageConfigurationPayload {

    public static final int CURRENT_SCHEMA_VERSION = 3;
    public static final int MAX_CORE_SCENES = 6;
    public static final int MAX_CUSTOM_SCENES = 4;
    public static final int MAX_TOTAL_SCENES = MAX_CORE_SCENES + MAX_CUSTOM_SCENES;

    private final int schemaVersion;
    private final List<HomepageSceneConfig> orderedScenes;
    private final Map<String, HomepageSceneConfig> scenesByKey;
    private final Map<HomepageSceneKey, HomepageSceneConfig> coreScenes;

    /**
     * Ordered-scene constructor (v1.3 — supports core + custom scenes in arbitrary valid order).
     * Structural invariants (core ordering, bounds, duplicates) are enforced by
     * {@link HomepageConfigurationValidator} while basic non-nullness and key uniqueness are checked here.
     */
    public HomepageConfigurationPayload(int schemaVersion, List<HomepageSceneConfig> orderedScenes) {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        Objects.requireNonNull(orderedScenes, "orderedScenes must not be null");
        List<HomepageSceneConfig> copyList = new ArrayList<>(orderedScenes.size());
        Map<String, HomepageSceneConfig> byKey = new LinkedHashMap<>();
        EnumMap<HomepageSceneKey, HomepageSceneConfig> byCore = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneConfig cfg : orderedScenes) {
            Objects.requireNonNull(cfg, "scene entry must not be null");
            if (byKey.putIfAbsent(cfg.sceneIdKey(), cfg) != null) {
                throw new IllegalArgumentException("Duplicate scene key in payload: " + cfg.sceneIdKey());
            }
            copyList.add(cfg);
            cfg.coreKey().ifPresent(k -> byCore.put(k, cfg));
        }
        this.schemaVersion = schemaVersion;
        this.orderedScenes = List.copyOf(copyList);
        this.scenesByKey = Collections.unmodifiableMap(byKey);
        this.coreScenes = Collections.unmodifiableMap(byCore);
    }

    /**
     * Backward-compatible 6-core-scene map constructor (v1.2 callers & tests).
     */
    public HomepageConfigurationPayload(
            int schemaVersion,
            Map<HomepageSceneKey, HomepageSceneConfig> scenes
    ) {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        Objects.requireNonNull(scenes, "scenes must not be null");
        List<HomepageSceneConfig> ordered = new ArrayList<>(HomepageSceneKey.values().length);
        Map<String, HomepageSceneConfig> byKey = new LinkedHashMap<>();
        EnumMap<HomepageSceneKey, HomepageSceneConfig> byCore = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig cfg = scenes.get(key);
            if (cfg == null) {
                throw new IllegalArgumentException("Missing required homepage scene: " + key);
            }
            if (cfg.sceneKey() != key) {
                throw new IllegalArgumentException("Scene key mismatch for " + key + ": " + cfg.sceneIdKey());
            }
            ordered.add(cfg);
            byKey.put(key.name(), cfg);
            byCore.put(key, cfg);
        }
        this.schemaVersion = schemaVersion;
        this.orderedScenes = List.copyOf(ordered);
        this.scenesByKey = Collections.unmodifiableMap(byKey);
        this.coreScenes = Collections.unmodifiableMap(byCore);
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public HomepageSceneConfig scene(HomepageSceneKey key) {
        Objects.requireNonNull(key, "key must not be null");
        return coreScenes.get(key);
    }

    public HomepageSceneConfig sceneByKey(String sceneIdKey) {
        if (sceneIdKey == null || sceneIdKey.isBlank()) {
            return null;
        }
        return HomepageSceneId.normalizeKey(sceneIdKey).map(scenesByKey::get).orElse(null);
    }

    public Map<String, HomepageSceneConfig> scenes() {
        return scenesByKey;
    }

    public Map<String, HomepageSceneConfig> getScenes() {
        return scenesByKey;
    }

    public Map<HomepageSceneKey, HomepageSceneConfig> coreScenes() {
        return coreScenes;
    }

    public List<HomepageSceneConfig> orderedScenes() {
        return orderedScenes;
    }

    public List<HomepageSceneConfig> getOrderedScenes() {
        return orderedScenes;
    }

    public List<HomepageSceneConfig> enabledOrderedScenes() {
        return orderedScenes.stream().filter(HomepageSceneConfig::enabled).toList();
    }

    public long customSceneCount() {
        return orderedScenes.stream().filter(HomepageSceneConfig::custom).count();
    }

    public List<HomepageAssetVersionRef> extractAssetVersionRefs() {
        List<HomepageAssetVersionRef> refs = new ArrayList<>();
        for (HomepageSceneConfig s : orderedScenes) {
            if (s.desktopImageAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(s.sceneIdKey(), HomepageMediaSlotKey.DESKTOP_IMAGE, s.desktopImageAssetId(), s.desktopImageVersionId()));
            }
            if (s.mobileImageAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(s.sceneIdKey(), HomepageMediaSlotKey.MOBILE_IMAGE, s.mobileImageAssetId(), s.mobileImageVersionId()));
            }
            if (s.desktopVideoEnabled() && s.desktopVideoAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(s.sceneIdKey(), HomepageMediaSlotKey.DESKTOP_VIDEO, s.desktopVideoAssetId(), s.desktopVideoVersionId()));
            }
            if (s.mobileVideoEnabled() && s.mobileVideoAssetId() != null) {
                refs.add(new HomepageAssetVersionRef(s.sceneIdKey(), HomepageMediaSlotKey.MOBILE_VIDEO, s.mobileVideoAssetId(), s.mobileVideoVersionId()));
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
