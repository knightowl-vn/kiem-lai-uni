package com.universe.screen.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain entity representing an independent WebVTT soft subtitle attached to a {@link ScreenEntry}.
 * References Media strictly via scalar {@code subtitleMediaAssetId}.
 */
public final class ScreenEntrySubtitle {

    public static final String FORMAT_WEBVTT = "WEBVTT";

    private final UUID id;
    private final UUID screenEntryId;
    private UUID subtitleMediaAssetId;
    private final String languageCode;
    private String displayLabel;
    private final String format;
    private ScreenTrackAccessMode accessMode;
    private ScreenTrackPublicationStatus publicationStatus;
    private boolean isDefault;
    private int displayOrder;
    private final Instant createdAt;
    private Instant updatedAt;

    private ScreenEntrySubtitle(
            UUID id,
            UUID screenEntryId,
            UUID subtitleMediaAssetId,
            String languageCode,
            String displayLabel,
            String format,
            ScreenTrackAccessMode accessMode,
            ScreenTrackPublicationStatus publicationStatus,
            boolean isDefault,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = Objects.requireNonNull(id, "id cannot be null.");
        this.screenEntryId = Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        this.subtitleMediaAssetId = Objects.requireNonNull(subtitleMediaAssetId, "subtitleMediaAssetId cannot be null.");
        this.languageCode = ScreenEntryAudioTrack.normalizeLanguageCode(languageCode);
        this.displayLabel = ScreenEntryAudioTrack.normalizeDisplayLabel(displayLabel);
        if (!FORMAT_WEBVTT.equals(format)) {
            throw new IllegalArgumentException("Subtitle format must be WEBVTT, got: " + format);
        }
        this.format = format;
        this.accessMode = Objects.requireNonNull(accessMode, "accessMode cannot be null.");
        this.publicationStatus = Objects.requireNonNull(publicationStatus, "publicationStatus cannot be null.");
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
    }

    public static ScreenEntrySubtitle createDraft(
            UUID id,
            UUID screenEntryId,
            UUID subtitleMediaAssetId,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        return new ScreenEntrySubtitle(
                id,
                screenEntryId,
                subtitleMediaAssetId,
                languageCode,
                displayLabel,
                FORMAT_WEBVTT,
                accessMode != null ? accessMode : ScreenTrackAccessMode.PUBLIC,
                ScreenTrackPublicationStatus.DRAFT,
                isDefault,
                displayOrder,
                now,
                now
        );
    }

    public static ScreenEntrySubtitle rehydrate(
            UUID id,
            UUID screenEntryId,
            UUID subtitleMediaAssetId,
            String languageCode,
            String displayLabel,
            String format,
            ScreenTrackAccessMode accessMode,
            ScreenTrackPublicationStatus publicationStatus,
            boolean isDefault,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        return new ScreenEntrySubtitle(
                id,
                screenEntryId,
                subtitleMediaAssetId,
                languageCode,
                displayLabel,
                format,
                accessMode,
                publicationStatus,
                isDefault,
                displayOrder,
                createdAt,
                updatedAt
        );
    }

    public void publish(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (publicationStatus == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Archived subtitle cannot be directly published.");
        }
        this.publicationStatus = ScreenTrackPublicationStatus.PUBLISHED;
        touch(now);
    }

    public void archive(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        this.publicationStatus = ScreenTrackPublicationStatus.ARCHIVED;
        this.isDefault = false;
        touch(now);
    }

    public void replaceMediaAsset(UUID newSubtitleMediaAssetId, Instant now) {
        Objects.requireNonNull(newSubtitleMediaAssetId, "newSubtitleMediaAssetId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (publicationStatus == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Archived subtitle track cannot replace its media asset.");
        }
        this.subtitleMediaAssetId = newSubtitleMediaAssetId;
        touch(now);
    }

    public void updatePresentation(String displayLabel, boolean isDefault, int displayOrder, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (publicationStatus == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Archived subtitle track cannot be updated.");
        }
        if (this.accessMode == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE subtitle track cannot be marked as public default.");
        }
        this.displayLabel = ScreenEntryAudioTrack.normalizeDisplayLabel(displayLabel);
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        touch(now);
    }

    public void changeAccessMode(ScreenTrackAccessMode nextMode, Instant now) {
        Objects.requireNonNull(nextMode, "nextMode cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        this.accessMode = nextMode;
        if (nextMode == ScreenTrackAccessMode.PRIVATE) {
            this.isDefault = false;
        }
        touch(now);
    }

    public boolean isPubliclyAvailable(ScreenTitle title, ScreenEntry entry) {
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(entry, "entry cannot be null.");
        return title.getStatus() == ScreenPublicationStatus.PUBLISHED
                && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                && this.publicationStatus == ScreenTrackPublicationStatus.PUBLISHED
                && this.accessMode == ScreenTrackAccessMode.PUBLIC;
    }

    private void touch(Instant now) {
        if (now.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("Timestamp precedes subtitle createdAt.");
        }
        this.updatedAt = now.isAfter(this.updatedAt) ? now : this.updatedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getScreenEntryId() {
        return screenEntryId;
    }

    public UUID getSubtitleMediaAssetId() {
        return subtitleMediaAssetId;
    }

    public String getLanguageCode() {
        return languageCode;
    }

    public String getDisplayLabel() {
        return displayLabel;
    }

    public String getFormat() {
        return format;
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

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
