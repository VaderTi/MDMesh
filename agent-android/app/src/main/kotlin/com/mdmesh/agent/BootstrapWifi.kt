package com.mdmesh.agent

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Credentials exist only in the setup session, and are never included in a string representation. */
internal class BootstrapWifi(val ssid: String, val password: String, val hidden: Boolean) {
    override fun toString() = "BootstrapWifi(redacted)"
}

internal object BootstrapWifiQr {
    private const val PREFIX = "android.app.extra.PROVISIONING_WIFI_"
    private const val MAX_SSID_BYTES = 32
    private const val MIN_SSID_BYTES = 1
    private const val CONTROL_CHARACTER_LIMIT = 32
    private const val DELETE_CHARACTER_CODE = 127
    private const val ASCII_PRINTABLE_MAX = 126
    private const val MIN_PASSPHRASE_LENGTH = 8
    private const val MAX_PASSPHRASE_LENGTH = 63
    private const val RAW_PSK_LENGTH = 64
    private val SUPPORTED_FIELDS = setOf("SSID", "SECURITY_TYPE", "PASSWORD", "HIDDEN")
    sealed interface Result {
        data object Absent : Result
        data object Invalid : Result
        class Valid(val wifi: BootstrapWifi) : Result
    }

    fun parse(json: JSONObject): Result {
        val fields = json.keys().asSequence().filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX) }.toList()
        return if (fields.isEmpty()) {
            Result.Absent
        } else {
            readCredentials(json, fields)?.takeIf { it.isValid() }?.let(Result::Valid) ?: Result.Invalid
        }
    }

    private fun readCredentials(json: JSONObject, fields: List<String>): BootstrapWifi? {
        val ssid = json.opt(PREFIX + "SSID") as? String
        val type = json.opt(PREFIX + "SECURITY_TYPE") as? String
        val password = json.opt(PREFIX + "PASSWORD") as? String
        val hiddenValue = json.opt(PREFIX + "HIDDEN")
        val hidden = if (json.has(PREFIX + "HIDDEN")) hiddenValue as? Boolean else false
        if (type != "WPA" || fields.any { it !in SUPPORTED_FIELDS }) return null
        return if (ssid != null && password != null && hidden != null) {
            BootstrapWifi(ssid, password, hidden)
        } else {
            null
        }
    }

    private fun BootstrapWifi.isValid(): Boolean {
        val byteLength = ssid.toByteArray(Charsets.UTF_8).size
        val validSsid = byteLength in MIN_SSID_BYTES..MAX_SSID_BYTES &&
            ssid.none { it.code < CONTROL_CHARACTER_LIMIT || it.code == DELETE_CHARACTER_CODE }
        val passphrase = password.length in MIN_PASSPHRASE_LENGTH..MAX_PASSPHRASE_LENGTH &&
            password.all { it.code in CONTROL_CHARACTER_LIMIT..ASCII_PRINTABLE_MAX }
        val rawPsk = password.length == RAW_PSK_LENGTH && password.all(::isHexDigit)
        return validSsid && (passphrase || rawPsk)
    }

    private fun isHexDigit(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'
}

/** Device Owner configuration is persistent in Android; no separate password copy is stored by the agent. */
internal object BootstrapWifiConnector {
    enum class Result { CONNECTED, FAILED, EXISTING_NETWORK, TIMEOUT }
    private const val HEX_BYTE_MASK = 0xFF
    private const val HEX_BYTE_FORMAT = "%02x"

    @Suppress("DEPRECATION")
    suspend fun connect(context: Context, network: BootstrapWifi, networkId: Int?, onCreated: (Int) -> Unit): Result =
        withContext(Dispatchers.IO) {
            runCatching {
                WifiConnection.connect(context, network, networkId, onCreated)
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException || it is Error) throw it
                Result.FAILED
            }
        }

    internal fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    internal fun matchesSsid(saved: String?, ssid: String): Boolean {
        if (saved == quote(ssid)) return true
        val hex = ssid.toByteArray(Charsets.UTF_8).joinToString("") {
            HEX_BYTE_FORMAT.format(it.toInt() and HEX_BYTE_MASK)
        }
        return saved?.equals(hex, ignoreCase = true) == true
    }
}

private object WifiConnection {
    private const val WIFI_ENABLE_TIMEOUT_MILLIS = 10_000L
    private const val WIFI_ENABLE_POLL_MILLIS = 250L
    private const val CONNECTION_TIMEOUT_MILLIS = 25_000L
    private const val CONNECTION_POLL_MILLIS = 500L
    private const val ANDROID_S = 31
    private const val RAW_PSK_LENGTH = 64
    private const val UNKNOWN_SSID = "<unknown ssid>"

    @Suppress("DEPRECATION")
    suspend fun connect(
        context: Context,
        network: BootstrapWifi,
        networkId: Int?,
        onCreated: (Int) -> Unit,
    ): BootstrapWifiConnector.Result {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return if (dpm != null && dpm.isDeviceOwnerApp(context.packageName) && wifi != null) {
            connectAuthorized(context, wifi, network, networkId, onCreated)
        } else {
            BootstrapWifiConnector.Result.FAILED
        }
    }

    private suspend fun connectAuthorized(
        context: Context,
        wifi: WifiManager,
        network: BootstrapWifi,
        networkId: Int?,
        onCreated: (Int) -> Unit,
    ): BootstrapWifiConnector.Result {
        val enabled = enableWifi(wifi)
        return when {
            enabled != BootstrapWifiConnector.Result.CONNECTED -> enabled
            context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED -> BootstrapWifiConnector.Result.FAILED
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true ->
                BootstrapWifiConnector.Result.FAILED
            else -> wifi.configuredNetworks?.let { configured ->
                if (configured.any { it.SSID == null || it.SSID == UNKNOWN_SSID }) {
                    BootstrapWifiConnector.Result.FAILED
                } else {
                    wifi.connectConfigured(context, network, networkId, configured, onCreated)
                }
            } ?: BootstrapWifiConnector.Result.FAILED
        }
    }

    private suspend fun enableWifi(wifi: WifiManager): BootstrapWifiConnector.Result {
        if (!wifi.isWifiEnabled && !wifi.setWifiEnabled(true)) return BootstrapWifiConnector.Result.FAILED
        val enabled = withTimeoutOrNull(WIFI_ENABLE_TIMEOUT_MILLIS) {
            while (!wifi.isWifiEnabled) delay(WIFI_ENABLE_POLL_MILLIS)
            true
        } ?: false
        return if (enabled) BootstrapWifiConnector.Result.CONNECTED else BootstrapWifiConnector.Result.TIMEOUT
    }

    @Suppress("DEPRECATION")
    private suspend fun WifiManager.connectConfigured(
        context: Context,
        network: BootstrapWifi,
        networkId: Int?,
        configured: List<WifiConfiguration>,
        onCreated: (Int) -> Unit,
    ): BootstrapWifiConnector.Result {
        val existing = configured.firstOrNull { BootstrapWifiConnector.matchesSsid(it.SSID, network.ssid) }
        return if (existing != null && existing.networkId != networkId) {
            existingNetworkResult(this, existing.networkId)
        } else {
            val id = findOrCreateNetwork(this, network, networkId, configured, onCreated)
            connectNetwork(context, this, id)
        }
    }

    private fun existingNetworkResult(wifi: WifiManager, networkId: Int): BootstrapWifiConnector.Result {
        val current = wifi.connectionInfo
        return if (current?.networkId == networkId && current.supplicantState == SupplicantState.COMPLETED) {
            BootstrapWifiConnector.Result.CONNECTED
        } else {
            BootstrapWifiConnector.Result.EXISTING_NETWORK
        }
    }

    @Suppress("DEPRECATION")
    private fun findOrCreateNetwork(
        wifi: WifiManager,
        network: BootstrapWifi,
        networkId: Int?,
        configured: List<WifiConfiguration>,
        onCreated: (Int) -> Unit,
    ): Int? = networkId?.takeIf { candidate ->
        configured.any { it.networkId == candidate && BootstrapWifiConnector.matchesSsid(it.SSID, network.ssid) }
    } ?: createNetwork(wifi, network, onCreated)

    private suspend fun connectNetwork(
        context: Context,
        wifi: WifiManager,
        id: Int?,
    ): BootstrapWifiConnector.Result {
        if (id == null || !wifi.enableNetwork(id, true)) return BootstrapWifiConnector.Result.FAILED
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return if (connectivity == null) BootstrapWifiConnector.Result.FAILED
        else awaitConnection(wifi, connectivity, id)
    }

    @Suppress("DEPRECATION")
    private fun createNetwork(wifi: WifiManager, network: BootstrapWifi, onCreated: (Int) -> Unit): Int? {
        val config = WifiConfiguration().apply {
            SSID = BootstrapWifiConnector.quote(network.ssid)
            preSharedKey = if (network.password.length == RAW_PSK_LENGTH) {
                network.password
            } else {
                BootstrapWifiConnector.quote(network.password)
            }
            hiddenSSID = network.hidden
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        }
        val created = if (Build.VERSION.SDK_INT >= ANDROID_S) {
            val result = wifi.addNetworkPrivileged(config)
            if (result.statusCode == WifiManager.AddNetworkResult.STATUS_SUCCESS) result.networkId else -1
        } else {
            wifi.addNetwork(config)
        }
        return created.takeIf { it >= 0 }?.also(onCreated)
    }

    private suspend fun awaitConnection(
        wifi: WifiManager,
        connectivity: ConnectivityManager,
        networkId: Int,
    ): BootstrapWifiConnector.Result = withTimeoutOrNull(CONNECTION_TIMEOUT_MILLIS) {
        while (!isConnectedWithAddress(wifi, connectivity, networkId)) delay(CONNECTION_POLL_MILLIS)
        BootstrapWifiConnector.Result.CONNECTED
    } ?: BootstrapWifiConnector.Result.TIMEOUT

    private fun isConnectedWithAddress(wifi: WifiManager, connectivity: ConnectivityManager, networkId: Int): Boolean {
        val current = wifi.connectionInfo
        return current?.networkId == networkId && current.supplicantState == SupplicantState.COMPLETED &&
            connectivity.allNetworks.any { candidate ->
                val wifiTransport = connectivity.getNetworkCapabilities(candidate)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                val hasUsableAddress = connectivity.getLinkProperties(candidate)
                    ?.linkAddresses.orEmpty().any {
                        !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress
                    }
                wifiTransport && hasUsableAddress
            }
    }

}
