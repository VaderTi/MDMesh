/*
 * Headwind MDM: Open Source Android MDM Software
 * https://h-mdm.com
 *
 * Ported from hmdm-android InstallUtils.java and XapkUtils.java and changed for MDMesh:
 * rewritten in Kotlin with coroutines and OkHttp, split parts sent by the server rather
 * than unpacked from an XAPK, and SHA-256 checks added.
 *
 * Copyright (C) 2019 Headwind Solutions LLC (http://h-sms.com)
 * Modifications Copyright (C) 2026 the MDMesh contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mdmesh.core.install

import android.content.Context
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileNotFoundException
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** The cache owns only downloads. A caller-supplied path is never deleted. */
internal class ApkDownloader(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val waitForSlot: suspend (Long) -> Unit = { delay(it) },
) {
    private val transfers = Semaphore(MAX_TRANSFERS)
    /** For an APK named over HTTPS: a redirect doesn't take it to HTTP. One from HTTP to HTTPS is still followed. */
    private val httpsClient by lazy { httpClient.newBuilder().followSslRedirects(false).build() }

    private val downloads = DownloadCache({ context.cacheDir }, owner = Process.myPid())

    // Speculative downloads must fit in space available now, without evicting other apps' caches.
    fun hasPrefetchSpace() = runCatching {
        StatFs(context.cacheDir.path).availableBytes >= MIN_FREE_BYTES
    }.getOrDefault(false)

    /** Keep downloads protected from the cache sweep until the last consumer (possibly another user) finishes. */
    internal suspend fun <T> withVerifiedApks(
        req: InstallRequest,
        failure: (String) -> T,
        limit: Long = Long.MAX_VALUE,
        consume: suspend (List<File>) -> T,
    ): T {
        // 2. Obtain every part (single APK, or base + splits of a bundle), verifying each
        // part's checksum. All parts install together in one session (step 3).
        val parts = req.apkParts
        val fetched = ArrayList<File>(parts.size)
        // Every file we download, recorded as soon as it is named, so it is released even when this is cancelled
        // between the download and the line that would have kept it. Never a caller-provided APK.
        val downloaded = mutableListOf<File>()
        var fetchMs = 0L
        Log.i(TAG, "install ${req.packageName}: fetching ${parts.size} part(s)")
        return try {
            for (part in parts) {
                val partStarted = SystemClock.elapsedRealtime()
                val file = transfers.withPermit { verifiedPart(part, downloaded, limit) }.getOrElse {
                    return failure(it.message ?: "APK verification failed")
                }
                if (part.localPath == null) fetchMs += SystemClock.elapsedRealtime() - partStarted
                fetched += file
            }

            // Downloaded bytes only (a caller-provided APK is already on the device).
            val bytes = downloaded.sumOf { it.length() }
            val rate = if (fetchMs > 0) " (${bytes * TimeUnit.SECONDS.toMillis(1) / fetchMs} B/s)" else ""
            Log.i(TAG, "install ${req.packageName}: downloaded $bytes bytes in $fetchMs ms$rate")
            currentCoroutineContext().ensureActive()
            consume(fetched)
        } finally {
            downloaded.forEach(downloads::release)
        }
    }

    /**
     * Deletes APK downloads a dead process left behind (a download also does this when it starts), and this process's
     * own that no install holds and that are past [DownloadSweep.MIN_AGE_MS]. At service start, so a leftover doesn't
     * wait for the next install; [ifDue] for the heartbeat, which lists the cache at most every
     * [DownloadSweep.PERIOD_MS], so a leftover of this process goes soon after that age while the agent keeps running.
     * Never throws.
     */
    suspend fun sweepLeftoverDownloads(ifDue: Boolean = false) = withContext(Dispatchers.IO) {
        runCatching { if (ifDue) downloads.sweepIfDue() else downloads.sweep() }
            .onSuccess { if (it.isNotEmpty()) Log.i(TAG, "removed ${it.size} leftover APK download(s)") }
            .onFailure { Log.w(TAG, "leftover APK sweep failed", it) }
        Unit
    }

    /** Keep the call cancellable through the last read. Finish closing the file before releasing it to the sweep. */
    private suspend fun download(url: String, dest: File, digest: MessageDigest?, limit: Long) {
        val request = Request.Builder().url(url).header(RETRY_HEADER, "1").build()
        val client = if (request.isHttps) httpsClient else httpClient
        var disconnects = 0
        var busy = 0
        while (true) {
            val waitMs = try {
                downloadOnce(client.newCall(request)) { response ->
                    if (busy < MAX_RETRIES && response.waitForDownloadSlot()) {
                        busy++
                        Random.nextLong(MIN_WAIT_MS, MAX_WAIT_MS)
                    } else {
                        saveResponse(response, dest, digest, limit)
                        null
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (digest == null || !e.isDisconnect() || disconnects >= MAX_DISCONNECTS) throw e
                disconnects++
                // saveResponse truncates the partial file. Start its hash from byte zero too.
                digest.reset()
                Random.nextLong(MIN_WAIT_MS, MAX_WAIT_MS)
            } ?: return
            waitForSlot(waitMs)
        }
    }

    private fun IOException.isDisconnect() =
        this is SocketException || this is SocketTimeoutException || this is EOFException

    private fun Response.waitForDownloadSlot(): Boolean =
        code == BUSY && header(RETRY_HEADER) == "1" && header("Retry-After") == "5"

    private suspend fun downloadOnce(
        call: okhttp3.Call,
        receive: CoroutineContext.(Response) -> Long?,
    ): Long? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        continuation.resumeWith(runCatching {
            continuation.context.ensureActive()
            call.execute().use { response -> continuation.context.receive(response) }
        })
    }

    private fun CoroutineContext.saveResponse(response: Response, dest: File, digest: MessageDigest?, limit: Long) {
        val request = response.request
        // httpsClient follows redirects except to plain HTTP, or to an address it can't follow (another scheme,
        // malformed). Scheme and host only, here and below: a presigned URL carries its token in the query.
        val refused = response.header("Location")?.takeIf { request.isHttps && response.isRedirect }
        if (refused != null) {
            val target = response.request.url.resolve(refused)
            if (target?.scheme == "http") error("refused redirect from HTTPS to ${target.redact()}")
            error("unfollowable redirect (HTTP ${response.code})")
        }
        if (!response.isSuccessful) error("HTTP ${response.code} for ${request.url.redact()}")
        val body = response.body
        // Avoid downloading an unbounded prefix twice. Unknown sizes use the ordinary serial path.
        if (limit != Long.MAX_VALUE && body.contentLength() !in 0L..limit) throw PrefetchTooLarge()
        try {
            body.byteStream().use { input -> dest.outputStream().use { transfer(input, it, digest, limit) } }
        } catch (e: ProtocolException) {
            // OkHttp reports a premature EOF on a fixed-length response as a protocol error.
            // Keep handshake, redirect and malformed header failures outside the retry path.
            if (body.contentLength() <= dest.length()) throw e
            throw EOFException("incomplete APK response").apply { initCause(e) }
        }
    }

    private suspend fun verifiedPart(part: ApkPart, downloaded: MutableList<File>, limit: Long): Result<File> =
        withContext(Dispatchers.IO) {
            val expected = part.sha256?.trim()
            val digest = expected?.let { MessageDigest.getInstance("SHA-256") }
            val file = runCatching {
                if (part.localPath != null) {
                    val local = File(part.localPath)
                    if (!local.isFile || !local.canRead()) {
                        throw FileNotFoundException("${part.localPath} is missing or unreadable")
                    }
                    if (digest != null) local.inputStream().use { coroutineContext.transfer(it, null, digest) }
                    local
                } else {
                    val url = requireNotNull(part.url) { "install part needs either url or localPath" }
                    val dest = downloads.newFile()
                    downloaded += dest
                    download(url, dest, digest, limit)
                    dest
                }
            }.getOrElse {
                ensureActive() // Call.cancel can surface as an IOException.
                if (it is CancellationException || it is PrefetchTooLarge) throw it
                val what = if (part.localPath != null) "read" else "fetch"
                return@withContext Result.failure(IllegalStateException("apk $what failed: ${it.message}", it))
            }
            if (!file.isFile) throw FileNotFoundException("APK disappeared before install")
            val actual = digest?.digest()?.hex()
            if (actual.equals(expected, ignoreCase = true)) Result.success(file)
            else Result.failure(IllegalStateException("checksum mismatch: expected $expected got $actual"))
        }

    private companion object {
        const val TAG = "InstallManager"
        const val MAX_TRANSFERS = 2
        const val RETRY_HEADER = "X-MDMesh-Download-Retry"
        const val BUSY = 503
        const val MAX_RETRIES = 12
        const val MAX_DISCONNECTS = 5
        const val MIN_WAIT_MS = 5_000L
        const val MAX_WAIT_MS = 20_000L
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
    }
}
