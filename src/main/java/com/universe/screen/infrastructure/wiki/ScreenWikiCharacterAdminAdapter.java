package com.universe.screen.infrastructure.wiki;

import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Screen infrastructure adapter implementing {@link ScreenWikiCharacterAdminPort}
 * exclusively through Wiki's authorized {@link WikiCharacterAdminContract}.
 */
@Component
public class ScreenWikiCharacterAdminAdapter implements ScreenWikiCharacterAdminPort {

    private final WikiCharacterAdminContract wikiCharacterAdminContract;

    public ScreenWikiCharacterAdminAdapter(WikiCharacterAdminContract wikiCharacterAdminContract) {
        this.wikiCharacterAdminContract = Objects.requireNonNull(
                wikiCharacterAdminContract,
                "WikiCharacterAdminContract cannot be null."
        );
    }

    @Override
    public Set<UUID> findEligibleCharacterIds(Collection<UUID> wikiArticleIds) {
        List<List<UUID>> chunks = ScreenWikiCharacterChunkSupport.chunkDistinctNonNullIds(
                wikiArticleIds,
                WikiCharacterAdminContract.MAX_BATCH_IDS
        );
        if (chunks.isEmpty()) {
            try {
                // Delegate empty input so Admin authorization at Wiki contract is still enforced fail-closed
                // with zero DB or Media queries.
                wikiCharacterAdminContract.findEligibleCharacterIds(List.of());
                return Set.of();
            } catch (AccessDeniedException | IllegalArgumentException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new ScreenWikiCharacterLookupException(
                        "Không thể xác thực danh sách nhân vật Wiki vào lúc này.",
                        ex
                );
            }
        }

        Set<UUID> merged = new LinkedHashSet<>();
        try {
            for (List<UUID> chunk : chunks) {
                Set<UUID> batch = wikiCharacterAdminContract.findEligibleCharacterIds(chunk);
                if (batch == null) {
                    throw new ScreenWikiCharacterLookupException(
                            "Hợp đồng xác thực nhân vật Wiki trả về kết quả rỗng (null)."
                    );
                }
                for (UUID requestedId : chunk) {
                    if (batch.contains(requestedId)) {
                        merged.add(requestedId);
                    }
                }
            }
        } catch (AccessDeniedException | IllegalArgumentException | ScreenWikiCharacterLookupException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ScreenWikiCharacterLookupException(
                    "Không thể xác thực tính hợp lệ của nhân vật Wiki vào lúc này.",
                    ex
            );
        }

        return Collections.unmodifiableSet(merged);
    }

    @Override
    public Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(
            Collection<UUID> wikiArticleIds
    ) {
        List<List<UUID>> chunks = ScreenWikiCharacterChunkSupport.chunkDistinctNonNullIds(
                wikiArticleIds,
                WikiCharacterAdminContract.MAX_BATCH_IDS
        );
        if (chunks.isEmpty()) {
            try {
                // Delegate empty input so Admin authorization at Wiki contract is still enforced fail-closed
                // with zero DB or Media queries.
                wikiCharacterAdminContract.findCharacterDiagnosticsByIds(List.of());
                return Map.of();
            } catch (AccessDeniedException | IllegalArgumentException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new ScreenWikiCharacterLookupException(
                        "Không thể truy vấn trạng thái nhân vật Wiki vào lúc này.",
                        ex
                );
            }
        }

        Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> merged = new LinkedHashMap<>();
        try {
            for (List<UUID> chunk : chunks) {
                Map<UUID, WikiCharacterAdminDiagnosticDTO> batch =
                        wikiCharacterAdminContract.findCharacterDiagnosticsByIds(chunk);
                if (batch == null) {
                    throw new ScreenWikiCharacterLookupException(
                            "Hợp đồng chẩn đoán nhân vật Wiki trả về kết quả rỗng (null)."
                    );
                }
                for (UUID requestedId : chunk) {
                    WikiCharacterAdminDiagnosticDTO diagnostic = batch.get(requestedId);
                    if (diagnostic == null) {
                        throw new ScreenWikiCharacterLookupException(
                                "Hợp đồng chẩn đoán nhân vật Wiki thiếu kết quả cho bài viết: " + requestedId
                        );
                    }
                    merged.put(requestedId, toDiagnostic(diagnostic));
                }
            }
        } catch (AccessDeniedException | IllegalArgumentException | ScreenWikiCharacterLookupException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ScreenWikiCharacterLookupException(
                    "Không thể truy vấn chẩn đoán nhân vật Wiki vào lúc này.",
                    ex
            );
        }

        return Collections.unmodifiableMap(merged);
    }

    private static ScreenWikiCharacterAdminDiagnosticDTO toDiagnostic(WikiCharacterAdminDiagnosticDTO dto) {
        return new ScreenWikiCharacterAdminDiagnosticDTO(
                dto.articleId(),
                mapState(dto.state()),
                dto.title(),
                dto.articleType(),
                dto.status()
        );
    }

    private static ScreenWikiCharacterDiagnosticState mapState(WikiCharacterDiagnosticState state) {
        return switch (state) {
            case ELIGIBLE -> ScreenWikiCharacterDiagnosticState.ELIGIBLE;
            case DRAFT_CHARACTER -> ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER;
            case ARCHIVED_CHARACTER -> ScreenWikiCharacterDiagnosticState.ARCHIVED_CHARACTER;
            case NON_CHARACTER -> ScreenWikiCharacterDiagnosticState.NON_CHARACTER;
            case MISSING -> ScreenWikiCharacterDiagnosticState.MISSING;
        };
    }
}
