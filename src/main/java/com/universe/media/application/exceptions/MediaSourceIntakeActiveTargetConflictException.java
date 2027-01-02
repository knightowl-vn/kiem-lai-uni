package com.universe.media.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.UUID;

/**
 * Raised when another active source intake already exists for the same consumer target
 * (enforced durably at the database level via {@code uq_media_source_intakes_active_target}).
 */
public class MediaSourceIntakeActiveTargetConflictException extends BaseApplicationException {

    private final UUID consumerTargetId;
    private final UUID existingIntakeId;
    private final String existingActorPrincipal;

    public MediaSourceIntakeActiveTargetConflictException(
            UUID consumerTargetId,
            UUID existingIntakeId,
            String existingActorPrincipal
    ) {
        super(
                "ACTIVE_INTAKE_ALREADY_EXISTS",
                "Tập phim này đang có một phiên tiếp nhận nguồn đang chạy"
                        + (existingActorPrincipal != null && !existingActorPrincipal.isBlank()
                            ? " (do " + existingActorPrincipal + " khởi tạo)"
                            : "")
                        + ". Vui lòng chờ hoàn tất hoặc hủy phiên cũ trước khi tải lên lại."
        );
        this.consumerTargetId = consumerTargetId;
        this.existingIntakeId = existingIntakeId;
        this.existingActorPrincipal = existingActorPrincipal;
    }

    public UUID getConsumerTargetId() {
        return consumerTargetId;
    }

    public UUID getExistingIntakeId() {
        return existingIntakeId;
    }

    public String getExistingActorPrincipal() {
        return existingActorPrincipal;
    }
}
