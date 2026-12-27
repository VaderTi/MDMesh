package com.mdmesh.agent.ui

import android.app.Application
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.mdmesh.agent.R
import com.mdmesh.agent.vpn.LocalWireGuardAction
import com.mdmesh.agent.vpn.LocalWireGuardViewModel
import com.mdmesh.agent.vpn.LocalVpnDetails
import com.mdmesh.agent.vpn.RecoveryStats
import com.mdmesh.agent.vpn.SavedTunnel
import com.mdmesh.agent.vpn.WireGuardState
import com.mdmesh.agent.vpn.WireGuardTraffic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VpnProfilesViewTest {
    @Test
    fun `only the recovering profile shows retry information and clears it on success`() {
        val activity = DialogHost.activity()
        val root = LayoutInflater.from(activity).inflate(R.layout.activity_vpn, null, false)
        val ui = VpnProfilesView(root) { _, _ -> }
        val tunnel = SavedTunnel("office", "Office", "", locked = false)
        val state = WireGuardState(tunnels = mapOf(tunnel.id to tunnel), active = tunnel.id)
        val profile = state.localProfiles { false }.single()
        fun render(stats: RecoveryStats?): String {
            ui.render(LocalWireGuardViewModel.UiState(
                listOf(LocalVpnDetails(profile, recovery = stats)), LocalWireGuardViewModel.Operation(),
            ))
            return root.findViewById<TextView>(R.id.vpn_profile_details).text.toString()
        }
        val failed = render(RecoveryStats(2, null, "vpn_unavailable", android.os.SystemClock.elapsedRealtime() + 15000))
        assertTrue(activity.getString(R.string.vpn_recovery_attempts, 2) in failed)
        assertTrue("vpn_unavailable" in failed)
        assertTrue("Next attempt" in failed)
        val success = render(RecoveryStats(3, 1798207200000L, null, null))
        assertTrue("Last recovery" in success)
        assertFalse("Next attempt" in success || "vpn_unavailable" in success)
        assertEquals("", render(null))
    }

    @Test
    fun `card dispatches explicit actions and hides the locked profile control`() {
        val activity = DialogHost.activity()
        val root = LayoutInflater.from(activity).inflate(R.layout.activity_vpn, null, false)
        val actions = mutableListOf<Pair<String, LocalWireGuardAction>>()
        val ui = VpnProfilesView(root) { id, action -> actions.add(id to action) }
        val tunnel = SavedTunnel("office", "Office", "", locked = false)
        val connected = WireGuardState(tunnels = mapOf(tunnel.id to tunnel), active = tunnel.id)

        fun render(state: WireGuardState, action: LocalWireGuardAction? = null): Button {
            ui.render(LocalWireGuardViewModel.UiState(
                state.localProfiles { true }.map { LocalVpnDetails(it) },
                LocalWireGuardViewModel.Operation(action),
            ))
            return root.findViewById(R.id.wireguard_profile_action)
        }

        render(connected).performClick()
        assertFalse(render(connected, LocalWireGuardAction.DISCONNECT).isEnabled)
        render(connected.copy(active = null)).performClick()
        assertEquals(
            listOf(tunnel.id to LocalWireGuardAction.DISCONNECT, tunnel.id to LocalWireGuardAction.CONNECT),
            actions,
        )
        val locked = connected.copy(tunnels = mapOf(tunnel.id to tunnel.withLock(true)))
        val lockedAction = render(locked)
        assertEquals(View.GONE, lockedAction.visibility)
        assertFalse(lockedAction.performClick())
    }

    @Test
    fun `a fresh handshake and traffic update keep the same action view`() {
        val activity = DialogHost.activity()
        val root = LayoutInflater.from(activity).inflate(R.layout.activity_vpn, null, false)
        val ui = VpnProfilesView(root) { _, _ -> }
        val tunnel = SavedTunnel("office", "Office", "", locked = false)
        val state = WireGuardState(tunnels = mapOf(tunnel.id to tunnel), active = tunnel.id)
        val profile = state.localProfiles { true }.single()
        val waiting = LocalVpnDetails(
            profile,
            addresses = listOf("10.77.0.2/32"),
            endpoints = listOf("[2001:db8::1]:51820", "office.example:51820"),
            dns = listOf("9.9.9.9"),
            traffic = WireGuardTraffic(null, 0, 0),
        )
        val operation = LocalWireGuardViewModel.Operation()
        ui.render(LocalWireGuardViewModel.UiState(listOf(waiting), operation))
        val button = root.findViewById<Button>(R.id.wireguard_profile_action)
        val handshake = root.findViewById<TextView>(R.id.vpn_handshake)
        val traffic = root.findViewById<TextView>(R.id.vpn_traffic)
        assertEquals(activity.getString(R.string.vpn_waiting_handshake), handshake.text)
        val previousTraffic = traffic.text.toString()

        ui.render(LocalWireGuardViewModel.UiState(listOf(
            waiting.copy(traffic = WireGuardTraffic(1798207200, 2048, 1024)),
        ), operation))
        assertSame(button, root.findViewById<Button>(R.id.wireguard_profile_action))
        assertTrue(handshake.text.startsWith("Last handshake:"))
        assertFalse(previousTraffic == traffic.text.toString())
        val details = root.findViewById<TextView>(R.id.vpn_profile_details).text
        assertTrue(listOf("10.77.0.2/32", "[2001:db8::1]:51820", "office.example:51820", "9.9.9.9")
            .all { it in details })
    }
}
