package com.universe.media.application.hls;

/**
 * Outbound application port for safely downloading an immutable source AUDIO version
 * to an isolated local temporary file outside any database transaction.
 */
public interface MediaAudioSourceDownloadPort {

    /**
     * Downloads the audio binary identified by {@code snapshot} using bounded chunked reads,
     * verifies exact byte length and SHA-256 digest, and returns an explicit lifecycle scope.
     */
    DownloadedSourceScope downloadVerifiedAudioSource(MediaAudioSourceSnapshot snapshot);
}
