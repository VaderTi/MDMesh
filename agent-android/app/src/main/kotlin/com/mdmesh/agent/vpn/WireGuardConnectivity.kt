package com.mdmesh.agent.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.store.DeviceIdentity
import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.Capabilities
import com.mdmesh.proto.ProtocolJson
import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
internal class WireGuardConnectivity @Inject constructor(
    private val server: ServerConfigStore,
    private val identity: DeviceIdentity,
) {
    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .followRedirects(false)
        .callTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    fun serverUrl(): HttpUrl? = server.baseUrl().toHttpUrlOrNull()?.takeIf { it.isHttps }

    suspend fun enrollment(): String? {
        val credentials = credentials() ?: return null
        val (number, secret) = credentials
        val digest = MessageDigest.getInstance("SHA-256").digest(secret.encodeToByteArray())
        return number + ":" + Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    fun validateRoutes(url: HttpUrl, config: Config) {
        val splitRoutes = splitRoutesForManagementCheck(config.peers.flatMap { it.allowedIps })
        if (splitRoutes.isEmpty()) return
        val addresses = try {
            InetAddress.getAllByName(url.host)
        } catch (_: IOException) {
            throw VpnFailure("management_dns_unavailable")
        }
        if (splitRoutes.any { route -> addresses.any { contains(route, it) } }) {
            throw VpnFailure("management_route_overlap")
        }
    }

    fun validateEndpoints(config: Config) {
        for (peer in config.peers) {
            val endpoint = peer.endpoint.orElse(null) ?: continue
            if (!endpoint.resolved.isPresent) throw VpnFailure("endpoint_dns_unavailable")
        }
    }

    suspend fun checkIn(url: HttpUrl, timeoutSec: Int): Boolean {
        val (id, secret) = credentials() ?: return false
        val request = Request.Builder()
            .url(url.newBuilder().encodedPath("/rest/public/agent/v1/vpn-checkin").query(null).fragment(null).build())
            .header("Authorization", "Bearer $secret")
            .post(
                ProtocolJson.json.encodeToString(AgentCheckInRequest(deviceId = id, capabilities = Capabilities()))
                    .toRequestBody("application/json".toMediaType()),
            )
            .build()
        return probeWireGuardServer(TimeUnit.SECONDS.toMillis(timeoutSec.toLong()), { serverUrl() == url }) {
            probe(request)
        }
    }

    private suspend fun probe(request: Request): Boolean = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(false)
            override fun onResponse(call: Call, response: Response) {
                val ok = response.use {
                    it.isSuccessful && it.handshake != null && runCatching {
                        ProtocolJson.json.parseToJsonElement(it.body.string())
                            .jsonObject["status"]?.jsonPrimitive?.content == "OK"
                    }.getOrDefault(false)
                }
                continuation.resume(ok)
            }
        })
    }

    private suspend fun credentials(): Pair<String, String>? {
        val id = identity.current()
        val secret = identity.secret()
        return if (id != null && secret != null) id to secret else null
    }
}

private const val FIRST_PROBE_TIMEOUT_MS = 1_500L
private const val FIRST_PROBE_RETRY_MS = 250L
private const val PROBE_TIMEOUT_MS = 4_000L
private const val PROBE_RETRY_MS = 1_000L

internal suspend fun probeWireGuardServer(
    timeoutMs: Long,
    sameServer: () -> Boolean,
    probe: suspend () -> Boolean,
): Boolean = withTimeoutOrNull(timeoutMs) {
    // The first connection may race Android's VPN route change. Retry it sooner while
    // leaving a full attempt for slow servers. Keep the original schedule for short rollback windows.
    var quick = timeoutMs >= FIRST_PROBE_TIMEOUT_MS + FIRST_PROBE_RETRY_MS + PROBE_TIMEOUT_MS
    while (sameServer()) {
        val confirmed = if (quick) withTimeoutOrNull(FIRST_PROBE_TIMEOUT_MS) { probe() } == true else probe()
        if (confirmed) return@withTimeoutOrNull sameServer()
        delay(if (quick) FIRST_PROBE_RETRY_MS else PROBE_RETRY_MS)
        quick = false
    }
    false
} == true

// A default route deliberately carries management traffic in its family. Activation still requires an HTTPS check-in.
internal fun splitRoutesForManagementCheck(routes: Collection<InetNetwork>): List<InetNetwork> {
    val defaultFamilies = routes.filter { it.mask == 0 }.map { it.address.address.size }.toSet()
    return routes.filterNot { it.address.address.size in defaultFamilies }
}

internal fun contains(network: InetNetwork, address: InetAddress): Boolean {
    val route = network.address.address
    val target = address.address
    if (route.size != target.size) return false
    val whole = network.mask / Byte.SIZE_BITS
    val fullBytesMatch = (0 until whole).all { route[it] == target[it] }
    val bits = network.mask % Byte.SIZE_BITS
    return fullBytesMatch && (bits == 0 ||
        (route[whole].toInt() xor target[whole].toInt()) and (BYTE_MASK shl (Byte.SIZE_BITS - bits)) == 0)
}

private const val BYTE_MASK = 0xff
@Suppress("DEPRECATION") // Includes visible VPNs that excluded this UID from their default network.
internal fun ConnectivityManager.otherVpnActive(): Boolean =
    allNetworks.any { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
