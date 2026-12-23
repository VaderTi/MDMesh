/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.rest.resource.support;

import com.fasterxml.jackson.annotation.JsonInclude;
import javax.inject.Singleton;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/** Short-lived server-side rendezvous for an explicitly approved local diagnostics session. */
@Singleton
public class AgentDiagnosticsStore {
    public static final long REQUEST_LIFETIME_MS = 120_000L;
    public static final long SESSION_LIFETIME_MS = 180_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Request> requests = new HashMap<>();
    private final Map<String, String> byDevice = new HashMap<>();
    private static final int MAX_REQUESTS = 10_000;

    public static final class Start {
        public final String requestId;
        public final String code;
        public final int expiresInSeconds;
        Start(String requestId, String code) { this.requestId = requestId; this.code = code; this.expiresInSeconds = 120; }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class Result {
        public final String status;
        public final Integer sessionSeconds;
        Result(String status, Integer sessionSeconds) { this.status = status; this.sessionSeconds = sessionSeconds; }
    }
    private static final class Request {
        final String device, binding, code;
        final long expires;
        Integer approver;
        long sessionUntil;
        int failedApprovals;
        Request(String device, String binding, String code, long expires) {
            this.device = device; this.binding = binding; this.code = code; this.expires = expires;
        }
    }

    public synchronized Start start(String device, String binding, long now) {
        if (binding == null) return null;
        String old = byDevice.remove(device); if (old != null) requests.remove(old);
        if (requests.size() >= MAX_REQUESTS) purge(now);
        if (requests.size() >= MAX_REQUESTS) return null;
        byte[] id = new byte[32]; RANDOM.nextBytes(id);
        String requestId = Base64.getUrlEncoder().withoutPadding().encodeToString(id);
        String code = String.format(java.util.Locale.ROOT, "%08d", RANDOM.nextInt(100_000_000));
        requests.put(requestId, new Request(device, binding, code, now + REQUEST_LIFETIME_MS));
        byDevice.put(device, requestId);
        return new Start(requestId, code);
    }
    public synchronized boolean approve(String device, String code, int approver, String currentBinding, long now) {
        String id = byDevice.get(device); Request r = id == null ? null : requests.get(id);
        if (r == null || r.expires <= now || r.approver != null) return false;
        if (!r.binding.equals(currentBinding)) { requests.remove(id); byDevice.remove(device, id); return false; }
        if (!r.code.equals(code)) {
            if (++r.failedApprovals >= 5) { requests.remove(id); byDevice.remove(device, id); }
            return false;
        }
        r.approver = approver; r.sessionUntil = now + SESSION_LIFETIME_MS; return true;
    }
    public synchronized Integer approver(String requestId, long now) {
        Request r = requests.get(requestId);
        return r == null || (r.approver == null ? r.expires <= now : r.sessionUntil <= now) ? null : r.approver;
    }
    public synchronized Result redeem(String requestId, String device, String binding, Integer currentApprover,
                                      boolean approverAuthorized, long now) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{43}")) return new Result("expired", null);
        Request r = requests.get(requestId);
        if (r == null || !r.device.equals(device) || !r.binding.equals(binding)) return new Result("expired", null);
        if (r.approver == null && r.expires <= now) { requests.remove(requestId); byDevice.remove(device, requestId); return new Result("expired", null); }
        if (r.approver == null) return new Result("pending", null);
        if (!approverAuthorized || !r.approver.equals(currentApprover)) {
            requests.remove(requestId); byDevice.remove(device, requestId); return new Result("expired", null);
        }
        int remaining = (int) Math.max(0, (r.sessionUntil - now + 999) / 1000);
        if (remaining == 0) { requests.remove(requestId); byDevice.remove(device, requestId); return new Result("expired", null); }
        requests.remove(requestId); byDevice.remove(device, requestId);
        return new Result("granted", remaining);
    }
    private void purge(long now) {
        Set<String> expired = new HashSet<>();
        requests.forEach((id, r) -> { if (r.approver == null ? r.expires <= now : r.sessionUntil <= now) expired.add(id); });
        for (String id : expired) { Request r = requests.remove(id); if (r != null) byDevice.remove(r.device, id); }
    }
}
