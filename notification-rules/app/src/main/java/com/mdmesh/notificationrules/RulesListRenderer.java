package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.pm.PackageManager;
import android.view.View;
import android.widget.LinearLayout;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Renders the rule list; storage mutations and navigation remain with the Activity. */
final class RulesListRenderer {
    interface Actions {
        void onOpen(Rule rule, int index);
        boolean onEnabledChanged(RuleCardView card, Rule rule, boolean enabled);
        void onMore(View anchor, Rule rule);
    }

    private RulesListRenderer() { }

    static List<Integer> displayOrder(List<Rule> rules, Locale locale) {
        Collator collator = Collator.getInstance(locale);
        collator.setStrength(Collator.SECONDARY);
        List<Integer> order = new ArrayList<>(rules.size());
        for (int i = 0; i < rules.size(); i++) order.add(i);
        order.sort((a, b) -> {
            Rule left = rules.get(a), right = rules.get(b);
            if (left.enabled() != right.enabled()) return left.enabled() ? -1 : 1;
            return collator.compare(left.name().trim(), right.name().trim());
        });
        return order;
    }

    static void render(Context context, LinearLayout parent, List<Rule> rules,
                       String emptyMessage, String[] matchKeys, String[] matchLabels, String[] modeLabels,
                       int muted, Actions actions) {
        if (rules.isEmpty()) {
            RuleViews.addMutedText(context, parent, emptyMessage, muted);
            return;
        }
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        int firstCard = parent.getChildCount();
        for (int ruleIndex : displayOrder(rules, locale)) {
            Rule rule = rules.get(ruleIndex);
            String matchLabel = matchLabel(context, rule.matchType(), matchKeys, matchLabels);
            int modeIndex = 0;
            String[] modes = {Rule.MODE_ALL, Rule.MODE_CHANGED, Rule.MODE_NEW};
            for (int i = 0; i < modes.length; i++) if (modes[i].equals(rule.mode())) modeIndex = i;
            String actionSummary = rule.sound() ? context.getString(R.string.play_sound) : "";
            if (rule.vibrate()) actionSummary = append(actionSummary, context.getString(R.string.vibrate));
            if (rule.show()) actionSummary = append(actionSummary, context.getString(R.string.show_notification));
            if (actionSummary.isEmpty()) actionSummary = context.getString(R.string.no_rule_actions);
            String details = matchLabel + ": " + rule.keyword()
                    + "\n" + modeLabels[modeIndex] + " · "
                    + (rule.cooldown() == 0 ? context.getString(R.string.cooldown_no_delay)
                            : context.getString(R.string.rule_cooldown_summary, rule.cooldown()))
                    + "\n" + actionSummary;
            if (!rule.sourcePackage().isEmpty()) {
                details += "\n" + context.getString(R.string.rule_source_app_summary,
                        sourceAppLabel(context, rule.sourcePackage()));
            }
            RuleCardView card = new RuleCardView(context, rule.name() + "  ›", rule.name(), details,
                    rule.enabled(), !rule.isDefault(), new RuleCardView.Actions() {
                @Override public void onOpen() { actions.onOpen(rules.get(ruleIndex), ruleIndex); }
                @Override public void onEnabledChanged(RuleCardView view, boolean enabled) {
                    Rule current = rules.get(ruleIndex);
                    if (!actions.onEnabledChanged(view, current, enabled)) return;
                    rules.set(ruleIndex, current.withEnabled(enabled));
                    int target = firstCard + displayOrder(rules, locale).indexOf(ruleIndex);
                    if (parent.indexOfChild(view) != target) {
                        parent.removeView(view);
                        parent.addView(view, target);
                    }
                }
                @Override public void onMore(View anchor) { actions.onMore(anchor, rules.get(ruleIndex)); }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(0, dp(context, 4), 0, dp(context, 6));
            parent.addView(card, params);
        }
    }

    private static String matchLabel(Context context, String value, String[] keys, String[] labels) {
        for (int i = 0; i < keys.length && i < labels.length; i++) {
            if (keys[i].equals(value)) return labels[i];
        }
        return context.getString(R.string.unknown_match_method);
    }

    private static String sourceAppLabel(Context context, String packageName) {
        if (packageName.equals("android")) return context.getString(R.string.source_app_android);
        try {
            PackageManager manager = context.getPackageManager();
            return manager.getApplicationInfo(packageName, 0).loadLabel(manager).toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return packageName;
        }
    }

    private static String append(String current, String value) {
        return current.isEmpty() ? value : current + " · " + value;
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
