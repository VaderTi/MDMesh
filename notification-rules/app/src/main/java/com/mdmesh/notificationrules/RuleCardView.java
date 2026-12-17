package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textview.MaterialTextView;

/** View-only rule card. Persistence, navigation, and confirmation stay in the hosting Activity. */
@android.annotation.SuppressLint("ViewConstructor") // Constructed with rule data, never inflated from XML.
final class RuleCardView extends MaterialCardView {

    interface Actions {
        void onOpen();
        void onEnabledChanged(RuleCardView card, boolean enabled);
        void onMore(View anchor);
    }

    private final MaterialSwitch enabledSwitch;
    private final View marker;
    private final Actions actions;

    RuleCardView(Context context, String title, String name, String detail, boolean enabled,
                 boolean canDelete, Actions actions) {
        super(context);
        this.actions = actions;
        setCardBackgroundColor(colorFromAttr(com.google.android.material.R.attr.colorSurfaceContainerLow));
        setStrokeColor(colorFromAttr(com.google.android.material.R.attr.colorOutlineVariant));
        setStrokeWidth(dp(1));
        setClickable(true);
        setFocusable(true);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);

        marker = new View(context);
        marker.setBackground(markerBackground(enabled));
        LinearLayout.LayoutParams markerParams = new LinearLayout.LayoutParams(dp(4), dp(48));
        markerParams.setMarginEnd(dp(12));
        row.addView(marker, markerParams);

        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        MaterialTextView top = new MaterialTextView(context);
        top.setText(title);
        top.setTextColor(colorFromAttr(com.google.android.material.R.attr.colorOnSurface));
        top.setTextSize(16);
        top.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(top, new LinearLayout.LayoutParams(0, -2, 1));

        enabledSwitch = new MaterialSwitch(context);
        enabledSwitch.setChecked(enabled);
        enabledSwitch.setMinHeight(dp(48));
        enabledSwitch.setContentDescription(context.getString(R.string.rule_toggle_accessibility, name));
        header.addView(enabledSwitch, new LinearLayout.LayoutParams(-2, dp(48)));

        ImageButton more = new ImageButton(context);
        more.setImageResource(R.drawable.ic_more_vert);
        more.setImageTintList(ColorStateList.valueOf(colorFromAttr(com.google.android.material.R.attr.colorOnSurfaceVariant)));
        more.setBackground(new RippleDrawable(
                ColorStateList.valueOf(colorFromAttr(android.R.attr.colorControlHighlight)),
                null, roundBackground(android.graphics.Color.WHITE, dp(24))));
        more.setContentDescription(context.getString(R.string.rule_more_actions, name));
        more.setMinimumWidth(dp(48));
        more.setMinimumHeight(dp(48));
        more.setPadding(dp(12), dp(12), dp(12), dp(12));
        more.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        if (canDelete) header.addView(more, new LinearLayout.LayoutParams(dp(48), dp(48)));

        labels.addView(header);
        if (detail != null && !detail.isEmpty()) {
            MaterialTextView sub = new MaterialTextView(context);
            sub.setText(detail);
            sub.setTextColor(colorFromAttr(com.google.android.material.R.attr.colorOnSurfaceVariant));
            sub.setTextSize(14);
            sub.setPadding(0, dp(5), 0, 0);
            sub.setLineSpacing(dp(2), 1);
            labels.addView(sub);
        }

        row.setPadding(dp(12), dp(14), dp(16), dp(14));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        addView(row);

        setOnClickListener(view -> actions.onOpen());
        more.setOnClickListener(view -> actions.onMore(more));
        enabledSwitch.setOnCheckedChangeListener((button, checked) -> actions.onEnabledChanged(this, checked));
    }

    void setRuleEnabled(boolean enabled) {
        enabledSwitch.setOnCheckedChangeListener(null);
        enabledSwitch.setChecked(enabled);
        marker.setBackground(markerBackground(enabled));
        enabledSwitch.setOnCheckedChangeListener((button, checked) -> actions.onEnabledChanged(this, checked));
    }

    private GradientDrawable markerBackground(boolean enabled) {
        return roundBackground(colorFromAttr(enabled
                ? com.google.android.material.R.attr.colorPrimaryContainer
                : com.google.android.material.R.attr.colorOutline), dp(2));
    }

    private GradientDrawable roundBackground(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(radius);
        return background;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int colorFromAttr(int attr) {
        TypedValue value = new TypedValue();
        getContext().getTheme().resolveAttribute(attr, value, true);
        return value.data;
    }
}
