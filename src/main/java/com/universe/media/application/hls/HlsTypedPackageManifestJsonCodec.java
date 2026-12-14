package com.universe.media.application.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic serializer and deserializer for {@link HlsTypedPackageManifest},
 * preserving exact artifact relative keys, byte lengths, MIME types, and SHA-256 digests
 * across DB persistence and non-destructive cross-bucket R2 transitions.
 */
public final class HlsTypedPackageManifestJsonCodec {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private HlsTypedPackageManifestJsonCodec() {
    }

    public static String serialize(HlsTypedPackageManifest manifest) {
        Objects.requireNonNull(manifest, "manifest cannot be null.");
        HlsTypedPackageIdentity id = manifest.identity();
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", id.packageMode().name());
        root.put("destination", id.destination().name());
        root.put("assetId", id.assetId().toString());
        root.put("versionNumber", id.versionNumber());
        root.put("packageUuid", id.packageUuid().toString());
        root.put("providerId", id.providerId().value());
        root.put("basePrefix", id.basePrefix().value());
        root.put("entryManifestKey", id.entryManifestKey().value());
        root.put("renditionsSummaryJson", manifest.renditionsSummaryJson());

        List<Map<String, Object>> artifacts = new ArrayList<>(manifest.orderedArtifacts().size());
        for (HlsTypedArtifactDescriptor d : manifest.orderedArtifacts()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("relativePath", d.relativePath());
            entry.put("sizeBytes", d.sizeBytes());
            entry.put("sha256", d.sha256().value());
            entry.put("artifactType", d.artifactType().name());
            entry.put("contentType", d.contentType().value());
            entry.put("uploadStage", d.uploadStage().name());
            artifacts.add(entry);
        }
        root.put("artifacts", artifacts);
        try {
            return OBJECT_MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("Failed serializing HlsTypedPackageManifest.", e);
        }
    }

    public static HlsTypedPackageManifest deserialize(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Serialized artifactsManifestJson is missing or blank.");
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            HlsPackageMode mode = HlsPackageMode.valueOf(requireText(root, "mode"));
            HlsStorageDestination dest = HlsStorageDestination.valueOf(requireText(root, "destination"));
            UUID assetId = UUID.fromString(requireText(root, "assetId"));
            int versionNumber = root.path("versionNumber").asInt(0);
            UUID packageUuid = UUID.fromString(requireText(root, "packageUuid"));
            StorageProviderId providerId = StorageProviderId.of(requireText(root, "providerId"));
            StorageKey basePrefix = StorageKey.of(requireText(root, "basePrefix"));
            StorageKey entryManifestKey = StorageKey.of(requireText(root, "entryManifestKey"));
            String renditionsSummaryJson = root.has("renditionsSummaryJson") && root.get("renditionsSummaryJson").isTextual()
                    ? root.get("renditionsSummaryJson").asText()
                    : null;

            HlsTypedPackageIdentity identity = new HlsTypedPackageIdentity(
                    assetId, versionNumber, packageUuid, mode, dest, providerId, basePrefix, entryManifestKey
            );
            JsonNode artifactsNode = root.path("artifacts");
            if (!artifactsNode.isArray() || artifactsNode.isEmpty()) {
                throw new IllegalArgumentException("Serialized manifest missing artifacts array.");
            }
            List<HlsTypedArtifactDescriptor> descriptors = new ArrayList<>(artifactsNode.size());
            for (JsonNode item : artifactsNode) {
                String rel = requireText(item, "relativePath");
                StorageKey objKey = HlsPackageKeyValidator.buildAndValidateObjectKey(mode, basePrefix, rel);
                long size = item.path("sizeBytes").asLong(-1L);
                ContentHash sha = ContentHash.of(requireText(item, "sha256"));
                HlsArtifactType type = HlsArtifactType.valueOf(requireText(item, "artifactType"));
                MimeType contentType = MimeType.of(requireText(item, "contentType"));
                HlsUploadStage stage = HlsUploadStage.valueOf(requireText(item, "uploadStage"));
                descriptors.add(new HlsTypedArtifactDescriptor(mode, rel, objKey, size, sha, type, contentType, stage));
            }
            return new HlsTypedPackageManifest(identity, descriptors, renditionsSummaryJson);
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid serialized HlsTypedPackageManifest JSON: " + ex.getMessage(), ex);
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isTextual() || child.asText().isBlank()) {
            throw new IllegalArgumentException("Missing required manifest JSON field: " + field);
        }
        return child.asText();
    }
}
