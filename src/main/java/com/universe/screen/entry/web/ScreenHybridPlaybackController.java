package com.universe.screen.entry.web;

import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.infrastructure.security.AuthenticatedRequestIdentityAccessor;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort.IssuedPrivateAudioToken;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.AuthorizedMasterPlaylistView;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.PrivateTrackEntitlementDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Dormant-by-default public/authenticated endpoints for Hybrid HLS master manifest
 * composition and CSRF-protected private audio token renewal.
 */
@RestController
@RequestMapping("/api/screen/entries/{entryId}")
public class ScreenHybridPlaybackController {

    public static final String SOURCE_IDENTITY_HEADER = "X-Screen-Source-Identity";
    private static final MediaType HLS_MANIFEST_MEDIA_TYPE = MediaType.parseMediaType("application/vnd.apple.mpegurl");

    private final GetScreenHybridPlaybackUseCase hybridPlaybackUseCase;

    public ScreenHybridPlaybackController(GetScreenHybridPlaybackUseCase hybridPlaybackUseCase) {
        this.hybridPlaybackUseCase = Objects.requireNonNull(
                hybridPlaybackUseCase,
                "hybridPlaybackUseCase cannot be null."
        );
    }

    public ResponseEntity<String> getPlaybackManifest(UUID entryId, HttpServletRequest request) {
        return getPlaybackManifest(entryId, null, false, request);
    }

    public ResponseEntity<String> getPlaybackManifest(
            UUID entryId,
            String expectedSource,
            HttpServletRequest request
    ) {
        return getPlaybackManifest(entryId, expectedSource, false, request);
    }

    @GetMapping(value = "/playback-manifest.m3u8", produces = "application/vnd.apple.mpegurl")
    public ResponseEntity<String> getPlaybackManifest(
            @PathVariable UUID entryId,
            @RequestParam(name = "expectedSource", required = false) String expectedSource,
            @RequestParam(name = "publicOnly", required = false, defaultValue = "false") boolean publicOnly,
            HttpServletRequest request
    ) {
        // F-15: When publicOnly=true (e.g., iOS Safari native HLS fallback for mixed public+private entries),
        // strictly compose a PUBLIC-audio-only manifest (viewerUserId=null), NEVER exposing or failing open on private audio.
        UUID viewerUserId = publicOnly ? null : resolveViewerUserId(request);
        Optional<AuthorizedMasterPlaylistView> resolvedOpt =
                hybridPlaybackUseCase.getAuthorizedMasterPlaylistWithSourceIdentity(entryId, viewerUserId);
        if (resolvedOpt == null) {
            // Compatibility fallback for legacy Mockito mocks stubbing only getAuthorizedMasterPlaylist(...)
            Optional<String> legacyOpt = hybridPlaybackUseCase.getAuthorizedMasterPlaylist(entryId, viewerUserId);
            resolvedOpt = legacyOpt != null
                    ? legacyOpt.map(p -> new AuthorizedMasterPlaylistView(p, null))
                    : Optional.empty();
        }
        if (resolvedOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .headers(noStoreSecurityHeaders())
                    .build();
        }
        AuthorizedMasterPlaylistView resolved = resolvedOpt.get();
        HttpHeaders headers = noStoreSecurityHeaders();
        if (resolved.sourceIdentity() != null && !resolved.sourceIdentity().isBlank()) {
            headers.set(SOURCE_IDENTITY_HEADER, resolved.sourceIdentity());
        }
        if (expectedSource != null && !expectedSource.isBlank()
                && resolved.sourceIdentity() != null && !resolved.sourceIdentity().isBlank()
                && !expectedSource.trim().equalsIgnoreCase(resolved.sourceIdentity().trim())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .headers(headers)
                    .build();
        }
        return ResponseEntity.ok()
                .contentType(HLS_MANIFEST_MEDIA_TYPE)
                .headers(headers)
                .body(resolved.playlist());
    }

    @GetMapping(value = "/hybrid-playback-config", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<HybridPlaybackConfigView> getPlaybackConfig(
            @PathVariable UUID entryId,
            HttpServletRequest request
    ) {
        UUID viewerUserId = resolveViewerUserId(request);
        Optional<HybridPlaybackConfigView> cfgOpt = hybridPlaybackUseCase.getPlaybackConfig(entryId, viewerUserId);
        if (cfgOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .headers(noStoreSecurityHeaders())
                    .build();
        }
        return ResponseEntity.ok()
                .headers(noStoreSecurityHeaders())
                .body(cfgOpt.get());
    }

    @PostMapping(
            value = "/audio-token",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<AudioTokenResponse> renewAudioToken(
            @PathVariable UUID entryId,
            @Valid @RequestBody AudioTokenRequest body,
            HttpServletRequest request
    ) {
        UUID viewerUserId = resolveViewerUserId(request);
        Optional<IssuedPrivateAudioToken> issuedOpt = hybridPlaybackUseCase.renewPrivateAudioToken(
                entryId,
                body.trackId(),
                viewerUserId
        );
        if (issuedOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .headers(noStoreSecurityHeaders())
                    .build();
        }
        IssuedPrivateAudioToken issued = issuedOpt.get();
        return ResponseEntity.ok()
                .headers(noStoreSecurityHeaders())
                .body(new AudioTokenResponse(
                        issued.trackId(),
                        issued.keyId(),
                        issued.expiresAt().getEpochSecond(),
                        issued.workerPlaylistUrl()
                ));
    }

    @ExceptionHandler(PrivateTrackEntitlementDeniedException.class)
    public ResponseEntity<ErrorResponse> handleDenied(PrivateTrackEntitlementDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .headers(noStoreSecurityHeaders())
                .body(new ErrorResponse("PRIVATE_TRACK_ENTITLEMENT_DENIED"));
    }

    private static UUID resolveViewerUserId(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        return AuthenticatedRequestIdentityAccessor.find(request)
                .map(AuthenticatedRequestIdentity::userId)
                .orElse(null);
    }

    private static HttpHeaders noStoreSecurityHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        return headers;
    }

    public record AudioTokenRequest(@NotNull UUID trackId) {
    }

    public record AudioTokenResponse(
            UUID trackId,
            String keyId,
            long expiresAtEpochSeconds,
            String workerPlaylistUrl
    ) {
    }

    public record ErrorResponse(String error) {
    }
}
