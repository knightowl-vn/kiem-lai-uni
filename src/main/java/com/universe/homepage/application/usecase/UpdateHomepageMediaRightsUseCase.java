package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Updates explicit public usage-rights clearance for a Media asset/version used by Homepage (INT-F02 / INT-F03).
 *
 * <p>Invariants:
 * <ul>
 *   <li>Conservative fail-closed version binding: {@link HomepageRightsStatus#PUBLIC_RIGHTS_APPROVED} requires an
 *       explicit {@code mediaVersionId}; newer versions never auto-inherit rights from older versions.</li>
 *   <li>Deterministic Global Lock Order: locks {@code media_assets} FIRST via {@link HomepageMediaGatewayPort}
 *       before updating rights so concurrent publish vs. revocation serializes cleanly without deadlock.</li>
 *   <li>Commit-only revocation invalidation: clears BOTH active cache AND {@code lastKnownGood} on
 *       {@code AFTER_COMMIT} when rights are revoked or downgraded away from {@code PUBLIC_RIGHTS_APPROVED}.</li>
 * </ul>
 */
@Service
public class UpdateHomepageMediaRightsUseCase {

    private final HomepageMediaRightsRepositoryPort rightsRepository;
    private final PublicHomepageSnapshotCachePort cachePort;
    private final HomepageMediaGatewayPort mediaGateway;
    private final ClockPort clock;

    @Autowired
    public UpdateHomepageMediaRightsUseCase(
            HomepageMediaRightsRepositoryPort rightsRepository,
            PublicHomepageSnapshotCachePort cachePort,
            HomepageMediaGatewayPort mediaGateway,
            ClockPort clock
    ) {
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
        this.cachePort = Objects.requireNonNull(cachePort, "cachePort must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public void execute(UpdateHomepageMediaRightsCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.mediaAssetId(), "mediaAssetId must not be null");
        Objects.requireNonNull(command.rightsStatus(), "rightsStatus must not be null");

        if (command.rightsStatus() == HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED && command.mediaVersionId() == null) {
            throw new IllegalArgumentException(
                    "Phê duyệt bản quyền công khai bắt buộc phải gắn với mã phiên bản media cụ thể (mediaVersionId)."
            );
        }

        // Global Lock Order (INT-F03 / INT-F09): acquire FOR UPDATE on media_assets FIRST to serialize with Publish
        // and validate authoritative asset/version ownership before persisting any rights decision.
        if (command.mediaVersionId() != null) {
            HomepageAssetVersionKey key = HomepageAssetVersionKey.of(command.mediaAssetId(), command.mediaVersionId());
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockedPinned =
                    mediaGateway.lockAndInspectPinnedKeysInOrder(List.of(key));
            HomepageMediaAssetInfo info = lockedPinned == null ? null : lockedPinned.get(key);
            if (info == null || !command.mediaAssetId().equals(info.assetId())) {
                throw new IllegalArgumentException(
                        "Không tìm thấy tài sản media (" + command.mediaAssetId() + ") để cập nhật bản quyền."
                );
            }
            if (!info.pinnedVersionExists() || !command.mediaVersionId().equals(info.currentVersionId())) {
                throw new IllegalArgumentException(
                        "Phiên bản media (" + command.mediaVersionId()
                                + ") không tồn tại hoặc không thuộc tài sản (" + command.mediaAssetId() + ")."
                );
            }
            if (command.rightsStatus() == HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
                    && rightsRepository.findRightsByAssetId(command.mediaAssetId()) == HomepageRightsStatus.REVOKED) {
                throw new IllegalStateException(
                        "Tài sản media (" + command.mediaAssetId()
                                + ") đang bị thu hồi bản quyền toàn cục (REVOKED); không thể phê duyệt phiên bản riêng lẻ."
                );
            }

            rightsRepository.upsertVersionRights(
                    command.mediaAssetId(),
                    command.mediaVersionId(),
                    command.rightsStatus(),
                    command.rightsNote(),
                    clock.now(),
                    command.actorUserId()
            );
        } else {
            Map<UUID, HomepageMediaAssetInfo> lockedAssets =
                    mediaGateway.lockAndInspectAssetsInOrder(List.of(command.mediaAssetId()));
            HomepageMediaAssetInfo info = lockedAssets == null ? null : lockedAssets.get(command.mediaAssetId());
            if (info == null || !command.mediaAssetId().equals(info.assetId())) {
                throw new IllegalArgumentException(
                        "Không tìm thấy tài sản media (" + command.mediaAssetId() + ") để cập nhật bản quyền."
                );
            }

            rightsRepository.upsertRights(
                    command.mediaAssetId(),
                    command.rightsStatus(),
                    command.rightsNote(),
                    clock.now(),
                    command.actorUserId()
            );
        }

        if (command.rightsStatus() != HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED) {
            Runnable revokeCache = cachePort::invalidateIncludingLastKnownGood;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        revokeCache.run();
                    }
                });
            } else {
                revokeCache.run();
            }
        }
    }
}
