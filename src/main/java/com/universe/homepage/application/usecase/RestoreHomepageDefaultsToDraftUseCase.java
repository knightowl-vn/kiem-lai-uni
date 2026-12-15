package com.universe.homepage.application.usecase;

import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Restores exact locked HOME04 defaults into the working {@code DRAFT} without altering the published revision.
 */
@Service
public class RestoreHomepageDefaultsToDraftUseCase {

    private final HomepageConfigurationRepositoryPort repository;
    private final IdGeneratorPort idGenerator;
    private final ClockPort clock;

    public RestoreHomepageDefaultsToDraftUseCase(
            HomepageConfigurationRepositoryPort repository,
            IdGeneratorPort idGenerator,
            ClockPort clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public HomepageConfigState execute(long expectedStateVersion, UUID actorUserId) {
        HomepageConfigState existingState = repository.findStateForUpdate().orElse(null);
        long currentVersion = existingState != null ? existingState.version() : 0L;
        if (currentVersion != expectedStateVersion) {
            throw new HomepageOptimisticLockException(
                    "Cấu hình trang chủ đã được quản trị viên khác cập nhật. Vui lòng tải lại trước khi khôi phục mặc định."
            );
        }

        Instant now = clock.now();
        HomepageConfigurationPayload defaults = HomepageDefaultsFactory.defaultPayload();
        UUID draftRevisionId = (existingState != null && existingState.draftRevisionId() != null)
                ? existingState.draftRevisionId()
                : idGenerator.generate();

        HomepageRevision draft = new HomepageRevision(
                draftRevisionId,
                0,
                HomepageRevisionStatus.DRAFT,
                defaults,
                "Khôi phục bố cục và nội dung mặc định vào bản nháp",
                null,
                now,
                actorUserId,
                null,
                null
        );
        repository.saveRevision(draft);
        repository.replaceRevisionAssetRefs(draftRevisionId, List.of());

        HomepageConfigState nextState = new HomepageConfigState(
                HomepageConfigState.DEFAULT_KEY,
                existingState != null ? existingState.publishedRevisionId() : null,
                draftRevisionId,
                currentVersion,
                now,
                actorUserId
        );
        return repository.saveState(nextState);
    }
}
