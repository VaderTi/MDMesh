package com.mdmesh.agent.vpn

import com.mdmesh.proto.ProtocolJson
import com.mdmesh.proto.WireGuardApply
import com.mdmesh.proto.WireGuardResult
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private val vector by lazy {
    ProtocolJson.json.parseToJsonElement(File("../../proto/vectors/wireguard.json").readText()).jsonObject
}

internal fun wireGuardFixture(): SavedTunnel {
    val payload = vector.getValue("command").jsonObject.getValue("payload")
    val profile = ProtocolJson.json.decodeFromJsonElement<WireGuardApply>(payload)
    return SavedTunnel(profile.tunnelId, profile.name, profile.configContent, profile.locked)
}

class WireGuardStatusCollectorTest {
    private val saved = wireGuardFixture()
    private val active = WireGuardState(tunnels = mapOf(saved.id to saved), active = saved.id)

    @Test
    fun `local and server snapshots agree on traffic while local diagnostics and keys stay private`() {
        val expected = ProtocolJson.json.decodeFromJsonElement<WireGuardResult>(vector.getValue("result"))
            .tunnels.single().copy(wantedUp = true)
        val traffic = WireGuardTraffic(expected.lastHandshakeSec, expected.rxBytes!!, expected.txBytes!!)
        val recovery = RecoveryStats(2, 1L, "local_error", null)
        val status = WireGuardStatusCollector({ true }, { traffic }, { recovery }, emptyMap())
        val details = status.details(active, active.localProfiles { true }.single())
        assertEquals(traffic, details.traffic)
        assertEquals(recovery, details.recovery)
        assertEquals(2, details.endpoints.size)
        assertTrue(expected.endpoint!! in details.endpoints)
        assertEquals(2, details.addresses.size)
        val json = status.jsonResult(active)
        assertEquals(WireGuardResult(listOf(expected)), ProtocolJson.json.decodeFromString<WireGuardResult>(json))
        assertFalse("local_error" in json || "PrivateKey" in json || "configContent" in json)
    }

    @Test
    fun `failed backend query and unreadable config report down with desired state intact and no traffic`() {
        val unreadable = SavedTunnel(saved.id, saved.name, "private data", locked = true)
        val state = active.copy(tunnels = mapOf(saved.id to unreadable))
        val status = WireGuardStatusCollector(
            isUp = { error("native details") },
            traffic = { error("no statistics for an inactive profile") },
            recovery = { null },
            errors = mapOf(saved.id to "rollback_checkin_timeout"),
        )
        val report = status.reports(state).single()
        assertEquals("down", report.state)
        assertEquals(true, report.wantedUp)
        assertEquals("rollback_checkin_timeout", report.lastError)
        assertNull(report.endpoint)
        assertNull(report.rxBytes)
        val details = status.details(state, state.localProfiles { false }.single())
        assertTrue(details.addresses.isEmpty() && details.endpoints.isEmpty())
        assertNull(details.traffic)
        val failure = assertThrows(VpnFailure::class.java) { parseWireGuardConfig(unreadable.config) }
        assertEquals("invalid_config", failure.code)
        assertFalse("native details" in status.jsonResult(state))
    }
}
