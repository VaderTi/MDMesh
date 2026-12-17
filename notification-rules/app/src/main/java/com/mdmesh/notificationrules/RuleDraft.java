package com.mdmesh.notificationrules;

import org.json.JSONException;
import org.json.JSONObject;

/** Mutable, typed values for an in-progress rule. Null message means it has not been entered yet. */
final class RuleDraft {
    String id = "";
    String name = "";
    String keyword = "";
    String sourcePackage = "";
    String message;
    String soundUri = "";
    String matchType = "contains";
    String mode = Rule.DEFAULT_MODE;
    boolean enabled = true;
    boolean sound = true;
    boolean vibrate = true;
    boolean show = true;
    int cooldown = 10;
    int soundDuration = SignalDuration.DEFAULT_SECONDS;
    int revision = 1;

    static RuleDraft fromSample(JSONObject sample) {
        RuleDraft draft = new RuleDraft();
        if (sample != null) draft.sourcePackage = sample.optString("package", "");
        return draft;
    }

    static RuleDraft fromRule(Rule rule) {
        RuleDraft draft = new RuleDraft();
        draft.id = rule.id();
        draft.name = rule.name();
        draft.keyword = rule.keyword();
        draft.sourcePackage = rule.sourcePackage();
        draft.message = rule.message();
        draft.soundUri = rule.soundUri();
        draft.matchType = rule.matchType();
        draft.mode = rule.mode();
        draft.enabled = rule.enabled();
        draft.sound = rule.sound();
        draft.vibrate = rule.vibrate();
        draft.show = rule.show();
        draft.cooldown = rule.cooldown();
        draft.soundDuration = rule.soundDuration();
        draft.revision = rule.revision();
        return draft;
    }

    static RuleDraft fromSnapshotJson(JSONObject json) {
        RuleDraft draft = new RuleDraft();
        draft.id = json.optString("id", "");
        draft.name = json.optString("name", "");
        draft.keyword = json.optString("keyword", "");
        draft.sourcePackage = json.optString("sourcePackage", "");
        draft.message = json.has("message") && !json.isNull("message")
                ? json.optString("message", "") : null;
        draft.soundUri = json.optString("soundUri", "");
        draft.matchType = json.optString("matchType", "contains");
        draft.mode = json.optString("mode", Rule.DEFAULT_MODE);
        draft.enabled = json.optBoolean("enabled", true);
        draft.sound = json.optBoolean("sound", true);
        draft.vibrate = json.optBoolean("vibrate", true);
        draft.show = json.optBoolean("show", true);
        draft.cooldown = json.optInt("cooldown", 10);
        draft.soundDuration = json.optInt("soundDuration", SignalDuration.DEFAULT_SECONDS);
        draft.revision = json.optInt("revision", 1);
        return draft;
    }

    String messageOr(String fallback) { return message == null ? fallback : message; }

    JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        if (!id.isEmpty()) json.put("id", id);
        json.put("name", name).put("keyword", keyword).put("sourcePackage", sourcePackage);
        if (message != null) json.put("message", message);
        return json.put("soundUri", soundUri).put("matchType", matchType).put("mode", mode)
                .put("enabled", enabled).put("sound", sound).put("vibrate", vibrate).put("show", show)
                .put("cooldown", cooldown).put("soundDuration", soundDuration).put("revision", revision);
    }
}
