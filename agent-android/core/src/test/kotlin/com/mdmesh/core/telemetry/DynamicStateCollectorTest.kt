package com.mdmesh.core.telemetry

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.UserManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.kiosk.AndroidUserSetup
import com.mdmesh.core.location.LocationCollector
import com.mdmesh.core.location.LocationModeStore
import com.mdmesh.core.location.LocationPermissionAccess
import com.mdmesh.policy.wifi.DpmHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DynamicStateCollectorTest {
    @Test
    @Config(sdk = [28, 35])
    fun usageAccessFollowsTheSpecialAccessSetting() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val ops = shadowOf(context.getSystemService(AppOpsManager::class.java))
        val collector = collector(context)
        fun setMode(mode: Int) =
            ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, mode)

        setMode(AppOpsManager.MODE_ALLOWED)
        assertTrue(collector.hasUsageAccess())
        setMode(AppOpsManager.MODE_IGNORED)
        assertEquals(false, collector.hasUsageAccess())
        assertNull(collector.collect().foregroundApp)
    }

    @Test fun batteryPercent() {
        assertEquals(25, DynamicStateCollector.batteryPercent(level = 50, scale = 200))
        assertEquals(-1, DynamicStateCollector.batteryPercent(level = 50, scale = 0))
    }

    @Test fun chargingSourceMapping() {
        assertEquals("ac", DynamicStateCollector.chargingSource(BatteryManager.BATTERY_PLUGGED_AC))
        assertEquals("usb", DynamicStateCollector.chargingSource(BatteryManager.BATTERY_PLUGGED_USB))
        assertEquals("wireless", DynamicStateCollector.chargingSource(BatteryManager.BATTERY_PLUGGED_WIRELESS))
        assertEquals("none", DynamicStateCollector.chargingSource(0))
    }

    @Test fun `kioskWaitsFor names the setup wizard only while no kiosk runs`() {
        assertEquals("setupWizard", DynamicStateCollector.kioskWaitsFor(lockTask = false) { true })
        assertNull(DynamicStateCollector.kioskWaitsFor(lockTask = true) { true })
        assertNull(DynamicStateCollector.kioskWaitsFor(lockTask = false) { false })
        assertNull("a read that fails reports nothing", DynamicStateCollector.kioskWaitsFor(lockTask = false) {
            error("prefs")
        })
    }

    @Test fun `screen pinning reads as kiosk active and locked`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val am = context.getSystemService(ActivityManager::class.java)
        shadowOf(am).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_PINNED)
        val state = collector(context).collect()

        assertTrue(state.kioskActive)
        assertTrue(state.locked)
        assertNull(state.kioskWaitsFor)
    }

    @Suppress("DEPRECATION")
    @Test fun `wifi reports the SSID and cellular operator together`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, caps)
        val wifi = context.getSystemService(WifiManager::class.java)
        shadowOf(wifi.connectionInfo).setSSID("Office")
        val telephony = context.getSystemService(TelephonyManager::class.java)
        shadowOf(telephony).setNetworkOperatorName("Test Mobile")

        val state = collector(context).collect()

        assertEquals("wifi", state.networkType)
        assertEquals("Office", state.wifiSsid)
        assertEquals("Test Mobile", state.cellularOperator)
    }

    @Suppress("DEPRECATION")
    @Test fun `a local wifi association is reported with cellular as the default route`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, caps)
        val wifi = context.getSystemService(WifiManager::class.java)
        val info = shadowOf(wifi.connectionInfo)
        info.setSSID("Office")
        info.setSupplicantState(SupplicantState.COMPLETED)
        val collector = collector(context)

        val state = collector.collect()
        assertEquals("cellular", state.networkType)
        assertEquals("Office", state.wifiSsid)

        info.setSupplicantState(SupplicantState.DISCONNECTED)
        assertNull(collector.collect().wifiSsid)
    }

    @Test fun `redacted and missing SSIDs are not displayed as network names`() {
        assertNull(DynamicStateCollector.wifiName(WifiManager.UNKNOWN_SSID))
        assertNull(DynamicStateCollector.wifiName(null))
        assertNull(DynamicStateCollector.wifiName("\"\""))
        assertEquals(" Office ", DynamicStateCollector.wifiName("\" Office \""))
    }

    private fun collector(context: Context): DynamicStateCollector {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val users = context.getSystemService(UserManager::class.java)
        val access = LocationPermissionAccess(context, DpmHandle(dpm, ComponentName(context, "Admin"), users))
        return DynamicStateCollector(
            context,
            LocationCollector(context, LocationModeStore(context), access),
            AndroidUserSetup(context, bootCount = { 1L }),
        )
    }
}
