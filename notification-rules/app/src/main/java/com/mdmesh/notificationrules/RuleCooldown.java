package com.mdmesh.notificationrules;

final class RuleCooldown {
    static boolean active(Long lastRun, long now, long cooldown) {
        return lastRun != null && now - lastRun < cooldown;
    }
}
