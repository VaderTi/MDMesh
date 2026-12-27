package com.mdmesh.core.sync

import android.content.Context
import android.util.Log
import com.mdmesh.core.command.CommandResults
import com.mdmesh.devicepolicy.commitChanges
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Buffer of command results awaiting delivery. Results are posted on the *next* check-in (the request carries acks
 * for the previous batch).
 *
 * Persisted, because the server never re-sends a delivered command: a result lost with the process (killed, OEM
 * task killer, reboot) leaves that command "delivered" until it expires, and the console never learns how it ended.
 * Drained results stay persisted until [delivered] confirms the check-in that carried them succeeded, so a process
 * death mid-check-in re-sends them too (the server tolerates a repeated ack).
 */
@Singleton
class PendingResults(private val backup: Backup = Backup.None) {

    /** Each write replaces the whole backup. A newer snapshot can supersede an unstarted one. */
    interface Backup {
        fun read(): String?
        fun write(raw: String?)
        fun writeSnapshot(encode: () -> String?) = write(encode())
        /** The receipt must not precede the durable write. Test backups are synchronous. */
        fun commit(raw: String): Boolean {
            write(raw)
            flush()
            return read() == raw
        }
        /** Returns once every earlier [write] is on disk. */
        fun flush() = Unit

        object None : Backup {
            override fun read(): String? = null
            override fun write(raw: String?) = Unit
            override fun writeSnapshot(encode: () -> String?) = Unit
        }
    }

    /**
     * SharedPreferences: one small value, read once. Each write is committed to disk on one background thread, in
     * order, rather than blocking the caller (a check-in, or a command handler adding its result).
     */
    internal class PrefsBackup(
        private val context: Context,
        private val writer: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pending-results").apply { isDaemon = true }
        },
    ) : Backup {
        private val prefs by lazy { context.getSharedPreferences("mdm_pending_results", Context.MODE_PRIVATE) }
        override fun read(): String? = prefs.getString(KEY, null)
        private var queued: (() -> String?)? = null

        override fun write(raw: String?) = writeSnapshot { raw }

        override fun commit(raw: String): Boolean {
            // PendingResults holds its lock, so no newer snapshot can be queued between the barrier and commit.
            flush()
            return prefs.commitChanges { putString(KEY, raw) }
        }

        // At most one snapshot is encoding/committing and one waits. Schedule under the same lock as
        // replacement so a flush barrier always follows the task that owns the caller's snapshot.
        @Synchronized
        override fun writeSnapshot(encode: () -> String?) {
            val scheduled = queued != null
            queued = encode
            if (scheduled) return
            writer.execute {
                val latest = synchronized(this) { checkNotNull(queued).also { queued = null } }
                val raw = latest()
                val saved = prefs.edit().apply { if (raw == null) remove(KEY) else putString(KEY, raw) }.commit()
                if (!saved) Log.w(TAG, "pending results not saved")
            }
        }
        /** Waits for [writer], where the writes commit (EventLog's empty `commit()` wouldn't). Never throws; an
         *  interrupt doesn't end the wait and stays set. */
        override fun flush() {
            val written = runCatching { writer.submit {} }.getOrNull() ?: return
            var interrupted = false
            while (runCatching { written.get() }.exceptionOrNull() is InterruptedException) interrupted = true
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    @Inject constructor(@ApplicationContext context: Context) : this(PrefsBackup(context))

    private val buffer = mutableListOf<CommandResult>()
    /** Drained for the check-in in progress; kept persisted until [delivered] or [restore]. */
    private var inFlight: List<CommandResult> = emptyList()

    private var loaded = false
    /** Suppress duplicate dispatcher results only while an [addNow] result awaits acknowledgement. */
    private val savedNow = mutableSetOf<String>()
    /** Immutable results retain their encoded size across retries, even when priority changes. */
    private val sizes = IdentityHashMap<CommandResult, Int>()

    /** Whatever a dead process left (in flight or not) is due on the next check-in. Read on first use, not at
     *  injection. */
    private fun load() {
        if (loaded) return
        backup.read()?.let { raw ->
            runCatching { ProtocolJson.json.decodeFromString(SERIALIZER, raw) }.getOrNull()
                ?.let { buffer.addAll(0, it) }
        }
        loaded = true
    }

    @Synchronized
    internal fun count(): Int {
        load()
        return inFlight.size + buffer.size
    }

    @Synchronized
    fun saved(id: String): CommandResult? {
        load()
        return buffer.lastOrNull { it.commandId == id }
    }

    /**
     * Before acknowledging a socket batch, persist a conservative outcome for each fast command.
     * The dispatcher replaces it via [addNow]. After interruption a new process reports the outcome as
     * unknown rather than repeating an operation. Configuration recovery uses the applied revision.
     */
    @Synchronized
    internal fun registerSocket(commands: List<CommandEnvelope>): Set<String> {
        load()
        val markers = commands.filterNot { it.type == DeviceAction.CONFIG_APPLY }.map {
            CommandResults.failed(it, "Socket command interrupted; outcome unknown")
        }
        if (markers.isEmpty()) return emptySet()
        val raw = ProtocolJson.json.encodeToString(SERIALIZER, inFlight + buffer + markers)
        if (!backup.commit(raw)) throw IOException("Could not save socket commands")
        buffer.addAll(markers)
        return markers.mapTo(mutableSetOf()) { it.commandId }
    }

    @Synchronized
    fun add(results: List<CommandResult>) {
        load()
        val added = results.filterNot { it.commandId in savedNow }.map(::bounded)
        if (buffer.addAll(added)) persist()
    }

    /** Saves [result] to disk before returning, in place of one buffered for its command, for a handler about to end
     *  the process or a command run again. Outside a check-in, a result already drained for that command stays. */
    fun addNow(result: CommandResult) {
        synchronized(this) {
            load()
            val index = buffer.indexOfFirst { it.commandId == result.commandId }
            if (index < 0) {
                buffer += bounded(result)
            } else {
                sizes.remove(buffer[index])
                buffer[index] = bounded(result)
            }
            savedNow += result.commandId
            persist()
        }
        backup.flush()
    }

    /**
     * Take the next batch for delivery: from the front, at most [MAX_BATCH_RESULTS] results and [MAX_BATCH_CHARS] of
     * serialized JSON, but always at least one. The rest waits for the next check-in, so a backlog (e.g. results that
     * piled up offline) never turns into one request the server refuses and the agent resends forever.
     */
    @Synchronized
    fun drain(priority: Set<String> = emptySet()): List<CommandResult> {
        load()
        // Check-ins are serialized. Never append a new request to an unacknowledged batch.
        check(inFlight.isEmpty()) { "Previous results still in flight" }
        // A Users result must fit in the immediate request even behind a large offline backlog.
        // Stable ordering keeps the remaining acks in order, including for partial acceptance.
        if (priority.isNotEmpty()) buffer.sortBy { it.commandId !in priority }
        val batch = mutableListOf<CommandResult>()
        var chars = 0
        for (result in buffer.subList(0, minOf(MAX_BATCH_RESULTS, buffer.size))) {
            val size = sizes.getOrPut(result) {
                ProtocolJson.json.encodeToString(CommandResult.serializer(), result).length
            }
            if (batch.isNotEmpty() && chars + size > MAX_BATCH_CHARS) break
            batch += result
            chars += size
        }
        inFlight = batch
        buffer.subList(0, batch.size).clear()
        return batch
    }

    /** Put drained results back (front) when delivery failed, so they retry next cycle. */
    fun restore(results: List<CommandResult>) = delivered(results, accepted = 0)

    /**
     * The check-in carrying the drained results succeeded: forget the first [accepted] of them (all when null) and put
     * the ones the server did not take back in front, for the next check-in.
     */
    @Synchronized
    fun delivered(batch: List<CommandResult>, accepted: Int? = null) {
        if (batch.isEmpty()) return
        check(inFlight === batch) { "Acknowledgement for a different request" }
        val rest = if (accepted == null) emptyList() else batch.drop(accepted.coerceAtLeast(0))
        repeat(batch.size - rest.size) { sizes.remove(batch[it]) }
        inFlight = emptyList()
        buffer.addAll(0, rest)
        // A newer addNow for an acknowledged ID can already be waiting in the buffer.
        if (savedNow.isNotEmpty()) savedNow.retainAll(buffer.mapTo(hashSetOf()) { it.commandId })
        persist()
    }

    private fun persist() {
        val all = inFlight + buffer
        backup.writeSnapshot { if (all.isEmpty()) null else ProtocolJson.json.encodeToString(SERIALIZER, all) }
    }

    companion object {
        /** Results per check-in: what the server takes at most (it reports how many it took). */
        const val MAX_BATCH_RESULTS = 1000
        /** Serialized results per check-in; the server refuses request bodies over 32 MiB. */
        const val MAX_BATCH_CHARS = 4 * 1024 * 1024
        /** A result detail longer than this (the server's own limit) is replaced by a short failure. */
        const val MAX_DETAIL_CHARS = 2 * 1024 * 1024

        private const val KEY = "results"
        private const val TAG = "PendingResults"
        private val SERIALIZER = ListSerializer(CommandResult.serializer())

        private fun bounded(result: CommandResult): CommandResult {
            val length = result.detail?.length ?: 0
            return if (length <= MAX_DETAIL_CHARS) {
                result
            } else {
                result.copy(status = CommandStatus.FAILED, detail = "result too large ($length chars)")
            }
        }
    }
}
