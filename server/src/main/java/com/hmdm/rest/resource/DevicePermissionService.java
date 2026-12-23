/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppPermission;
import com.hmdm.persistence.mapper.AgentDeviceMapper;
import com.hmdm.persistence.mapper.ConfigurationMapper;
import com.hmdm.persistence.mapper.DeviceMapper;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.resource.support.DevicePermissionPolicy;
import com.hmdm.rest.resource.support.DevicePermissionPolicy.App;
import com.hmdm.security.SecurityContext;
import com.hmdm.util.AgentCapabilityTokens;
import com.hmdm.util.DesiredConfigBuilder;

import javax.inject.Inject;
import java.util.*;

public class DevicePermissionService {
    static final String INVALID = "error.device.permissions.invalid";
    static final String STALE = "error.device.permissions.stale";
    private static final int MAX_CHANGES = 256;
    private final DeviceMapper devices;
    private final AgentDeviceMapper agents;
    private final ConfigurationMapper configs;
    private final DeviceDAO access;
    private final UnsecureDAO data;

    @Inject
    public DevicePermissionService(DeviceMapper devices, AgentDeviceMapper agents, ConfigurationMapper configs,
                                   DeviceDAO access, UnsecureDAO data) {
        this.devices = devices;
        this.agents = agents;
        this.configs = configs;
        this.access = access;
        this.data = data;
    }

    public Response read(String number) {
        if (!SecurityContext.get().hasPermission("configurations")) return Response.PERMISSION_DENIED();
        return data.inOneSnapshot(() -> policy(devices.permissionDevice(number, false), null));
    }

    public Response save(String number, JsonNode body) {
        SecurityContext security = SecurityContext.get();
        if (!security.hasPermission("configurations") || !security.hasPermission("edit_devices")) {
            return Response.PERMISSION_DENIED();
        }
        return data.withLockedPolicy(number, device -> policy(device, Objects.requireNonNull(body)));
    }

    private Response policy(Device device, JsonNode change) {
        SecurityContext security = SecurityContext.get();
        if (!access.isAccessibleToUser(device) || device.getConfigurationId() == null) return Response.PERMISSION_DENIED();
        String number = device.getNumber();
        boolean editable = security.hasPermission("edit_devices") && device.getWipedAt() == null;
        int id = device.getConfigurationId();
        if (change != null && !editable) return Response.PERMISSION_DENIED();
        Configuration cfg = configs.checkConfigurationAccess(device.getCustomerId(), security.getCurrentUser().get().getId(), id);
        if (cfg == null) return Response.PERMISSION_DENIED();
        cfg.setManagedAppPermissions(configs.getManagedAppPermissions(id));
        List<Application> apps = configs.getPlainConfigurationAppsOptimized(id);
        for (Application app : apps) {
            if (app.getCustomerId() != device.getCustomerId() && !app.isCommonApplication()) return Response.PERMISSION_DENIED();
        }
        apps = com.hmdm.util.DesiredConfigBuilder.overrideApps(cfg, apps, data.getAppOverrides(new Integer[]{device.getId()}));
        Set<String> capabilities = AgentCapabilityTokens.flatten(agents.getDeviceCapabilities(number));
        boolean supported = capabilities.contains(DesiredConfigBuilder.CAPABILITY)
                && capabilities.contains(DesiredConfigBuilder.APP_PERMISSIONS_CAPABILITY);
        List<DeviceAppPermission> rules = new ArrayList<>(data.getDeviceAppPermissions(device.getId()));
        String scan = devices.latestPermissionScan(number);
        DevicePermissionPolicy view = new DevicePermissionPolicy(device.getId(), cfg, apps, rules, scan, editable, supported);
        if (device.getWifiRadioOverride() != null) view.wifiRadioOff = "off".equals(device.getWifiRadioOverride());
        if (change == null) return Response.OK(view);
        if (!view.version.equals(change.path("version").textValue())) return Response.ERROR(STALE);

        // Returning an error commits the transaction. Validate the entire batch before the first write.
        Map<App, Map<String, String>> plan = plan(view, change);
        if (plan.isEmpty()) return Response.ERROR(INVALID);
        plan.forEach((app, edits) -> apply(device.getId(), app, edits, rules));
        DevicePermissionPolicy updated = new DevicePermissionPolicy(device.getId(), cfg, apps, rules, scan, editable, supported);
        updated.wifiRadioOff = view.wifiRadioOff;
        updated.changed = !view.sameEffectivePolicy(updated);
        return Response.OK(updated);
    }

    private static Map<App, Map<String, String>> plan(DevicePermissionPolicy view, JsonNode request) {
        JsonNode batch = request.get("changes");
        if (batch != null && (request.size() != 2 || !batch.isArray() || batch.size() > MAX_CHANGES)) {
            return Collections.emptyMap();
        }
        // Older consoles send a single edit alongside version.
        Iterable<JsonNode> changes = batch == null ? Collections.singletonList(request) : batch;
        Map<App, Map<String, String>> plan = new LinkedHashMap<>();
        for (JsonNode change : changes) {
            if (!change.path("applicationId").isInt() || !change.path("packageName").isTextual()
                    || (batch != null && change.has("version"))) return Collections.emptyMap();
            App app = find(view, change);
            if (app == null) return Collections.emptyMap();
            Map<String, String> edits = app.changes(change, view.supported);
            Map<String, String> pending = plan.computeIfAbsent(app, key -> new LinkedHashMap<>());
            if (edits.isEmpty() || !Collections.disjoint(pending.keySet(), edits.keySet())) return Collections.emptyMap();
            pending.putAll(edits);
        }
        for (Map.Entry<App, Map<String, String>> entry : plan.entrySet()) {
            Set<String> keys = new HashSet<>(entry.getKey().overrides.keySet());
            entry.getValue().forEach((key, value) -> {
                if (value == null) keys.remove(key);
                else keys.add(key);
            });
            if (keys.size() > ConfigurationResource.MAX_RULES_PER_APP) return Collections.emptyMap();
        }
        return plan;
    }

    private void apply(int deviceId, App app, Map<String, String> edits, List<DeviceAppPermission> rules) {
        for (Map.Entry<String, String> edit : edits.entrySet()) {
            String permission = edit.getKey();
            if (Objects.equals(app.overrides.get(permission), edit.getValue())) continue;
            DeviceAppPermission rule = new DeviceAppPermission();
            rule.setDeviceId(deviceId);
            rule.setApplicationId(app.applicationId);
            rule.setPackageName(app.packageName);
            rule.setPermission(permission);
            rule.setState(edit.getValue());
            rules.removeIf(old -> old.getApplicationId().equals(app.applicationId) && old.getPackageName().equals(app.packageName)
                    && old.getPermission().equals(permission));
            if (rule.getState() == null) {
                if (devices.deleteDeviceAppPermission(rule) != 1) throw new IllegalStateException(STALE);
            } else {
                if (devices.saveDeviceAppPermission(rule) != 1) throw new IllegalStateException(STALE);
                rules.add(rule);
            }
        }
    }

    private static App find(DevicePermissionPolicy view, JsonNode change) {
        for (App app : view.apps) {
            if (app.applicationId == change.path("applicationId").intValue()
                    && app.packageName.equals(change.path("packageName").textValue())) return app;
        }
        return null;
    }
}
