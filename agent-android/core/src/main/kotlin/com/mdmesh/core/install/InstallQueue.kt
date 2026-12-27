package com.mdmesh.core.install

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Split bundles, repeated packages, local files and self-updates are ordering barriers. */
internal fun InstallRequest.independentOf(other: InstallRequest, agent: String): Boolean {
    fun eligible(req: InstallRequest) = req.packageName != agent &&
        req.packageName.isNotBlank() && req.parts.isEmpty() && req.localPath == null &&
        !req.url.isNullOrBlank() && req.integrityProblem == null
    return packageName != other.packageName && eligible(this) && eligible(other)
}

/**
 * One batch, one serial consumer and at most one look-ahead. The producer owns its downloaded file
 * until the consumer finishes, even if a command expires or its package becomes current in the meantime.
 */
class InstallQueue internal constructor(private val scope: CoroutineScope) {
    internal var next: InstallRequest? = null
    private var waiting: Slot? = null

    internal suspend fun install(
        request: InstallRequest,
        downloader: ApkDownloader,
        candidate: InstallRequest?,
        commit: suspend (List<File>, String?) -> InstallOutcome,
    ): InstallOutcome {
        val current = waiting
        waiting = null
        return try {
            if (candidate != null) waiting = prefetch(candidate, downloader)
            val files = current?.takeIf { it.request == request }?.ready?.await()
            currentCoroutineContext().ensureActive()
            if (files != null && files.single().isFile) {
                // Bytes can change while waiting for the previous install. Recheck while staging the session.
                commit(files, requireNotNull(request.sha256).trim())
            } else {
                downloader.withVerifiedApks(request, { InstallOutcome.Failure(null, it) }) { commit(it, null) }
            }
        } finally {
            current?.release()
        }
    }

    /** Discard an unclaimed download at a command boundary, including failed policy and TTL checks. */
    internal suspend fun discard() {
        waiting?.release()
        waiting = null
    }

    internal suspend fun <T> step(action: suspend () -> T): T {
        val original = waiting
        next = null
        return try {
            action()
        } finally {
            if (waiting === original) discard()
        }
    }

    @Suppress("TooGenericExceptionCaught") // A failed look-ahead must never cancel the preceding command.
    private fun prefetch(request: InstallRequest, downloader: ApkDownloader): Slot {
        val ready = CompletableDeferred<List<File>?>()
        val job = scope.launch(Dispatchers.IO) {
            try {
                downloader.withVerifiedApks(request, { Unit }, MAX_PREFETCH_BYTES) { files ->
                    ready.complete(files)
                    awaitCancellation()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Cache pressure or a large response: the serial consumer will fetch normally.
            } finally {
                ready.complete(null)
            }
        }
        return Slot(request, ready, job)
    }

    private class Slot(val request: InstallRequest, val ready: CompletableDeferred<List<File>?>, val job: Job) {
        suspend fun release() {
            job.cancel()
            withContext(NonCancellable) { job.join() }
        }
    }

    private companion object {
        const val MAX_PREFETCH_BYTES = 64L * 1024 * 1024
    }
}
