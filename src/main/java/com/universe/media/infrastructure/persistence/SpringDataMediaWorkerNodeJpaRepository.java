package com.universe.media.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface SpringDataMediaWorkerNodeJpaRepository
        extends JpaRepository<MediaWorkerNodeJpaEntity, String> {

    List<MediaWorkerNodeJpaEntity> findAllByOrderByLastHeartbeatAtDesc();

    @Modifying
    @Query(value = """
            INSERT INTO media_worker_nodes (
                worker_id, display_name, runtime_role, software_version, protocol_version,
                storage_root_id, accepting_uploads, active_source_transfers, active_source_validations,
                active_packaging_jobs, max_packaging_concurrency, source_free_bytes, source_total_bytes,
                scratch_free_bytes, scratch_total_bytes, checkpoint_used_bytes, checkpoint_count,
                r2_health_state, r2_health_reason, r2_health_observed_at, db_health_state,
                ffmpeg_ready, upload_listener_ready, capabilities_json, last_heartbeat_at, started_at, updated_at
            ) VALUES (
                :workerId, :displayName, :runtimeRole, :softwareVersion, :protocolVersion,
                :storageRootId, :acceptingUploads, :activeSourceTransfers, :activeSourceValidations,
                :activePackagingJobs, :maxPackagingConcurrency, :sourceFreeBytes, :sourceTotalBytes,
                :scratchFreeBytes, :scratchTotalBytes, :checkpointUsedBytes, :checkpointCount,
                :r2HealthState, :r2HealthReason, :r2HealthObservedAt, :dbHealthState,
                :ffmpegReady, :uploadListenerReady, :capabilitiesJson, :lastHeartbeatAt, :startedAt, :updatedAt
            )
            ON DUPLICATE KEY UPDATE
                display_name = VALUES(display_name),
                runtime_role = VALUES(runtime_role),
                software_version = VALUES(software_version),
                protocol_version = VALUES(protocol_version),
                storage_root_id = VALUES(storage_root_id),
                accepting_uploads = VALUES(accepting_uploads),
                active_source_transfers = VALUES(active_source_transfers),
                active_source_validations = VALUES(active_source_validations),
                active_packaging_jobs = VALUES(active_packaging_jobs),
                max_packaging_concurrency = VALUES(max_packaging_concurrency),
                source_free_bytes = VALUES(source_free_bytes),
                source_total_bytes = VALUES(source_total_bytes),
                scratch_free_bytes = VALUES(scratch_free_bytes),
                scratch_total_bytes = VALUES(scratch_total_bytes),
                checkpoint_used_bytes = VALUES(checkpoint_used_bytes),
                checkpoint_count = VALUES(checkpoint_count),
                r2_health_state = VALUES(r2_health_state),
                r2_health_reason = VALUES(r2_health_reason),
                r2_health_observed_at = VALUES(r2_health_observed_at),
                db_health_state = VALUES(db_health_state),
                ffmpeg_ready = VALUES(ffmpeg_ready),
                upload_listener_ready = VALUES(upload_listener_ready),
                capabilities_json = VALUES(capabilities_json),
                last_heartbeat_at = VALUES(last_heartbeat_at),
                started_at = COALESCE(started_at, VALUES(started_at)),
                updated_at = VALUES(updated_at)
            """, nativeQuery = true)
    int upsertHeartbeatRow(
            @Param("workerId") String workerId,
            @Param("displayName") String displayName,
            @Param("runtimeRole") String runtimeRole,
            @Param("softwareVersion") String softwareVersion,
            @Param("protocolVersion") int protocolVersion,
            @Param("storageRootId") String storageRootId,
            @Param("acceptingUploads") boolean acceptingUploads,
            @Param("activeSourceTransfers") int activeSourceTransfers,
            @Param("activeSourceValidations") int activeSourceValidations,
            @Param("activePackagingJobs") int activePackagingJobs,
            @Param("maxPackagingConcurrency") int maxPackagingConcurrency,
            @Param("sourceFreeBytes") Long sourceFreeBytes,
            @Param("sourceTotalBytes") Long sourceTotalBytes,
            @Param("scratchFreeBytes") Long scratchFreeBytes,
            @Param("scratchTotalBytes") Long scratchTotalBytes,
            @Param("checkpointUsedBytes") Long checkpointUsedBytes,
            @Param("checkpointCount") int checkpointCount,
            @Param("r2HealthState") String r2HealthState,
            @Param("r2HealthReason") String r2HealthReason,
            @Param("r2HealthObservedAt") Instant r2HealthObservedAt,
            @Param("dbHealthState") String dbHealthState,
            @Param("ffmpegReady") boolean ffmpegReady,
            @Param("uploadListenerReady") boolean uploadListenerReady,
            @Param("capabilitiesJson") String capabilitiesJson,
            @Param("lastHeartbeatAt") Instant lastHeartbeatAt,
            @Param("startedAt") Instant startedAt,
            @Param("updatedAt") Instant updatedAt
    );
}
