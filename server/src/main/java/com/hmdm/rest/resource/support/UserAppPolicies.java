/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.util.DesiredConfigBuilder;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Owner membership follows the configuration. Android shares the APK version across all users. */
public final class UserAppPolicies {
    private static final String ERROR = "error.agent.androidUsers.";
    private UserAppPolicies() {}

    public static boolean present(JsonNode roster, int serial) {
        for (JsonNode user : roster.path("users")) {
            if (serial >= 0 && serial == AndroidUsers.serial(user.get("serialNumber"))) return true;
        }
        return false;
    }

    public static boolean valid(JsonNode body, int serial) {
        return serial >= 0 && body != null && body.isObject()
                && AndroidUsers.serial(body.get("confirmSerialNumber")) == serial
                && body.path("packageName").asText("").matches("[A-Za-z0-9_][A-Za-z0-9_.]{0,254}")
                && Arrays.asList("inherit", "install", "uninstall", "unmanaged").contains(body.path("mode").textValue());
    }

    public static DeviceAppOverride rule(Device device, int serial, JsonNode body) {
        DeviceAppOverride row = new DeviceAppOverride();
        row.setDeviceId(device.getId());
        row.setSerialNumber(serial);
        row.setPackageName(body.get("packageName").textValue());
        row.setMode(body.get("mode").textValue());
        if ("install".equals(row.getMode())) {
            row.setApplicationId(AndroidUsers.serial(body.get("applicationId")));
            row.setVersionId(AndroidUsers.serial(body.get("versionId")));
            row.setVersionCode(AndroidUsers.serial(body.get("versionCode")));
        }
        return row;
    }

    private static ObjectNode entry(String pkg) {
        return JsonNodeFactory.instance.objectNode().put("packageName", pkg)
                .put("mode", "inherit").put("profileMode", "unmanaged");
    }

    public static ObjectNode view(Configuration cfg, List<Application> apps, List<DeviceAppOverride> rules, int serial) {
        Map<String, ObjectNode> entries = new TreeMap<>();
        for (Application app : apps) {
            if (app == null || app.getPkg() == null) continue;
            ObjectNode item = entries.computeIfAbsent(app.getPkg(), UserAppPolicies::entry);
            if (app.isSystem()) item.put("system", true);
            if (app.getAction() == DesiredConfigBuilder.ACTION_INSTALL) {
                item.put("profileMode", "install").put("profileVersionCode", app.getVersionCode());
            } else if (app.getAction() == DesiredConfigBuilder.ACTION_UNINSTALL) item.put("profileMode", "uninstall");
        }
        for (DeviceAppOverride rule : rules) {
            if (rule.getSerialNumber() != serial) continue;
            ObjectNode item = entries.computeIfAbsent(rule.getPackageName(), UserAppPolicies::entry);
            item.put("mode", rule.getMode());
            if ("install".equals(rule.getMode())) {
                item.put("versionCode", rule.getVersionCode()).put("applicationId", rule.getApplicationId())
                        .put("versionId", rule.getVersionId());
            }
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode().put("profileName", cfg.getName());
        out.putArray("rules").addAll(entries.values());
        return out;
    }

    public static String validate(DeviceAppOverride row, Configuration cfg, List<Application> apps,
                                  List<DeviceAppOverride> rules, JsonNode body) {
        String pkg = row.getPackageName();
        int serial = row.getSerialNumber();
        boolean reset = "inherit".equals(row.getMode());
        if (!reset && !DesiredConfigBuilder.canOverrideApp(cfg, apps, pkg)) {
            return UserAppOperations.protectedPackage(pkg, apps) || !DesiredConfigBuilder.canOverrideApp(null, apps, pkg)
                    ? ERROR + "appSystem" : ERROR + "appKiosk";
        }
        boolean removal = "uninstall".equals(row.getMode());
        int version = row.getVersionCode();
        for (Application app : serial == 0 ? apps : DesiredConfigBuilder.overrideApps(cfg, apps, rules)) {
            if (app == null || !pkg.equals(app.getPkg())) continue;
            if (serial == 0 && reset) {
                if (app.getAction() == DesiredConfigBuilder.ACTION_UNINSTALL) removal = true;
                if (app.getAction() == DesiredConfigBuilder.ACTION_INSTALL) version = app.getVersionCode();
            }
            if (serial != 0 && version > 0 && app.getAction() == DesiredConfigBuilder.ACTION_INSTALL
                    && app.getVersionCode() > 0 && app.getVersionCode() != version) return ERROR + "appVersionPinned";
        }
        if (removal && !body.path("confirmRemoval").booleanValue()) return ERROR + "appConfirmRemoval";
        if (version > 0) {
            if (!body.path("confirmSharedUpdate").booleanValue()) return UserAppOperations.VERSION;
            for (DeviceAppOverride other : rules) {
                if (other.getSerialNumber() != serial && pkg.equals(other.getPackageName())
                        && "install".equals(other.getMode()) && other.getVersionCode() != version) return ERROR + "appSharedVersion";
            }
        }
        return null;
    }
}
