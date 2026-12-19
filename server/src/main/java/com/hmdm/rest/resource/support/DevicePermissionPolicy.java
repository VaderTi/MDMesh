/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.ApplicationType;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.DeviceAppPermission;
import com.hmdm.rest.json.agent.DesiredAppPermissions;
import com.hmdm.rest.resource.ConfigurationResource;
import com.hmdm.util.DesiredConfigBuilder;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** The editable inputs are versioned separately from the effective policy sent to the device. */
public final class DevicePermissionPolicy {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COARSE = "android.permission.ACCESS_COARSE_LOCATION";
    private static final String FINE = "android.permission.ACCESS_FINE_LOCATION";
    private static final String BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION";
    public static final Set<String> LOCATION_PERMISSIONS = Set.of(COARSE, FINE, BACKGROUND);

    // Candidate runtime permissions for locally parsed APKs, as in managedAppPermissions.ts.
    private static final Set<String> MANIFEST_NAMES = Set.of(
            "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION", "CAMERA",
            "RECORD_AUDIO", "READ_CONTACTS", "WRITE_CONTACTS", "READ_CALENDAR", "WRITE_CALENDAR",
            "READ_PHONE_STATE", "READ_PHONE_NUMBERS", "CALL_PHONE", "READ_CALL_LOG", "WRITE_CALL_LOG",
            "ADD_VOICEMAIL", "ANSWER_PHONE_CALLS", "READ_SMS", "RECEIVE_SMS", "SEND_SMS", "RECEIVE_WAP_PUSH",
            "RECEIVE_MMS", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
            "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", "READ_MEDIA_VISUAL_USER_SELECTED", "ACCESS_MEDIA_LOCATION",
            "ACTIVITY_RECOGNITION", "BODY_SENSORS", "BODY_SENSORS_BACKGROUND", "POST_NOTIFICATIONS",
            "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE", "NEARBY_WIFI_DEVICES");

    public String version;
    public int configurationId;
    public boolean canEdit, supported, kiosk, wifiRadioOff, changed;
    public final List<App> apps = new ArrayList<>();
    private final Map<String, Map<String, String>> effective;

    public boolean sameEffectivePolicy(DevicePermissionPolicy other) {
        return effective.equals(other.effective);
    }

    public static final class App {
        public final int applicationId;
        public final String packageName;
        public String name;
        public Integer usedVersionId;
        public Integer assignedVersionCode;
        public final Set<String> requestedPermissions = new TreeSet<>();
        public Map<String, String> configuration = Collections.emptyMap();
        public final Map<String, String> overrides = new TreeMap<>();
        public Map<String, String> effective = Collections.emptyMap();
        public boolean inactive, conflict, locationGrantNeedsScan;

        App(int id, String pkg) {
            applicationId = id;
            packageName = pkg;
        }

        private void collectRequested(String manifest, JsonNode installed) {
            JsonNode code = installed == null ? null : installed.get("versionCode");
            boolean matched = code != null && assignedVersionCode != null && code.isIntegralNumber()
                    && code.canConvertToInt() && code.intValue() == assignedVersionCode;
            Set<String> reported = new HashSet<>();
            boolean implicitBackground = false;
            if (installed != null && (code == null || assignedVersionCode == null || matched)) {
                for (JsonNode item : installed.path("permissions")) {
                    String name = item.path("name").textValue();
                    if (ConfigurationResource.validPermissionName(name)) reported.add(name);
                    if (BACKGROUND.equals(name) && item.path("implicit").booleanValue()) implicitBackground = true;
                }
            }
            if (manifest == null) {
                requestedPermissions.addAll(reported);
                return;
            }
            for (String entry : manifest.split(",")) {
                String name = entry.trim();
                if (ConfigurationResource.validPermissionName(name)
                        && (MANIFEST_NAMES.contains(name.substring("android.permission.".length()))
                            || reported.contains(name) || configuration.containsKey(name))) {
                    requestedPermissions.add(name);
                }
            }
            // Android splits fine location into fine + coarse. Accept additions only for the assigned
            // version and a declared foreground level. Never infer precise access from a scan.
            boolean fine = requestedPermissions.contains(FINE);
            boolean coarse = requestedPermissions.contains(COARSE);
            boolean confirmedFine = matched && reported.contains(FINE);
            if (fine && confirmedFine && reported.contains(COARSE)) requestedPermissions.add(COARSE);
            if (matched && implicitBackground && ((fine && confirmedFine) || (coarse && reported.contains(COARSE)))) {
                requestedPermissions.add(BACKGROUND);
            }
            // Pinning all three keys before checking this split could pair a fine grant with a coarse denial.
            locationGrantNeedsScan = fine && !coarse && !confirmedFine;
        }

        /** A null value in the result deletes that key. An empty result is an invalid request. */
        public Map<String, String> changes(JsonNode body, boolean supported) {
            String mode = body.path("locationMode").textValue();
            String permission = body.path("permission").textValue();
            String state = body.path("state").textValue();
            boolean editable = supported && !inactive && !conflict;
            if (body.size() != (body.has("version") ? 5 : 4)) return Collections.emptyMap();
            if (mode == null) {
                if (!ConfigurationResource.validPermissionName(permission) || LOCATION_PERMISSIONS.contains(permission)) {
                    return Collections.emptyMap();
                }
                if ("inherit".equals(state)) return Collections.singletonMap(permission, null);
                if (editable && requestedPermissions.contains(permission) && ("grant".equals(state) || "deny".equals(state))) {
                    return Collections.singletonMap(permission, state);
                }
                return Collections.emptyMap();
            }
            if (!body.path("precise").isBoolean()) return Collections.emptyMap();
            boolean precise = body.get("precise").booleanValue();
            Map<String, String> result = new TreeMap<>();
            if ("inherit".equals(mode) && !precise) {
                for (String name : LOCATION_PERMISSIONS) result.put(name, null);
                return result;
            }
            boolean deny = "deny".equals(mode);
            boolean always = "always".equals(mode);
            if (!editable || Collections.disjoint(requestedPermissions, LOCATION_PERMISSIONS)
                    || !(deny || always || "foreground".equals(mode))
                    || (!deny && locationGrantNeedsScan)
                    || (always && !requestedPermissions.contains(BACKGROUND))
                    || (precise && (deny || !requestedPermissions.contains(FINE)))
                    || (!deny && !precise && !requestedPermissions.contains(COARSE))) return Collections.emptyMap();

            // Pin the whole group. A later APK adding background or precise access cannot inherit a grant.
            result.put(COARSE, !deny && requestedPermissions.contains(COARSE) ? "grant" : "deny");
            result.put(FINE, precise ? "grant" : "deny");
            result.put(BACKGROUND, always ? "grant" : "deny");
            return result;
        }
    }

    public DevicePermissionPolicy(int deviceId, Configuration cfg, List<Application> assigned,
                                  List<DeviceAppPermission> rules, String scan, boolean editable, boolean capable) {
        configurationId = cfg.getId();
        kiosk = cfg.isKioskMode();
        wifiRadioOff = Boolean.FALSE.equals(cfg.getWifiRadio());
        canEdit = editable;
        supported = capable;
        Map<String, Map<String, String>> base = byPackage(cfg, assigned, Collections.emptyList());
        effective = byPackage(cfg, assigned, rules);
        JsonNode report = scanReport(scan);
        Map<String, JsonNode> scanned = new HashMap<>();
        for (JsonNode entry : report.path("apps")) scanned.put(entry.path("pkg").textValue(), entry);

        Map<String, App> byIdentity = new TreeMap<>();
        Map<String, Integer> packages = new HashMap<>();
        Map<Integer, Integer> ids = new HashMap<>();
        for (Application app : assigned) {
            if (app.getAction() != DesiredConfigBuilder.ACTION_INSTALL || app.getType() != ApplicationType.app
                    || app.getPkg() == null || app.getPkg().trim().isEmpty()) continue;
            String pkg = app.getPkg().trim();
            if ("com.mdmesh.agent".equals(pkg) || "com.mdmesh.agent.debug".equals(pkg)
                    || pkg.equals(report.path("agent").textValue())) continue;
            App row = new App(app.getId(), pkg);
            row.name = app.getName();
            row.usedVersionId = app.getUsedVersionId();
            if (app.getVersionCode() > 0) row.assignedVersionCode = app.getVersionCode();
            row.configuration = base.getOrDefault(pkg, Collections.emptyMap());
            row.effective = effective.getOrDefault(pkg, Collections.emptyMap());
            row.collectRequested(app.getRequestedPermissions(), scanned.get(pkg));
            byIdentity.put(row.applicationId + ":" + pkg, row);
        }
        for (DeviceAppPermission rule : rules) {
            App row = byIdentity.computeIfAbsent(rule.getApplicationId() + ":" + rule.getPackageName(), key -> {
                App inactive = new App(rule.getApplicationId(), rule.getPackageName());
                inactive.inactive = true;
                return inactive;
            });
            row.overrides.put(rule.getPermission(), rule.getState());
        }
        apps.addAll(byIdentity.values());
        for (App app : apps) {
            packages.merge(app.packageName, 1, Integer::sum);
            ids.merge(app.applicationId, 1, Integer::sum);
        }
        for (App app : apps) app.conflict = packages.get(app.packageName) > 1 || ids.get(app.applicationId) > 1;
        try {
            byte[] bytes = JSON.writeValueAsBytes(Arrays.asList(deviceId, this));
            version = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot version device permissions", e);
        }
    }

    private static JsonNode scanReport(String scan) {
        if (scan != null) try {
            JsonNode node = JSON.readTree(scan);
            if (node != null && node.path("apps").isArray()) return node;
        } catch (IOException ignored) {
            // A malformed report is not authority to add a rule.
        }
        return JSON.createObjectNode();
    }

    private static Map<String, Map<String, String>> byPackage(Configuration cfg, List<Application> apps,
                                                              List<DeviceAppPermission> rules) {
        Map<String, Map<String, String>> result = new TreeMap<>();
        for (DesiredAppPermissions app : DesiredConfigBuilder.appPermissions(cfg, apps, rules)) {
            result.put(app.getPackageName(), app.getPermissions());
        }
        return result;
    }
}
