package com.mdmesh.proto

import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WireGuardCommandTest {
    private val json = ProtocolJson.json
    private val vector = json.parseToJsonElement(File("../../proto/vectors/wireguard.json").readText()).jsonObject

    @Test
    fun `decodes the shared command with its capability and timeout`() {
        val command = json.decodeFromJsonElement<CommandEnvelope>(vector.getValue("command"))
        assertEquals(WireGuardCommand.APPLY, command.type)
        assertEquals(WireGuardCommand.CAPABILITY, command.requiresCapability)
        val payload = json.decodeFromJsonElement<WireGuardApply>(checkNotNull(command.payload))
        assertEquals(45, payload.rollbackTimeoutSec)
        assertTrue(payload.locked)
        assertTrue(payload.autoStart)
        assertTrue(payload.configContent.contains("[Peer]"))
    }

    @Test
    fun `encodes status without configuration or keys`() {
        val wire = vector.getValue("result")
        val result = json.decodeFromJsonElement<WireGuardResult>(wire)
        assertEquals(2048L, result.tunnels.single().rxBytes)
        assertNull(result.tunnels.single().wantedUp)
        assertEquals(wire, json.encodeToJsonElement(result))
    }

    @Test
    fun `encodes a locally stopped profile with explicit false intent`() {
        val wire = vector.getValue("telemetry").jsonObject.getValue("wireGuard").jsonArray.single()
        val report = json.decodeFromJsonElement<WireGuardTunnelStatus>(wire)
        assertEquals(false, report.wantedUp)
        assertEquals(wire, json.encodeToJsonElement(report))
    }
}
