package com.mdmesh.core.transport

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Parsed wake payload from the server wake channel. [kind] is "commands", "fullSync" (manual refresh) or
 * "interactive" (an admin console is open — run a brief fast-sync burst for [ttlSec]).
 * The payload never carries a command; it only tells the device to pull. The server's frames are in
 * `proto/vectors/wake-signal.json`, which this module's WakeSignalTest and the server's tests both read.
 */
data class WakeSignal(val kind: String, val ttlSec: Int? = null, val wakeId: Long? = null) {
    fun receipt(): String? = wakeId?.let { "ack:$it" }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(payload: String): WakeSignal? = runCatching {
            val o = json.parseToJsonElement(payload).jsonObject
            val kind = o["wake"]?.jsonPrimitive?.content ?: return null
            val id = (o["wakeId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
            WakeSignal(kind, o["ttlSec"]?.jsonPrimitive?.content?.toIntOrNull(), id?.takeIf { it > 0 })
        }.getOrNull()
    }
}
