package com.mdmesh.core.telemetry

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.mdmesh.core.kiosk.AndroidUserSetup
import com.mdmesh.core.location.LocationCollector
import com.mdmesh.core.store.AgentPerformance
import com.mdmesh.kiosk.LockTask
import com.mdmesh.proto.DynamicState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DynamicStateCollector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val locationCollector: LocationCollector,
    private val userSetup: AndroidUserSetup,
    private val performance: AgentPerformance = AgentPerformance(),
) {
    fun locationDelivered() = locationCollector.reportDelivered()

    fun locationOnly(deferred: Boolean = locationCollector.reportDeferred()) =
        if (deferred) null else performance.measure(AgentPerformance.Phase.LOCATION) {
            runCatching { locationCollector.collect() }.getOrNull()
        }

    @Suppress("DEPRECATION")
    fun collect(deferFreshLocation: Boolean = false): DynamicState {
        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batt?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val plugged = batt?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val healthInt = batt?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) ?: 0
        val tempTenthsC = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val voltage = batt?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        val stat = StatFs(Environment.getDataDirectory().path)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val net = networkInfo()
        val lockTask = LockTask.on(context)
        val locationDeferred = locationCollector.reportDeferred(deferFreshLocation)

        return DynamicState(
            batteryPct = batteryPercent(level, scale),
            batteryHealth = healthName(healthInt),
            batteryTempC = tempTenthsC / 10.0,
            batteryVoltageMv = voltage,
            chargingSource = chargingSource(plugged),
            freeStorageBytes = stat.availableBlocksLong * stat.blockSizeLong,
            freeRamBytes = mem.availMem,
            networkType = net.type,
            wifiSsid = net.ssid,
            wifiBssid = net.bssid,
            ipAddress = net.ip,
            wifiRssi = net.rssi,
            wifiLinkSpeedMbps = net.linkSpeed,
            cellularOperator = net.operator,
            cellularSignalLevel = net.cellularSignal,
            roaming = net.roaming,
            screenOn = pm.isInteractive,
            locked = lockTask,
            kioskActive = lockTask,
            foregroundApp = foregroundApp(),
            uptimeMs = SystemClock.elapsedRealtime(),
            lastBootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime(),
            location = locationOnly(locationDeferred),
            locationDeferred = locationDeferred,
            kioskWaitsFor = kioskWaitsFor(lockTask, userSetup::waitsNow),
        )
    }

    private data class Net(
        val type: String, val ssid: String?, val bssid: String?, val ip: String?,
        val rssi: Int?, val linkSpeed: Int?, val operator: String?, val cellularSignal: Int?, val roaming: Boolean,
    )

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is declared in the app manifest
    private fun networkInfo(): Net {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.let { runCatching { it.getNetworkCapabilities(it.activeNetwork) }.getOrNull() }
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isCell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val wifi = wifiConnection(isWifi)
        val transportWifi = if (isWifi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            caps.transportInfo as? WifiInfo else null
        val tm = dataTelephony()
        val operator = runCatching { tm?.networkOperatorName }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
        return Net(
            type = when {
                isWifi -> "wifi"
                isCell -> "cellular"
                else -> "none"
            },
            ssid = wifiName(transportWifi?.ssid) ?: wifiName(wifi?.ssid),
            bssid = transportWifi?.bssid.validAccessPoint() ?: wifi?.bssid.validAccessPoint(),
            ip = wifi?.ipAddress?.takeIf { it != 0 }?.let {
                "%d.%d.%d.%d".format(it and 0xff, it shr 8 and 0xff, it shr 16 and 0xff, it shr 24 and 0xff)
            },
            rssi = (transportWifi ?: wifi)?.rssi,
            linkSpeed = (transportWifi ?: wifi)?.linkSpeed?.takeIf { it >= 0 },
            operator = operator,
            cellularSignal = if (isCell) cellularSignalLevel(tm) else null,
            roaming = runCatching { tm?.isNetworkRoaming }.getOrNull() == true,
        )
    }

    // The Wi-Fi association can stay up while mobile data or a VPN carries the default route.
    @Suppress("DEPRECATION")
    private fun wifiConnection(isDefault: Boolean): WifiInfo? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo
            ?.takeIf { isDefault || it.supplicantState == SupplicantState.COMPLETED }
    }.getOrNull()

    private fun dataTelephony(): TelephonyManager? {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return null
        return runCatching {
            val id = SubscriptionManager.getDefaultDataSubscriptionId()
            if (id == SubscriptionManager.INVALID_SUBSCRIPTION_ID) tm else tm.createForSubscriptionId(id)
        }.getOrNull() ?: tm
    }

    /** Cellular signal level 0–4 (API 28+); null if unavailable. */
    private fun cellularSignalLevel(tm: TelephonyManager?): Int? = runCatching {
        tm?.signalStrength?.level
    }.getOrNull()

    /** Usage Access is a special app-op. A Device Owner cannot grant it as a runtime permission. */
    @Suppress("DEPRECATION") // checkOpNoThrow also works before API 29.
    internal fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED || (mode == AppOpsManager.MODE_DEFAULT &&
            context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
    }

    /** Foreground package in the last 60 seconds, or null if access is absent or revoked during the query. */
    @SuppressLint("MissingPermission") // Lint cannot infer OPSTR_GET_USAGE_STATS from hasUsageAccess().
    private fun foregroundApp(): String? = runCatching {
        if (!hasUsageAccess()) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? android.app.usage.UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val stats = usm.queryUsageStats(
            android.app.usage.UsageStatsManager.INTERVAL_BEST, now - 60_000, now,
        )
        stats?.maxByOrNull { it.lastTimeUsed }?.packageName
    }.getOrNull()

    private fun healthName(h: Int): String = when (h) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
        BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "overVoltage"
        BatteryManager.BATTERY_HEALTH_COLD -> "cold"
        else -> "unknown"
    }

    companion object {
        // Android returned this sentinel before WifiManager.UNKNOWN_SSID became public in API 30.
        private const val UNKNOWN_SSID = "<unknown ssid>"

        internal fun wifiName(ssid: String?): String? = ssid?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() && it != UNKNOWN_SSID }

        private fun String?.validAccessPoint(): String? = this?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }

        /** `"setupWizard"` while a configured kiosk waits for setup ([AndroidUserSetup.waitsNow]) and none runs. */
        fun kioskWaitsFor(lockTask: Boolean, waits: () -> Boolean): String? =
            "setupWizard".takeIf { !lockTask && runCatching(waits).getOrDefault(false) }

        fun batteryPercent(level: Int, scale: Int): Int =
            if (scale <= 0 || level < 0) -1 else (level * 100 / scale)

        fun chargingSource(plugged: Int): String = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "none"
        }
    }
}
