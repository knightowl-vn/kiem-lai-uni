package com.universe.screen.infrastructure.policy;

import com.universe.screen.application.ports.ScreenTrackEntitlementPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;

/**
 * Fail-closed default policy adapter for hybrid HLS track authorization.
 *
 * <p>Published PUBLIC tracks are returned as {@link ScreenTrackEntitlementDecision#PUBLIC}.
 * Any PRIVATE track defaults strictly to {@link ScreenTrackEntitlementDecision#DENIED}
 * until a future real subscription/purchase entitlement provider overrides this port.
 */
@Component
public class FailClosedDefaultScreenTrackEntitlementAdapter implements ScreenTrackEntitlementPort {

    @Override
    public ScreenTrackEntitlementDecision evaluateAudioTrackAccess(
            ScreenTitle title,
            ScreenEntry entry,
            ScreenEntryAudioTrack track,
            UUID viewerUserId
    ) {
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(entry, "entry cannot be null.");
        Objects.requireNonNull(track, "track cannot be null.");

        if (!track.isPublishEligible(title, entry)) {
            return ScreenTrackEntitlementDecision.DENIED;
        }
        if (track.getAccessMode() == ScreenTrackAccessMode.PUBLIC) {
            return ScreenTrackEntitlementDecision.PUBLIC;
        }
        return ScreenTrackEntitlementDecision.DENIED;
    }

    @Override
    public ScreenTrackEntitlementDecision evaluateSubtitleAccess(
            ScreenTitle title,
            ScreenEntry entry,
            ScreenEntrySubtitle subtitle,
            UUID viewerUserId
    ) {
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(entry, "entry cannot be null.");
        Objects.requireNonNull(subtitle, "subtitle cannot be null.");

        if (subtitle.isPubliclyAvailable(title, entry)) {
            return ScreenTrackEntitlementDecision.PUBLIC;
        }
        return ScreenTrackEntitlementDecision.DENIED;
    }
}
