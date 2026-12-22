/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;

import java.util.List;
import java.util.function.IntFunction;

import static com.hmdm.util.CommandPayloads.USER_INSTALL;
import static com.hmdm.util.CommandPayloads.USER_UNINSTALL;

/** Reconciles only managed secondary users with a complete, recent package inventory. */
public final class UserAppOverrideReconciler {
    private static final String OBSERVED_AT = "overrideInventoryCollectedAt";

    private UserAppOverrideReconciler() {}

    public static void reconcile(Device device, List<DeviceAppOverride> rows, JsonNode roster,
                                 AgentCommandDAO commands, long now) {
        if (roster == null || device.getWipedAt() != null) return;
        for (DeviceAppOverride row : rows) {
            if (!managedSecondary(roster, row.getSerialNumber())) continue;
            int serial = row.getSerialNumber();
            String report = commands.userApps(device.getId(), serial);
            ObjectNode inventory = freshInventory(report, serial, now);
            if (inventory == null) continue;
            String type = type(row);
            ObjectNode payload = desired(row, inventory, report);
            if (payload == null) continue;
            AgentCommand command = new AgentCommand();
            command.setDeviceNumber(device.getNumber());
            command.setType(type);
            command.setRequiresCapability(UserAppOperations.CAPABILITY);
            command.setAndroidUserApproved(true);
            command.setStatus("pending");
            command.setCreatedAt(now);
            if (UserAppOperations.delivery(command, payload, roster, now, ignored -> report) == null) continue;
            long collectedAt = inventory.path("collectedAt").longValue();
            command.setPayload(payload.put(OBSERVED_AT, collectedAt).toString());
            commands.insertUserAppOverride(command, serial, collectedAt);
        }
    }

    public static boolean automatic(AgentCommand command) {
        ObjectNode payload = AndroidUsers.parse(command.getPayload());
        return command.isAndroidUserApproved() && payload != null && payload.has(OBSERVED_AT);
    }

    /** Recheck the current override under the policy lock and return the payload to send on the wire. */
    public static ObjectNode delivery(AgentCommand command, List<DeviceAppOverride> rows, JsonNode roster,
                                      long now, IntFunction<String> reports) {
        ObjectNode payload = AndroidUsers.parse(command.getPayload());
        if (payload == null) return null;
        JsonNode observedAt = payload.remove(OBSERVED_AT);
        int serial = AndroidUsers.serial(payload.get("serialNumber"));
        if (observedAt == null || !AndroidUsers.timestamp(observedAt) || !managedSecondary(roster, serial)) return null;
        String report = reports.apply(serial);
        ObjectNode inventory = freshInventory(report, serial, now);
        if (inventory == null || inventory.path("collectedAt").longValue() < observedAt.longValue()) return null;
        for (DeviceAppOverride row : rows) {
            if (row.getSerialNumber() != serial || !row.getPackageName().equals(payload.path("packageName").textValue())
                    || !command.getType().equals(type(row))) continue;
            if (payload.equals(desired(row, inventory, report))) {
                return UserAppOperations.delivery(command, payload, roster, now, ignored -> report);
            }
        }
        return null;
    }

    private static String type(DeviceAppOverride row) {
        if ("install".equals(row.getMode())) return USER_INSTALL;
        if ("uninstall".equals(row.getMode())) return USER_UNINSTALL;
        return null;
    }

    private static ObjectNode desired(DeviceAppOverride row, ObjectNode inventory, String report) {
        String pkg = row.getPackageName();
        int serial = row.getSerialNumber();
        if (pkg == null || "android".equals(pkg) || "com.mdmesh.agent".equals(pkg)) return null;
        JsonNode installed = null;
        for (JsonNode app : inventory.path("apps")) {
            if (pkg.equals(app.path("pkg").textValue())) {
                installed = app;
                break;
            }
        }
        if (USER_INSTALL.equals(type(row))) {
            // A higher or unknown installed version is never downgraded by background reconciliation.
            if (installed != null && (!installed.path("versionCode").isIntegralNumber()
                    || installed.path("versionCode").longValue() >= row.getVersionCode())) return null;
            ObjectNode payload = AndroidUsers.parse(row.getPayload());
            if (payload == null || !pkg.equals(payload.path("packageName").textValue())
                    || AndroidUsers.serial(payload.get("serialNumber")) != serial
                    || AndroidUsers.serial(payload.get("versionCode")) != row.getVersionCode()) return null;
            return payload;
        }
        if (!USER_UNINSTALL.equals(type(row)) || installed == null) return null;
        ObjectNode identity = ((ObjectNode) installed).deepCopy().put("packageName", pkg);
        return UserAppOperations.fromInventory(USER_UNINSTALL, serial, identity, ignored -> report);
    }

    private static boolean managedSecondary(JsonNode roster, int serial) {
        if (roster == null || serial <= 0) return false;
        for (JsonNode user : roster.path("users")) {
            if (AndroidUsers.serial(user.get("serialNumber")) == serial) {
                return "secondary".equals(user.path("type").asText()) && user.path("canManageApps").booleanValue()
                        && !"stopped".equals(user.path("sessionState").asText());
            }
        }
        return false;
    }

    private static ObjectNode freshInventory(String report, int serial, long now) {
        ObjectNode inventory = AndroidUserApps.detail(report);
        if (inventory == null || AndroidUsers.serial(inventory.get("serialNumber")) != serial
                || !inventory.path("apps").isArray() || !AndroidUsers.timestamp(inventory.path("collectedAt"))) return null;
        long collectedAt = inventory.path("collectedAt").longValue();
        return collectedAt > now - AndroidUsers.MAX_AGE && collectedAt <= now ? inventory : null;
    }
}
