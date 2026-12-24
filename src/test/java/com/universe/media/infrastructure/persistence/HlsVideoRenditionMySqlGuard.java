package com.universe.media.infrastructure.persistence;

import com.universe.test.TestDatabaseSupport;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Narrowly scoped fail-closed safety guard and cooperative exclusivity lock manager for
 * {@link HlsVideoRenditionMySqlAcceptanceTest}.
 *
 * <p>Requires explicit opt-in ({@code MS08_OPT04A_MYSQL_ENABLED=true}), explicit {@code TEST_MYSQL_PASS}
 * (strictly forbidding fallback to {@code MYSQL_ROOT_PASSWORD}, {@code DB_PASSWORD}, or {@code .env}),
 * loopback host ({@code localhost} or {@code 127.0.0.1}), exact port {@code 3306}, and exact schema
 * {@code kiemlai_test}. Never logs or returns credentials in exception messages.
 *
 * <p><strong>Held Cooperative Exclusivity (Fix C):</strong> Acquires and holds BOTH an OS-level
 * cooperative {@link FileLock} AND a dedicated MySQL session advisory lock
 * ({@code GET_LOCK('kiemlai_test_exclusive_acceptance_lock', 0)}) throughout the entire destructive
 * acceptance run, paired with {@code INFORMATION_SCHEMA.PROCESSLIST} inspection before reset.
 */
final class HlsVideoRenditionMySqlGuard {

    static final String OPT_IN_ENV = "MS08_OPT04A_MYSQL_ENABLED";
    static final String OPT_IN_PROP = "ms08.opt04a.mysql.enabled";
    static final String APPROVED_SCHEMA = "kiemlai_test";
    static final int APPROVED_PORT = 3306;
    static final String MYSQL_ADVISORY_LOCK_NAME = "kiemlai_test_exclusive_acceptance_lock";
    static final Path DEFAULT_LOCK_FILE = Path.of(
            System.getProperty("java.io.tmpdir"),
            "kiemlai-test-mysql-fixture.lock"
    );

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

    /**
     * Cooperative OS file lock held for the lifetime of an authorized test run.
     */
    static final class CooperativeFileLock implements AutoCloseable {
        private final Path lockPath;
        private final FileChannel channel;
        private final FileLock fileLock;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private CooperativeFileLock(Path lockPath, FileChannel channel, FileLock fileLock) {
            this.lockPath = lockPath;
            this.channel = channel;
            this.fileLock = fileLock;
        }

        static CooperativeFileLock tryAcquire(Path lockPath) {
            Objects.requireNonNull(lockPath, "lockPath cannot be null.");
            FileChannel ch = null;
            try {
                ch = FileChannel.open(
                        lockPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE
                );
                FileLock lock = ch.tryLock();
                if (lock == null) {
                    closeQuietly(ch);
                    throw new IllegalStateException(
                            "MS08-OPT04A MySQL fixture exclusivity gate rejected concurrent runner: "
                                    + "OS file lock already held at " + lockPath
                    );
                }
                return new CooperativeFileLock(lockPath, ch, lock);
            } catch (OverlappingFileLockException ex) {
                closeQuietly(ch);
                throw new IllegalStateException(
                        "MS08-OPT04A MySQL fixture exclusivity gate rejected overlapping runner in same JVM: "
                                + lockPath,
                        ex
                );
            } catch (IOException ex) {
                closeQuietly(ch);
                throw new IllegalStateException(
                        "Failed to acquire cooperative OS fixture lock at " + lockPath + ": " + ex.getMessage(),
                        ex
                );
            }
        }

        Path lockPath() {
            return lockPath;
        }

        boolean isHeld() {
            return !closed.get() && fileLock.isValid();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (fileLock.isValid()) {
                    fileLock.release();
                }
            } catch (IOException ignored) {
                // Best-effort release during teardown
            } finally {
                closeQuietly(channel);
            }
        }

        private static void closeQuietly(FileChannel ch) {
            if (ch != null) {
                try {
                    ch.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Held dual-layer exclusivity lease (OS file lock + MySQL advisory {@code GET_LOCK}) spanning
     * the full lifecycle of an authorized local {@code kiemlai_test} destructive acceptance run.
     */
    static final class ExclusiveFixtureLease implements AutoCloseable {
        private final CooperativeFileLock osFileLock;
        private final Connection advisoryLockConnection;
        private final String advisoryLockName;
        private final ServerIdentity serverIdentity;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Thread shutdownHook;

        private ExclusiveFixtureLease(
                CooperativeFileLock osFileLock,
                Connection advisoryLockConnection,
                String advisoryLockName,
                ServerIdentity serverIdentity
        ) {
            this.osFileLock = osFileLock;
            this.advisoryLockConnection = advisoryLockConnection;
            this.advisoryLockName = advisoryLockName;
            this.serverIdentity = serverIdentity;
            this.shutdownHook = new Thread(this::closeInternal, "opt04a-mysql-fixture-lock-cleanup");
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        }

        ServerIdentity serverIdentity() {
            return serverIdentity;
        }

        String advisoryLockName() {
            return advisoryLockName;
        }

        Path osLockPath() {
            return osFileLock.lockPath();
        }

        boolean isActive() {
            try {
                return !closed.get() && osFileLock.isHeld() && !advisoryLockConnection.isClosed();
            } catch (SQLException ex) {
                return false;
            }
        }

        @Override
        public void close() {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
            closeInternal();
        }

        private void closeInternal() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try (PreparedStatement ps = advisoryLockConnection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                ps.setString(1, advisoryLockName);
                ps.executeQuery();
            } catch (SQLException ignored) {
                // Closing connection also releases MySQL advisory lock automatically
            } finally {
                try {
                    advisoryLockConnection.close();
                } catch (SQLException ignored) {
                }
                osFileLock.close();
            }
        }
    }

    private HlsVideoRenditionMySqlGuard() {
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
                    "MS08-OPT04A MySQL safety gate rejected execution: explicit opt-in "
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
                throw new IllegalStateException("MS08-OPT04A MySQL safety gate rejected malformed host: " + effectiveHost);
            }
            hostOnly = effectiveHost.substring(0, colon).trim();
            String portStr = effectiveHost.substring(colon + 1).trim();
            try {
                port = Integer.parseInt(portStr);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("MS08-OPT04A MySQL safety gate rejected invalid port in host: " + effectiveHost);
            }
        }

        if (!"localhost".equalsIgnoreCase(hostOnly) && !"127.0.0.1".equals(hostOnly)) {
            throw new IllegalStateException(
                    "MS08-OPT04A MySQL safety gate rejected non-loopback host: " + hostOnly
            );
        }
        if (port != APPROVED_PORT) {
            throw new IllegalStateException(
                    "MS08-OPT04A MySQL safety gate rejected non-3306 port: " + port
            );
        }

        String rawSchema = firstNonBlank(sysProps.apply("test.mysql.db"), envVars.apply("TEST_MYSQL_DB"));
        String schema = rawSchema == null ? APPROVED_SCHEMA : rawSchema.trim();
        if (!APPROVED_SCHEMA.equals(schema)) {
            throw new IllegalStateException(
                    "MS08-OPT04A MySQL safety gate rejected unexpected schema '" + schema
                            + "'; only '" + APPROVED_SCHEMA + "' is permitted."
            );
        }

        String explicitPassword = firstNonBlank(sysProps.apply("test.mysql.pass"), envVars.apply("TEST_MYSQL_PASS"));
        if (explicitPassword == null) {
            throw new IllegalStateException(
                    "MS08-OPT04A MySQL safety gate rejected missing TEST_MYSQL_PASS "
                            + "(fallbacks to MYSQL_ROOT_PASSWORD, DB_PASSWORD, or .env are strictly forbidden)."
            );
        }

        String rawUser = firstNonBlank(sysProps.apply("test.mysql.user"), envVars.apply("TEST_MYSQL_USER"));
        String user = rawUser == null ? "root" : rawUser.trim();

        ValidatedTarget target = new ValidatedTarget(hostOnly, port, schema, user, explicitPassword);
        TestDatabaseSupport.validateDestructiveResetTarget(target.hostAndPort(), target.schema());
        return target;
    }

    /**
     * Acquires a held OS file lock + held MySQL advisory {@code GET_LOCK} AND verifies local MySQL 8.0
     * server identity and zero competing {@code PROCESSLIST} sessions on {@code kiemlai_test}.
     */
    static ExclusiveFixtureLease acquireExclusiveFixtureLease(ValidatedTarget target) {
        return acquireExclusiveFixtureLease(target, DEFAULT_LOCK_FILE, MYSQL_ADVISORY_LOCK_NAME);
    }

    static ExclusiveFixtureLease acquireExclusiveFixtureLease(
            ValidatedTarget target,
            Path osLockPath,
            String advisoryLockName
    ) {
        CooperativeFileLock osLock = CooperativeFileLock.tryAcquire(osLockPath);
        Connection lockConn = null;
        try {
            String url = "jdbc:mysql://" + target.hostAndPort() + "/mysql"
                    + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
            lockConn = DriverManager.getConnection(url, target.user(), target.password());

            try (PreparedStatement lockPs = lockConn.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                lockPs.setString(1, advisoryLockName);
                try (ResultSet rs = lockPs.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) != 1) {
                        throw new IllegalStateException(
                                "MS08-OPT04A MySQL fixture exclusivity gate aborted: advisory lock '"
                                        + advisoryLockName + "' is already held by another session."
                        );
                    }
                }
            }

            ServerIdentity identity;
            try (Statement stmt = lockConn.createStatement()) {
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
                                "MS08-OPT04A MySQL safety gate aborted reset: " + proc.getInt(1)
                                        + " other session(s) currently connected to " + APPROVED_SCHEMA + "."
                        );
                    }
                }
                identity = new ServerIdentity(ver, hostname, serverPort, APPROVED_SCHEMA);
            }

            return new ExclusiveFixtureLease(osLock, lockConn, advisoryLockName, identity);
        } catch (RuntimeException | SQLException ex) {
            if (lockConn != null) {
                try {
                    lockConn.close();
                } catch (SQLException ignored) {
                }
            }
            osLock.close();
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(
                    "Failed pre-reset exclusivity acquisition on local " + APPROVED_SCHEMA + ": " + ex.getMessage(),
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
