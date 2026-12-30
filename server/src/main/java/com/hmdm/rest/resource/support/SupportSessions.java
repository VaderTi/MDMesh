/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.User;
import com.hmdm.rest.json.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Singleton;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Process-local, single-operator WebRTC rendezvous. A restart ends all sessions. */
@Singleton
public final class SupportSessions {
    private static final Logger LOG = LoggerFactory.getLogger(SupportSessions.class);
    static final long INVITATION_MS = 120_000L;
    static final long SESSION_MS = 900_000L;
    private static final int CAPACITY = 256;
    private static final String INVALID = "error.agent.support.invalid";
    public static final String FORBIDDEN = "error.agent.support.forbidden";
    public static final String HTTPS = "error.agent.support.httpsRequired";
    private final Map<Integer, Session> sessions = new HashMap<>();
    private final String turnUrl, turnSecret;
    private long nextSweep;

    public SupportSessions() {
        this(System.getenv("MDM_SUPPORT_TURN_URL"), System.getenv("MDM_SUPPORT_TURN_SECRET"));
    }

    SupportSessions(String turnUrl, String turnSecret) {
        this.turnUrl = turnUrl;
        this.turnSecret = turnSecret;
    }

    /** coturn TURN REST credentials expire after the invitation, session and a short setup allowance. */
    private Response withIce(Map<String, Object> data, long now) {
        if (turnUrl == null && turnSecret == null) return Response.OK(data);
        if (turnUrl == null || turnSecret == null || turnSecret.trim().isEmpty())
            return Response.ERROR("error.agent.support.unavailable");
        try {
            URI uri = URI.create(turnUrl.replaceFirst("^turn(s?):", "turn$1://"));
            if (!turnUrl.matches("turns?:[^/]+") || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getQuery() != null && !uri.getQuery().matches("transport=(tcp|udp)"))
                return Response.ERROR("error.agent.support.unavailable");
            String username = (now + INVITATION_MS + SESSION_MS + 60_000L) / 1000L + ":" + UUID.randomUUID();
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(turnSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            String credential = Base64.getEncoder().encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
            data.put("iceServers", List.of(Map.of("urls", turnUrl, "username", username, "credential", credential)));
            return Response.OK(data);
        } catch (IllegalArgumentException | GeneralSecurityException ignored) {
            return Response.ERROR("error.agent.support.unavailable");
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Request {
        public String deviceId;
        public String action;
        public String sessionId;
        public String offer;
        public String answer;
    }

    private static final class Session {
        final String id = UUID.randomUUID().toString();
        final int deviceId, customerId, operatorId;
        final String operator, binding;
        String offer, answer;
        long expiresAt;

        Session(Device device, String binding, User user, String offer, long now) {
            this.deviceId = device.getId();
            this.customerId = device.getCustomerId();
            this.operatorId = user.getId();
            this.operator = user.getName() == null || user.getName().trim().isEmpty()
                    ? "Operator #" + operatorId : user.getName();
            this.binding = binding;
            this.offer = offer;
            this.expiresAt = now + INVITATION_MS;
        }

        void audit(String event) {
            LOG.info("Remote support {} customer={} device={} operator={} session={}",
                    event, customerId, deviceId, operatorId, id);
        }

        Map<String, Object> data(boolean agent) {
            Map<String, Object> data = new HashMap<>();
            data.put("sessionId", id);
            data.put("state", answer == null ? "pending" : "active");
            data.put("operator", operator);
            data.put("expiresAt", expiresAt);
            if (agent && offer != null) data.put("offer", offer);
            if (!agent && answer != null) data.put("answer", answer);
            return data;
        }
    }

    private Session current(Device device, String binding, long now) {
        if (now >= nextSweep) {
            sessions.values().removeIf(s -> {
                if (now < s.expiresAt) return false;
                s.audit("expired");
                return true;
            });
            nextSweep = now + 5_000L;
        }
        Session s = sessions.get(device.getId());
        if (s != null && (now >= s.expiresAt || s.customerId != device.getCustomerId() || !s.binding.equals(binding))) {
            end(s, now >= s.expiresAt ? "expired" : "binding-changed");
            return null;
        }
        return s;
    }

    private static Response state(String state) {
        return Response.OK(Map.of("state", state));
    }

    private Response end(Session s, String event) {
        sessions.remove(s.deviceId);
        s.audit(event);
        return state("ended");
    }

    // WebRTC parses the SDP at the endpoint. Keep a bounded, opaque description here.
    private static boolean valid(String sdp) {
        return sdp != null && sdp.length() <= 65536 && sdp.startsWith("v=0")
                && sdp.contains("\nm=") && sdp.contains("\na=fingerprint:");
    }

    public synchronized Response operator(Device device, String binding, User user, Request req, long now) {
        if (req == null || req.answer != null) return Response.ERROR(INVALID);
        if (binding == null) return Response.ERROR("error.agent.support.unavailable");
        Session s = current(device, binding, now);
        if ("ice".equals(req.action) && req.offer == null && req.sessionId == null) {
            if (s != null) return Response.ERROR("error.agent.support.busy");
            return withIce(new HashMap<>(Map.of("state", "idle")), now);
        }
        if ("start".equals(req.action)) {
            if (req.sessionId != null || !valid(req.offer)) return Response.ERROR(INVALID);
            if (s != null || sessions.size() >= CAPACITY) return Response.ERROR("error.agent.support.busy");
            s = new Session(device, binding, user, req.offer, now);
            sessions.put(device.getId(), s);
            s.audit("invited");
            return Response.OK(s.data(false));
        }
        if (req.offer != null || req.sessionId == null) return Response.ERROR(INVALID);
        if (s == null || !s.id.equals(req.sessionId)) return state("ended");
        if (s.operatorId != user.getId()) return Response.ERROR(FORBIDDEN);
        if ("stop".equals(req.action)) return end(s, "stopped-by-operator");
        return "poll".equals(req.action) ? Response.OK(s.data(false)) : Response.ERROR(INVALID);
    }

    /** Recheck this operator's live permissions outside the lock, then verify the same identity below. */
    public synchronized Integer operatorId(Device device, String binding, long now) {
        Session s = current(device, binding, now);
        return s == null ? null : s.operatorId;
    }

    public synchronized Response agent(Device device, String binding, Request req, Integer checkedId,
                                       boolean allowed, long now) {
        if (req.offer != null || req.action == null) return Response.ERROR(INVALID);
        boolean discover = "poll".equals(req.action) && req.sessionId == null;
        Session s = current(device, binding, now);
        if (s == null || (!discover && !s.id.equals(req.sessionId)) || (discover && s.answer != null))
            return state(discover ? "idle" : "ended");
        if ("stop".equals(req.action)) return end(s, "stopped-by-device");
        if (checkedId == null || checkedId != s.operatorId) return state(discover ? "idle" : "ended");
        if (!allowed) return end(s, "authorization-revoked");
        if ("poll".equals(req.action) && req.answer == null)
            return discover ? withIce(s.data(true), now) : Response.OK(s.data(true));
        if (!"accept".equals(req.action) || !valid(req.answer) || s.answer != null) return Response.ERROR(INVALID);
        s.answer = req.answer;
        s.offer = null;
        s.expiresAt = now + SESSION_MS;
        s.audit("accepted-by-device");
        return Response.OK(s.data(true));
    }
}
