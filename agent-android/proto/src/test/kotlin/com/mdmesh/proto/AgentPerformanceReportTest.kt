package com.mdmesh.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class AgentPerformanceReportTest {
    @Test fun `wire vector is additive and contains only aggregate statistics`() {
        val json = ProtocolJson.json
        val input = json.parseToJsonElement(File("../../proto/vectors/agent-performance.json").readText())
        val census = json.decodeFromJsonElement(TelemetrySnapshot.serializer(), input)
        assertEquals(330L, census.performance?.p95Ms)
        assertEquals(0, census.performance?.vpnRestores)
        assertEquals(input, json.encodeToJsonElement(TelemetrySnapshot.serializer(), census))
        val legacy = json.encodeToString(TelemetrySnapshot.serializer(), census.copy(performance = null))
        assertFalse(legacy.contains("performance"))
        assertNull(json.decodeFromString(TelemetrySnapshot.serializer(), legacy).performance)
    }
}
