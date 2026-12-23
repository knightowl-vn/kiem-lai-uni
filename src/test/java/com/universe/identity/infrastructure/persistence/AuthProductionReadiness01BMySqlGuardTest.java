package com.universe.identity.infrastructure.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AuthProductionReadiness01BMySqlGuard Safety Guard Unit Tests")
class AuthProductionReadiness01BMySqlGuardTest {

    private static Function<String, String> fromMap(Map<String, String> map) {
        return map::get;
    }

    @Test
    @DisplayName("Rejects execution when explicit AUTH_PR01B_MYSQL_ENABLED opt-in is missing or false")
    void rejectsMissingOrFalseOptIn() {
        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of("TEST_MYSQL_PASS", "synthetic"))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUTH_PR01B_MYSQL_ENABLED");

        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of("AUTH_PR01B_MYSQL_ENABLED", "false", "TEST_MYSQL_PASS", "synthetic"))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUTH_PR01B_MYSQL_ENABLED");
    }

    @Test
    @DisplayName("Rejects missing TEST_MYSQL_PASS even when MYSQL_ROOT_PASSWORD or DB_PASSWORD are present")
    void rejectsMissingTestMysqlPassAndForbidsFallbacks() {
        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "AUTH_PR01B_MYSQL_ENABLED", "true",
                        "MYSQL_ROOT_PASSWORD", "forbidden-root-fallback",
                        "DB_PASSWORD", "forbidden-prod-fallback"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TEST_MYSQL_PASS");
    }

    @Test
    @DisplayName("Rejects non-loopback host")
    void rejectsNonLoopbackHost() {
        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "AUTH_PR01B_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "mysql.aivencloud.example:3306",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-loopback");
    }

    @Test
    @DisplayName("Rejects non-3306 port")
    void rejectsNonApprovedPort() {
        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "AUTH_PR01B_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_HOST", "127.0.0.1:3307",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("3306");
    }

    @Test
    @DisplayName("Rejects unexpected schema name even when ending with _test")
    void rejectsUnexpectedSchema() {
        assertThatThrownBy(() -> AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                fromMap(Map.of()),
                fromMap(Map.of(
                        "AUTH_PR01B_MYSQL_ENABLED", "true",
                        "TEST_MYSQL_DB", "other_agent_test",
                        "TEST_MYSQL_PASS", "synthetic"
                ))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kiemlai_test");
    }

    @Test
    @DisplayName("Accepts valid explicit opt-in with loopback host, port 3306, kiemlai_test, and TEST_MYSQL_PASS")
    void acceptsValidLocalConfiguration() {
        AuthProductionReadiness01BMySqlGuard.ValidatedTarget target =
                AuthProductionReadiness01BMySqlGuard.validateAndResolve(
                        fromMap(Map.of()),
                        fromMap(Map.of(
                                "AUTH_PR01B_MYSQL_ENABLED", "true",
                                "TEST_MYSQL_HOST", "127.0.0.1:3306",
                                "TEST_MYSQL_DB", "kiemlai_test",
                                "TEST_MYSQL_PASS", "synthetic"
                        ))
                );
        assertThat(target.host()).isEqualTo("127.0.0.1");
        assertThat(target.port()).isEqualTo(3306);
        assertThat(target.schema()).isEqualTo("kiemlai_test");
        assertThat(target.hostAndPort()).isEqualTo("127.0.0.1:3306");
    }
}
