package com.mdmesh.notificationrules;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.widget.EditText;
import java.util.ArrayList;

public final class NotificationNavigationTest extends InstrumentationTestCase {
    public void testNotificationOpensRuleAndRecreationKeepsDraft() throws Throwable {
        Instrumentation instrumentation = getInstrumentation();
        Intent intent = MainActivity.ruleIntent(instrumentation.getTargetContext(), "messenger.Signal")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = instrumentation.startActivitySync(intent);
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(MainActivity.class.getName(), null, false);
        Activity restored = null;
        try {
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                assertFalse(activity.getIntent().hasExtra(MainActivity.EXTRA_OPEN_RULE_ID));
                nameField(activity, "Signal").setText("Unsaved draft");
                activity.recreate();
            });
            restored = monitor.waitForActivityWithTimeout(5000);
            assertNotNull(restored);
            instrumentation.waitForIdleSync();
            Activity current = restored;
            runTestOnUiThread(() -> assertNotNull(nameField(current, "Unsaved draft")));
        } finally {
            instrumentation.removeMonitor(monitor);
            Activity current = restored == null ? activity : restored;
            runTestOnUiThread(current::finish);
        }
    }

    private EditText nameField(Activity activity, String text) {
        ArrayList<View> matches = new ArrayList<>();
        activity.getWindow().getDecorView().findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        for (View view : matches) if (view instanceof EditText) return (EditText) view;
        throw new AssertionError("Rule name field not found");
    }
}
