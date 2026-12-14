package com.mdmesh.notificationrules;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.textview.MaterialTextView;

/** Builds the home screen from resolved state and callbacks supplied by the Activity. */
final class HomeScreenRenderer {
    static final class Model {
        String statusTitle;
        String statusDetail;
        String enabledRules;
        String rulesUnreadable;
        boolean rulesReadable;
        String listenerAccessLabel;
        String appNotificationsLabel;
        boolean showListenerAccess;
        boolean showAppNotifications;
        String rulesTitle;
        String rulesDetail;
        String historyTitle;
        String historyDetail;
        String diagnosticsTitle;
        String diagnosticsDetail;
        String stopSignalLabel;
        String listenerHelpLabel;
        boolean showListenerHelp;
        String version;
    }

    interface Actions {
        void onGrantListenerAccess();
        void onGrantAppNotifications();
        void onRules();
        void onHistory();
        void onDiagnostics();
        void onStopSignal();
        void onListenerHelp();
    }

    private HomeScreenRenderer() { }

    static void render(Context context, LinearLayout parent, int ink, int muted, Model model, Actions actions) {
        RuleViews.addCard(context, parent, model.statusTitle, model.statusDetail, null, ink, muted);
        RuleViews.addMutedText(context, parent, model.rulesReadable ? model.enabledRules : model.rulesUnreadable, muted);
        if (model.showListenerAccess) addButton(context, parent, model.listenerAccessLabel, actions::onGrantListenerAccess);
        if (model.showAppNotifications) addButton(context, parent, model.appNotificationsLabel, actions::onGrantAppNotifications);
        RuleViews.addMutedText(context, parent, context.getString(R.string.section_management), muted);
        addMenuCard(context, parent, model.rulesTitle, model.rulesDetail, android.R.drawable.ic_menu_manage,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer, actions::onRules, ink, muted);
        addMenuCard(context, parent, model.historyTitle, model.historyDetail, android.R.drawable.ic_menu_recent_history,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer, actions::onHistory, ink, muted);
        addMenuCard(context, parent, model.diagnosticsTitle, model.diagnosticsDetail, android.R.drawable.ic_menu_search,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer, actions::onDiagnostics, ink, muted);
        addButton(context, parent, model.stopSignalLabel, android.R.drawable.ic_media_pause, actions::onStopSignal);
        if (model.showListenerHelp) addButton(context, parent, model.listenerHelpLabel, actions::onListenerHelp);
        MaterialTextView versionView = new MaterialTextView(context);
        versionView.setText(model.version);
        versionView.setTextColor(muted);
        versionView.setTextSize(12);
        versionView.setGravity(Gravity.CENTER);
        versionView.setPadding(0, dp(context, 16), 0, dp(context, 4));
        parent.addView(versionView);
    }

    private static void addButton(Context context, LinearLayout parent, String label, Runnable action) {
        addButton(context, parent, label, 0, action);
    }

    private static void addButton(Context context, LinearLayout parent, String label, int icon, Runnable action) {
        MaterialButton button = new MaterialButton(context, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(context, 48));
        button.setCornerRadius(dp(context, 14));
        button.setPadding(dp(context, 12), dp(context, 4), dp(context, 12), dp(context, 4));
        if (icon != 0) {
            button.setIconResource(icon);
            button.setIconSize(dp(context, 18));
            button.setIconPadding(dp(context, 8));
            button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
            button.setIconTint(button.getTextColors());
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(context, 2), 0, dp(context, 4));
        parent.addView(button, params);
        button.setOnClickListener(view -> action.run());
    }

    private static void addMenuCard(Context context, LinearLayout parent, String title, String detail,
                                    int iconRes, int containerAttr, int iconAttr, Runnable action,
                                    int ink, int muted) {
        MaterialCardView box = new MaterialCardView(context);
        box.setCardBackgroundColor(colorFromAttr(context, com.google.android.material.R.attr.colorSurfaceContainerLow));
        box.setStrokeColor(colorFromAttr(context, com.google.android.material.R.attr.colorOutlineVariant));
        box.setStrokeWidth(dp(context, 1));
        box.setClickable(true);
        box.setFocusable(true);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14));
        FrameLayout marker = new FrameLayout(context);
        GradientDrawable markerBackground = new GradientDrawable();
        markerBackground.setColor(colorFromAttr(context, containerAttr));
        markerBackground.setCornerRadius(dp(context, 14));
        marker.setBackground(markerBackground);
        ImageView icon = new ImageView(context);
        icon.setImageResource(iconRes);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(colorFromAttr(context, iconAttr)));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        marker.addView(icon, new FrameLayout.LayoutParams(dp(context, 24), dp(context, 24), Gravity.CENTER));
        LinearLayout.LayoutParams markerParams = new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48));
        markerParams.setMarginEnd(dp(context, 16));
        row.addView(marker, markerParams);
        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(LinearLayout.VERTICAL);
        MaterialTextView heading = new MaterialTextView(context);
        heading.setText(title);
        heading.setTextColor(ink);
        heading.setTextSize(16);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        labels.addView(heading);
        MaterialTextView summary = new MaterialTextView(context);
        summary.setText(detail);
        summary.setTextColor(muted);
        summary.setTextSize(14);
        summary.setPadding(0, dp(context, 5), 0, 0);
        summary.setLineSpacing(dp(context, 2), 1);
        labels.addView(summary);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(row);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(context, 4), 0, dp(context, 6));
        parent.addView(box, params);
        box.setOnClickListener(view -> action.run());
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static int colorFromAttr(Context context, int attr) {
        android.util.TypedValue value = new android.util.TypedValue();
        context.getTheme().resolveAttribute(attr, value, true);
        return value.data;
    }
}
