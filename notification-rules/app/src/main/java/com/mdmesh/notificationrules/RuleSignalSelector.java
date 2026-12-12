package com.mdmesh.notificationrules;

/** Selects the first matching rule with a signal for a single incoming event. */
final class RuleSignalSelector {
    private boolean selected;

    boolean select(boolean sound, boolean vibration) {
        if (selected || (!sound && !vibration)) return false;
        selected = true;
        return true;
    }
}
