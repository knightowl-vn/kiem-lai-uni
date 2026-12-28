package com.universe.media.application.hls;

import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Phase C3 source invariant: every {@code putImmutablePublicTextArtifact(masterManifestKey, ...)}
 * write in {@link IncrementalHlsRenditionCoordinator} is immediately preceded by an authoritative
 * {@code requireLeaseHeld(leaseToken, leaseCheck)} fencing guard.
 */
@DisplayName("Phase C3: Master-Manifest PUT Remote-Write Lease Fencing Verification")
class IncrementalHlsMasterManifestFencingTest {

    @Test
    @DisplayName("Every putImmutablePublicTextArtifact call in IncrementalHlsRenditionCoordinator is fenced immediately beforehand by requireLeaseHeld")
    void everyMasterManifestPutIsImmediatelyPrecededByRequireLeaseHeld() throws Exception {
        Path source = Path.of("src/main/java/com/universe/media/application/hls/IncrementalHlsRenditionCoordinator.java");
        String content = Files.readString(source);
        String[] lines = content.split("\\R");

        int putCallsFound = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("storagePort.putImmutablePublicTextArtifact(")) {
                putCallsFound++;
                boolean foundFencing = false;
                for (int back = Math.max(0, i - 5); back < i; back++) {
                    if (lines[back].contains("requireLeaseHeld(")) {
                        foundFencing = true;
                        break;
                    }
                }
                assertThat(foundFencing)
                        .as("Line %d putImmutablePublicTextArtifact must be fenced by requireLeaseHeld within preceding 5 lines", i + 1)
                        .isTrue();
            }
        }
        assertThat(putCallsFound).isGreaterThanOrEqualTo(3);
    }
}
