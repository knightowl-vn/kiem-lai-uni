package com.universe.screen.entry.admin;

import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.AdminScreenEntryCharacterItemDTO;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterAssociationDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchItemDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.exceptions.DuplicateScreenEntryCharacterException;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterSelectionException;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterStateTokenException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.application.usecase.GetAdminScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.SearchScreenAdminWikiCharactersUseCase;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Thin Admin REST controller for ScreenEntry-to-Wiki character management (MS08-K2).
 *
 * <p>Protected automatically under {@code /admin/**} role and CSRF configuration.
 * Intentionally carries no {@code @Transactional} annotation so K1C use cases retain full
 * control of their {@code Propagation.NEVER} and short {@code REQUIRES_NEW} transaction boundaries.
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/characters")
public class AdminScreenEntryCharacterController {

    private final GetAdminScreenEntryCharactersUseCase getAdminCharactersUseCase;
    private final SearchScreenAdminWikiCharactersUseCase searchWikiCharactersUseCase;
    private final ReplaceScreenEntryCharactersUseCase replaceCharactersUseCase;
    private final GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    public AdminScreenEntryCharacterController(
            GetAdminScreenEntryCharactersUseCase getAdminCharactersUseCase,
            SearchScreenAdminWikiCharactersUseCase searchWikiCharactersUseCase,
            ReplaceScreenEntryCharactersUseCase replaceCharactersUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase
    ) {
        this.getAdminCharactersUseCase = Objects.requireNonNull(
                getAdminCharactersUseCase,
                "GetAdminScreenEntryCharactersUseCase cannot be null."
        );
        this.searchWikiCharactersUseCase = Objects.requireNonNull(
                searchWikiCharactersUseCase,
                "SearchScreenAdminWikiCharactersUseCase cannot be null."
        );
        this.replaceCharactersUseCase = Objects.requireNonNull(
                replaceCharactersUseCase,
                "ReplaceScreenEntryCharactersUseCase cannot be null."
        );
        this.getScreenEntryDetailUseCase = Objects.requireNonNull(
                getScreenEntryDetailUseCase,
                "GetScreenEntryDetailUseCase cannot be null."
        );
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AdminScreenEntryCharactersResponse> getCharacters(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        AdminScreenEntryCharacterListDTO result = getAdminCharactersUseCase.execute(titleId, entryId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(AdminScreenEntryCharactersResponse.from(result));
    }

    @GetMapping(value = "/search", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AdminWikiCharacterSearchResponse> searchCharacters(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "limit", required = false) Integer limit
    ) {
        // Verify ScreenTitle/ScreenEntry ownership before delegating to K1C Wiki search.
        // GetScreenEntryDetailUseCase closes its short read-only transaction before Wiki search runs.
        getScreenEntryDetailUseCase.execute(titleId, entryId);

        int requestedLimit = limit != null ? limit : ScreenWikiCharacterPublicPort.DEFAULT_SEARCH_LIMIT;
        ScreenWikiCharacterSearchResultDTO result = searchWikiCharactersUseCase.execute(query, requestedLimit);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(AdminWikiCharacterSearchResponse.from(result));
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplaceScreenEntryCharactersResponse> replaceCharacters(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestBody(required = false) ReplaceScreenEntryCharactersRequest request
    ) {
        if (request == null) {
            throw new InvalidScreenEntryCharacterSelectionException(
                    "Nội dung yêu cầu cập nhật danh sách nhân vật không được để trống."
            );
        }

        List<UUID> parsedIds = parseOrderedWikiArticleIds(request.orderedWikiArticleIds());
        ReplaceScreenEntryCharactersResultDTO result = replaceCharactersUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(
                        titleId,
                        entryId,
                        request.expectedStateToken(),
                        parsedIds
                )
        );

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ReplaceScreenEntryCharactersResponse.from(result));
    }

    private static List<UUID> parseOrderedWikiArticleIds(List<String> rawIds) {
        if (rawIds == null) {
            // Preserve null list distinct from empty list [] so K1C rejects null explicitly.
            return null;
        }
        List<UUID> parsed = new ArrayList<>(rawIds.size());
        for (String raw : rawIds) {
            if (raw == null || raw.isBlank()) {
                throw new InvalidScreenEntryCharacterSelectionException(
                        "Danh sách nhân vật không được chứa mã nhân vật Wiki rỗng."
                );
            }
            String trimmed = raw.trim();
            UUID uuid;
            try {
                uuid = UUID.fromString(trimmed);
            } catch (IllegalArgumentException ex) {
                throw new InvalidScreenEntryCharacterSelectionException(
                        "Danh sách nhân vật chứa mã UUID nhân vật Wiki không hợp lệ."
                );
            }
            if (!uuid.toString().equalsIgnoreCase(trimmed)) {
                throw new InvalidScreenEntryCharacterSelectionException(
                        "Danh sách nhân vật chứa mã UUID nhân vật Wiki không đúng định dạng chuẩn."
                );
            }
            parsed.add(uuid);
        }
        return parsed;
    }

    @ExceptionHandler({ScreenTitleNotFoundException.class, ScreenEntryNotFoundException.class})
    public ResponseEntity<CharacterApiError> handleNotFound(RuntimeException ex) {
        String code = ex instanceof ScreenTitleNotFoundException
                ? "SCREEN_TITLE_NOT_FOUND"
                : "SCREEN_ENTRY_NOT_FOUND";
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore())
                .body(CharacterApiError.simple(code, ex.getMessage()));
    }

    @ExceptionHandler(InvalidScreenEntryCharacterStateTokenException.class)
    public ResponseEntity<CharacterApiError> handleInvalidStateToken(
            InvalidScreenEntryCharacterStateTokenException ex
    ) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .body(CharacterApiError.simple(ex.getErrorCode(), ex.getMessage()));
    }

    @ExceptionHandler(InvalidScreenEntryCharacterSelectionException.class)
    public ResponseEntity<CharacterApiError> handleInvalidSelection(
            InvalidScreenEntryCharacterSelectionException ex
    ) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .body(new CharacterApiError(
                        ex.getErrorCode(),
                        ex.getMessage(),
                        null,
                        null,
                        null,
                        List.copyOf(ex.getInvalidWikiArticleIds())
                ));
    }

    @ExceptionHandler(ScreenEntryCharacterConflictException.class)
    public ResponseEntity<CharacterApiError> handleConflict(ScreenEntryCharacterConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .cacheControl(CacheControl.noStore())
                .body(new CharacterApiError(
                        ex.getErrorCode(),
                        ex.getMessage(),
                        ex.getReason().name(),
                        ex.getExpectedRevision(),
                        ex.getActualRevision(),
                        List.of()
                ));
    }

    @ExceptionHandler(DuplicateScreenEntryCharacterException.class)
    public ResponseEntity<CharacterApiError> handleDuplicate(DuplicateScreenEntryCharacterException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .cacheControl(CacheControl.noStore())
                .body(CharacterApiError.simple(ex.getErrorCode(), ex.getMessage()));
    }

    @ExceptionHandler(ScreenWikiCharacterLookupException.class)
    public ResponseEntity<CharacterApiError> handleWikiLookupUnavailable(ScreenWikiCharacterLookupException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(CharacterApiError.simple(
                        ex.getErrorCode(),
                        "Hệ thống Wiki hiện tạm thời không khả dụng. Vui lòng thử lại sau."
                ));
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            IllegalArgumentException.class
    })
    public ResponseEntity<CharacterApiError> handleMalformedRequest(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .body(CharacterApiError.simple(
                        "INVALID_CHARACTER_REQUEST",
                        "Yêu cầu quản lý nhân vật không hợp lệ. Vui lòng kiểm tra dữ liệu đầu vào."
                ));
    }

    public record ReplaceScreenEntryCharactersRequest(
            String expectedStateToken,
            List<String> orderedWikiArticleIds
    ) {
    }

    public record AdminScreenEntryCharacterItemResponse(
            UUID associationId,
            UUID screenEntryId,
            UUID wikiArticleId,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt,
            String diagnosticState,
            boolean eligible,
            boolean stale,
            boolean unavailable,
            String title,
            String articleType,
            String wikiStatus,
            String canonicalUrl,
            UUID coverMediaAssetId,
            String displayCoverImageUrl,
            String fallbackCoverImageUrl,
            Integer coverPositionX,
            Integer coverPositionY,
            String coverObjectPosition
    ) {
        static AdminScreenEntryCharacterItemResponse from(AdminScreenEntryCharacterItemDTO item) {
            return new AdminScreenEntryCharacterItemResponse(
                    item.associationId(),
                    item.screenEntryId(),
                    item.wikiArticleId(),
                    item.displayOrder(),
                    item.createdAt(),
                    item.updatedAt(),
                    item.diagnosticState().name(),
                    item.isEligible(),
                    item.isStale(),
                    item.isUnavailable(),
                    item.title(),
                    item.articleType(),
                    item.wikiStatus(),
                    item.canonicalUrl(),
                    item.coverMediaAssetId(),
                    item.displayCoverImageUrl(),
                    item.fallbackCoverImageUrl(),
                    item.coverPositionX(),
                    item.coverPositionY(),
                    item.coverObjectPosition()
            );
        }
    }

    public record AdminScreenEntryCharactersResponse(
            UUID titleId,
            UUID entryId,
            String entryStatus,
            boolean editable,
            long characterRevision,
            String stateToken,
            int maxCharactersPerEntry,
            int staleCount,
            boolean wikiDiagnosticsUnavailable,
            boolean portraitEnrichmentUnavailable,
            List<AdminScreenEntryCharacterItemResponse> items
    ) {
        static AdminScreenEntryCharactersResponse from(AdminScreenEntryCharacterListDTO dto) {
            return new AdminScreenEntryCharactersResponse(
                    dto.titleId(),
                    dto.entryId(),
                    dto.entryStatus().name(),
                    dto.editable(),
                    dto.characterRevision(),
                    dto.stateToken(),
                    ReplaceScreenEntryCharactersUseCase.MAX_CHARACTERS_PER_ENTRY,
                    dto.staleCount(),
                    dto.wikiDiagnosticsUnavailable(),
                    dto.portraitEnrichmentUnavailable(),
                    dto.items().stream().map(AdminScreenEntryCharacterItemResponse::from).toList()
            );
        }
    }

    public record AdminWikiCharacterSummaryResponse(
            UUID wikiArticleId,
            String title,
            String canonicalUrl,
            UUID coverMediaAssetId,
            String displayCoverImageUrl,
            String fallbackCoverImageUrl,
            int coverPositionX,
            int coverPositionY,
            String coverObjectPosition
    ) {
        static AdminWikiCharacterSummaryResponse from(ScreenPublicWikiCharacterSummaryDTO dto) {
            return new AdminWikiCharacterSummaryResponse(
                    dto.wikiArticleId(),
                    dto.title(),
                    dto.canonicalUrl(),
                    dto.coverMediaAssetId(),
                    dto.displayCoverImageUrl(),
                    dto.fallbackCoverImageUrl(),
                    dto.coverPositionX(),
                    dto.coverPositionY(),
                    dto.coverObjectPosition()
            );
        }
    }

    public record AdminWikiCharacterSearchItemResponse(
            AdminWikiCharacterSummaryResponse character,
            String matchedAlias
    ) {
        static AdminWikiCharacterSearchItemResponse from(ScreenWikiCharacterSearchItemDTO dto) {
            return new AdminWikiCharacterSearchItemResponse(
                    AdminWikiCharacterSummaryResponse.from(dto.character()),
                    dto.matchedAlias()
            );
        }
    }

    public record AdminWikiCharacterSearchResponse(
            String query,
            int maxLimit,
            List<AdminWikiCharacterSearchItemResponse> items
    ) {
        static AdminWikiCharacterSearchResponse from(ScreenWikiCharacterSearchResultDTO dto) {
            return new AdminWikiCharacterSearchResponse(
                    dto.query(),
                    ScreenWikiCharacterPublicPort.MAX_SEARCH_LIMIT,
                    dto.items().stream().map(AdminWikiCharacterSearchItemResponse::from).toList()
            );
        }
    }

    public record ReplaceScreenEntryCharactersResponse(
            UUID titleId,
            UUID entryId,
            String entryStatus,
            long characterRevision,
            String stateToken,
            boolean mutated,
            int maxCharactersPerEntry,
            List<ScreenEntryCharacterAssociationDTO> items
    ) {
        static ReplaceScreenEntryCharactersResponse from(ReplaceScreenEntryCharactersResultDTO dto) {
            return new ReplaceScreenEntryCharactersResponse(
                    dto.titleId(),
                    dto.entryId(),
                    dto.entryStatus().name(),
                    dto.characterRevision(),
                    dto.stateToken(),
                    dto.mutated(),
                    ReplaceScreenEntryCharactersUseCase.MAX_CHARACTERS_PER_ENTRY,
                    dto.items()
            );
        }
    }

    public record CharacterApiError(
            String code,
            String message,
            String conflictReason,
            Long expectedRevision,
            Long actualRevision,
            List<UUID> invalidWikiArticleIds
    ) {
        static CharacterApiError simple(String code, String message) {
            return new CharacterApiError(code, message, null, null, null, List.of());
        }
    }
}
