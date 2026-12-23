/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import java.util.concurrent.TimeUnit;

/** Brief history of an SSID already received as live telemetry. No history is persisted or sent by the agent. */
final class WifiTelemetryHistory {
    static final long MAX_AGE_MS = TimeUnit.MINUTES.toMillis(15);
    private static final int MAX_DEVICES = 10_000;
    private final Cache<Integer, Observation> history = CacheBuilder.newBuilder()
            .maximumSize(MAX_DEVICES)
            .expireAfterWrite(MAX_AGE_MS, TimeUnit.MILLISECONDS)
            .build();
    private final Cache<Integer, Long> invalidatedAt = CacheBuilder.newBuilder()
            .maximumSize(MAX_DEVICES)
            .expireAfterWrite(MAX_AGE_MS, TimeUnit.MILLISECONDS)
            .build();

    synchronized void observe(Integer deviceId, JsonNode telemetry, Boolean locationEnabled, long receivedAt) {
        if (deviceId == null) return;
        Long invalidation = invalidatedAt.getIfPresent(deviceId);
        if (invalidation != null && receivedAt <= invalidation) return;
        Observation previous = history.getIfPresent(deviceId);
        if (previous != null && receivedAt < previous.observedAt) return;

        JsonNode dynamic = telemetry == null ? null : telemetry.path("dynamic");
        if (!Boolean.TRUE.equals(locationEnabled) || dynamic == null
                || !"wifi".equals(dynamic.path("networkType").asText())) {
            invalidatedAt.put(deviceId, receivedAt);
            history.invalidate(deviceId);
            return;
        }
        String ssid = liveSsid(dynamic);
        if (ssid != null) {
            history.put(deviceId, new Observation(ssid, receivedAt));
        }
    }

    void decorate(Integer deviceId, JsonNode telemetry, Boolean locationEnabled, long now) {
        JsonNode dynamic = telemetry == null ? null : telemetry.path("dynamic");
        if (dynamic == null || !dynamic.isObject()) return;
        ObjectNode fields = (ObjectNode) dynamic;
        fields.remove("wifiLastObserved");
        if (deviceId == null || !Boolean.TRUE.equals(locationEnabled)
                || !"wifi".equals(fields.path("networkType").asText()) || liveSsid(fields) != null) return;
        Observation previous = history.getIfPresent(deviceId);
        if (previous != null && previous.observedAt <= now && now - previous.observedAt < MAX_AGE_MS) {
            ObjectNode observation = fields.putObject("wifiLastObserved");
            observation.put("ssid", previous.ssid);
            observation.put("observedAt", previous.observedAt);
        }
    }

    private static String liveSsid(JsonNode dynamic) {
        String ssid = dynamic.path("wifiSsid").textValue();
        return ssid == null || ssid.length() > 64 || ssid.trim().isEmpty()
                || "<unknown ssid>".equalsIgnoreCase(ssid.trim()) ? null : ssid;
    }

    private static final class Observation {
        final String ssid;
        final long observedAt;

        Observation(String ssid, long observedAt) {
            this.ssid = ssid;
            this.observedAt = observedAt;
        }
    }
}
