package com.universe.media.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsVideoRenditionMySqlGuardTest {

    @Test
    void rejectsMissingOptInNonLoopbackHostUnexpectedPortUnexpectedSchemaAndMissingPassword() {
        Map<String, String> empty = Map.of();

        assertThrows(IllegalStateException.class, () -> HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of("TEST_MYSQL_PASS", "synthetic-secret")::get
        ));
        assertThrows(IllegalStateException.class, () -> HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of(
                        "MS08_OPT04A_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "mysql-prod.aivencloud.com:3306",
                        "TEST_MYSQL_PASS", "synthetic-secret"
                )::get
        ));
        assertThrows(IllegalStateException.class, () -> HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of(
                        "MS08_OPT04A_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "127.0.0.1:3307",
                        "TEST_MYSQL_PASS", "synthetic-secret"
                )::get
        ));
        assertThrows(IllegalStateException.class, () -> HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of(
                        "MS08_OPT04A_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_DB", "defaultdb",
                        "TEST_MYSQL_PASS", "synthetic-secret"
                )::get
        ));

        IllegalStateException missingPass = assertThrows(IllegalStateException.class, () -> HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of(
                        "MS08_OPT04A_MYSQL_ENABLED", "true",
                        "DB_PASSWORD", "must-never-use",
                        "MYSQL_ROOT_PASSWORD", "must-never-use-2"
                )::get
        ));
        assertFalse(missingPass.getMessage().contains("must-never-use"));

        var target = HlsVideoRenditionMySqlGuard.validateAndResolve(
                empty::get, Map.of(
                        "MS08_OPT04A_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "127.0.0.1:3306",
                        "TEST_MYSQL_DB", "kiemlai_test",
                        "TEST_MYSQL_PASS", "synthetic-secret"
                )::get
        );
        assertEquals("127.0.0.1", target.host());
        assertEquals(3306, target.port());
        assertEquals("kiemlai_test", target.schema());
    }

    @Test
    void cooperativeOsFileLockBlocksOverlappingAcquisitionAndReleasesCleanly(@TempDir Path tempDir) {
        Path lockFile = tempDir.resolve("kiemlai-test-fixture.lock");
        try (var first = HlsVideoRenditionMySqlGuard.CooperativeFileLock.tryAcquire(lockFile)) {
            assertTrue(first.isHeld());
            assertThrows(IllegalStateException.class,
                    () -> HlsVideoRenditionMySqlGuard.CooperativeFileLock.tryAcquire(lockFile));
        }
        // After release, subsequent runner can acquire cleanly
        try (var second = HlsVideoRenditionMySqlGuard.CooperativeFileLock.tryAcquire(lockFile)) {
            assertTrue(second.isHeld());
        }
    }
}
