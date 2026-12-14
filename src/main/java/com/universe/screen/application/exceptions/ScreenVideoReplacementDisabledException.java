package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

/**
 * Thrown fail-closed when a staged published-video replacement mutation is invoked
 * while {@code media.hls.local-first.staged-replacement.enabled=false}.
 */
public class ScreenVideoReplacementDisabledException extends BaseApplicationException {

    public ScreenVideoReplacementDisabledException() {
        super(
                "SCREEN_VIDEO_REPLACEMENT_DISABLED",
                "Tính năng thay thế video có kiểm soát cho tập đang xuất bản đang tắt."
        );
    }
}
