-- ============================================================================
-- V108: Screen Entry-Character Associations & Durable Character-List Revision
-- Stage K1B (MS08-K1B-SCREEN-CHARACTER-PERSISTENCE01)
-- Forward-only, additive migration safe for existing rows.
-- V1-V107 applied migrations remain unmodified.
-- ============================================================================

-- 1. Durable monotonically increasing character-list revision owned by ScreenEntry.
--    Provides reliable optimistic conflict fencing (including ABA and empty-list transitions)
--    independent of unrelated ScreenEntry metadata/video/track updates.
ALTER TABLE screen_entries
    ADD COLUMN character_revision BIGINT NOT NULL DEFAULT 0 AFTER updated_at,
    ADD CONSTRAINT chk_screen_entries_character_revision
        CHECK (character_revision >= 0);

-- 2. Ordered per-ScreenEntry scalar Wiki character associations.
--    Same-context FK to screen_entries only; no cross-context FK to wiki_articles.
CREATE TABLE screen_entry_characters (
    id CHAR(36) NOT NULL,
    screen_entry_id CHAR(36) NOT NULL,
    wiki_article_id CHAR(36) NOT NULL,
    display_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,

    CONSTRAINT pk_screen_entry_characters
        PRIMARY KEY (id),

    CONSTRAINT fk_screen_entry_characters_entry
        FOREIGN KEY (screen_entry_id)
        REFERENCES screen_entries (id)
        ON UPDATE RESTRICT
        ON DELETE CASCADE,

    CONSTRAINT uq_screen_entry_characters_entry_wiki
        UNIQUE (screen_entry_id, wiki_article_id),

    CONSTRAINT chk_screen_entry_characters_display_order
        CHECK (display_order >= 0),

    CONSTRAINT chk_screen_entry_characters_timestamps
        CHECK (updated_at >= created_at)
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

-- 3. Deterministic ordering index for single-entry and bounded multi-entry reads.
CREATE INDEX idx_screen_entry_characters_entry_order
    ON screen_entry_characters (screen_entry_id, display_order, id);
