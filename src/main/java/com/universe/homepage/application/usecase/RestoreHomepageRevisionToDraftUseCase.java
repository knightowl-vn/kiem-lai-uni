package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepageRevisionNotFoundException;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Restores a historical Homepage revision into the active working {@code DRAFT}.
 *
 * <p>ADM-F05 invariants:
 * <ul>
 *   <li>Strictly preserves every historical pinned {@code (mediaAssetId, mediaVersionId)} identity verbatim
 *       without substituting the asset's newer current version.</li>
 *   <li>Never publishes directly: preserves the currently published revision until explicit Admin Publish.</li>
 * </ul>
 */
@Service
public class RestoreHomepageRevisionToDraftUseCase {

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final IdGeneratorPort idGenerator;
    private final ClockPort clock;

    public RestoreHomepageRevisionToDraftUseCase(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            IdGeneratorPort idGenerator,
            ClockPort clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public HomepageConfigState execute(RestoreHomepageRevisionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.sourceRevisionId(), "sourceRevisionId must not be null");

        HomepageRevision sourceRev = repository.findRevisionById(command.sourceRevisionId())
                .orElseThrow(() -> new HomepageRevisionNotFoundException(command.sourceRevisionId()));

        // Preserve exact historical payload (including every historical pinned mediaVersionId)
        HomepageConfigurationPayload historicalPayload = sourceRev.payload();
        List<HomepageAssetVersionRef> historicalRefs = historicalPayload.extractAssetVersionRefs();

        // Global Lock Order: lock referenced MediaAssets in ascending UUID order FIRST
        mediaGateway.lockAndInspectPinnedRefsInOrder(historicalRefs);

        // Lock singleton homepage_config_state SECOND
        HomepageConfigState existingState = repository.findStateForUpdate().orElse(null);
        long currentVersion = existingState != null ? existingState.version() : 0L;
        if (currentVersion != command.expectedStateVersion()) {
            throw new HomepageOptimisticLockException(
                    "Cấu hình trang chủ đã được quản trị viên khác cập nhật. Vui lòng tải lại trước khi khôi phục."
            );
        }

        Instant now = clock.now();
        UUID draftRevisionId = (existingState != null && existingState.draftRevisionId() != null)
                ? existingState.draftRevisionId()
                : idGenerator.generate();

        HomepageRevision draft = new HomepageRevision(
                draftRevisionId,
                0,
                HomepageRevisionStatus.DRAFT,
                historicalPayload,
                "Khôi phục vào bản nháp từ phiên bản #" + sourceRev.revisionNumber(),
                sourceRev.id(),
                now,
                command.actorUserId(),
                null,
                null
        );
        repository.saveRevision(draft);
        repository.replaceRevisionAssetRefs(draftRevisionId, historicalRefs);

        HomepageConfigState nextState = new HomepageConfigState(
                HomepageConfigState.DEFAULT_KEY,
                existingState != null ? existingState.publishedRevisionId() : null,
                draftRevisionId,
                currentVersion,
                now,
                command.actorUserId()
        );
        return repository.saveState(nextState);
    }
}
