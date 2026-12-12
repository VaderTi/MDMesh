package com.mdmesh.notificationrules;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class DuplicateRuleTextTest {
    @Test public void detectsDuplicatesRegardlessOfCaseAndSurroundingSpaces() {
        assertTrue(DuplicateRuleText.exists(Arrays.asList(" Alert ", "other"), " aLeRt ", -1));
        assertFalse(DuplicateRuleText.exists(Arrays.asList("Alert"), "alerting", -1));
    }

    @Test public void ignoresOnlyTheRuleBeingEdited() {
        assertFalse(DuplicateRuleText.exists(Arrays.asList("one", "two"), " ONE ", 0));
        assertFalse(DuplicateRuleText.exists(Arrays.asList("one", "ONE"), " One ", 0));
        assertTrue(DuplicateRuleText.exists(Arrays.asList("one", "two"), "two", 0));
    }

    @Test public void existingDuplicatesStillBlockNewRules() {
        assertTrue(DuplicateRuleText.exists(Arrays.asList("one", "ONE"), "one", -1));
    }

    @Test public void emptyTextIsNotADuplicate() {
        assertFalse(DuplicateRuleText.exists(Arrays.asList("", null), " ", -1));
    }
}
