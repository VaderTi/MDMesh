package com.mdmesh.notificationrules;

final class SignalDuration {
    static final int MIN_SECONDS = 1;
    static final int MAX_SECONDS = 120;
    static final int DEFAULT_SECONDS = 15;

    private SignalDuration() { }

    static boolean isValid(int seconds) {
        return seconds >= MIN_SECONDS && seconds <= MAX_SECONDS;
    }

    static int clamp(int seconds) {
        return Math.max(MIN_SECONDS, Math.min(MAX_SECONDS, seconds));
    }
}
