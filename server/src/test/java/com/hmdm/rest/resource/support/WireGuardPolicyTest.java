/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.Guice;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.WireGuardAssignment;
import com.hmdm.persistence.mapper.AgentCommandMapper;
import com.hmdm.persistence.mapper.WireGuardMapper;
import com.hmdm.testsupport.Fakes;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class WireGuardPolicyTest {
    private static final String DEVICE = "device-a";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REPORT = "{\"tunnels\":[{\"tunnelId\":\"tunnel-a\",\"state\":\"up\",\"locked\":false}]}";

    @Test
    public void assignmentNamesFollowDeviceAccessForFleetAndSingleDevice() {
        WireGuardAssignment visible = assignment("tunnel-a");
        visible.setDeviceNumber(DEVICE);
        visible.setDeviceDescription("Front desk");
        WireGuardAssignment hidden = assignment("tunnel-b");
        hidden.setDeviceNumber("device-b");
        hidden.setDeviceDescription("Back office");
        WireGuardMapper db = new Fakes.FakeMapper<>(WireGuardMapper.class)
                .answer("fleet", args -> List.of(visible, hidden))
                .answer("assignments", args -> List.of(visible)).mapper;
        DeviceDAO devices = new DeviceDAO(null, null, Guice.createInjector(), null, 3) {
            @Override
            public Set<String> getDeviceNumbersAccessibleToUser() {
                return Set.of(DEVICE);
            }

            @Override
            public Device getAccessibleDeviceByNumber(String number) {
                return DEVICE.equals(number) ? device() : null;
            }
        };
        WireGuardService service = new WireGuardService(db, null, null, devices, null);
        assertEquals(List.of(visible), service.assignments(1, null));
        assertEquals("Front desk", service.assignments(1, DEVICE).get(0).getDeviceDescription());
        assertThrows(WireGuardProblem.class, () -> service.assignments(1, hidden.getDeviceNumber()));
    }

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
    public void aLocallyStoppedProfileFreesTheDeviceForAnotherStartAfterThePendingCommand() throws Exception {
        JsonNode report = JSON.readTree(Path.of("../proto/vectors/wireguard.json").toFile())
                .path("telemetry").path("wireGuard");
        WireGuardAssignment current = assignment(report.get(0).path("tunnelId").asText());
        current.setWantedUp(true);
        current.setActive(true);
        current.setCommandId(42);
        WireGuardAssignment next = assignment("tunnel-b");
        AgentCommand inFlight = new AgentCommand();
        inFlight.setId(42);
        inFlight.setType("vpn.wg.set_state");
        inFlight.setStatus("delivered");
        inFlight.setPayload(JSON.createObjectNode().put("tunnelId", current.getId()).put("state", "up").toString());
        AtomicBoolean busy = new AtomicBoolean(true);
        WireGuardMapper db = new Fakes.FakeMapper<>(WireGuardMapper.class)
                .answer("lockDevice", args -> DEVICE)
                .answer("busy", args -> busy.get())
                .answer("complete", args -> {
                    busy.set(false);
                    return 1;
                })
                .answer("assignments", args -> List.of(current, next)).mapper;
        AgentCommandMapper queue = new Fakes.FakeMapper<>(AgentCommandMapper.class)
                .answer("insert", args -> {
                    ((AgentCommand) args[0]).setId(71);
                    return null;
                }).mapper;
        AgentCommandDAO commands = new AgentCommandDAO(null, null, null, null) {
            @Override
            public AgentCommand findByDeviceAndId(String deviceNumber, Integer commandId) {
                return inFlight;
            }

            @Override
            public String getDeviceCapabilities(String deviceNumber) {
                return "{\"vpn\":[\"wireguard\"]}";
            }
        };
        DeviceDAO devices = new DeviceDAO(null, null, Guice.createInjector(), null, 3) {
            @Override
            public Device getAccessibleDeviceByNumber(String number) {
                return device();
            }
        };
        WireGuardService service = new WireGuardService(db, queue, commands, devices, null);

        service.telemetry(DEVICE, report, 1000);
        assertTrue(current.isActive());
        ObjectNode commandSnapshot = report.get(0).deepCopy();
        commandSnapshot.put("state", "up").remove("wantedUp");
        ObjectNode result = JSON.createObjectNode();
        result.putArray("tunnels").add(commandSnapshot);
        assertTrue(service.result(device(), 42, "done", result.toString(), 1001));
        service.telemetry(DEVICE, report, 1000);
        assertEquals("error.wireguard.tunnelConflict", assertThrows(WireGuardProblem.class,
                () -> service.dispatch(1, DEVICE, next.getId(), "up", null)).getMessage());

        service.telemetry(DEVICE, report, 1002);
        assertFalse(current.isActive());
        assertFalse(current.isWantedUp());
        assertEquals(71, service.dispatch(1, DEVICE, next.getId(), "up", null));
    }

    @Test
    public void onlyFreshAndConsistentTelemetryChangesUnlockedIntent() throws Exception {
        WireGuardAssignment tunnel = assignment("tunnel-a");
        tunnel.setWantedUp(true);
        WireGuardService service = service(tunnel, "vpn.wg.status", "delivered", "{}");
        for (String fields : List.of(
                "\"state\":\"down\",\"locked\":false",
                "\"state\":\"down\",\"locked\":false,\"wantedUp\":\"false\"",
                "\"state\":\"down\",\"locked\":true,\"wantedUp\":false",
                "\"state\":\"up\",\"locked\":false,\"wantedUp\":false",
                "\"state\":\"down\",\"locked\":false,\"wantedUp\":true")) {
            long now = tunnel.getReportedAt() == null ? 1000 : tunnel.getReportedAt() + 1;
            service.telemetry(DEVICE, telemetry(fields), now);
            assertTrue(fields, tunnel.isWantedUp());
        }
        JsonNode stopped = telemetry("\"state\":\"down\",\"locked\":false,\"wantedUp\":false");
        service.telemetry(DEVICE, stopped, 999);
        assertTrue(tunnel.isWantedUp());
        service.telemetry(DEVICE, stopped, 1100);
        assertFalse(tunnel.isWantedUp());
        service.telemetry(DEVICE, telemetry("\"state\":\"up\",\"locked\":false,\"wantedUp\":true"), 1200);
        assertTrue(tunnel.isWantedUp());
        tunnel.setLocked(true);
        service.telemetry(DEVICE, telemetry("\"state\":\"down\",\"locked\":true,\"wantedUp\":false"), 1300);
        assertTrue(tunnel.isLocked());
        assertTrue(tunnel.isWantedUp());
    }

    private static JsonNode telemetry(String fields) throws Exception {
        return JSON.readTree("[{\"tunnelId\":\"tunnel-a\"," + fields + "}]");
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
        WireGuardAssignment assignment = assignment("tunnel-a");
        assignment.setLocked(true);
        assignment.setCommandId(42);
        return assignment;
    }

    private static WireGuardAssignment assignment(String id) {
        WireGuardAssignment assignment = new WireGuardAssignment();
        assignment.setId(id);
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
