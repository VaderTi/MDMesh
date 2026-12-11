package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Store {
    private final SharedPreferences prefs;
    Store(Context context) { prefs = context.getSharedPreferences("rules", Context.MODE_PRIVATE); }
    synchronized JSONArray read(String key) {
        try { return new JSONArray(prefs.getString(key, "[]")); }
        catch (JSONException e) { return new JSONArray(); }
    }
    synchronized void write(String key, JSONArray value) { prefs.edit().putString(key, value.toString()).apply(); }
    synchronized void addEvent(String key, JSONObject event, int limit) {
        JSONArray old = read(key), next = new JSONArray();
        next.put(event);
        for (int i = 0; i < old.length() && next.length() < limit; i++) next.put(old.optJSONObject(i));
        write(key, next);
    }
    boolean diagnostic() { return prefs.getBoolean("diagnostic", false); }
    void diagnostic(boolean enabled) { prefs.edit().putBoolean("diagnostic", enabled).apply(); if (!enabled) write("events", new JSONArray()); }
}
