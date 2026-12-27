package com.mdmesh.core.location

import android.content.Context
import androidx.core.content.edit
import com.mdmesh.proto.ConfigLocation
import com.mdmesh.proto.DeviceAction
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists how the agent captures location. Default [DeviceAction.LOCATION_PASSIVE]: read the OS's
 * last-known location each check-in (near-zero battery). [DeviceAction.LOCATION_ACTIVE] requests a
 * fresh GPS/fused fix each cycle (accurate, more battery). [DeviceAction.LOCATION_OFF] reads nothing
 * (the configuration's "Do not track"). Set remotely via `device.locationMode` or `config.apply`.
 */
@Singleton
class LocationModeStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("mdm_location", Context.MODE_PRIVATE)

    fun get(): String = normalize(prefs.getString(KEY, null))

    fun set(mode: String) {
        prefs.edit { putString(KEY, normalize(mode)) }
    }

    fun applyPolicy(policy: ConfigLocation) {
        require(policy.intervalMinutes in 0..MAX_INTERVAL_MINUTES) { "Invalid location reporting interval" }
        prefs.edit {
            putString(KEY, normalize(policy.mode))
            putInt(KEY_INTERVAL, policy.intervalMinutes)
        }
    }

    fun reportDeferred(nowMs: Long = System.currentTimeMillis()): Boolean =
        get() != DeviceAction.LOCATION_OFF &&
            reportDeferred(prefs.getInt(KEY_INTERVAL, 0), prefs.getLong(KEY_DELIVERED, 0), nowMs)

    fun reportDelivered(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(KEY_DELIVERED, nowMs) }
    }

    companion object {
        private const val MAX_INTERVAL_MINUTES = 24 * 60
        private const val KEY = "mode"
        private const val KEY_INTERVAL = "intervalMinutes"
        private const val KEY_DELIVERED = "lastReportDeliveredMs"

        /** A clock correction backwards permits a report immediately. Missing fixes never advance this timestamp. */
        internal fun reportDeferred(intervalMinutes: Int, deliveredAt: Long, nowMs: Long): Boolean =
            deliveredAt > 0 && nowMs >= deliveredAt &&
                nowMs - deliveredAt < TimeUnit.MINUTES.toMillis(intervalMinutes.toLong())

        /** Known modes are kept; anything else (absent, or a value from a newer server) is passive. */
        fun normalize(mode: String?): String = when (mode) {
            DeviceAction.LOCATION_ACTIVE, DeviceAction.LOCATION_OFF -> mode
            else -> DeviceAction.LOCATION_PASSIVE
        }
    }
}
