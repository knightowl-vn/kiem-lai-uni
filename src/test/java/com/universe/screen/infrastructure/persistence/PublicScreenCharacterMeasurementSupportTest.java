package com.universe.screen.infrastructure.persistence;

import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.ExplainRowSnapshot;
import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.MeasurementSnapshot;
import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.SqlBreakdown;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MS08-K4 Measurement Snapshot & EXPLAIN Formatter Unit Tests")
class PublicScreenCharacterMeasurementSupportTest {

    @Test
    @DisplayName("Classifies Screen, Wiki, Media, and Other SQL statements accurately and emits structured MS08_K4_MEASUREMENT evidence lines")
    void shouldClassifySqlAndFormatMeasurementSnapshotLine() {
        List<String> sqlStatements = List.of(
                "select st.id from screen_titles st where st.slug = ?",
                "select se.id from screen_entries se where se.title_id = ?",
                "select c.id, c.wiki_article_id from screen_entry_characters c where c.screen_entry_id in (?, ?)",
                "select a.id, a.title from wiki_articles a where a.id in (?, ?) and a.article_type = 'CHARACTER'",
                "select a.id, v.public_url, iv.public_url from media_assets a join media_asset_versions v on v.asset_id = a.id left join media_image_variants iv on iv.version_id = v.id where a.id in (?, ?)",
                "select 1"
        );

        SqlBreakdown breakdown = SqlBreakdown.classify(sqlStatements);
        assertThat(breakdown.totalSql()).isEqualTo(6);
        assertThat(breakdown.screenSql()).isEqualTo(3);
        assertThat(breakdown.screenEntryCharactersSql()).isEqualTo(1);
        assertThat(breakdown.wikiSql()).isEqualTo(1);
        assertThat(breakdown.mediaSql()).isEqualTo(1);
        assertThat(breakdown.otherSql()).isEqualTo(1);

        MeasurementSnapshot snapshot = new MeasurementSnapshot(
                "WATCH_ENTRY_15_ASSOCS",
                1,
                15,
                15,
                15,
                false,
                "REAL_MEDIA_SQL",
                1,
                breakdown,
                2,
                1,
                2,
                2,
                2,
                0,
                4_250L
        );

        String line = snapshot.toEvidenceLine();
        assertThat(line)
                .startsWith("MS08_K4_MEASUREMENT | scenario=WATCH_ENTRY_15_ASSOCS")
                .contains("publishedEntries=1")
                .contains("associations=15")
                .contains("uniqueWikiChars=15")
                .contains("returnedChars=15")
                .contains("unavailable=false")
                .contains("mediaMode=REAL_MEDIA_SQL")
                .contains("mediaPortCalls=1")
                .contains("sqlTotal=6")
                .contains("sqlScreen=3")
                .contains("sqlScreenChars=1")
                .contains("sqlWiki=1")
                .contains("sqlMedia=1")
                .contains("sqlOther=1")
                .contains("jdbcConnAcq=2")
                .contains("txCommit=2")
                .contains("txRollback=0")
                .contains("durationMs=4.250");
    }

    @Test
    @DisplayName("Formats MySQL EXPLAIN rows cleanly including case-insensitive Extra column and null fields")
    void shouldFormatExplainRowSnapshotsDeterministically() {
        Map<String, Object> rawRow = new LinkedHashMap<>();
        rawRow.put("table", "screen_entry_characters");
        rawRow.put("type", "ref");
        rawRow.put("possible_keys", "uq_screen_entry_characters_entry_wiki,idx_screen_entry_characters_entry_order");
        rawRow.put("key", "idx_screen_entry_characters_entry_order");
        rawRow.put("key_len", "144");
        rawRow.put("ref", "const");
        rawRow.put("rows", 15);
        rawRow.put("Extra", null);

        List<ExplainRowSnapshot> rows = ExplainRowSnapshot.fromExplainResult(
                "EXPLAIN_SCREEN_SINGLE_ENTRY",
                "REPRESENTATIVE_PRODUCTION_MATCH",
                List.of(rawRow)
        );

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).toEvidenceLine())
                .startsWith("MS08_K4_EXPLAIN | query=EXPLAIN_SCREEN_SINGLE_ENTRY | fidelity=REPRESENTATIVE_PRODUCTION_MATCH")
                .contains("table=screen_entry_characters")
                .contains("type=ref")
                .contains("key=idx_screen_entry_characters_entry_order")
                .contains("rows=15")
                .contains("extra=null");
    }
}
