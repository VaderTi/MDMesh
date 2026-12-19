/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.rest.resource.support.DevicePermissionPolicy.App;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

public class DevicePermissionPolicyTest {
    private static final String COARSE = "android.permission.ACCESS_COARSE_LOCATION";
    private static final String FINE = "android.permission.ACCESS_FINE_LOCATION";
    private static final String BG = "android.permission.ACCESS_BACKGROUND_LOCATION";
    private static final String PHOTO = "android.permission.ACCESS_MEDIA_LOCATION";
    private final App app = new App(5, "org.example.photos");

    private ObjectNode target() {
        return new ObjectMapper().createObjectNode().put("applicationId", app.applicationId)
                .put("packageName", app.packageName).put("version", "v1");
    }

    private ObjectNode location(String mode, boolean precise) {
        return target().put("locationMode", mode).put("precise", precise);
    }

    @Test public void locationCannotMixWithSingleKeysOrCreateAHiddenGrant() {
        app.requestedPermissions.add(COARSE);
        assertTrue(app.changes(location("always", false), true).isEmpty());
        assertTrue(app.changes(location("foreground", true), true).isEmpty());
        assertTrue(app.changes(location("deny", true), true).isEmpty());
        assertTrue(app.changes(location("inherit", true), true).isEmpty());
        assertTrue(app.changes(location("default", false), true).isEmpty());
        assertTrue(app.changes(location("deny", false).put("state", "grant"), true).isEmpty());
        assertEquals(Map.of(COARSE, "grant", FINE, "deny", BG, "deny"), app.changes(location("foreground", false), true));
        app.requestedPermissions.addAll(DevicePermissionPolicy.LOCATION_PERMISSIONS);
        for (String key : DevicePermissionPolicy.LOCATION_PERMISSIONS) {
            assertTrue(app.changes(target().put("permission", key).put("state", "grant"), true).isEmpty());
        }
        assertEquals(Map.of(COARSE, "grant", FINE, "grant", BG, "grant"), app.changes(location("always", true), true));
        assertEquals(Map.of(COARSE, "deny", FINE, "deny", BG, "deny"), app.changes(location("deny", false), true));
        app.requestedPermissions.add(PHOTO);
        assertEquals(Map.of(PHOTO, "deny"), app.changes(target().put("permission", PHOTO).put("state", "deny"), true));
    }

    @Test public void anInactiveOrUnsupportedAppCanStillReleaseAWholeGroup() {
        app.inactive = true;
        app.conflict = true;
        assertTrue(app.changes(location("deny", false), false).isEmpty());
        Map<String, String> removed = app.changes(location("inherit", false), false);
        assertEquals(DevicePermissionPolicy.LOCATION_PERMISSIONS, removed.keySet());
        for (String value : removed.values()) assertNull(value);
    }

    @Test public void newRulesNeedAMatchingRequestAndAnUnambiguousAssignment() {
        ObjectNode change = target().put("permission", PHOTO).put("state", "grant");
        assertTrue(app.changes(change, true).isEmpty());
        app.requestedPermissions.add(PHOTO);
        assertTrue(app.changes(change, false).isEmpty());
        app.conflict = true;
        assertTrue(app.changes(change, true).isEmpty());
        app.conflict = false;
        assertTrue(app.changes(change.put("state", "default"), true).isEmpty());
        assertTrue(app.changes(change.put("state", "Grant"), true).isEmpty());
        assertEquals(Map.of(PHOTO, "grant"), app.changes(change.put("state", "grant"), true));
    }
}
