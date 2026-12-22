/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.rest.json.agent.DesiredAppPermissions;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.util.UserPermissionReport;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.hmdm.rest.resource.support.DevicePermissionPolicy.LOCATION_PERMISSIONS;

/** Revalidate the operator's entire edit against one installation, one report and the live Owner policy. */
public final class UserPermissionChanges {
    public static final String STALE = "error.agent.androidUsers.permissionsStale";
    private static final String COARSE = "android.permission.ACCESS_COARSE_LOCATION";
    private static final String FINE = "android.permission.ACCESS_FINE_LOCATION";
    private static final String BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION";

    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private UserPermissionChanges() {}

    /** A release is a single device's preview, never a fleet-wide action. Legacy edits and scans still work. */
    public static boolean validRelease(String type, String payload, boolean bulk) {
        if (!"apps.permissions".equalsIgnoreCase(type) || payload == null || payload.trim().isEmpty()) return true;
        try {
            JsonNode change = STRICT.readTree(payload);
            return !change.has("release") || (!bulk && validEntries(change));
        } catch (java.io.IOException malformed) {
            return false;
        }
    }

    private static boolean validEntries(JsonNode change) {
        JsonNode rows = change.path("release");
        if (change.size() != 1 || !rows.isArray() || rows.isEmpty() || rows.size() > 100) return false;
        Set<String> seen = new HashSet<>();
        for (JsonNode row : rows) {
            String pkg = row.path("pkg").asText("");
            String name = row.path("permission").asText("");
            JsonNode time = row.path("firstInstallTime");
            if (row.size() != 4 || !row.path("pkg").isTextual() || !row.path("permission").isTextual()
                    || !pkg.matches("[A-Za-z0-9_.]{1,255}") || !name.matches("[A-Za-z0-9_.]{1,255}")
                    || !Set.of("unknown", "legacy").contains(row.path("origin").asText(""))
                    || !time.isIntegralNumber() || !time.canConvertToLong()
                    || time.longValue() <= 0 || time.longValue() > 9007199254740991L
                    || !seen.add(pkg + ":" + name)) return false;
        }
        return true;
    }

    public static boolean currentRelease(Long issued, long now) {
        return issued != null && issued <= now && issued > now - AndroidUsers.MAX_AGE;
    }

    public static boolean blockedAtDelivery(DesiredConfig policy, JsonNode change) {
        if (!change.has("release")) return managed(policy, change.path("pkg").asText(), change);
        if (!validEntries(change)) return true;
        for (JsonNode item : change.get("release")) {
            if (managed(policy, item.path("pkg").asText(), item)) return true;
        }
        return false;
    }

    public static boolean managed(DesiredConfig policy, String pkg, JsonNode change) {
        if (policy == null || policy.getAppPermissions() == null) return false;
        for (DesiredAppPermissions app : policy.getAppPermissions()) {
            if (!app.getPackageName().equals(pkg)) continue;
            String permission = change.path("permission").asText("");
            if (change.has("locationMode") || LOCATION_PERMISSIONS.contains(permission)) {
                return app.getPermissions().keySet().stream().anyMatch(LOCATION_PERMISSIONS::contains);
            }
            return app.getPermissions().containsKey(permission);
        }
        return false;
    }

    /** scanCommandId is a console concurrency token. The device independently validates the opaque revision. */
    public static String validate(ObjectNode payload, JsonNode body, String saved, long now, boolean queuing) {
        ObjectNode report = AndroidUsers.parse(saved);
        if (!UserPermissionReport.matches(payload, report)
                || !report.path("revision").equals(body.get("revision"))
                || (queuing && !report.path("commandId").equals(body.get("scanCommandId")))
                || report.path("reportedAt").longValue() <= now - AndroidUsers.MAX_AGE
                || report.path("reportedAt").longValue() > now) return STALE;
        if (report.has("readOnlyReason")) return UserAppOperations.PROTECTED;
        for (JsonNode result : report.path("results")) {
            if ("failed".equals(result.path("status").asText())) return STALE;
        }
        JsonNode changes = body.path("changes");
        if (!changes.isArray() || changes.size() == 0 || changes.size() > 32) return AndroidUsers.INVALID;
        Map<String, JsonNode> permissions = new HashMap<>();
        for (JsonNode p : report.path("permissions")) permissions.put(p.get("name").textValue(), p);
        Set<String> seen = new HashSet<>();
        for (JsonNode change : changes) {
            if (change.has("locationMode")) {
                if (!seen.add("location") || !location(change, permissions)) return AndroidUsers.INVALID;
            } else {
                String name = change.path("permission").asText("");
                String state = change.path("state").asText("");
                if (change.size() != 2 || !change.path("permission").isTextual() || "location".equals(name)
                        || LOCATION_PERMISSIONS.contains(name)
                        || !seen.add(name) || !Set.of("grant", "deny", "default").contains(state)
                        || !editable(permissions.get(name), "grant".equals(state))) return AndroidUsers.INVALID;
            }
        }
        payload.set("revision", report.get("revision"));
        payload.set("changes", changes);
        return null;
    }

    private static boolean editable(JsonNode permission, boolean grant) {
        return permission != null && !permission.path("configured").booleanValue()
                && !"unknown".equals(permission.path("policy").asText())
                && (!grant || permission.path("canGrant").booleanValue());
    }

    private static boolean location(JsonNode change, Map<String, JsonNode> permissions) {
        if (change.size() != 3 || !change.path("precise").isBoolean() || !change.path("permissions").isArray()) return false;
        String mode = change.path("locationMode").asText("");
        boolean precise = change.get("precise").booleanValue();
        boolean grant = "foreground".equals(mode) || "always".equals(mode);
        if (!grant && (precise || !Set.of("default", "deny").contains(mode))) return false;
        Set<String> expected = new HashSet<>(permissions.keySet());
        expected.retainAll(LOCATION_PERMISSIONS);
        if (expected.isEmpty() || (grant && !expected.contains(precise ? FINE : COARSE))
                || ("always".equals(mode) && !expected.contains(BACKGROUND))) return false;
        for (JsonNode item : change.get("permissions")) {
            String name = item.textValue();
            if (!expected.remove(name)) return false;
            boolean granting = "grant".equals(UserPermissionReport.locationState(change, name));
            if (!editable(permissions.get(name), granting)) return false;
        }
        return expected.isEmpty();
    }
}
