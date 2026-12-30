/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.User;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.resource.support.SupportSessions.Request;
import com.hmdm.testsupport.Fakes;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

public class SupportSessionsTest {
    private static final String SDP = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=fingerprint:sha-256 01:23\r\n";
    private final SupportSessions store = new SupportSessions(null, null);
    private final User user = Fakes.user(509, 1, "edit_devices");
    private final Device device = new Device();
    private long now = 1234;

    public SupportSessionsTest() {
        device.setId(5);
        device.setCustomerId(1);
        user.setName("Help desk");
    }

    private static Request request(String action, String id) {
        Request req = new Request();
        req.action = action;
        req.sessionId = id;
        if ("start".equals(action)) req.offer = SDP;
        if ("accept".equals(action)) req.answer = SDP + "a=recvonly\r\n";
        return req;
    }

    private static Map<?, ?> data(Response response) {
        assertEquals(Response.ResponseStatus.OK, response.getStatus());
        return (Map<?, ?>) response.getData();
    }

    private Response operator(String action, String id) {
        return store.operator(device, "binding", user, request(action, id), now);
    }

    private Response agent(String action, String id) {
        return store.agent(device, "binding", request(action, id), user.getId(), true, now);
    }

    private String invite() {
        Map<?, ?> invitation = data(operator("start", null));
        assertEquals("pending", invitation.get("state"));
        assertNull(invitation.get("offer"));
        assertNull(invitation.get("answer"));
        return (String) invitation.get("sessionId");
    }

    @Test public void onlyDeviceAcceptsAndOnlyInvitingOperatorReceivesAnswer() throws Exception {
        assertEquals("idle", data(agent("poll", null)).get("state"));
        String id = invite();
        assertEquals("error.agent.support.busy", operator("start", null).getMessage());
        assertEquals(user.getId(), store.operatorId(device, "binding", now));
        Map<?, ?> pending = data(agent("poll", null));
        assertEquals(id, pending.get("sessionId"));
        assertEquals("Help desk", pending.get("operator"));
        assertEquals(SDP, pending.get("offer"));
        assertEquals("error.agent.support.invalid", operator("accept", id).getMessage());
        assertEquals("pending", data(operator("poll", id)).get("state"));
        Map<?, ?> accepted = data(agent("accept", id));
        assertEquals("active", accepted.get("state"));
        assertNull(accepted.get("offer"));
        assertNull(accepted.get("answer"));
        assertEquals("idle", data(agent("poll", null)).get("state"));
        assertEquals("error.agent.support.invalid", agent("accept", id).getMessage());
        User other = Fakes.user(510, 1, "edit_devices");
        for (String action : new String[] {"poll", "stop"})
            assertEquals(SupportSessions.FORBIDDEN,
                    store.operator(device, "binding", other, request(action, id), now).getMessage());
        Map<?, ?> reply = data(operator("poll", id));
        assertEquals(request("accept", id).answer, reply.get("answer"));
        assertEquals(now + SupportSessions.SESSION_MS, reply.get("expiresAt"));
        assertFalse(new ObjectMapper().writeValueAsString(reply).contains("binding"));
        assertEquals("ended", data(agent("stop", id)).get("state"));
        assertEquals("ended", data(operator("poll", id)).get("state"));
    }

    @Test public void consentCannotOutliveInvitationOrReviveAReplacedSession() {
        String old = invite();
        now += SupportSessions.INVITATION_MS;
        assertEquals("ended", data(agent("accept", old)).get("state"));
        String id = invite();
        assertNotEquals(old, id);
        assertEquals("ended", data(agent("stop", old)).get("state"));
        assertEquals("active", data(agent("accept", id)).get("state"));
        now += SupportSessions.SESSION_MS;
        assertEquals("ended", data(operator("poll", id)).get("state"));
        String next = invite();
        assertEquals("ended", data(operator("stop", next)).get("state"));
        assertEquals("ended", data(agent("accept", next)).get("state"));
    }

    @Test public void bindingTenantAndLivePermissionsAreRechecked() {
        String id = invite();
        assertNull(store.operatorId(device, "new-key", now));
        assertEquals("ended", data(operator("poll", id)).get("state"));
        id = invite();
        device.setCustomerId(2);
        assertEquals("ended", data(agent("accept", id)).get("state"));
        device.setCustomerId(1);
        id = invite();
        assertEquals("active", data(agent("accept", id)).get("state"));
        assertEquals("ended", data(store.agent(device, "binding", request("poll", id),
                user.getId(), false, now)).get("state"));
        assertEquals("ended", data(operator("poll", id)).get("state"));
    }

    @Test public void boundedPayloadAndForwardCompatibleRequest() throws Exception {
        Request req = new ObjectMapper().readValue("{\"action\":\"start\",\"future\":true}", Request.class);
        for (String bad : new String[] {null, "garbage", SDP + new String(new char[65536])}) {
            req.offer = bad;
            assertEquals("error.agent.support.invalid", store.operator(device, "binding", user, req, now).getMessage());
        }
        assertEquals("idle", data(agent("poll", null)).get("state"));
    }

    @Test public void turnCredentialsAreShortLivedAndOnlyIssuedAtSetup() {
        assertNull(data(operator("ice", null)).get("iceServers"));
        String url = "turns:relay.example:5349?transport=tcp";
        SupportSessions turn = new SupportSessions(url, "test-secret");
        Map<?, ?> ice = data(turn.operator(device, "binding", user, request("ice", null), now));
        Map<?, ?> entry = (Map<?, ?>) ((java.util.List<?>) ice.get("iceServers")).get(0);
        assertEquals(url, entry.get("urls"));
        assertTrue(entry.get("username").toString().startsWith("1081:"));
        assertFalse(entry.get("credential").toString().contains("test-secret"));
        Map<?, ?> start = data(turn.operator(device, "binding", user, request("start", null), now));
        assertNull(start.get("iceServers"));
        String id = start.get("sessionId").toString();
        Map<?, ?> discover = data(turn.agent(device, "binding", request("poll", null), user.getId(), true, now));
        assertNotNull(discover.get("iceServers"));
        assertNotEquals(ice.get("iceServers"), discover.get("iceServers"));
        assertNull(data(turn.agent(device, "binding", request("poll", id), user.getId(), true, now)).get("iceServers"));
        assertEquals("error.agent.support.unavailable", new SupportSessions("https://example", "secret")
                .operator(device, "binding", user, request("ice", null), now).getMessage());
    }
}
