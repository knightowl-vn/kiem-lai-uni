package com.universe.media.application.video;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.storage.MediaStorageRoutingService;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.StorageLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Authoritative version-pinned resolver for public decorative Homepage video delivery URLs
 * stored in the isolated {@code r2-homepage} Cloudflare R2 purpose (UIUX-HOME06C.2B V5).
 *
 * <p>Enforces fail-closed invariants:
 * <ul>
 *     <li>Provider {@code r2-homepage} must be actively configured with an approved HTTPS Custom Domain base URL.</li>
 *     <li>Asset must exist, be {@code ACTIVE}, {@code PUBLIC}, {@code VIDEO}, and tagged {@code homepage.video}.</li>
 *     <li>Exact pinned {@code versionId} must belong to {@code assetId} (never substitutes current version).</li>
 *     <li>Version provenance must be {@code r2-homepage} strictly inside {@code homepage/videos/} namespace.</li>
 *     <li>Delivery URL must be an absolute HTTPS URI matching the exact configured approved origin and stored key
 *         (forbidding {@code r2.dev}, raw private B2/Screen URLs, userinfo, query, fragment, or arbitrary hosts).</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase {

    private static final Logger log = LoggerFactory.getLogger(ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase.class);

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final String approvedPublicBaseUrl;

    @Autowired
    public ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            @Value("${media.storage.r2-homepage.enabled:false}") boolean homepageR2Enabled,
            @Value("${media.storage.r2-homepage.public-base-url:}") String configuredPublicBaseUrl
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                homepageR2Enabled ? configuredPublicBaseUrl : null
        );
    }

    public ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            String approvedPublicBaseUrl
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort,
                "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort,
                "MediaAssetVersionRepositoryPort cannot be null."
        );
        this.approvedPublicBaseUrl = normalizeApprovedBaseUrl(approvedPublicBaseUrl);
    }

    public Optional<String> executeForVersion(UUID assetId, UUID versionId) {
        if (approvedPublicBaseUrl == null || assetId == null || versionId == null) {
            return Optional.empty();
        }

        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findById(assetId);
        if (assetOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAsset asset = assetOpt.get();
        if (asset.getMediaType() != MediaType.VIDEO
                || asset.getStatus() != MediaAssetStatus.ACTIVE
                || asset.getVisibility() != MediaVisibility.PUBLIC
                || !MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG.equals(asset.getClientTag())) {
            return Optional.empty();
        }

        Optional<MediaAssetVersion> versionOpt = mediaAssetVersionRepositoryPort.findById(versionId)
                .filter(v -> assetId.equals(v.getAssetId()));
        if (versionOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetVersion pinnedVersion = versionOpt.get();

        StorageLocation location = pinnedVersion.getStorageLocation();
        if (location == null
                || !MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER.equals(location.providerId())
                || location.key() == null) {
            return Optional.empty();
        }
        String keyValue = location.key().value();
        if (!keyValue.startsWith(MediaStorageRoutingService.HOMEPAGE_VIDEO_NAMESPACE_PREFIX)
                || keyValue.contains("..")
                || keyValue.contains("\\")
                || keyValue.contains("//")) {
            return Optional.empty();
        }

        String expectedUrl = approvedPublicBaseUrl + "/" + keyValue;
        String storedPublicUrl = pinnedVersion.getPublicUrl();
        if (storedPublicUrl == null || !expectedUrl.equals(storedPublicUrl.trim())) {
            log.warn("Rejected Homepage decorative video delivery URL for asset [{}] version [{}]: URL does not match configured approved R2 origin/key.",
                    assetId, versionId);
            return Optional.empty();
        }

        return validatePublicDeliveryUri(expectedUrl);
    }

    private static String normalizeApprovedBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return validatePublicDeliveryUri(trimmed).orElse(null);
    }

    private static Optional<String> validatePublicDeliveryUri(String url) {
        try {
            URI uri = URI.create(url);
            if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
                return Optional.empty();
            }
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return Optional.empty();
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return Optional.empty();
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return Optional.empty();
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev")) {
                return Optional.empty();
            }
            return Optional.of(uri.toString());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
