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
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Build
import android.os.ParcelFileDescriptor
import com.mdmesh.devicepolicy.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ThreadLocalRandom
import kotlin.coroutines.CoroutineContext

/** Sole owner of platform install sessions and result broadcasts. */
internal class InstallSessions(private val context: Context, private val resultBus: InstallResultBus) {
    private val packageInstaller: PackageInstaller
        get() = context.packageManager.packageInstaller

    /** Silently uninstalls [packageName], awaiting the platform's result. */
    @SuppressLint("MissingPermission") // Device Owner holds DELETE_PACKAGES (declared in the app)
    suspend fun uninstall(packageName: String, version: Long? = null): InstallOutcome {
        // A late uninstall callback must never satisfy a subsequent request for the same package.
        val sessionId = ThreadLocalRandom.current().nextInt(Int.MIN_VALUE, -1)
        return runCatching {
            val job = currentCoroutineContext()
            resultBus.submitAndAwait(sessionId, UNINSTALL_TIMEOUT_MS) {
                val sender = resultSender(sessionId).intentSender
                job.ensureActive()
                if (version == null) packageInstaller.uninstall(packageName, sender)
                else packageInstaller.uninstall(VersionedPackage(packageName, version), sender)
            }?.let(::mapResult) ?: InstallOutcome.Failure(null, "uninstall result timed out")
        }.getOrElse { e ->
            if (e is CancellationException || e !is Exception) throw e
            InstallOutcome.Failure(null, "uninstall error: ${e.message}")
        }
    }

    suspend fun install(packageName: String, files: List<File>, prefetchedSha: String? = null): InstallOutcome {
        val parts = files.map { file -> SessionPart(file.length(), prefetchedSha) { file.inputStream() } }
        return runCatching { commitInstall(packageName, parts) }
            .getOrElse {
                if (it is CancellationException) throw it
                InstallOutcome.Failure(null, "install session error: ${it.message}")
            }
    }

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

    private fun CoroutineContext.writePart(session: PackageInstaller.Session, index: Int, apk: SessionPart) {
        val digest = apk.sha?.let { MessageDigest.getInstance("SHA-256") }
        apk.open().use { input ->
            session.openWrite("part_$index.apk", 0, apk.size).use { output ->
                check(transfer(input, output, digest) == apk.size)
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
                setInstallReason(PackageManager.INSTALL_REASON_POLICY)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }

            val sessionId = packageInstaller.createSession(params)
            var submitted = false
            val result = try {
                resultBus.submitAndAwait(sessionId, RESULT_TIMEOUT_MS) {
                    packageInstaller.openSession(sessionId).use { session ->
                        apks.forEachIndexed { index, apk -> coroutineContext.writePart(session, index, apk) }
                        val sender = resultSender(sessionId).intentSender
                        ensureActive()
                        beforeCommit()
                        ensureActive()
                        session.commit(sender)
                        submitted = true
                    }
                }
            } finally {
                if (!submitted) bestEffort { packageInstaller.abandonSession(sessionId) }
            }

            result?.let(::mapResult) ?: run {
                // Never heard back. Abandoning frees the session if the platform still holds it open; it cannot stop
                // a commit already under way, so the app may yet install after this failure is reported (the device's
                // app list and, for the agent itself, its reported version then show it).
                bestEffort { packageInstaller.abandonSession(sessionId) }
                InstallOutcome.Failure(null, "install result timed out")
            }
        }

    /**
     * Builds the explicit, mutable [PendingIntent] for a session's result broadcast.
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

    private companion object {
        /** How long a committed session may take to report back before the install counts as failed. */
        const val RESULT_TIMEOUT_MS = 10 * 60_000L
        const val UNINSTALL_TIMEOUT_MS = 30_000L
    }
}
