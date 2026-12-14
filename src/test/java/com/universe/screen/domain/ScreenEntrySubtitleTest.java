package com.universe.screen.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ScreenEntrySubtitle Domain Tests")
class ScreenEntrySubtitleTest {

    private static final Instant T0 = Instant.parse("2026-12-10T01:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-10T01:05:00Z");

    @Test
    @DisplayName("createDraft normalizes languageCode and displayLabel, enforces WEBVTT format, and starts DRAFT")
    void createDraftNormalizesAndStartsDraft() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();

        ScreenEntrySubtitle sub = ScreenEntrySubtitle.createDraft(
                id, entryId, assetId, "  VI-VN  ", "  Tiếng Việt  ", null, true, 1, T0
        );

        assertThat(sub.getId()).isEqualTo(id);
        assertThat(sub.getScreenEntryId()).isEqualTo(entryId);
        assertThat(sub.getSubtitleMediaAssetId()).isEqualTo(assetId);
        assertThat(sub.getLanguageCode()).isEqualTo("vi-vn");
        assertThat(sub.getDisplayLabel()).isEqualTo("Tiếng Việt");
        assertThat(sub.getFormat()).isEqualTo(ScreenEntrySubtitle.FORMAT_WEBVTT);
        assertThat(sub.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(sub.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.DRAFT);
        assertThat(sub.isDefault()).isTrue();
        assertThat(sub.getDisplayOrder()).isEqualTo(1);
    }

    @Test
    @DisplayName("rehydrate rejects non-WEBVTT format and displayLabel exceeding 100 chars")
    void rehydrateRejectsInvalidFormatAndOverlongLabel() {
        assertThatThrownBy(() -> ScreenEntrySubtitle.rehydrate(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "vi", "Tiếng Việt", "SRT",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.DRAFT,
                false, 0, T0, T0
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("WEBVTT");

        String overlong = "a".repeat(101);
        assertThatThrownBy(() -> ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "vi", overlong, ScreenTrackAccessMode.PUBLIC, false, 0, T0
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("updatePresentation updates label, default, and displayOrder while enforcing archived and private invariants (IMP-05)")
    void updatePresentationEnforcesInvariants() {
        ScreenEntrySubtitle sub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, false, 0, T0
        );

        sub.updatePresentation("  Tiếng Việt (Chính thức)  ", true, 2, T1);
        assertThat(sub.getDisplayLabel()).isEqualTo("Tiếng Việt (Chính thức)");
        assertThat(sub.isDefault()).isTrue();
        assertThat(sub.getDisplayOrder()).isEqualTo(2);
        assertThat(sub.getUpdatedAt()).isEqualTo(T1);

        // Private cannot be marked default
        sub.changeAccessMode(ScreenTrackAccessMode.PRIVATE, T1);
        assertThat(sub.isDefault()).isFalse();
        assertThatThrownBy(() -> sub.updatePresentation("VIP Sub", true, 1, T1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PRIVATE");

        // Archived cannot be updated or replaced or directly published
        sub.archive(T1);
        assertThat(sub.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(sub.isDefault()).isFalse();
        assertThatThrownBy(() -> sub.updatePresentation("Renamed", false, 0, T1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sub.replaceMediaAsset(UUID.randomUUID(), T1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sub.publish(T1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("isPubliclyAvailable returns true strictly when title, entry, and subtitle are PUBLISHED and accessMode is PUBLIC")
    void isPubliclyAvailableMatrix() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, UUID.randomUUID(), null, 120L, T0
        );
        ScreenEntrySubtitle sub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, UUID.randomUUID(),
                "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );

        assertThat(sub.isPubliclyAvailable(title, entry)).isFalse();
        title.publish(T0);
        assertThat(sub.isPubliclyAvailable(title, entry)).isFalse();
        entry.publish(T0);
        assertThat(sub.isPubliclyAvailable(title, entry)).isFalse();
        sub.publish(T0);
        assertThat(sub.isPubliclyAvailable(title, entry)).isTrue();

        sub.changeAccessMode(ScreenTrackAccessMode.PRIVATE, T1);
        assertThat(sub.isPubliclyAvailable(title, entry)).isFalse();
    }
}
