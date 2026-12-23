package com.mdmesh.agent.vpn

import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.mdmesh.proto.ProtocolJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class WireGuardPolicyTest {
    private val locked = SavedTunnel("office", "Office", "", locked = true)
    private val previous = WireGuardState(tunnels = mapOf(locked.id to locked), active = locked.id)

    @Test
    fun `both stop and remove guard a locked profile`() {
        repeat(2) {
            assertEquals("tunnel_locked", assertThrows(VpnFailure::class.java) { previous.checkStop(locked.id) }.code)
        }
        previous.copy(tunnels = mapOf(locked.id to locked.withLock(false))).checkStop(locked.id)
    }

    @Test
    fun `keeps an active profile when another is requested`() {
        assertEquals("tunnel_conflict", assertThrows(VpnFailure::class.java) { previous.checkActivation("other") }.code)
        previous.checkActivation(locked.id)
    }

    @Test
    fun `check-in timeout restores the old locked configuration`() = runTest {
        var current = previous
        val error = runCatching {
            withVpnRollback(rollback = { current = previous }) {
                current = WireGuardState()
                throw VpnFailure("rollback_checkin_timeout")
            }
        }.exceptionOrNull() as VpnFailure
        assertEquals("rollback_checkin_timeout", error.code)
        assertEquals(locked.id, current.active)
        assertTrue(current.activeTunnel?.locked == true)
    }

    @Test
    fun `cancellation still restores the last confirmed state`() = runTest {
        var restored = false
        val error = runCatching {
            withVpnRollback(rollback = { restored = true }) { throw CancellationException() }
        }.exceptionOrNull()
        assertTrue(restored)
        assertTrue(error is CancellationException)
    }

    @Test
    fun `GoBackend parser accepts the same vector as the server`() {
        val source = File("../../proto/vectors/wireguard.json").readText()
        val vector = ProtocolJson.json.parseToJsonElement(source).jsonObject
        val payload = vector.getValue("command").jsonObject.getValue("payload").jsonObject
        val text = payload.getValue("configContent").jsonPrimitive.content
        val config = Config.parse(text.byteInputStream())
        assertEquals(2, config.peers.size)
        assertNotNull(config.peers.first().endpoint.orElse(null))
    }

    @Test
    fun `detects split tunnel conflicts in both families`() {
        assertTrue(contains(InetNetwork.parse("192.0.2.0/25"), InetAddress.getByName("192.0.2.126")))
        assertFalse(contains(InetNetwork.parse("192.0.2.0/25"), InetAddress.getByName("192.0.2.128")))
        assertTrue(contains(InetNetwork.parse("2001:db8::/32"), InetAddress.getByName("2001:db8:1::1")))
        assertFalse(contains(InetNetwork.parse("2001:db8::/32"), InetAddress.getByName("192.0.2.1")))
    }
}
