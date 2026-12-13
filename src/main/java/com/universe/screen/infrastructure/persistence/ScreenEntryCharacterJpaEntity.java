package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * JPA entity mapping {@code screen_entry_characters}.
 *
 * <p>Stores only scalar UUIDs ({@code screen_entry_id} and {@code wiki_article_id}) with
 * zero cross-context JPA relationships and zero duplicated Wiki metadata.
 */
@Entity
@Table(
        name = "screen_entry_characters",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uq_screen_entry_characters_entry_wiki",
                        columnNames = {"screen_entry_id", "wiki_article_id"}
                )
        },
        indexes = {
                @Index(
                        name = "idx_screen_entry_characters_entry_order",
                        columnList = "screen_entry_id, display_order, id"
                )
        }
)
public class ScreenEntryCharacterJpaEntity {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "screen_entry_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String screenEntryId;

    @Column(name = "wiki_article_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String wikiArticleId;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ScreenEntryCharacterJpaEntity() {
    }

    public ScreenEntryCharacterJpaEntity(
            String id,
            String screenEntryId,
            String wikiArticleId,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.screenEntryId = screenEntryId;
        this.wikiArticleId = wikiArticleId;
        this.displayOrder = displayOrder;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public String getId() {
        return id;
    }

    public String getScreenEntryId() {
        return screenEntryId;
    }

    public String getWikiArticleId() {
        return wikiArticleId;
    }

    public int getDisplayOrder() {
        return displayOrder;
    }

    public void setDisplayOrder(int displayOrder) {
        this.displayOrder = displayOrder;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
