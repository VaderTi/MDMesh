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
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.mdmesh.core.di.DownloadHttpClient
import com.mdmesh.devicepolicy.bestEffort
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** One APK file of an install — a whole app, or a single split of a bundle. */
data class ApkPart(
    /** Remote APK URL, used when [localPath] is absent. */
    val url: String? = null,
    /** Absolute path to an already-present APK on the device. */
    val localPath: String? = null,
    /** Hex SHA-256 of this part; verified after fetch, and required when [InstallIntegrityPolicy.required]. */
    val sha256: String? = null,
)

/** What the caller wants installed. */
data class InstallRequest(
    /** Remote APK URL, used when [localPath] is absent. */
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

/** Applies integrity and version gates before downloading. Only this serial path can commit a queued APK. */
@Singleton
class InstallManager @Inject constructor(
    @ApplicationContext private val context: Context,
    resultBus: InstallResultBus,
    @DownloadHttpClient httpClient: OkHttpClient,
    private val integrity: InstallIntegrityPolicy,
) {
    private val sessions = InstallSessions(context, resultBus)
    private val downloader = ApkDownloader(context, httpClient)

    /**
     * Downloads (or reads) the APK, applies the version policy, then performs a silent
     * install and awaits the platform's result. Returns the mapped [InstallOutcome]. Logs how it ended and the total
     * time once: "stopped" when cancelled, and only the class of anything else it throws, never the message.
     */
    suspend fun install(req: InstallRequest, queue: InstallQueue? = null): InstallOutcome {
        val started = SystemClock.elapsedRealtime()
        fun ended(how: String) =
            Log.i(TAG, "install ${req.packageName}: $how after ${SystemClock.elapsedRealtime() - started} ms")
        return try {
            installOnce(req, queue).also { ended(logName(it)) }
        } catch (e: CancellationException) {
            ended("stopped")
            throw e
        } catch (e: Exception) {
            ended("error: ${e.javaClass.simpleName}")
            throw e
        }
    }

    private suspend fun installOnce(req: InstallRequest, queue: InstallQueue?): InstallOutcome {
        // 0. Integrity gate (when the server guarantees hashes) — refuse before any network or session work.
        integrity.problem(req)?.let { return InstallOutcome.Failure(status = null, reason = it) }

        // 1. Version gate (pure) — skip / block before touching the network.
        val decision = VersionPolicy.shouldInstall(installedVersionCode(req.packageName), req.versionCode)
        return when (decision) {
            VersionPolicy.Decision.Install -> downloadAndCommit(req, queue)
            is VersionPolicy.Decision.Skip -> InstallOutcome.Skipped(decision.reason)
            VersionPolicy.Decision.DowngradeBlocked ->
                InstallOutcome.Failure(
                    status = null,
                    reason = "downgrade blocked for ${req.packageName}: uninstall the current version first",
                )
        }
    }

    private suspend fun downloadAndCommit(req: InstallRequest, queue: InstallQueue?): InstallOutcome {
        if (queue != null) {
            val candidate = queue.next?.takeIf { canPrefetch(req, it) }
            return queue.install(req, downloader, candidate) { files, prefetchedSha ->
                sessions.install(req.packageName, files, prefetchedSha)
            }
        }
        return withVerifiedApks(req, { InstallOutcome.Failure(null, it) }) { sessions.install(req.packageName, it) }
    }

    private fun canPrefetch(current: InstallRequest, next: InstallRequest): Boolean =
        current.independentOf(next, context.packageName) &&
            VersionPolicy.shouldInstall(installedVersionCode(next.packageName), next.versionCode) ==
            VersionPolicy.Decision.Install && downloader.hasPrefetchSpace()

    /** Keep downloads protected from the cache sweep until the last consumer (possibly another user) finishes. */
    internal suspend fun <T> withVerifiedApks(
        req: InstallRequest,
        failure: (String) -> T,
        consume: suspend (List<File>) -> T,
    ): T = downloader.withVerifiedApks(req, failure, consume = consume)

    suspend fun sweepLeftoverDownloads(ifDue: Boolean = false) = downloader.sweepLeftoverDownloads(ifDue)

    /** Silently uninstalls [packageName], awaiting the platform's result. */
    suspend fun uninstall(packageName: String, version: Long? = null): InstallOutcome {
        if (installedVersionCode(packageName) == null) {
            return InstallOutcome.Skipped("not installed: $packageName")
        }
        return sessions.uninstall(packageName, version)
    }

    /** The caller owns the read-only descriptors. Check the bytes actually written in the target user. */
    internal suspend fun installForUser(
        request: InstallRequest,
        files: List<ParcelFileDescriptor>,
        beforeCommit: () -> Unit,
    ): InstallOutcome = sessions.installForUser(request, files, beforeCommit)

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
        info.longVersionCode
    }.getOrNull()

    /** Starts [packageName]'s launcher activity, if it has one; best effort. */
    fun launch(packageName: String) {
        context.packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            bestEffort { context.startActivity(intent) }
        }
    }

    /** Named here, not by class: a release build renames the classes. No reason: it can carry the APK's URL. */
    private fun logName(outcome: InstallOutcome): String = when (outcome) {
        InstallOutcome.Success -> "installed"
        is InstallOutcome.Skipped -> "skipped"
        is InstallOutcome.Failure -> "failed"
    }

    private companion object {
        const val TAG = "InstallManager"
    }
}
