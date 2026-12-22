/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.util.CommandPayloads;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class UserAppOverrideReconcilerTest {
    private static final long NOW = 2_000_000L;
    private static final String SIGNER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private final Device device = new Device();
    private final DeviceAppOverride override = new DeviceAppOverride();
    private final List<AgentCommand> queued = new ArrayList<>();
    private final ObjectNode roster = AndroidUsers.parse("{\"users\":[{\"serialNumber\":12,\"type\":\"secondary\","
            + "\"sessionState\":\"background\",\"canManageApps\":true}]}");
    private String report;
    private final AgentCommandDAO commands = new AgentCommandDAO(null, null, null, null) {
        @Override public String userApps(int id, int serial) {
            assertEquals(12, serial);
            return report;
        }

        @Override public boolean insertUserAppOverride(AgentCommand command, int serial, long collectedAt) {
            assertEquals(12, serial);
            assertEquals(NOW - 1, collectedAt);
            queued.add(command);
            return true;
        }
    };

    public UserAppOverrideReconcilerTest() {
        device.setId(8);
        device.setNumber("device");
        override.setDeviceId(8);
        override.setSerialNumber(12);
        override.setPackageName("org.example.app");
        override.setMode("uninstall");
    }

    @Test
    public void removalBindsTheObservedInstallationAndCurrentOverride() {
        report = inventory(NOW - 1, 21);
        reconcile();
        assertEquals(1, queued.size());
        AgentCommand command = queued.get(0);
        assertEquals(CommandPayloads.USER_UNINSTALL, command.getType());
        assertTrue(UserAppOverrideReconciler.automatic(command));
        ObjectNode wire = UserAppOverrideReconciler.delivery(command, Collections.singletonList(override),
                roster, NOW, ignored -> report);
        assertNotNull(wire);
        assertEquals(21, wire.path("firstInstallTime").longValue());
        assertFalse(wire.has("overrideInventoryCollectedAt"));
        assertNull(UserAppOverrideReconciler.delivery(command, Collections.emptyList(), roster, NOW, ignored -> report));
        assertNull(UserAppOverrideReconciler.delivery(command, Collections.singletonList(override),
                roster, NOW, ignored -> inventory(NOW, 22)));
    }

    @Test
    public void ownerAndStaleReportsCannotQueueRemovals() {
        report = inventory(NOW - AndroidUsers.MAX_AGE, 21);
        reconcile();
        override.setSerialNumber(0);
        report = inventory(NOW - 1, 21);
        reconcile();
        assertTrue(queued.isEmpty());
    }

    private void reconcile() {
        UserAppOverrideReconciler.reconcile(device, Collections.singletonList(override), roster, commands, NOW);
    }

    private static String inventory(long collectedAt, long firstInstallTime) {
        return "{\"serialNumber\":12,\"collectedAt\":" + collectedAt + ",\"apps\":[{\"pkg\":\"org.example.app\","
                + "\"versionCode\":3,\"signerSha256\":\"" + SIGNER + "\",\"firstInstallTime\":" + firstInstallTime + "}]}";
    }
}
