package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.AdminScreenEntryCharacterItemDTO;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.application.usecase.ScreenEntryCharacterSnapshotReader.ScreenEntryCharacterSnapshot;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenPublicationStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Authorized Admin application query returning a {@code ScreenEntry}'s current ordered character
 * associations, coherent entry-bound concurrency state token, Wiki stale-reference diagnostics,
 * and portrait summaries for currently eligible characters.
 *
 * <p>Reads Screen state in one short {@code REPEATABLE_READ} read-only transaction via
 * {@link ScreenEntryCharacterSnapshotReader} and performs all cross-context Wiki calls outside
 * any Screen database transaction or lock.
 */
@Service
public class GetAdminScreenEntryCharactersUseCase {

    private final ScreenAdminAuthorizationPort adminAuthorizationPort;
    private final ScreenEntryCharacterSnapshotReader snapshotReader;
    private final ScreenWikiCharacterAdminPort wikiCharacterAdminPort;
    private final ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    public GetAdminScreenEntryCharactersUseCase(
            ScreenAdminAuthorizationPort adminAuthorizationPort,
            ScreenEntryCharacterSnapshotReader snapshotReader,
            ScreenWikiCharacterAdminPort wikiCharacterAdminPort,
            ScreenWikiCharacterPublicPort wikiCharacterPublicPort
    ) {
        this.adminAuthorizationPort = Objects.requireNonNull(
                adminAuthorizationPort,
                "ScreenAdminAuthorizationPort cannot be null."
        );
        this.snapshotReader = Objects.requireNonNull(
                snapshotReader,
                "ScreenEntryCharacterSnapshotReader cannot be null."
        );
        this.wikiCharacterAdminPort = Objects.requireNonNull(
                wikiCharacterAdminPort,
                "ScreenWikiCharacterAdminPort cannot be null."
        );
        this.wikiCharacterPublicPort = Objects.requireNonNull(
                wikiCharacterPublicPort,
                "ScreenWikiCharacterPublicPort cannot be null."
        );
    }

    @Transactional(propagation = Propagation.NEVER)
    public AdminScreenEntryCharacterListDTO execute(UUID titleId, UUID entryId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "GetAdminScreenEntryCharactersUseCase must not be invoked inside an active transaction."
            );
        }

        adminAuthorizationPort.requireAdminAccess();
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");

        ScreenEntryCharacterSnapshot snapshot = snapshotReader.readSnapshot(titleId, entryId);
        ScreenEntry entry = snapshot.entry();
        long characterRevision = snapshot.characterRevision();
        String stateToken = ScreenEntryCharacterStateToken.encode(entryId, characterRevision);
        boolean editable = entry.getStatus() != ScreenPublicationStatus.ARCHIVED;

        List<ScreenEntryCharacter> associations = snapshot.associations();
        if (associations.isEmpty()) {
            return new AdminScreenEntryCharacterListDTO(
                    titleId,
                    entryId,
                    entry.getStatus(),
                    editable,
                    characterRevision,
                    stateToken,
                    List.of(),
                    0,
                    false,
                    false
            );
        }

        List<UUID> wikiArticleIds = associations.stream()
                .map(ScreenEntryCharacter::getWikiArticleId)
                .toList();

        Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> diagnosticsById;
        try {
            diagnosticsById = wikiCharacterAdminPort.findCharacterDiagnosticsByIds(wikiArticleIds);
        } catch (ScreenWikiCharacterLookupException ex) {
            // Preserve all Screen associations and state token; never misclassify lookup outage as MISSING.
            List<AdminScreenEntryCharacterItemDTO> unavailableItems = associations.stream()
                    .map(assoc -> new AdminScreenEntryCharacterItemDTO(
                            assoc.getId(),
                            assoc.getScreenEntryId(),
                            assoc.getWikiArticleId(),
                            assoc.getDisplayOrder(),
                            assoc.getCreatedAt(),
                            assoc.getUpdatedAt(),
                            ScreenWikiCharacterDiagnosticState.UNAVAILABLE,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null
                    ))
                    .toList();
            return new AdminScreenEntryCharacterListDTO(
                    titleId,
                    entryId,
                    entry.getStatus(),
                    editable,
                    characterRevision,
                    stateToken,
                    unavailableItems,
                    0,
                    true,
                    false
            );
        }

        List<UUID> eligibleWikiIds = new ArrayList<>();
        for (UUID wikiId : wikiArticleIds) {
            ScreenWikiCharacterAdminDiagnosticDTO diagnostic = diagnosticsById.get(wikiId);
            if (diagnostic != null && diagnostic.isEligible()) {
                eligibleWikiIds.add(wikiId);
            }
        }

        Map<UUID, ScreenPublicWikiCharacterSummaryDTO> publicSummariesById = Map.of();
        boolean portraitEnrichmentUnavailable = false;
        if (!eligibleWikiIds.isEmpty()) {
            try {
                publicSummariesById = wikiCharacterPublicPort.findPublishedCharactersByIds(eligibleWikiIds);
            } catch (ScreenWikiCharacterLookupException ex) {
                portraitEnrichmentUnavailable = true;
            }
        }

        List<AdminScreenEntryCharacterItemDTO> items = new ArrayList<>(associations.size());
        int staleCount = 0;
        for (ScreenEntryCharacter assoc : associations) {
            UUID wikiId = assoc.getWikiArticleId();
            ScreenWikiCharacterAdminDiagnosticDTO diagnostic = diagnosticsById.get(wikiId);
            ScreenWikiCharacterDiagnosticState state = diagnostic != null
                    ? diagnostic.state()
                    : ScreenWikiCharacterDiagnosticState.UNAVAILABLE;

            ScreenPublicWikiCharacterSummaryDTO summary = state == ScreenWikiCharacterDiagnosticState.ELIGIBLE
                    ? publicSummariesById.get(wikiId)
                    : null;

            String title = summary != null
                    ? summary.title()
                    : (diagnostic != null ? diagnostic.title() : null);

            AdminScreenEntryCharacterItemDTO item = new AdminScreenEntryCharacterItemDTO(
                    assoc.getId(),
                    assoc.getScreenEntryId(),
                    wikiId,
                    assoc.getDisplayOrder(),
                    assoc.getCreatedAt(),
                    assoc.getUpdatedAt(),
                    state,
                    title,
                    diagnostic != null ? diagnostic.articleType() : null,
                    diagnostic != null ? diagnostic.status() : null,
                    summary != null ? summary.canonicalUrl() : null,
                    summary != null ? summary.coverMediaAssetId() : null,
                    summary != null ? summary.displayCoverImageUrl() : null,
                    summary != null ? summary.fallbackCoverImageUrl() : null,
                    summary != null ? summary.coverPositionX() : null,
                    summary != null ? summary.coverPositionY() : null
            );
            if (item.isStale()) {
                staleCount++;
            }
            items.add(item);
        }

        return new AdminScreenEntryCharacterListDTO(
                titleId,
                entryId,
                entry.getStatus(),
                editable,
                characterRevision,
                stateToken,
                items,
                staleCount,
                false,
                portraitEnrichmentUnavailable
        );
    }
}
