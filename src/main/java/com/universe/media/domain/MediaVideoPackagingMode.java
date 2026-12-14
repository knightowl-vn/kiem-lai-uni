package com.universe.media.domain;

/**
 * Immutable persisted queue-mode discriminator for {@link MediaVideoPackagingJob}.
 *
 * <ul>
 *   <li>{@link #LEGACY}: Combined single-bucket HLS packaging into {@code media_video_hls_packages}.</li>
 *   <li>{@link #HYBRID}: Typed dual-destination {@code VIDEO_ONLY}/{@code AUDIO_ONLY} packaging into
 *       {@code media_hls_track_packages}.</li>
 * </ul>
 */
public enum MediaVideoPackagingMode {
    LEGACY,
    HYBRID
}
