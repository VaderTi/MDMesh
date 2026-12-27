package com.mdmesh.agent.vpn

import com.wireguard.config.InetNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class WireGuardPolicyTest {
    private val locked = SavedTunnel("office", "Office", "", locked = true)
    private val previous = WireGuardState(tunnels = mapOf(locked.id to locked), active = locked.id)

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a stalled first probe retries quickly while keeping the normal timeout`() = runTest {
        val attempts = mutableListOf<Long>()
        val reachable = probeWireGuardServer(6_000, sameServer = { true }) {
            attempts += testScheduler.currentTime
            if (attempts.size == 1) {
                delay(4_000)
                false
            } else {
                delay(3_900)
                true
            }
        }
        assertTrue(reachable)
        assertEquals(listOf(0L, 1_750L), attempts)
        assertEquals(5_650L, testScheduler.currentTime)
    }

    @Test
    fun `a transient server change stops both probe schedules even if the old URL returns`() = runTest {
        for (timeout in listOf(5_000L, 6_000L)) {
            var checks = 0
            var probes = 0
            val confirmed = probeWireGuardServer(timeout, sameServer = { ++checks != 2 }) {
                probes++
                false
            }
            assertFalse(confirmed)
            assertEquals(1, probes)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `retry stays inside the rollback deadline and cannot confirm a changed server`() = runTest {
        val start = testScheduler.currentTime
        assertFalse(probeWireGuardServer(5_000, sameServer = { true }) {
            delay(4_000)
            false
        })
        assertEquals(5_000L, testScheduler.currentTime - start)
        assertTrue(probeWireGuardServer(5_000, sameServer = { true }) {
            delay(3_900)
            true
        })

        var sameServer = true
        assertFalse(probeWireGuardServer(5_000, sameServer = { sameServer }) {
            sameServer = false
            true
        })
    }

    @Test
    fun `both stop and remove guard a locked profile`() {
        repeat(2) {
            assertEquals("tunnel_locked", assertThrows(VpnFailure::class.java) { previous.checkStop(locked.id) }.code)
        }
        previous.copy(tunnels = mapOf(locked.id to locked.withLock(false))).checkStop(locked.id)
    }

    @Test
    fun `keeps an active profile when another is requested`() {
        val conflict = assertThrows(VpnFailure::class.java) { previous.checkActivation("other") }
        assertEquals("tunnel_conflict", conflict.code)
        previous.checkActivation(locked.id)
    }

    @Test
    fun `disconnect stays available during restoration only for unlocked profiles`() {
        val unlocked = locked.withLock(false)
        val other = SavedTunnel("other", "Other", "", locked = false)
        val state = previous.copy(tunnels = mapOf(unlocked.id to unlocked, other.id to other))

        assertEquals(LocalWireGuardAction.DISCONNECT, state.localProfiles { true }.first().action)
        val restoring = state.localProfiles { false }.associateBy { it.id }
        assertEquals(LocalWireGuardState.RESTORING, restoring.getValue(unlocked.id).state)
        assertEquals(LocalWireGuardAction.DISCONNECT, restoring.getValue(unlocked.id).action)
        assertEquals(null, restoring.getValue(other.id).action)

        val disconnected = state.copy(active = null).localProfiles { false }
        assertTrue(disconnected.all {
            it.state == LocalWireGuardState.OFF && it.action == LocalWireGuardAction.CONNECT
        })
        assertEquals(null, previous.localProfiles { true }.single().action)
        assertEquals(null, previous.localProfiles { false }.single().action)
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
    fun `ownership journal keeps the prior profile and never claims an existing policy`() {
        val saved = WireGuardState(enrollment = "current")
        val journal = saved.claimFor(previous, alreadyManaged = false, adminRestricted = false)
        assertEquals(saved.copy(ownsAlwaysOn = true, ownsRestriction = true), journal)
        assertEquals(saved, saved.claimFor(previous, alreadyManaged = true, adminRestricted = true))
        assertEquals(journal, journal.claimFor(previous, alreadyManaged = true, adminRestricted = true))
        assertEquals(saved, saved.claimFor(previous.copy(active = null), false, false))
        val unlocked = previous.copy(tunnels = mapOf(locked.id to locked.withLock(false)))
        assertEquals(saved.copy(ownsAlwaysOn = true), saved.claimFor(unlocked, false, false))
    }

    @Test
    fun `a failed rollback does not expose backend details or replace cancellation`() = runTest {
        val failure = runCatching {
            withVpnRollback(rollback = { error("private config") }) { throw VpnFailure("rollback_backend_error") }
        }.exceptionOrNull() as VpnFailure
        assertEquals("rollback_failed", failure.code)
        val cancelled = runCatching {
            withVpnRollback(rollback = { error("private config") }) { throw CancellationException() }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
    }

    @Test
    fun `GoBackend parser accepts the same vector as the server`() {
        val config = parseWireGuardConfig(wireGuardFixture().config)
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

    @Test
    fun `permits management traffic through an explicitly configured default route`() {
        val v4Default = InetNetwork.parse("0.0.0.0/0")
        val v6Default = InetNetwork.parse("::/0")
        val v4Split = InetNetwork.parse("192.0.2.0/24")
        val v6Split = InetNetwork.parse("2001:db8::/32")
        assertEquals(listOf(v4Split, v6Split), splitRoutesForManagementCheck(listOf(v4Split, v6Split)))
        assertEquals(listOf(v6Split), splitRoutesForManagementCheck(listOf(v4Default, v6Split)))
        assertEquals(listOf(v4Split), splitRoutesForManagementCheck(listOf(v6Default, v4Split)))
        assertTrue(splitRoutesForManagementCheck(listOf(v4Default, v4Split)).isEmpty())
        assertTrue(splitRoutesForManagementCheck(listOf(v6Default, v6Split)).isEmpty())
        assertTrue(splitRoutesForManagementCheck(listOf(v4Default, v6Default)).isEmpty())

        val twoHalves = listOf(InetNetwork.parse("0.0.0.0/1"), InetNetwork.parse("128.0.0.0/1"))
        assertEquals(twoHalves, splitRoutesForManagementCheck(twoHalves))
    }
}
