package com.universe.media.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.UUID;

/**
 * Raised when an Admin attempts to refresh an upload capability token or mutate another Admin's
 * source intake without explicit authorization override.
 */
public class MediaSourceIntakeActorAccessDeniedException extends BaseApplicationException {

    private final UUID intakeId;
    private final String ownerPrincipal;

    public MediaSourceIntakeActorAccessDeniedException(UUID intakeId, String ownerPrincipal, String message) {
        super("INTAKE_ACTOR_FORBIDDEN", message);
        this.intakeId = intakeId;
        this.ownerPrincipal = ownerPrincipal;
    }

    public UUID getIntakeId() {
        return intakeId;
    }

    public String getOwnerPrincipal() {
        return ownerPrincipal;
    }
}
