package com.universe.configuration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * Stateless security filter chains for the dedicated Media Worker upload receiver
 * ({@code /api/worker/**}) and fail-closed deny-all surface for {@code MEDIA_WORKER} (DEF-12).
 *
 * <p>Separated from {@link SecurityBeanConfig} so {@code MEDIA_WORKER} never instantiates
 * {@code AccountStatusFilter}, {@code DatabaseUserDetailsService}, OAuth2 handlers, or
 * session/remember-me Web auth beans.
 */
@Configuration
public class MediaWorkerSecurityConfig {

    @Bean
    @Order(1)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(prefix = "media.worker.upload", name = "enabled", havingValue = "true")
    public SecurityFilterChain workerUploadSecurityFilterChain(
            HttpSecurity http,
            @Value("${media.worker.upload.allowed-origins:http://127.0.0.1:8080,http://localhost:8080}") String allowedOriginsRaw
    ) throws Exception {
        List<String> origins = Arrays.stream((allowedOriginsRaw != null ? allowedOriginsRaw : "").split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty() && !"*".equals(s))
                .distinct()
                .toList();

        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(origins);
        cors.setAllowedMethods(List.of("OPTIONS", "POST", "HEAD", "PATCH", "DELETE", "GET"));
        cors.setAllowedHeaders(List.of(
                "Authorization",
                "Content-Type",
                "Upload-Length",
                "Upload-Offset",
                "Upload-Metadata",
                "Tus-Resumable",
                "X-Upload-Checksum-Sha256",
                "X-Upload-Content-Sha256"
        ));
        cors.setExposedHeaders(List.of(
                "Location",
                "Upload-Offset",
                "Upload-Length",
                "Tus-Resumable",
                "Tus-Version",
                "Tus-Extension",
                "Tus-Max-Size",
                "X-Upload-Content-Sha256",
                "Retry-After"
        ));
        cors.setAllowCredentials(false);
        cors.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource corsSource = new UrlBasedCorsConfigurationSource();
        corsSource.registerCorsConfiguration("/api/worker/**", cors);

        http
                .securityMatcher("/api/worker/**")
                .cors(c -> c.configurationSource(corsSource))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(ct -> {})
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/api/worker/uploads", "/api/worker/uploads/**").permitAll()
                        .requestMatchers("/api/worker/uploads", "/api/worker/uploads/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/worker/healthz").permitAll()
                        .anyRequest().denyAll()
                );

        return http.build();
    }

    @Bean
    @Order(2)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(name = "kiemlai.runtime.role", havingValue = "MEDIA_WORKER")
    public SecurityFilterChain mediaWorkerDenyAllWebSurfaceFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().denyAll());
        return http.build();
    }
}
