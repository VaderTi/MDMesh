package com.mdmesh.agent.vpn

import android.os.SystemClock
import com.wireguard.config.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** All calls run inside the controller's single gate, including the management probe and rollback. */
internal class WireGuardSession(
    private val backend: WireGuardBackend,
    private val policy: WireGuardPolicy,
    private val connectivity: WireGuardConnectivity,
    private val recovery: WireGuardRecovery,
    private val save: (WireGuardState) -> Unit,
) {
    /** A server outage must not roll back the last confirmed profile. */
    fun restore(saved: WireGuardState, active: SavedTunnel): Boolean = recovery.restoreIfNeeded(
        active.id,
        backend.isUp(active.id),
        start = {
            val config = parseWireGuardConfig(active.config)
            preflight(config)
            startNative(saved, active.id, config)
        },
        reconcile = { save(policy.reconcile(saved)) },
    )

    suspend fun activate(
        saved: WireGuardState,
        candidate: WireGuardState,
        profile: SavedTunnel,
        config: Config,
        timeout: Int,
    ): WireGuardState {
        if (timeout !in MIN_ROLLBACK_SEC..MAX_ROLLBACK_SEC) throw VpnFailure("invalid_payload")
        val url = preflight(config)

        // Persist ownership before touching Android policy. After a kill, restore only the last confirmed profile.
        val journal = policy.claim(saved, candidate).also(save)
        return withVpnRollback(rollback = { restorePrevious(saved, journal, profile.id) }) {
            startNative(journal, profile.id, config)
            val probeStarted = SystemClock.elapsedRealtime()
            if (!connectivity.checkIn(url, timeout)) throw VpnFailure("rollback_checkin_timeout")
            val elapsed = SystemClock.elapsedRealtime() - probeStarted
            android.util.Log.d("WireGuardStatus", "Management probe passed in $elapsed ms")
            policy.reconcile(candidate.withPolicyFrom(journal)).also(save).also { recovery.activated() }
        }
    }

    private fun preflight(config: Config): okhttp3.HttpUrl {
        val url = connectivity.serverUrl() ?: throw VpnFailure("vpn_unavailable")
        connectivity.validateRoutes(url, config)
        connectivity.validateEndpoints(config)
        policy.checkConflict(backend.idle())
        return url
    }

    private fun startNative(state: WireGuardState, id: String, config: Config) {
        policy.ensureAlwaysOn(state)
        backend.start(id, config)
    }

    private fun restorePrevious(saved: WireGuardState, journal: WireGuardState, changed: String) {
        val previous = saved.activeTunnel
        val previousState = saved.withPolicyFrom(journal)
        if (previous == null) backend.stop(changed)
        else startNative(previousState, previous.id, parseWireGuardConfig(previous.config))
        save(policy.reconcile(previousState))
    }

    suspend fun setLock(saved: WireGuardState, id: String, locked: Boolean): WireGuardState {
        val tunnel = saved.tunnels[id] ?: throw VpnFailure("tunnel_missing")
        if (locked && (saved.active != id || !backend.isUp(id))) {
            throw VpnFailure("tunnel_must_be_up")
        }
        val updated = saved.copy(tunnels = saved.tunnels + (id to tunnel.withLock(locked)))
        val journal = policy.claim(saved, updated).also(save)
        return withVpnRollback(rollback = { save(policy.reconcile(journal)) }) {
            policy.reconcile(updated.withPolicyFrom(journal)).also(save)
        }
    }

    suspend fun stop(saved: WireGuardState, id: String, remove: Boolean): WireGuardState {
        saved.checkStop(id)
        if (!remove && id !in saved.tunnels) throw VpnFailure("tunnel_missing")
        val updated = saved.copy(
            active = saved.active.takeUnless { it == id },
            tunnels = if (remove) saved.tunnels - id else saved.tunnels,
        )
        if (saved.active != id) return updated.also(save)
        return withVpnRollback(rollback = { restorePrevious(saved, saved, id) }) {
            backend.stop(id)
            policy.reconcile(updated).also(save).also { recovery.cancel() }
        }
    }

    private companion object {
        const val MIN_ROLLBACK_SEC = 5
        const val MAX_ROLLBACK_SEC = 120
    }
}

@Suppress("TooGenericExceptionCaught") // Both Android and the native backend can fail during the operation.
internal suspend fun <T> withVpnRollback(rollback: () -> Unit, activate: suspend () -> T): T {
    try {
        return activate()
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { runCatching(rollback) }
        throw cancelled
    } catch (failure: Exception) {
        val restored = withContext(NonCancellable) { runCatching(rollback).isSuccess }
        throw if (restored) failure as? VpnFailure ?: VpnFailure("rollback_backend_error")
        else VpnFailure("rollback_failed")
    }
}
