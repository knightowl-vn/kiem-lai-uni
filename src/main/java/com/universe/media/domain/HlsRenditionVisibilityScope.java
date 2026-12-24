package com.universe.media.domain;

/**
 * Provider-neutral delivery visibility scope for an immutable HLS video rendition.
 *
 * <p>Strictly isolates public-delivery renditions from private-delivery renditions
 * without introducing storage vendor enums into the Media domain.
 */
public enum HlsRenditionVisibilityScope {
    PUBLIC_DELIVERY,
    PRIVATE_DELIVERY
}
