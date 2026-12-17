package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.SharedPreferences;
import android.test.AndroidTestCase;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.List;

public final class RuleBackupTest extends AndroidTestCase {
    private JSONObject rule(String id, String keyword) throws JSONException {
        return new JSONObject().put("id", id).put("name", "Example").put("keyword", keyword)
                .put("soundUri", "content://other/sound").put("enabled", true);
    }
    private String backup(JSONArray rules) throws JSONException {
        return new JSONObject().put("format", "notify-rules").put("version", 2).put("rules", rules).toString();
    }
    private void rejects(String data) throws Exception {
        try { RuleBackup.parse(data); fail("Expected invalid backup to be rejected"); }
        catch (JSONException expected) { }
    }
    private void rejectsRule(JSONObject json) throws Exception {
        try { Rule.fromJson(json); fail("Expected invalid rule to be rejected"); }
        catch (JSONException expected) { }
    }
    private String repeat(char value, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }
    public void testRestoredRulesAreDisabledAndHaveIndependentIdsAndSystemSound() throws Exception {
        Rule restored = RuleBackup.parse(backup(new JSONArray().put(rule("old", "Text")))).get(0);
        assertFalse(restored.enabled());
        assertFalse("old".equals(restored.id()));
        assertEquals("", restored.soundUri());
    }
    public void testRejectsDuplicateIdsAndSearchText() throws Exception {
        rejects(backup(new JSONArray().put(rule("one", "text")).put(rule("one", "other"))));
        rejects(backup(new JSONArray().put(rule("one", " text ")).put(rule("two", "TEXT"))));
    }
    public void testRejectsInvalidFieldsAndTrailingData() throws Exception {
        rejects(backup(new JSONArray().put(rule("one", "text").put("cooldown", -1))));
        rejects(backup(new JSONArray().put(rule("one", "text").put("sound", "false"))));
        rejects(backup(new JSONArray().put(rule("one", "text").put("mode", "unknown"))));
        rejects(backup(new JSONArray().put(JSONObject.NULL)));
        rejects(backup(new JSONArray().put(rule("one", "text"))) + " extra");
    }
    public void testRuleLimitsAcceptBoundariesAndRejectExcessValues() throws Exception {
        JSONObject boundary = rule("one", repeat('k', RuleLimits.MAX_KEYWORD_LENGTH))
                .put("name", repeat('n', RuleLimits.MAX_NAME_LENGTH))
                .put("message", repeat('m', RuleLimits.MAX_MESSAGE_LENGTH))
                .put("cooldown", RuleLimits.MAX_COOLDOWN_SECONDS);
        Rule accepted = Rule.fromJson(boundary);
        assertEquals(RuleLimits.MAX_NAME_LENGTH, RuleLimits.characterCount(accepted.name()));
        assertEquals(RuleLimits.MAX_KEYWORD_LENGTH, RuleLimits.characterCount(accepted.keyword()));
        assertEquals(RuleLimits.MAX_MESSAGE_LENGTH, RuleLimits.characterCount(accepted.message()));
        assertEquals(RuleLimits.MAX_COOLDOWN_SECONDS, accepted.cooldown());
        assertEquals(0, Rule.fromJson(rule("zero", "text").put("cooldown", 0)).cooldown());

        rejectsRule(rule("one", "text").put("name", repeat('n', RuleLimits.MAX_NAME_LENGTH + 1)));
        rejectsRule(rule("one", "text").put("keyword", repeat('k', RuleLimits.MAX_KEYWORD_LENGTH + 1)));
        rejectsRule(rule("one", "text").put("message", repeat('m', RuleLimits.MAX_MESSAGE_LENGTH + 1)));
        rejectsRule(rule("one", "text").put("cooldown", RuleLimits.MAX_COOLDOWN_SECONDS + 1));
        rejectsRule(rule("one", "text").put("cooldown", 1));
        rejectsRule(rule("one", "text").put("cooldown", -1));

        Rule imported = RuleBackup.parse(backup(new JSONArray().put(boundary))).get(0);
        assertEquals(RuleLimits.MAX_NAME_LENGTH, RuleLimits.characterCount(imported.name()));
        assertEquals(RuleLimits.MAX_KEYWORD_LENGTH, RuleLimits.characterCount(imported.keyword()));
        assertEquals(RuleLimits.MAX_MESSAGE_LENGTH, RuleLimits.characterCount(imported.message()));
        assertEquals(RuleLimits.MAX_COOLDOWN_SECONDS, imported.cooldown());
        rejects(backup(new JSONArray().put(rule("one", "text")
                .put("cooldown", RuleLimits.MAX_COOLDOWN_SECONDS + 1))));
        rejects(backup(new JSONArray().put(rule("one", "text").put("cooldown", 1))));
        rejects(backup(new JSONArray().put(rule("one", "text")
                .put("name", repeat('n', RuleLimits.MAX_NAME_LENGTH + 1)))));
        rejects(backup(new JSONArray().put(rule("one", "text")
                .put("keyword", repeat('k', RuleLimits.MAX_KEYWORD_LENGTH + 1)))));
        rejects(backup(new JSONArray().put(rule("one", "text")
                .put("message", repeat('m', RuleLimits.MAX_MESSAGE_LENGTH + 1)))));
    }
    public void testImportNeverOverwritesExistingOrDamagedRules() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("backup_test", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            List<Rule> imported = RuleBackup.parse(backup(new JSONArray().put(rule("one", "text"))));
            prefs.edit().putString("rules", "bad-json").commit();
            try { store.prepareImport(imported).apply(); fail(); } catch (IllegalStateException expected) { }
            assertEquals("bad-json", prefs.getString("rules", null));
            String existing = new JSONArray().put(rule("existing", "existing")).toString();
            prefs.edit().putString("rules", existing).commit();
            try { store.prepareImport(imported).apply(); fail(); } catch (IllegalStateException expected) { }
            assertEquals(existing, prefs.getString("rules", null));
            prefs.edit().remove("rules").commit();
            store.prepareImport(imported).apply();
            assertEquals(1, store.readRules().size());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testMergedImportMustStillFitBackupLimits() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("backup_capacity", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            String original = prefs.getString("rules", null);
            JSONArray many = new JSONArray();
            for (int i = 0; i < RuleBackup.MAX_RULES; i++) many.put(rule("id" + i, "keyword" + i));
            try { store.prepareImport(RuleBackup.parse(backup(many))); fail(); }
            catch (Store.ImportLimitException expected) { }
            assertEquals(original, prefs.getString("rules", null));

            JSONArray large = new JSONArray();
            String source = repeat('x', 8000);
            for (int i = 0; i < 128; i++)
                large.put(rule("id" + i, "keyword" + i).put("sourcePackage", source));
            String data = backup(large);
            assertTrue(data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < RuleBackup.MAX_BYTES);
            try { store.prepareImport(RuleBackup.parse(data)); fail(); }
            catch (Store.ImportLimitException expected) { }
            assertEquals(original, prefs.getString("rules", null));
        } finally { prefs.edit().clear().commit(); }
    }
}
