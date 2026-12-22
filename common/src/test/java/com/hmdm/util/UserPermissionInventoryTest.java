/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.util;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.rest.json.agent.CommandHistoryView;
import org.junit.Test;
import java.io.File;
import static org.junit.Assert.*;

public class UserPermissionInventoryTest {
    @Test public void vectorIsBoundAndPrivate() throws Exception {
        ObjectNode vector = (ObjectNode) new ObjectMapper().readTree(new File("../proto/vectors/user-permission-inventory.json"));
        AgentCommand command = new AgentCommand();
        command.setType(CommandPayloads.USER_PERMISSION_INVENTORY);
        command.setPayload(vector.path("scan").toString());
        command.setRequiresCapability(UserPermissionInventory.CAPABILITY);
        command.setAndroidUserApproved(true);
        ObjectNode report = (ObjectNode) vector.path("report");
        assertEquals(report, UserPermissionInventory.validated(command, report.toString()));
        command.setDetail(report.toString());
        assertNull(CommandHistoryView.from(command, true).getDetail());
        assertNull(UserPermissionInventory.validated(command, report.deepCopy().put("serialNumber", 0).toString()));
        assertNull(UserPermissionInventory.validated(command, report.deepCopy().put("complete", false).toString()));
        assertNull(UserPermissionInventory.validated(command, report.deepCopy().put("totalApps", 0).toString()));
        assertNull(UserPermissionInventory.validated(command, report.toString() + "{}"));
        command.setAndroidUserApproved(false);
        assertNull(UserPermissionInventory.validated(command, report.toString()));
    }
}
