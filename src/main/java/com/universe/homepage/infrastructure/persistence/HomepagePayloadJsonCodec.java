package com.universe.homepage.infrastructure.persistence;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDestinationRegistry;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneId;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageScrimConfig;
import com.universe.homepage.domain.HomepageTextBackdropConfig;
import com.universe.homepage.domain.HomepageTextMotionConfig;
import com.universe.homepage.domain.HomepageTypographyConfig;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic backward-compatible JSON codec for {@link HomepageConfigurationPayload}.
 *
 * <p>Reads BOTH legacy {@code schemaVersion = 2} (6-scene map-only JSON without motion/custom fields)
 * and {@code schemaVersion = 3} (ordered core + custom scene list with motion settings).
 */
@Component
public class HomepagePayloadJsonCodec {

    private final ObjectMapper objectMapper;

    public HomepagePayloadJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public String serialize(HomepageConfigurationPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        List<SceneWire> orderedWire = new ArrayList<>(payload.orderedScenes().size());
        Map<String, SceneWire> mapWire = new LinkedHashMap<>();
        for (HomepageSceneConfig scene : payload.orderedScenes()) {
            SceneWire sw = toWire(scene);
            orderedWire.add(sw);
            mapWire.put(scene.sceneIdKey(), sw);
        }
        PayloadWire wire = new PayloadWire(payload.schemaVersion(), orderedWire, mapWire);
        try {
            return objectMapper.writeValueAsString(wire);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize homepage configuration payload", e);
        }
    }

    public HomepageConfigurationPayload deserialize(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("Homepage payload_json cannot be blank");
        }
        try {
            PayloadWire wire = objectMapper.readValue(json, PayloadWire.class);
            if (wire == null) {
                throw new IllegalStateException("Malformed homepage payload_json: null root");
            }
            int schemaVersion = wire.schemaVersion() != null && wire.schemaVersion() > 0
                    ? wire.schemaVersion()
                    : HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION;

            // Schema v3+: prefer explicit orderedScenes array
            if (wire.orderedScenes() != null && !wire.orderedScenes().isEmpty()) {
                List<HomepageSceneConfig> ordered = new ArrayList<>(wire.orderedScenes().size());
                for (SceneWire sw : wire.orderedScenes()) {
                    if (sw == null || sw.sceneIdKey() == null || sw.sceneIdKey().isBlank()) {
                        throw new IllegalStateException("Malformed homepage payload_json: orderedScenes entry missing sceneIdKey");
                    }
                    String normalizedKey = HomepageSceneId.requireValidKey(sw.sceneIdKey());
                    ordered.add(fromWire(normalizedKey, sw));
                }
                return new HomepageConfigurationPayload(schemaVersion, ordered);
            }

            // Legacy schema v2 fallback: reconstruct canonical 6-scene order from scenes map
            if (wire.scenes() == null) {
                throw new IllegalStateException("Malformed homepage payload_json: missing scenes map");
            }
            List<HomepageSceneConfig> legacyOrdered = new ArrayList<>(HomepageSceneKey.values().length);
            for (HomepageSceneKey key : HomepageSceneKey.values()) {
                SceneWire sw = wire.scenes().get(key.name());
                if (sw == null) {
                    sw = wire.scenes().get(key.domId());
                }
                if (sw == null) {
                    throw new IllegalStateException("Malformed homepage payload_json: missing scene " + key.name());
                }
                legacyOrdered.add(fromWire(key.name(), sw));
            }
            return new HomepageConfigurationPayload(schemaVersion, legacyOrdered);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IllegalStateException("Failed to deserialize homepage configuration payload: " + e.getMessage(), e);
        }
    }

    private static SceneWire toWire(HomepageSceneConfig s) {
        return new SceneWire(
                s.sceneIdKey(),
                s.custom(),
                s.enabled(),
                s.adminName(),
                s.navLabel(),
                s.ctaDestination(),
                uuidToStr(s.desktopImageAssetId()),
                uuidToStr(s.desktopImageVersionId()),
                uuidToStr(s.mobileImageAssetId()),
                uuidToStr(s.mobileImageVersionId()),
                s.desktopVideoEnabled(),
                uuidToStr(s.desktopVideoAssetId()),
                uuidToStr(s.desktopVideoVersionId()),
                s.mobileVideoEnabled(),
                uuidToStr(s.mobileVideoAssetId()),
                uuidToStr(s.mobileVideoVersionId()),
                s.focalDesktopX(),
                s.focalDesktopY(),
                s.focalMobileX(),
                s.focalMobileY(),
                s.contentDesktopX(),
                s.contentDesktopY(),
                s.contentMobileX(),
                s.contentMobileY(),
                s.heading(),
                s.subtitle(),
                s.tagline(),
                s.description(),
                s.ctaLabel(),
                s.copyrightLine(),
                s.altText(),
                toTypoWire(s.typographyDesktop()),
                toTypoWire(s.typographyMobile()),
                toMotionWire(s.motionDesktop()),
                toMotionWire(s.motionMobile()),
                toPosterProvenanceWire(s.desktopPosterProvenance()),
                toPosterProvenanceWire(s.mobilePosterProvenance()),
                toScrimWire(s.scrimDesktop()),
                toScrimWire(s.scrimMobile()),
                toTextBackdropWire(s.textBackdropDesktop()),
                toTextBackdropWire(s.textBackdropMobile())
        );
    }

    private static HomepageSceneConfig fromWire(String normalizedKey, SceneWire w) {
        boolean isCustom = HomepageSceneId.isCustomKey(normalizedKey);
        boolean enabled = isCustom ? (w.enabled() == null || w.enabled()) : true;
        String adminName = w.adminName();
        String navLabel = w.navLabel();
        String ctaDestination = w.ctaDestination();
        if (!isCustom) {
            HomepageSceneKey core = HomepageSceneId.toCoreKey(normalizedKey).orElseThrow();
            if (adminName == null || adminName.isBlank()) {
                adminName = core.displayName();
            }
            if (navLabel == null || navLabel.isBlank()) {
                navLabel = HomepageDestinationRegistry.defaultCoreNavLabel(core);
            }
            if (ctaDestination == null || ctaDestination.isBlank()) {
                ctaDestination = HomepageDestinationRegistry.defaultCoreHref(core);
            }
        }
        return new HomepageSceneConfig(
                normalizedKey,
                isCustom,
                enabled,
                adminName,
                navLabel,
                ctaDestination,
                strToUuid(w.desktopImageAssetId()),
                strToUuid(w.desktopImageVersionId()),
                strToUuid(w.mobileImageAssetId()),
                strToUuid(w.mobileImageVersionId()),
                Boolean.TRUE.equals(w.desktopVideoEnabled()),
                strToUuid(w.desktopVideoAssetId()),
                strToUuid(w.desktopVideoVersionId()),
                Boolean.TRUE.equals(w.mobileVideoEnabled()),
                strToUuid(w.mobileVideoAssetId()),
                strToUuid(w.mobileVideoVersionId()),
                w.focalDesktopX() != null ? w.focalDesktopX() : 0,
                w.focalDesktopY() != null ? w.focalDesktopY() : 0,
                w.focalMobileX() != null ? w.focalMobileX() : 0,
                w.focalMobileY() != null ? w.focalMobileY() : 0,
                w.contentDesktopX(),
                w.contentDesktopY(),
                w.contentMobileX(),
                w.contentMobileY(),
                w.heading(),
                w.subtitle(),
                w.tagline(),
                w.description(),
                w.ctaLabel(),
                w.copyrightLine(),
                w.altText(),
                fromTypoWire(w.typographyDesktop()),
                fromTypoWire(w.typographyMobile()),
                fromMotionWire(w.motionDesktop()),
                fromMotionWire(w.motionMobile()),
                fromPosterProvenanceWire(w.desktopPosterProvenance()),
                fromPosterProvenanceWire(w.mobilePosterProvenance()),
                fromScrimWire(w.scrimDesktop()),
                fromScrimWire(w.scrimMobile()),
                fromTextBackdropWire(w.textBackdropDesktop()),
                fromTextBackdropWire(w.textBackdropMobile())
        );
    }

    private static TypoWire toTypoWire(HomepageTypographyConfig t) {
        if (t == null) {
            return null;
        }
        HomepageTypographyConfig n = t.normalized();
        return new TypoWire(n.fontFamily(), n.headingScale(), n.subtitleScale(), n.descriptionScale(), n.fontWeight(), n.textColor(), n.textAlign());
    }

    private static HomepageTypographyConfig fromTypoWire(TypoWire w) {
        if (w == null) {
            return null;
        }
        return new HomepageTypographyConfig(w.fontFamily(), w.headingScale(), w.subtitleScale(), w.descriptionScale(), w.fontWeight(), w.textColor(), w.textAlign()).normalized();
    }

    private static MotionWire toMotionWire(HomepageTextMotionConfig m) {
        if (m == null) {
            return null;
        }
        HomepageTextMotionConfig n = m.normalized();
        return new MotionWire(n.preset(), n.durationMs(), n.delayMs(), n.distancePx(), n.easing(), n.replayMode());
    }

    private static HomepageTextMotionConfig fromMotionWire(MotionWire w) {
        if (w == null) {
            return null;
        }
        return new HomepageTextMotionConfig(w.preset(), w.durationMs(), w.delayMs(), w.distancePx(), w.easing(), w.replayMode()).normalized();
    }

    private static PosterProvenanceWire toPosterProvenanceWire(HomepagePosterProvenance p) {
        if (p == null) {
            return null;
        }
        HomepagePosterProvenance n = p.normalized();
        return new PosterProvenanceWire(
                n.source(),
                uuidToStr(n.sourceVideoAssetId()),
                uuidToStr(n.sourceVideoVersionId()),
                n.timestampMs()
        );
    }

    private static HomepagePosterProvenance fromPosterProvenanceWire(PosterProvenanceWire w) {
        if (w == null) {
            return null;
        }
        return new HomepagePosterProvenance(
                w.source(),
                strToUuid(w.sourceVideoAssetId()),
                strToUuid(w.sourceVideoVersionId()),
                w.timestampMs()
        ).normalized();
    }

    private static ScrimWire toScrimWire(HomepageScrimConfig s) {
        if (s == null) {
            return null;
        }
        HomepageScrimConfig n = s.normalized();
        return new ScrimWire(
                n.enabled(),
                n.color(),
                n.opacityPercent(),
                n.anchor(),
                n.heightPercent(),
                n.softnessPercent(),
                n.offsetPercent()
        );
    }

    private static HomepageScrimConfig fromScrimWire(ScrimWire w) {
        if (w == null) {
            return null;
        }
        return new HomepageScrimConfig(
                w.enabled() == null || w.enabled(),
                w.color(),
                w.opacityPercent() != null ? w.opacityPercent() : HomepageScrimConfig.DEFAULT_OPACITY_PERCENT,
                w.anchor(),
                w.heightPercent() != null ? w.heightPercent() : HomepageScrimConfig.DEFAULT_HEIGHT_PERCENT,
                w.softnessPercent() != null ? w.softnessPercent() : HomepageScrimConfig.DEFAULT_SOFTNESS_PERCENT,
                w.offsetPercent() != null ? w.offsetPercent() : HomepageScrimConfig.DEFAULT_OFFSET_PERCENT
        ).normalized();
    }

    private static TextBackdropWire toTextBackdropWire(HomepageTextBackdropConfig tb) {
        if (tb == null) {
            return null;
        }
        HomepageTextBackdropConfig n = tb.normalized();
        return new TextBackdropWire(
                n.enabled(),
                n.color(),
                n.opacityPercent(),
                n.softnessPercent(),
                n.extentPercent()
        );
    }

    private static HomepageTextBackdropConfig fromTextBackdropWire(TextBackdropWire w) {
        if (w == null) {
            return null;
        }
        return new HomepageTextBackdropConfig(
                w.enabled() == null || w.enabled(),
                w.color(),
                w.opacityPercent() != null ? w.opacityPercent() : HomepageTextBackdropConfig.DEFAULT_OPACITY_PERCENT,
                w.softnessPercent() != null ? w.softnessPercent() : HomepageTextBackdropConfig.DEFAULT_SOFTNESS_PERCENT,
                w.extentPercent() != null ? w.extentPercent() : HomepageTextBackdropConfig.DEFAULT_EXTENT_PERCENT
        ).normalized();
    }

    private static String uuidToStr(UUID id) {
        return id == null ? null : id.toString();
    }

    private static UUID strToUuid(String raw) {
        return (raw == null || raw.isBlank()) ? null : UUID.fromString(raw.trim());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PayloadWire(
            Integer schemaVersion,
            List<SceneWire> orderedScenes,
            Map<String, SceneWire> scenes
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TypoWire(
            String fontFamily,
            Integer headingScale,
            Integer subtitleScale,
            Integer descriptionScale,
            String fontWeight,
            String textColor,
            String textAlign
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record MotionWire(
            String preset,
            Integer durationMs,
            Integer delayMs,
            Integer distancePx,
            String easing,
            String replayMode
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PosterProvenanceWire(
            String source,
            String sourceVideoAssetId,
            String sourceVideoVersionId,
            Integer timestampMs
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ScrimWire(
            Boolean enabled,
            String color,
            Integer opacityPercent,
            String anchor,
            Integer heightPercent,
            Integer softnessPercent,
            Integer offsetPercent
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TextBackdropWire(
            Boolean enabled,
            String color,
            Integer opacityPercent,
            Integer softnessPercent,
            Integer extentPercent
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SceneWire(
            String sceneIdKey,
            Boolean custom,
            Boolean enabled,
            String adminName,
            String navLabel,
            String ctaDestination,
            String desktopImageAssetId,
            String desktopImageVersionId,
            String mobileImageAssetId,
            String mobileImageVersionId,
            Boolean desktopVideoEnabled,
            String desktopVideoAssetId,
            String desktopVideoVersionId,
            Boolean mobileVideoEnabled,
            String mobileVideoAssetId,
            String mobileVideoVersionId,
            Integer focalDesktopX,
            Integer focalDesktopY,
            Integer focalMobileX,
            Integer focalMobileY,
            Integer contentDesktopX,
            Integer contentDesktopY,
            Integer contentMobileX,
            Integer contentMobileY,
            String heading,
            String subtitle,
            String tagline,
            String description,
            String ctaLabel,
            String copyrightLine,
            String altText,
            TypoWire typographyDesktop,
            TypoWire typographyMobile,
            MotionWire motionDesktop,
            MotionWire motionMobile,
            PosterProvenanceWire desktopPosterProvenance,
            PosterProvenanceWire mobilePosterProvenance,
            ScrimWire scrimDesktop,
            ScrimWire scrimMobile,
            TextBackdropWire textBackdropDesktop,
            TextBackdropWire textBackdropMobile
    ) {}
}
