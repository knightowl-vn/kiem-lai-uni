package com.universe.screen.infrastructure.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Test-only measurement snapshot, SQL classification, and structured CI evidence formatting
 * support for MS08-K4 physical MySQL acceptance verification.
 */
final class PublicScreenCharacterMeasurementSupport {

    static final String MEASUREMENT_MARKER = "MS08_K4_MEASUREMENT";
    static final String EXPLAIN_MARKER = "MS08_K4_EXPLAIN";

    private PublicScreenCharacterMeasurementSupport() {
    }

    enum SqlCategory {
        SCREEN,
        WIKI,
        MEDIA,
        OTHER
    }

    record SqlBreakdown(
            int totalSql,
            int screenSql,
            int screenEntryCharactersSql,
            int wikiSql,
            int mediaSql,
            int otherSql
    ) {
        static SqlBreakdown classify(Collection<String> statements) {
            if (statements == null || statements.isEmpty()) {
                return new SqlBreakdown(0, 0, 0, 0, 0, 0);
            }
            int total = 0;
            int screen = 0;
            int screenChars = 0;
            int wiki = 0;
            int media = 0;
            int other = 0;
            for (String raw : statements) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                total++;
                String lower = raw.toLowerCase(Locale.ROOT);
                if (lower.contains("screen_entry_characters")) {
                    screenChars++;
                }
                SqlCategory cat = classifyStatement(lower);
                switch (cat) {
                    case SCREEN -> screen++;
                    case WIKI -> wiki++;
                    case MEDIA -> media++;
                    case OTHER -> other++;
                }
            }
            return new SqlBreakdown(total, screen, screenChars, wiki, media, other);
        }

        private static SqlCategory classifyStatement(String lowerSql) {
            if (lowerSql.contains("media_assets")
                    || lowerSql.contains("media_asset_versions")
                    || lowerSql.contains("media_image_variants")) {
                return SqlCategory.MEDIA;
            }
            if (lowerSql.contains("wiki_articles") || lowerSql.contains("wiki_article_aliases")) {
                return SqlCategory.WIKI;
            }
            if (lowerSql.contains("screen_entry_characters")
                    || lowerSql.contains("screen_entries")
                    || lowerSql.contains("screen_titles")
                    || lowerSql.contains("screen_franchises")
                    || lowerSql.contains("screen_franchise_memberships")) {
                return SqlCategory.SCREEN;
            }
            return SqlCategory.OTHER;
        }
    }

    record MeasurementSnapshot(
            String scenarioName,
            int publishedEntryCount,
            int associationCount,
            int uniqueWikiCharacterCount,
            int returnedCharacterCount,
            boolean unavailable,
            String mediaBoundaryMode,
            int mediaBatchPortCalls,
            SqlBreakdown sql,
            int jdbcConnectionAcquisitions,
            int maxConcurrentJdbcConnections,
            int setAutoCommitFalseCalls,
            int setReadOnlyTrueCalls,
            int commitCalls,
            int rollbackCalls,
            long durationMicros
    ) {
        MeasurementSnapshot {
            Objects.requireNonNull(scenarioName, "scenarioName cannot be null.");
            Objects.requireNonNull(mediaBoundaryMode, "mediaBoundaryMode cannot be null.");
            Objects.requireNonNull(sql, "sql cannot be null.");
        }

        String toEvidenceLine() {
            return String.format(
                    Locale.ROOT,
                    "%s | scenario=%s | publishedEntries=%d | associations=%d | uniqueWikiChars=%d | returnedChars=%d | unavailable=%s | mediaMode=%s | mediaPortCalls=%d | sqlTotal=%d | sqlScreen=%d | sqlScreenChars=%d | sqlWiki=%d | sqlMedia=%d | sqlOther=%d | jdbcConnAcq=%d | jdbcMaxConcurrent=%d | txAutoCommitFalse=%d | txSetReadOnlyTrue=%d | txCommit=%d | txRollback=%d | durationMs=%.3f",
                    MEASUREMENT_MARKER,
                    scenarioName,
                    publishedEntryCount,
                    associationCount,
                    uniqueWikiCharacterCount,
                    returnedCharacterCount,
                    unavailable,
                    mediaBoundaryMode,
                    mediaBatchPortCalls,
                    sql.totalSql(),
                    sql.screenSql(),
                    sql.screenEntryCharactersSql(),
                    sql.wikiSql(),
                    sql.mediaSql(),
                    sql.otherSql(),
                    jdbcConnectionAcquisitions,
                    maxConcurrentJdbcConnections,
                    setAutoCommitFalseCalls,
                    setReadOnlyTrueCalls,
                    commitCalls,
                    rollbackCalls,
                    durationMicros / 1000.0d
            );
        }
    }

    record ExplainRowSnapshot(
            String queryName,
            String shapeFidelity,
            String table,
            String accessType,
            String possibleKeys,
            String selectedKey,
            String keyLen,
            String ref,
            String rows,
            String extra
    ) {
        static List<ExplainRowSnapshot> fromExplainResult(
                String queryName,
                String shapeFidelity,
                List<Map<String, Object>> rawRows
        ) {
            if (rawRows == null || rawRows.isEmpty()) {
                return List.of();
            }
            return rawRows.stream()
                    .map(row -> new ExplainRowSnapshot(
                            queryName,
                            shapeFidelity,
                            safeVal(row, "table"),
                            safeVal(row, "type"),
                            safeVal(row, "possible_keys"),
                            safeVal(row, "key"),
                            safeVal(row, "key_len"),
                            safeVal(row, "ref"),
                            safeVal(row, "rows"),
                            safeVal(row, "Extra")
                    ))
                    .toList();
        }

        private static String safeVal(Map<String, Object> row, String key) {
            if (row == null) {
                return "null";
            }
            Object direct = row.get(key);
            if (direct != null) {
                return String.valueOf(direct);
            }
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                    return String.valueOf(entry.getValue());
                }
            }
            return "null";
        }

        String toEvidenceLine() {
            return String.format(
                    Locale.ROOT,
                    "%s | query=%s | fidelity=%s | table=%s | type=%s | possible_keys=%s | key=%s | key_len=%s | ref=%s | rows=%s | extra=%s",
                    EXPLAIN_MARKER,
                    queryName,
                    shapeFidelity,
                    table,
                    accessType,
                    possibleKeys,
                    selectedKey,
                    keyLen,
                    ref,
                    rows,
                    extra
            );
        }
    }
}
