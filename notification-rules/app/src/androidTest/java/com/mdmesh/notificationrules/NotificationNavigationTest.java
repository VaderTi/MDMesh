package com.mdmesh.notificationrules;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import com.google.android.material.textfield.TextInputLayout;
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
                fieldWithText(activity, "Signal").setText("Unsaved draft");
                activity.recreate();
            });
            restored = monitor.waitForActivityWithTimeout(5000);
            assertNotNull(restored);
            instrumentation.waitForIdleSync();
            Activity current = restored;
            runTestOnUiThread(() -> assertNotNull(fieldWithText(current, "Unsaved draft")));
        } finally {
            instrumentation.removeMonitor(monitor);
            Activity current = restored == null ? activity : restored;
            runTestOnUiThread(current::finish);
        }
    }

    public void testDuplicateBlocksDoneImmediatelyAndClearsOnCorrection() throws Throwable {
        Instrumentation instrumentation = getInstrumentation();
        Intent intent = MainActivity.ruleIntent(instrumentation.getTargetContext(), "messenger.Signal")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = instrumentation.startActivitySync(intent);
        try {
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                clickText(activity, R.string.trigger_section);
                EditText keyword = fieldWithText(activity, "signal");
                TextInputLayout field = (TextInputLayout) keyword.getTag();
                View done = itemWithText(activity, R.string.done);
                assertTrue(done.isEnabled());
                keyword.setText("  tEleGraM ");
                assertFalse(done.isEnabled());
                assertEquals(activity.getString(R.string.duplicate_rule_text), field.getError());
                keyword.setText("Signal");
                assertTrue(done.isEnabled());
                assertNull(field.getError());
            });
        } finally {
            runTestOnUiThread(activity::finish);
        }
    }

    public void testBackKeepsValidTriggerInDraftAndCanDiscardDuplicate() throws Throwable {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        Instrumentation instrumentation = getInstrumentation();
        Intent intent = MainActivity.ruleIntent(instrumentation.getTargetContext(), "messenger.Signal")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(intent);
        try {
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                clickText(activity, R.string.trigger_section);
                fieldWithText(activity, "signal").setText("Draft keyword");
                activity.getOnBackPressedDispatcher().onBackPressed();
                clickDialogButton(activity, android.R.id.button1, R.string.apply_section);
            });
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                clickText(activity, R.string.trigger_section);
                fieldWithText(activity, "Draft keyword").setText("telegram");
                activity.getOnBackPressedDispatcher().onBackPressed();
                clickDialogButton(activity, android.R.id.button2, R.string.discard_section);
            });
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                clickText(activity, R.string.trigger_section);
                assertNotNull(fieldWithText(activity, "Draft keyword"));
            });
        } finally {
            runTestOnUiThread(activity::finish);
        }
    }

    public void testActionsBackAllowsCorrectionAndLeavesUnchangedFormImmediately() throws Throwable {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        Instrumentation instrumentation = getInstrumentation();
        Intent intent = MainActivity.ruleIntent(instrumentation.getTargetContext(), "messenger.Signal")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(intent);
        try {
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                clickText(activity, R.string.actions_section);
                fieldWithText(activity, "15").setText("121");
                activity.getOnBackPressedDispatcher().onBackPressed();
                clickDialogButton(activity, android.R.id.button1, R.string.continue_editing);
            });
            instrumentation.waitForIdleSync();
            runTestOnUiThread(() -> {
                fieldWithText(activity, "121").setText("15");
                activity.getOnBackPressedDispatcher().onBackPressed();
                assertNotNull(itemWithText(activity, R.string.actions_section));
            });
        } finally {
            runTestOnUiThread(activity::finish);
        }
    }

    @android.annotation.TargetApi(29)
    private static void clickDialogButton(Activity activity, int id, int label) {
        for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
            TextView button = root.findViewById(id);
            if (button != null && activity.getString(label).contentEquals(button.getText())) {
                assertTrue(button.performClick());
                return;
            }
        }
        fail("Missing dialog button " + activity.getString(label));
    }

    static void clickText(Activity activity, int resId) {
        View view = itemWithText(activity, resId);
        while (!view.isClickable() && view.getParent() instanceof View) view = (View) view.getParent();
        assertTrue(view.isEnabled());
        assertTrue(view.performClick());
    }

    static View itemWithText(Activity activity, int resId) {
        String text = activity.getString(resId);
        ArrayList<View> matches = new ArrayList<>();
        activity.getWindow().getDecorView().findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        for (View view : matches)
            if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
        throw new AssertionError("Missing text: " + text);
    }

    static EditText fieldWithText(Activity activity, String text) {
        ArrayList<View> matches = new ArrayList<>();
        activity.getWindow().getDecorView().findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        for (View view : matches) if (view instanceof EditText) return (EditText) view;
        throw new AssertionError("Missing editor field: " + text);
    }
}
