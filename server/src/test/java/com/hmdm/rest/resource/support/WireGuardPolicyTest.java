/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.WireGuardAssignment;
import com.hmdm.persistence.mapper.WireGuardMapper;
import com.hmdm.testsupport.Fakes;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WireGuardPolicyTest {
    private static final String DEVICE = "device-a";
    private static final String REPORT = "{\"tunnels\":[{\"tunnelId\":\"tunnel-a\",\"state\":\"up\",\"locked\":false}]}";

    @Test
    public void aStatusReportCannotUnlockAServerAssignment() {
        WireGuardAssignment tunnel = lockedTunnel();
        WireGuardService service = service(tunnel, "vpn.wg.status", "delivered", "{}");
        assertTrue(service.result(device(), 42, "done", REPORT, 1000));
        assertTrue(tunnel.isLocked());
        assertEquals("lock_state_mismatch", tunnel.getLastError());
    }

    @Test
    public void onlyTheCurrentDeliveredUnlockChangesTheAssignment() {
        String unlock = "{\"tunnelId\":\"tunnel-a\",\"locked\":false}";
        WireGuardAssignment tunnel = lockedTunnel();
        assertTrue(service(tunnel, "vpn.wg.set_lock", "expired", unlock).result(device(), 42, "done", REPORT, 1000));
        assertTrue(tunnel.isLocked());
        assertTrue(service(tunnel, "vpn.wg.set_lock", "delivered", unlock).result(device(), 42, "done", REPORT, 1001));
        assertFalse(tunnel.isLocked());
    }

    @Test
    public void forwardedHttpsRequiresAKnownProxyAndAnHttpsInstall() {
        WireGuardTransport transport = new WireGuardTransport("192.0.2.5", false);
        ServletContext https = Fakes.servletContext(Map.of("base.url", "https://mdm.example.test"));
        ServletContext http = Fakes.servletContext(Map.of("base.url", "http://mdm.example.test"));
        assertTrue(transport.secure(request("192.0.2.6", true, null), https));
        assertTrue(transport.secure(request("192.0.2.5", false, "https"), https));
        assertFalse(transport.secure(request("192.0.2.6", false, "https"), https));
        assertFalse(transport.secure(request("192.0.2.5", false, "http"), https));
        assertFalse(transport.secure(request("192.0.2.5", false, "https"), http));
    }

    private static HttpServletRequest request(String peer, boolean secure, String forwarded) {
        return new Fakes.FakeMapper<>(HttpServletRequest.class)
                .answer("getRemoteAddr", args -> peer).answer("isSecure", args -> secure)
                .answer("getHeader", args -> forwarded).mapper;
    }

    private static Device device() {
        Device device = new Device();
        device.setNumber(DEVICE);
        device.setCustomerId(1);
        return device;
    }

    private static WireGuardAssignment lockedTunnel() {
        WireGuardAssignment assignment = new WireGuardAssignment();
        assignment.setId("tunnel-a");
        assignment.setLocked(true);
        assignment.setCommandId(42);
        return assignment;
    }

    private static WireGuardService service(WireGuardAssignment assignment, String type, String status, String payload) {
        AgentCommand command = new AgentCommand();
        command.setId(42);
        command.setType(type);
        command.setStatus(status);
        command.setPayload(payload);
        AgentCommandDAO queue = new AgentCommandDAO(null, null, null, null) {
            @Override
            public AgentCommand findByDeviceAndId(String deviceNumber, Integer commandId) {
                return command;
            }
        };
        WireGuardMapper db = new Fakes.FakeMapper<>(WireGuardMapper.class)
                .answer("lockDevice", args -> DEVICE)
                .answer("complete", args -> 1)
                .answer("assignments", args -> List.of(assignment)).mapper;
        return new WireGuardService(db, null, queue, null, null);
    }
}
