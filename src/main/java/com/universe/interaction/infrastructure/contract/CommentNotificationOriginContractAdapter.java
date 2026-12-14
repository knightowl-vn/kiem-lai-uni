package com.universe.interaction.infrastructure.contract;

import com.universe.interaction.contracts.dto.CommentNotificationOriginDTO;
import com.universe.interaction.contracts.port.CommentNotificationOriginContract;
import com.universe.interaction.infrastructure.persistence.SpringDataCommentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded batch adapter implementing {@link CommentNotificationOriginContract}
 * using a lightweight scalar projection (zero comment body hydration).
 */
@Service
@Transactional(readOnly = true)
public class CommentNotificationOriginContractAdapter implements CommentNotificationOriginContract {

    private final SpringDataCommentRepository commentRepository;

    public CommentNotificationOriginContractAdapter(SpringDataCommentRepository commentRepository) {
        this.commentRepository = Objects.requireNonNull(commentRepository, "SpringDataCommentRepository cannot be null.");
    }

    @Override
    public Map<UUID, CommentNotificationOriginDTO> findNotificationOriginsByCommentIds(Set<UUID> commentIds) {
        if (commentIds == null || commentIds.isEmpty()) {
            return Map.of();
        }
        Set<String> idStrings = new LinkedHashSet<>();
        for (UUID id : commentIds) {
            if (id != null) {
                idStrings.add(id.toString());
            }
        }
        if (idStrings.isEmpty()) {
            return Map.of();
        }
        List<Object[]> rows = commentRepository.findNotificationOriginRowsByIds(idStrings);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CommentNotificationOriginDTO> result = new HashMap<>();
        for (Object[] row : rows) {
            if (row == null || row.length < 4 || row[0] == null || row[1] == null) {
                continue;
            }
            UUID commentId = UUID.fromString(row[0].toString());
            UUID targetId = UUID.fromString(row[1].toString());
            UUID originEntryId = row[2] != null && !row[2].toString().isBlank()
                    ? UUID.fromString(row[2].toString())
                    : null;
            boolean deleted = row[3] != null && !"ACTIVE".equalsIgnoreCase(row[3].toString());
            result.put(commentId, new CommentNotificationOriginDTO(commentId, targetId, originEntryId, deleted));
        }
        return Collections.unmodifiableMap(result);
    }
}
