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
}
