/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.ApplicationDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.ApplicationType;
import com.hmdm.persistence.domain.ApplicationVersion;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.util.CommandPayloads;
import com.hmdm.util.DesiredConfigBuilder;
import com.hmdm.util.UserPermissionInventory;
import com.hmdm.util.UserPermissionReport;

import java.net.URI;
import java.util.List;
import java.util.function.IntFunction;

import static com.hmdm.rest.resource.support.AndroidUsers.serial;
import static com.hmdm.util.CommandPayloads.USER_EXISTING;
import static com.hmdm.util.CommandPayloads.USER_INSTALL;
import static com.hmdm.util.CommandPayloads.USER_UNINSTALL;

/** Rebuild each user app command from a trusted source. No generic command, client URL or raw payload passes. */
public final class UserAppOperations {
    public static final String CAPABILITY = "device.androidUserApps";
    public static final String CHANGED = "error.agent.androidUsers.appChanged";
    public static final String PROTECTED = "error.agent.androidUsers.appProtected";
    public static final String VERSION = "error.agent.androidUsers.appVersion";


    private UserAppOperations() {}

    public static String capability(String type) {
        if (CommandPayloads.USER_PERMISSION_INVENTORY.equals(type)) return UserPermissionInventory.CAPABILITY;
        return CommandPayloads.userPermissionCommand(type) ? UserPermissionReport.CAPABILITY : CAPABILITY;
    }

    /** A legacy agent ignores an unknown serial and would perform a targeted request in Owner. */
    public static boolean misdirected(String type, String payload, String capability) {
        if (!"app.install".equalsIgnoreCase(type) && !"app.uninstall".equalsIgnoreCase(type)
                && !"apps.permissions".equalsIgnoreCase(type)) return false;
        if (CAPABILITY.equals(capability) || UserPermissionReport.CAPABILITY.equals(capability)
                || UserPermissionInventory.CAPABILITY.equals(capability)) return true;
        ObjectNode body = AndroidUsers.parse(payload);
        return body != null && (body.has("serialNumber") || body.has("sourceSerialNumber") || body.has("confirmSerialNumber")
                || ("apps.permissions".equalsIgnoreCase(type) && (body.has("scanCommandId") || body.has("changes")
                || body.has("revision") || body.has("firstInstallTime") || body.has("signerSha256"))));
    }

    public static boolean available(JsonNode roster, int serial, String type, JsonNode body) {
        if (CommandPayloads.USER_PERMISSION_INVENTORY.equals(type)) {
            if (roster == null || serial <= 0 || !roster.path("complete").asBoolean()) return false;
            for (JsonNode row : roster.path("users")) {
                if (serial(row.get("serialNumber")) == serial) {
                    return "secondary".equals(row.path("type").asText())
                            && row.path("canManageApps").asBoolean()
                            && ("foreground".equals(row.path("sessionState").asText())
                                || "background".equals(row.path("sessionState").asText()));
                }
            }
            return false;
        }
        return available(roster, serial) && (!USER_EXISTING.equals(type)
                || available(roster, serial(body.get("sourceSerialNumber"))));
    }

    private static boolean available(JsonNode roster, int serial) {
        if (roster == null || serial < 0) return false;
        for (JsonNode row : roster.path("users")) {
            if (serial(row.get("serialNumber")) == serial) {
                return (row.path("canManageApps").booleanValue() || row.path("canManageAppPermissions").booleanValue())
                        && !"stopped".equals(row.path("sessionState").asText());
            }
        }
        return false;
    }

    private static JsonNode installed(String report, int serial, String pkg) {
        ObjectNode inventory = AndroidUserApps.detail(report);
        if (inventory == null || serial(inventory.get("serialNumber")) != serial) return null;
        for (JsonNode app : inventory.path("apps")) {
            if (pkg.equals(app.path("pkg").textValue())) return app;
        }
        return null;
    }

    /** The signer comes only from the last successful scan. An uninstall also binds this installation instance. */
    public static ObjectNode fromInventory(String type, int target, JsonNode body, IntFunction<String> reports) {
        boolean copy = USER_EXISTING.equals(type);
        if (!copy && !USER_UNINSTALL.equals(type) && !CommandPayloads.userPermissionCommand(type)) return null;
        int source = copy ? serial(body.get("sourceSerialNumber")) : target;
        String pkg = body.path("packageName").textValue();
        if (pkg == null || source < 0 || target < 0 || (copy && source == target)) return null;
        JsonNode app = installed(reports.apply(source), source, pkg);
        if (app == null || !app.path("versionCode").isIntegralNumber()
                || !app.get("versionCode").equals(body.get("versionCode"))
                || !app.path("signerSha256").equals(body.get("signerSha256"))
                || !app.path("signerSha256").asText("").matches("[a-f0-9]{64}")) return null;
        ObjectNode payload = JsonNodeFactory.instance.objectNode().put("serialNumber", target)
                .put("packageName", pkg).put("signerSha256", app.get("signerSha256").asText());
        payload.set("versionCode", app.get("versionCode"));
        if (copy) {
            if (installed(reports.apply(target), target, pkg) != null) return null;
            payload.put("sourceSerialNumber", source);
        } else {
            if (!AndroidUsers.timestamp(app.path("firstInstallTime"))
                    || !app.get("firstInstallTime").equals(body.get("firstInstallTime"))) return null;
            payload.set("firstInstallTime", app.get("firstInstallTime"));
        }
        return payload;
    }

    public static ObjectNode fromLibrary(Device device, int target, JsonNode body, ApplicationDAO applications,
                                         ConfigAppInstaller installer) {
        int appId = serial(body.get("applicationId"));
        int versionId = serial(body.get("versionId"));
        if (appId <= 0 || versionId <= 0 || !body.path("confirmSharedUpdate").booleanValue()) return null;
        Application app = applications.getApplicationById(appId);
        if (app == null || app.isSystem() || app.getType() != ApplicationType.app || app.getPkg() == null
                || !app.getPkg().equals(body.path("packageName").textValue())) return null;
        for (ApplicationVersion version : applications.getApplicationVersions(appId)) {
            if (!Integer.valueOf(versionId).equals(version.getId()) || !Integer.valueOf(appId).equals(version.getApplicationId())
                    || version.getVersionCode() <= 0 || version.getVersionCode() != serial(body.get("versionCode"))) continue;
            String built = installer.libraryPayload(device, app.getPkg(), version);
            ObjectNode payload = AndroidUsers.parse(built);
            if (payload == null) return null;
            // Uploaded bundles also store a display name for each part. Only the URL and digest go on the wire.
            for (JsonNode part : payload.path("parts")) {
                if (part.isObject()) ((ObjectNode) part).retain("url", "sha256");
            }
            payload.put("serialNumber", target).put("confirmSharedUpdate", true);
            return validLibraryPayload(payload) ? payload : null;
        }
        return null;
    }

    private static boolean validLibraryPayload(JsonNode payload) {
        if (!payload.path("confirmSharedUpdate").booleanValue() || serial(payload.get("versionCode")) <= 0
                || !payload.path("packageName").asText("").matches("[A-Za-z0-9_][A-Za-z0-9_.]{0,254}")) return false;
        if (!payload.has("parts")) return payload.size() == 6 && validApk(payload);
        JsonNode parts = payload.get("parts");
        if (payload.size() != 5 || !parts.isArray() || parts.size() == 0 || parts.size() > 128) return false;
        for (JsonNode part : parts) if (part.size() != 2 || !validApk(part)) return false;
        return true;
    }

    private static boolean validApk(JsonNode apk) {
        if (!apk.path("sha256").asText("").matches("[0-9a-f]{64}")) return false;
        try {
            URI url = URI.create(apk.path("url").asText(""));
            return ("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
                    && url.getHost() != null && url.getUserInfo() == null;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /** The Owner's policies govern its own membership. Library installs can change a shared APK anywhere. */
    public static boolean allowed(String type, JsonNode payload, DesiredConfig policy, List<Application> apps) {
        return refusal(type, payload, policy, apps, java.util.Collections.emptyList()) == null;
    }

    private static final String ERROR = "error.agent.androidUsers.";

    public static String refusal(String type, JsonNode payload, DesiredConfig policy, List<Application> apps,
                                 List<DeviceAppOverride> rules) {
        int serial = serial(payload.get("serialNumber"));
        boolean owner = serial == 0;
        boolean uninstall = USER_UNINSTALL.equals(type);
        boolean permissions = CommandPayloads.USER_PERMISSION_SET.equals(type);
        String pkg = payload.path("packageName").asText();
        if (CommandPayloads.USER_PERMISSION_SCAN.equals(type) || CommandPayloads.USER_PERMISSION_INVENTORY.equals(type)) return null;
        if (protectedPackage(pkg, apps)) return ERROR + "appSystem";
        for (DeviceAppOverride rule : rules) {
            if (!pkg.equals(rule.getPackageName()) || permissions) continue;
            boolean target = rule.getSerialNumber() == serial;
            if ("install".equals(rule.getMode())) {
                if (uninstall && target) return ERROR + "appOverrideInstall";
                if ((USER_INSTALL.equals(type) || (target && USER_EXISTING.equals(type)))
                        && rule.getVersionCode() != payload.path("versionCode").longValue()) return ERROR + "appSharedVersion";
            }
            if (target && !uninstall && "uninstall".equals(rule.getMode())) return ERROR + "appOverrideUninstall";
        }
        for (Application app : apps) {
            if (app == null || !pkg.equals(app.getPkg()) || app.getAction() != DesiredConfigBuilder.ACTION_INSTALL) continue;
            if (owner && uninstall) return ERROR + "appProfileInstall";
            if ((USER_INSTALL.equals(type) || (owner && USER_EXISTING.equals(type))) && app.getVersionCode() > 0
                    && app.getVersionCode() != payload.path("versionCode").longValue()) return ERROR + "appVersionPinned";
        }
        if (!owner || policy == null) return null;
        if (permissions) {
            for (JsonNode change : payload.path("changes")) {
                if (UserPermissionChanges.managed(policy, pkg, change)) return ERROR + "appManagedPermission";
            }
        }
        if (uninstall || permissions) return kioskProtected(policy, pkg) ? ERROR + "appKiosk" : null;
        if (contains(policy.getAppUninstallPackages(), pkg)) return ERROR + "appProfileUninstall";
        return policy.getAppAccess() != null && policy.getAppAccess().isEnabled()
                && !contains(policy.getAppAccess().getAllowedPackages(), pkg) ? ERROR + "appNotAllowed" : null;
    }

    public static boolean protectedPackage(String pkg, List<Application> apps) {
        return !DesiredConfigBuilder.canOverrideApp(null, apps, pkg);
    }

    public static boolean kioskProtected(DesiredConfig policy, String pkg) {
        return policy != null && policy.getKiosk() != null && (pkg.equals(policy.getKiosk().getPinPackage())
                || contains(policy.getKiosk().getAllowedPackages(), pkg));
    }

    private static boolean contains(List<String> names, String pkg) {
        return names != null && names.contains(pkg);
    }

    public static ObjectNode delivery(AgentCommand command, JsonNode roster, long now, IntFunction<String> reports) {
        return delivery(command, AndroidUsers.parse(command.getPayload()), roster, now, reports);
    }

    static ObjectNode delivery(AgentCommand command, ObjectNode payload, JsonNode roster, long now,
                               IntFunction<String> reports) {
        Long issued = command.getCreatedAt();
        if (!command.isAndroidUserApproved() || issued == null || issued <= now - AndroidUsers.MAX_AGE || issued > now
                || !capability(command.getType()).equals(command.getRequiresCapability()) || !CommandPayloads.userAppCommand(command.getType())) {
            return null;
        }
        if (payload == null) return null;
        int target = serial(payload.get("serialNumber"));
        if (!available(roster, target, command.getType(), payload)) return null;
        if (CommandPayloads.USER_PERMISSION_INVENTORY.equals(command.getType())) return payload.size() == 1 ? payload : null;
        if (USER_INSTALL.equals(command.getType())) return validLibraryPayload(payload) ? payload : null;
        ObjectNode expected = fromInventory(command.getType(), target, payload, reports);
        if (expected != null && CommandPayloads.USER_PERMISSION_SET.equals(command.getType())) {
            // Permission edits must also pass UserPermissionChanges.validate under the delivery policy lock.
            expected.set("changes", payload.path("changes"));
            expected.set("revision", payload.path("revision"));
        }
        return payload.equals(expected) ? payload : null;
    }
}
