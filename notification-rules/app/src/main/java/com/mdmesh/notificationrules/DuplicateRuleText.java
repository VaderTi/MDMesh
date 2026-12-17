package com.mdmesh.notificationrules;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

final class DuplicateRuleText {
    static Predicate<String> forEditor(List<Rule> rules, Rule original) {
        Set<String> occupied = new HashSet<>();
        for (Rule rule : rules) {
            if (original == null || !rule.id().equals(original.id()))
                occupied.add(normalize(rule.keyword()));
        }
        return text -> occupied.contains(normalize(text));
    }

    static boolean exists(List<String> keywords, String candidate, int editingIndex) {
        String normalized = normalize(candidate);
        if (normalized.isEmpty()) return false;
        if (editingIndex >= 0 && editingIndex < keywords.size()
                && normalized.equals(normalize(keywords.get(editingIndex)))) return false;
        for (int i = 0; i < keywords.size(); i++) {
            if (i != editingIndex && normalized.equals(normalize(keywords.get(i)))) return true;
        }
        return false;
    }

    static boolean existsForRules(List<Rule> rules, String candidate, int editingIndex) {
        String normalized = normalize(candidate);
        if (normalized.isEmpty()) return false;
        for (int i = 0; i < rules.size(); i++) {
            Rule rule = rules.get(i);
            if (i != editingIndex && normalized.equals(normalize(rule.keyword()))) return true;
        }
        return false;
    }

    private static String normalize(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    }
}
