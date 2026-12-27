package com.mdmesh.agent.vpn

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.di.AgentScope
import com.mdmesh.core.store.AgentPerformance
import com.mdmesh.core.sync.PendingResults
import com.mdmesh.kiosk.LockTask
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import com.mdmesh.proto.WireGuardApply
import com.mdmesh.proto.WireGuardCommand
import com.mdmesh.proto.WireGuardTunnelStatus
import com.wireguard.android.backend.Tunnel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@Suppress("TooManyFunctions", "LongParameterList") // One DI root owns the backend and its serialized state.
internal class WireGuardController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val owner: DpmHandle,
    private val store: WireGuardStore,
    private val connectivity: WireGuardConnectivity,
    private val pendingResults: PendingResults,
    private val performance: AgentPerformance,
    @AgentScope private val scope: CoroutineScope,
) {
    private val gate = Mutex()
    private val localChanges = MutableStateFlow(0)
    private val networks get() = context.getSystemService(ConnectivityManager::class.java)
    private val errors = mutableMapOf<String, String>()
    private val outcomes = LinkedHashMap<String, CommandResult>()
    private val recovery = WireGuardRecovery(
        scope + Dispatchers.IO,
        SystemClock::elapsedRealtime,
        onChange = { localChanges.update { it + 1 } },
        restore = ::restore,
    )

    private val backend = WireGuardBackend(context) { state ->
        localChanges.update { it + 1 }
        if (state == Tunnel.State.DOWN) recovery.request()
    }
    private val policy = WireGuardPolicy(context, owner)
    private val session = WireGuardSession(backend, policy, connectivity, recovery, ::save)
    private val status = WireGuardStatusCollector(backend::isUp, backend::traffic, recovery::snapshot, errors)

    fun available(): Boolean =
        owner.users.isSystemUser && owner.users.isUserUnlocked &&
            owner.dpm.isDeviceOwnerApp(context.packageName) && connectivity.serverUrl() != null

    fun watch() {
        backend.watchAlwaysOn(recovery::request)
        networks.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = recovery.request()
        })
        if (!owner.users.isUserUnlocked) {
            ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                    context.unregisterReceiver(this)
                    recovery.request()
                }
            }, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        recovery.request()
    }

    /** Always re-read the desired state under the same lock as disconnect, remove and activation. */
    @Suppress("TooGenericExceptionCaught") // Never log a backend exception: it may contain a private configuration.
    private suspend fun restore(): RestoreResult = gate.withLock {
        var activeId: String? = null
        try {
            if (!available()) return@withLock RestoreResult.Idle
            val saved = load()
            val active = saved.activeTunnel
            if (active == null) {
                if (saved.ownsAlwaysOn || saved.ownsRestriction) store.save(policy.reconcile(saved))
                return@withLock RestoreResult.Idle
            }
            activeId = active.id
            if (!session.restore(saved, active)) return@withLock RestoreResult.Idle
            errors.remove(active.id)
            performance.count(AgentPerformance.Counter.VPN_RESTORE)
            RestoreResult.Restored(active.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = restoreFailureCode(e)
            activeId?.let { errors[it] = code }
            android.util.Log.w("WireGuardStatus", "Recovery failed: $code")
            if (code == "enrollment_changed") RestoreResult.Idle else RestoreResult.Retry(activeId, code)
        }
    }

    suspend fun snapshot(waitForState: Boolean = false): List<WireGuardTunnelStatus>? = withContext(Dispatchers.IO) {
        if (!available()) return@withContext null
        if (waitForState) {
            // A local status report must survive contention from the agent UI or a network callback.
            return@withContext withTimeoutOrNull(STATUS_SNAPSHOT_WAIT_MS) { gate.withLock { collectStatus() } }
        }
        if (!gate.tryLock()) return@withContext null
        try {
            collectStatus()
        } finally {
            gate.unlock()
        }
    }

    private suspend fun collectStatus(): List<WireGuardTunnelStatus>? =
        try {
            val saved = load()
            if (saved.activeTunnel != null && backend.idle()) recovery.request()
            status.reports(saved).takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    val localProfiles = localChanges.map {
        withContext(Dispatchers.IO) {
            gate.withLock {
                if (!available()) return@withLock emptyList()
                readLocal { it.localProfiles { id -> running(it, id) } }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val localDetails = localChanges.transformLatest {
        do {
            val profiles = withContext(Dispatchers.IO) {
                if (!available()) return@withContext emptyList()
                if (!gate.tryLock()) return@withContext null
                try {
                    readLocal { state ->
                        state.localProfiles { running(state, it) }.map { status.details(state, it) }
                    }
                } finally {
                    gate.unlock()
                }
            }
            if (profiles != null) {
                emit(profiles)
                if (profiles.none { it.profile.state == LocalWireGuardState.ON }) break
            }
            delay(LOCAL_STATS_INTERVAL_MS)
        } while (true)
    }

    private suspend fun <T> readLocal(read: (WireGuardState) -> List<T>): List<T> =
        runCatching { read(load()) }.getOrElse {
            if (it is CancellationException) throw it
            emptyList()
        }

    suspend fun setLocalState(id: String, action: LocalWireGuardAction) = withContext(Dispatchers.IO) {
        gate.withLock {
            if (!available() || LockTask.locked(context)) throw VpnFailure("vpn_unavailable")
            val saved = load()
            // The console may have locked or removed the profile since it was drawn on the device.
            when (action) {
                LocalWireGuardAction.DISCONNECT -> session.stop(saved, id, remove = false)
                LocalWireGuardAction.CONNECT -> {
                    saved.checkStop(id)
                    up(saved, id, WireGuardCommand.DEFAULT_ROLLBACK_TIMEOUT_SEC)
                }
            }
            errors.remove(id)
        }
        Unit
    }

    fun handler(commandType: String): CommandHandler = object : CommandHandler {
        override val type = commandType
        override val persistsResult = true
        override suspend fun handle(command: CommandEnvelope): CommandResult = respond(command)
    }

    private suspend fun respond(command: CommandEnvelope): CommandResult = withContext(Dispatchers.IO) {
        if (!available()) return@withContext CommandResults.unsupported(command, "vpn_unavailable")
        gate.withLock {
            outcomes[command.commandId]?.let { return@withLock it }
            pendingResults.saved(command.commandId)?.let { return@withLock it }
            val outcome = execute(command)
            pendingResults.addNow(outcome)
            if (outcomes.size >= RESULT_CACHE_LIMIT) outcomes.remove(outcomes.keys.first())
            outcomes[command.commandId] = outcome
            outcome
        }
    }

    @Suppress("TooGenericExceptionCaught") // Android policy, Keystore and JNI failures must not leak input values.
    private suspend fun execute(command: CommandEnvelope): CommandResult {
        var saved: WireGuardState? = null
        val payload = command.payload
        val id = (payload?.get("tunnelId") as? JsonPrimitive)?.content
        return try {
            val before = load()
            saved = before
            val state = if (command.type == WireGuardCommand.STATUS) before
            else change(command.type, before, id, payload)
            if (command.type != WireGuardCommand.STATUS && id != null) errors.remove(id)
            CommandResults.done(command, status.jsonResult(state))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = (e as? VpnFailure)?.code ?: if (saved == null) "storage_unavailable" else "vpn_unavailable"
            if (id != null && code.startsWith("rollback_")) errors[id] = code
            failed(command, code, saved)
        }
    }

    private suspend fun change(
        type: String,
        saved: WireGuardState,
        id: String?,
        payload: JsonObject?,
    ): WireGuardState {
        if (payload == null || id == null || !ID.matches(id)) throw VpnFailure("invalid_payload")
        val change = when (type) {
            WireGuardCommand.APPLY -> apply(saved, decodeApply(payload))
            WireGuardCommand.SET_LOCK -> (payload["locked"] as? JsonPrimitive)?.booleanOrNull?.let {
                session.setLock(saved, id, it)
            }
            WireGuardCommand.SET_STATE -> setState(saved, id, payload)
            WireGuardCommand.REMOVE -> session.stop(saved, id, remove = true)
            else -> null
        }
        return change ?: throw VpnFailure("invalid_payload")
    }

    private suspend fun setState(saved: WireGuardState, id: String, payload: JsonObject): WireGuardState? {
        val timeout = (payload["rollbackTimeoutSec"] as? JsonPrimitive)?.intOrNull
            ?: WireGuardCommand.DEFAULT_ROLLBACK_TIMEOUT_SEC
        return when ((payload["state"] as? JsonPrimitive)?.content) {
            "down" -> session.stop(saved, id, remove = false)
            "up" -> up(saved, id, timeout)
            else -> null
        }
    }

    private fun decodeApply(payload: JsonObject): WireGuardApply = try {
        ProtocolJson.json.decodeFromJsonElement<WireGuardApply>(payload)
    } catch (_: SerializationException) {
        throw VpnFailure("invalid_payload")
    }

    private suspend fun apply(saved: WireGuardState, requested: WireGuardApply): WireGuardState {
        val id = requested.tunnelId
        val old = saved.tunnels[id]
        val validName = requested.name.isNotBlank() && requested.name.length <= NAME_LIMIT
        val hasRoom = old != null || saved.tunnels.size < TUNNEL_LIMIT
        if (!validName || !hasRoom || requested.configContent.length > CONFIG_LIMIT) {
            throw VpnFailure("invalid_payload")
        }
        if (old != null && old.locked != requested.locked) {
            throw VpnFailure(if (old.locked) "tunnel_locked" else "invalid_payload")
        }
        val profile = SavedTunnel(id, requested.name, requested.configContent, requested.locked)
        val candidate = saved.copy(tunnels = saved.tunnels + (id to profile))
        val config = parseWireGuardConfig(profile.config)
        val start = requested.autoStart || requested.locked || saved.active == id
        val sameRunningConfig = old?.config == profile.config && running(saved, id)
        if (!start || sameRunningConfig) return candidate.also(::save)
        saved.checkActivation(id)
        return session.activate(saved, candidate.copy(active = id), profile, config, requested.rollbackTimeoutSec)
    }

    private suspend fun up(saved: WireGuardState, id: String, timeout: Int): WireGuardState {
        val tunnel = saved.tunnels[id] ?: throw VpnFailure("tunnel_missing")
        if (running(saved, id)) return saved
        saved.checkActivation(id)
        return session.activate(saved, saved.copy(active = id), tunnel, parseWireGuardConfig(tunnel.config), timeout)
    }

    private fun running(saved: WireGuardState, id: String): Boolean =
        saved.active == id && backend.isUp(id)

    private fun save(state: WireGuardState) {
        store.save(state)
        localChanges.update { revision -> revision + 1 }
    }

    private suspend fun load(): WireGuardState {
        val saved = store.load()
        val current = connectivity.enrollment() ?: throw VpnFailure("vpn_unavailable")
        if (saved.enrollment != null && saved.enrollment != current) throw VpnFailure("enrollment_changed")
        return saved.copy(enrollment = current)
    }

    private fun failed(command: CommandEnvelope, error: String, saved: WireGuardState?): CommandResult =
        CommandResults.failed(command, status.jsonResult(saved ?: WireGuardState(), error))

    private companion object {
        const val STATUS_SNAPSHOT_WAIT_MS = 1_000L
        const val LOCAL_STATS_INTERVAL_MS = 3_000L
        const val RESULT_CACHE_LIMIT = 64
        const val NAME_LIMIT = 80
        const val CONFIG_LIMIT = 16_384
        const val TUNNEL_LIMIT = 24
        val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
