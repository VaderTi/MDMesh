package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Store {
    private static final Object LOCK = new Object();
    private final SharedPreferences prefs;
    Store(Context context) { this(context.getSharedPreferences("rules", Context.MODE_PRIVATE)); }
    Store(SharedPreferences prefs) { this.prefs = prefs; }
    JSONArray read(String key) {
        synchronized (LOCK) {
            if (key.equals("rules") && !rulesReadable()) return new JSONArray();
            try { return new JSONArray(prefs.getString(key, "[]")); }
            catch (JSONException | ClassCastException e) { return new JSONArray(); }
        }
    }
    boolean rulesReadable() {
        synchronized (LOCK) {
            try {
                JSONArray rules = new JSONArray(prefs.getString("rules", "[]"));
                for (int i = 0; i < rules.length(); i++) if (!(rules.opt(i) instanceof JSONObject)) return false;
                return true;
            }
            catch (JSONException | ClassCastException e) { return false; }
        }
    }
    void write(String key, JSONArray value) {
        synchronized (LOCK) {
            if (key.equals("rules") && !rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
            prefs.edit().putString(key, value.toString()).apply();
        }
    }
    boolean setRuleEnabled(String id, int fallbackIndex, String name, String keyword, boolean enabled) {
        synchronized (LOCK) {
            if (!rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
            JSONArray rules = read("rules");
            int index = findRule(rules, id, fallbackIndex, name, keyword);
            if (index < 0) return false;
            JSONObject rule = rules.optJSONObject(index);
            if (rule.optBoolean("enabled", true) == enabled) return true;
            try { rule.put("enabled", enabled); }
            catch (JSONException e) { throw new IllegalStateException(e); }
            write("rules", rules);
            return true;
        }
    }
    boolean deleteRule(String id, int fallbackIndex, String name, String keyword) {
        synchronized (LOCK) {
            if (!rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
            JSONArray rules = read("rules");
            int index = findRule(rules, id, fallbackIndex, name, keyword);
            if (index < 0) return false;
            JSONArray remaining = new JSONArray();
            for (int i = 0; i < rules.length(); i++) if (i != index) remaining.put(rules.opt(i));
            write("rules", remaining);
            return true;
        }
    }
    private int findRule(JSONArray rules, String id, int fallbackIndex, String name, String keyword) {
        if (id != null && !id.isEmpty()) {
            for (int i = 0; i < rules.length(); i++) {
                JSONObject rule = rules.optJSONObject(i);
                if (rule != null && id.equals(rule.optString("id")))
                    return sameText(name, rule.optString("name")) && sameText(keyword, rule.optString("keyword")) ? i : -1;
            }
            return -1;
        }
        if (fallbackIndex < 0 || fallbackIndex >= rules.length()) return -1;
        JSONObject rule = rules.optJSONObject(fallbackIndex);
        return rule != null && rule.optString("id").isEmpty()
                && sameText(name, rule.optString("name")) && sameText(keyword, rule.optString("keyword"))
                ? fallbackIndex : -1;
    }
    private boolean sameText(String expected, String actual) {
        return expected == null ? actual.isEmpty() : expected.equals(actual);
    }
    void importRulesIntoEmpty(JSONArray value) {
        synchronized (LOCK) {
            if (!rulesReadable() || read("rules").length() != 0) throw new IllegalStateException("Rules are not empty or unreadable");
            write("rules", value);
        }
    }
    void addEvent(String key, JSONObject event, int limit) {
        synchronized (LOCK) {
            if (key.equals("events") && !diagnostic()) return;
            JSONArray old = read(key), next = new JSONArray();
            next.put(event);
            for (int i = 0; i < old.length() && next.length() < limit; i++) next.put(old.optJSONObject(i));
            write(key, next);
        }
    }
    boolean diagnostic() { return prefs.getBoolean("diagnostic", false); }
    void diagnostic(boolean enabled) {
        synchronized (LOCK) {
            SharedPreferences.Editor editor = prefs.edit().putBoolean("diagnostic", enabled);
            if (!enabled) editor.putString("events", new JSONArray().toString());
            editor.apply();
        }
    }
}
