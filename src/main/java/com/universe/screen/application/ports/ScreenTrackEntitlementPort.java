package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;

import java.util.UUID;

/**
 * Policy boundary decoupling track access-mode metadata (PUBLIC / PRIVATE)
 * from runtime viewer entitlement evaluation (PUBLIC / ENTITLED / DENIED).
 */
public interface ScreenTrackEntitlementPort {

    ScreenTrackEntitlementDecision evaluateAudioTrackAccess(
            ScreenTitle title,
            ScreenEntry entry,
            ScreenEntryAudioTrack track,
            UUID viewerUserId
    );

    ScreenTrackEntitlementDecision evaluateSubtitleAccess(
            ScreenTitle title,
            ScreenEntry entry,
            ScreenEntrySubtitle subtitle,
            UUID viewerUserId
    );
}
