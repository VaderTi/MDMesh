package com.mdmesh.notificationrules;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.UUID;

/** Persists a validated editor draft and synchronizes its notification channel. */
final class RuleSaveCoordinator {
    enum Status { SAVED, DUPLICATE_KEYWORD, RULE_NOT_FOUND }

    static final class Result {
        final Status status;
        final boolean channelUpdated;

        private Result(Status status, boolean channelUpdated) {
            this.status = status;
            this.channelUpdated = channelUpdated;
        }
    }

    private RuleSaveCoordinator() { }

    static Result save(Context context, Store store, RuleDraft draft,
                       Rule originalRule, String validatedName) throws JSONException {
        boolean channelChanged = originalRule == null
                || originalRule.vibrate() != draft.vibrate;
        int revision = originalRule == null ? 1
                : originalRule.revision() + (channelChanged ? 1 : 0);
        if (draft.id.isEmpty()) draft.id = UUID.randomUUID().toString();
        draft.name = validatedName;
        draft.revision = revision;

        List<Rule> rules = store.readRules();
        int existingIndex = -1;
        String originalId = originalRule == null ? "" : originalRule.id();
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).id().equals(originalId)) existingIndex = i;
        }
        if (originalRule != null && existingIndex < 0)
            return new Result(Status.RULE_NOT_FOUND, false);
        if (DuplicateRuleText.existsForRules(rules, draft.keyword, existingIndex))
            return new Result(Status.DUPLICATE_KEYWORD, false);

        JSONObject data = draft.toJson();
        if (originalRule != null && originalRule.isDefault() && !Rule.isDefaultId(originalRule.id()))
            data.put("adoptedDefault", originalRule.defaultId());
        Rule updatedRule = Rule.fromJson(data);
        if (existingIndex < 0) rules.add(updatedRule);
        else rules.set(existingIndex, updatedRule);
        store.writeRules(rules);

        boolean channelUpdated = true;
        try {
            JSONObject savedRule = updatedRule.toJson();
            if (updatedRule.show()) RuleChannels.ensure(context, savedRule);
            else RuleChannels.syncExisting(context, savedRule);
        } catch (RuntimeException e) {
            channelUpdated = false;
            android.util.Log.w("NotificationRules", "Cannot update rule channel", e);
        }
        return new Result(Status.SAVED, channelUpdated);
    }
}
