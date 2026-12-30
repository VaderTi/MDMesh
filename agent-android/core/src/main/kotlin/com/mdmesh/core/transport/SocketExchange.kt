package com.mdmesh.core.transport

import com.mdmesh.core.net.ResponseEnvelope
import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.AgentCheckInResponse
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.WebSocket

/** One outstanding request on a negotiated, authenticated socket. Late replies cannot satisfy another pull. */
internal class SocketExchange(private val stalled: (WebSocket) -> Unit) {
    @Serializable
    private data class Pull(val sync: Long, val request: AgentCheckInRequest, val progress: Boolean = false)

    @Serializable
    private data class Reply(val sync: Long, val response: ResponseEnvelope<AgentCheckInResponse>)

    private var active: WebSocket? = null
    private var sequence = 0L
    private var delivered: AgentCheckInResponse? = null
    private var deliverySequence = 0L

    /** Bind the receipt to the exact response and session. A disconnect invalidates both. */
    @Synchronized
    fun receipt(data: AgentCheckInResponse): Boolean =
        data === delivered && data.socketDelivery && active?.send("received:$deliverySequence") == true

    private var waiting: CompletableDeferred<ResponseEnvelope<AgentCheckInResponse>?>? = null

    /** Run only under CheckInCoordinator's serial loop. Null selects the same request over HTTPS. */
    suspend fun pull(
        socket: WebSocket,
        request: AgentCheckInRequest,
        progress: Boolean,
    ): ResponseEnvelope<AgentCheckInResponse>? {
        val reply = CompletableDeferred<ResponseEnvelope<AgentCheckInResponse>?>()
        val sent = synchronized(this) {
            if (!eligible(socket, request, progress)) return@synchronized false
            val frame = ProtocolJson.json.encodeToString(Pull(++sequence, request, progress))
            if (frame.toByteArray().size > MAX_REQUEST_BYTES) return@synchronized false
            if (!progress) delivered = null
            waiting = reply
            if (!socket.send(frame)) reply.complete(null)
            true
        }
        if (!sent) return null
        var response: ResponseEnvelope<AgentCheckInResponse>? = null
        try {
            val timeout = if (progress) PROGRESS_TIMEOUT_MS else EXCHANGE_TIMEOUT_MS
            response = withTimeoutOrNull(timeout) { reply.await() }
            return response
        } finally {
            // TransportManager acquires its own lock first on callbacks. Never invert that order here.
            if (finish(reply, response, progress)) stalled(socket)
        }
    }

    @Synchronized
    private fun finish(
        reply: CompletableDeferred<ResponseEnvelope<AgentCheckInResponse>?>,
        response: ResponseEnvelope<AgentCheckInResponse>?,
        progress: Boolean,
    ): Boolean {
        if (waiting !== reply) return false // disconnected or superseded
        waiting = null
        // A slow progress report cannot claim commands. Keep the original batch for its final results.
        if (!progress) {
            delivered = response?.data
            deliverySequence = sequence
            if (response == null) active = null
        }
        return !progress && response == null
    }

    private fun eligible(socket: WebSocket, request: AgentCheckInRequest, progress: Boolean): Boolean {
        if (active !== socket || waiting != null) return false
        // Older, HTTP-only and VPN results always use the authenticated HTTPS endpoint.
        return progress || (request.telemetryDeferred && request.telemetry == null &&
            request.results.all { result -> delivered?.commands?.any { it.commandId == result.commandId } == true })
    }

    @Synchronized
    fun receive(socket: WebSocket, text: String): Boolean {
        if (text == """{"syncReady":1}""") {
            if (socket.request().url.isHttps) active = socket
        } else if (text.startsWith("""{"sync":""")) {
            val result = runCatching { ProtocolJson.json.decodeFromString<Reply>(text) }.getOrNull()
            val pending = active === socket && waiting?.isCompleted == false
            if (pending && result != null && result.sync == sequence) {
                waiting?.complete(result.response)
            }
        } else {
            return false
        }
        return true
    }

    @Synchronized
    fun disconnect() {
        active = null
        delivered = null
        waiting?.complete(null)
        waiting = null
    }

    private companion object {
        const val MAX_REQUEST_BYTES = 65536
        const val PROGRESS_TIMEOUT_MS = 1_500L
        const val EXCHANGE_TIMEOUT_MS = 15_000L
    }
}
