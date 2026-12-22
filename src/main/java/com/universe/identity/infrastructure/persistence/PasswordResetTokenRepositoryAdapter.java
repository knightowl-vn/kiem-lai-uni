package com.universe.identity.infrastructure.persistence;

import com.universe.identity.application.ports.PasswordResetTokenCleanupBatchResult;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PasswordResetTokenRepositoryAdapter
        implements PasswordResetTokenRepositoryPort {

    private final SpringDataPasswordResetTokenJpaRepository
            jpaRepository;

    private final PasswordResetTokenPersistenceMapper
            mapper;

    private final ClockPort clockPort;

    @Autowired
    public PasswordResetTokenRepositoryAdapter(
            SpringDataPasswordResetTokenJpaRepository jpaRepository,
            PasswordResetTokenPersistenceMapper mapper,
            ClockPort clockPort
    ) {
        this.jpaRepository =
                Objects.requireNonNull(jpaRepository, "jpaRepository must not be null");

        this.mapper =
                Objects.requireNonNull(mapper, "mapper must not be null");

        this.clockPort =
                Objects.requireNonNull(clockPort, "clockPort must not be null");
    }

    public PasswordResetTokenRepositoryAdapter(
            SpringDataPasswordResetTokenJpaRepository jpaRepository,
            PasswordResetTokenPersistenceMapper mapper
    ) {
        this(jpaRepository, mapper, Instant::now);
    }

    @Override
    public Optional<PasswordResetToken>
    findActiveByTokenHash(
            String tokenHash
    ) {
        if (tokenHash == null
                || tokenHash.isBlank()) {

            return Optional.empty();
        }

        Instant now =
                clockPort.now();

        return jpaRepository
                .findByTokenHash(
                        tokenHash.trim()
                )
                .filter(entity ->
                        entity.getUsedAt() == null
                                && entity.getRevokedAt() == null
                                && entity.getExpiresAt() != null
                                && entity.getExpiresAt()
                                        .isAfter(now)
                )
                .map(mapper::toDomain);
    }

    @Override
    public void save(
            PasswordResetToken token
    ) {
        if (token == null) {
            throw new IllegalArgumentException(
                    "PasswordResetToken không được null."
            );
        }

        String tokenId =
                token.getId().toString();

        PasswordResetTokenJpaEntity entity =
                jpaRepository
                        .findById(tokenId)
                        .orElseGet(
                                PasswordResetTokenJpaEntity::new
                        );

        mapper.updateJpaEntity(
                token,
                entity
        );

        jpaRepository.save(entity);
    }

    @Override
    public void create(
            PasswordResetToken token
    ) {
        if (token == null) {
            throw new IllegalArgumentException(
                    "PasswordResetToken không được null."
            );
        }

        // New entity has persistenceVersion == null, so Spring Data JPA calls em.persist
        // directly without an extra findById round trip over WAN.
        PasswordResetTokenJpaEntity entity =
                mapper.toJpaEntity(token);

        jpaRepository.save(entity);
    }

    @Override
    public boolean isTokenActive(
            UUID tokenId,
            Instant now
    ) {
        if (tokenId == null || now == null) {
            return false;
        }

        return jpaRepository
                .findById(tokenId.toString())
                .map(entity -> entity.isUsable(now))
                .orElse(false);
    }

    @Override
    public void revokeAllActiveByUserId(
            UUID userId,
            Instant revokedAt
    ) {
        if (userId == null) {
            throw new IllegalArgumentException(
                    "User ID không được để trống."
            );
        }

        if (revokedAt == null) {
            throw new IllegalArgumentException(
                    "Thời điểm thu hồi token không được để trống."
            );
        }

        jpaRepository.revokeAllActiveByUserId(
                userId.toString(),
                revokedAt
        );
    }

    @Override
    public boolean markUsedIfActive(
            UUID tokenId,
            Instant usedAt
    ) {
        if (tokenId == null) {
            throw new IllegalArgumentException("Token ID không được để trống.");
        }
        if (usedAt == null) {
            throw new IllegalArgumentException("Thời điểm sử dụng token không được để trống.");
        }

        int updatedRows = jpaRepository.markUsedIfActive(tokenId.toString(), usedAt);
        return updatedRows == 1;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PasswordResetTokenCleanupBatchResult deleteExpiredOrInactiveBatch(
            Instant cutoff,
            int batchSize
    ) {
        if (cutoff == null) {
            throw new IllegalArgumentException("Cutoff timestamp must not be null.");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Batch size must be greater than 0, given: " + batchSize);
        }

        List<String> eligibleIds = jpaRepository.findExpiredOrInactiveTokenIds(
                cutoff,
                PageRequest.of(0, batchSize)
        );
        if (eligibleIds.isEmpty()) {
            return new PasswordResetTokenCleanupBatchResult(0, 0);
        }

        int deleted = jpaRepository.deleteExpiredOrInactiveByIds(eligibleIds, cutoff);
        return new PasswordResetTokenCleanupBatchResult(eligibleIds.size(), deleted);
    }
}