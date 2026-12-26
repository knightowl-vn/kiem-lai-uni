package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.MediaAudioSourceSnapshot;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.UnsupportedHlsSourceMediaException;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.DirectLocalSourceFileResolver;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("EX-03 LocalFirstVideoSourceResolver & MediaAudioSourceResolver Canonical Contracts")
class LocalFirstAndAudioSourceResolverTest {

    @TempDir
    Path tempDir;

    private HlsSourceDownloadProperties testProperties() {
        return new HlsSourceDownloadProperties(
                tempDir.resolve("scratch"),
                65_536L,
                100_000_000L,
                2,
                10L,
                Duration.ofSeconds(30),
                0L
        );
    }

    private static ContentHash sha256(byte[] bytes) throws Exception {
        return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    interface DirectLocalBinaryStoragePort extends BinaryStoragePort, DirectLocalSourceFileResolver {
    }

    @Test
    @DisplayName("LocalFirstVideoSourceResolver reads original local MP4 directly in place without copying or deleting")
    void localVideoResolverReadsDirectlyInPlaceWithoutCopy() throws Exception {
        byte[] content = "synthetic-local-mp4-payload-bytes".getBytes(StandardCharsets.UTF_8);
        Path originalMp4 = tempDir.resolve("ep1-master.mp4");
        Files.write(originalMp4, content);

        DirectLocalBinaryStoragePort localPort = mock(DirectLocalBinaryStoragePort.class);
        when(localPort.resolveDirectReadableFile(any(StorageKey.class))).thenReturn(originalMp4);
        when(localPort.preserveOriginalOnClose()).thenReturn(true);
        StorageProviderResolverPort resolverPort = providerId -> localPort;

        LocalFirstVideoSourceResolver resolver = new LocalFirstVideoSourceResolver(resolverPort, testProperties());
        MediaVideoSourceSnapshot snapshot = new MediaVideoSourceSnapshot(
                UUID.randomUUID(), UUID.randomUUID(), 1,
                StorageProviderId.of("local-source"),
                StorageKey.of("ep1-master.mp4"),
                sha256(content),
                ContentHashStatus.SERVER_COMPUTED,
                content.length,
                MimeType.of("video/mp4")
        );

        try (DownloadedSourceScope scope = resolver.downloadVerifiedSource(snapshot)) {
            assertThat(scope.sourceFile().toRealPath()).isEqualTo(originalMp4.toRealPath());
            assertThat(scope.verifiedSizeBytes()).isEqualTo(content.length);
            assertThat(scope.verifiedSha256()).isEqualTo(snapshot.expectedContentHash());
            assertThat(scope.requiresPostEncodeStabilityCheck()).isTrue();
            scope.verifySourceUnchanged();
        }

        // Original MP4 must remain completely untouched and zero temp staging copies created
        assertThat(Files.exists(originalMp4)).isTrue();
        assertThat(Files.exists(tempDir.resolve("scratch"))).isFalse();
        verify(localPort, never()).openRange(any(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("LocalFirstVideoSourceResolver fails closed on retired/remote cloud providers (r2-movie, b2, r2)")
    void localVideoResolverFailsClosedOnRemoteProviders() throws Exception {
        BinaryStoragePort remotePort = mock(BinaryStoragePort.class);
        StorageProviderResolverPort resolverPort = providerId -> remotePort;
        LocalFirstVideoSourceResolver resolver = new LocalFirstVideoSourceResolver(resolverPort, testProperties());
        byte[] dummy = "dummy".getBytes(StandardCharsets.UTF_8);

        for (String provider : new String[]{"r2-movie", "b2", "r2"}) {
            MediaVideoSourceSnapshot snapshot = new MediaVideoSourceSnapshot(
                    UUID.randomUUID(), UUID.randomUUID(), 1,
                    StorageProviderId.of(provider),
                    StorageKey.of("videos/test.mp4"),
                    sha256(dummy),
                    ContentHashStatus.SERVER_COMPUTED,
                    dummy.length,
                    MimeType.of("video/mp4")
            );
            assertThatThrownBy(() -> resolver.downloadVerifiedSource(snapshot))
                    .as("Provider %s must be rejected fail-closed for canonical video packaging", provider)
                    .isInstanceOf(UnsupportedHlsSourceMediaException.class)
                    .hasMessageContaining("local-first");
        }
        verify(remotePort, never()).openRange(any(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("MediaAudioSourceResolver supports local-first direct reads AND shared-r2 audio downloads, rejecting r2-movie/b2")
    void audioSourceResolverSupportsLocalAndSharedR2AndRejectsRetiredVideoProviders() throws Exception {
        byte[] audioBytes = "synthetic-audio-track-m4a-content".getBytes(StandardCharsets.UTF_8);
        ContentHash audioHash = sha256(audioBytes);
        Path localAudio = tempDir.resolve("dub-vi.m4a");
        Files.write(localAudio, audioBytes);

        DirectLocalBinaryStoragePort localPort = mock(DirectLocalBinaryStoragePort.class);
        when(localPort.resolveDirectReadableFile(any(StorageKey.class))).thenReturn(localAudio);
        when(localPort.preserveOriginalOnClose()).thenReturn(true);

        BinaryStoragePort sharedR2Port = mock(BinaryStoragePort.class);
        when(sharedR2Port.openRange(any(StorageKey.class), anyLong(), anyLong()))
                .thenAnswer(inv -> new ByteArrayInputStream(audioBytes));

        StorageProviderResolverPort providerResolver = id -> {
            if ("local-source".equals(id.value())) {
                return localPort;
            }
            if ("r2".equals(id.value())) {
                return sharedR2Port;
            }
            throw new AssertionError("Unexpected provider lookup: " + id.value());
        };

        MediaAudioSourceResolver audioResolver = new MediaAudioSourceResolver(providerResolver, testProperties());

        // 1. Local-first audio: zero-copy direct read
        MediaAudioSourceSnapshot localSnap = new MediaAudioSourceSnapshot(
                UUID.randomUUID(), UUID.randomUUID(), 1,
                MediaVisibility.PUBLIC,
                StorageProviderId.of("local-source"),
                StorageKey.of("dub-vi.m4a"),
                audioHash,
                ContentHashStatus.SERVER_COMPUTED,
                audioBytes.length,
                MimeType.of("audio/mp4")
        );
        try (DownloadedSourceScope scope = audioResolver.downloadVerifiedAudioSource(localSnap)) {
            assertThat(scope.sourceFile().toRealPath()).isEqualTo(localAudio.toRealPath());
            assertThat(scope.verifiedSha256()).isEqualTo(audioHash);
        }
        assertThat(Files.exists(localAudio)).isTrue();

        // 2. Shared R2 browser-uploaded audio: bounded download + SHA-256 verified + cleaned on close
        MediaAudioSourceSnapshot r2Snap = new MediaAudioSourceSnapshot(
                UUID.randomUUID(), UUID.randomUUID(), 1,
                MediaVisibility.PRIVATE,
                StorageProviderId.of("r2"),
                StorageKey.of("audio/dub-vi.m4a"),
                audioHash,
                ContentHashStatus.SERVER_COMPUTED,
                audioBytes.length,
                MimeType.of("audio/mp4")
        );
        Path downloadedTempPath;
        try (DownloadedSourceScope scope = audioResolver.downloadVerifiedAudioSource(r2Snap)) {
            downloadedTempPath = scope.sourceFile();
            assertThat(Files.exists(downloadedTempPath)).isTrue();
            assertThat(scope.verifiedSha256()).isEqualTo(audioHash);
        }
        assertThat(Files.exists(downloadedTempPath)).isFalse();

        // 3. Retired providers r2-movie & b2 rejected fail-closed before touching storage
        for (String retired : new String[]{"r2-movie", "b2"}) {
            MediaAudioSourceSnapshot retiredSnap = new MediaAudioSourceSnapshot(
                    UUID.randomUUID(), UUID.randomUUID(), 1,
                    MediaVisibility.PRIVATE,
                    StorageProviderId.of(retired),
                    StorageKey.of("retired/audio.m4a"),
                    audioHash,
                    ContentHashStatus.SERVER_COMPUTED,
                    audioBytes.length,
                    MimeType.of("audio/mp4")
            );
            assertThatThrownBy(() -> audioResolver.downloadVerifiedAudioSource(retiredSnap))
                    .isInstanceOf(UnsupportedHlsSourceMediaException.class)
                    .hasMessageContaining(retired);
        }
    }
}
