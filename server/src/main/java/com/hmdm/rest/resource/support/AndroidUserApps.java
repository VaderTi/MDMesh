/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Only whole, bounded lists replace the last successful scan. An explicitly empty list is meaningful. */
public final class AndroidUserApps {
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.]*");
    private static final Pattern SIGNER = Pattern.compile("[a-f0-9]{64}");
    private static final int MAX_APPS = 1024;
    private static final int MAX_BYTES = 512 * 1024;
    private static final long MAX_VERSION = 9007199254740991L;
    private static final long CLOCK_SKEW_MS = 5 * 60 * 1000L;

    private AndroidUserApps() {}

    /** Read only after AndroidUsers.snapshot validated this complete roster, including distinct serials. */
    public static String reports(JsonNode telemetry, long receivedAt) {
        ArrayNode reports = JsonNodeFactory.instance.arrayNode();
        int remaining = MAX_BYTES;
        for (JsonNode user : telemetry.path("androidUsers").path("users")) {
            JsonNode inventory = user.path("appInventory");
            if (!inventory.isObject() || inventory.path("collectedAt").longValue() > receivedAt + CLOCK_SKEW_MS) continue;
            ObjectNode report = validate(inventory, user.get("serialNumber").intValue());
            if (report == null) continue;
            int bytes = report.toString().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > remaining) continue;
            reports.add(report);
            remaining -= bytes;
        }
        return reports.size() == 0 ? null : reports.toString();
    }

    private static ObjectNode validate(JsonNode inventory, int serial) {
        JsonNode apps = inventory.path("apps");
        if (!AndroidUsers.timestamp(inventory.path("collectedAt")) || !apps.isArray() || apps.size() > MAX_APPS) {
            return null;
        }
        ObjectNode report = JsonNodeFactory.instance.objectNode().put("serialNumber", serial)
                .put("collectedAt", inventory.get("collectedAt").longValue());
        ArrayNode accepted = report.putArray("apps");
        Set<String> seen = new HashSet<>();
        for (JsonNode app : apps) {
            String pkg = AndroidUsers.printable(app.get("pkg"), 255);
            String label = AndroidUsers.printable(app.get("label"), 160);
            if (pkg == null || !PACKAGE.matcher(pkg).matches() || !seen.add(pkg)
                    || label == null || label.isEmpty() || app.path("system").asBoolean(false)) return null;
            ObjectNode row = accepted.addObject().put("pkg", pkg).put("label", label);
            if (SIGNER.matcher(app.path("signerSha256").asText("")).matches()) {
                row.put("signerSha256", app.get("signerSha256").textValue());
            }
            if (AndroidUsers.timestamp(app.path("firstInstallTime"))) {
                row.put("firstInstallTime", app.get("firstInstallTime").longValue());
            }
            if (app.hasNonNull("versionName")) {
                String name = AndroidUsers.printable(app.get("versionName"), 128);
                if (name == null) return null;
                if (!name.isEmpty()) row.put("versionName", name);
            }
            if (app.hasNonNull("versionCode")) {
                JsonNode code = app.get("versionCode");
                if (!code.isIntegralNumber() || !code.canConvertToLong()
                        || code.longValue() < 0 || code.longValue() > MAX_VERSION) return null;
                row.put("versionCode", code.longValue());
            }
        }
        return report;
    }

    /** The frequently polled user list needs only counts and timestamps, never the package lists. */
    public static void addCounts(ObjectNode view, String counts) {
        ObjectNode summaries = AndroidUsers.parse(counts);
        if (summaries == null) return;
        for (JsonNode user : view.path("users")) {
            JsonNode summary = summaries.get(user.path("serialNumber").asText());
            if (summary == null) continue;
            ((ObjectNode) user).put("appCount", summary.get("appCount").intValue())
                    .put("appsCollectedAt", summary.get("appsCollectedAt").longValue());
        }
    }

    public static ObjectNode detail(String report) {
        return AndroidUsers.parse(report);
    }
}
