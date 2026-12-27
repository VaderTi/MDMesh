package com.mdmesh.agent.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal sealed interface RestoreResult {
    data object Idle : RestoreResult
    data class Restored(val id: String) : RestoreResult
    data class Retry(val id: String?, val error: String) : RestoreResult
}

internal data class RecoveryStats(
    val attempts: Int,
    val lastSuccessMs: Long?,
    val lastError: String?,
    val nextAttemptElapsedMs: Long?,
)

internal fun restoreFailureCode(failure: Exception): String = (failure as? VpnFailure)?.code ?: "vpn_unavailable"

/** One worker. Callbacks during a delay coalesce, but a DOWN during a restore gets its own check. */
internal class WireGuardRecovery(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val onChange: () -> Unit = {},
    private val restore: suspend () -> RestoreResult,
) {
    private var worker: Job? = null
    private var requested = false
    private var nextAllowed = 0L
    private var profileId: String? = null
    private var stats: RecoveryStats? = null

    @Synchronized
    fun snapshot(id: String): RecoveryStats? = stats?.takeIf { id == profileId }

    /** A native start can succeed before Android policy or storage fails. Retry only the unfinished work. */
    fun restoreIfNeeded(id: String, up: Boolean, start: () -> Unit, reconcile: () -> Unit): Boolean {
        if (up && snapshot(id)?.lastError == null) return false
        if (!up) start()
        reconcile()
        return true
    }

    @Synchronized
    fun request() {
        requested = true
        if (worker != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) { recover() }
        worker = job
        job.start()
    }

    /** A new confirmed connection must not inherit the previous profile's backoff. Recheck
     * once in case the backend already signalled DOWN while the confirmation held the lock. */
    @Synchronized
    fun activated() {
        cancel()
        request()
    }

    /** Called under the controller lock after the disconnected state has been persisted. */
    @Synchronized
    fun cancel() {
        worker?.cancel()
        worker = null
        nextAllowed = 0L
        stats = null
        profileId = null
        onChange()
        requested = false
    }

    private suspend fun recover() {
        val context = currentCoroutineContext()
        var failures = 0
        while (true) {
            val wait = synchronized(this) {
                context.ensureActive()
                maxOf(DEBOUNCE_MS, nextAllowed - now())
            }
            delay(wait)
            synchronized(this) {
                context.ensureActive()
                requested = false
            }
            val result = restore()
            synchronized(this) {
                context.ensureActive()
                failures = if (result is RestoreResult.Retry) (failures + 1).coerceAtMost(BACKOFF.size) else 0
                nextAllowed = when (result) {
                    is RestoreResult.Retry -> now() + BACKOFF[failures - 1]
                    is RestoreResult.Restored -> now() + BACKOFF.first()
                    RestoreResult.Idle -> 0L
                }
                record(result)
                if (!requested && failures == 0) {
                    worker = null
                    return
                }
            }
        }
    }

    /** Called under this worker's monitor; only the currently active profile owns diagnostics. */
    private fun record(result: RestoreResult) {
        when (result) {
            is RestoreResult.Retry -> {
                val id = result.id ?: return
                val previous = snapshot(id)
                profileId = id
                stats = RecoveryStats((previous?.attempts ?: 0) + 1, previous?.lastSuccessMs, result.error, nextAllowed)
            }
            is RestoreResult.Restored -> {
                val attempts = (snapshot(result.id)?.attempts ?: 0) + 1
                profileId = result.id
                stats = RecoveryStats(attempts, System.currentTimeMillis(), null, null)
            }
            RestoreResult.Idle -> stats = stats?.copy(nextAttemptElapsedMs = null) ?: return
        }
        onChange()
    }

    private companion object {
        const val DEBOUNCE_MS = 1_000L
        val BACKOFF = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L)
    }
}
