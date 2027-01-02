package com.universe.configuration;

import com.universe.identity.infrastructure.security.TrustedClientIpResolver;
import com.universe.shared.runtime.KiemLaiRuntimeRole;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fail-closed startup guard that validates security-critical configuration when the
 * {@code prod} or {@code production} Spring profile is active.
 *
 * <p>Registered via {@code META-INF/spring.factories} on
 * {@link ApplicationEnvironmentPreparedEvent} so validation runs strictly BEFORE
 * {@code ApplicationContext}, {@code DataSource}, {@code HikariCP}, and {@code Flyway}
 * initialization.
 *
 * <p>Error messages contain ONLY property names and violation reasons — never secret
 * values, passwords, tokens, keys, or JDBC connection strings.
 */
public class ProductionConfigurationGuard
        implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {

    private static final int MIN_REMEMBER_ME_KEY_LENGTH = 32;
    private static final int MIN_DISTINCT_KEY_CHARS = 4;
    private static final List<String> FORBIDDEN_KEY_MARKERS = List.of(
            "ci-", "test-", "dev-", "changeme", "default", "example"
    );
    private static final String SSL_MODE_PARAM = "sslMode";
    private static final Set<String> LEGACY_SSL_PARAMS = Set.of(
            "usessl", "verifyservercertificate", "requiressl"
    );
    private static final Set<String> INSECURE_TLS_PROTOCOLS = Set.of(
            "sslv2", "sslv3", "tlsv1", "tlsv1.0", "tlsv1.1"
    );
    private static final List<String> FORBIDDEN_OVERRIDE_PROPERTIES = List.of(
            "spring.datasource.hikari.jdbc-url",
            "spring.datasource.hikari.data-source-class-name",
            "spring.datasource.jndi-name",
            "spring.flyway.url",
            "spring.flyway.user",
            "spring.flyway.password"
    );
    private static final Set<String> ALLOWED_HIKARI_DS_NETWORK_PROPERTIES = Set.of(
            "connecttimeout",
            "sockettimeout",
            "tcpkeepalive"
    );

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        validate(event.getEnvironment());
    }

    public static void validate(ConfigurableEnvironment environment) {
        if (environment == null || !environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            return;
        }

        List<String> violations = new ArrayList<>();
        KiemLaiRuntimeRole role = KiemLaiRuntimeRole.LOCAL_DEV_INTEGRATED;
        String rawRole = environment.getProperty("kiemlai.runtime.role", "LOCAL_DEV_INTEGRATED");
        try {
            role = KiemLaiRuntimeRole.parseOrDefault(rawRole);
        } catch (IllegalArgumentException ex) {
            violations.add(ex.getMessage());
        }

        if (role == KiemLaiRuntimeRole.MEDIA_WORKER) {
            validateWorkerFlywayAndSchema(environment, violations);
            validateErrorSettings(environment, violations);
            validateDatasourceUrl(environment, violations);
            validateDatasourceOverrides(environment, violations);
            validateWorkerUploadSecurity(environment, violations);
        } else {
            validateBaseUrl(environment, violations);
            validateCookieSettings(environment, violations);
            validateRememberMeKey(environment, violations);
            validateFlywayAndSchema(environment, violations);
            validateErrorSettings(environment, violations);
            validateDatasourceUrl(environment, violations);
            validateDatasourceOverrides(environment, violations);
            validateProxySettings(environment, violations);
            validateMailTlsSettings(environment, violations);
        }

        if (!violations.isEmpty()) {
            throw new IllegalStateException(
                    "Production configuration guard failed closed (" + violations.size() + " violation(s)): "
                            + String.join("; ", violations)
            );
        }
    }

    private static void validateWorkerFlywayAndSchema(ConfigurableEnvironment env, List<String> violations) {
        validateBooleanProperty(env, "spring.flyway.enabled", false, violations);
        validateDdlAuto(env, violations);
        validateSqlInitMode(env, violations);
    }

    private static void validateWorkerUploadSecurity(ConfigurableEnvironment env, List<String> violations) {
        boolean uploadEnabled = Boolean.parseBoolean(env.getProperty("media.worker.upload.enabled", "false"));
        if (!uploadEnabled) {
            return;
        }
        String secret = safeGetProperty(env, "media.worker.upload.signing-secret", violations);
        if (secret == null || secret.isBlank()) {
            violations.add("media.worker.upload.signing-secret must be set when media.worker.upload.enabled=true");
            return;
        }
        if (secret.length() < MIN_REMEMBER_ME_KEY_LENGTH) {
            violations.add("media.worker.upload.signing-secret must be at least " + MIN_REMEMBER_ME_KEY_LENGTH + " characters");
        }
        if (secret.chars().distinct().count() < MIN_DISTINCT_KEY_CHARS) {
            violations.add("media.worker.upload.signing-secret must not consist of trivially repeated characters");
        }
    }

    private static void validateBaseUrl(ConfigurableEnvironment env, List<String> violations) {
        String raw = safeGetProperty(env, "app.base-url", violations);
        if (raw == null || raw.isBlank()) {
            violations.add("app.base-url must be set");
            return;
        }
        String normalized = raw.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        URI uri;
        try {
            uri = new URI(normalized);
        } catch (URISyntaxException ex) {
            violations.add("app.base-url must be a valid https origin");
            return;
        }
        if (uri.getScheme() == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            violations.add("app.base-url must use https scheme");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            violations.add("app.base-url must include a valid host");
        } else if (isLoopbackOrUnspecifiedHost(host)) {
            violations.add("app.base-url must not target localhost or a loopback address");
        }
        int port = uri.getPort();
        if (port != -1 && (port <= 0 || port > 65535)) {
            violations.add("app.base-url port must be between 1 and 65535");
        }
        if (uri.getRawUserInfo() != null) {
            violations.add("app.base-url must not include embedded credentials");
        }
        if (uri.getRawQuery() != null) {
            violations.add("app.base-url must not include a query string");
        }
        if (uri.getRawFragment() != null) {
            violations.add("app.base-url must not include a fragment");
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty()) {
            violations.add("app.base-url must be a root origin without a path");
        }
    }

    private static void validateCookieSettings(ConfigurableEnvironment env, List<String> violations) {
        validateBooleanProperty(env, "server.servlet.session.cookie.secure", true, violations);
        validateBooleanDefaultTrue(env, "server.servlet.session.cookie.http-only", violations);
        validateExactProperty(env, "server.servlet.session.cookie.same-site", "lax", violations);
        validateBooleanProperty(env, "security.remember-me.secure-cookie", true, violations);
    }

    private static void validateRememberMeKey(ConfigurableEnvironment env, List<String> violations) {
        String key = safeGetProperty(env, "security.remember-me.key", violations);
        if (key == null || key.isBlank()) {
            violations.add("security.remember-me.key must be set");
            return;
        }
        if (key.length() < MIN_REMEMBER_ME_KEY_LENGTH) {
            violations.add("security.remember-me.key must be at least " + MIN_REMEMBER_ME_KEY_LENGTH + " characters");
        }
        if (key.chars().distinct().count() < MIN_DISTINCT_KEY_CHARS) {
            violations.add("security.remember-me.key must not consist of trivially repeated characters");
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (String marker : FORBIDDEN_KEY_MARKERS) {
            if (lower.startsWith(marker) || lower.contains(marker)) {
                violations.add("security.remember-me.key must not contain placeholder or dev/test markers");
                break;
            }
        }
    }

    private static void validateFlywayAndSchema(ConfigurableEnvironment env, List<String> violations) {
        validateBooleanDefaultTrue(env, "spring.flyway.enabled", violations);
        validateBooleanProperty(env, "spring.flyway.baseline-on-migrate", false, violations);
        validateBooleanDefaultTrue(env, "spring.flyway.clean-disabled", violations);
        validateBooleanDefaultTrue(env, "spring.flyway.validate-on-migrate", violations);
        validateBooleanDefaultFalse(env, "spring.flyway.out-of-order", violations);

        String target = safeGetProperty(env, "spring.flyway.target", violations);
        if (target != null && !target.isBlank()) {
            violations.add("spring.flyway.target must not be set in production");
        }

        validateFlywayIgnoreMigrationPatterns(env, violations);
        validateDdlAuto(env, violations);
        validateSqlInitMode(env, violations);
    }

    private static void validateFlywayIgnoreMigrationPatterns(ConfigurableEnvironment env, List<String> violations) {
        if (!env.containsProperty("spring.flyway.ignore-migration-patterns")) {
            violations.add("spring.flyway.ignore-migration-patterns must be explicitly set to empty (default *:future bypasses future migrations)");
            return;
        }
        try {
            BindResult<List<String>> bound = Binder.get(env)
                    .bind("spring.flyway.ignore-migration-patterns", Bindable.listOf(String.class));
            if (bound.isBound()) {
                for (String pattern : bound.get()) {
                    if (pattern != null && !pattern.isBlank()) {
                        violations.add("spring.flyway.ignore-migration-patterns must be empty in production");
                        return;
                    }
                }
            }
        } catch (RuntimeException ex) {
            violations.add("spring.flyway.ignore-migration-patterns has an invalid or unresolved value");
        }
    }

    private static void validateDdlAuto(ConfigurableEnvironment env, List<String> violations) {
        String raw = safeGetProperty(env, "spring.jpa.hibernate.ddl-auto", violations);
        if (raw == null || raw.isBlank()) {
            violations.add("spring.jpa.hibernate.ddl-auto must be validate or none");
            return;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!"validate".equals(normalized) && !"none".equals(normalized)) {
            violations.add("spring.jpa.hibernate.ddl-auto must be validate or none");
        }
    }

    private static void validateSqlInitMode(ConfigurableEnvironment env, List<String> violations) {
        String raw = safeGetProperty(env, "spring.sql.init.mode", violations);
        if (raw == null || raw.isBlank()) {
            return;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!"never".equals(normalized) && !"embedded".equals(normalized)) {
            violations.add("spring.sql.init.mode must be never or embedded in production");
        }
    }

    private static void validateErrorSettings(ConfigurableEnvironment env, List<String> violations) {
        validateExactProperty(env, "server.error.include-stacktrace", "never", violations);
        validateExactProperty(env, "server.error.include-message", "never", violations);
        validateExactProperty(env, "server.error.include-binding-errors", "never", violations);
        validateBooleanProperty(env, "server.error.include-exception", false, violations);
    }

    private static void validateDatasourceUrl(ConfigurableEnvironment env, List<String> violations) {
        String raw = safeGetProperty(env, "spring.datasource.url", violations);
        if (raw == null || raw.isBlank()) {
            violations.add("spring.datasource.url must be set");
            return;
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("jdbc:mysql://")) {
            violations.add("spring.datasource.url must be a single-host jdbc:mysql:// URL");
            return;
        }

        String rest = trimmed.substring("jdbc:mysql://".length());
        int queryStart = rest.indexOf('?');
        int fragmentStart = rest.indexOf('#');
        if (fragmentStart >= 0) {
            violations.add("spring.datasource.url must not contain a fragment");
            return;
        }
        String authorityAndPath = queryStart >= 0 ? rest.substring(0, queryStart) : rest;
        String queryPart = queryStart >= 0 ? rest.substring(queryStart + 1) : "";

        int slashIdx = authorityAndPath.indexOf('/');
        if (slashIdx < 0) {
            violations.add("spring.datasource.url must specify an explicit database name");
            return;
        }
        String authority = authorityAndPath.substring(0, slashIdx);
        String dbPath = authorityAndPath.substring(slashIdx + 1);
        if (authority.isBlank() || authority.contains("@") || authority.contains(",") || authority.contains("(") || authority.contains(")")) {
            violations.add("spring.datasource.url must specify a single remote host without embedded credentials");
            return;
        }
        if (dbPath.isBlank() || dbPath.contains("/")) {
            violations.add("spring.datasource.url must specify a single explicit database name");
            return;
        }

        String host = extractAuthorityHost(authority, violations);
        if (host == null) {
            return;
        }
        if (isLoopbackOrUnspecifiedHost(host)) {
            violations.add("spring.datasource.url must not target localhost or a loopback address");
        }

        validateJdbcTlsQueryParameters(queryPart, violations);
    }

    private static String extractAuthorityHost(String authority, List<String> violations) {
        String host;
        String portStr = null;
        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            if (closeBracket < 0) {
                violations.add("spring.datasource.url has a malformed IPv6 host");
                return null;
            }
            host = authority.substring(1, closeBracket);
            String after = authority.substring(closeBracket + 1);
            if (!after.isEmpty()) {
                if (!after.startsWith(":")) {
                    violations.add("spring.datasource.url has a malformed authority");
                    return null;
                }
                portStr = after.substring(1);
            }
        } else {
            int firstColon = authority.indexOf(':');
            if (firstColon >= 0) {
                if (authority.indexOf(':', firstColon + 1) >= 0) {
                    violations.add("spring.datasource.url has a malformed host or port");
                    return null;
                }
                host = authority.substring(0, firstColon);
                portStr = authority.substring(firstColon + 1);
            } else {
                host = authority;
            }
        }
        if (host.isBlank() || host.contains(" ")) {
            violations.add("spring.datasource.url must include a valid host");
            return null;
        }
        if (portStr != null) {
            try {
                int port = Integer.parseInt(portStr);
                if (port <= 0 || port > 65535) {
                    violations.add("spring.datasource.url port must be between 1 and 65535");
                    return null;
                }
            } catch (NumberFormatException ex) {
                violations.add("spring.datasource.url port must be numeric");
                return null;
            }
        }
        return host;
    }

    private static boolean validateJdbcTlsQueryParameters(String queryPart, List<String> violations) {
        if (queryPart.isEmpty()) {
            violations.add("spring.datasource.url must specify sslMode=VERIFY_IDENTITY");
            return false;
        }
        int sslModeCount = 0;
        String sslModeValue = null;
        boolean hasLegacyConflict = false;

        for (String pair : queryPart.split("&", -1)) {
            if (pair.isEmpty()) {
                violations.add("spring.datasource.url contains an empty query parameter");
                return false;
            }
            int eqIdx = pair.indexOf('=');
            if (eqIdx <= 0) {
                violations.add("spring.datasource.url contains a malformed query parameter");
                return false;
            }
            String rawKey = pair.substring(0, eqIdx);
            String rawVal = pair.substring(eqIdx + 1);
            String key;
            String value;
            try {
                key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                value = URLDecoder.decode(rawVal, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                violations.add("spring.datasource.url contains invalid URL encoding");
                return false;
            }
            if (SSL_MODE_PARAM.equals(key)) {
                sslModeCount++;
                sslModeValue = value;
            } else if (LEGACY_SSL_PARAMS.contains(key.toLowerCase(Locale.ROOT))) {
                hasLegacyConflict = true;
            }
        }

        if (hasLegacyConflict) {
            violations.add("spring.datasource.url must not contain legacy or conflicting SSL parameters");
        }
        if (sslModeCount == 0) {
            violations.add("spring.datasource.url must specify sslMode=VERIFY_IDENTITY");
            return false;
        }
        if (sslModeCount > 1) {
            violations.add("spring.datasource.url must not contain duplicate sslMode parameters");
            return false;
        }
        if (!"VERIFY_IDENTITY".equals(sslModeValue)) {
            violations.add("spring.datasource.url must specify sslMode=VERIFY_IDENTITY");
            return false;
        }
        return !hasLegacyConflict;
    }

    private static void validateDatasourceOverrides(ConfigurableEnvironment env, List<String> violations) {
        for (String key : FORBIDDEN_OVERRIDE_PROPERTIES) {
            String value = safeGetProperty(env, key, violations);
            if (value != null && !value.isBlank()) {
                violations.add(key + " must not be set in the initial single-datasource production contract");
            }
        }
        try {
            BindResult<Map<String, String>> bound = Binder.get(env)
                    .bind("spring.datasource.hikari.data-source-properties", Bindable.mapOf(String.class, String.class));
            if (bound.isBound() && !bound.get().isEmpty()) {
                for (Map.Entry<String, String> entry : bound.get().entrySet()) {
                    String rawKey = entry.getKey() == null ? "" : entry.getKey().trim();
                    String canonicalKey = rawKey.replace("-", "").toLowerCase(Locale.ROOT);
                    if (!ALLOWED_HIKARI_DS_NETWORK_PROPERTIES.contains(canonicalKey)) {
                        violations.add("spring.datasource.hikari.data-source-properties must not set non-allowlisted property '" + rawKey + "' in production");
                        continue;
                    }
                    String rawVal = entry.getValue() == null ? "" : entry.getValue().trim();
                    if ("tcpkeepalive".equals(canonicalKey)) {
                        if (!"true".equalsIgnoreCase(rawVal) && !"false".equalsIgnoreCase(rawVal)) {
                            violations.add("spring.datasource.hikari.data-source-properties." + rawKey + " must be true or false");
                        }
                    } else {
                        try {
                            int ms = Integer.parseInt(rawVal);
                            if (ms <= 0 || ms > 300_000) {
                                violations.add("spring.datasource.hikari.data-source-properties." + rawKey + " must be between 1 and 300000 ms");
                            }
                        } catch (NumberFormatException nfe) {
                            violations.add("spring.datasource.hikari.data-source-properties." + rawKey + " must be a positive integer");
                        }
                    }
                }
            }
        } catch (RuntimeException ex) {
            violations.add("spring.datasource.hikari.data-source-properties has an invalid or unresolved value");
        }
    }

    private static void validateProxySettings(ConfigurableEnvironment env, List<String> violations) {
        String rawTrust = safeGetProperty(env, "identity.password-reset.proxy.trust-forwarded-headers", violations);
        boolean trustForwarded = rawTrust != null && Boolean.parseBoolean(rawTrust.trim());
        boolean trustedProxiesValid = false;
        if (trustForwarded) {
            String trustedProxies = safeGetProperty(env, "identity.password-reset.proxy.trusted-proxies", violations);
            if (trustedProxies == null || trustedProxies.isBlank()) {
                violations.add("identity.password-reset.proxy.trusted-proxies must contain at least one valid IP or CIDR when trust-forwarded-headers is true");
            } else {
                String[] parts = trustedProxies.split(",", -1);
                boolean allValid = true;
                for (String part : parts) {
                    String token = part.trim();
                    if (!TrustedClientIpResolver.isValidTrustedProxyEntry(token)) {
                        violations.add("identity.password-reset.proxy.trusted-proxies contains an invalid, empty, or wildcard entry");
                        allValid = false;
                        break;
                    }
                }
                trustedProxiesValid = allValid;
            }
        }

        String strategy = safeGetProperty(env, "server.forward-headers-strategy", violations);
        if (strategy != null && !strategy.isBlank()) {
            String normalizedStrategy = strategy.trim().toLowerCase(Locale.ROOT);
            if ("none".equals(normalizedStrategy)) {
                return;
            }
            if ("framework".equals(normalizedStrategy) || "native".equals(normalizedStrategy)) {
                if (!trustForwarded || !trustedProxiesValid) {
                    violations.add("server.forward-headers-strategy must be none unless identity.password-reset.proxy.trust-forwarded-headers=true with explicit valid trusted-proxies");
                }
                return;
            }
            violations.add("server.forward-headers-strategy has an unsupported value (allowed: none, framework, native)");
        }
    }

    private static void validateMailTlsSettings(ConfigurableEnvironment env, List<String> violations) {
        String checkIdentity = safeGetProperty(env, "spring.mail.properties.mail.smtp.ssl.checkserveridentity", violations);
        if (checkIdentity == null || !"true".equalsIgnoreCase(checkIdentity.trim())) {
            violations.add("spring.mail.properties.mail.smtp.ssl.checkserveridentity must be true");
        }
        String rawStarttlsEnable = safeGetProperty(env, "spring.mail.properties.mail.smtp.starttls.enable", violations);
        String rawStarttlsRequired = safeGetProperty(env, "spring.mail.properties.mail.smtp.starttls.required", violations);
        String rawSslEnable = safeGetProperty(env, "spring.mail.properties.mail.smtp.ssl.enable", violations);
        boolean starttlsEnable = rawStarttlsEnable != null && Boolean.parseBoolean(rawStarttlsEnable.trim());
        boolean starttlsRequired = rawStarttlsRequired != null && Boolean.parseBoolean(rawStarttlsRequired.trim());
        boolean implicitSslEnable = rawSslEnable != null && Boolean.parseBoolean(rawSslEnable.trim());
        if (!((starttlsEnable && starttlsRequired) || implicitSslEnable)) {
            violations.add("spring.mail.properties.mail.smtp must enforce STARTTLS (enable+required) or implicit SSL");
        }

        String trustOverride = safeGetProperty(env, "spring.mail.properties.mail.smtp.ssl.trust", violations);
        if (trustOverride != null && !trustOverride.isBlank()) {
            violations.add("spring.mail.properties.mail.smtp.ssl.trust must not be set in production");
        }
        String sslSocketFactory = safeGetProperty(env, "spring.mail.properties.mail.smtp.ssl.socketFactory.class", violations);
        if (sslSocketFactory != null && !sslSocketFactory.isBlank()) {
            violations.add("spring.mail.properties.mail.smtp.ssl.socketFactory.class must not be overridden in production");
        }
        String socketFactory = safeGetProperty(env, "spring.mail.properties.mail.smtp.socketFactory.class", violations);
        if (socketFactory != null && !socketFactory.isBlank()) {
            violations.add("spring.mail.properties.mail.smtp.socketFactory.class must not be overridden in production");
        }
        String mailDebug = safeGetProperty(env, "spring.mail.properties.mail.debug", violations);
        if (mailDebug != null && "true".equalsIgnoreCase(mailDebug.trim())) {
            violations.add("spring.mail.properties.mail.debug must not be true in production");
        }
        String protocols = safeGetProperty(env, "spring.mail.properties.mail.smtp.ssl.protocols", violations);
        if (protocols != null && !protocols.isBlank()) {
            for (String proto : protocols.trim().split("\\s+")) {
                if (INSECURE_TLS_PROTOCOLS.contains(proto.toLowerCase(Locale.ROOT))) {
                    violations.add("spring.mail.properties.mail.smtp.ssl.protocols must not enable legacy SSL/TLS versions");
                    break;
                }
            }
        }
    }

    private static void validateBooleanProperty(
            ConfigurableEnvironment env,
            String key,
            boolean expected,
            List<String> violations
    ) {
        String raw = safeGetProperty(env, key, violations);
        if (raw == null || raw.isBlank() || !String.valueOf(expected).equalsIgnoreCase(raw.trim())) {
            violations.add(key + " must be " + expected);
        }
    }

    private static void validateBooleanDefaultTrue(
            ConfigurableEnvironment env,
            String key,
            List<String> violations
    ) {
        String raw = safeGetProperty(env, key, violations);
        if (raw != null && !raw.isBlank() && !"true".equalsIgnoreCase(raw.trim())) {
            violations.add(key + " must be true");
        }
    }

    private static void validateBooleanDefaultFalse(
            ConfigurableEnvironment env,
            String key,
            List<String> violations
    ) {
        String raw = safeGetProperty(env, key, violations);
        if (raw != null && !raw.isBlank() && !"false".equalsIgnoreCase(raw.trim())) {
            violations.add(key + " must be false");
        }
    }

    private static void validateExactProperty(
            ConfigurableEnvironment env,
            String key,
            String expected,
            List<String> violations
    ) {
        String raw = safeGetProperty(env, key, violations);
        if (raw == null || raw.isBlank() || !expected.equalsIgnoreCase(raw.trim())) {
            violations.add(key + " must be " + expected);
        }
    }

    private static String safeGetProperty(ConfigurableEnvironment env, String key, List<String> violations) {
        try {
            return env.getProperty(key);
        } catch (IllegalArgumentException ex) {
            violations.add(key + " has an unresolved placeholder");
            return null;
        }
    }

    private static boolean isLoopbackOrUnspecifiedHost(String host) {
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if ("localhost".equals(normalized)
                || normalized.endsWith(".localhost")
                || "127.0.0.1".equals(normalized)
                || normalized.startsWith("127.")
                || "::1".equals(normalized)
                || "0.0.0.0".equals(normalized)
                || "::".equals(normalized)) {
            return true;
        }
        if (isStrictIpv6LiteralCandidate(normalized)) {
            try {
                byte[] addr = InetAddress.getByName(normalized).getAddress();
                if (addr.length == 4) {
                    int firstOctet = addr[0] & 0xFF;
                    int sum = (addr[0] & 0xFF) + (addr[1] & 0xFF) + (addr[2] & 0xFF) + (addr[3] & 0xFF);
                    return firstOctet == 127 || sum == 0;
                }
                if (addr.length == 16) {
                    boolean allZero = true;
                    for (int i = 0; i < 15; i++) {
                        if (addr[i] != 0) {
                            allZero = false;
                            break;
                        }
                    }
                    if (allZero && (addr[15] == 0 || addr[15] == 1)) {
                        return true;
                    }
                    // IPv4-mapped IPv6 ::ffff:127.x.x.x or ::ffff:0.0.0.0
                    boolean mapped = true;
                    for (int i = 0; i < 10; i++) {
                        if (addr[i] != 0) {
                            mapped = false;
                            break;
                        }
                    }
                    if (mapped && addr[10] == (byte) 0xFF && addr[11] == (byte) 0xFF) {
                        int firstOctet = addr[12] & 0xFF;
                        int sum = (addr[12] & 0xFF) + (addr[13] & 0xFF) + (addr[14] & 0xFF) + (addr[15] & 0xFF);
                        return firstOctet == 127 || sum == 0;
                    }
                }
            } catch (UnknownHostException ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean isStrictIpv6LiteralCandidate(String value) {
        boolean hasColon = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ':') {
                hasColon = true;
            } else if (!((c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == '.')) {
                return false;
            }
        }
        return hasColon;
    }
}
