package com.universe.interaction.contracts.port;

import com.universe.interaction.contracts.dto.CommentNotificationOriginDTO;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Public Interaction read-only contract resolving comment availability and optional
 * Screen entry origin metadata in batch for notification enrichment.
 */
public interface CommentNotificationOriginContract {

    Map<UUID, CommentNotificationOriginDTO> findNotificationOriginsByCommentIds(Set<UUID> commentIds);
}
