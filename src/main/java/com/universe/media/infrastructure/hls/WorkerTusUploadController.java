package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.hls.MediaUploadTokenService.InvalidUploadTokenException;
import com.universe.media.application.hls.MediaUploadTokenService.UploadCapabilityClaims;
import com.universe.media.contracts.interfaces.MediaWorkerHealthContract;
import com.universe.media.infrastructure.hls.WorkerTusUploadStorageService.UploadProgressState;
import com.universe.media.infrastructure.hls.WorkerTusUploadStorageService.UploadRejectedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Narrow dedicated Worker HTTP upload receiver implementing a bounded tus v1.0.0 subset
 * (core + creation + termination) strictly under {@code /api/worker/uploads/**} plus
 * minimal {@code /api/worker/healthz} (MS08-NEXT05-06 Stage E).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Every upload operation requires a valid short-lived HMAC-SHA256 Bearer capability token.</li>
 *   <li>Streams request bytes straight to disk via {@link WorkerTusUploadStorageService} (zero heap buffering).</li>
 *   <li>Never exposes credentials, internal filesystem paths, or main Web/Admin routes.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/worker")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "media.worker.upload", name = "enabled", havingValue = "true")
public class WorkerTusUploadController {

    public static final String TUS_VERSION = "1.0.0";
    public static final String TUS_EXTENSIONS = "creation,termination";
    public static final String TUS_CONTENT_TYPE = "application/offset+octet-stream";
    public static final String HEADER_CONTENT_SHA256 = "X-Upload-Content-Sha256";

    private final MediaUploadTokenService tokenService;
    private final WorkerTusUploadStorageService storageService;
    private final MediaWorkerNodeProperties workerProperties;
    private final MediaWorkerNodeHeartbeatService heartbeatServiceOrNull;

    public WorkerTusUploadController(
            MediaUploadTokenService tokenService,
            WorkerTusUploadStorageService storageService,
            MediaWorkerNodeProperties workerProperties,
            ObjectProvider<MediaWorkerNodeHeartbeatService> heartbeatServiceProvider
    ) {
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService cannot be null.");
        this.storageService = Objects.requireNonNull(storageService, "storageService cannot be null.");
        this.workerProperties = Objects.requireNonNull(workerProperties, "workerProperties cannot be null.");
        this.heartbeatServiceOrNull = heartbeatServiceProvider != null ? heartbeatServiceProvider.getIfAvailable() : null;
    }

    @GetMapping(value = "/healthz", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> healthz() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of(
                        "status", "UP",
                        "workerId", workerProperties.workerId(),
                        "protocolVersion", MediaWorkerHealthContract.CURRENT_PROTOCOL_VERSION,
                        "acceptingUploads", workerProperties.uploadEnabled(),
                        "activeTransfers", heartbeatServiceOrNull != null ? heartbeatServiceOrNull.activeTransferCount() : 0
                ));
    }

    @RequestMapping(value = {"/uploads", "/uploads/{intakeId}"}, method = RequestMethod.OPTIONS)
    public ResponseEntity<Void> tusOptions() {
        return ResponseEntity.noContent()
                .header("Tus-Resumable", TUS_VERSION)
                .header("Tus-Version", TUS_VERSION)
                .header("Tus-Extension", TUS_EXTENSIONS)
                .header("Tus-Max-Size", Long.toString(workerProperties.maxUploadFileBytes()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    @PostMapping("/uploads")
    public ResponseEntity<Void> createUpload(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "Tus-Resumable", required = false) String tusResumable,
            @RequestHeader(value = "Upload-Length", required = false) String uploadLengthRaw,
            @RequestHeader(value = HEADER_CONTENT_SHA256, required = false) String contentSha256
    ) {
        requireTusVersion(tusResumable);
        UploadCapabilityClaims claims = tokenService.verifyToken(authorization, null);
        UUID intakeId = parseUuidOrReject(claims.intakeId());
        long uploadLength = parseNonNegativeLong(uploadLengthRaw, "Upload-Length");

        UploadProgressState state = storageService.createOrInitializeUpload(intakeId, uploadLength, claims.actorPrincipal(), contentSha256);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.CREATED)
                .header("Tus-Resumable", TUS_VERSION)
                .header("Location", "/api/worker/uploads/" + state.intakeId())
                .header("Upload-Offset", Long.toString(state.uploadedOffsetBytes()))
                .header("Upload-Length", Long.toString(state.declaredSizeBytes()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (state.expectedContentSha256() != null) {
            builder.header(HEADER_CONTENT_SHA256, state.expectedContentSha256());
        }
        return builder.build();
    }

    @RequestMapping(value = "/uploads/{intakeId}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> headUpload(
            @PathVariable UUID intakeId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "Tus-Resumable", required = false) String tusResumable,
            @RequestHeader(value = HEADER_CONTENT_SHA256, required = false) String contentSha256
    ) {
        requireTusVersion(tusResumable);
        tokenService.verifyToken(authorization, intakeId);
        UploadProgressState state = storageService.inspectDurableOffset(intakeId, contentSha256);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header("Tus-Resumable", TUS_VERSION)
                .header("Upload-Offset", Long.toString(state.uploadedOffsetBytes()))
                .header("Upload-Length", Long.toString(state.declaredSizeBytes()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (state.expectedContentSha256() != null) {
            builder.header(HEADER_CONTENT_SHA256, state.expectedContentSha256());
        }
        return builder.build();
    }

    @PatchMapping("/uploads/{intakeId}")
    public ResponseEntity<Void> patchUpload(
            @PathVariable UUID intakeId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "Tus-Resumable", required = false) String tusResumable,
            @RequestHeader(value = "Upload-Offset", required = false) String uploadOffsetRaw,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestHeader(value = HEADER_CONTENT_SHA256, required = false) String contentSha256,
            HttpServletRequest request
    ) throws IOException {
        requireTusVersion(tusResumable);
        if (contentType == null || !contentType.toLowerCase().startsWith(TUS_CONTENT_TYPE)) {
            throw new UploadRejectedException(415, "INVALID_CONTENT_TYPE", "Content-Type phải là application/offset+octet-stream.");
        }
        UploadCapabilityClaims claims = tokenService.verifyToken(authorization, intakeId);
        long offset = parseNonNegativeLong(uploadOffsetRaw, "Upload-Offset");
        long contentLength = request.getContentLengthLong();

        UploadProgressState state = storageService.appendChunk(
                intakeId,
                offset,
                contentLength,
                request.getInputStream(),
                claims.actorPrincipal(),
                contentSha256
        );
        ResponseEntity.HeadersBuilder<?> builder = ResponseEntity.noContent()
                .header("Tus-Resumable", TUS_VERSION)
                .header("Upload-Offset", Long.toString(state.uploadedOffsetBytes()))
                .header("Upload-Length", Long.toString(state.declaredSizeBytes()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (state.expectedContentSha256() != null) {
            builder = builder.header(HEADER_CONTENT_SHA256, state.expectedContentSha256());
        }
        return builder.build();
    }

    @DeleteMapping("/uploads/{intakeId}")
    public ResponseEntity<Void> deleteUpload(
            @PathVariable UUID intakeId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "Tus-Resumable", required = false) String tusResumable
    ) {
        requireTusVersion(tusResumable);
        UploadCapabilityClaims claims = tokenService.verifyToken(authorization, intakeId);
        storageService.terminateAndDeletePartial(intakeId, claims.actorPrincipal(), "Đã hủy qua yêu cầu DELETE tus.");
        return ResponseEntity.noContent()
                .header("Tus-Resumable", TUS_VERSION)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    @ExceptionHandler(InvalidUploadTokenException.class)
    public ResponseEntity<Map<String, String>> handleUnauthorized(InvalidUploadTokenException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header("Tus-Resumable", TUS_VERSION)
                .body(Map.of("code", "UNAUTHORIZED_UPLOAD_TOKEN", "message", ex.getMessage()));
    }

    @ExceptionHandler(UploadRejectedException.class)
    public ResponseEntity<Map<String, String>> handleRejected(UploadRejectedException ex) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.httpStatus())
                .header("Tus-Resumable", TUS_VERSION)
                .header("Tus-Version", TUS_VERSION);
        if (ex.httpStatus() == 429 || ex.httpStatus() == 503) {
            builder.header(HttpHeaders.RETRY_AFTER, "5");
        }
        return builder.body(Map.of("code", ex.errorCode(), "message", ex.getMessage()));
    }

    private static void requireTusVersion(String tusResumable) {
        if (!TUS_VERSION.equals(tusResumable)) {
            throw new UploadRejectedException(412, "UNSUPPORTED_TUS_VERSION", "Yêu cầu header Tus-Resumable: 1.0.0.");
        }
    }

    private static long parseNonNegativeLong(String raw, String headerName) {
        if (raw == null || raw.isBlank()) {
            throw new UploadRejectedException(400, "MISSING_HEADER", "Thiếu header " + headerName + ".");
        }
        try {
            long v = Long.parseLong(raw.trim());
            if (v < 0L) {
                throw new UploadRejectedException(400, "INVALID_HEADER", headerName + " không được âm.");
            }
            return v;
        } catch (NumberFormatException ex) {
            throw new UploadRejectedException(400, "INVALID_HEADER", headerName + " không hợp lệ.");
        }
    }

    private static UUID parseUuidOrReject(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (Exception ex) {
            throw new InvalidUploadTokenException("Invalid upload session identifier in token.");
        }
    }
}
