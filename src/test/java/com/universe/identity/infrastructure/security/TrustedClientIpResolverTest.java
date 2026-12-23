package com.universe.identity.infrastructure.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TrustedClientIpResolver Proxy Security & Spoofing Resistance Tests (DEF-04)")
class TrustedClientIpResolverTest {

    @Test
    @DisplayName("Default fail-closed mode ignores spoofed X-Forwarded-For on direct localhost and remote connections")
    void failClosedDefaultIgnoresSpoofedForwardedHeaders() {
        TrustedClientIpResolver resolver = new TrustedClientIpResolver(false, "10.0.0.0/8,127.0.0.1");

        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setRemoteAddr("127.0.0.1");
        localReq.addHeader("X-Forwarded-For", "203.0.113.99");

        assertThat(resolver.resolveClientIp(localReq)).isEqualTo("127.0.0.1");

        MockHttpServletRequest directReq = new MockHttpServletRequest();
        directReq.setRemoteAddr("198.51.100.10");
        directReq.addHeader("X-Forwarded-For", "1.1.1.1");

        assertThat(resolver.resolveClientIp(directReq)).isEqualTo("198.51.100.10");
    }

    @Test
    @DisplayName("Enabled flag with empty trusted-proxies list still fails closed to remoteAddr")
    void enabledWithEmptyTrustedListFailsClosed() {
        TrustedClientIpResolver resolver = new TrustedClientIpResolver(true, "   ");

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.5");
        req.addHeader("X-Forwarded-For", "198.51.100.20");

        assertThat(resolver.resolveClientIp(req)).isEqualTo("10.0.0.5");
    }

    @Test
    @DisplayName("Untrusted direct peer cannot spoof X-Forwarded-For even when proxy trust is enabled")
    void untrustedPeerCannotSpoofForwardedFor() {
        TrustedClientIpResolver resolver = new TrustedClientIpResolver(true, "10.0.0.0/8,172.16.0.0/12");

        MockHttpServletRequest attackerReq = new MockHttpServletRequest();
        attackerReq.setRemoteAddr("203.0.113.55");
        attackerReq.addHeader("X-Forwarded-For", "198.51.100.77");

        assertThat(resolver.resolveClientIp(attackerReq)).isEqualTo("203.0.113.55");
    }

    @Test
    @DisplayName("Multiple distinct clients behind one trusted proxy resolve to distinct IPs and defeat client-prepended spoofing")
    void multipleClientsBehindTrustedProxyResolveDistinctIpsAndDefeatPrependSpoofing() {
        TrustedClientIpResolver resolver = new TrustedClientIpResolver(true, "10.0.0.0/8,172.16.0.0/12");

        MockHttpServletRequest clientA = new MockHttpServletRequest();
        clientA.setRemoteAddr("10.24.1.5");
        clientA.addHeader("X-Forwarded-For", "198.51.100.11");

        MockHttpServletRequest clientB = new MockHttpServletRequest();
        clientB.setRemoteAddr("10.24.1.5");
        clientB.addHeader("X-Forwarded-For", "198.51.100.22");

        // Attacker prepends fake IP before trusted proxy appends real client IP -> right-to-left picks real IP!
        MockHttpServletRequest spoofedPrepend = new MockHttpServletRequest();
        spoofedPrepend.setRemoteAddr("10.24.1.5");
        spoofedPrepend.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.88, 172.16.4.9");

        assertThat(resolver.resolveClientIp(clientA)).isEqualTo("198.51.100.11");
        assertThat(resolver.resolveClientIp(clientB)).isEqualTo("198.51.100.22");
        assertThat(resolver.resolveClientIp(spoofedPrepend)).isEqualTo("203.0.113.88");
    }

    @Test
    @DisplayName("Supports IPv6 CIDR trusted proxies and falls back safely on missing, malformed, or all-trusted headers")
    void ipv6CidrAndSafeFallbacks() {
        TrustedClientIpResolver resolver = new TrustedClientIpResolver(true, "fc00::/7, 10.0.0.1");

        MockHttpServletRequest ipv6ProxyReq = new MockHttpServletRequest();
        ipv6ProxyReq.setRemoteAddr("fd12:3456:789a::1");
        ipv6ProxyReq.addHeader("X-Forwarded-For", "2001:db8::42");
        assertThat(resolver.resolveClientIp(ipv6ProxyReq)).isEqualTo("2001:db8:0:0:0:0:0:42");

        // Equivalent alternate IPv6 notation normalizes to the exact same canonical rate-limit key
        MockHttpServletRequest ipv6AltReq = new MockHttpServletRequest();
        ipv6AltReq.setRemoteAddr("fd12:3456:789a::1");
        ipv6AltReq.addHeader("X-Forwarded-For", "2001:0db8:0000::0042");
        assertThat(resolver.resolveClientIp(ipv6AltReq)).isEqualTo("2001:db8:0:0:0:0:0:42");

        // Missing header -> fallback to remoteAddr
        MockHttpServletRequest missingHeader = new MockHttpServletRequest();
        missingHeader.setRemoteAddr("10.0.0.1");
        assertThat(resolver.resolveClientIp(missingHeader)).isEqualTo("10.0.0.1");

        // Malformed / hostname injection -> never performs DNS lookup, falls back to remoteAddr
        MockHttpServletRequest malformed = new MockHttpServletRequest();
        malformed.setRemoteAddr("10.0.0.1");
        malformed.addHeader("X-Forwarded-For", "evil.example.com, not-an-ip");
        assertThat(resolver.resolveClientIp(malformed)).isEqualTo("10.0.0.1");

        // All hops trusted -> fallback to remoteAddr
        MockHttpServletRequest allTrusted = new MockHttpServletRequest();
        allTrusted.setRemoteAddr("10.0.0.1");
        allTrusted.addHeader("X-Forwarded-For", "fd00::10, 10.0.0.1");
        assertThat(resolver.resolveClientIp(allTrusted)).isEqualTo("10.0.0.1");
    }

    @Test
    @DisplayName("Rejects wildcard /0 CIDR entries so X-Forwarded-For cannot be trusted for the entire internet")
    void rejectsWildcardZeroPrefixCidrRules() {
        TrustedClientIpResolver ipv4Wildcard = new TrustedClientIpResolver(true, "0.0.0.0/0");
        MockHttpServletRequest reqV4 = new MockHttpServletRequest();
        reqV4.setRemoteAddr("203.0.113.55");
        reqV4.addHeader("X-Forwarded-For", "198.51.100.77");
        assertThat(ipv4Wildcard.resolveClientIp(reqV4)).isEqualTo("203.0.113.55");

        TrustedClientIpResolver ipv6Wildcard = new TrustedClientIpResolver(true, "::/0");
        MockHttpServletRequest reqV6 = new MockHttpServletRequest();
        reqV6.setRemoteAddr("2001:db8::55");
        reqV6.addHeader("X-Forwarded-For", "2001:db8::99");
        assertThat(ipv6Wildcard.resolveClientIp(reqV6)).isEqualTo("2001:db8::55");

        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("10.0.0.1")).isTrue();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("10.0.0.0/8")).isTrue();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("fc00::/7")).isTrue();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("0.0.0.0/0")).isFalse();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("::/0")).isFalse();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("10.0.0.0/33")).isFalse();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("proxy.example.com")).isFalse();
        assertThat(TrustedClientIpResolver.isValidTrustedProxyEntry("")).isFalse();
    }
}
