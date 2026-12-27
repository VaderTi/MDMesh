package com.mdmesh.agent.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.os.UserManager
import com.mdmesh.policy.wifi.DpmHandle

/** Journal ownership before changing Android policy. Release only settings acquired by this agent. */
internal class WireGuardPolicy(private val context: Context, private val owner: DpmHandle) {
    fun checkConflict(backendIdle: Boolean) {
        val configured = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        val otherAlwaysOn = configured != null && configured != context.packageName
        val otherActive = backendIdle && context.getSystemService(ConnectivityManager::class.java).otherVpnActive()
        if (otherAlwaysOn || otherActive) throw VpnFailure("tunnel_conflict")
    }

    fun claim(saved: WireGuardState, candidate: WireGuardState): WireGuardState {
        val alreadyManaged = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        val adminRestricted = owner.dpm.getUserRestrictions(owner.admin).getBoolean(UserManager.DISALLOW_CONFIG_VPN)
        return saved.claimFor(candidate, alreadyManaged != null, adminRestricted)
    }

    fun ensureAlwaysOn(state: WireGuardState) {
        val current = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        if (current != null && current != context.packageName) throw VpnFailure("tunnel_conflict")
        if (current == null && state.ownsAlwaysOn) {
            owner.dpm.setAlwaysOnVpnPackage(owner.admin, context.packageName, false)
        }
    }

    fun reconcile(state: WireGuardState): WireGuardState {
        if (state.active != null) ensureAlwaysOn(state)
        val lock = state.activeTunnel?.locked == true
        if (state.ownsRestriction) owner.writes.restriction(UserManager.DISALLOW_CONFIG_VPN, lock)
        val agentAlwaysOn = owner.dpm.getAlwaysOnVpnPackage(owner.admin) == context.packageName
        if (state.active == null && state.ownsAlwaysOn && agentAlwaysOn) {
            owner.dpm.setAlwaysOnVpnPackage(owner.admin, null, false)
        }
        return state.copy(
            ownsAlwaysOn = state.active != null && state.ownsAlwaysOn,
            ownsRestriction = lock && state.ownsRestriction,
        )
    }
}

internal fun WireGuardState.claimFor(
    candidate: WireGuardState,
    alreadyManaged: Boolean,
    adminRestricted: Boolean,
): WireGuardState = copy(
    ownsAlwaysOn = ownsAlwaysOn || candidate.active != null && !alreadyManaged,
    ownsRestriction = ownsRestriction || candidate.activeTunnel?.locked == true && !adminRestricted,
)
