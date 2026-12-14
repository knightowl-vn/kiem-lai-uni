package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * Public entry-scoped character query use case supporting bounded SSR character enrichment on
 * the Screen Watch page ({@code EPISODE}, {@code FEATURE}, {@code SPECIAL}, {@code TRAILER}).
 *
 * <p>Provides both:
 * <ul>
 *   <li>{@link #execute(UUID, UUID)} for strict non-transactional resolution;</li>
 *   <li>{@link #loadForWatchSafely(UUID, UUID)} for Watch-page optional SSR enrichment with real
 *       Spring transaction-boundary isolation ({@code REQUIRES_NEW} snapshot closed before Wiki lookup)
 *       so any Screen persistence, transaction-completion, or Wiki/Media outage degrades cleanly to
 *       {@link PublicScreenCharacterListDTO#unavailableList()} without ever failing Watch rendering or
 *       poisoning an outer transaction.</li>
 * </ul>
 */
@Service
public class GetPublicScreenEntryCharactersUseCase {

    private static final Logger log = LoggerFactory.getLogger(GetPublicScreenEntryCharactersUseCase.class);

    private final PublicScreenCharacterSnapshotReader snapshotReader;
    private final ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    public GetPublicScreenEntryCharactersUseCase(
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
    public PublicScreenCharacterListDTO execute(UUID titleId, UUID entryId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "GetPublicScreenEntryCharactersUseCase must not be invoked inside an active transaction."
            );
        }
        return loadOrderedEligibleCharacters(titleId, entryId);
    }

    /**
     * Loads Watch-page characters in an isolated non-transactional boundary.
     *
     * <p>The Screen association read runs through Spring's proxy in {@code Propagation.REQUIRES_NEW}
     * and closes before Wiki lookup begins. Any persistence, transaction commit/rollback, or Wiki
     * lookup failure is contained here and returns {@link PublicScreenCharacterListDTO#unavailableList()}
     * instead of fabricating an empty list or failing the primary Watch page.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PublicScreenCharacterListDTO loadForWatchSafely(UUID titleId, UUID entryId) {
        if (titleId == null || entryId == null) {
            return PublicScreenCharacterListDTO.unavailableList();
        }
        try {
            return loadOrderedEligibleCharacters(titleId, entryId);
        } catch (RuntimeException ex) {
            log.warn(
                    "Optional Watch character enrichment unavailable for titleId={} entryId={} ({})",
                    titleId,
                    entryId,
                    ex.getClass().getSimpleName()
            );
            return PublicScreenCharacterListDTO.unavailableList();
        }
    }

    private PublicScreenCharacterListDTO loadOrderedEligibleCharacters(UUID titleId, UUID entryId) {
        List<UUID> orderedWikiIds = snapshotReader.readPublishedEntryOrderedCharacterIds(titleId, entryId);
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
