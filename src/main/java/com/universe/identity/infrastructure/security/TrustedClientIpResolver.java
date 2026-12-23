package com.universe.identity.infrastructure.security;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Fail-closed client IP resolver for rate-limiting behind explicitly trusted reverse proxies.
 *
 * <p><strong>Security invariants:</strong>
 * <ul>
 *   <li>Default mode ({@code trustForwardedHeaders=false} or empty {@code trustedProxies}) ignores
 *       all {@code X-Forwarded-For} headers and returns {@link HttpServletRequest#getRemoteAddr()}.</li>
 *   <li>Only when {@code trustForwardedHeaders=true} AND {@code remoteAddr} matches an explicitly
 *       configured trusted proxy IP or CIDR block does this resolver inspect {@code X-Forwarded-For}.</li>
 *   <li>{@code X-Forwarded-For} is traversed right-to-left, stripping trailing hops that match
 *       trusted proxy ranges, so attacker-prepended headers cannot spoof the client IP.</li>
 *   <li>Strict numeric IPv4/IPv6 literal parsing is enforced with zero DNS lookups. Any missing,
 *       malformed, or all-trusted header falls back safely to {@code remoteAddr}.</li>
 * </ul>
 */
@Component
public class TrustedClientIpResolver {

    private static final Logger log = LoggerFactory.getLogger(TrustedClientIpResolver.class);

    private final boolean trustForwardedHeaders;
    private final List<CidrRule> trustedProxies;

    @Autowired
    public TrustedClientIpResolver(
            @Value("${identity.password-reset.proxy.trust-forwarded-headers:false}") boolean trustForwardedHeaders,
            @Value("${identity.password-reset.proxy.trusted-proxies:}") String trustedProxiesConfig
    ) {
        this.trustForwardedHeaders = trustForwardedHeaders;
        this.trustedProxies = parseTrustedProxies(trustedProxiesConfig);
        if (this.trustForwardedHeaders && this.trustedProxies.isEmpty()) {
            log.warn("identity.password-reset.proxy.trust-forwarded-headers=true has no valid trusted-proxies configured; failing closed to remoteAddr.");
        }
    }

    public static TrustedClientIpResolver directOnly() {
        return new TrustedClientIpResolver(false, "");
    }

    /**
     * Validates a single trusted proxy IP or CIDR entry using the exact strict numeric
     * IPv4/IPv6 literal and non-zero CIDR prefix parser used at runtime (zero DNS lookups).
     */
    public static boolean isValidTrustedProxyEntry(String entry) {
        if (entry == null || entry.isBlank()) {
            return false;
        }
        return CidrRule.parse(entry.trim()) != null;
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String remoteAddr = normalizeRawIp(request.getRemoteAddr());
        if (!trustForwardedHeaders || trustedProxies.isEmpty() || remoteAddr.isEmpty()) {
            return remoteAddr;
        }

        byte[] remoteBytes = parseStrictIpBytes(remoteAddr);
        if (remoteBytes == null || !isTrustedProxy(remoteBytes)) {
            return remoteAddr;
        }

        List<String> hops = extractForwardedForHops(request);
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            byte[] hopBytes = parseStrictIpBytes(hop);
            if (hopBytes == null) {
                // Malformed hop encountered while traversing from trusted edge -> fail safe to remoteAddr.
                return remoteAddr;
            }
            if (!isTrustedProxy(hopBytes)) {
                return formatCanonicalIp(hopBytes);
            }
        }

        return remoteAddr;
    }

    private boolean isTrustedProxy(byte[] addressBytes) {
        for (CidrRule rule : trustedProxies) {
            if (rule.matches(addressBytes)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractForwardedForHops(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        if (headers == null) {
            return Collections.emptyList();
        }
        List<String> hops = new ArrayList<>();
        while (headers.hasMoreElements()) {
            String headerValue = headers.nextElement();
            if (headerValue == null || headerValue.isBlank()) {
                continue;
            }
            for (String part : headerValue.split(",")) {
                String trimmed = normalizeRawIp(part);
                if (!trimmed.isEmpty()) {
                    hops.add(trimmed);
                }
            }
        }
        return hops;
    }

    private static List<CidrRule> parseTrustedProxies(String rawConfig) {
        if (rawConfig == null || rawConfig.isBlank()) {
            return Collections.emptyList();
        }
        List<CidrRule> rules = new ArrayList<>();
        for (String entry : rawConfig.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            CidrRule parsed = CidrRule.parse(trimmed);
            if (parsed != null) {
                rules.add(parsed);
            } else {
                log.warn("Ignoring invalid trusted proxy IP/CIDR entry in identity.password-reset.proxy.trusted-proxies.");
            }
        }
        return Collections.unmodifiableList(rules);
    }

    private static String normalizeRawIp(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        int zoneIdx = trimmed.indexOf('%');
        if (zoneIdx > 0) {
            trimmed = trimmed.substring(0, zoneIdx);
        }
        return trimmed;
    }

    /**
     * Parses strictly numeric IPv4 or IPv6 literals into 4-byte or 16-byte arrays without
     * ever invoking DNS resolution. IPv4-mapped IPv6 addresses (::ffff:a.b.c.d) are normalized
     * to 4-byte IPv4 for consistent CIDR matching on dual-stack sockets.
     */
    static byte[] parseStrictIpBytes(String literal) {
        if (literal == null || literal.isEmpty() || literal.length() > 45) {
            return null;
        }
        if (isStrictIpv4Literal(literal)) {
            return parseIpv4Bytes(literal);
        }
        if (isStrictIpv6Candidate(literal)) {
            try {
                byte[] raw = InetAddress.getByName(literal).getAddress();
                return unwrapIpv4Mapped(raw);
            } catch (UnknownHostException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isStrictIpv4Literal(String s) {
        int dots = 0;
        int partLen = 0;
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                if (partLen == 0 || val > 255) {
                    return false;
                }
                dots++;
                partLen = 0;
                val = 0;
            } else if (c >= '0' && c <= '9') {
                partLen++;
                if (partLen > 3) {
                    return false;
                }
                val = val * 10 + (c - '0');
            } else {
                return false;
            }
        }
        return dots == 3 && partLen > 0 && val <= 255;
    }

    private static byte[] parseIpv4Bytes(String s) {
        String[] parts = s.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = (byte) Integer.parseInt(parts[i]);
        }
        return bytes;
    }

    private static boolean isStrictIpv6Candidate(String s) {
        boolean hasColon = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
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

    private static byte[] unwrapIpv4Mapped(byte[] bytes) {
        if (bytes.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            }
        }
        return bytes;
    }

    private static String formatCanonicalIp(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException impossible) {
            return "";
        }
    }

    private record CidrRule(byte[] network, int prefixBits) {

        static CidrRule parse(String spec) {
            int slashIdx = spec.indexOf('/');
            String ipPart = slashIdx >= 0 ? spec.substring(0, slashIdx).trim() : spec.trim();
            byte[] ipBytes = parseStrictIpBytes(normalizeRawIp(ipPart));
            if (ipBytes == null) {
                return null;
            }
            int maxBits = ipBytes.length * 8;
            int prefix = maxBits;
            if (slashIdx >= 0) {
                String prefixPart = spec.substring(slashIdx + 1).trim();
                try {
                    prefix = Integer.parseInt(prefixPart);
                } catch (NumberFormatException ignored) {
                    return null;
                }
                if (prefix <= 0 || prefix > maxBits) {
                    return null;
                }
            }
            return new CidrRule(ipBytes, prefix);
        }

        boolean matches(byte[] candidate) {
            if (candidate.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            int remBits = prefixBits % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        }
    }
}
