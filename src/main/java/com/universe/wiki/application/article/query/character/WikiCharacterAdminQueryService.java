package com.universe.wiki.application.article.query.character;

import com.universe.wiki.application.ports.WikiAdminAuthorizationPort;
import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.domain.article.ArticleStatus;
import com.universe.wiki.domain.article.ArticleType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Authorized Admin-only Wiki character validation and diagnostic service
 * implementing {@link WikiCharacterAdminContract}.
 *
 * <p>Intentionally has no dependency on Media image delivery ports and never loads
 * article content bodies. Every operation verifies Admin authorization before any
 * early return or persistence lookup.
 */
@Service
public class WikiCharacterAdminQueryService implements WikiCharacterAdminContract {

    private final WikiArticleQueryPort wikiArticleQueryPort;
    private final WikiAdminAuthorizationPort wikiAdminAuthorizationPort;

    public WikiCharacterAdminQueryService(
            WikiArticleQueryPort wikiArticleQueryPort,
            WikiAdminAuthorizationPort wikiAdminAuthorizationPort
    ) {
        this.wikiArticleQueryPort = Objects.requireNonNull(
                wikiArticleQueryPort,
                "WikiArticleQueryPort không được để trống."
        );
        this.wikiAdminAuthorizationPort = Objects.requireNonNull(
                wikiAdminAuthorizationPort,
                "WikiAdminAuthorizationPort không được để trống."
        );
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> findEligibleCharacterIds(Collection<UUID> articleIds) {
        wikiAdminAuthorizationPort.requireAdminAccess();

        Set<UUID> distinctIds = WikiCharacterBatchIdNormalizer.normalize(articleIds, MAX_BATCH_IDS);
        if (distinctIds.isEmpty()) {
            return Set.of();
        }

        Set<UUID> eligibleFromDb = wikiArticleQueryPort.findPublishedCharacterIdsByIds(distinctIds);
        if (eligibleFromDb == null || eligibleFromDb.isEmpty()) {
            return Set.of();
        }

        Set<UUID> orderedEligible = new LinkedHashSet<>();
        for (UUID requestedId : distinctIds) {
            if (eligibleFromDb.contains(requestedId)) {
                orderedEligible.add(requestedId);
            }
        }
        return Collections.unmodifiableSet(orderedEligible);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, WikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(Collection<UUID> articleIds) {
        wikiAdminAuthorizationPort.requireAdminAccess();

        Set<UUID> distinctIds = WikiCharacterBatchIdNormalizer.normalize(articleIds, MAX_BATCH_IDS);
        if (distinctIds.isEmpty()) {
            return Map.of();
        }

        Map<UUID, WikiCharacterDiagnosticRecord> foundById =
                wikiArticleQueryPort.findCharacterDiagnosticsByIds(distinctIds);

        Map<UUID, WikiCharacterAdminDiagnosticDTO> result = new LinkedHashMap<>();
        for (UUID requestedId : distinctIds) {
            WikiCharacterDiagnosticRecord record = foundById != null ? foundById.get(requestedId) : null;
            if (record == null) {
                result.put(
                        requestedId,
                        new WikiCharacterAdminDiagnosticDTO(
                                requestedId,
                                WikiCharacterDiagnosticState.MISSING,
                                null,
                                null,
                                null
                        )
                );
            } else {
                WikiCharacterDiagnosticState state = classifyDiagnosticState(record);
                result.put(
                        requestedId,
                        new WikiCharacterAdminDiagnosticDTO(
                                requestedId,
                                state,
                                record.title(),
                                record.articleType(),
                                record.status()
                        )
                );
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private WikiCharacterDiagnosticState classifyDiagnosticState(WikiCharacterDiagnosticRecord record) {
        if (!ArticleType.CHARACTER.name().equals(record.articleType())) {
            return WikiCharacterDiagnosticState.NON_CHARACTER;
        }
        if (ArticleStatus.PUBLISHED.name().equals(record.status())) {
            return WikiCharacterDiagnosticState.ELIGIBLE;
        }
        if (ArticleStatus.DRAFT.name().equals(record.status())) {
            return WikiCharacterDiagnosticState.DRAFT_CHARACTER;
        }
        if (ArticleStatus.ARCHIVED.name().equals(record.status())) {
            return WikiCharacterDiagnosticState.ARCHIVED_CHARACTER;
        }
        throw new IllegalStateException(
                "Trạng thái bài viết Wiki không được hỗ trợ: " + record.status()
        );
    }
}
