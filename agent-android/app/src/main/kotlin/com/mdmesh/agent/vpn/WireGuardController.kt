package com.mdmesh.agent.vpn

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.UserManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.di.AgentScope
import com.mdmesh.core.sync.PendingResults
import com.mdmesh.kiosk.LockTask
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import com.mdmesh.proto.WireGuardApply
import com.mdmesh.proto.WireGuardCommand
import com.mdmesh.proto.WireGuardResult
import com.mdmesh.proto.WireGuardTunnelStatus
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@Suppress("TooManyFunctions") // One mutex owns all access to the persisted state and the native backend.
internal class WireGuardController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val owner: DpmHandle,
    private val store: WireGuardStore,
    private val connectivity: WireGuardConnectivity,
    private val pendingResults: PendingResults,
    @AgentScope private val scope: CoroutineScope,
) {
    private val gate = Mutex()
    private val localChanges = MutableStateFlow(0)
    private val backend by lazy { GoBackend(context) }
    private val networks get() = context.getSystemService(ConnectivityManager::class.java)
    private val handles = mutableMapOf<String, Tunnel>()
    private val errors = mutableMapOf<String, String>()
    private val outcomes = LinkedHashMap<String, CommandResult>()
    private var lastRestore: Long? = null

    fun available(): Boolean =
        owner.users.isSystemUser && owner.users.isUserUnlocked &&
            owner.dpm.isDeviceOwnerApp(context.packageName) && connectivity.serverUrl() != null

    fun watch() {
        GoBackend.setAlwaysOnCallback { restoreSoon() }
        networks.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = restoreSoon()
        })
        if (!owner.users.isUserUnlocked) {
            ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                    context.unregisterReceiver(this)
                    restoreSoon()
                }
            }, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        restoreSoon()
    }

    private fun restoreSoon() {
        scope.launch(Dispatchers.IO) {
            delay(RESTORE_DELAY_MS)
            if (!available()) return@launch
            gate.withLock {
                try {
                    val saved = load()
                    val active = saved.activeTunnel
                    if (active == null) {
                        if (saved.ownsAlwaysOn || saved.ownsRestriction) store.save(systemPolicy(saved))
                        return@withLock
                    }
                    val tunnel = handle(active.id)
                    if (backend.getState(tunnel) == Tunnel.State.UP) return@withLock
                    val now = SystemClock.elapsedRealtime()
                    if (lastRestore?.let { now - it < RESTORE_RETRY_MS } == true) return@withLock
                    lastRestore = now
                    val config = parse(active.config)
                    preflight(config)
                    // This is the last profile that passed check-in. An unrelated server outage
                    // must not pull down this known configuration after a service restart.
                    startNative(saved, tunnel, config)
                    save(systemPolicy(saved))
                    errors.remove(active.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // An unavailable key or system policy must leave the saved configuration intact.
                }
            }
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
            if (saved.activeTunnel != null && backend.runningTunnelNames.isEmpty()) restoreSoon()
            reports(saved).takeIf { it.isNotEmpty() }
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
                    readLocal { state -> state.localProfiles { running(state, it) }.map { details(state, it) } }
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

    private fun details(state: WireGuardState, profile: LocalWireGuardProfile): LocalVpnDetails {
        val saved = state.tunnels.getValue(profile.id)
        val config = runCatching { parse(saved.config) }.getOrNull()
        return LocalVpnDetails(
            profile = profile,
            addresses = config?.`interface`?.addresses.orEmpty().map { it.toString() },
            endpoints = config?.peers.orEmpty().mapNotNull { it.endpoint.orElse(null)?.toString() },
            dns = config?.`interface`?.dnsServers.orEmpty().mapNotNull { it.hostAddress },
            traffic = if (profile.state == LocalWireGuardState.ON) traffic(handle(profile.id)) else null,
        )
    }

    suspend fun setLocalState(id: String, action: LocalWireGuardAction) = withContext(Dispatchers.IO) {
        gate.withLock {
            if (!available() || LockTask.locked(context)) throw VpnFailure("vpn_unavailable")
            val saved = load()
            // The console may have locked or removed the profile since it was drawn on the device.
            when (action) {
                LocalWireGuardAction.DISCONNECT -> stop(saved, id, remove = false)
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
            CommandResults.done(command, jsonResult(state))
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
                setLock(saved, id, it)
            }
            WireGuardCommand.SET_STATE -> setState(saved, id, payload)
            WireGuardCommand.REMOVE -> stop(saved, id, remove = true)
            else -> null
        }
        return change ?: throw VpnFailure("invalid_payload")
    }

    private suspend fun setState(saved: WireGuardState, id: String, payload: JsonObject): WireGuardState? {
        val timeout = (payload["rollbackTimeoutSec"] as? JsonPrimitive)?.intOrNull
            ?: WireGuardCommand.DEFAULT_ROLLBACK_TIMEOUT_SEC
        return when ((payload["state"] as? JsonPrimitive)?.content) {
            "down" -> stop(saved, id, remove = false)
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
        if (!validName || !hasRoom || requested.configContent.length > CONFIG_LIMIT) throw VpnFailure("invalid_payload")
        if (old != null && old.locked != requested.locked) {
            throw VpnFailure(if (old.locked) "tunnel_locked" else "invalid_payload")
        }
        val profile = SavedTunnel(id, requested.name, requested.configContent, requested.locked)
        val candidate = saved.copy(tunnels = saved.tunnels + (id to profile))
        val config = parse(profile.config)
        val start = requested.autoStart || requested.locked || saved.active == id
        val sameRunningConfig = old?.config == profile.config && running(saved, id)
        if (!start || sameRunningConfig) return save(candidate)
        saved.checkActivation(id)
        return activate(saved, candidate.copy(active = id), profile, config, requested.rollbackTimeoutSec)
    }

    private suspend fun up(saved: WireGuardState, id: String, timeout: Int): WireGuardState {
        val tunnel = saved.tunnels[id] ?: throw VpnFailure("tunnel_missing")
        if (running(saved, id)) return saved
        saved.checkActivation(id)
        return activate(saved, saved.copy(active = id), tunnel, parse(tunnel.config), timeout)
    }

    private fun running(saved: WireGuardState, id: String): Boolean =
        saved.active == id && backend.getState(handle(id)) == Tunnel.State.UP

    private suspend fun activate(
        saved: WireGuardState,
        candidate: WireGuardState,
        profile: SavedTunnel,
        config: Config,
        timeout: Int,
    ): WireGuardState {
        if (timeout !in MIN_ROLLBACK_SEC..MAX_ROLLBACK_SEC) throw VpnFailure("invalid_payload")
        val url = preflight(config)

        // Persist ownership before touching Android policy. After a kill, restore only the last confirmed profile.
        val journal = save(claimPolicy(saved, candidate))
        val tunnel = handle(profile.id)
        return withVpnRollback(rollback = { restorePrevious(saved, journal, tunnel) }) {
            startNative(journal, tunnel, config)
            val probeStarted = SystemClock.elapsedRealtime()
            if (!connectivity.checkIn(url, timeout)) throw VpnFailure("rollback_checkin_timeout")
            android.util.Log.d("WireGuardStatus", "Management probe passed in ${SystemClock.elapsedRealtime() - probeStarted} ms")
            save(systemPolicy(candidate.withPolicyFrom(journal)))
        }
    }

    private fun preflight(config: Config): okhttp3.HttpUrl {
        val url = connectivity.serverUrl() ?: throw VpnFailure("vpn_unavailable")
        connectivity.validateRoutes(url, config)
        connectivity.validateEndpoints(config)
        val configured = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        val otherAlwaysOn = configured != null && configured != context.packageName
        val otherActive = backend.runningTunnelNames.isEmpty() && networks.otherVpnActive()
        if (otherAlwaysOn || otherActive) throw VpnFailure("tunnel_conflict")
        return url
    }

    private fun startNative(state: WireGuardState, tunnel: Tunnel, config: Config) {
        ensureAlwaysOn(state)
        if (VpnService.prepare(context) != null) throw VpnFailure("vpn_permission_required")
        if (backend.setState(tunnel, Tunnel.State.UP, config) != Tunnel.State.UP) {
            throw VpnFailure("rollback_backend_error")
        }
    }

    private fun restorePrevious(saved: WireGuardState, journal: WireGuardState, changed: Tunnel) {
        val previous = saved.activeTunnel
        val previousState = saved.withPolicyFrom(journal)
        if (previous == null) backend.setState(changed, Tunnel.State.DOWN, null)
        else startNative(previousState, handle(previous.id), parse(previous.config))
        save(systemPolicy(previousState))
    }

    private suspend fun setLock(saved: WireGuardState, id: String, locked: Boolean): WireGuardState {
        val tunnel = saved.tunnels[id] ?: throw VpnFailure("tunnel_missing")
        if (locked && (saved.active != id || backend.getState(handle(id)) != Tunnel.State.UP)) {
            throw VpnFailure("tunnel_must_be_up")
        }
        val updated = saved.copy(tunnels = saved.tunnels + (id to tunnel.withLock(locked)))
        val journal = save(claimPolicy(saved, updated))
        return withVpnRollback(rollback = { save(systemPolicy(journal)) }) {
            save(systemPolicy(updated.withPolicyFrom(journal)))
        }
    }

    private suspend fun stop(saved: WireGuardState, id: String, remove: Boolean): WireGuardState {
        saved.checkStop(id)
        if (!remove && id !in saved.tunnels) throw VpnFailure("tunnel_missing")
        val updated = saved.copy(
            active = saved.active.takeUnless { it == id },
            tunnels = if (remove) saved.tunnels - id else saved.tunnels,
        )
        if (saved.active != id) return save(updated)
        val tunnel = handle(id)
        return withVpnRollback(rollback = { restorePrevious(saved, saved, tunnel) }) {
            backend.setState(tunnel, Tunnel.State.DOWN, null)
            save(systemPolicy(updated))
        }
    }

    private fun claimPolicy(saved: WireGuardState, candidate: WireGuardState): WireGuardState {
        val alreadyManaged = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        val adminRestricted = owner.dpm.getUserRestrictions(owner.admin).getBoolean(UserManager.DISALLOW_CONFIG_VPN)
        return saved.copy(
            ownsAlwaysOn = saved.ownsAlwaysOn || candidate.active != null && alreadyManaged == null,
            ownsRestriction = saved.ownsRestriction || candidate.activeTunnel?.locked == true && !adminRestricted,
        )
    }

    private fun ensureAlwaysOn(state: WireGuardState) {
        val current = owner.dpm.getAlwaysOnVpnPackage(owner.admin)
        if (current != null && current != context.packageName) throw VpnFailure("tunnel_conflict")
        if (current == null && state.ownsAlwaysOn) {
            owner.dpm.setAlwaysOnVpnPackage(owner.admin, context.packageName, false)
        }
    }

    private fun systemPolicy(state: WireGuardState): WireGuardState {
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

    private fun save(state: WireGuardState): WireGuardState = state.also {
        store.save(it)
        localChanges.update { revision -> revision + 1 }
    }

    private suspend fun load(): WireGuardState {
        val saved = store.load()
        val current = connectivity.enrollment() ?: throw VpnFailure("vpn_unavailable")
        if (saved.enrollment != null && saved.enrollment != current) throw VpnFailure("enrollment_changed")
        return saved.copy(enrollment = current)
    }

    private fun parse(config: String): Config = try {
        Config.parse(config.byteInputStream())
    } catch (_: Exception) {
        throw VpnFailure("invalid_config")
    }

    private fun handle(id: String): Tunnel = handles.getOrPut(id) {
        object : Tunnel {
            override fun getName() = "md" + id.replace("-", "").take(TUNNEL_NAME_SUFFIX_LIMIT)
            override fun onStateChange(newState: Tunnel.State) {
                localChanges.update { it + 1 }
                if (newState == Tunnel.State.DOWN) restoreSoon()
            }
        }
    }

    private fun failed(command: CommandEnvelope, error: String, saved: WireGuardState?): CommandResult =
        CommandResults.failed(command, jsonResult(saved ?: WireGuardState(), error))

    private fun jsonResult(state: WireGuardState, error: String? = null): String =
        ProtocolJson.json.encodeToString(WireGuardResult(reports(state), error))

    private fun reports(state: WireGuardState): List<WireGuardTunnelStatus> =
        state.tunnels.values.map { tunnel ->
            val config = runCatching { parse(tunnel.config) }.getOrNull()
            val name = handle(tunnel.id)
            val active = runCatching { backend.getState(name) == Tunnel.State.UP }.getOrDefault(false)
            val stats = if (active) traffic(name) else null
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

    private fun traffic(handle: Tunnel): WireGuardTraffic? = runCatching {
        val sample = backend.getStatistics(handle)
        val handshake = sample.peers().maxOfOrNull { sample.peer(it)?.latestHandshakeEpochMillis() ?: 0L }
            ?.takeIf { it > 0 }?.let(TimeUnit.MILLISECONDS::toSeconds)
        WireGuardTraffic(handshake, sample.totalRx(), sample.totalTx())
    }.getOrNull()

    private companion object {
        const val RESTORE_DELAY_MS = 1000L
        const val STATUS_SNAPSHOT_WAIT_MS = 1_000L
        const val LOCAL_STATS_INTERVAL_MS = 3_000L
        const val RESTORE_RETRY_MS = 15_000L
        const val RESULT_CACHE_LIMIT = 64
        const val NAME_LIMIT = 80
        const val CONFIG_LIMIT = 16_384
        const val TUNNEL_LIMIT = 24
        const val MIN_ROLLBACK_SEC = 5
        const val MAX_ROLLBACK_SEC = 120
        const val TUNNEL_NAME_SUFFIX_LIMIT = 13
        val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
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
