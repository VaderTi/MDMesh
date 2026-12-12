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
    public void testCorruptRulesAreNotOverwritten() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().putString("rules", "not json").commit();
            Store store = new Store(prefs);
            assertFalse(store.rulesReadable());
            assertEquals(0, store.read("rules").length());
            try {
                store.write("rules", new JSONArray());
                fail("Corrupt rules must not be replaced");
            } catch (IllegalStateException expected) { }
            assertEquals("not json", prefs.getString("rules", null));
        } finally {
            prefs.edit().clear().commit();
        }
    }

    public void testNonObjectRuleIsNotOverwritten() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_invalid_rule_test", Context.MODE_PRIVATE);
        String original = "[{\"keyword\":\"valid\"},null,42]";
        try {
            prefs.edit().putString("rules", original).commit();
            Store store = new Store(prefs);
            assertFalse(store.rulesReadable());
            try {
                store.write("rules", new JSONArray());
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
            store.write("rules", new JSONArray()
                    .put(new JSONObject().put("id", "first").put("name", "First").put("keyword", "one").put("enabled", true))
                    .put(new JSONObject().put("id", "second").put("name", "Second").put("keyword", "two").put("enabled", true).put("sound", false)));

            assertTrue(store.setRuleEnabled("second", 0, "Second", "two", false));

            JSONArray rules = store.read("rules");
            assertTrue(rules.getJSONObject(0).getBoolean("enabled"));
            assertFalse(rules.getJSONObject(1).getBoolean("enabled"));
            assertFalse(rules.getJSONObject(1).getBoolean("sound"));
        } finally { prefs.edit().clear().commit(); }
    }

    public void testStaleStableIdDoesNotToggleDifferentRuleAtCapturedIndex() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_stale_toggle_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.write("rules", new JSONArray().put(new JSONObject()
                    .put("id", "replacement").put("name", "New rule").put("keyword", "new").put("enabled", true)));

            assertFalse(store.setRuleEnabled("removed", 0, "Old rule", "old", false));
            assertFalse(store.setRuleEnabled("replacement", 0, "Old rule", "old", false));
            assertTrue(store.read("rules").getJSONObject(0).getBoolean("enabled"));
        } finally { prefs.edit().clear().commit(); }
    }

    public void testLegacyRuleFallbackRequiresMatchingIdentity() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_legacy_toggle_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.write("rules", new JSONArray().put(new JSONObject()
                    .put("name", "Legacy").put("keyword", "old").put("enabled", true)));

            assertFalse(store.setRuleEnabled("", 0, "Different", "old", false));
            assertTrue(store.read("rules").getJSONObject(0).getBoolean("enabled"));
            assertTrue(store.setRuleEnabled("", 0, "Legacy", "old", false));
            assertFalse(store.read("rules").getJSONObject(0).getBoolean("enabled"));
        } finally { prefs.edit().clear().commit(); }
    }

    public void testDeleteRuleUsesStableIdInsteadOfCapturedIndex() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_rule_delete_test", Context.MODE_PRIVATE);
        try {
            prefs.edit().clear().commit();
            Store store = new Store(prefs);
            store.write("rules", new JSONArray()
                    .put(new JSONObject().put("id", "first").put("name", "First").put("keyword", "one"))
                    .put(new JSONObject().put("id", "second").put("name", "Second").put("keyword", "two")));

            assertTrue(store.deleteRule("second", 0, "Second", "two"));

            JSONArray rules = store.read("rules");
            assertEquals(1, rules.length());
            assertEquals("first", rules.getJSONObject(0).getString("id"));
        } finally { prefs.edit().clear().commit(); }
    }

    public void testUnreadableRulesRejectInlineToggleAndDelete() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences("store_unreadable_rule_action_test", Context.MODE_PRIVATE);
        String original = "not json";
        try {
            prefs.edit().putString("rules", original).commit();
            Store store = new Store(prefs);
            try { store.setRuleEnabled("id", 0, "Name", "keyword", false); fail("Unreadable rules must not be changed"); }
            catch (IllegalStateException expected) { }
            try { store.deleteRule("id", 0, "Name", "keyword"); fail("Unreadable rules must not be changed"); }
            catch (IllegalStateException expected) { }
            assertEquals(original, prefs.getString("rules", null));
        } finally { prefs.edit().clear().commit(); }
    }
}
