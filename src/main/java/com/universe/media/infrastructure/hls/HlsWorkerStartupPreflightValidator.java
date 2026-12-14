package com.universe.media.infrastructure.hls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Fail-closed startup preflight validator for the HLS encoding worker runtime.
 * Active ONLY when {@code media.hls.worker.enabled=true}.
 *
 * <p>Guarantees:
 * <ul>
 *     <li>Never prints or embeds credentials, secrets, access keys, or JDBC query strings.</li>
 *     <li>When {@code media.hls.worker.require-local-database=true}, refuses non-loopback or remote
 *     cloud (e.g. Aiven) JDBC targets before any worker scheduler starts.</li>
 *     <li>Verifies coherent prerequisite enablement for HYBRID vs LEGACY worker mode.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker", name = "enabled", havingValue = "true")
public class HlsWorkerStartupPreflightValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(HlsWorkerStartupPreflightValidator.class);
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    private final boolean hybridWorkerEnabled;
    private final boolean hybridStorageEnabled;
    private final boolean legacyR2StorageEnabled;
    private final boolean packagingEnabled;
    private final boolean scheduleEnabled;
    private final boolean requireLocalDatabase;
    private final String datasourceUrl;
    private final String flywayUrl;
    private final String webApplicationType;
    private final boolean localFirstEnabled;
    private final String rawSourceLocalityMode;

    private WorkerStartupPreflightReport lastReport;

    public HlsWorkerStartupPreflightValidator(
            boolean hybridWorkerEnabled,
            boolean hybridStorageEnabled,
            boolean legacyR2StorageEnabled,
            boolean packagingEnabled,
            boolean scheduleEnabled,
            boolean requireLocalDatabase,
            String datasourceUrl,
            String webApplicationType
    ) {
        this(
                hybridWorkerEnabled,
                hybridStorageEnabled,
                legacyR2StorageEnabled,
                packagingEnabled,
                scheduleEnabled,
                requireLocalDatabase,
                datasourceUrl,
                "",
                webApplicationType,
                false,
                HlsWorkerSourceLocalityMode.AUTO.name()
        );
    }

    public HlsWorkerStartupPreflightValidator(
            boolean hybridWorkerEnabled,
            boolean hybridStorageEnabled,
            boolean legacyR2StorageEnabled,
            boolean packagingEnabled,
            boolean scheduleEnabled,
            boolean requireLocalDatabase,
            String datasourceUrl,
            String flywayUrl,
            String webApplicationType
    ) {
        this(
                hybridWorkerEnabled,
                hybridStorageEnabled,
                legacyR2StorageEnabled,
                packagingEnabled,
                scheduleEnabled,
                requireLocalDatabase,
                datasourceUrl,
                flywayUrl,
                webApplicationType,
                false,
                HlsWorkerSourceLocalityMode.AUTO.name()
        );
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HlsWorkerStartupPreflightValidator(
            @Value("${media.hls.hybrid.worker.enabled:false}") boolean hybridWorkerEnabled,
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean hybridStorageEnabled,
            @Value("${media.hls.storage.r2.enabled:false}") boolean legacyR2StorageEnabled,
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.worker.schedule.enabled:false}") boolean scheduleEnabled,
            @Value("${media.hls.worker.require-local-database:false}") boolean requireLocalDatabase,
            @Value("${spring.datasource.url:}") String datasourceUrl,
            @Value("${spring.flyway.url:}") String flywayUrl,
            @Value("${spring.main.web-application-type:servlet}") String webApplicationType,
            @Value("${media.hls.local-first.enabled:false}") boolean localFirstEnabled,
            @Value("${media.hls.worker.source-locality-mode:AUTO}") String sourceLocalityMode
    ) {
        this.hybridWorkerEnabled = hybridWorkerEnabled;
        this.hybridStorageEnabled = hybridStorageEnabled;
        this.legacyR2StorageEnabled = legacyR2StorageEnabled;
        this.packagingEnabled = packagingEnabled;
        this.scheduleEnabled = scheduleEnabled;
        this.requireLocalDatabase = requireLocalDatabase;
        this.datasourceUrl = datasourceUrl != null ? datasourceUrl : "";
        this.flywayUrl = flywayUrl != null ? flywayUrl : "";
        this.webApplicationType = webApplicationType != null ? webApplicationType.trim().toLowerCase(Locale.ROOT) : "servlet";
        this.localFirstEnabled = localFirstEnabled;
        this.rawSourceLocalityMode = sourceLocalityMode != null ? sourceLocalityMode : "";
    }

    @Override
    public void afterPropertiesSet() {
        this.lastReport = validate();
        log.info(
                "HLS worker startup preflight PASSED: mode={}, sourceLocality={}, webAppType={}, dbTarget={}, scheduleEnabled={}, localDbGuard={}",
                lastReport.mode(),
                lastReport.effectiveSourceLocality(),
                lastReport.webApplicationType(),
                lastReport.sanitizedDbTarget(),
                lastReport.scheduleEnabled(),
                lastReport.localDatabaseGuardEnabled()
        );
    }

    public WorkerStartupPreflightReport validate() {
        if (!packagingEnabled) {
            throw new IllegalStateException(
                    "HLS worker preflight failed: media.hls.packaging.enabled must be true when media.hls.worker.enabled=true."
            );
        }
        String mode = hybridWorkerEnabled ? "HYBRID" : "LEGACY";
        if (hybridWorkerEnabled && !hybridStorageEnabled) {
            throw new IllegalStateException(
                    "HLS worker preflight failed: media.hls.hybrid.storage.enabled must be true when media.hls.hybrid.worker.enabled=true."
            );
        }
        if (!hybridWorkerEnabled && !legacyR2StorageEnabled) {
            throw new IllegalStateException(
                    "HLS worker preflight failed: media.hls.storage.r2.enabled must be true for LEGACY worker mode."
            );
        }

        HlsWorkerSourceLocalityMode localityMode = HlsWorkerSourceLocalityMode.parse(rawSourceLocalityMode);
        localityMode.resolveFilter(localFirstEnabled);

        ParsedJdbcTarget jdbcTarget = parseSanitizedJdbcTarget(datasourceUrl);
        if (requireLocalDatabase) {
            validateLoopbackDatabaseTarget("spring.datasource.url", datasourceUrl);
            if (!flywayUrl.isBlank()) {
                validateLoopbackDatabaseTarget("spring.flyway.url", flywayUrl);
            }
        }

        return new WorkerStartupPreflightReport(
                mode,
                webApplicationType,
                jdbcTarget.sanitizedDisplay(),
                scheduleEnabled,
                hybridStorageEnabled,
                requireLocalDatabase,
                localityMode.effectiveLabel(localFirstEnabled)
        );
    }

    public WorkerStartupPreflightReport getLastReport() {
        return lastReport;
    }

    public static void validateLoopbackDatabaseTarget(String propertyName, String rawJdbcUrl) {
        ParsedJdbcTarget jdbcTarget = parseSanitizedJdbcTarget(rawJdbcUrl);
        if (!jdbcTarget.isLoopback()) {
            throw new IllegalStateException(
                    "HLS startup preflight REFUSED non-local database target for " + propertyName
                            + " [" + jdbcTarget.sanitizedDisplay()
                            + "] because media.hls.worker.require-local-database=true. "
                            + "Point DB_URL/spring.flyway.url to an isolated local loopback MySQL database."
            );
        }
    }

    public static ParsedJdbcTarget parseSanitizedJdbcTarget(String rawJdbcUrl) {
        if (rawJdbcUrl == null || rawJdbcUrl.isBlank()) {
            return new ParsedJdbcTarget("UNCONFIGURED", -1, "", false);
        }
        String trimmed = rawJdbcUrl.trim();
        int qIdx = trimmed.indexOf('?');
        String withoutQuery = qIdx >= 0 ? trimmed.substring(0, qIdx) : trimmed;
        String stripped = withoutQuery.startsWith("jdbc:") ? withoutQuery.substring(5) : withoutQuery;
        try {
            URI uri = URI.create(stripped);
            String host = uri.getHost();
            int port = uri.getPort();
            String path = uri.getPath() != null ? uri.getPath() : "";
            String dbName = path.startsWith("/") ? path.substring(1) : path;
            if (host == null || host.isBlank()) {
                return new ParsedJdbcTarget("UNPARSEABLE", -1, "", false);
            }
            String normalizedHost = host.trim().toLowerCase(Locale.ROOT);
            boolean loopback = LOOPBACK_HOSTS.contains(normalizedHost);
            return new ParsedJdbcTarget(normalizedHost, port, dbName, loopback);
        } catch (IllegalArgumentException ex) {
            return new ParsedJdbcTarget("UNPARSEABLE", -1, "", false);
        }
    }

    public record ParsedJdbcTarget(
            String host,
            int port,
            String database,
            boolean isLoopback
    ) {
        public String sanitizedDisplay() {
            String portPart = port > 0 ? (":" + port) : "";
            String dbPart = (database != null && !database.isBlank()) ? ("/" + database) : "";
            return host + portPart + dbPart;
        }
    }

    public record WorkerStartupPreflightReport(
            String mode,
            String webApplicationType,
            String sanitizedDbTarget,
            boolean scheduleEnabled,
            boolean hybridStorageEnabled,
            boolean localDatabaseGuardEnabled,
            String effectiveSourceLocality
    ) {
        public WorkerStartupPreflightReport(
                String mode,
                String webApplicationType,
                String sanitizedDbTarget,
                boolean scheduleEnabled,
                boolean hybridStorageEnabled,
                boolean localDatabaseGuardEnabled
        ) {
            this(
                    mode,
                    webApplicationType,
                    sanitizedDbTarget,
                    scheduleEnabled,
                    hybridStorageEnabled,
                    localDatabaseGuardEnabled,
                    HlsWorkerSourceLocalityMode.AUTO.name()
            );
        }
    }
}
