package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Discovers and labels source packages for the trigger editor. */
final class SourceAppCatalog {
    static final class Option {
        final String packageName;
        final String label;

        Option(String packageName, String label) {
            this.packageName = packageName;
            this.label = label;
        }
    }

    private SourceAppCatalog() { }

    static List<Option> load(Context context, String selectedPackage) {
        PackageManager manager = context.getPackageManager();
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> labelsByPackage = new HashMap<>();
        for (ResolveInfo result : manager.queryIntentActivities(launcherIntent, 0)) {
            if (result.activityInfo == null) continue;
            String packageName = result.activityInfo.packageName;
            if (packageName == null || packageName.equals(context.getPackageName())
                    || labelsByPackage.containsKey(packageName)) continue;
            String label;
            try { label = manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString().trim(); }
            catch (PackageManager.NameNotFoundException | RuntimeException e) { label = ""; }
            labelsByPackage.put(packageName, label.isEmpty() ? packageName : label);
        }

        List<Option> installed = new ArrayList<>();
        for (Map.Entry<String, String> app : labelsByPackage.entrySet())
            installed.add(new Option(app.getKey(), app.getValue()));
        Collections.sort(installed, Comparator.comparing((Option app) -> app.label, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(app -> app.packageName));

        Map<String, Integer> labelCounts = new HashMap<>();
        for (Option app : installed) {
            String key = app.label.toLowerCase(Locale.ROOT);
            labelCounts.put(key, labelCounts.getOrDefault(key, 0) + 1);
        }
        List<Option> options = new ArrayList<>();
        options.add(new Option("", context.getString(R.string.source_app_all)));
        options.add(new Option("android", context.getString(R.string.source_app_android)));
        boolean selectedPackageFound = selectedPackage == null || selectedPackage.isEmpty()
                || selectedPackage.equals("android");
        for (Option app : installed) {
            String label = labelCounts.get(app.label.toLowerCase(Locale.ROOT)) > 1
                    ? app.label + " (" + app.packageName + ")" : app.label;
            options.add(new Option(app.packageName, label));
            if (app.packageName.equals(selectedPackage)) selectedPackageFound = true;
        }
        if (!selectedPackageFound)
            options.add(new Option(selectedPackage,
                    context.getString(R.string.source_app_unavailable, selectedPackage)));
        return options;
    }

    static String[] labels(List<Option> options) {
        String[] labels = new String[options.size()];
        for (int i = 0; i < options.size(); i++) labels[i] = options.get(i).label;
        return labels;
    }

    static int indexOf(List<Option> options, String packageName) {
        for (int i = 0; i < options.size(); i++)
            if (options.get(i).packageName.equals(packageName)) return i;
        return 0;
    }
}
