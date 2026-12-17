package com.universe.homepage.infrastructure.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DB-free unit tests verifying the fail-closed disposable schema safety guards in
 * {@link HomepageFlywayV109V110MigrationMySQLTest} (INT-F07).
 */
class HomepageFlywayMigrationGuardTest {

    @Test
    @DisplayName("INT-F07: Accepts distinct loopback:3306 disposable kiemlai_homepage_*_test schemas")
    void acceptsValidDisposableHomepageSchemas() {
        assertThat(HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "127.0.0.1:3306",
                "kiemlai_homepage_fresh_v111_test",
                "kiemlai_test",
                "kiemlai_homepage_inc_v108_v111_test",
                HomepageFlywayV109V110MigrationMySQLTest.FRESH_SCHEMA_PROP
        )).isEqualTo("kiemlai_homepage_fresh_v111_test");

        assertThat(HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "localhost",
                "kiemlai_homepage_inc_v108_v111_test",
                "kiemlai_test",
                "kiemlai_homepage_fresh_v111_test",
                HomepageFlywayV109V110MigrationMySQLTest.INCREMENTAL_SCHEMA_PROP
        )).isEqualTo("kiemlai_homepage_inc_v108_v111_test");
    }

    @Test
    @DisplayName("INT-F07: Missing or blank mandatory migration property fails explicitly (never silently skips)")
    void missingPropertyFailsExplicitly() {
        assertThatThrownBy(() -> HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "127.0.0.1:3306", null, "kiemlai_test", "kiemlai_homepage_fresh_v110_test",
                HomepageFlywayV109V110MigrationMySQLTest.INCREMENTAL_SCHEMA_PROP
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MANDATORY MIGRATION VERIFICATION CONFIG MISSING");

        assertThatThrownBy(() -> HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "127.0.0.1:3306", "   ", "kiemlai_test", "kiemlai_homepage_inc_v108_v110_test",
                HomepageFlywayV109V110MigrationMySQLTest.FRESH_SCHEMA_PROP
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MANDATORY MIGRATION VERIFICATION CONFIG MISSING");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "kiemlai_test",
            "kiemlai_universe",
            "kiemlai_screen_schema_test",
            "other_test",
            "kiemlai_homepage_bad;DROP_test"
    })
    @DisplayName("INT-F07: Rejects primary schema, unrelated schemas, and non-matching schema identifiers")
    void rejectsPrimaryOrUnrelatedSchemas(String unsafeSchema) {
        assertThatThrownBy(() -> HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "127.0.0.1:3306", unsafeSchema, "kiemlai_test", "kiemlai_homepage_other_test",
                HomepageFlywayV109V110MigrationMySQLTest.FRESH_SCHEMA_PROP
        )).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "mysql-aiven.example.com:21303",
            "127.0.0.1:3307",
            "10.0.0.5:3306"
    })
    @DisplayName("INT-F07: Rejects non-loopback or non-3306 hosts")
    void rejectsNonLoopbackOrNon3306Hosts(String unsafeHost) {
        assertThatThrownBy(() -> HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                unsafeHost, "kiemlai_homepage_fresh_v110_test", "kiemlai_test", "kiemlai_homepage_inc_v108_v110_test",
                HomepageFlywayV109V110MigrationMySQLTest.FRESH_SCHEMA_PROP
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("INT-F07: Rejects duplicate fresh and incremental schema names")
    void rejectsDuplicateFreshAndIncrementalSchemas() {
        assertThatThrownBy(() -> HomepageFlywayV109V110MigrationMySQLTest.validateDisposableHomepageSchema(
                "127.0.0.1:3306",
                "kiemlai_homepage_same_test",
                "kiemlai_test",
                "kiemlai_homepage_same_test",
                HomepageFlywayV109V110MigrationMySQLTest.FRESH_SCHEMA_PROP
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be distinct");
    }
}
