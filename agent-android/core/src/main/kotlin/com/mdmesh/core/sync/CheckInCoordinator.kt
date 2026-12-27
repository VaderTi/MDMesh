package com.mdmesh.core.sync

import com.mdmesh.core.capability.CapabilitySource
import com.mdmesh.core.command.CommandDispatcher
import com.mdmesh.core.config.AppPermissionsSection
import com.mdmesh.core.config.ConfigApplier
import com.mdmesh.core.di.IoDispatcher
import com.mdmesh.core.install.InstallIntegrityPolicy
import com.mdmesh.core.install.InstallQueue
import com.mdmesh.core.install.PendingInstalls
import com.mdmesh.core.net.CheckInConnection
import com.mdmesh.core.net.MdmApi
import com.mdmesh.core.state.DeviceStateSource
import com.mdmesh.core.store.AgentDiagnostics
import com.mdmesh.core.store.AgentPerformance
import com.mdmesh.core.store.AgentPerformance.Phase
import com.mdmesh.core.store.DeviceIdentity
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.core.telemetry.EventSink
import com.mdmesh.core.telemetry.TelemetrySource
import com.mdmesh.core.transport.TransportManager
import com.mdmesh.core.users.UserAppCommands
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.AgentCheckInResponse
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.EventType
import com.mdmesh.proto.PermissionOutcomes
import com.mdmesh.proto.TelemetryEventDto
import com.mdmesh.proto.WireGuardCommand
import androidx.annotation.VisibleForTesting
import com.mdmesh.policy.factoryreset.FactoryResetWipeHold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One full check-in cycle — the source of truth of the sync loop:
 *
 *  1. ensure the device is enrolled (server-issued id);
 *  2. drain the next batch of pending command acks and of buffered events, and POST them with the fresh capabilities
 *     (results and events beyond one batch, or that the server did not take, wait for the next check-in);
 *  3. dispatch each returned (capability-gated) command;
 *  4. buffer the new results. A Users or WireGuard command starts the next cycle immediately after the batch.
 *
 * [runOnce] is single-flight process-wide (singleton + mutex): the periodic worker, the one-shot
 * worker, the foreground service, the doze heartbeat and WebSocket wakes all race into it, and a
 * fresh device firing several concurrent enrolls burns its single-use token.
 *
 * Network/enroll failures bubble up so [CheckInWorker] applies WorkManager backoff; any
 * drained acks are restored to the buffer so they retry. Per-command failures never abort
 * the batch — they become `failed`/`unsupported`/`expired` results.
 */
@Singleton
@Suppress("LongParameterList") // A DI root: each parameter is one injected collaborator of the sync loop.
class CheckInCoordinator @Inject constructor(
    private val api: MdmApi,
    private val enrollment: EnrollmentManager,
    private val identity: DeviceIdentity,
    private val capabilitySource: CapabilitySource,
    private val dispatcher: CommandDispatcher,
    private val pending: PendingResults,
    private val stateSource: DeviceStateSource,
    private val telemetrySource: TelemetrySource,
    private val eventSink: EventSink,
    private val installIntegrity: InstallIntegrityPolicy,
    private val hardwareIdSource: HardwareIdSource = HardwareIdSource { null },
    private val syncStatus: SyncStatus = SyncStatus(),
    /**
     * Where the cycle runs: never the caller's thread. The foreground service calls [runOnce] from its main-thread
     * scope, and the kiosk HOME shares that thread, so an APK hash, an apps.scan/apps.icons or a multi-MB result
     * batch there would freeze it (and risk an ANR).
     */
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Each cycle first ends a wipe hold past its deadline. The heartbeat alarm checks in even in Doze, when the hold's
     * own check (WipeHoldExpiryWorker) may wait for a maintenance window; and the expiry's event goes out in this
     * check-in.
     */
    private val wipeHold: FactoryResetWipeHold = FactoryResetWipeHold(),
    /** The batch's app installs, each until it ends: the kiosk launcher waits for a pinned app that is among them. */
    private val pendingInstalls: PendingInstalls = PendingInstalls(),
    private val config: ConfigApplier? = null,
    private val diagnostics: AgentDiagnostics? = null,
    private val performance: AgentPerformance = AgentPerformance { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val localNetwork: LocalNetworkAccess? = null,
    private val transport: TransportManager? = null,
    private val telemetrySchedule: TelemetrySchedule = TelemetrySchedule({ null }),
) {

    @VisibleForTesting
    internal val mutex = Mutex()

    /** Events the next check-in may send. Only the cycle (under [mutex]) reads and writes it. */
    private var eventBatch = EventLog.OLD_SERVER_EVENTS
    // Guarded by mutex. Keep this through failure so the worker retry also takes the new path.
    private var freshConnectionNeeded = false

    // Hand-offs, all guarded by handOffLock. While a holder is open, a runOrHandOff() that finds the lock busy leaves
    // a request instead of waiting for the lock. Before the running cycle has sent its check-in, the request joins
    // that cycle ([current]); after, it waits for one more cycle ([handOff]). A request is served by a check-in made
    // after it that leaves nothing to report: if that cycle ran commands, it moves on to the next cycle, which
    // carries their results. Each request completes with whether it was served.
    private val handOffLock = Any()
    private var holderOpen = false
    private var currentSent = false
    private val current = mutableListOf<CompletableDeferred<Boolean>>()
    private val handOff = mutableListOf<CompletableDeferred<Boolean>>()

    enum class Trigger { REGULAR, FULL_SYNC, COMMAND, POWER, NETWORK }

    val reportsChanges: Boolean get() = telemetrySchedule.active

    // Guarded by mutex. Avoid waiting for a GPS fix both on a command wake and when returning its results.
    private var compact = false

    suspend fun runOnce(afterNetworkChange: Boolean = false, trigger: Trigger = Trigger.REGULAR) =
        withContext(ioDispatcher) {
            mutex.withLock {
                if ((trigger == Trigger.POWER || trigger == Trigger.NETWORK) && !reportsChanges) return@withLock
                if (afterNetworkChange || trigger == Trigger.NETWORK) freshConnectionNeeded = true
                if (trigger == Trigger.FULL_SYNC) telemetrySchedule.request()
                holderCycles(trigger)
            }
        }

    /** Foreground service only. Its timer can coincide with a wake, a worker or a heartbeat. */
    suspend fun runScheduledReport() = withContext(ioDispatcher) {
        val due = telemetrySchedule.waitUntilDue()
        mutex.withLock {
            if (telemetrySchedule.claim(due)) holderCycles()
        }
    }

    /**
     * A check-in without queueing behind one already running. Idle: runs the cycle itself ([CheckInOutcome.RAN]).
     * Busy: hands the request to the running holder and waits until a check-in has been made for it
     * ([CheckInOutcome.SERVED]): the running cycle if it hadn't sent its request yet, else one trailing cycle after
     * it. [CheckInOutcome.NOT_SERVED] when that holder failed, was cancelled or hit its cap first.
     *
     * For the heartbeat: a long cycle (an install holds it for minutes) must not hold its broadcast, yet the
     * install's result should reach the server right after it, under the heartbeat's wakelock.
     */
    suspend fun runOrHandOff(): CheckInOutcome = withContext(ioDispatcher) {
        var outcome: CheckInOutcome? = null
        while (outcome == null) {
            if (mutex.tryLock()) {
                try {
                    holderCycles()
                } finally {
                    mutex.unlock()
                }
                outcome = CheckInOutcome.RAN
                continue
            }
            val request = synchronized(handOffLock) {
                if (!holderOpen) {
                    null
                } else {
                    CompletableDeferred<Boolean>().also { if (currentSent) handOff += it else current += it }
                }
            }
            if (request != null) {
                outcome = if (request.await()) {
                    performance.count(AgentPerformance.Counter.COALESCED)
                    CheckInOutcome.SERVED
                } else CheckInOutcome.NOT_SERVED
            } else {
                // The holder is just opening or just letting go: nothing to hand off to yet, so look again shortly.
                delay(HAND_OFF_RETRY_MS)
            }
        }
        outcome
    }

    /**
     * Caller holds the lock. Users, VPN and waiting hand-offs share the same trailing check-in. Finish the
     * whole batch first: a check-in can claim new work and would interrupt an outstanding config.apply.
     * Bound both triggers together, even if every response delivers more commands.
     */
    private suspend fun holderCycles(trigger: Trigger = Trigger.REGULAR) {
        compact = trigger == Trigger.COMMAND || trigger == Trigger.POWER
        synchronized(handOffLock) {
            holderOpen = true
            currentSent = false
        }
        try {
            var priority = servedCycle(emptySet())
            var trailing = 0
            while (true) {
                val proceed = synchronized(handOffLock) {
                    when {
                        handOff.isEmpty() && priority.isEmpty() && !telemetrySchedule.requested -> false
                        trailing >= MAX_TRAILING_CYCLES -> false // let go: the finally releases them unserved
                        else -> {
                            current += handOff // the next cycle serves them, and anyone who asks before it sends
                            handOff.clear()
                            currentSent = false
                            true
                        }
                    }.also { if (!it) holderOpen = false }
                }
                if (!proceed) return
                trailing++
                priority = servedCycle(priority)
            }
        } finally {
            synchronized(handOffLock) {
                holderOpen = false
                (current + handOff).forEach { it.complete(false) }
                current.clear()
                handOff.clear()
            }
        }
    }

    /**
     * One cycle, then its joined requests: served if it ran no commands; moved on to the next cycle if it did (that
     * one reports their results); on a failure, served only if the request had gone out. Returns the result
     * IDs to send first in an immediate check-in.
     */
    private suspend fun servedCycle(priority: Set<String>): Set<String> {
        var made = false
        var ranCommands = false
        try {
            val response = cycle(priority)
            ranCommands = response.commands.isNotEmpty()
            made = true
            return immediateResults(response.commands, response.telemetryIntervalSupported)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            syncStatus.recordFailure(t)
            made = synchronized(handOffLock) { currentSent }
            throw t
        } finally {
            synchronized(handOffLock) {
                if (made && ranCommands) {
                    handOff.addAll(0, current)
                } else {
                    current.forEach { it.complete(made) }
                }
                current.clear()
            }
        }
    }

    companion object {
        /** Trailing cycles one holder runs before it lets go. */
        const val MAX_TRAILING_CYCLES = 3
        private const val PROGRESS_TIMEOUT_MS = 5_000L
        private const val HAND_OFF_RETRY_MS = 10L
    }

    // A normal check-in would abandon the in-flight configuration and claim more commands.
    // Keep the durable result for the next normal check-in, even when the server got this update.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun earlyReport(send: suspend () -> Boolean): Boolean = try {
        withTimeoutOrNull(PROGRESS_TIMEOUT_MS) { send() } == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false // Offline, server rollback or unreadable response. Continue installing the batch.
    }

    private suspend fun collectRequest(
        base: AgentCheckInRequest,
        permissions: PermissionOutcomes?,
    ): AgentCheckInRequest {
        // A report describes completed work. Do not mix this collection with the previous HTTP duration.
        val previous = performance.report()
        val started = System.nanoTime()
        val state = performance.measure(Phase.STATE) { runCatching { stateSource.snapshot() }.getOrNull() }
        currentCoroutineContext().ensureActive()
        val deferred = !freshConnectionNeeded && telemetrySchedule.defer(base, compact)
        val telemetry = if (deferred) null else performance.measure(Phase.TELEMETRY) {
            runCatching {
                if (freshConnectionNeeded) telemetrySource.snapshotAfterNetworkChange() else telemetrySource.snapshot()
            }.getOrNull()
        }
        currentCoroutineContext().ensureActive()
        val location = if (deferred && !compact) {
            runCatching { telemetrySource.locationOnly() }.getOrNull()
        } else null
        currentCoroutineContext().ensureActive()
        val hardwareId = if (deferred) null else runCatching { hardwareIdSource.get() }.getOrNull()
        timing("collect", started)
        return base.copy(
            state = state,
            permissionOutcomes = permissions?.takeIf { it.revision == state?.appliedConfigRevision },
            telemetry = telemetry?.copy(performance = previous),
            telemetryDeferred = deferred,
            location = location,
            hardwareId = hardwareId,
        )
    }

    private class Exchange(
        val authorization: String,
        val base: AgentCheckInRequest,
        val request: AgentCheckInRequest,
        val data: AgentCheckInResponse,
    )

    private suspend fun exchange(priority: Set<String>): Exchange {
        wipeHold.expireIfDue()
        localNetwork?.ensure()
        val deviceId = enrollment.ensureEnrolled()
        val authorization = "Bearer ${identity.secret().orEmpty()}"
        val matrix = capabilitySource.matrix(deviceId)
        val permissions = config?.permissionOutcomes()
        val base = AgentCheckInRequest(deviceId = deviceId, capabilities = matrix.capabilities)
        val request: AgentCheckInRequest
        val acks = pending.drain(priority)
        var bufferedEvents: List<TelemetryEventDto>? = null
        val data = try {
            bufferedEvents = eventSink.drain(eventBatch)
            request = collectRequest(base.copy(results = acks, events = bufferedEvents), permissions)
            currentCoroutineContext().ensureActive()
            // Heartbeats during collection share this request. Later ones need another cycle.
            synchronized(handOffLock) { currentSent = true }
            val http = System.nanoTime()
            val response = performance.measure(Phase.HTTP) {
                val connection = if (freshConnectionNeeded) CheckInConnection.FRESH else CheckInConnection.POOLED
                val socket = if (freshConnectionNeeded) null else transport?.exchange(authorization, request)
                socket ?: api.checkIn(authorization, request, connection = connection)
            }
            timing("checkIn", http)
            response.data?.takeIf { response.isOk }
                ?: throw CheckInException(response.message ?: "check-in rejected")
        } catch (t: Throwable) {
            pending.restore(acks)
            bufferedEvents?.let(eventSink::restore)
            throw t
        }
        return Exchange(authorization, base, request, data)
    }

    private suspend fun cycle(priority: Set<String>): AgentCheckInResponse {
        val start = System.nanoTime()
        val exchange = try {
            exchange(priority)
        } catch (t: Throwable) {
            if (t !is CancellationException) performance.failure(t)
            throw t
        }
        performance.success(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
        val request = exchange.request
        val data = exchange.data
        val acks = request.results
        val base = exchange.base
        val authorization = exchange.authorization
        freshConnectionNeeded = false
        pending.delivered(acks, data.resultsAccepted)
        diagnostics?.serverReceived(acks, data.resultsAccepted)
        request.telemetry?.let { bestEffort { telemetrySource.delivered(it) } }
        telemetrySchedule.accepted(request, data)
        if (request.location != null && data.telemetryIntervalSupported) {
            bestEffort { telemetrySource.locationReported() }
        }
        if (data.commands.any { it.type in IMMEDIATE_RESULT_COMMANDS }) telemetrySchedule.request()
        // The server answered: recorded now, not after the commands (an app.install can download for minutes).
        syncStatus.recordSuccess()
        eventSink.delivered(data.eventsAccepted)
        // A server that says how many events it took (protocol 1.12) takes up to the whole buffer; one that doesn't (an
        // older one, or after a rollback) keeps only the first 100.
        eventBatch = if (data.eventsAccepted != null) EventLog.CAP else EventLog.OLD_SERVER_EVENTS
        // Before this batch runs: its installs are judged by what this server guarantees.
        installIntegrity.update(data.installIntegrity)

        val batch = PreparedBatch(data, pending, transport)
        runCommands(batch.commands, persist = batch::save, early = { id ->
            if (data.userResults) pending.saved(id)?.let {
                val start = System.nanoTime()
                val ok = earlyReport { api.userResult(authorization, base.copy(results = listOf(it))).isOk }
                timing(if (ok) "resultResponse" else "resultFallback", start)
            }
        }) { progress ->
            if (data.configProgress) earlyReport {
                val request = base.copy(results = listOf(progress), state = stateSource.snapshot())
                api.sendConfigProgress(transport.takeIf { reportsChanges }, authorization, request)
            }
        }
        // A new document or an install may have superseded the report while the request was in flight.
        val report = request.permissionOutcomes
        if (report != null && data.permissionOutcomesAccepted != false) config?.acknowledgePermissions(report)
        telemetrySchedule.schedule()
        return data
    }

    private suspend fun runCommands(
        commands: List<CommandEnvelope>,
        persist: (CommandResult) -> Unit,
        early: suspend (String) -> Unit,
        report: suspend (CommandResult) -> Unit,
    ) = coroutineScope {
        val queue = InstallQueue(this)
        // Every app the batch installs is on its way until its own install ends; the kiosk waits on its splash for one.
        val lastInstall = buildMap {
            commands.forEachIndexed { index, command -> command.installPackage()?.let { put(it, index) } }
        }
        val packages = lastInstall.keys
        pendingInstalls.add(packages)
        var waiting: CommandEnvelope? = null
        try {
            commands.forEachIndexed { i, command ->
                val start = System.nanoTime()
                diagnostics?.received(command)
                val result = queue.step { dispatcher.dispatch(command, commands.getOrNull(i + 1), queue) }
                // Saved one by one: a later command can end the process (an agent self-update does), and the results
                // before it must still reach the server.
                persist(result)
                diagnostics?.completed(result)
                // Record each command outcome as a timeline event (flushed next cycle).
                eventSink.record(EventType.COMMAND_RESULT, "${result.commandId}:${result.status}")
                if (command.type in USER_COMMANDS) {
                    timing("execute-${command.commandId}", start)
                    early(command.commandId)
                }
                if (command.type == DeviceAction.CONFIG_APPLY) {
                    waiting = command.takeIf { result.waitsForInstall() }
                }
                val installing = command.installPackage() ?: return@forEachIndexed
                // The kiosk stops waiting after the last install of this package, successful or not.
                val last = lastInstall[installing] == i
                if (last) pendingInstalls.remove(listOf(installing))
                if (!last && result.status != CommandStatus.DONE) return@forEachIndexed
                val config = waiting ?: return@forEachIndexed
                val updated = dispatcher.rerun(config, installing) ?: return@forEachIndexed
                // Persist before the next install can replace the agent or block for minutes.
                pending.addNow(updated)
                diagnostics?.completed(updated)
                if (!updated.waitsForInstall()) waiting = null
                report(if (waiting == null) updated else updated.copy(status = CommandStatus.ACCEPTED))
            }
            // A malformed or skipped install may have left a rule unresolved.
            waiting?.let { dispatcher.rerun(it) }?.let {
                pending.addNow(it)
                diagnostics?.completed(it)
            }
        } finally {
            pendingInstalls.remove(packages)
            queue.discard()
        }
    }
}

/** What [CheckInCoordinator.runOrHandOff] did with a request. */
enum class CheckInOutcome {
    /** No check-in was running: it ran one itself. */
    RAN,
    /** It handed the request to the running cycle, which checked in for it. */
    SERVED,
    /** It handed the request over, but no check-in ran for it (that cycle failed, was cancelled or hit its cap). */
    NOT_SERVED,
}

/** A recovered delivery may have a durable result behind the current request's size limit. */
private class PreparedBatch(
    data: AgentCheckInResponse,
    private val pending: PendingResults,
    transport: TransportManager?,
) {
    val commands = data.commands.distinctBy { it.commandId }.filterNot { pending.saved(it.commandId) != null }
    private val marked = if (data.socketDelivery) {
        pending.registerSocket(commands).also { transport?.receipt(data) }
    } else emptySet()

    fun save(result: CommandResult) {
        if (result.commandId in marked) pending.addNow(result) else pending.add(listOf(result))
    }
}

/** Progress during an install must not enter reconciliation or claim another command. */
private suspend fun MdmApi.sendConfigProgress(
    transport: TransportManager?,
    authorization: String,
    request: AgentCheckInRequest,
): Boolean = transport?.exchange(authorization, request, progress = true)?.isOk
    ?: configProgress(authorization, request).isOk

private fun CommandResult.waitsForInstall() = detail.orEmpty().contains(AppPermissionsSection.INSTALL_PENDING)

/** Unreadable install payloads do not keep the kiosk waiting. */
internal fun CommandEnvelope.installPackage(): String? =
    if (type == APP_INSTALL) (payload?.get("packageName") as? JsonPrimitive)?.contentOrNull else null

private val USER_COMMANDS = UserAppCommands.TYPES + setOf(DeviceAction.USERS_CREATE, DeviceAction.USERS_REMOVE)
private val IMMEDIATE_RESULT_COMMANDS = USER_COMMANDS + WireGuardCommand.types

private fun immediateResults(commands: List<CommandEnvelope>, reportBatch: Boolean): Set<String> {
    if (!reportBatch && commands.none { it.type in IMMEDIATE_RESULT_COMMANDS }) return emptySet()
    // Never displace this batch's config.apply behind a backlog: the server could mark it interrupted.
    return commands.filter {
        reportBatch || it.type in IMMEDIATE_RESULT_COMMANDS || it.type == DeviceAction.CONFIG_APPLY
    }.mapTo(mutableSetOf()) { it.commandId }
}

private fun timing(phase: String, start: Long) {
    val ms = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    bestEffort { android.util.Log.d("UsersLatency", "phase=$phase elapsedMs=$ms") }
}

private const val APP_INSTALL = "app.install"

/** A check-in was rejected by the server. Lets the worker retry with backoff. */
class CheckInException(message: String) : Exception(message)
