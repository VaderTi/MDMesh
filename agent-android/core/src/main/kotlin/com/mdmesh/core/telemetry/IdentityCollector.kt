package com.mdmesh.core.telemetry

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.mdmesh.proto.IdentityInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Reads identity attributes. Requires READ_PHONE_STATE (+ READ_PHONE_NUMBERS for numbers),
 *  DO-auto-granted. Each read is guarded; a SecurityException/absence yields empty, never a crash. */
@Singleton
class IdentityCollector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val phonePermission: PhonePermissionAccess,
) {
    @SuppressLint("HardwareIds", "MissingPermission")
    fun collect(): IdentityInfo {
        phonePermission.ensure()
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val imei = mutableListOf<String>()
        val phones = mutableListOf<String>()
        if (tm != null) {
            val slots = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tm.activeModemCount
                else @Suppress("DEPRECATION") tm.phoneCount
            }.getOrDefault(1)
            for (i in 0 until slots) {
                runCatching { tm.getImei(i) }.getOrNull()?.takeIf { it.isNotBlank() }?.let(imei::add)
            }
            val number = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.getSystemService(SubscriptionManager::class.java)
                        ?.getPhoneNumber(SubscriptionManager.DEFAULT_SUBSCRIPTION_ID)
                } else {
                    @Suppress("DEPRECATION")
                    tm.line1Number
                }
            }.getOrNull()
            if (!number.isNullOrBlank()) phones.add(number)
        }
        val serial = runCatching { Build.getSerial() }.getOrNull()?.takeIf { it.isNotBlank() && it != Build.UNKNOWN }
        return IdentityInfo(
            serial = serial,
            imei = imei.distinct(),
            imsi = emptyList(), // IMSI/subscriberId restricted; left empty unless a privileged path is added
            iccid = emptyList(),
            phoneNumber = phones.distinct(),
        )
    }
}
