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
import android.provider.Settings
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
    sealed interface Result {
        data object Absent : Result
        data object Invalid : Result
        class Valid(val wifi: BootstrapWifi) : Result
    }

    fun parse(json: JSONObject): Result {
        val fields = json.keys().asSequence().filter { it.startsWith(PREFIX) }.map { it.removePrefix(PREFIX) }.toList()
        if (fields.isEmpty()) return Result.Absent
        if (fields.any { it !in setOf("SSID", "SECURITY_TYPE", "PASSWORD", "HIDDEN") }) return Result.Invalid
        val ssid = json.opt(PREFIX + "SSID") as? String ?: return Result.Invalid
        val type = json.opt(PREFIX + "SECURITY_TYPE") as? String ?: return Result.Invalid
        val password = json.opt(PREFIX + "PASSWORD") as? String ?: return Result.Invalid
        val hidden = if (json.has(PREFIX + "HIDDEN")) json.opt(PREFIX + "HIDDEN") as? Boolean ?: return Result.Invalid else false
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8).size
        val passphrase = password.length in 8..63 && password.all { it.code in 32..126 }
        val rawPsk = password.length == 64 && password.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (type != "WPA" || ssidBytes !in 1..32 || ssid.any { it.code < 32 || it.code == 127 } || !(passphrase || rawPsk)) {
            return Result.Invalid
        }
        return Result.Valid(BootstrapWifi(ssid, password, hidden))
    }
}

/** Device Owner configuration is persistent in Android; no separate password copy is stored by the agent. */
internal object BootstrapWifiConnector {
    enum class Result { CONNECTED, FAILED, EXISTING_NETWORK, TIMEOUT }

    @Suppress("DEPRECATION")
    suspend fun connect(context: Context, network: BootstrapWifi, networkId: Int?, onCreated: (Int) -> Unit): Result =
        withContext(Dispatchers.IO) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: return@withContext Result.FAILED
            if (!dpm.isDeviceOwnerApp(context.packageName)) return@withContext Result.FAILED
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@withContext Result.FAILED
            try {
                if (!wifi.isWifiEnabled && !wifi.setWifiEnabled(true)) return@withContext Result.FAILED
                val enabled = withTimeoutOrNull(10_000) {
                    while (!wifi.isWifiEnabled) delay(250)
                    true
                } ?: false
                if (!enabled) return@withContext Result.TIMEOUT
                // Without location access Android can redact configured networks and connection identity. Do not risk
                // replacing an existing network whose credentials belong to the user or another administrator.
                if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
                    !isLocationEnabled(context)) return@withContext Result.FAILED
                val quotedSsid = quote(network.ssid)
                val configured = wifi.configuredNetworks ?: return@withContext Result.FAILED
                if (configured.any { it.SSID == null || it.SSID == "<unknown ssid>" }) return@withContext Result.FAILED
                val existing = configured.firstOrNull { matchesSsid(it.SSID, network.ssid) }
                if (existing != null && existing.networkId != networkId) {
                    val current = wifi.connectionInfo
                    return@withContext if (current?.networkId == existing.networkId && current.supplicantState == SupplicantState.COMPLETED)
                        Result.CONNECTED else Result.EXISTING_NETWORK
                }
                val id = networkId?.takeIf { candidate -> configured.any { it.networkId == candidate && matchesSsid(it.SSID, network.ssid) } }
                    ?: run {
                        val config = WifiConfiguration().apply {
                            SSID = quotedSsid
                            preSharedKey = if (network.password.length == 64) network.password else quote(network.password)
                            hiddenSSID = network.hidden
                            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                        }
                        val created = if (Build.VERSION.SDK_INT >= 31) {
                            val result = wifi.addNetworkPrivileged(config)
                            if (result.statusCode != WifiManager.AddNetworkResult.STATUS_SUCCESS) -1 else result.networkId
                        } else wifi.addNetwork(config)
                        if (created < 0) return@withContext Result.FAILED
                        // Store the id before any suspension so a retry does not re-add the network.
                        onCreated(created)
                        created
                    }
                if (!wifi.enableNetwork(id, true)) return@withContext Result.FAILED
                val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext Result.FAILED
                withTimeoutOrNull(25_000) {
                    while (true) {
                        val current = wifi.connectionInfo
                        val hasAddress = connectivity.allNetworks.any { candidate ->
                            connectivity.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                                connectivity.getLinkProperties(candidate)?.linkAddresses.orEmpty().any {
                                    !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress
                                }
                        }
                        if (current?.networkId == id && current.supplicantState == SupplicantState.COMPLETED && hasAddress) break
                        delay(500)
                    }
                    Result.CONNECTED
                } ?: Result.TIMEOUT
            } catch (_: SecurityException) {
                Result.FAILED
            } catch (_: IllegalArgumentException) {
                Result.FAILED
            } catch (e: RuntimeException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Result.FAILED
            }
        }

    @Suppress("DEPRECATION")
    private fun isLocationEnabled(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        } else {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF,
            ) != Settings.Secure.LOCATION_MODE_OFF
        }

    internal fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    internal fun matchesSsid(saved: String?, ssid: String): Boolean {
        if (saved == quote(ssid)) return true
        val hex = ssid.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return saved?.equals(hex, ignoreCase = true) == true
    }
}
