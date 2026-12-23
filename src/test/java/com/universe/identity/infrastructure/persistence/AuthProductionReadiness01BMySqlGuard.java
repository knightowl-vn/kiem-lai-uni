package com.universe.identity.infrastructure.persistence;

import java.util.function.Function;

/**
 * Narrowly scoped fail-closed safety guard for {@link AuthProductionReadiness01BMySqlIntegrationTest}.
 *
 * <p>Requires explicit opt-in ({@code AUTH_PR01B_MYSQL_ENABLED=true}), explicit {@code TEST_MYSQL_PASS}
 * (strictly forbidding fallback to {@code MYSQL_ROOT_PASSWORD} or {@code DB_PASSWORD}), loopback host
 * ({@code localhost} or {@code 127.0.0.1}), port {@code 3306}, and exact schema {@code kiemlai_test}.
 */
final class AuthProductionReadiness01BMySqlGuard {

    static final String OPT_IN_ENV = "AUTH_PR01B_MYSQL_ENABLED";
    static final String OPT_IN_PROP = "auth.pr01b.mysql.enabled";
    static final String APPROVED_SCHEMA = "kiemlai_test";
    static final int APPROVED_PORT = 3306;

    record ValidatedTarget(String host, int port, String schema, String user, String password) {
        String hostAndPort() {
            return host + ":" + port;
        }
    }

    private AuthProductionReadiness01BMySqlGuard() {
    }

    static ValidatedTarget validateAndResolve() {
        return validateAndResolve(System::getProperty, System::getenv);
    }

    static ValidatedTarget validateAndResolve(
            Function<String, String> sysProps,
            Function<String, String> envVars
    ) {
        String optIn = firstNonBlank(sysProps.apply(OPT_IN_PROP), envVars.apply(OPT_IN_ENV));
        if (!"true".equalsIgnoreCase(optIn)) {
            throw new IllegalStateException(
                    "PROD01B safety gate rejected execution: explicit opt-in "
                            + OPT_IN_ENV + "=true is required."
            );
        }

        String rawHost = firstNonBlank(sysProps.apply("test.mysql.host"), envVars.apply("TEST_MYSQL_HOST"));
        String effectiveHost = rawHost == null ? "localhost:3306" : rawHost.trim();
        String hostOnly = effectiveHost;
        int port = APPROVED_PORT;
        int colon = effectiveHost.indexOf(':');
        if (colon >= 0) {
            if (effectiveHost.indexOf(':', colon + 1) >= 0) {
                throw new IllegalStateException("PROD01B safety gate rejected malformed host: " + effectiveHost);
            }
            hostOnly = effectiveHost.substring(0, colon).trim();
            String portStr = effectiveHost.substring(colon + 1).trim();
            try {
                port = Integer.parseInt(portStr);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("PROD01B safety gate rejected invalid port in host: " + effectiveHost);
            }
        }

        if (!"localhost".equalsIgnoreCase(hostOnly) && !"127.0.0.1".equals(hostOnly)) {
            throw new IllegalStateException(
                    "PROD01B safety gate rejected non-loopback host: " + hostOnly
            );
        }
        if (port != APPROVED_PORT) {
            throw new IllegalStateException(
                    "PROD01B safety gate rejected non-3306 port: " + port
            );
        }

        String rawSchema = firstNonBlank(sysProps.apply("test.mysql.db"), envVars.apply("TEST_MYSQL_DB"));
        String schema = rawSchema == null ? APPROVED_SCHEMA : rawSchema.trim();
        if (!APPROVED_SCHEMA.equals(schema)) {
            throw new IllegalStateException(
                    "PROD01B safety gate rejected unexpected schema '" + schema
                            + "'; only '" + APPROVED_SCHEMA + "' is permitted."
            );
        }

        String explicitPassword = firstNonBlank(sysProps.apply("test.mysql.pass"), envVars.apply("TEST_MYSQL_PASS"));
        if (explicitPassword == null) {
            throw new IllegalStateException(
                    "PROD01B safety gate rejected missing TEST_MYSQL_PASS "
                            + "(fallbacks to MYSQL_ROOT_PASSWORD and DB_PASSWORD are forbidden)."
            );
        }

        String rawUser = firstNonBlank(sysProps.apply("test.mysql.user"), envVars.apply("TEST_MYSQL_USER"));
        String user = rawUser == null ? "root" : rawUser.trim();

        return new ValidatedTarget(hostOnly, port, schema, user, explicitPassword);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }
}
