package com.universe.screen.domain;

/**
 * Truthful lifecycle status of an optional PRIVATE dubbed audio track inside a staged
 * published video replacement.
 *
 * <p>Optional dub packaging must reach a terminal state ({@code NONE}, {@code READY}, or
 * {@code FAILED}) before {@link ScreenVideoReplacementStatus#READY_FOR_CUTOVER} or
 * {@link ScreenVideoReplacementStatus#CUTOVER_COMMITTED}, while {@code FAILED} never blocks
 * an otherwise valid PUBLIC cutover.
 */
public enum ScreenVideoReplacementOptionalDubStatus {
    NONE,
    PENDING,
    READY,
    FAILED;

    public boolean isTerminal() {
        return this != PENDING;
    }
}
