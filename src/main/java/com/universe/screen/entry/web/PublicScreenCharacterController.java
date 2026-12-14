package com.universe.screen.entry.web;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.usecase.GetPublicScreenTitleCharactersUseCase;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Thin public read-only JSON endpoint backing the lazy-loaded {@code Nhân vật} tab on
 * public Screen title detail pages (MS08-K3).
 *
 * <p>Intentionally carries no {@code @Transactional} annotation so
 * {@link GetPublicScreenTitleCharactersUseCase} retains full control of its
 * {@code Propagation.NEVER} and short {@code REQUIRES_NEW} transaction boundaries.
 */
@RestController
@RequestMapping("/api/screen/titles/{titleSlug}/characters")
public class PublicScreenCharacterController {

    private final GetPublicScreenTitleCharactersUseCase getPublicScreenTitleCharactersUseCase;

    public PublicScreenCharacterController(
            GetPublicScreenTitleCharactersUseCase getPublicScreenTitleCharactersUseCase
    ) {
        this.getPublicScreenTitleCharactersUseCase = Objects.requireNonNull(
                getPublicScreenTitleCharactersUseCase,
                "GetPublicScreenTitleCharactersUseCase cannot be null."
        );
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PublicScreenTitleCharactersResponse> getTitleCharacters(
            @PathVariable String titleSlug
    ) {
        PublicScreenCharacterListDTO result = getPublicScreenTitleCharactersUseCase.execute(titleSlug);
        return ResponseEntity.ok()
                .headers(publicJsonHeaders())
                .body(PublicScreenTitleCharactersResponse.from(result));
    }

    @ExceptionHandler(PublishedScreenTitleNotFoundException.class)
    public ResponseEntity<PublicScreenCharacterErrorResponse> handleTitleNotFound(
            PublishedScreenTitleNotFoundException ex
    ) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .headers(publicJsonHeaders())
                .body(new PublicScreenCharacterErrorResponse(
                        "PUBLISHED_SCREEN_TITLE_NOT_FOUND",
                        "Không tìm thấy tác phẩm đã xuất bản."
                ));
    }

    @ExceptionHandler(ScreenWikiCharacterLookupException.class)
    public ResponseEntity<PublicScreenCharacterErrorResponse> handleWikiUnavailable(
            ScreenWikiCharacterLookupException ex
    ) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .headers(publicJsonHeaders())
                .body(new PublicScreenCharacterErrorResponse(
                        "WIKI_CHARACTER_LOOKUP_UNAVAILABLE",
                        "Thông tin nhân vật hiện tạm thời không khả dụng. Vui lòng thử lại sau."
                ));
    }

    private static HttpHeaders publicJsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.noStore());
        headers.set("X-Content-Type-Options", "nosniff");
        return headers;
    }

    public record PublicScreenTitleCharactersResponse(
            List<PublicScreenCharacterItemResponse> items
    ) {
        static PublicScreenTitleCharactersResponse from(PublicScreenCharacterListDTO dto) {
            List<PublicScreenCharacterItemResponse> mapped = dto.items().stream()
                    .map(PublicScreenCharacterItemResponse::from)
                    .toList();
            return new PublicScreenTitleCharactersResponse(mapped);
        }
    }

    public record PublicScreenCharacterItemResponse(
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
        static PublicScreenCharacterItemResponse from(ScreenPublicWikiCharacterSummaryDTO dto) {
            return new PublicScreenCharacterItemResponse(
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

    public record PublicScreenCharacterErrorResponse(
            String code,
            String message
    ) {
    }
}
