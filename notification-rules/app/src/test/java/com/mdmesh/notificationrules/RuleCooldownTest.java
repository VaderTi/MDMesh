package com.mdmesh.notificationrules;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class RuleCooldownTest {
    @Test public void firstMatchIsNotSuppressed() {
        assertFalse(RuleCooldown.active(null, 1000, 10000));
    }

    @Test public void suppressesOnlyBeforeIntervalExpires() {
        assertTrue(RuleCooldown.active(1000L, 10999, 10000));
        assertFalse(RuleCooldown.active(1000L, 11000, 10000));
        assertFalse(RuleCooldown.active(1000L, 1000, 0));
    }
}
