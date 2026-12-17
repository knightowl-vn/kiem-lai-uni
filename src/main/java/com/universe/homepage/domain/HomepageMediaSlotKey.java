package com.universe.homepage.domain;

public enum HomepageMediaSlotKey {
    DESKTOP_IMAGE,
    MOBILE_IMAGE,
    DESKTOP_VIDEO,
    MOBILE_VIDEO;

    public boolean isVideoSlot() {
        return this == DESKTOP_VIDEO || this == MOBILE_VIDEO;
    }
}
