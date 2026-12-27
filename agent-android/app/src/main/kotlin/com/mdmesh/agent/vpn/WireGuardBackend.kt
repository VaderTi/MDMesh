package com.mdmesh.agent.vpn

import android.content.Context
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.util.concurrent.TimeUnit

/** Stable native handles for the lifetime of the controller. Only the state callback runs outside its gate. */
internal class WireGuardBackend(
    private val context: Context,
    private val onState: (Tunnel.State) -> Unit,
) {
    private val backend by lazy { GoBackend(context) }
    private val handles = mutableMapOf<String, Tunnel>()

    fun watchAlwaysOn(request: () -> Unit) = GoBackend.setAlwaysOnCallback { request() }

    fun idle() = backend.runningTunnelNames.isEmpty()

    fun isUp(id: String) = backend.getState(handle(id)) == Tunnel.State.UP

    fun start(id: String, config: Config) {
        if (VpnService.prepare(context) != null) throw VpnFailure("vpn_permission_required")
        if (backend.setState(handle(id), Tunnel.State.UP, config) != Tunnel.State.UP) {
            throw VpnFailure("rollback_backend_error")
        }
    }

    fun stop(id: String) {
        backend.setState(handle(id), Tunnel.State.DOWN, null)
    }

    fun traffic(id: String): WireGuardTraffic? = runCatching {
        val sample = backend.getStatistics(handle(id))
        val handshake = sample.peers().maxOfOrNull { sample.peer(it)?.latestHandshakeEpochMillis() ?: 0L }
            ?.takeIf { it > 0 }?.let(TimeUnit.MILLISECONDS::toSeconds)
        WireGuardTraffic(handshake, sample.totalRx(), sample.totalTx())
    }.getOrNull()

    private fun handle(id: String): Tunnel = handles.getOrPut(id) {
        object : Tunnel {
            override fun getName() = "md" + id.replace("-", "").take(TUNNEL_NAME_SUFFIX_LIMIT)
            override fun onStateChange(newState: Tunnel.State) = onState(newState)
        }
    }

    private companion object {
        const val TUNNEL_NAME_SUFFIX_LIMIT = 13
    }
}

internal fun parseWireGuardConfig(config: String): Config = try {
    Config.parse(config.byteInputStream())
} catch (_: Exception) {
    throw VpnFailure("invalid_config")
}
