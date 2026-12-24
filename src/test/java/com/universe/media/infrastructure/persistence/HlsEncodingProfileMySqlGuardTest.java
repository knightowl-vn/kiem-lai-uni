package com.universe.media.infrastructure.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(value = 15, unit = TimeUnit.SECONDS)
@DisplayName("MS08-OPT03 MySQL Safety Guard Unit Tests")
class HlsEncodingProfileMySqlGuardTest {

    private static Function<String, String> fromMap(Map<String, String> values) {
        return values::get;
    }

    @Test
    @DisplayName("Rejects missing or false MS08_OPT03_MYSQL_ENABLED opt-in")
    void rejectsMissingOrFalseOptIn() {
        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of("TEST_MYSQL_PASS", "synthetic"))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MS08_OPT03_MYSQL_ENABLED=true");

        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of("MS08_OPT03_MYSQL_ENABLED", "false", "TEST_MYSQL_PASS", "synthetic"))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MS08_OPT03_MYSQL_ENABLED=true");
    }

    @Test
    @DisplayName("Rejects missing TEST_MYSQL_PASS even when MYSQL_ROOT_PASSWORD or DB_PASSWORD are present")
    void rejectsMissingExplicitTestPasswordWithoutFallback() {
        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "MYSQL_ROOT_PASSWORD", "forbidden-fallback",
                        "DB_PASSWORD", "forbidden-prod"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TEST_MYSQL_PASS")
                .hasMessageNotContaining("forbidden-fallback")
                .hasMessageNotContaining("forbidden-prod");
    }

    @Test
    @DisplayName("Rejects non-loopback host, non-3306 port, and any schema other than kiemlai_test")
    void rejectsUnsafeHostPortAndSchema() {
        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "mysql-prod.aivencloud.com:25060",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-loopback");

        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "127.0.0.1:3307",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-3306");

        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_DB", "defaultdb",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kiemlai_test");

        assertThatThrownBy(() -> HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_DB", "kiemlai_other_test",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kiemlai_test");
    }

    @Test
    @DisplayName("Accepts explicitly opted-in loopback localhost/127.0.0.1:3306 kiemlai_test target with TEST_MYSQL_PASS")
    void acceptsApprovedLoopbackTarget() {
        HlsEncodingProfileMySqlGuard.ValidatedTarget t1 = HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_PASS", "synthetic-only"
                ))
        );
        assertThat(t1.host()).isEqualTo("localhost");
        assertThat(t1.port()).isEqualTo(3306);
        assertThat(t1.schema()).isEqualTo("kiemlai_test");
        assertThat(t1.user()).isEqualTo("root");

        HlsEncodingProfileMySqlGuard.ValidatedTarget t2 = HlsEncodingProfileMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "MS08_OPT03_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "127.0.0.1:3306",
                        "TEST_MYSQL_DB", "kiemlai_test",
                        "TEST_MYSQL_PASS", "synthetic-only"
                ))
        );
        assertThat(t2.host()).isEqualTo("127.0.0.1");
        assertThat(t2.port()).isEqualTo(3306);
        assertThat(t2.schema()).isEqualTo("kiemlai_test");
    }
}
