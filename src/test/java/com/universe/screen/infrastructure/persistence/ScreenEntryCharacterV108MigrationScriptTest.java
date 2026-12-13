package com.universe.screen.infrastructure.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("V108 Screen Entry Character Migration Script Contract Tests")
class ScreenEntryCharacterV108MigrationScriptTest {

    @Test
    @DisplayName("V108 defines character_revision on screen_entries and screen_entry_characters with approved constraints and zero cross-context FK")
    void shouldSatisfyApprovedV108SchemaContract() throws Exception {
        ClassPathResource resource = new ClassPathResource("db/migration/V108__create_screen_entry_characters.sql");
        assertThat(resource.exists()).isTrue();

        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        // Durable revision on screen_entries
        assertThat(sql).contains("ALTER TABLE screen_entries");
        assertThat(sql).contains("ADD COLUMN character_revision BIGINT NOT NULL DEFAULT 0");
        assertThat(sql).contains("chk_screen_entries_character_revision");

        // Association table & constraints
        assertThat(sql).contains("CREATE TABLE screen_entry_characters");
        assertThat(sql).contains("id CHAR(36) NOT NULL");
        assertThat(sql).contains("screen_entry_id CHAR(36) NOT NULL");
        assertThat(sql).contains("wiki_article_id CHAR(36) NOT NULL");
        assertThat(sql).contains("display_order INT NOT NULL DEFAULT 0");
        assertThat(sql).contains("created_at DATETIME(6) NOT NULL");
        assertThat(sql).contains("updated_at DATETIME(6) NOT NULL");
        assertThat(sql).contains("pk_screen_entry_characters");
        assertThat(sql).contains("fk_screen_entry_characters_entry");
        assertThat(sql).contains("REFERENCES screen_entries (id)");
        assertThat(sql).contains("ON UPDATE RESTRICT");
        assertThat(sql).contains("ON DELETE CASCADE");
        assertThat(sql).contains("uq_screen_entry_characters_entry_wiki");
        assertThat(sql).contains("UNIQUE (screen_entry_id, wiki_article_id)");
        assertThat(sql).contains("chk_screen_entry_characters_display_order");
        assertThat(sql).contains("chk_screen_entry_characters_timestamps");
        assertThat(sql).contains("ENGINE = InnoDB");
        assertThat(sql).contains("DEFAULT CHARACTER SET = utf8mb4");
        assertThat(sql).contains("COLLATE = utf8mb4_unicode_ci");

        // Approved ordering index only (no speculative wiki_article_id-only index)
        assertThat(sql).contains("CREATE INDEX idx_screen_entry_characters_entry_order");
        assertThat(sql).contains("ON screen_entry_characters (screen_entry_id, display_order, id)");

        // Strict non-goals: zero cross-context FK to wiki_articles, zero global unique on wiki_article_id
        assertThat(sql).doesNotContainIgnoringCase("REFERENCES wiki_articles");
        assertThat(sql).doesNotContainIgnoringCase("UNIQUE (wiki_article_id)");
    }
}
