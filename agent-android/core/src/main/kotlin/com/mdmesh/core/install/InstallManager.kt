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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import com.mdmesh.core.di.DownloadHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ThreadLocalRandom
import javax.inject.Inject
import javax.inject.Singleton

/** One APK file of an install — a whole app, or a single split of a bundle. */
data class ApkPart(
    /** Remote APK URL; mutually exclusive-ish with [localPath] (URL preferred). */
    val url: String? = null,
    /** Absolute path to an already-present APK on the device. */
    val localPath: String? = null,
    /** Hex SHA-256 of this part; verified after fetch, and required when [InstallIntegrityPolicy.required]. */
    val sha256: String? = null,
)

/** What the caller wants installed. */
data class InstallRequest(
    /** Remote APK URL; mutually exclusive-ish with [localPath] (URL preferred). */
    val url: String? = null,
    /** Absolute path to an already-present APK on the device. */
    val localPath: String? = null,
    /** Target package name; required for [PackageInstaller.SessionParams.setAppPackageName]. */
    val packageName: String,
    /** Requested version code; `null`/`0` means "any" (see [VersionPolicy]). */
    val versionCode: Long? = null,
    /** Hex SHA-256 of the APK; verified after download, and required when [InstallIntegrityPolicy.required]. */
    val sha256: String? = null,
    /**
     * Split-APK bundle parts (base + config/feature splits). When non-empty this is a multi-APK
     * install and [url]/[localPath]/[sha256] are ignored; every part is written into ONE
     * PackageInstaller session (the only correct way to install splits). Empty = single-APK install.
     */
    val parts: List<ApkPart> = emptyList(),
) {
    /** Normalized part list: the explicit [parts], or the single [url]/[localPath] as one part. */
    val apkParts: List<ApkPart>
        get() = if (parts.isNotEmpty()) parts else listOf(ApkPart(url, localPath, sha256))

    /**
     * Why this request must not be installed, or null when every part names its bytes with a well-formed
     * hex SHA-256. A silent Device-Owner install never commits an APK it can't verify: the digest arrives
     * over the authenticated check-in, so it also covers plain-http APK hosts on a LAN.
     */
    val integrityProblem: String?
        get() = apkParts.withIndex().firstNotNullOfOrNull { (i, part) ->
            val sha = part.sha256?.trim().orEmpty()
            val where = part.url ?: part.localPath ?: "part $i"
            when {
                sha.isEmpty() -> "refused: no sha256 for $where (the server must send the APK's SHA-256)"
                !SHA256_HEX.matches(sha) -> "refused: malformed sha256 for $where (expected 64 hex characters)"
                else -> null
            }
        }

    private companion object {
        val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

/** Result of an install/uninstall attempt. */
sealed interface InstallOutcome {
    /** The package is installed at the requested version (or was just installed/removed). */
    data object Success : InstallOutcome

    /** No action needed (e.g. already at the requested version); [reason] explains. */
    data class Skipped(val reason: String) : InstallOutcome

    /** The attempt failed. [status] is a `PackageInstaller.STATUS_*` when one was reported. */
    data class Failure(val status: Int?, val reason: String) : InstallOutcome
}

/**
 * Silent (Device-Owner / privileged) app install + uninstall via [PackageInstaller].
 *
 * Modernized port of Headwind's `InstallUtils` serialized pump:
 *  - OkHttp download to [Context.getCacheDir] instead of `HttpURLConnection`.
 *  - One `suspend` call that commits a session and awaits its result through
 *    [InstallResultBus] (manifest receiver), instead of `AsyncTask` recursion.
 *  - The commit `PendingIntent` is **explicit** (action [InstallResultBus.ACTION],
 *    `setPackage(ctx.packageName)`), `FLAG_IMMUTABLE`, with `requestCode = sessionId`
 *    so each session's broadcast is uniquely addressable.
 *  - `setInstallReason(INSTALL_REASON_POLICY)` and, on API 31+,
 *    `setRequireUserAction(USER_ACTION_NOT_REQUIRED)`.
 *
 * Version gating is delegated to the pure [VersionPolicy]; downgrades are blocked so the
 * download/install loop can't churn forever (the caller must uninstall first).
 *
 * @see InstallResultBus for the action/extra constants the `:app` receiver consumes.
 */
@Singleton
class InstallManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val resultBus: InstallResultBus,
    @DownloadHttpClient private val httpClient: OkHttpClient,
    private val integrity: InstallIntegrityPolicy,
) {

    private val packageInstaller: PackageInstaller
        get() = context.packageManager.packageInstaller

    /** For an APK named over HTTPS: a redirect doesn't take it to HTTP. One from HTTP to HTTPS is still followed. */
    private val httpsClient by lazy { httpClient.newBuilder().followSslRedirects(false).build() }

    private val downloads = DownloadCache({ context.cacheDir }, owner = Process.myPid())

    /**
     * Downloads (or reads) the APK, applies the version policy, then performs a silent
     * install and awaits the platform's result. Returns the mapped [InstallOutcome]. Logs how it ended and the total
     * time once: "stopped" when cancelled, and only the class of anything else it throws, never the message.
     */
    suspend fun install(req: InstallRequest): InstallOutcome {
        val started = SystemClock.elapsedRealtime()
        fun ended(how: String) =
            Log.i(TAG, "install ${req.packageName}: $how after ${SystemClock.elapsedRealtime() - started} ms")
        return try {
            installOnce(req).also { ended(logName(it)) }
        } catch (e: CancellationException) {
            ended("stopped")
            throw e
        } catch (e: Exception) {
            ended("error: ${e.javaClass.simpleName}")
            throw e
        }
    }

    private suspend fun installOnce(req: InstallRequest): InstallOutcome {
        // 0. Integrity gate (when the server guarantees hashes) — refuse before any network or session work.
        integrity.problem(req)?.let { return InstallOutcome.Failure(status = null, reason = it) }

        // 1. Version gate (pure) — skip / block before touching the network.
        when (val decision = VersionPolicy.shouldInstall(installedVersionCode(req.packageName), req.versionCode)) {
            VersionPolicy.Decision.Install -> Unit
            is VersionPolicy.Decision.Skip -> return InstallOutcome.Skipped(decision.reason)
            VersionPolicy.Decision.DowngradeBlocked ->
                return InstallOutcome.Failure(
                    status = null,
                    reason = "downgrade blocked for ${req.packageName}: uninstall the current version first",
                )
        }

        return withVerifiedApks(req, { InstallOutcome.Failure(null, it) }) { files ->
            val parts = files.map { file -> SessionPart(file.length()) { file.inputStream() } }
            runCatching { commitInstall(req.packageName, parts) }
                .getOrElse {
                    if (it is CancellationException) throw it
                    InstallOutcome.Failure(null, "install session error: ${it.message}")
                }
        }
    }

    /** Keep downloads protected from the cache sweep until the last consumer (possibly another user) finishes. */
    internal suspend fun <T> withVerifiedApks(
        req: InstallRequest,
        failure: (String) -> T,
        consume: suspend (List<File>) -> T,
    ): T {
        // 2. Obtain every part (single APK, or base + splits of a bundle), verifying each
        // part's checksum. All parts install together in one session (step 3).
        val parts = req.apkParts
        val fetched = ArrayList<File>(parts.size)
        // Every file we download, recorded as soon as it is named, so it is released even when this is cancelled
        // between the download and the line that would have kept it. Never a caller-provided APK.
        val downloaded: MutableList<File> = Collections.synchronizedList(mutableListOf())
        var fetchMs = 0L
        Log.i(TAG, "install ${req.packageName}: fetching ${parts.size} part(s)")
        return try {
            for (part in parts) {
                val partStarted = SystemClock.elapsedRealtime()
                val file = verifiedPart(part, downloaded).getOrElse {
                    return failure(it.message ?: "APK verification failed")
                }
                fetchMs += SystemClock.elapsedRealtime() - partStarted
                fetched += file
            }

            // 3. Create + write EVERY part into ONE session + commit, awaiting the broadcast result.
            // Downloaded bytes only (a caller-provided APK is already on the device).
            val bytes = synchronized(downloaded) { downloaded.sumOf { it.length() } }
            Log.i(TAG, "install ${req.packageName}: downloaded $bytes bytes in $fetchMs ms, committing")
            consume(fetched)
        } finally {
            synchronized(downloaded) { downloaded.forEach(downloads::release) }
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

    /** Silently uninstalls [packageName], awaiting the platform's result. */
    @SuppressLint("MissingPermission") // Device Owner holds DELETE_PACKAGES (declared in the app)
    suspend fun uninstall(packageName: String, version: Long? = null): InstallOutcome {
        if (installedVersionCode(packageName) == null) {
            return InstallOutcome.Skipped("not installed: $packageName")
        }
        // A late uninstall callback must never satisfy a subsequent request for the same package.
        val sessionId = ThreadLocalRandom.current().nextInt(Int.MIN_VALUE, -1)
        return try {
            resultBus.expect(sessionId)
            val sender = resultSender(sessionId).intentSender
            if (version == null) packageInstaller.uninstall(packageName, sender)
            else packageInstaller.uninstall(VersionedPackage(packageName, version), sender)
            resultBus.await(sessionId, UNINSTALL_TIMEOUT_MS)?.let(::mapResult)
                ?: InstallOutcome.Failure(null, "uninstall result timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            InstallOutcome.Failure(null, "uninstall error: ${e.message}")
        }
    }

    // --- internals -----------------------------------------------------------------

    private class SessionPart(val size: Long, val sha: String? = null, val open: () -> InputStream)

    /** The caller owns the read-only descriptors. Check the bytes actually written in the target user. */
    internal suspend fun installForUser(
        request: InstallRequest,
        files: List<ParcelFileDescriptor>,
        beforeCommit: () -> Unit,
    ): InstallOutcome {
        val parts = request.apkParts
        require(request.integrityProblem == null && parts.size == files.size)
        val apks = files.mapIndexed { index, file ->
            require(file.statSize > 0)
            SessionPart(file.statSize, parts[index].sha256) {
                ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.fileDescriptor))
            }
        }
        return commitInstall(request.packageName, apks, beforeCommit)
    }

    private fun writePart(session: PackageInstaller.Session, index: Int, apk: SessionPart) {
        val digest = apk.sha?.let { MessageDigest.getInstance("SHA-256") }
        apk.open().use { input ->
            val stream = if (digest == null) input else DigestInputStream(input, digest)
            session.openWrite("part_$index.apk", 0, apk.size).use { output ->
                check(stream.copyTo(output, bufferSize = 64 * 1024) == apk.size)
                session.fsync(output)
            }
        }
        if (digest != null) check(digest.digest().hex().equals(apk.sha, ignoreCase = true))
    }

    /**
     * Writes ALL [apks] into a single install session and commits once. One apk installs a whole
     * app; several install a split set (base + config/feature splits) atomically — the platform
     * validates on commit that they share package, version, and signing cert.
     */
    private suspend fun commitInstall(
        packageName: String,
        apks: List<SessionPart>,
        beforeCommit: () -> Unit = {},
    ): InstallOutcome =
        withContext(Dispatchers.IO) {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(packageName)
                setSize(apks.sumOf { it.size })
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInstallReason(PackageManager.INSTALL_REASON_POLICY) // API 26+ (advisory metadata)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }

            val sessionId = packageInstaller.createSession(params)
            var submitted = false
            try {
                packageInstaller.openSession(sessionId).use { session ->
                    apks.forEachIndexed { index, apk -> writePart(session, index, apk) }
                    beforeCommit()
                    resultBus.expect(sessionId)
                    session.commit(resultSender(sessionId).intentSender)
                    submitted = true
                }
            } finally {
                if (!submitted) runCatching { packageInstaller.abandonSession(sessionId) }
            }

            resultBus.await(sessionId, RESULT_TIMEOUT_MS)?.let(::mapResult) ?: run {
                // Never heard back. Abandoning frees the session if the platform still holds it open; it cannot stop
                // a commit already under way, so the app may yet install after this failure is reported (the device's
                // app list and, for the agent itself, its reported version then show it).
                runCatching { packageInstaller.abandonSession(sessionId) }
                InstallOutcome.Failure(null, "install result timed out")
            }
        }

    /**
     * Builds the explicit, immutable [PendingIntent] for a session's result broadcast.
     * The intent action is [InstallResultBus.ACTION], scoped to our own package, and
     * carries the session id so the (single) manifest receiver can correlate it.
     */
    private fun resultSender(sessionId: Int): PendingIntent {
        val intent = Intent(InstallResultBus.ACTION)
            .setPackage(context.packageName)
            .putExtra(InstallResultBus.EXTRA_SESSION_ID, sessionId)
        // MUST be MUTABLE: PackageInstaller.commit() fills the result extras (EXTRA_STATUS...)
        // into this PendingIntent. FLAG_IMMUTABLE makes commit() throw
        // "the status receiver should come from a mutable PendingIntent". The intent is
        // explicit (setPackage), so a mutable PendingIntent is not the unsafe-implicit case.
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        return PendingIntent.getBroadcast(context, sessionId, intent, flags)
    }

    private fun mapResult(event: InstallResultBus.InstallResultEvent): InstallOutcome =
        when (event.status) {
            PackageInstaller.STATUS_SUCCESS -> InstallOutcome.Success
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                // A true Device Owner should never get this; surface it clearly rather
                // than launch the confirm dialog (which the explicit/immutable PendingIntent
                // and Intent-Redirection mitigation deliberately avoid).
                InstallOutcome.Failure(
                    event.status,
                    "unexpected STATUS_PENDING_USER_ACTION — silent install requires Device Owner / privilege",
                )
            else -> InstallOutcome.Failure(event.status, event.message ?: statusName(event.status))
        }

    private suspend fun obtainPart(part: ApkPart, downloaded: MutableList<File>): File {
        part.localPath?.let { path ->
            val file = File(path)
            if (!file.isFile || !file.canRead()) throw FileNotFoundException("$path is missing or unreadable")
            return file
        }
        val url = requireNotNull(part.url) { "install part needs either url or localPath" }
        return withContext(Dispatchers.IO) { download(url, downloaded) }
    }

    /** Protected from the sweep before its first byte; [install] releases it (also when this fails). */
    private fun download(url: String, downloaded: MutableList<File>): File {
        val dest = downloads.newFile()
        downloaded += dest
        val request = Request.Builder().url(url).build()
        val client = if (request.isHttps) httpsClient else httpClient
        client.newCall(request).execute().use { response ->
            // httpsClient follows redirects except to plain HTTP, or to an address it can't follow (another scheme,
            // malformed). Scheme and host only, here and below: a presigned URL carries its token in the query.
            val refused = response.header("Location")?.takeIf { request.isHttps && response.isRedirect }
            if (refused != null) {
                val target = response.request.url.resolve(refused)
                if (target?.scheme == "http") error("refused redirect from HTTPS to ${target.redact()}")
                error("unfollowable redirect (HTTP ${response.code})")
            }
            if (!response.isSuccessful) error("HTTP ${response.code} for ${request.url.redact()}")
            val body = response.body ?: error("empty response body for ${request.url.redact()}")
            body.byteStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
        }
        return dest
    }

    /**
     * The installed version of [packageName], or null when it is not installed. An app the device owner hid
     * (`setApplicationHidden`) is still installed, but a plain lookup doesn't find it: MATCH_UNINSTALLED_PACKAGES
     * does, and FLAG_INSTALLED then tells it from an app removed for this user with its data kept.
     */
    private fun installedVersionCode(packageName: String): Long? = runCatching {
        @Suppress("DEPRECATION")
        val info: PackageInfo =
            context.packageManager.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        val flags = info.applicationInfo?.flags
        if (flags != null && flags and ApplicationInfo.FLAG_INSTALLED == 0) return@runCatching null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }.getOrNull()

    /** Starts [packageName]'s launcher activity, if it has one; best effort. */
    fun launch(packageName: String) {
        context.packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }

    private suspend fun verifiedPart(part: ApkPart, downloaded: MutableList<File>): Result<File> {
        val file = runCatching { obtainPart(part, downloaded) }.getOrElse {
            if (it is CancellationException) throw it
            val what = if (part.localPath != null) "read" else "fetch"
            return Result.failure(IllegalStateException("apk $what failed: ${it.message}", it))
        }
        val expected = part.sha256?.trim()
        val actual = expected?.let { sha256Of(file) }
        return if (actual.equals(expected, ignoreCase = true)) Result.success(file)
        else Result.failure(IllegalStateException("checksum mismatch: expected $expected got $actual"))
    }

    /** Reads the whole APK (can be hundreds of MB), so never on the caller's thread. */
    private suspend fun sha256Of(file: File): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { stream: InputStream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun statusName(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE -> "FAILURE_UNKNOWN"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "FAILURE_BLOCKED"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "FAILURE_ABORTED"
        PackageInstaller.STATUS_FAILURE_INVALID -> "FAILURE_INVALID"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "FAILURE_CONFLICT"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "FAILURE_STORAGE"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "FAILURE_INCOMPATIBLE"
        else -> "STATUS_$status"
    }

    /** Named here, not by class: a release build renames the classes. No reason: it can carry the APK's URL. */
    private fun logName(outcome: InstallOutcome): String = when (outcome) {
        InstallOutcome.Success -> "installed"
        is InstallOutcome.Skipped -> "skipped"
        is InstallOutcome.Failure -> "failed"
    }

    private companion object {
        /** How long a committed session may take to report back before the install counts as failed. */
        const val RESULT_TIMEOUT_MS = 10 * 60_000L
        const val UNINSTALL_TIMEOUT_MS = 30_000L
        const val TAG = "InstallManager"
    }
}
