package com.universe.screen.entry.admin;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.AdminPreviewPlaybackView;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase.EntryTracksSnapshot;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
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
    private final ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase;
    private final GetScreenHybridPlaybackUseCase hybridPlaybackUseCase;

    public AdminScreenEntryTrackController(
            ManageScreenEntryTracksUseCase tracksUseCase,
            ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase
    ) {
        this(tracksUseCase, visibilityTransitionUseCase, null, null);
    }

    public AdminScreenEntryTrackController(
            ManageScreenEntryTracksUseCase tracksUseCase,
            ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase,
            ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase
    ) {
        this(tracksUseCase, visibilityTransitionUseCase, hybridPackagingUseCase, null);
    }

    @Autowired
    public AdminScreenEntryTrackController(
            ManageScreenEntryTracksUseCase tracksUseCase,
            ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase,
            @Autowired(required = false) ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase,
            @Autowired(required = false) GetScreenHybridPlaybackUseCase hybridPlaybackUseCase
    ) {
        this.tracksUseCase = Objects.requireNonNull(tracksUseCase, "tracksUseCase cannot be null.");
        this.visibilityTransitionUseCase = Objects.requireNonNull(
                visibilityTransitionUseCase,
                "visibilityTransitionUseCase cannot be null."
        );
        this.hybridPackagingUseCase = hybridPackagingUseCase;
        this.hybridPlaybackUseCase = hybridPlaybackUseCase;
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

    @PostMapping(
            value = "/audio/upload",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ScreenEntryAudioTrackDTO> uploadAndAttachAudioTrack(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("trackKind") ScreenTrackKind trackKind,
            @RequestParam("languageCode") String languageCode,
            @RequestParam("displayLabel") String displayLabel,
            @RequestParam(value = "accessMode", required = false) ScreenTrackAccessMode accessMode,
            @RequestParam(value = "isDefault", defaultValue = "false") boolean isDefault,
            @RequestParam(value = "displayOrder", defaultValue = "0") int displayOrder
    ) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Audio file cannot be empty.");
        }
        try (InputStream content = file.getInputStream()) {
            ScreenEntryAudioTrackDTO dto = tracksUseCase.uploadAndAttachAudioTrack(
                    titleId,
                    entryId,
                    content,
                    file.getSize(),
                    file.getContentType(),
                    file.getOriginalFilename(),
                    trackKind,
                    languageCode,
                    displayLabel,
                    accessMode,
                    isDefault,
                    displayOrder
            );
            return ResponseEntity.status(HttpStatus.CREATED).body(dto);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read uploaded audio stream.", ex);
        }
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

    @PostMapping(
            value = "/subtitles/upload",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ScreenEntrySubtitleDTO> uploadAndAttachSubtitle(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("languageCode") String languageCode,
            @RequestParam("displayLabel") String displayLabel,
            @RequestParam(value = "accessMode", required = false) ScreenTrackAccessMode accessMode,
            @RequestParam(value = "isDefault", defaultValue = "false") boolean isDefault,
            @RequestParam(value = "displayOrder", defaultValue = "0") int displayOrder
    ) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("WebVTT subtitle file cannot be empty.");
        }
        try (InputStream content = file.getInputStream()) {
            ScreenEntrySubtitleDTO dto = tracksUseCase.uploadAndAttachSubtitle(
                    titleId,
                    entryId,
                    content,
                    file.getSize(),
                    file.getContentType(),
                    file.getOriginalFilename(),
                    languageCode,
                    displayLabel,
                    accessMode,
                    isDefault,
                    displayOrder
            );
            return ResponseEntity.status(HttpStatus.CREATED).body(dto);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read uploaded WebVTT subtitle stream.", ex);
        }
    }

    @PostMapping(
            value = "/subtitles/{subtitleId}/replace",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ScreenEntrySubtitleDTO> replaceSubtitleFile(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID subtitleId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "expectedCurrentMediaAssetId", required = false) UUID expectedCurrentMediaAssetId
    ) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Replacement WebVTT subtitle file cannot be empty.");
        }
        try (InputStream content = file.getInputStream()) {
            ScreenEntrySubtitleDTO dto = tracksUseCase.replaceSubtitleFile(
                    titleId,
                    entryId,
                    subtitleId,
                    content,
                    file.getSize(),
                    file.getContentType(),
                    file.getOriginalFilename(),
                    expectedCurrentMediaAssetId
            );
            return ResponseEntity.ok(dto);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read replacement WebVTT subtitle stream.", ex);
        }
    }

    @PostMapping(
            value = "/subtitles/{subtitleId}/presentation",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ScreenEntrySubtitleDTO> updateSubtitlePresentation(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID subtitleId,
            @Valid @RequestBody UpdateSubtitlePresentationRequest request
    ) {
        return ResponseEntity.ok(tracksUseCase.updateSubtitlePresentation(
                titleId,
                entryId,
                subtitleId,
                request.displayLabel(),
                request.isDefault(),
                request.displayOrder()
        ));
    }

    /**
     * Authenticated Admin video preview status endpoint (IMP-01).
     * Resolves HLS or historical MP4 preview availability for the entry's current active video asset
     * without mutating publication state or exposing drafts publicly.
     */
    @GetMapping(value = "/preview-playback", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AdminPreviewPlaybackView> getAdminPreviewPlayback(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        if (hybridPlaybackUseCase == null) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .body(new AdminPreviewPlaybackView(
                            false,
                            "UNAVAILABLE",
                            null,
                            null,
                            "Dịch vụ xem trước video chưa sẵn sàng."
                    ));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(hybridPlaybackUseCase.getAdminPreviewPlaybackStatus(titleId, entryId));
    }

    /**
     * Authenticated Admin HLS master playlist endpoint for subtitle preview & WebVTT formatting (IMP-01).
     * Served strictly with private/no-store headers under ADMIN RBAC.
     */
    @GetMapping(value = "/preview-manifest.m3u8", produces = "application/vnd.apple.mpegurl;charset=UTF-8")
    public ResponseEntity<String> getAdminPreviewManifest(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        if (hybridPlaybackUseCase == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                    .build();
        }
        return hybridPlaybackUseCase.getAdminPreviewMasterPlaylist(titleId, entryId)
                .map(manifest -> ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_TYPE, "application/vnd.apple.mpegurl; charset=utf-8")
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                        .header(HttpHeaders.PRAGMA, "no-cache")
                        .header("X-Content-Type-Options", "nosniff")
                        .header("Referrer-Policy", "no-referrer")
                        .body(manifest))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                        .build());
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

    /**
     * Authenticated Admin WebVTT subtitle preview endpoint (CP-02 AUD-19 / AUD-26 prerequisite).
     * Strictly scoped to {@code titleId -> entryId -> subtitleId}, served with private/no-store headers,
     * and never mutates subtitle publication or Media visibility.
     */
    @GetMapping(value = "/subtitles/{subtitleId}/content", produces = "text/vtt;charset=UTF-8")
    public ResponseEntity<byte[]> previewSubtitleContent(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID subtitleId
    ) {
        var payload = tracksUseCase.loadSubtitlePreviewContent(titleId, entryId, subtitleId);
        byte[] bytes = payload.content();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/vtt; charset=utf-8")
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(bytes.length))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-cache, no-store, must-revalidate")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .body(bytes);
    }

    public ResponseEntity<HybridPackagingRequestOutcomeView> requestHybridPackaging(
            UUID titleId,
            UUID entryId
    ) {
        return requestHybridPackaging(titleId, entryId, null);
    }

    @PostMapping(value = "/hybrid-packaging", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<HybridPackagingRequestOutcomeView> requestHybridPackaging(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestBody(required = false) RequestHybridPackagingRequest request
    ) {
        if (hybridPackagingUseCase == null) {
            throw new IllegalStateException("Hybrid packaging service is unavailable.");
        }
        List<String> requestedRenditions = request != null ? request.requestedVideoRenditions() : null;
        HybridPackagingRequestOutcomeView result = requestedRenditions != null
                ? hybridPackagingUseCase.requestHybridPackaging(titleId, entryId, requestedRenditions)
                : hybridPackagingUseCase.requestHybridPackaging(titleId, entryId);
        HttpStatus status = "ALREADY_READY".equals(result.outcome()) ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping(value = "/hybrid-packaging/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<HybridPackagingStatusView> getHybridPackagingStatus(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        if (hybridPackagingUseCase == null) {
            throw new IllegalStateException("Hybrid packaging service is unavailable.");
        }
        return ResponseEntity.ok(hybridPackagingUseCase.getHybridPackagingStatus(titleId, entryId));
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

    @ExceptionHandler(ScreenHybridPackagingDisabledException.class)
    public ResponseEntity<TrackApiError> handleHybridPackagingDisabled(ScreenHybridPackagingDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new TrackApiError("HYBRID_PACKAGING_DISABLED", ex.getMessage()));
    }

    @ExceptionHandler(ScreenHybridPackagingConflictException.class)
    public ResponseEntity<TrackApiError> handleHybridPackagingConflict(ScreenHybridPackagingConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new TrackApiError("PACKAGING_MODE_CONFLICT", ex.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<TrackApiError> handleMaxUploadSize(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new TrackApiError("UPLOAD_TOO_LARGE", "Tệp tải lên vượt quá giới hạn dung lượng cho phép."));
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<TrackApiError> handleMultipartError(MultipartException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new TrackApiError("INVALID_UPLOAD_REQUEST", "Yêu cầu tải tệp lên không hợp lệ."));
    }

    @ExceptionHandler(ScreenInvalidHlsRenditionSelectionException.class)
    public ResponseEntity<TrackApiError> handleInvalidRenditionSelection(
            ScreenInvalidHlsRenditionSelectionException ex
    ) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new TrackApiError(ScreenInvalidHlsRenditionSelectionException.ERROR_CODE, ex.getMessage()));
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

    public record UpdateSubtitlePresentationRequest(
            @NotBlank String displayLabel,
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

    public record RequestHybridPackagingRequest(
            List<String> requestedVideoRenditions
    ) {
    }

    public record TrackApiError(String code, String message) {
    }
}
