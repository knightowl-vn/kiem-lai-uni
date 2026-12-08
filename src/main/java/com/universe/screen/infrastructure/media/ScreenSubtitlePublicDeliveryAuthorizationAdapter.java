package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaPublicDeliveryAuthorizationPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Objects;

/**
 * Screen-owned fail-closed public delivery authorization adapter for WebVTT subtitle
 * {@code DOCUMENT} assets (CP04-B AUD-26 Layer B).
 *
 * <p>Identifies Screen-owned subtitle assets using four authoritative signals:
 * <ol>
 *   <li>Presence in {@code screen_entry_subtitles} (via {@code idx_screen_subtitle_media_asset}).</li>
 *   <li>{@code client_tag} prefix {@code "screen.subtitle"}.</li>
 *   <li>{@code storage_key} prefix {@code "objects/screen/subtitles/"}.</li>
 *   <li>WebVTT MIME type ({@code text/vtt}) or {@code .vtt} original filename.</li>
 * </ol>
 *
 * <p>Identified Screen-owned subtitles are permitted ONLY when at least one eligible
 * {@code PUBLISHED + PUBLIC} reference exists on a {@code PUBLISHED} entry of a {@code PUBLISHED}
 * title, and ALWAYS require {@code Cache-Control: private, no-store} and no unguarded public redirect.
 * Unrelated non-Screen {@code DOCUMENT} assets remain permitted under standard delivery rules.
 */
@Component
public class ScreenSubtitlePublicDeliveryAuthorizationAdapter implements MediaPublicDeliveryAuthorizationPort {

    static final String SUBTITLE_CLIENT_TAG_PREFIX = "screen.subtitle";
    static final String SUBTITLE_STORAGE_KEY_PREFIX = "objects/screen/subtitles/";

    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public ScreenSubtitlePublicDeliveryAuthorizationAdapter(
            ScreenEntrySubtitleRepositoryPort subtitleRepository
    ) {
        this.subtitleRepository = Objects.requireNonNull(
                subtitleRepository,
                "ScreenEntrySubtitleRepositoryPort cannot be null."
        );
    }

    @Override
    public boolean supports(MediaTypeDTO mediaType) {
        return mediaType == MediaTypeDTO.DOCUMENT;
    }

    @Override
    @Transactional(readOnly = true)
    public PublicDeliveryDecision authorizePublicDelivery(PublicDeliveryContext context) {
        if (context == null || context.mediaType() != MediaTypeDTO.DOCUMENT) {
            return PublicDeliveryDecision.allowStandard();
        }
        boolean hasAnySubtitleRow = !subtitleRepository
                .findSubtitleIdsBySubtitleMediaAssetId(context.assetId())
                .isEmpty();
        boolean isScreenOwned = hasAnySubtitleRow
                || hasSubtitleClientTag(context.clientTag())
                || hasSubtitleStorageKey(context.storageKey())
                || isWebVttMetadata(context.mimeType(), context.originalFilename());

        if (!isScreenOwned) {
            return PublicDeliveryDecision.allowStandard();
        }

        if (hasAnySubtitleRow && subtitleRepository.hasEligiblePublicReference(context.assetId())) {
            return PublicDeliveryDecision.allowProtectedPrivateNoStore();
        }
        return PublicDeliveryDecision.deny();
    }

    private static boolean hasSubtitleClientTag(String clientTag) {
        return clientTag != null && clientTag.trim().toLowerCase(Locale.ROOT).startsWith(SUBTITLE_CLIENT_TAG_PREFIX);
    }

    private static boolean hasSubtitleStorageKey(String storageKey) {
        return storageKey != null && storageKey.trim().startsWith(SUBTITLE_STORAGE_KEY_PREFIX);
    }

    private static boolean isWebVttMetadata(String mimeType, String originalFilename) {
        if (mimeType != null) {
            String normalizedMime = mimeType.trim().toLowerCase(Locale.ROOT);
            if (normalizedMime.equals("text/vtt") || normalizedMime.startsWith("text/vtt;")) {
                return true;
            }
        }
        if (originalFilename != null) {
            String normalizedName = originalFilename.trim().toLowerCase(Locale.ROOT);
            return normalizedName.endsWith(".vtt");
        }
        return false;
    }
}
