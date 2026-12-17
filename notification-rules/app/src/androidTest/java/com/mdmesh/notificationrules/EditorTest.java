package com.mdmesh.notificationrules;

import android.content.Intent;
import android.test.AndroidTestCase;
import org.json.JSONObject;
import java.util.Arrays;

public final class EditorTest extends AndroidTestCase {
    public void testNotificationRequestIsPrivateAndConsumedOnce() throws Exception {
        Intent notification = MainActivity.ruleIntent(getContext(), "messenger.Signal");
        assertFalse(getContext().getPackageManager().getActivityInfo(notification.getComponent(), 0).exported);
        Intent launcher = new Intent(notification).setClass(getContext(), MainActivity.class);
        assertNull(MainActivity.consumeRuleId(getContext(), launcher));
        Intent history = new Intent(notification).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY);
        assertNull(MainActivity.consumeRuleId(getContext(), history));
        assertEquals("messenger.Signal", MainActivity.consumeRuleId(getContext(), notification));
        assertNull(MainActivity.consumeRuleId(getContext(), notification));
        assertNull(MainActivity.consumeRuleId(getContext(), MainActivity.ruleIntent(getContext(), " ")));
    }

    public void testSampleChoosesPackageWithoutUsingPrivateTextAsKeyword() throws Exception {
        JSONObject sample = new JSONObject().put("package", "android").put("text", "private");
        RuleDraft draft = RuleDraft.fromSample(sample);
        assertEquals("android", draft.sourcePackage);
        assertEquals("", draft.keyword);
        assertEquals("android", RuleDraft.fromSnapshotJson(draft.toJson()).sourcePackage);
        assertEquals("", RuleDraft.fromSample(null).sourcePackage);
    }

    public void testSourceLabelsDisambiguateBuiltInChoices() {
        String[] labels = SourceAppCatalog.labels(Arrays.asList(
                new SourceAppCatalog.Option("", "All apps"),
                new SourceAppCatalog.Option("com.example", "All apps")));
        assertEquals("All apps", labels[0]);
        assertEquals("All apps (com.example)", labels[1]);
    }
}
