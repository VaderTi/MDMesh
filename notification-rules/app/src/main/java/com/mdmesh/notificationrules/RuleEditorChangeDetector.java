package com.mdmesh.notificationrules;

import android.os.Bundle;

import org.json.JSONObject;

/** Compares editor drafts and live form snapshots without owning UI or navigation state. */
final class RuleEditorChangeDetector {
    private RuleEditorChangeDetector() { }

    static boolean hasRuleChanges(RuleDraft draft, Rule originalRule,
                                  String currentName, String defaultMessage) {
        if (draft == null) return false;
        if (originalRule == null) {
            return !currentName.isEmpty() || !draft.keyword.trim().isEmpty()
                    || !draft.sourcePackage.isEmpty()
                    || !draft.matchType.equals("contains")
                    || !draft.mode.equals(Rule.DEFAULT_MODE)
                    || draft.cooldown != 10 || !draft.enabled || !draft.sound
                    || !draft.vibrate || !draft.show
                    || !draft.messageOr(defaultMessage).equals(defaultMessage)
                    || !draft.soundUri.isEmpty()
                    || draft.soundDuration != SignalDuration.DEFAULT_SECONDS;
        }
        if (!currentName.equals(originalRule.name().trim())) return true;
        return !draft.keyword.equals(originalRule.keyword())
                || !draft.sourcePackage.equals(originalRule.sourcePackage())
                || !draft.matchType.equals(originalRule.matchType())
                || !draft.mode.equals(originalRule.mode())
                || draft.cooldown != originalRule.cooldown()
                || draft.enabled != originalRule.enabled()
                || draft.sound != originalRule.sound()
                || draft.vibrate != originalRule.vibrate()
                || draft.show != originalRule.show()
                || !draft.messageOr(defaultMessage).equals(originalRule.message())
                || !draft.soundUri.equals(originalRule.soundUri())
                || draft.soundDuration
                != originalRule.soundDuration();
    }

    static boolean hasPendingTriggerChanges(RuleDraft draft, Bundle form,
                                            String[] matchTypes, String[] modes) {
        if (!form.getString("sourcePackage", "").equals(draft.sourcePackage)) return true;
        if (!form.getString("keyword", "").trim().equals(draft.keyword.trim())) return true;
        int matchIndex = form.getInt("matchType", -1);
        int modeIndex = form.getInt("mode", -1);
        if (matchIndex < 0 || matchIndex >= matchTypes.length
                || !matchTypes[matchIndex].equals(draft.matchType)) return true;
        if (modeIndex < 0 || modeIndex >= modes.length
                || !modes[modeIndex].equals(draft.mode)) return true;
        try { return Integer.parseInt(form.getString("cooldown", "")) != draft.cooldown; }
        catch (NumberFormatException e) { return true; }
    }

    static boolean hasPendingActionsChanges(RuleDraft draft, Bundle form,
                                            String currentSoundUri, String defaultMessage) {
        if (form.getBoolean("sound", true) != draft.sound
                || form.getBoolean("vibration", true) != draft.vibrate
                || form.getBoolean("show", true) != draft.show
                || !form.getString("message", "").equals(draft.messageOr(defaultMessage))) return true;
        try {
            if (Integer.parseInt(form.getString("duration", ""))
                    != draft.soundDuration) return true;
        } catch (NumberFormatException e) { return true; }
        return !currentSoundUri.equals(draft.soundUri);
    }
}
