package com.universe.screen.application.dto;

import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterStateTokenException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ScreenEntryCharacterStateToken Unit Tests")
class ScreenEntryCharacterStateTokenTest {

    @Test
    @DisplayName("Encodes and decodes deterministic entry-bound state tokens across valid long revisions")
    void shouldRoundTripValidTokens() {
        UUID entryId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");

        String token0 = ScreenEntryCharacterStateToken.encode(entryId, 0L);
        assertThat(token0).isEqualTo("v1:550e8400-e29b-41d4-a716-446655440000:0");
        ScreenEntryCharacterStateToken decoded0 = ScreenEntryCharacterStateToken.decodeAndVerifyForEntry(token0, entryId);
        assertThat(decoded0.screenEntryId()).isEqualTo(entryId);
        assertThat(decoded0.characterRevision()).isEqualTo(0L);
        assertThat(decoded0.value()).isEqualTo(token0);

        String tokenMax = ScreenEntryCharacterStateToken.encode(entryId, Long.MAX_VALUE);
        ScreenEntryCharacterStateToken decodedMax = ScreenEntryCharacterStateToken.decodeAndVerifyForEntry(tokenMax, entryId);
        assertThat(decodedMax.characterRevision()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("Rejects missing, malformed, non-canonical, negative, overflow, and cross-entry tokens")
    void shouldRejectInvalidAndCrossEntryTokens() {
        UUID entry1 = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        UUID entry2 = UUID.fromString("660e8400-e29b-41d4-a716-446655440000");

        assertThatThrownBy(() -> ScreenEntryCharacterStateToken.encode(entry1, -1L))
                .isInstanceOf(IllegalArgumentException.class);

        String validEntry1Token = ScreenEntryCharacterStateToken.encode(entry1, 3L);
        assertThatThrownBy(() -> ScreenEntryCharacterStateToken.decodeAndVerifyForEntry(validEntry1Token, entry2))
                .isInstanceOf(InvalidScreenEntryCharacterStateTokenException.class)
                .hasMessageContaining("không khớp");

        for (String badToken : new String[]{
                null,
                "",
                "   ",
                " " + validEntry1Token,
                validEntry1Token + " ",
                "v2:" + entry1 + ":0",
                "v1:" + entry1,
                "v1:" + entry1 + ":0:extra",
                "v1:not-a-uuid:0",
                "v1:1-2-3-4-5:0",
                "v1:" + entry1.toString().toUpperCase(Locale.ROOT) + ":0",
                "v1:" + entry1 + ":-1",
                "v1:" + entry1 + ":+1",
                "v1:" + entry1 + ":01",
                "v1:" + entry1 + ":abc",
                "v1:" + entry1 + ":9223372036854775808"
        }) {
            assertThatThrownBy(() -> ScreenEntryCharacterStateToken.decodeAndVerifyForEntry(badToken, entry1))
                    .as("Expected token '%s' to be rejected", badToken)
                    .isInstanceOf(InvalidScreenEntryCharacterStateTokenException.class);
        }
    }
}
