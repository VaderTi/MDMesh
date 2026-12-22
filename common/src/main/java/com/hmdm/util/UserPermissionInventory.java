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
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** A bounded read-only snapshot, bound to the approved user scan. */
public final class UserPermissionInventory {
    public static final String CAPABILITY = "device.androidUserPermissionInventory";
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private UserPermissionInventory() {}

    public static ObjectNode validated(AgentCommand command, String detail) {
        if (command == null || !CommandPayloads.USER_PERMISSION_INVENTORY.equals(command.getType())
                || !CAPABILITY.equals(command.getRequiresCapability()) || !command.isAndroidUserApproved()
                || detail == null || detail.length() > 49152 || detail.getBytes(StandardCharsets.UTF_8).length > 49152) return null;
        try {
            JsonNode target = JSON.readTree(command.getPayload());
            JsonNode report = JSON.readTree(detail);
            Integer serial = CommandPayloads.serialOf(command.getPayload());
            if (serial == null || target.size() != 1 || !report.isObject()
                    || !target.get("serialNumber").equals(report.get("serialNumber"))
                    || !report.path("collectedAt").isIntegralNumber() || !report.path("collectedAt").canConvertToLong()
                    || report.path("collectedAt").longValue() <= 0
                    || !report.path("totalApps").isIntegralNumber() || !report.path("totalApps").canConvertToInt()
                    || report.path("totalApps").intValue() < 0 || !report.path("complete").isBoolean()
                    || !report.path("apps").isArray() || report.path("apps").size() > report.path("totalApps").intValue()
                    || report.path("complete").booleanValue() != (report.path("apps").size() == report.path("totalApps").intValue())) return null;
            Set<String> packages = new HashSet<>();
            for (JsonNode app : report.path("apps")) {
                if (!app.isObject() || !app.path("pkg").isTextual()
                        || !app.path("pkg").textValue().matches("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
                        || app.path("pkg").textValue().length() > 255 || !packages.add(app.path("pkg").textValue())
                        || !app.path("label").isTextual() || app.path("label").textValue().length() > 512
                        || !app.path("permissions").isArray() || app.path("permissions").size() > 256) return null;
                Set<String> names = new HashSet<>();
                for (JsonNode permission : app.path("permissions")) {
                    ObjectNode probe = permission.isObject() ? ((ObjectNode) permission).deepCopy() : null;
                    if (probe == null || !names.add(probe.path("name").asText())) return null;
                    probe.put("canGrant", false);
                    if (!UserPermissionReport.validPermission(probe, false)) return null;
                    ((ObjectNode) permission).retain("name", "policy", "granted", "appOp", "fixed", "ambiguous",
                            "origin", "restriction", "implicit", "configured");
                }
                ((ObjectNode) app).retain("pkg", "label", "permissions");
            }
            return ((ObjectNode) report).retain("serialNumber", "collectedAt", "totalApps", "complete", "apps");
        } catch (Exception e) { return null; }
    }
}
