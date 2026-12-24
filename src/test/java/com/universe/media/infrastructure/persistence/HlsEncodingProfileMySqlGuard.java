package com.universe.media.infrastructure.persistence;

import com.universe.test.TestDatabaseSupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Function;

/**
 * Narrowly scoped fail-closed safety guard for {@link HlsEncodingProfileMySqlAcceptanceTest}.
 *
 * <p>Requires explicit opt-in ({@code MS08_OPT03_MYSQL_ENABLED=true}), explicit {@code TEST_MYSQL_PASS}
 * (strictly forbidding fallback to {@code MYSQL_ROOT_PASSWORD}, {@code DB_PASSWORD}, or {@code .env}),
 * loopback host ({@code localhost} or {@code 127.0.0.1}), exact port {@code 3306}, and exact schema
 * {@code kiemlai_test}. Never logs or returns credentials in exception messages.
 */
final class HlsEncodingProfileMySqlGuard {

    static final String OPT_IN_ENV = "MS08_OPT03_MYSQL_ENABLED";
    static final String OPT_IN_PROP = "ms08.opt03.mysql.enabled";
    static final String APPROVED_SCHEMA = "kiemlai_test";
    static final int APPROVED_PORT = 3306;

    record ValidatedTarget(String host, int port, String schema, String user, String password) {
        String hostAndPort() {
            return host + ":" + port;
        }

        String jdbcUrl() {
            return "jdbc:mysql://" + hostAndPort() + "/" + schema
                    + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
        }
    }

    record ServerIdentity(String version, String hostname, int port, String currentDatabase) {
    }

    private HlsEncodingProfileMySqlGuard() {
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
                    "MS08-OPT03 MySQL safety gate rejected execution: explicit opt-in "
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
                throw new IllegalStateException("MS08-OPT03 MySQL safety gate rejected malformed host: " + effectiveHost);
            }
            hostOnly = effectiveHost.substring(0, colon).trim();
            String portStr = effectiveHost.substring(colon + 1).trim();
            try {
                port = Integer.parseInt(portStr);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("MS08-OPT03 MySQL safety gate rejected invalid port in host: " + effectiveHost);
            }
        }

        if (!"localhost".equalsIgnoreCase(hostOnly) && !"127.0.0.1".equals(hostOnly)) {
            throw new IllegalStateException(
                    "MS08-OPT03 MySQL safety gate rejected non-loopback host: " + hostOnly
            );
        }
        if (port != APPROVED_PORT) {
            throw new IllegalStateException(
                    "MS08-OPT03 MySQL safety gate rejected non-3306 port: " + port
            );
        }

        String rawSchema = firstNonBlank(sysProps.apply("test.mysql.db"), envVars.apply("TEST_MYSQL_DB"));
        String schema = rawSchema == null ? APPROVED_SCHEMA : rawSchema.trim();
        if (!APPROVED_SCHEMA.equals(schema)) {
            throw new IllegalStateException(
                    "MS08-OPT03 MySQL safety gate rejected unexpected schema '" + schema
                            + "'; only '" + APPROVED_SCHEMA + "' is permitted."
            );
        }

        String explicitPassword = firstNonBlank(sysProps.apply("test.mysql.pass"), envVars.apply("TEST_MYSQL_PASS"));
        if (explicitPassword == null) {
            throw new IllegalStateException(
                    "MS08-OPT03 MySQL safety gate rejected missing TEST_MYSQL_PASS "
                            + "(fallbacks to MYSQL_ROOT_PASSWORD, DB_PASSWORD, or .env are strictly forbidden)."
            );
        }

        String rawUser = firstNonBlank(sysProps.apply("test.mysql.user"), envVars.apply("TEST_MYSQL_USER"));
        String user = rawUser == null ? "root" : rawUser.trim();

        ValidatedTarget target = new ValidatedTarget(hostOnly, port, schema, user, explicitPassword);
        TestDatabaseSupport.validateDestructiveResetTarget(target.hostAndPort(), target.schema());
        return target;
    }

    static ServerIdentity verifyExclusiveLocalAccessBeforeReset(ValidatedTarget target) {
        String url = "jdbc:mysql://" + target.hostAndPort() + "/mysql"
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
        try (Connection conn = DriverManager.getConnection(url, target.user(), target.password());
             Statement stmt = conn.createStatement()) {
            String ver;
            String hostname;
            int serverPort;
            try (ResultSet meta = stmt.executeQuery("SELECT VERSION(), @@hostname, @@port")) {
                if (!meta.next()) {
                    throw new IllegalStateException("Unable to read MySQL server identity before reset.");
                }
                ver = meta.getString(1);
                hostname = meta.getString(2);
                serverPort = meta.getInt(3);
            }
            if (ver == null || !ver.startsWith("8.0.")) {
                throw new IllegalStateException("Unexpected local MySQL version: " + ver);
            }
            if (serverPort != APPROVED_PORT) {
                throw new IllegalStateException("Unexpected MySQL server port: " + serverPort);
            }
            try (ResultSet proc = stmt.executeQuery(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.PROCESSLIST WHERE DB = '"
                            + APPROVED_SCHEMA + "' AND ID <> CONNECTION_ID()")) {
                if (proc.next() && proc.getInt(1) > 0) {
                    throw new IllegalStateException(
                            "MS08-OPT03 MySQL safety gate aborted reset: " + proc.getInt(1)
                                    + " other session(s) currently connected to " + APPROVED_SCHEMA + "."
                    );
                }
            }
            return new ServerIdentity(ver, hostname, serverPort, APPROVED_SCHEMA);
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed pre-reset isolation verification on local " + APPROVED_SCHEMA + ": " + ex.getMessage(),
                    ex
            );
        }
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
