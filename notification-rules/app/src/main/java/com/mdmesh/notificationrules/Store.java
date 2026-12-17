package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class Store {
    private static final Object LOCK = new Object();
    private final SharedPreferences prefs;

    Store(Context context) { this(context.getSharedPreferences("rules", Context.MODE_PRIVATE)); }
    Store(SharedPreferences prefs) { this.prefs = prefs; }

    List<Rule> readRules() {
        synchronized (LOCK) {
            try { return parseRules(prefs.getString("rules", "[]")); }
            catch (JSONException | ClassCastException | IllegalArgumentException e) { return Collections.emptyList(); }
        }
    }

    boolean rulesReadable() {
        synchronized (LOCK) {
            try { parseRules(prefs.getString("rules", "[]")); return true; }
            catch (JSONException | ClassCastException | IllegalArgumentException e) { return false; }
        }
    }

    private String validatedRules(List<Rule> rules) {
        if (!rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
        JSONArray json = toJson(rules);
        for (Rule existing : readRules()) {
            if (existing.isDefault() && rules.stream().noneMatch(rule -> rule.id().equals(existing.id())
                    && rule.defaultId().equals(existing.defaultId())))
                throw new IllegalStateException("Cannot remove a default rule");
        }
        try { parseRules(json.toString()); }
        catch (JSONException e) { throw new IllegalArgumentException("Invalid rules", e); }
        return json.toString();
    }

    void writeRules(List<Rule> rules) {
        synchronized (LOCK) {
            prefs.edit().putString("rules", validatedRules(rules)).apply();
        }
    }

    void addMessengerDefaultsOnce() {
        synchronized (LOCK) {
            // Version 43 skipped occupied keywords. Revisit those installations once.
            try {
                if (prefs.getBoolean("messengerDefaultsAdopted", false)) return;
                String original = prefs.getString("rules", "[]");
                List<Rule> rules = parseRules(original);
                for (String name : Rule.MESSENGERS) {
                    Rule preset = Rule.messengerDefault(name);
                    if (rules.stream().anyMatch(rule -> preset.id().equals(rule.defaultId()))) continue;
                    int index = indexOfKeyword(rules, preset.keyword());
                    if (index == rules.size()) rules.add(preset);
                    else if (!rules.get(index).isDefault()) {
                        JSONObject adopted = rules.get(index).toJson().put("adoptedDefault", preset.id());
                        rules.set(index, Rule.fromJson(adopted));
                    }
                }
                prefs.edit().putBoolean("messengerDefaultsAdopted", true)
                        .putString("rules", toJson(rules).toString()).apply();
            } catch (JSONException | ClassCastException | IllegalArgumentException ignored) {
                // Leave unreadable data intact for the existing storage error screen.
            }
        }
    }

    private List<Rule> parseRules(String data) throws JSONException {
        JSONTokener tokenizer = new JSONTokener(data);
        Object parsed = tokenizer.nextValue();
        if (!(parsed instanceof JSONArray) || tokenizer.nextClean() != 0)
            throw new JSONException("Invalid stored rule list");
        JSONArray source = (JSONArray) parsed;
        List<Rule> rules = new ArrayList<>(source.length());
        JSONArray normalized = new JSONArray();
        Set<String> ids = new HashSet<>();
        Set<String> defaults = new HashSet<>();
        Set<String> keywords = new HashSet<>();
        boolean migrated = false;
        for (int i = 0; i < source.length(); i++) {
            if (!(source.opt(i) instanceof JSONObject)) throw new JSONException("Invalid rule");
            JSONObject stored = source.getJSONObject(i);
            JSONObject candidate = new JSONObject(stored.toString());
            Object storedId = candidate.opt("id");
            if (storedId == null || storedId == JSONObject.NULL
                    || storedId instanceof String && ((String) storedId).isEmpty()) {
                candidate.put("id", UUID.randomUUID().toString());
                migrated = true;
            } else if (!(storedId instanceof String)) {
                throw new JSONException("Invalid rule ID");
            }
            if (candidate.has("soundVolume")) {
                candidate.remove("soundVolume");
                migrated = true;
            }
            Rule rule = Rule.fromJson(candidate);
            if (rule.isDefault() && !defaults.add(rule.defaultId()))
                throw new JSONException("Duplicate messenger default");
            if (!ids.add(rule.id()) || !keywords.add(normalizedKeyword(rule.keyword())))
                throw new JSONException("Duplicate rule identity or search text");
            rules.add(rule);
            normalized.put(candidate);
        }
        if (migrated && !prefs.edit().putString("rules", normalized.toString()).commit()) {
            throw new JSONException("Could not migrate stored rules");
        }
        return rules;
    }

    private JSONArray toJson(List<Rule> rules) {
        if (rules == null) throw new IllegalArgumentException("Rules are required");
        JSONArray result = new JSONArray();
        Set<String> ids = new HashSet<>();
        Set<String> keywords = new HashSet<>();
        for (Rule rule : rules) {
            if (rule == null || !ids.add(rule.id())
                    || !keywords.add(normalizedKeyword(rule.keyword())))
                throw new IllegalArgumentException("Rules must have unique IDs and search text");
            try { result.put(rule.toJson()); }
            catch (JSONException e) { throw new IllegalArgumentException("Invalid rule", e); }
        }
        return result;
    }

    private int indexOfKeyword(List<Rule> rules, String keyword) {
        for (int i = 0; i < rules.size(); i++)
            if (normalizedKeyword(rules.get(i).keyword()).equals(keyword)) return i;
        return rules.size();
    }

    private String normalizedKeyword(String keyword) {
        return keyword.trim().toLowerCase(Locale.ROOT);
    }

    JSONArray read(String key) {
        if ("rules".equals(key)) throw new IllegalArgumentException("Use readRules for rule data");
        synchronized (LOCK) {
            try { return new JSONArray(prefs.getString(key, "[]")); }
            catch (JSONException | ClassCastException e) { return new JSONArray(); }
        }
    }

    void write(String key, JSONArray value) {
        if ("rules".equals(key)) throw new IllegalArgumentException("Use writeRules for rule data");
        synchronized (LOCK) { prefs.edit().putString(key, value.toString()).apply(); }
    }

    boolean setRuleEnabled(String id, String name, String keyword, boolean enabled) {
        synchronized (LOCK) {
            if (!rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
            List<Rule> rules = readRules();
            for (int i = 0; i < rules.size(); i++) {
                Rule rule = rules.get(i);
                if (rule.id().equals(id)) {
                    if (!sameText(name, rule.name()) || !sameText(keyword, rule.keyword())) return false;
                    if (rule.enabled() != enabled) {
                        rules.set(i, rule.withEnabled(enabled));
                        writeRules(rules);
                    }
                    return true;
                }
            }
            return false;
        }
    }

    boolean deleteRule(String id, String name, String keyword) {
        synchronized (LOCK) {
            if (!rulesReadable()) throw new IllegalStateException("Stored rules are unreadable");
            List<Rule> rules = readRules();
            for (int i = 0; i < rules.size(); i++) {
                Rule rule = rules.get(i);
                if (rule.id().equals(id)) {
                    if (!sameText(name, rule.name()) || !sameText(keyword, rule.keyword())) return false;
                    if (rule.isDefault()) return false;
                    rules.remove(i);
                    writeRules(rules);
                    return true;
                }
            }
            return false;
        }
    }

    private boolean sameText(String expected, String actual) {
        return expected == null ? actual.isEmpty() : expected.equals(actual);
    }

    boolean canImportRules() {
        synchronized (LOCK) {
            return rulesReadable() && readRules().stream().allMatch(Rule::isDefault);
        }
    }

    private boolean isUntouchedDefault(Rule rule) {
        if (!Rule.isDefaultId(rule.id()) || !Rule.MESSENGERS.contains(rule.name())) return false;
        try {
            return rule.toJson().toString().equals(Rule.messengerDefault(rule.name()).toJson().toString());
        } catch (JSONException e) { return false; }
    }

    static final class ImportLimitException extends IllegalArgumentException { }

    final class PendingImport {
        private final String original;
        private final String updated;
        private final int skipped;

        private PendingImport(String original, String updated, int skipped) {
            this.original = original;
            this.updated = updated;
            this.skipped = skipped;
        }

        int apply() {
            synchronized (LOCK) {
                if (!original.equals(prefs.getString("rules", "[]")))
                    throw new IllegalStateException("Rules changed during import");
                prefs.edit().putString("rules", updated).apply();
                return skipped;
            }
        }
    }

    PendingImport prepareImport(List<Rule> rules) {
        synchronized (LOCK) {
            if (!canImportRules()) throw new IllegalStateException("Cannot replace user rules");
            List<Rule> merged = new ArrayList<>(rules);
            List<Rule> presets = readRules();
            List<Rule> protectedRules = new ArrayList<>();
            // Keep local channel IDs, settings and relative signal priority. Resolve
            // identities before matching older backups by keyword.
            for (Rule preset : presets) {
                if (isUntouchedDefault(preset)) continue;
                protectedRules.add(preset);
                merged.removeIf(rule -> rule.defaultId().equals(preset.defaultId()));
            }
            int skipped = rules.size() - merged.size();
            for (Rule preset : presets) {
                if (protectedRules.contains(preset)) continue;
                if (merged.stream().anyMatch(rule -> rule.id().equals(preset.id()))) continue;
                int index = indexOfKeyword(merged, normalizedKeyword(preset.keyword()));
                if (index == merged.size()) merged.add(preset);
                else if (!Rule.isDefaultId(merged.get(index).id()))
                    merged.set(index, merged.get(index).withId(preset.id()));
                else throw new IllegalArgumentException("Conflicting default rules");
            }
            merged.addAll(0, protectedRules);
            // Even a small input can exceed the export limits after restoring
            // omitted fields and adding the local defaults.
            if (merged.size() > RuleBackup.MAX_RULES) throw new ImportLimitException();
            try {
                if (RuleBackup.export(merged).getBytes(StandardCharsets.UTF_8).length > RuleBackup.MAX_BYTES)
                    throw new ImportLimitException();
            } catch (JSONException e) {
                throw new IllegalArgumentException("Conflicting imported rules", e);
            }
            return new PendingImport(prefs.getString("rules", "[]"), validatedRules(merged), skipped);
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
