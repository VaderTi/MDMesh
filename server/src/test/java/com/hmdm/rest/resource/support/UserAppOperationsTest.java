/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.ApplicationDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.ApplicationType;
import com.hmdm.persistence.domain.ApplicationVersion;
import com.hmdm.persistence.domain.Device;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.util.CommandPayloads;
import com.hmdm.util.DesiredConfigBuilder;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class UserAppOperationsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Application app = new Application();
    private final ApplicationVersion version = new ApplicationVersion();
    private final ApplicationDAO applications = new ApplicationDAO(null, null, ".", "https://mdm.example", "", null) {
        @Override public Application getApplicationById(int id) { return id == 8 ? app : null; }
        @Override public List<ApplicationVersion> getApplicationVersions(Integer id) { return Collections.singletonList(version); }
    };
    private final Device device = new Device();
    private final ConfigAppInstaller installer = new ConfigAppInstaller(null, null, null,
            new ApkHashResolver(".", "https://mdm.example") {
                @Override public String sha256Hex(String url) throws IOException { throw new IOException("external"); }
            });
    private JsonNode commands;
    private ObjectNode request;

    @Before
    public void setup() throws Exception {
        commands = json.readTree(new File("../proto/vectors/user-app-commands.json")).get("commands");
        JsonNode expected = commands.get(2).get("payload");
        app.setPkg(expected.get("packageName").asText());
        app.setType(ApplicationType.app);
        version.setId(9);
        version.setApplicationId(8);
        version.setUrl(expected.get("url").asText());
        version.setApkHash(expected.get("sha256").asText());
        version.setVersionCode(43);
        request = json.createObjectNode().put("applicationId", 8).put("versionId", 9).put("confirmSharedUpdate", true)
                .put("versionCode", 43).put("packageName", app.getPkg()).put("url", "https://untrusted.invalid")
                .put("localPath", "/tmp/file").put("runAfterInstall", true);
    }

    private ObjectNode library() {
        return UserAppOperations.fromLibrary(device, 12, request, applications, installer);
    }

    @Test
    public void libraryVersionMustMatchTheReviewedAppAndUseServerHashes() {
        assertEquals(commands.get(2).get("payload"), library());
        request.put("confirmSharedUpdate", false);
        assertNull(library());
        request.put("confirmSharedUpdate", true);
        app.setPkg("org.example.changed");
        assertNull(library());
        app.setPkg(request.get("packageName").asText());
        version.setVersionCode(44);
        assertNull(library());
        version.setVersionCode(43);
        version.setApplicationId(7);
        assertNull(library());
        version.setApplicationId(8);
        version.setApkHash(null);
        assertNull(library());
    }

    @Test
    public void eachSplitRequiresAnIndependentHashAndOnlyWhitelistedFieldsAreSent() {
        ObjectNode part = json.createObjectNode().put("url", "https://mdm.example/arm.apk").put("name", "arm.apk");
        version.setParts(json.createArrayNode().add(part).toString());
        assertNull(library());
        part.put("sha256", version.getApkHash());
        version.setParts(json.createArrayNode().add(part).toString());
        JsonNode sent = library();
        assertEquals(2, sent.get("parts").get(0).size());
        assertFalse(sent.has("url"));
        assertFalse(sent.get("parts").get(0).has("name"));
    }

    @Test
    public void deliveryChecksFreshTargetApprovalAndExactShape() {
        ObjectNode roster = json.createObjectNode();
        ObjectNode row = roster.putArray("users").addObject().put("serialNumber", 12)
                .put("sessionState", "background").put("canManageApps", true);
        AgentCommand change = new AgentCommand();
        change.setCreatedAt(1L);
        change.setType(CommandPayloads.USER_INSTALL);
        change.setPayload(library().toString());
        change.setRequiresCapability(UserAppOperations.CAPABILITY);
        assertNull(UserAppOperations.delivery(change, roster, 2, id -> null));
        change.setAndroidUserApproved(true);
        assertEquals(library(), UserAppOperations.delivery(change, roster, 2, id -> null));
        assertNull(UserAppOperations.delivery(change, roster, AndroidUsers.MAX_AGE + 1, id -> null));
        row.put("sessionState", "stopped");
        assertNull(UserAppOperations.delivery(change, roster, 2, id -> null));
        row.put("sessionState", "foreground");
        change.setPayload(library().put("localPath", "/tmp/file").toString());
        assertNull(UserAppOperations.delivery(change, roster, 2, id -> null));
    }

    @Test
    public void ownerPolicyDoesNotForceSecondaryMembershipButProtectsSharedVersions() {
        DesiredConfig policy = new DesiredConfig();
        List<Application> assigned = Collections.singletonList(app);
        app.setAction(DesiredConfigBuilder.ACTION_INSTALL);
        app.setVersionCode(42);
        ObjectNode owner = (ObjectNode) commands.get(1).get("payload");
        assertFalse(UserAppOperations.allowed(CommandPayloads.USER_UNINSTALL, owner, policy, assigned));
        assertTrue(UserAppOperations.allowed(CommandPayloads.USER_UNINSTALL, owner.deepCopy().put("serialNumber", 12), policy, assigned));
        assertFalse(UserAppOperations.allowed(CommandPayloads.USER_INSTALL, library(), policy, assigned));
        policy.setAppUninstallPackages(Collections.singletonList(app.getPkg()));
        assertEquals("error.agent.androidUsers.appProfileUninstall", UserAppOperations.refusal(
                CommandPayloads.USER_EXISTING, owner, policy, Collections.emptyList(), Collections.emptyList()));
        assertEquals("error.agent.androidUsers.appProfileInstall", UserAppOperations.refusal(
                CommandPayloads.USER_UNINSTALL, owner, policy, assigned, Collections.emptyList()));
        assertEquals("error.agent.androidUsers.appVersionPinned", UserAppOperations.refusal(
                CommandPayloads.USER_INSTALL, library(), policy, assigned, Collections.emptyList()));
        assertFalse(UserAppOperations.allowed(CommandPayloads.USER_UNINSTALL, owner.put("packageName", "com.mdmesh.agent"),
                null, Collections.emptyList()));
    }
    @Test public void permissionInventoryDeliveryIsReadOnlyAndBoundToLiveSecondaryUser() throws Exception {
        JsonNode vector = json.readTree(new File("../proto/vectors/user-permission-inventory.json"));
        AgentCommand command = new AgentCommand();
        command.setType(CommandPayloads.USER_PERMISSION_INVENTORY);
        command.setRequiresCapability(com.hmdm.util.UserPermissionInventory.CAPABILITY);
        command.setPayload(vector.path("scan").toString());
        command.setCreatedAt(1L);
        command.setAndroidUserApproved(true);
        ObjectNode telemetry = json.createObjectNode();
        ObjectNode reported = telemetry.putObject("androidUsers").put("complete", true).put("collectedAt", 1L);
        ArrayNode users = reported.putArray("users");
        users.addObject().put("serialNumber", 0).put("type", "owner").put("sessionState", "foreground");
        users.addObject().put("serialNumber", 12).put("type", "secondary").put("sessionState", "background")
                .put("canManageApps", true);
        ObjectNode roster = AndroidUsers.snapshot(telemetry);
        assertNotNull(roster);
        ObjectNode row = (ObjectNode) roster.path("users").get(1);
        assertEquals(vector.path("scan"), UserAppOperations.delivery(command, roster, 2, id -> null));
        reported.put("complete", false);
        assertNull(UserAppOperations.delivery(command, AndroidUsers.snapshot(telemetry), 2, id -> null));
        for (String state : new String[]{"stopped", "unknown", "locked"}) {
            row.put("sessionState", state);
            assertNull(UserAppOperations.delivery(command, roster, 2, id -> null));
        }
        row.put("sessionState", "foreground");
        assertNull(UserAppOperations.delivery(command, roster, AndroidUsers.MAX_AGE + 1, id -> null));
        command.setAndroidUserApproved(false);
        assertNull(UserAppOperations.delivery(command, roster, 2, id -> null));
        command.setAndroidUserApproved(true);
        roster.put("complete", false);
        assertNull(UserAppOperations.delivery(command, roster, 2, id -> null));
        roster.put("complete", true);
        command.setPayload(((ObjectNode) vector.path("scan")).deepCopy().put("packageName", "org.example.notes").toString());
        assertNull(UserAppOperations.delivery(command, roster, 2, id -> null));
        command.setPayload("{\"serialNumber\":0}");
        assertNull(UserAppOperations.delivery(command, roster, 2, id -> null));
    }
}
