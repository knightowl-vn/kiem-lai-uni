package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryEpisodeNumberConflictException;
import com.universe.screen.application.exceptions.ScreenEntrySlugAlreadyExistsException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCompatibility;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenSlugGenerator;
import com.universe.screen.domain.ScreenSlugValidator;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
@Transactional
public class CreateScreenEntryUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ClockPort clockPort;

    public CreateScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ClockPort clockPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    public ScreenEntryDTO execute(CreateScreenEntryCommand command) {
        Objects.requireNonNull(command, "CreateScreenEntryCommand cannot be null.");
        Objects.requireNonNull(command.titleId(), "Title ID cannot be null.");

        ScreenTitle title = titleRepository.findByIdForUpdate(command.titleId())
                .orElseThrow(() -> new ScreenTitleNotFoundException(command.titleId()));

        if (title.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException(
                    "Không thể tạo Screen Entry mới cho tựa phim đã lưu trữ (ARCHIVED)."
            );
        }

        if (command.type() == null) {
            throw new IllegalArgumentException("ScreenEntry type is required.");
        }

        ScreenEntryCompatibility.validateCompatibility(title.getStructure(), command.type());

        if (command.type() == ScreenEntryType.EPISODE
                && command.number() != null
                && command.number() > 0
                && entryRepository.existsActiveEpisodeByTitleIdAndNumber(command.titleId(), command.number())) {
            throw new ScreenEntryEpisodeNumberConflictException(command.titleId(), command.number());
        }

        String normalizedSlug;
        if (command.slug() == null || command.slug().isBlank()) {
            normalizedSlug = resolveUniqueAutoSlug(command.titleId(), command.title(), command.number());
        } else {
            normalizedSlug = ScreenSlugValidator.validate(command.slug());
            if (entryRepository.existsByTitleIdAndSlug(command.titleId(), normalizedSlug)) {
                throw new ScreenEntrySlugAlreadyExistsException(normalizedSlug);
            }
        }

        Instant now = clockPort.now();
        UUID entryId = UUID.randomUUID();

        ScreenEntry draft = ScreenEntry.createDraft(
                entryId,
                command.titleId(),
                normalizedSlug,
                command.type(),
                command.number(),
                command.title(),
                command.synopsis(),
                null,
                null,
                command.durationSeconds(),
                now
        );

        ScreenEntry saved = entryRepository.save(draft);

        return toDTO(saved);
    }

    private String resolveUniqueAutoSlug(UUID titleId, String rawTitle, Integer number) {
        String baseSlug = ScreenSlugGenerator.generate(rawTitle);
        if (ScreenSlugGenerator.DEFAULT_FALLBACK_SLUG.equals(baseSlug)) {
            if (number != null && number > 0) {
                baseSlug = "tap-" + number;
            } else {
                baseSlug = "entry";
            }
        }
        String candidate = ScreenSlugValidator.validate(baseSlug);
        if (!entryRepository.existsByTitleIdAndSlug(titleId, candidate)) {
            return candidate;
        }
        int suffix = 2;
        while (suffix <= 1000) {
            String suffixText = "-" + suffix;
            int maxBaseLength = ScreenSlugGenerator.MAX_SLUG_LENGTH - suffixText.length();
            String truncatedBase = baseSlug.length() > maxBaseLength
                    ? baseSlug.substring(0, maxBaseLength).replaceAll("-+$", "")
                    : baseSlug;
            if (truncatedBase.isBlank()) {
                truncatedBase = "entry";
            }
            String nextCandidate = ScreenSlugValidator.validate(truncatedBase + suffixText);
            if (!entryRepository.existsByTitleIdAndSlug(titleId, nextCandidate)) {
                return nextCandidate;
            }
            suffix++;
        }
        throw new ScreenEntrySlugAlreadyExistsException(candidate);
    }

    private static ScreenEntryDTO toDTO(ScreenEntry entry) {
        return ScreenEntryDTO.from(entry);
    }
}
