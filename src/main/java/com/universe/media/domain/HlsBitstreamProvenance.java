package com.universe.media.domain;

/**
 * Explicit verification provenance recorded for an immutable HLS video rendition's H.264 bitstream.
 *
 * <p>For {@link HlsEncodingProfile#EFFICIENT_H264_V1}, {@link #SPS_AVCC_VERIFIED} is mandatory
 * (bounded initialization-segment {@code avcC} SPS inspection); ffprobe-only or unverified
 * provenance fails closed during strict verification and reuse eligibility evaluation.
 */
public enum HlsBitstreamProvenance {
    SPS_AVCC_VERIFIED,
    FFPROBE_VERIFIED,
    LEGACY_UNVERIFIED
}
