package com.universe.identity.infrastructure.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpringDataPasswordResetTokenJpaRepository
        extends JpaRepository<PasswordResetTokenJpaEntity, String> {

    /**
     * Tìm token theo token hash.
     *
     * Method này chưa kiểm tra:
     * - usedAt
     * - revokedAt
     * - expiresAt
     */
    Optional<PasswordResetTokenJpaEntity> findByTokenHash(
            String tokenHash
    );

    /**
     * Tìm token chưa được sử dụng và chưa bị thu hồi.
     *
     * Thời hạn expiresAt vẫn nên được kiểm tra thêm
     * trong adapter hoặc application service.
     */
    Optional<PasswordResetTokenJpaEntity>
    findByTokenHashAndUsedAtIsNullAndRevokedAtIsNull(
            String tokenHash
    );

    /**
     * Lấy lịch sử token của một user,
     * mới nhất đứng trước.
     */
    List<PasswordResetTokenJpaEntity>
    findAllByUserIdOrderByCreatedAtDesc(
            String userId
    );

    /**
     * Lấy toàn bộ token chưa dùng và chưa bị thu hồi
     * của một user.
     */
    List<PasswordResetTokenJpaEntity>
    findAllByUserIdAndUsedAtIsNullAndRevokedAtIsNull(
            String userId
    );

    /**
     * Thu hồi toàn bộ token còn hiệu lực của một user.
     *
     * Chỉ thu hồi token:
     * - chưa sử dụng;
     * - chưa bị thu hồi;
     * - chưa hết hạn tại thời điểm revokedAt.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update PasswordResetTokenJpaEntity token
               set token.revokedAt = :revokedAt
             where token.userId = :userId
               and token.usedAt is null
               and token.revokedAt is null
               and token.expiresAt > :revokedAt
            """)
    int revokeAllActiveByUserId(
            @Param("userId") String userId,
            @Param("revokedAt") Instant revokedAt
    );

    /**
     * Atomically consumes an active reset token under row-level locking so concurrent
     * submissions using the same token can succeed at most once.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update PasswordResetTokenJpaEntity token
               set token.usedAt = :usedAt,
                   token.persistenceVersion = token.persistenceVersion + 1
             where token.id = :tokenId
               and token.usedAt is null
               and token.revokedAt is null
               and token.expiresAt > :usedAt
            """)
    int markUsedIfActive(
            @Param("tokenId") String tokenId,
            @Param("usedAt") Instant usedAt
    );

    /**
     * Selects a bounded batch of expired, used, or revoked token IDs strictly older than {@code cutoff}.
     * Active usable tokens are never eligible because {@code cutoff < now < expiresAt}.
     */
    @Query("""
            select token.id
              from PasswordResetTokenJpaEntity token
             where token.expiresAt < :cutoff
                or (token.usedAt is not null and token.usedAt < :cutoff)
                or (token.revokedAt is not null and token.revokedAt < :cutoff)
             order by token.createdAt asc, token.id asc
            """)
    List<String> findExpiredOrInactiveTokenIds(
            @Param("cutoff") Instant cutoff,
            Pageable pageable
    );

    /**
     * Set-based deletion of pre-selected token IDs re-asserting the retention cutoff predicate
     * for defense-in-depth concurrency safety.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from PasswordResetTokenJpaEntity token
             where token.id in :ids
               and (
                    token.expiresAt < :cutoff
                 or (token.usedAt is not null and token.usedAt < :cutoff)
                 or (token.revokedAt is not null and token.revokedAt < :cutoff)
               )
            """)
    int deleteExpiredOrInactiveByIds(
            @Param("ids") Collection<String> ids,
            @Param("cutoff") Instant cutoff
    );
}