package com.mdmesh.notificationrules;

import java.util.List;

/** Applies a rule's text condition and event mode to one listener callback. */
final class RuleEventMatcher {
    private RuleEventMatcher() { }

    static boolean matches(List<String> fields, String keyword, String matchType, String mode, String event) {
        if (!TextMatcher.matches(fields, keyword, matchType)) return false;
        if ("new".equals(mode)) return "new".equals(event);
        if ("changed".equals(mode)) return !"update".equals(event);
        return true;
    }
}
