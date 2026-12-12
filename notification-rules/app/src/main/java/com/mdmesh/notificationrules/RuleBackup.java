package com.mdmesh.notificationrules;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class RuleBackup {
    static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_RULES = 1000;
    private static final String[] TEXT = {"name", "keyword", "message", "soundUri"};
    private static final String[] BOOLEAN = {"enabled", "sound", "vibrate", "show"};

    static String export(JSONArray rules) throws JSONException {
        return new JSONObject().put("format", "notify-rules").put("version", 1).put("rules", rules).toString();
    }

    static JSONArray parse(String data) throws JSONException {
        JSONTokener tokenizer = new JSONTokener(data);
        Object parsed = tokenizer.nextValue();
        if (!(parsed instanceof JSONObject) || tokenizer.nextClean() != 0) throw new JSONException("Invalid backup format");
        JSONObject root = (JSONObject) parsed;
        if (!"notify-rules".equals(root.optString("format")) || !(root.opt("version") instanceof Number)
                || ((Number) root.opt("version")).doubleValue() != 1.0 || !(root.opt("rules") instanceof JSONArray))
            throw new JSONException("Invalid backup format");
        JSONArray source = root.getJSONArray("rules"), result = new JSONArray();
        if (source.length() > MAX_RULES) throw new JSONException("Too many rules");
        Set<String> ids = new HashSet<>(), keywords = new HashSet<>();
        for (int i = 0; i < source.length(); i++) {
            if (!(source.opt(i) instanceof JSONObject)) throw new JSONException("Invalid rule");
            JSONObject rule = source.getJSONObject(i), next = new JSONObject();
            String id = requiredText(rule, "id"), keyword = requiredText(rule, "keyword");
            requiredText(rule, "name");
            if (!ids.add(id) || !keywords.add(keyword.toLowerCase(Locale.ROOT))) throw new JSONException("Duplicate rule");
            for (String key : TEXT) if (rule.has(key)) {
                if (!(rule.opt(key) instanceof String) || rule.getString(key).length() > 8192) throw new JSONException("Invalid text");
                if (!key.equals("soundUri")) next.put(key, rule.getString(key));
            }
            for (String key : BOOLEAN) if (rule.has(key)) {
                if (!(rule.opt(key) instanceof Boolean)) throw new JSONException("Invalid switch");
                if (!key.equals("enabled")) next.put(key, rule.getBoolean(key));
            }
            choice(rule, next, "matchType", "contains", "exact", "starts", "ends");
            choice(rule, next, "mode", "changed", "new", "all");
            number(rule, next, "cooldown", 0, 86400);
            number(rule, next, "soundDuration", 1, 120);
            number(rule, next, "revision", 1, Integer.MAX_VALUE);
            next.put("id", UUID.randomUUID().toString()).put("revision", 1).put("enabled", false).put("soundUri", "");
            result.put(next);
        }
        return result;
    }

    private static String requiredText(JSONObject rule, String key) throws JSONException {
        if (!(rule.opt(key) instanceof String)) throw new JSONException("Missing text");
        String value = rule.getString(key).trim();
        if (value.isEmpty() || value.length() > 8192) throw new JSONException("Invalid text");
        return value;
    }
    private static void choice(JSONObject rule, JSONObject next, String key, String... allowed) throws JSONException {
        if (!rule.has(key)) return;
        Object value = rule.opt(key);
        if (value instanceof String) for (String option : allowed) if (option.equals(value)) { next.put(key, value); return; }
        throw new JSONException("Invalid option");
    }
    private static void number(JSONObject rule, JSONObject next, String key, int min, int max) throws JSONException {
        if (!rule.has(key)) return;
        Object value = rule.opt(key);
        if (!(value instanceof Number)) throw new JSONException("Invalid number");
        double number = ((Number) value).doubleValue();
        if (number < min || number > max || number != Math.rint(number)) throw new JSONException("Invalid number");
        next.put(key, (int) number);
    }
}
