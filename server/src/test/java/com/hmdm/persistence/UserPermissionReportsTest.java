/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.mapper.AgentCommandMapper;
import com.hmdm.persistence.mapper.DeviceStateMapper;
import com.hmdm.testsupport.Fakes.FakeMapper;
import com.hmdm.util.CommandPayloads;
import com.hmdm.util.UserPermissionReport;
import org.junit.Test;

import java.io.File;

import static org.junit.Assert.*;

public class UserPermissionReportsTest {
    @Test public void onlyDeliveredCurrentSnapshotsAreStoredAndReplacementsAreRejected() throws Exception {
        JsonNode vector = new ObjectMapper().readTree(new File("../proto/vectors/user-app-permissions.json"));
        AgentCommand command = new AgentCommand();
        command.setId(13);
        command.setDeviceNumber("work");
        command.setType(CommandPayloads.USER_PERMISSION_SET);
        command.setRequiresCapability(UserPermissionReport.CAPABILITY);
        command.setAndroidUserApproved(true);
        command.setPayload(vector.path("set").toString());
        command.setStatus("pending");
        FakeMapper<AgentCommandMapper> commands = new FakeMapper<>(AgentCommandMapper.class);
        FakeMapper<DeviceStateMapper> states = new FakeMapper<>(DeviceStateMapper.class);
        AgentCommandDAO dao = new AgentCommandDAO(commands.mapper, null, states.mapper, null);
        commands.answer("findByDeviceAndId", args -> command);
        commands.answer("finishUserPermission", args -> 1);
        String report = vector.path("report").toString();
        dao.markResultWithTime("work", 13, "done", report, 10L);
        assertTrue(commands.callsTo("finishUserPermission").isEmpty());
        command.setStatus("delivered");
        command.setDeliveredAt(10L);
        states.answer("lockInstalledApp", args -> {
            assertEquals("work", args[0]);
            assertEquals(12, args[1]);
            assertTrue(args[2].toString().contains("\"pkg\":\"org.example.notes\""));
            return 1;
        });
        states.answer("saveUserPermissions", args -> {
            assertEquals(10L, args[4]);
            return null;
        });
        dao.markResultWithTime("work", 13, "done", report, 86400011L);
        assertEquals(1, states.callsTo("saveUserPermissions").size());
        states.answer("lockInstalledApp", args -> null);
        dao.markResultWithTime("work", 13, "done", report, 12L);
        assertEquals(1, states.callsTo("discardUserPermissions").size());
        command.setStatus("expired");
        dao.markResultWithTime("work", 13, "done", report, 13L);
        assertEquals(1, states.callsTo("saveUserPermissions").size());
        assertEquals(1, states.callsTo("discardUserPermissions").size());
    }
}
