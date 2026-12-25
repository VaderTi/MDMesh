package com.mdmesh.agent.ui

import android.app.Application
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import com.mdmesh.agent.R
import com.mdmesh.agent.vpn.LocalWireGuardAction
import com.mdmesh.agent.vpn.LocalWireGuardViewModel
import com.mdmesh.agent.vpn.SavedTunnel
import com.mdmesh.agent.vpn.WireGuardState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalWireGuardCardTest {
    @Test
    fun `card dispatches explicit actions and hides the locked profile control`() {
        val activity = DialogHost.activity()
        val root = LayoutInflater.from(activity).inflate(R.layout.activity_status, null, false)
        val card = root.findViewById<View>(R.id.status_wireguard)
        val actions = mutableListOf<Pair<String, LocalWireGuardAction>>()
        val ui = LocalWireGuardCard(card) { id, action -> actions.add(id to action) }
        val tunnel = SavedTunnel("office", "Office", "", locked = false)
        val connected = WireGuardState(tunnels = mapOf(tunnel.id to tunnel), active = tunnel.id)

        fun render(state: WireGuardState, action: LocalWireGuardAction? = null): Button {
            ui.render(LocalWireGuardViewModel.UiState(state.localProfiles { true }, LocalWireGuardViewModel.Operation(action)))
            return card.findViewById(R.id.wireguard_profile_action)
        }

        render(connected).performClick()
        assertFalse(render(connected, LocalWireGuardAction.DISCONNECT).isEnabled)
        render(connected.copy(active = null)).performClick()
        assertEquals(
            listOf(tunnel.id to LocalWireGuardAction.DISCONNECT, tunnel.id to LocalWireGuardAction.CONNECT),
            actions,
        )
        val locked = connected.copy(tunnels = mapOf(tunnel.id to tunnel.withLock(true)))
        assertEquals(View.GONE, render(locked).visibility)
    }
}
