package com.mdmesh.notificationrules;

import java.util.List;
import java.util.Locale;

final class TextMatcher {
    static boolean matches(List<String> fields, String query, String mode) {
        if (query == null || query.isEmpty()) return false;
        String needle = query.toLowerCase(Locale.ROOT);
        for (String field : fields) {
            if (field == null || field.isEmpty()) continue;
            String value = field.toLowerCase(Locale.ROOT);
            switch (mode) {
                case "exact": if (value.equals(needle)) return true; break;
                case "starts": if (value.startsWith(needle)) return true; break;
                case "ends": if (value.endsWith(needle)) return true; break;
                case "contains": if (value.contains(needle)) return true; break;
                default: return false;
            }
        }
        return false;
    }
}
