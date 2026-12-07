package com.universe.media.infrastructure.storage.localfirst;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * Early fail-closed startup guard enforcing trusted loopback web binding whenever
 * {@code media.hls.local-first.enabled=true} runs inside a web process (LF-01).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Complete no-op when {@code media.hls.local-first.enabled=false} (default), preserving
 *       normal production cloud web binding ({@code server.address=0.0.0.0}).</li>
 *   <li>Permits independent non-web encoding workers running with
 *       {@code spring.main.web-application-type=none} (no HTTP listener bound).</li>
 *   <li>In any web process with local-first enabled, fails closed BEFORE Tomcat/Servlet
 *       startup if {@code server.address} is blank, wildcard ({@code 0.0.0.0}, {@code ::}, {@code *}),
 *       or resolves to any non-loopback / externally reachable interface.</li>
 *   <li>Enforces socket-level binding rather than relying on HTTP {@code Host} or forwarded headers.</li>
 * </ul>
 */
@Component
public class LocalFirstWebBindingEarlyStartupGuard implements BeanFactoryPostProcessor, PriorityOrdered, EnvironmentAware {

    private static final Set<String> FORBIDDEN_WILDCARD_BINDINGS = Set.of(
            "0.0.0.0",
            "::",
            "[::]",
            "0:0:0:0:0:0:0:0",
            "[0:0:0:0:0:0:0:0]",
            "*"
    );

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (environment == null) {
            return;
        }
        boolean localFirstEnabled = Boolean.parseBoolean(
                environment.getProperty("media.hls.local-first.enabled", "false")
        );
        if (!localFirstEnabled) {
            return;
        }

        String webAppType = environment.getProperty("spring.main.web-application-type", "").trim().toLowerCase(Locale.ROOT);
        boolean hasWebScope = beanFactory != null
                && Arrays.asList(beanFactory.getRegisteredScopeNames()).contains("request");

        // Independent non-web encoding worker (spring.main.web-application-type=none and no servlet web scope)
        if ("none".equals(webAppType) && !hasWebScope) {
            return;
        }

        // Any servlet/reactive/default web process with local-first enabled MUST bind strictly to loopback
        String serverAddress = environment.getProperty("server.address", "");
        validateLoopbackWebBindAddress(serverAddress);
    }

    /**
     * Validates that {@code server.address} is explicitly configured and resolves exclusively
     * to a loopback interface (e.g., {@code 127.0.0.1}, {@code ::1}, or {@code localhost}).
     */
    public static void validateLoopbackWebBindAddress(String rawServerAddress) {
        if (rawServerAddress == null || rawServerAddress.isBlank()) {
            throw new IllegalStateException(
                    "Local-First web binding preflight failed: server.address must be explicitly set to a loopback address "
                            + "(e.g., SERVER_ADDRESS=127.0.0.1 or ::1) when media.hls.local-first.enabled=true in a web process, "
                            + "or set spring.main.web-application-type=none for the independent non-web encoding worker."
            );
        }

        String trimmed = rawServerAddress.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (FORBIDDEN_WILDCARD_BINDINGS.contains(lower)) {
            throw new IllegalStateException(
                    "Local-First web binding preflight failed: wildcard server.address='" + trimmed
                            + "' is forbidden when media.hls.local-first.enabled=true. "
                            + "Set SERVER_ADDRESS=127.0.0.1 (or ::1) to restrict the Admin web server to loopback, "
                            + "or set spring.main.web-application-type=none for the headless encoding worker."
            );
        }

        String host = unwrapIpv6Brackets(trimmed);
        if ("127.0.0.1".equals(host) || "::1".equals(host)) {
            return;
        }

        final InetAddress[] resolvedAddresses;
        try {
            resolvedAddresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(
                    "Local-First web binding preflight failed: unable to verify loopback binding for server.address='"
                            + trimmed + "'. Set SERVER_ADDRESS=127.0.0.1.",
                    e
            );
        }

        if (resolvedAddresses == null || resolvedAddresses.length == 0) {
            throw new IllegalStateException(
                    "Local-First web binding preflight failed: server.address='" + trimmed
                            + "' did not resolve to any loopback address. Set SERVER_ADDRESS=127.0.0.1."
            );
        }

        for (InetAddress address : resolvedAddresses) {
            if (address == null || address.isAnyLocalAddress() || !address.isLoopbackAddress()) {
                throw new IllegalStateException(
                        "Local-First web binding preflight failed: server.address='" + trimmed
                                + "' resolves to non-loopback/externally reachable address '"
                                + (address != null ? address.getHostAddress() : "null")
                                + "'. Set SERVER_ADDRESS=127.0.0.1 (or ::1) when media.hls.local-first.enabled=true."
                );
            }
        }
    }

    private static String unwrapIpv6Brackets(String value) {
        if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }
}
