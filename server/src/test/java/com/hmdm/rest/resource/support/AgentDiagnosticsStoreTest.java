/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.rest.json.agent.AgentDiagnosticsRedeemRequest;
import com.hmdm.rest.json.agent.AgentDiagnosticsStartRequest;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class AgentDiagnosticsStoreTest {
    @Test public void agentContractMatchesSharedVector() throws Exception {
        Path vector = Paths.get("proto/vectors/diagnostics-access.json");
        if (!Files.isRegularFile(vector)) vector = Paths.get("..").resolve(vector);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode wire = mapper.readTree(vector.toFile());
        AgentDiagnosticsStartRequest start = mapper.treeToValue(wire.get("startRequest"), AgentDiagnosticsStartRequest.class);
        AgentDiagnosticsRedeemRequest redeem = mapper.treeToValue(wire.get("redeemRequest"), AgentDiagnosticsRedeemRequest.class);
        assertEquals("device-1", start.getDeviceId());
        assertEquals(start.getDeviceId(), redeem.getDeviceId());
        assertEquals(wire.get("start"), mapper.valueToTree(new AgentDiagnosticsStore.Start(redeem.getRequestId(), "01234567")));
        assertEquals(wire.get("pending"), mapper.valueToTree(new AgentDiagnosticsStore.Result("pending", null)));
        assertEquals(wire.get("granted"), mapper.valueToTree(new AgentDiagnosticsStore.Result("granted", 180)));
    }

    @Test public void approvalIsBoundToDeviceAndEnrollmentAndExpires() {
        AgentDiagnosticsStore store = new AgentDiagnosticsStore();
        AgentDiagnosticsStore.Start start = store.start("d1", "hash1", 1000);
        assertEquals(120, start.expiresInSeconds);
        assertFalse(store.approve("d2", start.code, 7, "hash1", 1001));
        assertTrue(store.approve("d1", start.code, 7, "hash1", 1001));
        assertFalse(store.approve("d1", start.code, 8, "hash1", 1002));
        assertEquals("expired", store.redeem(start.requestId, "d1", "hash2", 7, true, 1002).status);
        AgentDiagnosticsStore.Start next = store.start("d1", "hash1", 2000);
        assertEquals("pending", store.redeem(next.requestId, "d1", "hash1", null, false, 2001).status);
        assertEquals("expired", store.redeem(next.requestId, "d1", "hash1", null, false, 122001).status);
    }

    @Test public void grantDoesNotExtendAndRequiresCurrentApproverAuthorization() {
        AgentDiagnosticsStore store = new AgentDiagnosticsStore();
        AgentDiagnosticsStore.Start start = store.start("d1", "hash", 1000);
        assertTrue(store.approve("d1", start.code, 9, "hash", 1100));
        assertEquals("expired", store.redeem(start.requestId, "d1", "hash", 9, false, 1200).status);
        AgentDiagnosticsStore.Start approved = store.start("d1", "hash", 2000);
        assertTrue(store.approve("d1", approved.code, 9, "hash", 2100));
        assertEquals("granted", store.redeem(approved.requestId, "d1", "hash", 9, true, 2200).status);
        assertEquals("expired", store.redeem(approved.requestId, "d1", "hash", 9, true, 2300).status);
    }

    @Test public void fiveWrongCodesCancelOnlyThePendingRequestAndBindingMustStillMatch() {
        AgentDiagnosticsStore store = new AgentDiagnosticsStore();
        AgentDiagnosticsStore.Start first = store.start("d1", "old", 1000);
        assertFalse(store.approve("d1", first.code, 1, "rotated", 1001));
        assertEquals("expired", store.redeem(first.requestId, "d1", "old", null, false, 1002).status);
        AgentDiagnosticsStore.Start second = store.start("d1", "new", 2000);
        String wrongCode = "00000000".equals(second.code) ? "00000001" : "00000000";
        for (int i = 0; i < 5; i++) assertFalse(store.approve("d1", wrongCode, 1, "new", 2001 + i));
        assertEquals("expired", store.redeem(second.requestId, "d1", "new", null, false, 2010).status);
    }
}
