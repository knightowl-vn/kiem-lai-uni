package com.universe.homepage.infrastructure.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageTypographyConfig;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic JSON codec for {@link HomepageConfigurationPayload} ({@code schemaVersion = 2}).
 */
@Component
public class HomepagePayloadJsonCodec {

    private final ObjectMapper objectMapper;

    public HomepagePayloadJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public String serialize(HomepageConfigurationPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        Map<String, SceneWire> wireScenes = new LinkedHashMap<>();
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            wireScenes.put(key.name(), toWire(payload.scene(key)));
        }
        PayloadWire wire = new PayloadWire(payload.schemaVersion(), wireScenes);
        try {
            return objectMapper.writeValueAsString(wire);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize homepage configuration payload", e);
        }
    }

    public HomepageConfigurationPayload deserialize(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("Homepage payload_json cannot be blank");
        }
        try {
            PayloadWire wire = objectMapper.readValue(json, PayloadWire.class);
            if (wire == null || wire.scenes() == null) {
                throw new IllegalStateException("Malformed homepage payload_json: missing scenes map");
            }
            Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
            for (HomepageSceneKey key : HomepageSceneKey.values()) {
                SceneWire sw = wire.scenes().get(key.name());
                if (sw == null) {
                    sw = wire.scenes().get(key.domId());
                }
                if (sw == null) {
                    throw new IllegalStateException("Malformed homepage payload_json: missing scene " + key.name());
                }
                scenes.put(key, fromWire(key, sw));
            }
            int schemaVersion = wire.schemaVersion() > 0 ? wire.schemaVersion() : HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION;
            return new HomepageConfigurationPayload(schemaVersion, scenes);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize homepage configuration payload", e);
        }
    }

    private static SceneWire toWire(HomepageSceneConfig s) {
        return new SceneWire(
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
                toTypoWire(s.typographyMobile())
        );
    }

    private static HomepageSceneConfig fromWire(HomepageSceneKey key, SceneWire w) {
        return new HomepageSceneConfig(
                key,
                strToUuid(w.desktopImageAssetId()),
                strToUuid(w.desktopImageVersionId()),
                strToUuid(w.mobileImageAssetId()),
                strToUuid(w.mobileImageVersionId()),
                w.desktopVideoEnabled(),
                strToUuid(w.desktopVideoAssetId()),
                strToUuid(w.desktopVideoVersionId()),
                w.mobileVideoEnabled(),
                strToUuid(w.mobileVideoAssetId()),
                strToUuid(w.mobileVideoVersionId()),
                w.focalDesktopX(),
                w.focalDesktopY(),
                w.focalMobileX(),
                w.focalMobileY(),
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
                fromTypoWire(w.typographyMobile())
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

    private static String uuidToStr(UUID id) {
        return id == null ? null : id.toString();
    }

    private static UUID strToUuid(String raw) {
        return (raw == null || raw.isBlank()) ? null : UUID.fromString(raw.trim());
    }

    record PayloadWire(int schemaVersion, Map<String, SceneWire> scenes) {}

    record TypoWire(
            String fontFamily,
            Integer headingScale,
            Integer subtitleScale,
            Integer descriptionScale,
            String fontWeight,
            String textColor,
            String textAlign
    ) {}

    record SceneWire(
            String desktopImageAssetId,
            String desktopImageVersionId,
            String mobileImageAssetId,
            String mobileImageVersionId,
            boolean desktopVideoEnabled,
            String desktopVideoAssetId,
            String desktopVideoVersionId,
            boolean mobileVideoEnabled,
            String mobileVideoAssetId,
            String mobileVideoVersionId,
            int focalDesktopX,
            int focalDesktopY,
            int focalMobileX,
            int focalMobileY,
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
            TypoWire typographyMobile
    ) {}
}
