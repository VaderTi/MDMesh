package com.mdmesh.notificationrules;

import android.Manifest;
import android.app.NotificationManager;
import android.app.NotificationChannel;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.RingtoneManager;
import android.media.Ringtone;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.graphics.Typeface;
import android.content.res.Configuration;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textview.MaterialTextView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public final class MainActivity extends AppCompatActivity {
    static final String EXTRA_OPEN_RULE_ID = "rule_id";
    static final String EXTRA_STOP_SIGNAL = "stop_signal";

    private enum Screen { HOME, RULES, EVENTS, HISTORY, EDIT, TRIGGER, ACTIONS }

    private Store store;
    private LinearLayout page;
    private Uri chosenSound;
    private TextView soundLabel;
    private static final String[] MATCH_TYPES = {"contains", "exact", "starts", "ends"};
    private static final String[] TRIGGER_MODES = {Rule.MODE_ALL, Rule.MODE_CHANGED, Rule.MODE_NEW};
    private SoundPlayer previewPlayer;
    private int BACKGROUND;
    private int INK;
    private int MUTED;
    private Screen screen = Screen.HOME;
    private RuleDraft draft;
    private Rule originalRule;
    private JSONObject sampleEvent;
    private int ruleIndex = -1;
    private EditText draftName;
    private java.util.function.Consumer<Bundle> saveForm;
    private MaterialButton sectionDone;
    private Bundle restoredForm;
    private LinearLayout rootContainer;
    private ScrollView pageScroll;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        BACKGROUND = colorFromAttr(com.google.android.material.R.attr.colorSurface);
        INK = colorFromAttr(com.google.android.material.R.attr.colorOnSurface);
        MUTED = colorFromAttr(com.google.android.material.R.attr.colorOnSurfaceVariant);
        getWindow().setStatusBarColor(BACKGROUND); getWindow().setNavigationBarColor(BACKGROUND);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        boolean lightTheme = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
        int systemUi = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (lightTheme) systemUi |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        getWindow().getDecorView().setSystemUiVisibility(systemUi);
        store = new Store(this); previewPlayer = new SoundPlayer(this);
        store.addMessengerDefaultsOnce();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (screen == Screen.TRIGGER || screen == Screen.ACTIONS) leaveSection();
                else if (screen == Screen.EDIT) discardEditor();
                else if (screen != Screen.HOME) showHome();
                else finish();
            }
        });
        if (state == null) {
            if (!handleNotificationIntent(getIntent())) showHome();
        } else if (!restoreEditor(state)) {
            switch (state.getString("screen", "")) {
                case "RULES": showRules(); break;
                case "EVENTS": showEvents(); break;
                case "HISTORY": showHistory(); break;
                default: showHome();
            }
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleNotificationIntent(intent) && homeVisible) showHome();
    }

    private static ComponentName notificationComponent(Context context) {
        return new ComponentName(context, MainActivity.class.getPackage().getName() + ".RuleNotification");
    }

    static Intent ruleIntent(Context context, String ruleId) {
        return new Intent().setComponent(notificationComponent(context))
                .putExtra(EXTRA_OPEN_RULE_ID, ruleId).putExtra(EXTRA_STOP_SIGNAL, true);
    }

    static String consumeRuleId(Context context, Intent intent) {
        if (intent == null || !notificationComponent(context).equals(intent.getComponent())
                || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null;
        String id = intent.getStringExtra(EXTRA_OPEN_RULE_ID);
        intent.removeExtra(EXTRA_OPEN_RULE_ID);
        return id == null || id.trim().isEmpty() ? null : id;
    }

    private boolean handleNotificationIntent(Intent intent) {
        String ruleId = consumeRuleId(this, intent);
        if (ruleId == null) return false;
        if (intent.getBooleanExtra(EXTRA_STOP_SIGNAL, false)) NotificationMonitor.stopSignalForRule(this, ruleId);
        openRuleFromNotification(ruleId);
        return true;
    }

    private void openRuleFromNotification(String ruleId) {
        if (draft != null && (hasEditorChanges() || hasPendingEditorFormChanges())) {
            new MaterialAlertDialogBuilder(this).setMessage(R.string.discard_rule_confirm)
                    .setNegativeButton(R.string.continue_editing, null)
                    .setPositiveButton(R.string.close, (dialog, which) -> {
                        previewPlayer.stop(); draft = null;
                        openRuleById(ruleId);
                    }).show();
            return;
        }
        openRuleById(ruleId);
    }

    private void openRuleById(String ruleId) {
        if (ruleId == null || !store.rulesReadable()) {
            showHome(); toast(getString(R.string.rules_unreadable)); return;
        }
        List<Rule> rules = store.readRules();
        for (int i = 0; i < rules.size(); i++) {
            Rule rule = rules.get(i);
            if (rule.id().equals(ruleId)) { editRule(rule, i, null); return; }
        }
        showHome(); toast(getString(R.string.rule_not_found));
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("screen", screen.name());
        if (draft == null || (screen != Screen.EDIT && screen != Screen.TRIGGER && screen != Screen.ACTIONS)) return;
        if (screen == Screen.EDIT && draftName != null) draft.name = draftName.getText().toString();
        Bundle form = null;
        if (saveForm != null) { form = new Bundle(); saveForm.accept(form); }
        RuleEditorSnapshot.write(state, draft, originalRule, sampleEvent, ruleIndex,
                chosenSound, screen.name(), form);
    }
    private boolean restoreEditor(Bundle state) {
        if (state == null || !state.containsKey("draft")) return false;
        try {
            RuleEditorSnapshot snapshot = RuleEditorSnapshot.read(state, Screen.EDIT.name());
            draft = snapshot.draft;
            originalRule = snapshot.originalRule;
            sampleEvent = snapshot.sampleEvent;
            ruleIndex = snapshot.ruleIndex;
            chosenSound = snapshot.chosenSound;
            restoredForm = snapshot.form;
            Screen previousScreen;
            String savedScreen = snapshot.screenName;
            try { previousScreen = savedScreen == null ? Screen.EDIT : Screen.valueOf(savedScreen); }
            catch (IllegalArgumentException e) { previousScreen = Screen.EDIT; }
            if (previousScreen == Screen.TRIGGER) showTriggerEditor();
            else if (previousScreen == Screen.ACTIONS) showActionsEditor();
            else showRuleEditor();
            return true;
        } catch (Exception e) { draft = null; return false; }
    }
    @Override protected void onStop() { previewPlayer.stop(); super.onStop(); }
    @Override protected void onResume() {
        super.onResume();
        if (page != null && homeVisible) showHome();
        else if (screen == Screen.EVENTS) showEvents();
    }
    private boolean homeVisible;
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private int colorFromAttr(int attr) { TypedValue value = new TypedValue(); getTheme().resolveAttribute(attr, value, true); return value.data; }
    private void layout(String title, boolean home) {
        saveForm = null;
        sectionDone = null;
        homeVisible = home;
        if (home) screen = Screen.HOME;
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(BACKGROUND);
        rootContainer = root;
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                top = safe.top; bottom = Math.max(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom); left = safe.left; right = safe.right;
            } else { top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom(); left = insets.getSystemWindowInsetLeft(); right = insets.getSystemWindowInsetRight(); }
            view.setPadding(left, top, right, bottom);
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        pageScroll = scroll;
        scroll.setFillViewport(true); scroll.setClipToPadding(false);
        page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(20), dp(20), dp(20), dp(32));
        scroll.addView(page); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1)); setContentView(root); root.requestApplyInsets();
        MaterialTextView heading = new MaterialTextView(this); heading.setText(title); heading.setTextColor(INK); heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD); heading.setTextSize(26); heading.setPadding(0, dp(2), 0, dp(14)); page.addView(heading);
    }
    private void beginIndependentListScroll() {
        Configuration config = getResources().getConfiguration();
        if (config.screenHeightDp < 600 || config.fontScale > 1.2f) return;
        LinearLayout fixedContent = page;
        ScrollView originalScroll = pageScroll;
        View toolbar = fixedContent.getChildAt(0);
        if (toolbar != null) fixedContent.removeViewAt(0);
        fixedContent.setPadding(dp(20), dp(4), dp(20), dp(8));
        originalScroll.removeView(fixedContent);
        rootContainer.removeView(originalScroll);

        if (toolbar != null) {
            toolbar.setPadding(dp(20), dp(20), dp(20), 0);
            rootContainer.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        }
        // Keep the toolbar and screen controls fixed while only the event cards scroll.
        rootContainer.addView(fixedContent, new LinearLayout.LayoutParams(-1, -2));

        ScrollView listScroll = new ScrollView(this);
        listScroll.setFillViewport(false);
        listScroll.setClipToPadding(false);
        LinearLayout listContent = new LinearLayout(this);
        listContent.setOrientation(LinearLayout.VERTICAL);
        listContent.setPadding(dp(20), dp(4), dp(20), dp(20));
        listScroll.addView(listContent);
        rootContainer.addView(listScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        page = listContent;
        pageScroll = listScroll;
    }
    private void backNavigation(Runnable action) {
        backNavigation(action, null);
    }
    private void backNavigation(Runnable action, Runnable clearAction) {
        if (page == null || page.getChildCount() == 0) return;
        View heading = page.getChildAt(0);
        page.removeViewAt(0);
        heading.setPadding(0, 0, 0, 0);
        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL); toolbar.setGravity(Gravity.CENTER_VERTICAL);
        MaterialButton back = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        back.setIconResource(R.drawable.ic_arrow_back); back.setIconSize(dp(20));
        back.setIconTint(android.content.res.ColorStateList.valueOf(INK));
        back.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START); back.setIconPadding(0);
        back.setCornerRadius(dp(16)); back.setInsetTop(0); back.setInsetBottom(0);
        back.setContentDescription(getString(R.string.back)); back.setMinWidth(dp(48)); back.setMinHeight(dp(48));
        back.setPadding(0, 0, 0, 0);
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        titleParams.setMarginStart(dp(12));
        if (clearAction != null) titleParams.setMarginEnd(dp(8));
        toolbar.addView(heading, titleParams);
        if (clearAction != null) {
            MaterialButton clear = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            clear.setIconResource(R.drawable.ic_delete); clear.setIconSize(dp(20));
            clear.setIconTint(android.content.res.ColorStateList.valueOf(INK));
            clear.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START); clear.setIconPadding(0);
            clear.setCornerRadius(dp(16)); clear.setInsetTop(0); clear.setInsetBottom(0);
            clear.setContentDescription(getString(R.string.clear)); clear.setMinWidth(dp(48)); clear.setMinHeight(dp(48));
            clear.setPadding(0, 0, 0, 0);
            toolbar.addView(clear, new LinearLayout.LayoutParams(dp(48), dp(48)));
            clear.setOnClickListener(v -> clearAction.run());
        }
        page.addView(toolbar, 0); back.setOnClickListener(v -> action.run());
    }
    private TextView text(String value) { TextView t = new MaterialTextView(this); t.setText(value); t.setTextColor(MUTED); t.setTextSize(15); t.setLineSpacing(dp(3), 1); t.setPadding(0, dp(8), 0, dp(12)); page.addView(t); return t; }
    private void sectionHeading(String value) {
        MaterialTextView heading = new MaterialTextView(this);
        heading.setText(value); heading.setTextColor(INK); heading.setTextSize(18);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD); heading.setPadding(0, dp(18), 0, dp(4));
        heading.setAccessibilityHeading(true);
        page.addView(heading);
    }
    private MaterialButton button(String title, Runnable action) { return button(title, action, 0); }
    private MaterialButton button(String title, Runnable action, int icon) {
        boolean primary = title.equals(getString(R.string.add_rule)) || title.equals(getString(R.string.save)) || title.equals(getString(R.string.done));
        int style = primary ? com.google.android.material.R.attr.materialButtonStyle : com.google.android.material.R.attr.materialButtonOutlinedStyle;
        MaterialButton b = new MaterialButton(this, null, style); b.setText(title); b.setAllCaps(false); b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD); b.setGravity(Gravity.CENTER); b.setMinHeight(dp(48));
        b.setCornerRadius(dp(14)); b.setPadding(dp(12), dp(4), dp(12), dp(4));
        styleButton(b, icon);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2); p.setMargins(0, dp(2), 0, dp(4)); page.addView(b, p); b.setOnClickListener(v -> action.run());
        return b;
    }
    private void backupButtons(boolean canImport) {
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2); rowParams.setMargins(0, dp(4), 0, dp(6));
        page.addView(row, rowParams);
        String[] titles = {getString(R.string.export_rules), getString(R.string.import_rules)};
        Runnable[] actions = {this::exportRules, this::importRules};
        for (int i = 0; i < titles.length; i++) {
            MaterialButton b = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            b.setText(titles[i]); b.setAllCaps(false); b.setTextSize(14); b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            b.setGravity(Gravity.CENTER); b.setMinHeight(dp(48)); b.setCornerRadius(dp(14));
            b.setPadding(dp(6), dp(4), dp(6), dp(4));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1); if (i == 0) p.setMarginEnd(dp(8));
            b.setEnabled(i == 0 || canImport);
            row.addView(b, p); final Runnable action = actions[i]; b.setOnClickListener(v -> action.run());
        }
    }
    private void styleButton(MaterialButton button, int icon) {
        if (icon == 0) return;
        button.setIconResource(icon); button.setIconSize(dp(18)); button.setIconPadding(dp(8));
        button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        button.setIconTint(button.getTextColors());
    }
    private void card(String title, String detail, Runnable action) {
        RuleViews.addCard(this, page, title, detail, action, INK, MUTED);
    }
    private boolean hasInputError(EditText field) {
        Object tag = field.getTag();
        return tag instanceof com.google.android.material.textfield.TextInputLayout
                && ((com.google.android.material.textfield.TextInputLayout) tag).getError() != null;
    }
    private boolean isTriggerFormValid(EditText keyword) {
        String value = keyword.getText().toString().trim();
        return !value.isEmpty()
                && value.codePointCount(0, value.length()) <= RuleLimits.MAX_KEYWORD_LENGTH
                && !hasInputError(keyword);
    }
    private boolean isActionsFormValid(MaterialSwitch sound, MaterialSwitch vibration,
                                       MaterialSwitch notification, EditText message, EditText duration) {
        String messageValue = message.getText().toString();
        return (sound.isChecked() || vibration.isChecked() || notification.isChecked())
                && messageValue.codePointCount(0, messageValue.length()) <= RuleLimits.MAX_MESSAGE_LENGTH
                && !hasInputError(message)
                && isValidDuration(duration.getText().toString())
                && !hasInputError(duration);
    }
    private boolean isValidDuration(String value) {
        try { return SignalDuration.isValid(Integer.parseInt(value)); }
        catch (NumberFormatException e) { return false; }
    }
    private boolean canSaveRule(EditText nameField) {
        if (draft == null || !store.rulesReadable()) return false;
        String name = nameField.getText().toString().trim();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > RuleLimits.MAX_NAME_LENGTH
                || hasInputError(nameField)) return false;
        String keyword = draft.keyword == null ? "" : draft.keyword.trim();
        if (keyword.isEmpty() || keyword.codePointCount(0, keyword.length()) > RuleLimits.MAX_KEYWORD_LENGTH)
            return false;
        if (!draft.sound && !draft.vibrate && !draft.show) return false;
        String message = draft.messageOr(getString(R.string.default_match_message));
        return message.codePointCount(0, message.length()) <= RuleLimits.MAX_MESSAGE_LENGTH
                && SignalDuration.isValid(draft.soundDuration);
    }
    private boolean updateRuleEnabled(RuleCardView card, String ruleId,
                                   String name, String keyword, boolean enabled) {
        try {
            if (!store.setRuleEnabled(ruleId, name, keyword, enabled)) {
                showRules(); toast(getString(R.string.rule_not_found)); return false;
            }
            card.setRuleEnabled(enabled);
            return true;
        } catch (IllegalStateException e) {
            card.setRuleEnabled(!enabled);
            toast(getString(R.string.rules_unreadable));
            return false;
        }
    }
    private void showRuleCardMenu(View anchor, String ruleId, String name, String keyword) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(R.string.delete_rule).setOnMenuItemClickListener(item -> {
            confirmDeleteRule(ruleId, name, keyword); return true;
        });
        menu.show();
    }
    private int[] cooldownValues() {
        int count = RuleLimits.MAX_COOLDOWN_SECONDS / RuleLimits.COOLDOWN_STEP_SECONDS + 1;
        int[] values = new int[count];
        for (int i = 0; i < count; i++) values[i] = i * RuleLimits.COOLDOWN_STEP_SECONDS;
        return values;
    }
    private String[] cooldownLabels(int[] values) {
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] == 0 ? getString(R.string.cooldown_no_delay)
                    : getString(R.string.cooldown_value, values[i]);
        }
        return labels;
    }
    private int cooldownIndex(int[] values, int seconds) {
        for (int i = 0; i < values.length; i++) if (values[i] == seconds) return i;
        return 0;
    }
    private int restoredCooldown(String value, int fallback) {
        try {
            int seconds = Integer.parseInt(value);
            return RuleLimits.isValidCooldown(seconds) ? seconds : fallback;
        } catch (NumberFormatException e) { return fallback; }
    }
    private MaterialCheckBox check(LinearLayout parent, String title, boolean value) {
        MaterialCheckBox control = new MaterialCheckBox(this);
        control.setText(title); control.setMinHeight(dp(48)); control.setChecked(value); parent.addView(control);
        return control;
    }
    private MaterialSwitch actionSwitch(LinearLayout parent, String title, boolean value) {
        MaterialSwitch control = new MaterialSwitch(this);
        control.setText(title); control.setMinHeight(dp(56)); control.setPadding(dp(4), dp(4), dp(4), dp(4));
        control.setChecked(value); parent.addView(control);
        return control;
    }

    private void openSettings(Intent intent) {
        try { startActivity(intent); }
        catch (android.content.ActivityNotFoundException | SecurityException e) {
            toast(getString(R.string.settings_unavailable));
        }
    }

    private void openListenerSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS);
            intent.putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    new ComponentName(this, NotificationMonitor.class).flattenToString());
            try { startActivity(intent); return; }
            catch (android.content.ActivityNotFoundException | SecurityException ignored) { }
        }
        openSettings(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }

    private void showHome() {
        layout(getString(R.string.app_name), true);
        NotificationManager manager = getSystemService(NotificationManager.class);
        boolean granted = RestoreListenerReceiver.hasListenerAccess(this, new ComponentName(this, NotificationMonitor.class));
        boolean ready = granted && NotificationMonitor.connected;
        String statusTitle = getString(ready ? R.string.home_monitoring_on : R.string.home_setup_required);
        String statusDetail = getString(R.string.home_status,
                getString(granted ? R.string.status_granted : R.string.status_not_granted),
                getString(NotificationMonitor.connected ? R.string.status_connected : R.string.status_disconnected),
                getString(manager.areNotificationsEnabled() ? R.string.status_enabled : R.string.status_disabled));
        boolean rulesReadable = store.rulesReadable();
        String enabledRules = "";
        if (rulesReadable) {
            int enabledRuleCount = 0;
            for (Rule rule : store.readRules()) if (rule.enabled()) enabledRuleCount++;
            enabledRules = getString(R.string.home_enabled_rules, enabledRuleCount);
        }
        final boolean notificationsEnabled = manager.areNotificationsEnabled();
        HomeScreenRenderer.Model home = new HomeScreenRenderer.Model();
        home.statusTitle = statusTitle;
        home.statusDetail = statusDetail;
        home.enabledRules = enabledRules;
        home.rulesUnreadable = getString(R.string.rules_unreadable);
        home.rulesReadable = rulesReadable;
        home.listenerAccessLabel = getString(R.string.grant_listener_access);
        home.appNotificationsLabel = getString(R.string.grant_app_notifications);
        home.showListenerAccess = !granted;
        home.showAppNotifications = !notificationsEnabled;
        home.rulesTitle = getString(R.string.home_rules);
        home.rulesDetail = getString(R.string.home_rules_summary);
        home.historyTitle = getString(R.string.home_history);
        home.historyDetail = getString(R.string.home_history_summary);
        home.diagnosticsTitle = getString(R.string.home_diagnostics);
        home.diagnosticsDetail = getString(R.string.home_diagnostics_summary);
        home.stopSignalLabel = getString(R.string.stop_signal);
        home.listenerHelpLabel = getString(R.string.listener_access_help);
        home.showListenerHelp = !granted;
        home.version = getString(R.string.version_label, BuildConfig.VERSION_NAME);
        HomeScreenRenderer.render(this, page, INK, MUTED, home, new HomeScreenRenderer.Actions() {
            @Override public void onGrantListenerAccess() { openListenerSettings(); }
            @Override public void onGrantAppNotifications() {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
                else {
                    Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                    intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                    openSettings(intent);
                }
            }
            @Override public void onRules() { showRules(); }
            @Override public void onHistory() { showHistory(); }
            @Override public void onDiagnostics() { showEvents(); }
            @Override public void onStopSignal() { NotificationMonitor.stopSignal(MainActivity.this); }
            @Override public void onListenerHelp() {
                new MaterialAlertDialogBuilder(MainActivity.this).setTitle(R.string.listener_access_title)
                        .setMessage(R.string.listener_access_help_text).setPositiveButton(R.string.ok, null).show();
            }
        });
    }
    private void showRules() {
        draft = null;
        sampleEvent = null;
        screen = Screen.RULES;
        layout(getString(R.string.rules_title), false);
        backNavigation(this::showHome);
        if (!store.rulesReadable()) { text(getString(R.string.rules_unreadable)); return; }
        button(getString(R.string.add_rule), () -> editRule(null, -1, null), android.R.drawable.ic_input_add);
        boolean canImport = store.canImportRules();
        backupButtons(canImport);
        text(getString(canImport ? R.string.import_rules_help : R.string.import_blocked_custom));
        List<Rule> rules = store.readRules();
        for (int i = 0; i < rules.size(); i++) {
            try { RuleChannels.syncExisting(this, rules.get(i).toJson()); }
            catch (Exception e) { android.util.Log.w("NotificationRules", "Cannot update channel name", e); }
        }
        RulesListRenderer.render(this, page, rules, getString(R.string.no_rules), MATCH_TYPES,
                getResources().getStringArray(R.array.match_labels),
                getResources().getStringArray(R.array.trigger_modes), MUTED,
                new RulesListRenderer.Actions() {
            @Override public void onOpen(Rule rule, int index) { editRule(rule, index, null); }
            @Override public boolean onEnabledChanged(RuleCardView card, Rule rule, boolean enabled) {
                return updateRuleEnabled(card, rule.id(), rule.name(), rule.keyword(), enabled);
            }
            @Override public void onMore(View anchor, Rule rule) {
                showRuleCardMenu(anchor, rule.id(), rule.name(), rule.keyword());
            }
        });
    }
    private void showEvents() {
        screen = Screen.EVENTS;
        layout(getString(R.string.diagnostics_title), false);
        boolean recording = store.diagnostic();
        JSONArray events = store.read("events");
        backNavigation(this::showHome, events.length() == 0 ? null : () ->
                confirmClear(R.string.clear_events_title, R.string.clear_events_message,
                        () -> { store.write("events", new JSONArray()); showEvents(); }));
        MaterialCheckBox enabled = check(page, getString(R.string.save_recent_notifications), recording);
        enabled.setOnCheckedChangeListener((v, checked) -> { store.diagnostic(checked); showEvents(); });
        text(getString(R.string.diagnostics_privacy));
        if (recording) button(getString(R.string.refresh), this::showEvents, android.R.drawable.ic_popup_sync);
        beginIndependentListScroll();
        boolean granted = RestoreListenerReceiver.hasListenerAccess(this, new ComponentName(this, NotificationMonitor.class));
        int hint = DiagnosticsListRenderer.statusMessage(recording, granted, NotificationMonitor.connected, events.length());
        if (hint != 0) text(getString(hint));
        if (recording && !granted) button(getString(R.string.grant_listener_access), this::openListenerSettings);
        DiagnosticsListRenderer.render(this, page, events, INK, MUTED, item -> {
            String details = getString(R.string.package_label, item.optString("package")) + "\n"
                    + getString(R.string.channel_label, item.optString("channelName")) + "\n"
                    + getString(R.string.channel_id_label, item.optString("channel")) + "\n\n"
                    + item.optString("text");
            new MaterialAlertDialogBuilder(this).setTitle(R.string.notification_title).setMessage(details)
                    .setPositiveButton(R.string.create_rule, (dialog, which) -> editRule(null, -1, item))
                    .setNegativeButton(R.string.close, null).show();
        });
    }
    private void showHistory() {
        screen = Screen.HISTORY;
        layout(getString(R.string.history_title), false);
        backNavigation(this::showHome, () -> confirmClear(R.string.clear_history_title, R.string.clear_history_message, () -> { store.write("history", new JSONArray()); showHistory(); }));
        button(getString(R.string.refresh), this::showHistory, android.R.drawable.ic_popup_sync);
        beginIndependentListScroll();
        HistoryListRenderer.render(this, page, store.read("history"), getString(R.string.history_empty), INK, MUTED);
    }
    private void confirmClear(int title, int message, Runnable clear) {
        new MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.clear, (dialog, which) -> clear.run()).show();
    }
    private void confirmDeleteRule(String ruleId, String name, String keyword) {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.delete_rule)
                .setMessage(getString(R.string.delete_named_rule_confirm, name))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete_rule, (dialog, which) -> {
                    try {
                        if (!store.deleteRule(ruleId, name, keyword)) {
                            showRules(); toast(getString(R.string.rule_not_found)); return;
                        }
                        previewPlayer.stop(); draft = null; showRules();
                    } catch (IllegalStateException e) { toast(getString(R.string.rules_unreadable)); }
                }).show();
    }
    private void editRule(Rule existing, int index, JSONObject sample) {
        if (!store.rulesReadable()) { toast(getString(R.string.rules_unreadable)); return; }
        try {
            originalRule = existing;
            draft = existing == null ? RuleDraft.fromSample(sample) : RuleDraft.fromRule(existing);
            sampleEvent = sample;
            ruleIndex = index;
            chosenSound = draft.soundUri.isEmpty() ? null : Uri.parse(draft.soundUri);
            showRuleEditor();
        } catch (Exception e) { toast(getString(R.string.open_rule_failed)); }
    }

    private void showRuleEditor() {
        previewPlayer.stop();
        screen = Screen.EDIT;
        layout(getString(ruleIndex < 0 ? R.string.new_rule : R.string.rule_title), false);
        backNavigation(this::discardEditor);
        String keyword = draft.keyword;
        StringBuilder actionSummary = new StringBuilder();
        if (draft.sound) actionSummary.append(getString(R.string.action_sound));
        if (draft.vibrate) { if (actionSummary.length() > 0) actionSummary.append(" · "); actionSummary.append(getString(R.string.action_vibration)); }
        if (draft.show) { if (actionSummary.length() > 0) actionSummary.append(" · "); actionSummary.append(getString(R.string.action_notification)); }
        RuleEditorForm.Model formModel = new RuleEditorForm.Model();
        formModel.enabledLabel = getString(R.string.rule_enabled_switch);
        formModel.enabled = draft.enabled;
        formModel.nameHint = getString(R.string.rule_name_hint);
        formModel.name = draft.name;
        formModel.nameLimit = RuleLimits.MAX_NAME_LENGTH;
        formModel.nameLimitError = R.string.rule_name_too_long;
        formModel.triggerTitle = getString(R.string.trigger_section);
        formModel.triggerSummary = keyword.isEmpty() ? getString(R.string.choose_condition)
                : matchLabel(draft.matchType) + ": " + keyword;
        formModel.actionsTitle = getString(R.string.actions_section);
        formModel.actionsSummary = actionSummary.length() == 0
                ? getString(R.string.choose_action) : actionSummary.toString();
        formModel.saveLabel = getString(R.string.save);
        formModel.cancelLabel = getString(R.string.cancel);
        formModel.deleteLabel = getString(R.string.delete_rule);
        formModel.showDelete = originalRule != null && !originalRule.isDefault();
        RuleEditorForm.Controls controls = RuleEditorForm.render(formModel,
                new RuleEditorForm.Fields() {
            @Override public MaterialSwitch addSwitch(String title, boolean checked) {
                return actionSwitch(page, title, checked);
            }
            @Override public EditText addNameField(String hint, String value, int maxLength, int errorResource) {
                return EditorFields.input(MainActivity.this, page, hint, value, maxLength,
                        true, errorResource, true);
            }
            @Override public void addCard(String title, String detail, Runnable action) { card(title, detail, action); }
            @Override public MaterialButton addButton(String title, Runnable action, int icon) {
                return button(title, action, icon);
            }
        }, new RuleEditorForm.Actions() {
            @Override public void onEnabledChanged(boolean checked) { draft.enabled = checked; }
            @Override public void onOpenTrigger(EditText nameField) {
                draft.name = nameField.getText().toString(); showTriggerEditor();
            }
            @Override public void onOpenActions(EditText nameField) {
                draft.name = nameField.getText().toString(); showActionsEditor();
            }
            @Override public void onSave(EditText nameField) {
            if (!canSaveRule(nameField)) return;
            String name = nameField.getText().toString().trim();
            try {
                RuleSaveCoordinator.Result result = RuleSaveCoordinator.save(
                        MainActivity.this, store, draft, originalRule, name);
                if (result.status == RuleSaveCoordinator.Status.RULE_NOT_FOUND) {
                    showRules(); toast(getString(R.string.rule_not_found)); return;
                }
                if (result.status == RuleSaveCoordinator.Status.DUPLICATE_KEYWORD) {
                    showTriggerEditor();
                    return;
                }
                draft = null; showRules();
                if (!result.channelUpdated) toast(getString(R.string.rule_save_channel_failed));
            } catch (Exception e) { toast(getString(store.rulesReadable() ? R.string.rule_save_failed : R.string.rules_unreadable)); }
            }
            @Override public void onCancel() { discardEditor(); }
            @Override public void onDelete() {
                confirmDeleteRule(originalRule.id(), originalRule.name(), originalRule.keyword());
            }
        });
        draftName = controls.name;
        Runnable updateSaveEnabled = () -> controls.save.setEnabled(canSaveRule(controls.name));
        EditorFields.setValidationChangedListener(controls.name, updateSaveEnabled);
        controls.name.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable s) { updateSaveEnabled.run(); }
        });
        updateSaveEnabled.run();
    }

    private void showTriggerEditor() {
        screen = Screen.TRIGGER;
        layout(getString(R.string.trigger_title), false);
        backNavigation(this::leaveSection);
        String selectedSourcePackage = restoredForm == null ? draft.sourcePackage
                : restoredForm.getString("sourcePackage", draft.sourcePackage);
        List<SourceAppCatalog.Option> sourceApps = SourceAppCatalog.load(this, selectedSourcePackage);
        String[] sourceLabels = SourceAppCatalog.labels(sourceApps);
        String[] matchLabels = getResources().getStringArray(R.array.match_labels);
        String[] labels = getResources().getStringArray(R.array.trigger_modes);
        String[] modes = TRIGGER_MODES;
        int savedCooldown = draft.cooldown;
        if (restoredForm != null)
            savedCooldown = restoredCooldown(restoredForm.getString("cooldown", String.valueOf(savedCooldown)), savedCooldown);
        int[] cooldownValues = cooldownValues();
        String[] cooldownOptions = cooldownLabels(cooldownValues);
        int selectedMatchIndex = 0;
        for (int i = 0; i < MATCH_TYPES.length; i++)
            if (MATCH_TYPES[i].equals(draft.matchType)) selectedMatchIndex = i;
        int selectedModeIndex = 0;
        for (int i = 0; i < modes.length; i++)
            if (modes[i].equals(draft.mode)) selectedModeIndex = i;
        TriggerEditorForm.Model formModel = new TriggerEditorForm.Model();
        formModel.sampleTitle = getString(R.string.sample_notification);
        formModel.sampleText = sampleEvent == null ? null : sampleEvent.optString("text");
        formModel.sourceHint = getString(R.string.source_app);
        formModel.sourceLabels = sourceLabels;
        formModel.selectedSourceIndex = SourceAppCatalog.indexOf(sourceApps, selectedSourcePackage);
        formModel.sourceHelp = getString(R.string.source_app_help);
        formModel.matchHint = getString(R.string.search_method);
        formModel.matchLabels = matchLabels;
        formModel.selectedMatchIndex = selectedMatchIndex;
        formModel.keywordHint = getString(R.string.search_text_hint);
        formModel.keyword = draft.keyword;
        formModel.keywordLimit = RuleLimits.MAX_KEYWORD_LENGTH;
        formModel.keywordLimitError = R.string.search_text_too_long;
        formModel.searchHelp = getString(R.string.search_fields_help);
        formModel.modePrompt = getString(R.string.when_to_trigger);
        formModel.modeLabels = labels;
        formModel.selectedModeIndex = selectedModeIndex;
        formModel.modeHelp = getString(R.string.same_text_updates_help);
        formModel.cooldownHint = getString(R.string.cooldown_hint);
        formModel.cooldownLabels = cooldownOptions;
        formModel.selectedCooldownIndex = cooldownIndex(cooldownValues, savedCooldown);
        formModel.cooldownHelp = getString(R.string.cooldown_zero_help);
        TriggerEditorForm.Controls controls = TriggerEditorForm.render(formModel,
                new TriggerEditorForm.Fields() {
            @Override public void addSample(String title, String detail) { card(title, detail, null); }
            @Override public MaterialAutoCompleteTextView addDropdown(String hint, String[] options) {
                return EditorFields.dropdown(MainActivity.this, page, hint, options);
            }
            @Override public EditText addInput(String hint, String value, int maxLength, int errorResource) {
                return EditorFields.input(MainActivity.this, page, hint, value, maxLength,
                        true, errorResource, true);
            }
            @Override public TextView addText(String value) { return text(value); }
        });
        MaterialAutoCompleteTextView sourceApp = controls.sourceApp;
        MaterialAutoCompleteTextView matchType = controls.matchType;
        EditText keyword = controls.keyword;
        java.util.function.Predicate<String> duplicate = DuplicateRuleText.forEditor(store.readRules(), originalRule);
        MaterialAutoCompleteTextView mode = controls.mode;
        MaterialAutoCompleteTextView cooldown = controls.cooldown;
        if (restoredForm != null) {
            keyword.setText(restoredForm.getString("keyword", keyword.getText().toString()));
            EditorFields.select(matchType, matchLabels, restoredForm.getInt("matchType", EditorFields.selectedIndex(matchType, matchLabels)));
            EditorFields.select(mode, labels, restoredForm.getInt("mode", EditorFields.selectedIndex(mode, labels))); restoredForm = null;
        }
        sourceApp.setTag(selectedSourcePackage);
        saveForm = form -> {
            form.putString("sourcePackage", (String) sourceApp.getTag());
            form.putString("keyword", keyword.getText().toString());
            form.putString("cooldown", String.valueOf(cooldownValues[EditorFields.selectedIndex(cooldown, cooldownOptions)]));
            form.putInt("matchType", EditorFields.selectedIndex(matchType, matchLabels)); form.putInt("mode", EditorFields.selectedIndex(mode, labels));
        };
        MaterialButton done = button(getString(R.string.done), () -> {
            String value = keyword.getText().toString().trim();
            if (!isTriggerFormValid(keyword)) return;
            int seconds = cooldownValues[EditorFields.selectedIndex(cooldown, cooldownOptions)];
            draft.sourcePackage = (String) sourceApp.getTag();
            draft.keyword = value;
            draft.matchType = MATCH_TYPES[EditorFields.selectedIndex(matchType, matchLabels)];
            draft.mode = modes[EditorFields.selectedIndex(mode, labels)];
            draft.cooldown = seconds;
            showRuleEditor();
        }, R.drawable.ic_done);
        Runnable updateTriggerDone = () -> {
            if (!hasInputError(keyword) && duplicate.test(keyword.getText().toString()))
                EditorFields.setInputError(keyword, getString(R.string.duplicate_rule_text));
            done.setEnabled(isTriggerFormValid(keyword) && !sourceApps.isEmpty());
        };
        EditorFields.setValidationChangedListener(keyword, updateTriggerDone);
        keyword.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable s) { updateTriggerDone.run(); }
        });
        sourceApp.setOnItemClickListener((parent, view, position, id) -> {
            sourceApp.setTag(sourceApps.get(position).packageName);
            updateTriggerDone.run();
        });
        sectionDone = done;
        updateTriggerDone.run();
        button(getString(R.string.cancel), this::showRuleEditor);
    }

    private void leaveSection() {
        Runnable discard = screen == Screen.ACTIONS ? this::cancelActionsEditor : this::showRuleEditor;
        if (!hasPendingEditorFormChanges()) {
            discard.run();
            return;
        }
        MaterialButton done = sectionDone;
        boolean valid = done.isEnabled();
        new MaterialAlertDialogBuilder(this)
                .setMessage(valid ? R.string.keep_section_changes : R.string.invalid_section_changes)
                .setNegativeButton(R.string.discard_section, (dialog, which) -> discard.run())
                .setPositiveButton(valid ? R.string.apply_section : R.string.continue_editing,
                        (dialog, which) -> { if (valid && done.isEnabled()) done.callOnClick(); })
                .show();
    }

    private void cancelActionsEditor() {
        chosenSound = draft.soundUri.isEmpty() ? null : Uri.parse(draft.soundUri);
        showRuleEditor();
    }

    private void showActionsEditor() {
        screen = Screen.ACTIONS;
        layout(getString(R.string.actions_title), false);
        backNavigation(this::leaveSection);
        ActionsEditorForm.Model formModel = new ActionsEditorForm.Model();
        formModel.settingsHeading = getString(R.string.actions_settings_section);
        formModel.soundSwitchLabel = getString(R.string.play_sound);
        formModel.selectedSoundText = soundDescription(chosenSound);
        formModel.soundAccessibility = getString(R.string.selected_sound_accessibility, soundDescription(chosenSound));
        formModel.soundEnabled = draft.sound;
        formModel.vibrationLabel = getString(R.string.vibrate);
        formModel.vibrationEnabled = draft.vibrate;
        formModel.notificationLabel = getString(R.string.show_notification);
        formModel.notificationEnabled = draft.show;
        formModel.messageHint = getString(R.string.notification_text_hint);
        formModel.message = draft.messageOr(getString(R.string.default_match_message));
        formModel.messageLimit = RuleLimits.MAX_MESSAGE_LENGTH;
        formModel.messageLimitError = R.string.notification_text_too_long;
        formModel.chooseSoundLabel = getString(R.string.choose_sound);
        formModel.durationHint = getString(R.string.duration_hint);
        formModel.duration = String.valueOf(SignalDuration.clamp(draft.soundDuration));
        formModel.durationInputLimit = 3;
        formModel.durationHelp = getString(R.string.signal_duration_help);
        ActionsEditorForm.Controls controls = ActionsEditorForm.render(formModel,
                new ActionsEditorForm.Fields() {
            @Override public void addHeading(String value) { sectionHeading(value); }
            @Override public MaterialSwitch addSwitch(String title, boolean checked) {
                return actionSwitch(page, title, checked);
            }
            @Override public EditText addInput(String hint, String value, int maxLength, int errorResource) {
                return EditorFields.input(MainActivity.this, page, hint, value, maxLength,
                        false, errorResource, true);
            }
            @Override public EditText addNumericInput(String hint, String value, int maxLength) {
                return EditorFields.numericInput(MainActivity.this, page, hint, value, maxLength);
            }
            @Override public TextView addText(String value) { return text(value); }
            @Override public void addButton(String title, Runnable action) { button(title, action); }
        }, () -> {
            Intent intent = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER);
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION);
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, Settings.System.DEFAULT_NOTIFICATION_URI);
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true);
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false);
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, chosenSound == null ? Settings.System.DEFAULT_NOTIFICATION_URI : chosenSound);
            try { startActivityForResult(intent, 4); }
            catch (android.content.ActivityNotFoundException | SecurityException e) {
                toast(getString(R.string.sound_picker_unavailable));
            }
        });
        MaterialSwitch sound = controls.sound;
        MaterialSwitch vibration = controls.vibration;
        MaterialSwitch show = controls.notification;
        EditText message = controls.message;
        soundLabel = controls.soundLabel;
        EditText duration = controls.duration;
        if (restoredForm != null) {
            sound.setChecked(restoredForm.getBoolean("sound", sound.isChecked())); vibration.setChecked(restoredForm.getBoolean("vibration", vibration.isChecked())); show.setChecked(restoredForm.getBoolean("show", show.isChecked()));
            message.setText(restoredForm.getString("message", message.getText().toString())); duration.setText(restoredForm.getString("duration", duration.getText().toString())); restoredForm = null;
        }
        saveForm = form -> { form.putBoolean("sound", sound.isChecked()); form.putBoolean("vibration", vibration.isChecked()); form.putBoolean("show", show.isChecked()); form.putString("message", message.getText().toString()); form.putString("duration", duration.getText().toString()); };
        sectionHeading(getString(R.string.actions_tests_section));
        button(getString(R.string.test_vibration), () -> {
            try {
                int seconds = Integer.parseInt(duration.getText().toString());
                if (!SignalDuration.isValid(seconds)) throw new NumberFormatException();
                toast(VibrationAction.play(this, seconds));
            } catch (NumberFormatException e) { toast(getString(R.string.test_duration_invalid)); }
        });
        button(getString(R.string.test_notification), () -> previewNotification(message.getText().toString()));
        button(getString(R.string.test_sound), () -> {
            try {
                int seconds = Integer.parseInt(duration.getText().toString());
                if (!SignalDuration.isValid(seconds)) throw new NumberFormatException();
                AudioManager audio = getSystemService(AudioManager.class);
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (audio.getRingerMode() != AudioManager.RINGER_MODE_NORMAL || audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) == 0 || nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) { toast(getString(R.string.sound_settings_check)); return; }
                JSONObject preview = new JSONObject().put("soundUri", chosenSound == null ? "" : chosenSound.toString()).put("soundDuration", seconds);
                previewPlayer.play(preview, this::toast);
            } catch (Exception e) { toast(getString(R.string.test_duration_invalid)); }
        });
        button(getString(R.string.stop_sound), () -> previewPlayer.stop());
        if (originalRule != null) {
            String channelId = RuleChannels.id(originalRule);
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel channel = nm.getNotificationChannel(channelId);
            if (channel != null) {
                sectionHeading(getString(R.string.actions_system_section));
                text(getString(R.string.channel_importance, channel.getImportance()));
                button(getString(R.string.configure_notification_channel), () -> openSettings(
                        new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                                .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)));
            }
        }
        sectionHeading(getString(R.string.actions_finish_section));
        MaterialButton done = button(getString(R.string.done), () -> {
            if (!isActionsFormValid(sound, vibration, show, message, duration)) return;
            int seconds;
            seconds = Integer.parseInt(duration.getText().toString());
            draft.sound = sound.isChecked();
            draft.vibrate = vibration.isChecked();
            draft.show = show.isChecked();
            draft.message = message.getText().toString();
            draft.soundUri = chosenSound == null ? "" : chosenSound.toString();
            draft.soundDuration = seconds;
            showRuleEditor();
        }, R.drawable.ic_done);
        Runnable updateActionsDone = () -> {
            boolean durationValid = isValidDuration(duration.getText().toString());
            if (!durationValid && !hasInputError(duration))
                EditorFields.setInputError(duration, getString(R.string.test_duration_invalid));
            done.setEnabled(isActionsFormValid(sound, vibration, show, message, duration));
        };
        EditorFields.setValidationChangedListener(message, updateActionsDone);
        EditorFields.setValidationChangedListener(duration, updateActionsDone);
        android.text.TextWatcher actionInputWatcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable s) { updateActionsDone.run(); }
        };
        message.addTextChangedListener(actionInputWatcher);
        duration.addTextChangedListener(actionInputWatcher);
        android.widget.CompoundButton.OnCheckedChangeListener actionWatcher = (view, checked) -> updateActionsDone.run();
        sound.setOnCheckedChangeListener(actionWatcher);
        vibration.setOnCheckedChangeListener(actionWatcher);
        show.setOnCheckedChangeListener(actionWatcher);
        sectionDone = done;
        updateActionsDone.run();
        button(getString(R.string.cancel), this::cancelActionsEditor);
    }

    private boolean hasEditorChanges() {
        if (draft == null) return false;
        String currentName = draftName == null ? draft.name : draftName.getText().toString().trim();
        return RuleEditorChangeDetector.hasRuleChanges(draft, originalRule, currentName,
                getString(R.string.default_match_message));
    }
    private boolean hasPendingEditorFormChanges() {
        if (saveForm == null || draft == null) return false;
        Bundle form = new Bundle(); saveForm.accept(form);
        if (screen == Screen.TRIGGER)
            return RuleEditorChangeDetector.hasPendingTriggerChanges(draft, form, MATCH_TYPES,
                    TRIGGER_MODES);
        if (screen == Screen.ACTIONS)
            return RuleEditorChangeDetector.hasPendingActionsChanges(draft, form,
                    chosenSound == null ? "" : chosenSound.toString(),
                    getString(R.string.default_match_message));
        return false;
    }
    private void discardEditor() {
        if (!hasEditorChanges()) { previewPlayer.stop(); draft = null; showRules(); return; }
        new MaterialAlertDialogBuilder(this).setMessage(R.string.discard_rule_confirm).setNegativeButton(R.string.continue_editing, null)
                .setPositiveButton(R.string.close, (dialog, which) -> { previewPlayer.stop(); draft = null; showRules(); }).show();
    }
    private String soundDescription(Uri sound) {
        if (sound == null || Settings.System.DEFAULT_NOTIFICATION_URI.equals(sound)) return getString(R.string.sound_system);
        try {
            Ringtone ringtone = RingtoneManager.getRingtone(this, sound);
            if (ringtone != null) return getString(R.string.sound_selected, ringtone.getTitle(this));
        } catch (RuntimeException e) { android.util.Log.w("NotificationRules", "Cannot read ringtone title", e); }
        return getString(R.string.sound_custom);
    }
    private void previewNotification(String message) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) { toast(getString(R.string.allow_notifications_toast)); return; }
        String id = "notification_preview";
        NotificationChannel channel = new NotificationChannel(id, getString(R.string.preview_channel), NotificationManager.IMPORTANCE_DEFAULT);
        channel.setSound(null, null); channel.enableVibration(false); manager.createNotificationChannel(channel);
        NotificationChannel actual = manager.getNotificationChannel(id);
        if (actual == null || actual.getImportance() == NotificationManager.IMPORTANCE_NONE) { toast(getString(R.string.preview_channel_disabled)); return; }
        try {
            android.app.Notification notification = new android.app.Notification.Builder(this, id)
                    .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(getString(R.string.preview_channel))
                    .setContentText(message.isEmpty() ? getString(R.string.default_match_message) : message).setAutoCancel(true).build();
            manager.notify("notification-preview", 1, notification);
            toast(getString(R.string.preview_sent));
        } catch (SecurityException e) { toast(getString(R.string.notification_permission_denied)); }
    }
    private void exportRules() {
        if (!store.rulesReadable()) { toast(getString(R.string.rules_unreadable)); return; }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "notify-rules.json");
        try { startActivityForResult(intent, 5); } catch (RuntimeException e) { toast(getString(R.string.backup_failed)); }
    }
    private void importRules() {
        if (!store.canImportRules()) { toast(getString(R.string.import_requires_empty)); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
        try { startActivityForResult(intent, 6); } catch (RuntimeException e) { toast(getString(R.string.backup_failed)); }
    }
    private void writeBackup(Uri uri) {
        new Thread(() -> {
            try {
                if (!store.rulesReadable()) throw new IllegalStateException();
                RuleBackupFiles.write(getContentResolver(), uri, store.readRules());
                runOnUiThread(() -> toast(getString(R.string.export_done)));
            } catch (Exception e) { runOnUiThread(() -> toast(getString(R.string.backup_failed))); }
        }).start();
    }
    private void readBackup(Uri uri) {
        new Thread(() -> {
            try {
                List<Rule> rules = RuleBackupFiles.read(getContentResolver(), uri);
                Store.PendingImport pending = store.prepareImport(rules);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || screen != Screen.RULES) return;
                    new MaterialAlertDialogBuilder(this).setMessage(getString(R.string.import_confirm, rules.size()))
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.import_rules, (dialog, which) -> {
                                try {
                                    int skipped = pending.apply();
                                    toast(skipped == 0 ? getString(R.string.import_done)
                                            : getString(R.string.import_skipped, skipped));
                                    showRules();
                                } catch (IllegalStateException e) {
                                    toast(getString(R.string.import_requires_empty));
                                }
                            }).show();
                });
            } catch (Store.ImportLimitException e) {
                runOnUiThread(() -> toast(getString(R.string.import_limit)));
            } catch (IllegalArgumentException e) {
                runOnUiThread(() -> toast(getString(R.string.import_conflict)));
            } catch (IllegalStateException e) {
                runOnUiThread(() -> toast(getString(R.string.import_requires_empty)));
            } catch (Exception e) { runOnUiThread(() -> toast(getString(R.string.backup_failed))); }
        }).start();
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == 4) {
            chosenSound = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
            if (soundLabel != null) {
                soundLabel.setText(soundDescription(chosenSound));
                soundLabel.setContentDescription(getString(R.string.selected_sound_accessibility, soundLabel.getText()));
            }
        }
        else if (data.getData() != null && requestCode == 5) writeBackup(data.getData());
        else if (data.getData() != null && requestCode == 6) readBackup(data.getData());
    }
    private String matchLabel(String value) { String[] labels = getResources().getStringArray(R.array.match_labels); for (int i = 0; i < MATCH_TYPES.length; i++) if (MATCH_TYPES[i].equals(value)) return labels[i]; return getString(R.string.unknown_match_method); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
