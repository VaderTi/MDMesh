/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.util;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.domain.AgentCommand;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Validate an untrusted permission result against the delivered operation before it can replace a snapshot. */
public final class UserPermissionReport {
    public static final String CAPABILITY = "device.androidUserAppPermissions";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int LIMIT = 48 * 1024;
    private static final Set<String> POLICIES = Set.of("grant", "deny", "default", "unknown");
    private static final Set<String> OPS = Set.of("allowed", "foreground", "ignored", "errored", "default");
    private static final Set<String> REASONS = Set.of("blocked", "unconfirmed", "changed", "failed");
    private static final Set<String> READ_ONLY = Set.of("protected", "sharedUid", "kiosk");
    private static final String BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION";

    private UserPermissionReport() {}

    public static boolean matches(JsonNode target, JsonNode report) {
        if (target == null || report == null) return false;
        for (String key : new String[]{"serialNumber", "packageName", "versionCode", "firstInstallTime", "signerSha256"}) {
            if (!target.hasNonNull(key) || !target.get(key).equals(report.get(key))) return false;
        }
        return true;
    }

    /** A containment probe against the current non-system app inventory, which calls the package field pkg. */
    public static String identity(ObjectNode report) {
        ObjectNode item = report.deepCopy().retain("versionCode", "firstInstallTime", "signerSha256");
        item.set("pkg", report.get("packageName"));
        return JSON.createArrayNode().add(item).toString();
    }

    public static ObjectNode validated(AgentCommand command, String detail) {
        if (detail == null || detail.length() > LIMIT || detail.getBytes(StandardCharsets.UTF_8).length > LIMIT
                || command.getPayload() == null || !CAPABILITY.equals(command.getRequiresCapability())
                || !CommandPayloads.userPermissionCommand(command.getType()) || !command.isAndroidUserApproved()) return null;
        try {
            JsonNode target = JSON.readTree(command.getPayload());
            JsonNode report = JSON.readTree(detail);
            if (!matches(target, report) || !report.path("revision").isTextual()
                    || !report.get("revision").textValue().matches("[a-f0-9]{64}")) return null;
            if (report.has("readOnlyReason") && !READ_ONLY.contains(report.get("readOnlyReason").asText(""))) return null;
            JsonNode permissions = report.path("permissions");
            if (!permissions.isArray() || permissions.size() > 256) return null;
            Map<String, JsonNode> rows = new HashMap<>();
            for (JsonNode p : permissions) {
                if (!validPermission(p, target.path("serialNumber").intValue() == 0)
                        || rows.put(p.get("name").textValue(), p) != null) return null;
                ((ObjectNode) p).retain("name", "policy", "granted", "configured", "canGrant", "implicit", "appOp", "rule",
                        "origin", "fixed", "ambiguous", "restriction");
            }
            if (!validResults(target.path("changes"), report.path("results"), rows)) return null;
            return ((ObjectNode) report).retain("serialNumber", "packageName", "versionCode", "firstInstallTime",
                    "signerSha256", "revision", "readOnlyReason", "permissions", "results");
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean validPermission(JsonNode p, boolean owner) {
        if (!p.path("name").isTextual() || !p.get("name").textValue().matches("[A-Za-z0-9_.]{1,255}")
                || !POLICIES.contains(p.path("policy").asText("")) || !p.path("canGrant").isBoolean()) return false;
        if (p.has("origin") && !Set.of("manual", "user", "configuration", "unknown", "unmanaged", "legacy")
                .contains(p.path("origin").asText(""))) return false;
        if (p.has("restriction") && !Set.of("android", "location_off").contains(p.path("restriction").asText(""))) return false;
        for (String key : new String[]{"granted", "implicit", "configured", "fixed", "ambiguous"}) {
            if (p.has(key) && !p.get(key).isBoolean()) return false;
        }
        if (p.has("rule") && (owner || !Set.of("grant", "deny").contains(p.get("rule").asText("")))) return false;
        return !p.has("appOp") || OPS.contains(p.get("appOp").asText(""));
    }

    public static String locationState(JsonNode change, String permission) {
        String mode = change.path("locationMode").asText();
        if ("deny".equals(mode) || "default".equals(mode)) return mode;
        if ("android.permission.ACCESS_FINE_LOCATION".equals(permission) && !change.path("precise").booleanValue()) return "deny";
        if (BACKGROUND.equals(permission) && !"always".equals(mode)) return "deny";
        return "grant";
    }

    private static boolean backgroundRestricted(Map<String, JsonNode> rows) {
        boolean granted = false;
        for (String name : Set.of("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")) {
            JsonNode row = rows.get(name);
            if (row == null || !row.path("granted").asBoolean()) continue;
            granted = true;
            if (!Set.of("foreground", "ignored", "errored").contains(row.path("appOp").asText(""))) return false;
        }
        return granted;
    }

    private static boolean confirmed(JsonNode row, String state, boolean applied, Map<String, JsonNode> rows) {
        if (row == null) return false;
        if (!applied) return true;
        if (!state.equals(row.path("policy").asText())) return false;
        boolean blocked = Set.of("ignored", "errored").contains(row.path("appOp").asText(""));
        if ("grant".equals(state)) return row.path("granted").booleanValue() && !blocked;
        if ("deny".equals(state)) {
            if (row.has("granted") && !row.get("granted").booleanValue()) return true;
            if (row.path("ambiguous").asBoolean(false)
                    && !Set.of("manual", "user").contains(row.path("origin").asText(""))) return false;
            return blocked || (BACKGROUND.equals(row.path("name").asText()) && backgroundRestricted(rows));
        }
        return "default".equals(state);
    }

    private static boolean validResults(JsonNode changes, JsonNode results, Map<String, JsonNode> rows) {
        if (!results.isArray() || results.size() != changes.size() || results.size() > 32) return false;
        Map<String, JsonNode> expected = new HashMap<>();
        for (JsonNode change : changes) expected.put(change.path("permission").asText("location"), change);
        for (JsonNode item : results) {
            String key = item.path("permission").textValue();
            JsonNode change = expected.remove(key);
            boolean applied = "applied".equals(item.path("status").asText());
            if (change == null || (!applied && !"failed".equals(item.path("status").asText()))
                    || (item.has("reason") && (applied || !REASONS.contains(item.get("reason").asText(""))))) return false;
            if ("location".equals(key)) {
                boolean backgroundAllowed = false;
                for (JsonNode permission : change.path("permissions")) {
                    String name = permission.textValue();
                    JsonNode row = rows.get(name);
                    String state = locationState(change, name);
                    if (!confirmed(row, state, applied, rows)) return false;
                    if (!BACKGROUND.equals(name) && "grant".equals(state)
                            && !"foreground".equals(row.path("appOp").asText())) backgroundAllowed = true;
                }
                if (applied && "always".equals(change.path("locationMode").asText()) && !backgroundAllowed) return false;
            } else if (!confirmed(rows.get(key), change.path("state").asText(), applied, rows)) return false;
            ((ObjectNode) item).retain("permission", "status", "reason");
        }
        return expected.isEmpty();
    }
}
