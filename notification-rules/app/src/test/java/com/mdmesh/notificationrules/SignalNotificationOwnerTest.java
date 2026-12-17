package com.mdmesh.notificationrules;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class SignalNotificationOwnerTest {
    @Test public void onlyAssociatedRuleNotificationMatches() {
        SignalNotificationOwner owner = new SignalNotificationOwner();
        owner.set(17, "rule-a");
        assertTrue(owner.matches("rule:rule-a", 17));
        assertFalse(owner.matches("rule:rule-a", 18));
        assertFalse(owner.matches(null, 17));
        assertFalse(owner.matches("notification-preview", 17));
        assertTrue(owner.matchesRule("rule-a"));
        assertFalse(owner.matchesRule("rule-b"));
        owner.clear();
        assertFalse(owner.matches("rule:rule-a", 17));
        assertFalse(owner.matchesRule("rule-a"));
    }

    @Test public void replacingSignalReplacesOwner() {
        SignalNotificationOwner owner = new SignalNotificationOwner();
        owner.set(17, "rule-a");
        owner.set(18, "rule-b");
        assertFalse(owner.matches("rule:rule-a", 17));
        assertTrue(owner.matches("rule:rule-b", 18));
        assertFalse(owner.matchesRule("rule-a"));
        assertTrue(owner.matchesRule("rule-b"));
        owner.set(null, "rule-b");
        assertFalse(owner.matches("rule:rule-b", 18));
    }

    @Test public void collidingRuleHashesDoNotShareOwnership() {
        SignalNotificationOwner owner = new SignalNotificationOwner();
        owner.set("Aa".hashCode(), "Aa");
        assertTrue(owner.matches(SignalNotificationOwner.tag("Aa"), "Aa".hashCode()));
        assertFalse(owner.matches(SignalNotificationOwner.tag("BB"), "BB".hashCode()));
    }

    @Test public void onlyDirectUserDismissalsStopTheAssociatedSignal() {
        assertTrue(NotificationMonitor.userDismissed(NotificationMonitor.REASON_CLICK));
        assertTrue(NotificationMonitor.userDismissed(NotificationMonitor.REASON_CANCEL));
        assertTrue(NotificationMonitor.userDismissed(NotificationMonitor.REASON_CANCEL_ALL));
        assertFalse(NotificationMonitor.userDismissed(NotificationMonitor.REASON_APP_CANCEL));
        assertFalse(NotificationMonitor.userDismissed(NotificationMonitor.REASON_TIMEOUT));
    }
}
