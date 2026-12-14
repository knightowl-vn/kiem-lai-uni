package com.universe.screen.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain entity representing an ordered association between a {@link ScreenEntry}
 * and a Wiki character article referenced strictly by its stable scalar {@code wikiArticleId}.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Immutable scalar UUID identity ({@code id});</li>
 *   <li>Immutable scalar owning entry identity ({@code screenEntryId});</li>
 *   <li>Immutable scalar Wiki article identity ({@code wikiArticleId});</li>
 *   <li>Non-negative display order ({@code displayOrder >= 0});</li>
 *   <li>Non-null creation and update timestamps with {@code updatedAt >= createdAt};</li>
 *   <li>Zero mutable Wiki metadata, zero Media references, zero framework dependencies.</li>
 * </ul>
 */
public final class ScreenEntryCharacter {

    private final UUID id;
    private final UUID screenEntryId;
    private final UUID wikiArticleId;
    private int displayOrder;
    private final Instant createdAt;
    private Instant updatedAt;

    private ScreenEntryCharacter(
            UUID id,
            UUID screenEntryId,
            UUID wikiArticleId,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = Objects.requireNonNull(id, "Association ID cannot be null.");
        this.screenEntryId = Objects.requireNonNull(screenEntryId, "ScreenEntry ID cannot be null.");
        this.wikiArticleId = Objects.requireNonNull(wikiArticleId, "Wiki article ID cannot be null.");
        this.displayOrder = validateDisplayOrder(displayOrder);
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
    }

    /**
     * Creates a new entry–character association with caller-supplied authoritative timestamp.
     */
    public static ScreenEntryCharacter create(
            UUID id,
            UUID screenEntryId,
            UUID wikiArticleId,
            int displayOrder,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        return new ScreenEntryCharacter(id, screenEntryId, wikiArticleId, displayOrder, now, now);
    }

    /**
     * Rehydrates an existing persisted entry–character association while validating all invariants.
     */
    public static ScreenEntryCharacter rehydrate(
            UUID id,
            UUID screenEntryId,
            UUID wikiArticleId,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        return new ScreenEntryCharacter(id, screenEntryId, wikiArticleId, displayOrder, createdAt, updatedAt);
    }

    /**
     * Updates the display order while preserving association identity, owner, Wiki ID, and {@code createdAt}.
     *
     * <p>Returns {@code false} without mutating {@code updatedAt} when {@code newDisplayOrder} equals the
     * current {@code displayOrder}. Validates order and timestamp invariants atomically before mutation.
     *
     * @param newDisplayOrder non-negative display order index
     * @param now             authoritative mutation timestamp (must not precede {@code createdAt})
     * @return {@code true} if the display order changed, {@code false} if unchanged
     */
    public boolean reorder(int newDisplayOrder, Instant now) {
        int validatedOrder = validateDisplayOrder(newDisplayOrder);
        Objects.requireNonNull(now, "now cannot be null.");
        if (now.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("Timestamp precedes association createdAt.");
        }
        if (this.displayOrder == validatedOrder) {
            return false;
        }
        this.displayOrder = validatedOrder;
        this.updatedAt = now.isAfter(this.updatedAt) ? now : this.updatedAt;
        return true;
    }

    private static int validateDisplayOrder(int order) {
        if (order < 0) {
            throw new IllegalArgumentException("Display order cannot be negative: " + order);
        }
        return order;
    }

    public UUID getId() {
        return id;
    }

    public UUID getScreenEntryId() {
        return screenEntryId;
    }

    public UUID getWikiArticleId() {
        return wikiArticleId;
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ScreenEntryCharacter that = (ScreenEntryCharacter) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public String toString() {
        return "ScreenEntryCharacter{" +
                "id=" + id +
                ", screenEntryId=" + screenEntryId +
                ", wikiArticleId=" + wikiArticleId +
                ", displayOrder=" + displayOrder +
                ", createdAt=" + createdAt +
                ", updatedAt=" + updatedAt +
                '}';
    }
}
