package com.mdmesh.agent

import androidx.annotation.StringRes
import com.mdmesh.core.net.DiagnosticsRedeemRequest
import com.mdmesh.core.net.DiagnosticsStartRequest
import com.mdmesh.core.net.MdmApi
import com.mdmesh.core.store.DeviceIdentity
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

internal class DiagnosticsApprovalException(@StringRes val messageRes: Int) : RuntimeException()

/** Approval protocol only; the granted panel reads its data from the local journal. */
internal class DiagnosticsApprovalClient(
    private val api: MdmApi,
    private val identity: DeviceIdentity,
) {
    suspend fun request(onCode: (code: String, expiresInSeconds: Int) -> Unit): Int {
        val deviceId = identity.current() ?: fail(R.string.diagnostics_device_not_enrolled)
        val secret = identity.secret() ?: fail(R.string.diagnostics_credentials_unavailable)
        val authorization = "Bearer $secret"
        val startEnvelope = withContext(Dispatchers.IO) {
            api.startDiagnostics(authorization, DiagnosticsStartRequest(deviceId))
        }
        val start = startEnvelope.data?.takeIf { startEnvelope.isOk }
            ?: fail(R.string.diagnostics_request_failed)
        if (start.expiresInSeconds !in MIN_SECONDS..MAX_REQUEST_SECONDS) fail(R.string.diagnostics_too_long)
        onCode(start.code, start.expiresInSeconds)
        val deadline = android.os.SystemClock.elapsedRealtime() + start.expiresInSeconds * MILLIS_PER_SECOND
        return awaitGrant(authorization, deviceId, start.requestId, deadline)
    }

    private suspend fun awaitGrant(
        authorization: String,
        deviceId: String,
        requestId: String,
        deadline: Long,
    ): Int {
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(POLL_INTERVAL_MS)
            val replyEnvelope = withContext(Dispatchers.IO) {
                api.redeemDiagnostics(authorization, DiagnosticsRedeemRequest(deviceId, requestId))
            }
            val reply = replyEnvelope.data?.takeIf { replyEnvelope.isOk }
                ?: fail(R.string.diagnostics_status_failed)
            when (reply.status) {
                PENDING -> Unit
                EXPIRED -> fail(R.string.diagnostics_expired)
                GRANTED -> return reply.sessionSeconds
                    ?.takeIf { it in MIN_SECONDS..MAX_SESSION_SECONDS }
                    ?: fail(R.string.diagnostics_too_long)
                else -> fail(R.string.diagnostics_status_unknown)
            }
        }
        fail(R.string.diagnostics_expired)
    }

    private fun fail(@StringRes message: Int): Nothing = throw DiagnosticsApprovalException(message)

    private companion object {
        const val MIN_SECONDS = 1
        const val MAX_REQUEST_SECONDS = 120
        const val MAX_SESSION_SECONDS = 180
        const val MILLIS_PER_SECOND = 1_000L
        const val POLL_INTERVAL_MS = 1_500L
        const val PENDING = "pending"
        const val EXPIRED = "expired"
        const val GRANTED = "granted"
    }
}
