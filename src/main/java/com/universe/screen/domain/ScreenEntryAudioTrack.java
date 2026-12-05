package com.universe.screen.domain;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure domain entity representing one independent audio rendition attached to a {@link ScreenEntry}.
 * References the underlying Media asset exclusively via scalar {@code audioMediaAssetId}.
 */
public final class ScreenEntryAudioTrack {

    private static final Pattern BCP47_SIMPLE = Pattern.compile("^[a-z]{2,3}(-[a-z0-9]{2,8})*$");

    private final UUID id;
    private final UUID screenEntryId;
    private final UUID audioMediaAssetId;
    private final ScreenTrackKind trackKind;
    private final String languageCode;
    private String displayLabel;
    private ScreenTrackAccessMode accessMode;
    private ScreenTrackPublicationStatus publicationStatus;
    private boolean isDefault;
    private int displayOrder;
    private long revocationEpoch;
    private final Instant createdAt;
    private Instant updatedAt;

    private ScreenEntryAudioTrack(
            UUID id,
            UUID screenEntryId,
            UUID audioMediaAssetId,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            ScreenTrackPublicationStatus publicationStatus,
            boolean isDefault,
            int displayOrder,
            long revocationEpoch,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = Objects.requireNonNull(id, "id cannot be null.");
        this.screenEntryId = Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        this.audioMediaAssetId = Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        this.trackKind = Objects.requireNonNull(trackKind, "trackKind cannot be null.");
        this.languageCode = normalizeLanguageCode(languageCode);
        this.displayLabel = normalizeDisplayLabel(displayLabel);
        this.accessMode = Objects.requireNonNull(accessMode, "accessMode cannot be null.");
        this.publicationStatus = Objects.requireNonNull(publicationStatus, "publicationStatus cannot be null.");
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        if (revocationEpoch < 1) {
            throw new IllegalArgumentException("revocationEpoch must be >= 1, got: " + revocationEpoch);
        }
        this.revocationEpoch = revocationEpoch;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
    }

    public static ScreenEntryAudioTrack createDraft(
            UUID id,
            UUID screenEntryId,
            UUID audioMediaAssetId,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        ScreenTrackAccessMode resolvedMode = accessMode != null
                ? accessMode
                : ScreenTrackAccessMode.defaultForKind(trackKind);
        return new ScreenEntryAudioTrack(
                id,
                screenEntryId,
                audioMediaAssetId,
                trackKind,
                languageCode,
                displayLabel,
                resolvedMode,
                ScreenTrackPublicationStatus.DRAFT,
                isDefault,
                displayOrder,
                1L,
                now,
                now
        );
    }

    public static ScreenEntryAudioTrack rehydrate(
            UUID id,
            UUID screenEntryId,
            UUID audioMediaAssetId,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            ScreenTrackPublicationStatus publicationStatus,
            boolean isDefault,
            int displayOrder,
            long revocationEpoch,
            Instant createdAt,
            Instant updatedAt
    ) {
        return new ScreenEntryAudioTrack(
                id,
                screenEntryId,
                audioMediaAssetId,
                trackKind,
                languageCode,
                displayLabel,
                accessMode,
                publicationStatus,
                isDefault,
                displayOrder,
                revocationEpoch,
                createdAt,
                updatedAt
        );
    }

    public void publish(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (publicationStatus == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Archived track cannot be directly published without recreation.");
        }
        this.publicationStatus = ScreenTrackPublicationStatus.PUBLISHED;
        touch(now);
    }

    public void archive(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.publicationStatus == ScreenTrackPublicationStatus.ARCHIVED) {
            return;
        }
        this.publicationStatus = ScreenTrackPublicationStatus.ARCHIVED;
        this.isDefault = false;
        this.revocationEpoch++;
        touch(now);
    }

    public void changeAccessMode(ScreenTrackAccessMode nextMode, Instant now) {
        Objects.requireNonNull(nextMode, "nextMode cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.accessMode == nextMode) {
            return;
        }
        if (this.accessMode == ScreenTrackAccessMode.PUBLIC && nextMode == ScreenTrackAccessMode.PRIVATE) {
            this.isDefault = false;
            this.revocationEpoch++;
        }
        this.accessMode = nextMode;
        touch(now);
    }

    public void updatePresentation(String displayLabel, boolean isDefault, int displayOrder, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        this.displayLabel = normalizeDisplayLabel(displayLabel);
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        touch(now);
    }

    public void bumpRevocationEpoch(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        this.revocationEpoch++;
        touch(now);
    }

    public boolean isPubliclyPlayable(ScreenTitle title, ScreenEntry entry) {
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(entry, "entry cannot be null.");
        return title.getStatus() == ScreenPublicationStatus.PUBLISHED
                && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                && this.publicationStatus == ScreenTrackPublicationStatus.PUBLISHED
                && this.accessMode == ScreenTrackAccessMode.PUBLIC;
    }

    public boolean isPublishEligible(ScreenTitle title, ScreenEntry entry) {
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(entry, "entry cannot be null.");
        return title.getStatus() == ScreenPublicationStatus.PUBLISHED
                && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                && this.publicationStatus == ScreenTrackPublicationStatus.PUBLISHED;
    }

    private void touch(Instant now) {
        if (now.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("Timestamp precedes track createdAt.");
        }
        this.updatedAt = now.isAfter(this.updatedAt) ? now : this.updatedAt;
    }

    static String normalizeLanguageCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Track languageCode cannot be blank.");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 16 || !BCP47_SIMPLE.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid track languageCode: " + raw);
        }
        return normalized;
    }

    static String normalizeDisplayLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Track displayLabel cannot be blank.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 100) {
            throw new IllegalArgumentException("Track displayLabel exceeds 100 characters.");
        }
        return trimmed;
    }

    public UUID getId() {
        return id;
    }

    public UUID getScreenEntryId() {
        return screenEntryId;
    }

    public UUID getAudioMediaAssetId() {
        return audioMediaAssetId;
    }

    public ScreenTrackKind getTrackKind() {
        return trackKind;
    }

    public String getLanguageCode() {
        return languageCode;
    }

    public String getDisplayLabel() {
        return displayLabel;
    }

    public ScreenTrackAccessMode getAccessMode() {
        return accessMode;
    }

    public ScreenTrackPublicationStatus getPublicationStatus() {
        return publicationStatus;
    }

    public boolean isDefault() {
        return isDefault;
    }

    public int getDisplayOrder() {
        return displayOrder;
    }

    public long getRevocationEpoch() {
        return revocationEpoch;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
