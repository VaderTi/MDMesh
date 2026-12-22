/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.util.CommandPayloads;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.util.Collections;

import static org.junit.Assert.*;

public class UserPermissionChangesTest {
    private final ObjectMapper json = new ObjectMapper();
    private ObjectNode target, report, edit;
    private static final long NOW = 1750000000000L;

    @Before public void fixture() throws Exception {
        JsonNode vector = json.readTree(new File("../proto/vectors/user-app-permissions.json"));
        target = (ObjectNode) vector.get("scan");
        edit = ((ObjectNode) vector.get("set")).put("scanCommandId", 42);
        report = ((ObjectNode) vector.get("report")).put("reportedAt", NOW).put("commandId", 42);
        report.set("revision", edit.get("revision"));
    }

    private String refusal() {
        return UserPermissionChanges.validate(target.deepCopy(), edit, report.toString(), NOW, true);
    }

    @Test public void revisionAndInstallationMustStillMatch() {
        assertNull(refusal());
        ((ObjectNode) report.path("results").get(0)).put("status", "failed");
        assertEquals(UserPermissionChanges.STALE, refusal());
        report.putArray("results");
        edit.put("scanCommandId", 41);
        assertEquals(UserPermissionChanges.STALE, refusal());
        edit.put("scanCommandId", 42);
        report.put("reportedAt", NOW - AndroidUsers.MAX_AGE);
        assertEquals(UserPermissionChanges.STALE, refusal());
        report.put("reportedAt", NOW).put("serialNumber", 0);
        assertEquals(UserPermissionChanges.STALE, refusal());
        report.put("serialNumber", 12).put("revision", "changed");
        assertEquals(UserPermissionChanges.STALE, refusal());
    }

    @Test public void changesRespectTheDeviceGrantCeilingAndLocationGroup() {
        ObjectNode camera = (ObjectNode) report.path("permissions").get(0);
        camera.put("canGrant", false);
        assertNull(refusal());
        ObjectNode change = (ObjectNode) edit.path("changes").get(0);
        change.put("state", "grant");
        assertEquals(AndroidUsers.INVALID, refusal());
        change.put("state", "default");
        assertNull(refusal());
        change.put("permission", "android.permission.ACCESS_COARSE_LOCATION");
        assertEquals(AndroidUsers.INVALID, refusal());
        change.put("permission", "android.permission.CAMERA");
        ObjectNode location = (ObjectNode) edit.path("changes").get(1);
        location.withArray("permissions").remove(2);
        assertEquals(AndroidUsers.INVALID, refusal());
        report.put("readOnlyReason", "sharedUid");
        assertEquals(UserAppOperations.PROTECTED, refusal());
    }

    @Test public void releaseIsBoundToOneDeviceAndRechecksEveryLocationSibling() throws Exception {
        JsonNode change = json.readTree(new File("../proto/vectors/user-app-permissions.json")).get("releaseExample");
        String type = "apps.permissions";
        assertTrue(UserPermissionChanges.validRelease(type, change.toString(), false));
        assertFalse(UserPermissionChanges.validRelease(type, change.toString(), true));
        assertTrue(UserPermissionChanges.currentRelease(NOW, NOW));
        assertFalse(UserPermissionChanges.currentRelease(NOW - AndroidUsers.MAX_AGE, NOW));
        assertFalse(UserPermissionChanges.currentRelease(null, NOW));
        assertFalse(UserPermissionChanges.blockedAtDelivery(null, change));
        DesiredConfig policy = json.readValue("{\"appPermissions\":[{\"packageName\":\"org.example.notes\","
                + "\"permissions\":{\"android.permission.ACCESS_FINE_LOCATION\":\"deny\"}}]}", DesiredConfig.class);
        assertTrue(UserPermissionChanges.blockedAtDelivery(policy, change));
        String request = change.toString();
        for (String invalid : new String[]{request.replace("unknown", "manual"), request.replace("1750000000000", "0"),
                request.replace("ACCESS_COARSE_LOCATION", "CAMERA"), "{\"release\":[]}", request + " trailing"}) {
            assertFalse(UserPermissionChanges.validRelease(type, invalid, false));
        }
    }

    @Test public void configuredLocationBlocksOnlyOwner() throws Exception {
        DesiredConfig policy = json.readValue("{\"appPermissions\":[{\"packageName\":\"org.example.notes\","
                + "\"permissions\":{\"android.permission.ACCESS_FINE_LOCATION\":\"deny\"}}]}", DesiredConfig.class);
        assertTrue(UserAppOperations.allowed(CommandPayloads.USER_PERMISSION_SET, edit, policy, Collections.emptyList()));
        edit.put("serialNumber", 0);
        assertFalse(UserAppOperations.allowed(CommandPayloads.USER_PERMISSION_SET, edit, policy, Collections.emptyList()));
        assertTrue(UserAppOperations.allowed(CommandPayloads.USER_PERMISSION_SCAN, edit, policy, Collections.emptyList()));
    }
}
