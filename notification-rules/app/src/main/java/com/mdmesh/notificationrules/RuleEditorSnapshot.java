package com.mdmesh.notificationrules;

import android.net.Uri;
import android.os.Bundle;

import org.json.JSONObject;

/** Data-only representation of the editor state persisted across Activity recreation. */
final class RuleEditorSnapshot {
    final RuleDraft draft;
    final Rule originalRule;
    final JSONObject sampleEvent;
    final int ruleIndex;
    final Uri chosenSound;
    final String screenName;
    final Bundle form;

    private RuleEditorSnapshot(RuleDraft draft, Rule originalRule, JSONObject sampleEvent,
                               int ruleIndex, Uri chosenSound, String screenName, Bundle form) {
        this.draft = draft;
        this.originalRule = originalRule;
        this.sampleEvent = sampleEvent;
        this.ruleIndex = ruleIndex;
        this.chosenSound = chosenSound;
        this.screenName = screenName;
        this.form = form;
    }

    static RuleEditorSnapshot read(Bundle state, String defaultScreenName) throws Exception {
        RuleDraft draft = RuleDraft.fromSnapshotJson(new JSONObject(state.getString("draft")));
        Rule originalRule = state.containsKey("originalRule")
                ? Rule.fromJson(new JSONObject(state.getString("originalRule"))) : null;
        JSONObject sampleEvent = state.containsKey("sampleEvent")
                ? new JSONObject(state.getString("sampleEvent")) : null;
        String soundUri = state.getString("chosenSound");
        return new RuleEditorSnapshot(draft, originalRule, sampleEvent,
                state.getInt("ruleIndex", -1), soundUri == null ? null : Uri.parse(soundUri),
                state.getString("editorScreen", defaultScreenName), state.getBundle("editorForm"));
    }

    static void write(Bundle state, RuleDraft draft, Rule originalRule, JSONObject sampleEvent,
                      int ruleIndex, Uri chosenSound, String screenName, Bundle form) {
        try { state.putString("draft", draft.toJson().toString()); }
        catch (org.json.JSONException e) { throw new IllegalStateException(e); }
        if (originalRule != null) {
            try { state.putString("originalRule", originalRule.toJson().toString()); }
            catch (org.json.JSONException e) { throw new IllegalStateException(e); }
        }
        if (sampleEvent != null) state.putString("sampleEvent", sampleEvent.toString());
        state.putInt("ruleIndex", ruleIndex);
        state.putString("editorScreen", screenName);
        if (chosenSound != null) state.putString("chosenSound", chosenSound.toString());
        if (form != null) state.putBundle("editorForm", form);
    }
}
