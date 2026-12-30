package com.mdmesh.agent

import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.net.ResponseEnvelope
import com.mdmesh.core.store.DeviceIdentity
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@Serializable
internal class SupportIce(val urls: String, val username: String, val credential: String)

@Serializable
internal class SupportReply(
    val state: String,
    val sessionId: String? = null,
    val offer: String? = null,
    val operator: String? = null,
    val expiresAt: Long? = null,
    val iceServers: List<SupportIce> = emptyList(),
) {
    fun validFor(id: String, now: Long): Boolean =
        sessionId == id && id.isNotBlank() && (expiresAt ?: 0L) > now && state in setOf("pending", "active")
}

@Serializable
private class SupportRequest(
    val deviceId: String,
    val action: String,
    val sessionId: String?,
    val answer: String?,
)

internal class SupportClient @Inject constructor(
    private val server: ServerConfigStore,
    private val identity: DeviceIdentity,
) {
    // No HTTP body logging, even in debug. SDP includes local network details.
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    suspend fun post(action: String, id: String? = null, answer: String? = null): SupportReply =
        withContext(Dispatchers.IO) {
            val base = server.baseUrl().toHttpUrl()
            require(base.isHttps)
            val device = requireNotNull(identity.current())
            val secret = requireNotNull(identity.secret())
            val payload = ProtocolJson.json.encodeToString(SupportRequest(device, action, id, answer))
            val request = Request.Builder()
                .url(requireNotNull(base.resolve("/rest/public/agent/v1/support")))
                .header("Authorization", "Bearer $secret")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                val body = requireNotNull(response.body)
                check(!body.source().request(MAX_REPLY_BYTES + 1))
                val reply = ProtocolJson.json.decodeFromString<ResponseEnvelope<SupportReply>>(body.string())
                check(reply.isOk)
                requireNotNull(reply.data)
            }
        }

    private companion object {
        const val TIMEOUT_SECONDS = 8L
        const val MAX_REPLY_BYTES = 256L * 1024
    }
}
