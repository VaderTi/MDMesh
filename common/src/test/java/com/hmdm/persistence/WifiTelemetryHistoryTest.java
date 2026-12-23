/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class WifiTelemetryHistoryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final WifiTelemetryHistory history = new WifiTelemetryHistory();

    @Test
    public void preservesASeparateObservationOnlyForTheSameDeviceAndDoesNotRefreshItsAge() throws Exception {
        JsonNode vector = vector();
        long observedAt = vector.path("observedAt").longValue();
        long now = vector.path("now").longValue();
        ObjectNode foreground = telemetry(vector.path("online").deepCopy());
        ObjectNode background = telemetry(vector.path("background").deepCopy());
        history.observe(7, foreground, true, observedAt);
        history.observe(7, background, true, now);
        history.decorate(8, background, true, now);
        assertFalse(background.path("dynamic").has("wifiLastObserved"));
        history.decorate(7, background, true, now);
        assertEquals(vector.path("history"), background.path("dynamic").path("wifiLastObserved"));
        assertEquals("Orange", background.path("dynamic").path("cellularOperator").asText());
        assertFalse(background.path("dynamic").has("wifiSsid"));
        history.decorate(7, foreground, true, now);
        assertFalse(foreground.path("dynamic").has("wifiLastObserved"));
        history.decorate(7, background, true, observedAt + WifiTelemetryHistory.MAX_AGE_MS);
        assertFalse(background.path("dynamic").has("wifiLastObserved"));
    }

    @Test
    public void dropsHistoryOnLocationOffOrDisconnectAndIgnoresClaimedHistory() throws Exception {
        JsonNode vector = vector();
        long now = vector.path("now").longValue();
        ObjectNode foreground = telemetry(vector.path("online").deepCopy());
        ObjectNode background = telemetry(vector.path("background").deepCopy());
        history.observe(7, foreground, true, now - 1);
        history.observe(7, background, false, now);
        history.decorate(7, background, true, now);
        assertFalse(background.path("dynamic").has("wifiLastObserved"));

        history.observe(7, foreground, true, now);
        history.observe(7, telemetry(json.createObjectNode().put("networkType", "cellular")), true, now + 1);
        ((ObjectNode) background.path("dynamic")).set("wifiLastObserved", vector.path("history"));
        history.observe(7, background, true, now + 2);
        history.decorate(7, background, true, now + 2);
        assertFalse(background.path("dynamic").has("wifiLastObserved"));
    }

    @Test
    public void missingTelemetryClearsHistoryAndAnOlderReportCannotRestoreIt() throws Exception {
        JsonNode vector = vector();
        long now = vector.path("now").longValue();
        ObjectNode foreground = telemetry(vector.path("online").deepCopy());
        ObjectNode background = telemetry(vector.path("background").deepCopy());
        history.observe(7, foreground, true, now);
        history.observe(7, null, true, now + 2);
        history.observe(7, foreground, true, now + 1);
        history.decorate(7, background, true, now + 3);
        assertFalse(background.path("dynamic").has("wifiLastObserved"));
        history.observe(7, foreground, true, now + 4);
        history.decorate(7, background, true, now + 5);
        assertEquals(now + 4, background.path("dynamic").path("wifiLastObserved").path("observedAt").longValue());
    }

    private ObjectNode telemetry(JsonNode dynamic) {
        return json.createObjectNode().set("dynamic", dynamic);
    }

    private JsonNode vector() throws Exception {
        Path path = Paths.get("proto/vectors/wifi-telemetry-history.json");
        if (!Files.isRegularFile(path)) path = Paths.get("..").resolve(path);
        return json.readTree(path.toFile());
    }
}
