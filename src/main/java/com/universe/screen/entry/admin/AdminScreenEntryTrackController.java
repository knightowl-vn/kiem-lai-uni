package com.universe.screen.entry.admin;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase.EntryTracksSnapshot;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.UUID;

/**
 * Admin REST endpoints for managing ScreenEntry multi-audio and WebVTT subtitle tracks.
 * Protected under {@code /admin/**} role and CSRF configuration.
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/tracks")
public class AdminScreenEntryTrackController {

    private final ManageScreenEntryTracksUseCase tracksUseCase;
    private final ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase;

    public AdminScreenEntryTrackController(
            ManageScreenEntryTracksUseCase tracksUseCase,
            ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase
    ) {
        this.tracksUseCase = Objects.requireNonNull(tracksUseCase, "tracksUseCase cannot be null.");
        this.visibilityTransitionUseCase = Objects.requireNonNull(
                visibilityTransitionUseCase,
                "visibilityTransitionUseCase cannot be null."
        );
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<EntryTracksSnapshot> listTracks(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        return ResponseEntity.ok(tracksUseCase.listTracks(titleId, entryId));
    }

    @PostMapping(value = "/audio", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntryAudioTrackDTO> attachAudioTrack(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody AttachAudioTrackRequest request
    ) {
        ScreenEntryAudioTrackDTO dto = tracksUseCase.attachAudioTrack(
                titleId,
                entryId,
                request.audioMediaAssetId(),
                request.trackKind(),
                request.languageCode(),
                request.displayLabel(),
                request.accessMode(),
                request.isDefault(),
                request.displayOrder()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(dto);
    }

    @PostMapping(value = "/audio/{trackId}/publish", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntryAudioTrackDTO> publishAudioTrack(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID trackId
    ) {
        return ResponseEntity.ok(tracksUseCase.publishAudioTrack(titleId, entryId, trackId));
    }

    @PostMapping(value = "/audio/{trackId}/archive", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntryAudioTrackDTO> archiveAudioTrack(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID trackId
    ) {
        return ResponseEntity.ok(tracksUseCase.archiveAudioTrack(titleId, entryId, trackId));
    }

    @PostMapping(
            value = "/audio/{trackId}/access-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ManageScreenTrackVisibilityTransitionUseCase.TrackTransitionResponse> changeAudioTrackAccessMode(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID trackId,
            @Valid @RequestBody ChangeTrackAccessModeRequest request
    ) {
        return ResponseEntity.ok(visibilityTransitionUseCase.transitionAudioTrackAccessMode(
                titleId,
                entryId,
                trackId,
                request.targetAccessMode(),
                request.idempotencyKey(),
                request.expectedCurrentAccessMode()
        ));
    }

    @PostMapping(value = "/subtitles", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntrySubtitleDTO> attachSubtitle(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody AttachSubtitleRequest request
    ) {
        ScreenEntrySubtitleDTO dto = tracksUseCase.attachSubtitle(
                titleId,
                entryId,
                request.subtitleMediaAssetId(),
                request.languageCode(),
                request.displayLabel(),
                request.accessMode(),
                request.isDefault(),
                request.displayOrder()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(dto);
    }

    @PostMapping(value = "/subtitles/{subtitleId}/publish", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntrySubtitleDTO> publishSubtitle(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID subtitleId
    ) {
        return ResponseEntity.ok(tracksUseCase.publishSubtitle(titleId, entryId, subtitleId));
    }

    @PostMapping(value = "/subtitles/{subtitleId}/archive", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenEntrySubtitleDTO> archiveSubtitle(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID subtitleId
    ) {
        return ResponseEntity.ok(tracksUseCase.archiveSubtitle(titleId, entryId, subtitleId));
    }

    @ExceptionHandler({ScreenTitleNotFoundException.class, ScreenEntryNotFoundException.class, ScreenMediaAssetNotFoundException.class})
    public ResponseEntity<TrackApiError> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new TrackApiError("NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(ScreenTrackTransitionBlockedException.class)
    public ResponseEntity<TransitionBlockedError> handleTransitionBlocked(ScreenTrackTransitionBlockedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new TransitionBlockedError(
                ex.getErrorCode(),
                ex.getTransitionStatus(),
                ex.getRequestedAccessMode(),
                ex.getEffectiveAccessMode(),
                ex.getTrackPublicationStatus(),
                ex.getResolvedDestination(),
                ex.isPriorPublicUrlsRemainAccessible(),
                ex.getMessage()
        ));
    }

    @ExceptionHandler(ScreenTrackConcurrentModificationException.class)
    public ResponseEntity<TrackApiError> handleConcurrencyConflict(ScreenTrackConcurrentModificationException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new TrackApiError("CONCURRENT_STATE_MISMATCH", ex.getMessage()));
    }

    @ExceptionHandler({InvalidScreenMediaAssetTypeException.class, IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<TrackApiError> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new TrackApiError("INVALID_TRACK_REQUEST", ex.getMessage()));
    }

    public record AttachAudioTrackRequest(
            @NotNull UUID audioMediaAssetId,
            @NotNull ScreenTrackKind trackKind,
            @NotBlank String languageCode,
            @NotBlank String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
    }

    public record AttachSubtitleRequest(
            @NotNull UUID subtitleMediaAssetId,
            @NotBlank String languageCode,
            @NotBlank String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
    }

    public record ChangeTrackAccessModeRequest(
            @NotNull ScreenTrackAccessMode targetAccessMode,
            String idempotencyKey,
            ScreenTrackAccessMode expectedCurrentAccessMode
    ) {
        public ChangeTrackAccessModeRequest(ScreenTrackAccessMode targetAccessMode) {
            this(targetAccessMode, null, null);
        }
    }

    public record TransitionBlockedError(
            String code,
            String transitionStatus,
            String requestedAccessMode,
            String effectiveAccessMode,
            String trackPublicationStatus,
            String resolvedDestination,
            boolean priorPublicUrlsRemainAccessible,
            String message
    ) {
    }

    public record TrackApiError(String code, String message) {
    }
}
