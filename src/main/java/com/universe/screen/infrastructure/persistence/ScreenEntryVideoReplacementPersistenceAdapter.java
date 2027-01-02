package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDuplicateKeyException;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class ScreenEntryVideoReplacementPersistenceAdapter implements ScreenEntryVideoReplacementRepositoryPort {

    private final SpringDataScreenEntryVideoReplacementJpaRepository repository;

    public ScreenEntryVideoReplacementPersistenceAdapter(
            SpringDataScreenEntryVideoReplacementJpaRepository repository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
    }

    @Override
    @Transactional
    public ScreenEntryVideoReplacement save(ScreenEntryVideoReplacement replacement) {
        Objects.requireNonNull(replacement, "replacement cannot be null.");
        try {
            ScreenEntryVideoReplacementJpaEntity entity = repository.findById(replacement.getId().toString())
                    .map(existing -> {
                        ScreenEntryVideoReplacementPersistenceMapper.updateEntity(existing, replacement);
                        return existing;
                    })
                    .orElseGet(() -> ScreenEntryVideoReplacementPersistenceMapper.toEntity(replacement));
            return ScreenEntryVideoReplacementPersistenceMapper.toDomain(repository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException ex) {
            throw new ScreenVideoReplacementDuplicateKeyException(
                    "Xung đột ràng buộc duy nhất khi lưu bản thay thế video [" + replacement.getId() + "].",
                    ex
            );
        } catch (OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_CONCURRENT_MODIFICATION",
                    "Bản thay thế video đang bị thay đổi đồng thời. Vui lòng kiểm tra lại trạng thái.",
                    ex
            );
        }
    }

    @Override
    @Transactional
    public ScreenEntryVideoReplacement saveWithExpectedVersion(
            ScreenEntryVideoReplacement replacement,
            long expectedPersistenceVersion
    ) {
        Objects.requireNonNull(replacement, "replacement cannot be null.");
        try {
            ScreenEntryVideoReplacementJpaEntity entity = repository.findByIdForUpdate(replacement.getId().toString())
                    .orElseThrow(() -> new ScreenVideoReplacementConflictException(
                            "SCREEN_VIDEO_REPLACEMENT_MISSING",
                            "Không tìm thấy bản thay thế video khi lưu cập nhật."
                    ));
            if (entity.getPersistenceVersion() != expectedPersistenceVersion) {
                throw new ScreenVideoReplacementConflictException(
                        "SCREEN_VIDEO_REPLACEMENT_VERSION_CONFLICT",
                        "Phiên bản bản thay thế video đã thay đổi (kỳ vọng " + expectedPersistenceVersion
                                + ", thực tế " + entity.getPersistenceVersion() + ")."
                );
            }
            ScreenEntryVideoReplacementPersistenceMapper.updateEntity(entity, replacement);
            return ScreenEntryVideoReplacementPersistenceMapper.toDomain(repository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException ex) {
            throw new ScreenVideoReplacementDuplicateKeyException(
                    "Xung đột ràng buộc duy nhất khi cập nhật bản thay thế video [" + replacement.getId() + "].",
                    ex
            );
        } catch (OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_CONCURRENT_MODIFICATION",
                    "Bản thay thế video đang bị thay đổi đồng thời. Vui lòng kiểm tra lại trạng thái.",
                    ex
            );
        }
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString()).map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntryVideoReplacement> findByIdForUpdate(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForUpdate(id.toString()).map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findByScreenEntryIdAndIdempotencyKey(
            UUID screenEntryId,
            String idempotencyKey
    ) {
        if (screenEntryId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return repository.findByScreenEntryIdAndIdempotencyKey(screenEntryId.toString(), idempotencyKey)
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findActiveByScreenEntryId(UUID screenEntryId) {
        if (screenEntryId == null) {
            return Optional.empty();
        }
        return repository.findActiveByScreenEntryId(screenEntryId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntryVideoReplacement> findActiveByScreenEntryIdForUpdate(UUID screenEntryId) {
        if (screenEntryId == null) {
            return Optional.empty();
        }
        return repository.findActiveByScreenEntryIdForUpdate(screenEntryId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScreenEntryVideoReplacement> findActiveByScreenEntryIdInOrderByIdAscForUpdate(Collection<UUID> screenEntryIds) {
        if (screenEntryIds == null || screenEntryIds.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = screenEntryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .sorted()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findActiveByScreenEntryIdInOrderByIdAscForUpdate(idStrings).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findRecentByScreenEntryId(UUID screenEntryId, int limit) {
        if (screenEntryId == null || limit <= 0) {
            return List.of();
        }
        return repository.findRecentByScreenEntryId(screenEntryId.toString(), PageRequest.of(0, Math.min(limit, 50)))
                .stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetId(UUID candidateVideoMediaAssetId) {
        if (candidateVideoMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByCandidateVideoMediaAssetId(candidateVideoMediaAssetId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetIdForUpdate(UUID candidateVideoMediaAssetId) {
        if (candidateVideoMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByCandidateVideoMediaAssetIdForUpdate(candidateVideoMediaAssetId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findByCandidateAudioMediaAssetId(UUID candidateAudioMediaAssetId) {
        if (candidateAudioMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByCandidateAudioMediaAssetId(candidateAudioMediaAssetId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntryVideoReplacement> findByCandidateAudioMediaAssetIdForUpdate(UUID candidateAudioMediaAssetId) {
        if (candidateAudioMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByCandidateAudioMediaAssetIdForUpdate(candidateAudioMediaAssetId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntryVideoReplacement> findByPackagingJobId(UUID packagingJobId) {
        if (packagingJobId == null) {
            return Optional.empty();
        }
        return repository.findByPackagingJobId(packagingJobId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntryVideoReplacement> findByPackagingJobIdForUpdate(UUID packagingJobId) {
        if (packagingJobId == null) {
            return Optional.empty();
        }
        return repository.findByPackagingJobIdForUpdate(packagingJobId.toString())
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain);
    }

    @Override
    public long findMaxCandidateGenerationByScreenEntryId(UUID screenEntryId) {
        if (screenEntryId == null) {
            return 0L;
        }
        return repository.findMaxCandidateGenerationByScreenEntryId(screenEntryId.toString());
    }

    @Override
    public List<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetIdIn(Collection<UUID> candidateVideoAssetIds) {
        if (candidateVideoAssetIds == null || candidateVideoAssetIds.isEmpty()) {
            return List.of();
        }
        List<String> ids = candidateVideoAssetIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return repository.findByCandidateVideoMediaAssetIdIn(ids).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findByPackagingJobIdIn(Collection<UUID> packagingJobIds) {
        if (packagingJobIds == null || packagingJobIds.isEmpty()) {
            return List.of();
        }
        List<String> ids = packagingJobIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return repository.findByPackagingJobIdIn(ids).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findActiveReplacements(int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return repository.findActiveReplacements(PageRequest.of(0, safeLimit)).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findActiveReplacementsMatchingSearch(
            Collection<UUID> entryIds,
            String searchQuery,
            int limit
    ) {
        String trimmed = searchQuery != null ? searchQuery.trim() : "";
        if (trimmed.isEmpty()) {
            return findActiveReplacements(limit);
        }
        int safeLimit = Math.max(1, Math.min(200, limit));
        List<String> idStrings = entryIds == null
                ? List.of()
                : entryIds.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        boolean hasIds = !idStrings.isEmpty();
        return repository.findActiveReplacementsMatchingSearch(
                hasIds,
                hasIds ? idStrings : List.of("__none__"),
                trimmed,
                PageRequest.of(0, safeLimit)
        ).stream().map(ScreenEntryVideoReplacementPersistenceMapper::toDomain).toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findFailedReplacements(int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return repository.findFailedReplacements(PageRequest.of(0, safeLimit)).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findFailedReplacementsMatchingSearch(
            Collection<UUID> entryIds,
            String searchQuery,
            int limit
    ) {
        String trimmed = searchQuery != null ? searchQuery.trim() : "";
        if (trimmed.isEmpty()) {
            return findFailedReplacements(limit);
        }
        int safeLimit = Math.max(1, Math.min(200, limit));
        List<String> idStrings = entryIds == null
                ? List.of()
                : entryIds.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        boolean hasIds = !idStrings.isEmpty();
        return repository.findFailedReplacementsMatchingSearch(
                hasIds,
                hasIds ? idStrings : List.of("__none__"),
                trimmed,
                PageRequest.of(0, safeLimit)
        ).stream().map(ScreenEntryVideoReplacementPersistenceMapper::toDomain).toList();
    }

    @Override
    public List<ReplacementAccountingLink> findReplacementLinksForAccounting(
            java.time.Instant recentCutoverSince,
            int limit
    ) {
        int safeLimit = Math.max(1, Math.min(500, limit));
        java.time.Instant effectiveSince = recentCutoverSince != null ? recentCutoverSince : java.time.Instant.EPOCH;
        return repository.findReplacementLinksForAccounting(effectiveSince, PageRequest.of(0, safeLimit)).stream()
                .map(p -> new ReplacementAccountingLink(
                        UUID.fromString(p.getId()),
                        com.universe.screen.domain.ScreenVideoReplacementStatus.valueOf(p.getStatus()),
                        p.getPackagingJobId() != null ? UUID.fromString(p.getPackagingJobId()) : null,
                        p.getCutoverAt()
                ))
                .toList();
    }

    @Override
    public List<ScreenEntryVideoReplacement> findRecentTerminalReplacements(int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findRecentTerminalReplacements(PageRequest.of(0, safeLimit)).stream()
                .map(ScreenEntryVideoReplacementPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public ReplacementStatusCounts summarizeStatusCounts(java.time.Instant recentCutoverSince) {
        long staged = 0L;
        long packaging = 0L;
        long readyForCutover = 0L;
        long failed = 0L;
        long cutoverCommitted = 0L;
        long cancelled = 0L;
        long superseded = 0L;
        for (Object[] row : repository.countByStatus()) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) continue;
            String st = row[0].toString();
            long count = ((Number) row[1]).longValue();
            switch (st) {
                case "STAGED" -> staged = count;
                case "PACKAGING" -> packaging = count;
                case "READY_FOR_CUTOVER" -> readyForCutover = count;
                case "FAILED" -> failed = count;
                case "CUTOVER_COMMITTED" -> cutoverCommitted = count;
                case "CANCELLED" -> cancelled = count;
                case "SUPERSEDED" -> superseded = count;
                default -> {}
            }
        }
        long recentCutover = (cutoverCommitted > 0L && recentCutoverSince != null)
                ? repository.countCutoverCommittedSince(recentCutoverSince)
                : 0L;
        return new ReplacementStatusCounts(
                staged,
                packaging,
                readyForCutover,
                failed,
                recentCutover,
                cutoverCommitted + cancelled + superseded
        );
    }
}
