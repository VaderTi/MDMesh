package com.mdmesh.core.install

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide rendezvous between the (app-side, manifest-registered) install result
 * receiver and [InstallManager].
 *
 * `PackageInstaller.Session.commit` reports its outcome asynchronously via a
 * `PendingIntent` broadcast to a **manifest-registered, explicit-intent, non-exported**
 * receiver (Android 14+ guardrail). That receiver lives in `:app` and calls [publish];
 * [submitAndAwait] registers before calling the platform so even a synchronous
 * callback is retained. Only live operations own slots.
 */
@Singleton
class InstallResultBus @Inject constructor() {

    /** A single install/uninstall outcome reported by the result receiver. */
    data class InstallResultEvent(
        val sessionId: Int,
        /** A `PackageInstaller.STATUS_*` value. */
        val status: Int,
        /** Optional human-readable detail (`EXTRA_STATUS_MESSAGE`). */
        val message: String?,
    )

    private val lock = Any()
    private val pending = mutableMapOf<Int, CompletableDeferred<InstallResultEvent>>()

    internal val pendingCount: Int get() = synchronized(lock) { pending.size }

    /** Ignore late and duplicate results. Never allocate a slot from an unsolicited broadcast. */
    fun publish(sessionId: Int, status: Int, message: String?) {
        val slot = synchronized(lock) { pending[sessionId] } ?: return
        slot.complete(InstallResultEvent(sessionId, status, message))
    }

    /** The timeout covers the wait for the broadcast, not writing the APK to the session. */
    internal suspend fun submitAndAwait(
        sessionId: Int,
        timeoutMs: Long,
        submit: () -> Unit,
    ): InstallResultEvent? {
        val slot = CompletableDeferred<InstallResultEvent>()
        synchronized(lock) {
            check(sessionId !in pending) { "Session already registered" }
            pending[sessionId] = slot
        }
        try {
            submit()
            return withTimeoutOrNull(timeoutMs) { slot.await() }
        } finally {
            synchronized(lock) { pending.remove(sessionId) }
        }
    }

    companion object {
        /**
         * Explicit broadcast action used for the install-result `PendingIntent`.
         * The `:app` manifest receiver is registered for this action (`exported="false"`).
         */
        const val ACTION = "com.mdmesh.INSTALL_RESULT"

        /** Int extra carrying the PackageInstaller session id (the PendingIntent request code). */
        const val EXTRA_SESSION_ID = "com.mdmesh.extra.SESSION_ID"

        /** Reused from the platform: int `PackageInstaller.STATUS_*` value. */
        const val EXTRA_STATUS = PackageInstaller.EXTRA_STATUS

        /** Reused from the platform: optional status detail string. */
        const val EXTRA_STATUS_MESSAGE = PackageInstaller.EXTRA_STATUS_MESSAGE
    }
}
