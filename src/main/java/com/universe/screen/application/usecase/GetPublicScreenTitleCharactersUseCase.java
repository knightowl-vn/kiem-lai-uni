package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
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
 * Public lazy-loaded application query use case returning the deduplicated union of eligible
 * published Wiki characters associated with eligible published entries of a published Screen title.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Reads Screen title/entry associations inside one short {@code REQUIRES_NEW} read-only
 *       transaction via {@link PublicScreenCharacterSnapshotReader} and closes it before calling Wiki;</li>
 *   <li>Deterministic first-appearance order across canonical published entries and per-entry display order;</li>
 *   <li>Zero Wiki/Media calls when the title has no published entries or no character associations;</li>
 *   <li>Chunked resolution for {@code > 100} entries and {@code > 100} / {@code > 250} unique Wiki characters
 *       without silent truncation;</li>
 *   <li>Published-only public Wiki contract strictly separated from Admin diagnostics.</li>
 * </ul>
 */
@Service
public class GetPublicScreenTitleCharactersUseCase {

    private final PublicScreenCharacterSnapshotReader snapshotReader;
    private final ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    public GetPublicScreenTitleCharactersUseCase(
            PublicScreenCharacterSnapshotReader snapshotReader,
            ScreenWikiCharacterPublicPort wikiCharacterPublicPort
    ) {
        this.snapshotReader = Objects.requireNonNull(
                snapshotReader,
                "PublicScreenCharacterSnapshotReader cannot be null."
        );
        this.wikiCharacterPublicPort = Objects.requireNonNull(
                wikiCharacterPublicPort,
                "ScreenWikiCharacterPublicPort cannot be null."
        );
    }

    @Transactional(propagation = Propagation.NEVER)
    public PublicScreenCharacterListDTO execute(String titleSlug) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "GetPublicScreenTitleCharactersUseCase must not be invoked inside an active transaction."
            );
        }

        List<UUID> orderedWikiIds = snapshotReader.readPublishedTitleOrderedCharacterIds(titleSlug);
        if (orderedWikiIds.isEmpty()) {
            return PublicScreenCharacterListDTO.empty();
        }

        Map<UUID, ScreenPublicWikiCharacterSummaryDTO> summariesById =
                wikiCharacterPublicPort.findPublishedCharactersByIds(orderedWikiIds);
        if (summariesById == null) {
            throw new ScreenWikiCharacterLookupException(
                    "Cổng tra cứu nhân vật Wiki công khai trả về kết quả rỗng (null)."
            );
        }

        List<ScreenPublicWikiCharacterSummaryDTO> resolvedItems = new ArrayList<>(orderedWikiIds.size());
        for (UUID wikiId : orderedWikiIds) {
            ScreenPublicWikiCharacterSummaryDTO summary = summariesById.get(wikiId);
            if (summary != null) {
                resolvedItems.add(summary);
            }
        }

        return PublicScreenCharacterListDTO.available(resolvedItems);
    }
}
