package com.mdmesh.notificationrules;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SignalDurationTest {
    @Test public void acceptsOnlyOneSecondThroughTwoMinutes() {
        assertFalse(SignalDuration.isValid(0));
        assertFalse(SignalDuration.isValid(-1));
        assertTrue(SignalDuration.isValid(1));
        assertTrue(SignalDuration.isValid(120));
        assertFalse(SignalDuration.isValid(121));
    }

    @Test public void clampsStoredDurationsToSupportedRange() {
        assertEquals(1, SignalDuration.clamp(-5));
        assertEquals(1, SignalDuration.clamp(0));
        assertEquals(120, SignalDuration.clamp(121));
    }
}
