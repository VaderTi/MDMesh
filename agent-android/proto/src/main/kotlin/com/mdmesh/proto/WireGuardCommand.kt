package com.mdmesh.proto

import kotlinx.serialization.Serializable

object WireGuardCommand {
    const val CAPABILITY = "vpn.wireguard"
    const val APPLY = "vpn.wg.apply"
    const val SET_LOCK = "vpn.wg.set_lock"
    const val SET_STATE = "vpn.wg.set_state"
    const val REMOVE = "vpn.wg.remove"
    const val STATUS = "vpn.wg.status"
    const val DEFAULT_ROLLBACK_TIMEOUT_SEC = 30

    val types = setOf(APPLY, SET_LOCK, SET_STATE, REMOVE, STATUS)
}

@Serializable
class WireGuardApply(
    val tunnelId: String,
    val name: String,
    val configContent: String,
    val locked: Boolean = false,
    val autoStart: Boolean = true,
    val rollbackTimeoutSec: Int = WireGuardCommand.DEFAULT_ROLLBACK_TIMEOUT_SEC,
)

@Serializable
data class WireGuardTunnelStatus(
    val tunnelId: String,
    val name: String,
    val state: String,
    val locked: Boolean,
    val endpoint: String? = null,
    val lastHandshakeSec: Long? = null,
    val rxBytes: Long? = null,
    val txBytes: Long? = null,
    val lastError: String? = null,
    val wantedUp: Boolean? = null,
)

@Serializable
data class WireGuardResult(
    val tunnels: List<WireGuardTunnelStatus>,
    val error: String? = null,
)
