package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.domain.MediaWorkerNode;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class MediaWorkerNodePersistenceAdapter implements MediaWorkerNodeRepositoryPort {

    private final SpringDataMediaWorkerNodeJpaRepository repository;

    public MediaWorkerNodePersistenceAdapter(SpringDataMediaWorkerNodeJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
    }

    @Override
    @Transactional
    public MediaWorkerNode upsert(MediaWorkerNode node) {
        Objects.requireNonNull(node, "node cannot be null.");
        repository.upsertHeartbeatRow(
                node.workerId(),
                node.displayName(),
                node.runtimeRole(),
                node.softwareVersion(),
                node.protocolVersion(),
                node.storageRootId(),
                node.acceptingUploads(),
                node.activeSourceTransfers(),
                node.activeSourceValidations(),
                node.activePackagingJobs(),
                node.maxPackagingConcurrency(),
                node.sourceFreeBytes(),
                node.sourceTotalBytes(),
                node.scratchFreeBytes(),
                node.scratchTotalBytes(),
                node.checkpointUsedBytes(),
                node.checkpointCount(),
                node.r2HealthState(),
                node.r2HealthReason(),
                node.r2HealthObservedAt(),
                node.dbHealthState(),
                node.ffmpegReady(),
                node.uploadListenerReady(),
                node.capabilitiesJson(),
                node.lastHeartbeatAt(),
                node.startedAt(),
                node.updatedAt()
        );
        return node;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<MediaWorkerNode> findByWorkerId(String workerId) {
        if (workerId == null || workerId.isBlank()) return Optional.empty();
        return repository.findById(workerId.trim()).map(this::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MediaWorkerNode> findAllOrderedByHeartbeatDesc() {
        return repository.findAllByOrderByLastHeartbeatAtDesc().stream().map(this::toDomain).toList();
    }

    private MediaWorkerNode toDomain(MediaWorkerNodeJpaEntity e) {
        return new MediaWorkerNode(
                e.getWorkerId(),
                e.getDisplayName(),
                e.getRuntimeRole(),
                e.getSoftwareVersion(),
                e.getProtocolVersion(),
                e.getStorageRootId(),
                e.isAcceptingUploads(),
                e.getActiveSourceTransfers(),
                e.getActiveSourceValidations(),
                e.getActivePackagingJobs(),
                e.getMaxPackagingConcurrency(),
                e.getSourceFreeBytes(),
                e.getSourceTotalBytes(),
                e.getScratchFreeBytes(),
                e.getScratchTotalBytes(),
                e.getCheckpointUsedBytes(),
                e.getCheckpointCount(),
                e.getR2HealthState(),
                e.getR2HealthReason(),
                e.getR2HealthObservedAt(),
                e.getDbHealthState(),
                e.isFfmpegReady(),
                e.isUploadListenerReady(),
                e.getCapabilitiesJson(),
                e.getLastHeartbeatAt(),
                e.getStartedAt(),
                e.getUpdatedAt()
        );
    }
}
