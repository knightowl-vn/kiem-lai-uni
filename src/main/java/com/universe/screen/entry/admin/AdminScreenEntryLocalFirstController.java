package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenLocalFirstPartialIngestException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceCandidateView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.AddDubbedLocalAudioCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.AttachLocalAudioCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstAudioAttachResult;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Admin REST endpoints for opt-in Local-First Hybrid HLS source browsing, probing,
 * zero-cloud-upload registration, and asynchronous Hybrid packaging enqueue.
 *
 * <p>Protected automatically under {@code /admin/**} ADMIN authorization and CSRF rules.
 * Fails closed with HTTP 503 whenever {@code media.hls.local-first.enabled=false}.
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/local-first")
public class AdminScreenEntryLocalFirstController {

    private final ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase;

    public AdminScreenEntryLocalFirstController(
            ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase
    ) {
        this.localFirstIngestUseCase = Objects.requireNonNull(
                localFirstIngestUseCase, "ManageScreenEntryLocalFirstIngestUseCase cannot be null."
        );
    }

    @GetMapping(value = "/sources", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<LocalSourcesListResponse> listLocalSources(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestParam(value = "kind", defaultValue = "ALL") String kind
    ) {
        List<LocalSourceCandidateView> items = localFirstIngestUseCase.listLocalSources(titleId, entryId, kind);
        return ResponseEntity.ok(new LocalSourcesListResponse(true, items));
    }

    @PostMapping(
            value = "/probe-video",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<LocalVideoProbeView> probeLocalVideo(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody ProbeLocalSourceRequest request
    ) {
        return ResponseEntity.ok(localFirstIngestUseCase.probeLocalVideo(titleId, entryId, request.relativePath()));
    }

    @PostMapping(
            value = "/probe-audio",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<LocalAudioProbeView> probeLocalAudio(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody ProbeLocalSourceRequest request
    ) {
        return ResponseEntity.ok(localFirstIngestUseCase.probeLocalAudio(titleId, entryId, request.relativePath()));
    }

    @PostMapping(
            value = "/ingest-video",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<LocalFirstVideoIngestResult> ingestLocalVideo(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody IngestLocalVideoRequest request
    ) {
        LocalFirstVideoIngestResult result = localFirstIngestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId,
                entryId,
                request.relativePath(),
                Boolean.TRUE.equals(request.replaceExisting()),
                request.expectedCurrentVideoMediaAssetId(),
                request.extractEmbeddedOriginalAudio() == null || request.extractEmbeddedOriginalAudio(),
                request.originalAudioLanguage(),
                request.originalAudioLabel(),
                request.publishOriginalAudioTrack() == null || request.publishOriginalAudioTrack(),
                request.enqueueHybridPackaging() == null || request.enqueueHybridPackaging(),
                request.dubbedAudioRelativePath(),
                request.dubbedAudioLanguage(),
                request.dubbedAudioLabel()
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping(
            value = "/add-dubbed-audio",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<LocalFirstAudioAttachResult> addDubbedAudio(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody AddDubbedLocalAudioRequest request
    ) {
        LocalFirstAudioAttachResult result = localFirstIngestUseCase.addDubbedAudioTrack(new AddDubbedLocalAudioCommand(
                titleId,
                entryId,
                request.relativePath(),
                request.languageCode(),
                request.displayLabel()
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping(
            value = "/attach-audio",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<LocalFirstAudioAttachResult> attachLocalAudio(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody AttachLocalAudioRequest request
    ) {
        LocalFirstAudioAttachResult result = localFirstIngestUseCase.attachLocalAudioTrack(new AttachLocalAudioCommand(
                titleId,
                entryId,
                request.relativePath(),
                request.trackKind(),
                request.languageCode(),
                request.displayLabel(),
                request.accessMode(),
                Boolean.TRUE.equals(request.isDefault()),
                request.displayOrder() != null ? request.displayOrder() : 0,
                Boolean.TRUE.equals(request.enqueueHybridPackaging())
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @ExceptionHandler(ScreenLocalFirstDisabledException.class)
    public ResponseEntity<LocalFirstApiError> handleLocalFirstDisabled(ScreenLocalFirstDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new LocalFirstApiError("LOCAL_FIRST_DISABLED", ex.getMessage()));
    }

    @ExceptionHandler(ScreenHybridPackagingDisabledException.class)
    public ResponseEntity<LocalFirstApiError> handleHybridPackagingDisabled(ScreenHybridPackagingDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new LocalFirstApiError("HYBRID_PACKAGING_DISABLED", ex.getMessage()));
    }

    @ExceptionHandler({ScreenTitleNotFoundException.class, ScreenEntryNotFoundException.class, ScreenMediaAssetNotFoundException.class})
    public ResponseEntity<LocalFirstApiError> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new LocalFirstApiError("NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(ScreenLocalFirstPartialIngestException.class)
    public ResponseEntity<PartialLocalFirstIngestError> handlePartialIngestFailure(
            ScreenLocalFirstPartialIngestException ex
    ) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new PartialLocalFirstIngestError(
                        "PARTIAL_INGEST_FAILURE",
                        ex.getMessage(),
                        ex.getFailedStage(),
                        ex.isVideoAttached(),
                        ex.getVideoMediaAssetId(),
                        ex.isOriginalAudioAttached(),
                        ex.isDubbedAudioAttached(),
                        ex.isPackagingEnqueued(),
                        ex.isRecoverableByRetry()
                ));
    }

    @ExceptionHandler({ScreenEntryVideoConflictException.class, ScreenHybridPackagingConflictException.class})
    public ResponseEntity<LocalFirstApiError> handleConflict(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new LocalFirstApiError("CONFLICT", ex.getMessage()));
    }

    @ExceptionHandler({
            ScreenEntryVideoAlreadyAttachedException.class,
            ScreenEntryVideoNotAttachedException.class,
            InvalidScreenMediaAssetTypeException.class,
            IllegalArgumentException.class,
            IllegalStateException.class
    })
    public ResponseEntity<LocalFirstApiError> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new LocalFirstApiError("INVALID_LOCAL_FIRST_REQUEST", ex.getMessage()));
    }

    public record LocalSourcesListResponse(
            boolean enabled,
            List<LocalSourceCandidateView> sources
    ) {
    }

    public record ProbeLocalSourceRequest(
            @NotBlank String relativePath
    ) {
    }

    public record IngestLocalVideoRequest(
            @NotBlank String relativePath,
            Boolean replaceExisting,
            UUID expectedCurrentVideoMediaAssetId,
            Boolean extractEmbeddedOriginalAudio,
            String originalAudioLanguage,
            String originalAudioLabel,
            Boolean publishOriginalAudioTrack,
            Boolean enqueueHybridPackaging,
            String dubbedAudioRelativePath,
            String dubbedAudioLanguage,
            String dubbedAudioLabel
    ) {
    }

    public record AddDubbedLocalAudioRequest(
            @NotBlank String relativePath,
            String languageCode,
            String displayLabel
    ) {
    }

    public record AttachLocalAudioRequest(
            @NotBlank String relativePath,
            @NotNull ScreenTrackKind trackKind,
            @NotBlank String languageCode,
            @NotBlank String displayLabel,
            ScreenTrackAccessMode accessMode,
            Boolean isDefault,
            Integer displayOrder,
            Boolean enqueueHybridPackaging
    ) {
    }

    public record LocalFirstApiError(
            String code,
            String message
    ) {
    }

    public record PartialLocalFirstIngestError(
            String code,
            String message,
            String failedStage,
            boolean videoAttached,
            UUID videoMediaAssetId,
            boolean originalAudioAttached,
            boolean dubbedAudioAttached,
            boolean packagingEnqueued,
            boolean recoverableByRetry
    ) {
    }
}
