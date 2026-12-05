package com.universe.media.application.ports.storage;

/**
 * Logical delivery trust destination for an HLS package without binding directly
 * to cloud-provider SDKs or activating remote multi-bucket routing.
 */
public enum HlsStorageDestination {
    PUBLIC_HLS,
    PRIVATE_HLS
}
