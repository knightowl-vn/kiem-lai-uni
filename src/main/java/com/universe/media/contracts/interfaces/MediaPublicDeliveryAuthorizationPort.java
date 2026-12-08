package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.dto.MediaTypeDTO;

import java.util.Objects;
import java.util.UUID;

/**
 * Consumer-neutral SPI allowing owning bounded contexts (e.g., Screen for WebVTT subtitles)
 * to enforce fail-closed public delivery authorization and cache/redirect restrictions before
 * {@code /media/assets/{assetId}/content} serves content, metadata, {@code 304}, {@code Range},
 * or {@code 302} redirect responses (CP04-B AUD-26 Layer B).
 */
public interface MediaPublicDeliveryAuthorizationPort {

    boolean supports(MediaTypeDTO mediaType);

    PublicDeliveryDecision authorizePublicDelivery(PublicDeliveryContext context);

    record PublicDeliveryContext(
            UUID assetId,
            MediaTypeDTO mediaType,
            String clientTag,
            String storageKey,
            String mimeType,
            String originalFilename
    ) {
        public PublicDeliveryContext {
            Objects.requireNonNull(assetId, "assetId cannot be null.");
            Objects.requireNonNull(mediaType, "mediaType cannot be null.");
        }
    }

    record PublicDeliveryDecision(
            boolean allowed,
            boolean privateNoStore,
            boolean disallowPublicRedirect
    ) {
        public static PublicDeliveryDecision allowStandard() {
            return new PublicDeliveryDecision(true, false, false);
        }

        public static PublicDeliveryDecision allowProtectedPrivateNoStore() {
            return new PublicDeliveryDecision(true, true, true);
        }

        public static PublicDeliveryDecision deny() {
            return new PublicDeliveryDecision(false, true, true);
        }
    }
}
