package com.mdmesh.notificationrules;

import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class RuleEventMatcherTest {
    private static final String KEYWORD = "Notification from Threema for User";
    private static final String TITLE = "Notification from Threema for User 2";

    @Test public void containsMatchesThreemaForwardingForAnyUserCaseInsensitively() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList(TITLE, "Other users"), KEYWORD, "contains", "all", "update"));
        assertTrue(RuleEventMatcher.matches(Arrays.asList("notification FROM threema for user 1"), KEYWORD, "contains", "all", "new"));
    }

    @Test public void textMismatchNeverMatchesEvenInEveryEventMode() {
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Other users"), KEYWORD, "contains", "all", "update"));
    }

    @Test public void appearanceAndTextChangeModeSkipsSameTextUpdates() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "changed", "new"));
        assertTrue(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "changed", "changed"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "changed", "update"));
    }

    @Test public void everyEventModeAllowsSameTextUpdatesOnlyWhenTextMatches() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "all", "update"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Unrelated"), KEYWORD, "contains", "all", "update"));
    }

    @Test public void appearanceModeDoesNotTriggerOnChangesOrUpdates() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "new", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "new", "changed"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList(TITLE), KEYWORD, "contains", "new", "update"));
    }

    @Test public void exactMatchAcceptsOneWholeFieldButNotPartOrCombinedFields() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList("Other", "THREEMA"), "threema", "exact", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Threema message"), "Threema", "exact", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Threema", "message"), "Threema message", "exact", "all", "new"));
    }

    @Test public void prefixAndSuffixMatchIndividualFieldsCaseInsensitively() {
        assertTrue(RuleEventMatcher.matches(Arrays.asList("Other", "Threema message"), "THREEMA", "starts", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("A Threema message"), "Threema", "starts", "all", "new"));
        assertTrue(RuleEventMatcher.matches(Arrays.asList("Other", "Message from Threema"), "THREEMA", "ends", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Message from Threema now"), "Threema", "ends", "all", "new"));
    }

    @Test public void missingTextOrUnsupportedSearchModeDoesNotTrigger() {
        assertFalse(RuleEventMatcher.matches(Arrays.asList(null, ""), "Threema", "contains", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Threema"), "", "contains", "all", "new"));
        assertFalse(RuleEventMatcher.matches(Arrays.asList("Threema"), "Threema", "unknown", "all", "new"));
    }
}
