package com.mdmesh.core.store

import android.content.Context
import android.util.AtomicFile
import com.mdmesh.core.config.AppPermissionsSection
import com.mdmesh.core.location.LocationModeStore
import com.mdmesh.core.power.PowerModeStore
import com.mdmesh.core.state.DeviceStateCollector
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigApplyResult
import com.mdmesh.proto.ConfigOutcome
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.lang.System.currentTimeMillis
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

data class DiagnosticsSnapshot(
    val delivered: DiagnosticConfiguration?,
    val applied: DiagnosticConfiguration?,
    val observed: Map<String, String>,
    val operations: List<DiagnosticOperation>,
    val reportedStale: Boolean,
    val performance: PerformanceSnapshot? = null,
)

data class DiagnosticConfiguration(
    val configurationId: Int?,
    val revision: String,
    val settings: Map<String, String>,
    val atMillis: Long?,
)

@Serializable
data class DiagnosticOperation(
    val atMillis: Long,
    val commandId: String? = null,
    val kind: String = "command",
    val type: String? = null,
    val revision: String? = null,
    val userSerial: Long? = null,
    val status: String,
    val outcomes: Map<String, String> = emptyMap(),
    val receivedAtMillis: Long? = null,
    val serverReceived: Boolean = false,
    internal val completedAtMillis: Long? = null,
)

/** Private best-effort history. The delivery queue, configuration store and command dispatcher remain authoritative. */
@Singleton
class AgentDiagnostics @Inject constructor(
    @ApplicationContext private val context: Context,
    private val configuration: ConfigStateStore,
    private val location: LocationModeStore,
    private val power: PowerModeStore,
    private val performance: PerformanceReport,
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "agent-diagnostics.json"))
    private val diskLock = Any()
    private val journal = lazy { DiagnosticHistory(read()) }
    private val changes = Channel<Unit>(Channel.CONFLATED)

    init {
        CoroutineScope(Dispatchers.IO).launch {
            changes.consumeEach { flush() }
        }
    }

    fun snapshot(): DiagnosticsSnapshot {
        val state = journal.value.state()
        val delivered = configuration.delivered ?: configuration.load()
        val applied = configuration.load()
        return DiagnosticsSnapshot(
            delivered = delivered?.takeIf { !state.newEnrollment || it.revision == state.deliveredRevision }
                ?.diagnostic(state.deliveredAt.takeIf { delivered.revision == state.deliveredRevision }),
            applied = applied?.takeIf { !state.newEnrollment || it.revision == state.appliedRevision }
                ?.diagnostic(state.appliedAt.takeIf { applied.revision == state.appliedRevision }),
            observed = buildMap {
                put("location", location.get())
                put("connectivity", power.get())
                DeviceStateCollector.locationServicesEnabled(context)?.let {
                    put("locationServices", if (it) "enabled" else "disabled")
                }
            },
            operations = state.operations,
            reportedStale = configuration.reportedRevision() == ConfigStateStore.STALE_REVISION,
            performance = performance.read(context.cacheDir),
        )
    }

    internal fun received(command: CommandEnvelope) = update { received(command, currentTimeMillis()) }

    internal fun completed(result: CommandResult) = update { completed(result, currentTimeMillis()) }

    internal fun serverReceived(results: List<CommandResult>, accepted: Int?) {
        if (accepted != null && accepted > 0) update { serverReceived(results.take(accepted)) }
    }

    internal fun delivered(doc: ConfigApplyPayload) = update { delivered(doc.revision, currentTimeMillis()) }

    internal fun configurationResult(commandId: String?, result: ConfigApplyResult, source: String? = null) =
        update {
            val saved = configuration.revision() == result.revision
            configResult(commandId, result, source, saved, currentTimeMillis())
        }

    internal suspend fun resetForEnrollment() = withContext(Dispatchers.IO) {
        performance.reset()
        journal.value.reset()
        flush(clearFirst = true)
    }

    private inline fun update(block: DiagnosticHistory.() -> Unit) {
        bestEffort {
            journal.value.block()
            changes.trySend(Unit)
        }
    }

    private fun read(): DiagnosticState = runCatching {
        file.openRead().use {
            if (it.channel.size() > MAX_FILE_BYTES) return@use DiagnosticState()
            val bytes = it.readBytes()
            ProtocolJson.json.decodeFromString(DiagnosticState.serializer(), bytes.decodeToString())
        }
    }.getOrNull() ?: DiagnosticState()

    private fun flush(clearFirst: Boolean = false) {
        synchronized(diskLock) {
            bestEffort {
                if (clearFirst) file.delete()
                val bytes = ProtocolJson.json.encodeToString(DiagnosticState.serializer(), journal.value.state())
                    .encodeToByteArray()
                if (bytes.size <= MAX_FILE_BYTES) {
                    val stream = file.startWrite()
                    try {
                        stream.write(bytes)
                        file.finishWrite(stream)
                    } catch (failure: IOException) {
                        file.failWrite(stream)
                        throw failure
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 512 * 1024
    }
}

@Serializable
internal data class DiagnosticState(
    val operations: List<DiagnosticOperation> = emptyList(),
    val newEnrollment: Boolean = false,
    val deliveredRevision: String? = null,
    val deliveredAt: Long? = null,
    val appliedRevision: String? = null,
    val appliedAt: Long? = null,
)

/** Only this class builds persisted entries, and all values coming from the wire are reduced here. */
internal class DiagnosticHistory(initial: DiagnosticState = DiagnosticState()) {
    @Volatile private var current = initial

    fun state(): DiagnosticState = current

    @Synchronized fun reset() { current = DiagnosticState(newEnrollment = true) }

    @Synchronized fun received(command: CommandEnvelope, at: Long) {
        val id = command.commandId.diagnosticId()
        if (id != null && current.operations.any { it.commandId == id }) return
        val userSerial = if (command.type in USER_SCOPED) command.field("serialNumber")?.longOrNull
            ?.takeIf { it >= 0 } else null
        add(DiagnosticOperation(at, id, type = command.type.takeIf(KNOWN_COMMANDS::contains) ?: "other",
            revision = command.field("revision")?.contentOrNull?.diagnosticRevision()
                ?.takeIf { command.type == DeviceAction.CONFIG_APPLY },
            userSerial = userSerial, status = "received", receivedAtMillis = at,
            outcomes = command.requestedSetting()))
    }

    @Synchronized fun completed(result: CommandResult, at: Long) {
        edit(result.commandId) { entry ->
            if (entry.completedAtMillis != null && result.detail == "duplicate ignored") return@edit entry
            val status = when {
                entry.type == "policy.apply" && result.detail?.startsWith("deferred:") == true -> "deferred"
                else -> result.status.name.lowercase()
            }
            entry.copy(atMillis = at, status = status, completedAtMillis = result.completedTime(),
                serverReceived = false)
        }
    }

    @Synchronized fun serverReceived(results: List<CommandResult>) {
        val timestamps = results.associate { it.commandId to it.completedTime() }
        current = current.copy(operations = current.operations.map {
            if (it.completedAtMillis != null && timestamps[it.commandId] == it.completedAtMillis)
                it.copy(serverReceived = true) else it
        })
    }

    @Synchronized fun delivered(revision: String, at: Long) {
        current = current.copy(deliveredRevision = revision.diagnosticRevision(), deliveredAt = at)
    }

    @Synchronized fun configResult(
        commandId: String?,
        result: ConfigApplyResult,
        source: String?,
        saved: Boolean,
        at: Long,
    ) {
        val revision = result.revision.diagnosticRevision()
        if (source != null && current.newEnrollment && revision != current.deliveredRevision) return
        val outcomes = safeOutcomes(result.outcomes)
        val savedNewState = source == null || (source == "afterInstall" && revision != current.appliedRevision)
        if (saved && revision != null && savedNewState) {
            current = current.copy(appliedRevision = revision, appliedAt = at)
        }
        if (source != null) {
            val status = when {
                result.outcomes.values.any(ConfigOutcome::isFailed) -> "failed"
                AppPermissionsSection.INSTALL_PENDING in result.outcomes.values -> "waitingForInstall"
                else -> "done"
            }
            add(DiagnosticOperation(at, kind = source, revision = revision, status = status, outcomes = outcomes))
        } else if (commandId != null) {
            edit(commandId) { it.copy(outcomes = outcomes) }
        }
    }

    private fun add(entry: DiagnosticOperation) {
        current = current.copy(operations = (listOf(entry) + current.operations).take(LIMIT))
    }

    private inline fun edit(id: String, map: (DiagnosticOperation) -> DiagnosticOperation) {
        current = current.copy(operations = current.operations.map {
            if (it.commandId == id) map(it) else it
        })
    }

    companion object { const val LIMIT = 100 }
}

private val USER_SCOPED = setOf(DeviceAction.USERS_REMOVE, DeviceAction.USER_INSTALL_EXISTING,
    DeviceAction.USER_INSTALL, DeviceAction.USER_UNINSTALL, DeviceAction.USER_PERMISSION_INVENTORY,
    DeviceAction.USER_PERMISSIONS_SCAN, DeviceAction.USER_PERMISSIONS_SET)
private val KNOWN_COMMANDS = USER_SCOPED + setOf(DeviceAction.USERS_CREATE, DeviceAction.CONFIG_APPLY,
    DeviceAction.LOCK, DeviceAction.REBOOT, DeviceAction.LOCKSCREEN_MESSAGE, DeviceAction.ALERT, DeviceAction.RING,
    DeviceAction.RING_STOP, DeviceAction.PASSCODE_RESET, DeviceAction.WIPE, DeviceAction.POWER_MODE,
    DeviceAction.LOCATION_MODE, DeviceAction.KIOSK_CLEAR_PIN_LOCKOUT, "kiosk.enter", "kiosk.exit", "policy.apply",
    "app.install", "app.uninstall", "apps.scan", "apps.icons", "apps.permissions", "config.sync")
private val CONFIG_KEYS = KNOWN_POLICIES.map { "policies.$it" }.toSet() +
    setOf("kiosk", "kiosk.guard", "location", "connectivity", "appAccess")
private val UUID = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")

private fun String.diagnosticId(): String? {
    val number = toIntOrNull()
    return takeIf { UUID.matches(it) || (number != null && number > 0 && number.toString() == it) }
}
private fun CommandEnvelope.field(key: String): JsonPrimitive? = payload?.get(key) as? JsonPrimitive
private fun CommandResult.completedTime(): Long? = runCatching { Instant.parse(completedAt).toEpochMilli() }.getOrNull()

private fun CommandEnvelope.requestedSetting(): Map<String, String> = when (type) {
    "policy.apply" -> {
        val key = field("policy")?.contentOrNull?.takeIf(KNOWN_POLICIES::contains)
        val value = field("value")?.booleanOrNull
        if (key != null && value != null) mapOf("policies.$key" to value.policyValue()) else emptyMap()
    }
    DeviceAction.LOCATION_MODE -> field("mode")?.contentOrNull?.diagnosticLocation()?.let {
        mapOf("location" to it)
    }.orEmpty()
    DeviceAction.POWER_MODE -> field("mode")?.contentOrNull?.diagnosticConnectivity()?.let {
        mapOf("connectivity" to it)
    }.orEmpty()
    else -> emptyMap()
}

private fun outcomeCode(value: String): String = when {
    value == ConfigOutcome.APPLIED -> "applied"
    value == ConfigOutcome.UNSUPPORTED -> "unsupported"
    value == AppPermissionsSection.INSTALL_PENDING -> "waitingForInstall"
    value == AppPermissionsSection.ABSENT -> "appAbsent"
    value == "not-requested" -> "notRequested"
    value.startsWith("failed") -> "failed"
    value.startsWith("deferred") -> "deferred"
    else -> "other"
}

private fun safeOutcomes(values: Map<String, String>): Map<String, String> = buildMap {
    val counts = mutableMapOf<String, Int>()
    for ((key, value) in values) {
        val code = outcomeCode(value)
        val group = when {
            key in CONFIG_KEYS -> { put(key, code); continue }
            key == "appPermissions" || key.startsWith("appPermissions.") -> "apps.permissions"
            key.startsWith("appUninstall.") -> "appUninstall"
            else -> "other"
        }
        val countKey = "$group.$code"
        counts[countKey] = (counts[countKey] ?: 0) + 1
    }
    for ((key, count) in counts) put(key, count.toString())
}
