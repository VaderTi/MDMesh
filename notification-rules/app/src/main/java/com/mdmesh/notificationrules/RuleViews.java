package com.mdmesh.notificationrules;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.textview.MaterialTextView;

/** Shared view-only helpers for simple text and information cards. */
final class RuleViews {
    private RuleViews() { }

    static void addCard(Context context, LinearLayout parent, String title, String detail,
                        Runnable action, int ink, int muted) {
        MaterialCardView box = new MaterialCardView(context);
        box.setCardBackgroundColor(colorFromAttr(context, com.google.android.material.R.attr.colorSurfaceContainerLow));
        box.setStrokeColor(colorFromAttr(context, com.google.android.material.R.attr.colorOutlineVariant));
        box.setStrokeWidth(dp(context, 1));
        box.setClickable(action != null);
        box.setFocusable(action != null);

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14));
        MaterialTextView top = new MaterialTextView(context);
        top.setText(title);
        top.setTextColor(ink);
        top.setTextSize(16);
        top.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        content.addView(top);

        if (detail != null && !detail.isEmpty()) {
            MaterialTextView sub = new MaterialTextView(context);
            sub.setText(detail);
            sub.setTextColor(muted);
            sub.setTextSize(14);
            sub.setPadding(0, dp(context, 5), 0, 0);
            sub.setLineSpacing(dp(context, 2), 1);
            content.addView(sub);
        }

        box.addView(content);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(context, 4), 0, dp(context, 6));
        parent.addView(box, params);
        if (action != null) box.setOnClickListener(view -> action.run());
    }

    static void addMutedText(Context context, LinearLayout parent, String value, int muted) {
        MaterialTextView text = new MaterialTextView(context);
        text.setText(value);
        text.setTextColor(muted);
        text.setTextSize(15);
        text.setLineSpacing(dp(context, 3), 1);
        text.setPadding(0, dp(context, 8), 0, dp(context, 12));
        parent.addView(text);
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
