package com.mdmesh.agent.vpn

import com.mdmesh.proto.ProtocolJson
import com.mdmesh.proto.WireGuardResult
import com.mdmesh.proto.WireGuardTunnelStatus
import kotlinx.serialization.encodeToString

/** Builds local and server views while the controller holds its gate. Never expose a raw profile. */
internal class WireGuardStatusCollector(
    private val isUp: (String) -> Boolean,
    private val traffic: (String) -> WireGuardTraffic?,
    private val recovery: (String) -> RecoveryStats?,
    private val errors: Map<String, String>,
) {
    fun details(state: WireGuardState, profile: LocalWireGuardProfile): LocalVpnDetails {
        val saved = state.tunnels.getValue(profile.id)
        val config = runCatching { parseWireGuardConfig(saved.config) }.getOrNull()
        return LocalVpnDetails(
            profile = profile,
            addresses = config?.`interface`?.addresses.orEmpty().map { it.toString() },
            endpoints = config?.peers.orEmpty().mapNotNull { it.endpoint.orElse(null)?.toString() },
            dns = config?.`interface`?.dnsServers.orEmpty().mapNotNull { it.hostAddress },
            traffic = if (profile.state == LocalWireGuardState.ON) traffic(profile.id) else null,
            recovery = recovery(profile.id),
        )
    }

    fun jsonResult(state: WireGuardState, error: String? = null): String =
        ProtocolJson.json.encodeToString(WireGuardResult(reports(state), error))

    fun reports(state: WireGuardState): List<WireGuardTunnelStatus> =
        state.tunnels.values.map { tunnel ->
            val config = runCatching { parseWireGuardConfig(tunnel.config) }.getOrNull()
            val active = runCatching { isUp(tunnel.id) }.getOrDefault(false)
            val stats = if (active) traffic(tunnel.id) else null
            WireGuardTunnelStatus(
                tunnelId = tunnel.id,
                name = tunnel.name,
                state = if (active) "up" else "down",
                locked = tunnel.locked,
                endpoint = config?.peers?.firstNotNullOfOrNull { it.endpoint.orElse(null)?.toString() },
                lastHandshakeSec = stats?.lastHandshakeSec,
                rxBytes = stats?.rxBytes,
                txBytes = stats?.txBytes,
                lastError = errors[tunnel.id],
                wantedUp = state.active == tunnel.id,
            )
        }
}
