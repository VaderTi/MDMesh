package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.SharedPreferences;
import android.test.AndroidTestCase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class StoreTest extends AndroidTestCase {
    public void testImportRejectsStaleConfirmation() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("pending_import", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            Store.PendingImport pending = store.prepareImport(java.util.Collections.emptyList());
            Rule first = store.readRules().get(0);
            assertTrue(store.setRuleEnabled(first.id(), first.name(), first.keyword(), true));
            try { pending.apply(); fail("A stale import overwrote a newer rule"); }
            catch (IllegalStateException expected) { }
            assertTrue(store.readRules().get(0).enabled());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testNameOrderKeepsOriginalIndexesAndSignalPriority() throws Exception {
        java.util.List<Rule> rules = java.util.Arrays.asList(
                rule("1", "WhatsApp", "one", true), rule("2", "telegram", "two", true),
                rule("3", "Signal", "three", true), rule("4", "TELEGRAM", "four", true));
        assertEquals(java.util.Arrays.asList(2, 1, 3, 0),
                RulesListRenderer.displayOrder(rules, java.util.Locale.ENGLISH));
        rules.set(2, rules.get(2).withEnabled(false));
        rules.set(1, rules.get(1).withEnabled(false));
        assertEquals(java.util.Arrays.asList(3, 0, 2, 1),
                RulesListRenderer.displayOrder(rules, java.util.Locale.ENGLISH));
        rules.set(2, rules.get(2).withEnabled(true));
        assertEquals(java.util.Arrays.asList(2, 3, 0, 1),
                RulesListRenderer.displayOrder(rules, java.util.Locale.ENGLISH));
        assertEquals("1", rules.get(0).id());
        assertEquals("3", rules.get(2).id());
    }

    public void testMessengerDefaultsAllowInitialImport() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("defaults_test", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            assertEquals(5, store.readRules().size());
            for (Rule preset : store.readRules()) {
                assertFalse(preset.enabled());
                assertEquals("android", preset.sourcePackage());
                assertEquals(preset.name().toLowerCase(java.util.Locale.ROOT), preset.keyword());
                assertEquals("contains", preset.matchType());
                assertEquals("all", preset.mode());
                assertTrue(preset.sound() && preset.show() && preset.vibrate());
                assertEquals(15, preset.soundDuration());
                assertEquals(10, preset.cooldown());
            }
            assertTrue(store.canImportRules());
            store.prepareImport(java.util.Collections.singletonList(rule("a", "Mine", "alert", false))).apply();
            store.addMessengerDefaultsOnce();
            assertEquals(6, store.readRules().size());
            assertTrue(store.deleteRule("a", "Mine", "alert"));
            assertTrue(store.canImportRules());
            store.prepareImport(java.util.Collections.singletonList(rule("b", "Mine", "SIGNAL", false))).apply();
            assertEquals(5, store.readRules().size());
            Rule restored = store.readRules().get(0);
            assertEquals("Mine", restored.name());
            assertTrue(Rule.isDefaultId(restored.id()));
            assertFalse(store.deleteRule(restored.id(), restored.name(), restored.keyword()));
            assertTrue(store.canImportRules());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testDefaultsRespectExistingRulesAndDeletion() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("defaults_upgrade", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.writeRules(java.util.Collections.singletonList(rule("a", "Mine", "ThReEmA", true, false)));
            store.addMessengerDefaultsOnce();
            assertTrue(store.canImportRules());
            assertEquals(5, store.readRules().size());
            Rule original = store.readRules().get(0);
            assertEquals("a", original.id());
            assertTrue(original.enabled());
            assertFalse(original.sound());
            Rule added = store.readRules().get(1);
            assertFalse(store.deleteRule(added.id(), added.name(), added.keyword()));
            assertEquals("messenger.Threema", original.defaultId());
            assertFalse(store.deleteRule(original.id(), original.name(), original.keyword()));
            new Store(prefs).addMessengerDefaultsOnce();
            assertEquals(5, store.readRules().size());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testVersion43AdoptsMatchAndKeepsChannelAcrossEdits() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("defaults_v43", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            Rule old = Rule.fromJson(rule("old", "Mine", " ThReEmA ", true).toJson()
                    .put("sourcePackage", "android").put("soundUri", "content://media/custom")
                    .put("revision", 3).put("cooldown", 30).put("soundDuration", 23)
                    .put("message", "My alert").put("vibrate", false));
            store.writeRules(java.util.Arrays.asList(old, Rule.messengerDefault("Telegram"),
                    Rule.messengerDefault("WhatsApp"), Rule.messengerDefault("Signal"),
                    Rule.messengerDefault("Viber"), rule("custom", "Other", "Threema Messenger", true)));
            prefs.edit().putBoolean("messengerDefaultsAdded", true).apply();
            store.addMessengerDefaultsOnce();
            assertEquals(6, store.readRules().size());
            Rule adopted = store.readRules().get(0);
            assertEquals("messenger.Threema", adopted.defaultId());
            assertEquals(RuleChannels.id(old), RuleChannels.id(adopted));
            JSONObject settings = adopted.toJson();
            settings.remove("adoptedDefault");
            assertEquals(old.toJson().toString(), settings.toString());
            assertFalse(store.deleteRule("old", "Mine", old.keyword()));
            assertTrue(store.deleteRule("custom", "Other", "Threema Messenger"));
            RuleDraft draft = RuleDraft.fromRule(adopted);
            draft.keyword = "different";
            assertEquals(RuleSaveCoordinator.Status.SAVED,
                    RuleSaveCoordinator.save(getContext(), store, draft, adopted, "Renamed").status);
            assertTrue(store.setRuleEnabled("old", "Renamed", "different", false));
            new Store(prefs).addMessengerDefaultsOnce();
            assertEquals(5, store.readRules().size());
            assertFalse(store.deleteRule("old", "Renamed", "different"));
            assertEquals("messenger.Threema", RuleBackup.parse(RuleBackup.export(store.readRules())).get(0).id());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testEditedDefaultsRemainProtected() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("defaults_edit", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            java.util.List<Rule> rules = store.readRules();
            String id = rules.get(0).id();
            rules.set(0, rule(id, "Changed", "other", false));
            store.writeRules(rules);
            assertTrue(store.setRuleEnabled(id, "Changed", "other", true));
            assertFalse(store.deleteRule(id, "Changed", "other"));
            assertTrue(store.canImportRules());
            rules.remove(0);
            try { store.writeRules(rules); fail(); } catch (IllegalStateException expected) { }
            assertEquals(5, store.readRules().size());
            assertEquals(id, RuleBackup.parse(RuleBackup.export(store.readRules())).get(0).id());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testImportKeepsEditedAndAdoptedDefaultsAndRejectsKeywordConflict() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("import_edited", Context.MODE_PRIVATE);
        try {
            Store store = new Store(prefs);
            store.writeRules(java.util.Collections.singletonList(rule("local", "Old", "Threema", true)));
            store.addMessengerDefaultsOnce();
            java.util.List<Rule> local = store.readRules();
            Rule telegram = local.get(1);
            assertEquals("messenger.Telegram", telegram.id());
            local.set(1, Rule.fromJson(telegram.toJson().put("keyword", "mine")
                    .put("revision", 3).put("message", "Edited").put("enabled", true)));
            store.writeRules(local);
            String original = prefs.getString("rules", null);
            try {
                store.prepareImport(java.util.Arrays.asList(rule("a", "New", "unique", false),
                        rule("b", "Conflict", " MINE ", false)));
                fail("A conflict must reject the entire backup");
            } catch (IllegalArgumentException expected) { }
            assertEquals(original, prefs.getString("rules", null));
            try {
                store.prepareImport(java.util.Arrays.asList(
                        rule(telegram.id(), "Backup Telegram", "other", false),
                        rule("messenger.Signal", "Backup Signal", "mine", false)));
                fail("A different default cannot take the protected Telegram keyword");
            } catch (IllegalArgumentException expected) { }
            assertEquals(original, prefs.getString("rules", null));
            assertEquals(2, store.prepareImport(java.util.Arrays.asList(
                    rule(telegram.id(), "Backup Telegram", "other", false), Rule.messengerDefault("Threema"),
                    rule("a", "New", "unique", false))).apply());
            java.util.List<Rule> result = store.readRules();
            assertEquals(6, result.size());
            for (int i = 0; i < 2; i++)
                assertEquals(local.get(i).toJson().toString(), result.get(i).toJson().toString());
            assertEquals("unique", result.get(2).keyword());
            assertFalse(store.canImportRules());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testCorruptRulesAreNotOverwritten() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().putString("rules", "not json").commit();
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            assertFalse(store.canImportRules());
            assertFalse(store.rulesReadable());
            assertTrue(store.readRules().isEmpty());
            try {
                store.writeRules(new java.util.ArrayList<>());
                fail("Corrupt rules must not be replaced");
            } catch (IllegalStateException expected) { }
            assertEquals("not json", prefs.getString("rules", null));
        } finally {
            prefs.edit().clear().commit();
        }
    }

    public void testDefaultsDoNotOverwriteRulesWithTrailingData() {
        SharedPreferences prefs = getContext().getSharedPreferences("defaults_trailing", Context.MODE_PRIVATE);
        try {
            prefs.edit().putString("rules", "[] trailing").apply();
            Store store = new Store(prefs);
            store.addMessengerDefaultsOnce();
            assertFalse(store.rulesReadable());
            assertEquals("[] trailing", prefs.getString("rules", null));
            prefs.edit().putString("rules", "[]").apply();
            store.addMessengerDefaultsOnce();
            assertEquals(5, store.readRules().size());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testNonObjectRuleIsNotOverwritten() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_invalid_rule_test", Context.MODE_PRIVATE);
        String original = "[{\"keyword\":\"valid\"},null,42]";
        try {
            prefs.edit().putString("rules", original).commit();
            Store store = new Store(prefs);
            assertFalse(store.rulesReadable());
            try {
                store.writeRules(new java.util.ArrayList<>());
                fail("Invalid rule list must not be replaced");
            } catch (IllegalStateException expected) { }
            assertEquals(original, prefs.getString("rules", null));
        } finally {
            prefs.edit().clear().commit();
        }
    }

    public void testConcurrentStoresKeepAllHistoryEntries() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_concurrent_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?>[] workers = new Future<?>[8];
            for (int i = 0; i < workers.length; i++) {
                final int worker = i;
                workers[i] = pool.submit(() -> {
                    Store store = new Store(prefs);
                    start.await();
                    for (int j = 0; j < 10; j++)
                        store.addEvent("history", new JSONObject().put("id", worker * 10 + j), 100);
                    return null;
                });
            }
            start.countDown();
            for (Future<?> worker : workers) worker.get();
            JSONArray history = new Store(prefs).read("history");
            assertEquals(80, history.length());
            Set<Integer> ids = new HashSet<>();
            for (int i = 0; i < history.length(); i++) ids.add(history.getJSONObject(i).getInt("id"));
            assertEquals(80, ids.size());
        } finally {
            pool.shutdownNow();
            prefs.edit().clear().commit();
        }
    }

    public void testDisablingDiagnosticsRejectsLateEvent() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_diagnostic_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        try {
            Store first = new Store(prefs), second = new Store(prefs);
            first.diagnostic(true);
            second.addEvent("events", new JSONObject().put("id", 1), 50);
            first.diagnostic(false);
            second.addEvent("events", new JSONObject().put("id", 2), 50);
            assertEquals(0, first.read("events").length());
        } finally {
            prefs.edit().clear().commit();
        }
    }

    public void testInlineToggleFindsRuleByStableId() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_rule_toggle_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.writeRules(java.util.Arrays.asList(rule("first", "First", "one", true),
                    rule("second", "Second", "two", true, false)));

            assertTrue(store.setRuleEnabled("second", "Second", "two", false));

            java.util.List<Rule> rules = store.readRules();
            assertTrue(rules.get(0).enabled());
            assertFalse(rules.get(1).enabled());
            assertFalse(rules.get(1).sound());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testStaleStableIdDoesNotToggleDifferentRuleAtCapturedIndex() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_stale_toggle_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.writeRules(java.util.Collections.singletonList(rule("replacement", "New rule", "new", true)));

            assertFalse(store.setRuleEnabled("removed", "Old rule", "old", false));
            assertFalse(store.setRuleEnabled("replacement", "Old rule", "old", false));
            assertTrue(store.readRules().get(0).enabled());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testLegacyRulesAreMigratedWithoutLosingRuleSettings() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_legacy_toggle_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            JSONObject legacy = new JSONObject().put("name", "Legacy").put("keyword", "old")
                    .put("enabled", true).put("soundDuration", 12).put("soundVolume", 40);
            prefs.edit().putString("rules", new JSONArray().put(legacy).toString()).commit();
            Store store = new Store(prefs);
            assertTrue(store.rulesReadable());
            java.util.List<Rule> rules = store.readRules();
            assertEquals(1, rules.size());
            assertFalse(rules.get(0).id().isEmpty());
            assertEquals("Legacy", rules.get(0).name());
            assertEquals("old", rules.get(0).keyword());
            assertTrue(rules.get(0).enabled());
            assertEquals(12, rules.get(0).soundDuration());
            String migrated = prefs.getString("rules", "");
            assertTrue(migrated.contains(rules.get(0).id()));
            assertFalse(migrated.contains("soundVolume"));
        } finally { prefs.edit().clear().commit(); }
    }

    public void testDeleteRuleUsesStableIdInsteadOfCapturedIndex() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_rule_delete_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.writeRules(java.util.Arrays.asList(rule("first", "First", "one", true),
                    rule("second", "Second", "two", true)));

            assertTrue(store.deleteRule("second", "Second", "two"));

            java.util.List<Rule> rules = store.readRules();
            assertEquals(1, rules.size());
            assertEquals("first", rules.get(0).id());
        } finally { prefs.edit().clear().commit(); }
    }

    public void testUnreadableRulesRejectInlineToggleAndDelete() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_unreadable_rule_action_test", Context.MODE_PRIVATE);
        String original = "not json";
        try {
            prefs.edit().putString("rules", original).commit();
            Store store = new Store(prefs);
            try { store.setRuleEnabled("id", "Name", "keyword", false); fail("Unreadable rules must not be changed"); }
            catch (IllegalStateException expected) { }
            try { store.deleteRule("id", "Name", "keyword"); fail("Unreadable rules must not be changed"); }
            catch (IllegalStateException expected) { }
            assertEquals(original, prefs.getString("rules", null));
        } finally { prefs.edit().clear().commit(); }
    }

    private Rule rule(String id, String name, String keyword, boolean enabled) throws Exception {
        return Rule.fromJson(new JSONObject().put("id", id).put("name", name).put("keyword", keyword)
                .put("enabled", enabled));
    }

    private Rule rule(String id, String name, String keyword, boolean enabled, boolean sound) throws Exception {
        return Rule.fromJson(new JSONObject().put("id", id).put("name", name).put("keyword", keyword)
                .put("enabled", enabled).put("sound", sound));
    }
}
