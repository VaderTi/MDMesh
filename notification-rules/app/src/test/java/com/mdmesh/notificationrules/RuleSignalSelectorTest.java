package com.mdmesh.notificationrules;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class RuleSignalSelectorTest {
    @Test public void firstRuleWithSignalWinsOverLaterMatchingRules() {
        RuleSignalSelector selector = new RuleSignalSelector();
        assertTrue(selector.select(true, false));
        assertFalse(selector.select(false, true));
        assertFalse(selector.select(false, false));
    }

    @Test public void silentRuleDoesNotPreventNextRuleFromSignalling() {
        RuleSignalSelector selector = new RuleSignalSelector();
        assertFalse(selector.select(false, false));
        assertTrue(selector.select(false, true));
        assertFalse(selector.select(true, true));
    }

    @Test public void selectionStartsFreshForEachEvent() {
        assertTrue(new RuleSignalSelector().select(true, false));
        assertTrue(new RuleSignalSelector().select(true, false));
    }
}
