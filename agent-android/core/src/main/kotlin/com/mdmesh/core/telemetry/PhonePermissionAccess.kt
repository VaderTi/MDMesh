package com.mdmesh.core.telemetry

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.mdmesh.core.location.Throttle
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.policy.wifi.DpmHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Repairs the agent's missing phone telemetry permissions on check-in, including after an update. */
@Singleton
class PhonePermissionAccess @Inject constructor(
    @ApplicationContext private val context: Context,
    private val handle: DpmHandle,
) {
    private val repair = OwnerPermissionRepair(context, handle) { permission ->
        handle.writes.grantState(context.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
    }
    private val retry = Throttle(RETRY_INTERVAL_MS) { SystemClock.elapsedRealtime() }
    @Volatile private var lastMissing: List<String> = emptyList()

    fun ensure() {
        repairMissing(PERMISSIONS)?.let { missing ->
            if (missing != lastMissing && missing.isNotEmpty()) {
                Log.w(TAG, "Phone permissions unavailable: $missing")
            }
            lastMissing = missing
        }
    }

    private fun repairMissing(permissions: List<String>): List<String>? = try {
        val alreadyGranted = permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        when {
            alreadyGranted -> emptyList()
            !handle.dpm.isDeviceOwnerApp(context.packageName) || !retry.tryUse() -> null
            else -> repair.ensure(permissions)
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "Cannot reconcile phone permissions", e)
        null
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Cannot reconcile phone permissions", e)
        null
    }

    private companion object {
        const val TAG = "PhonePermission"
        val PERMISSIONS = listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS)
        const val RETRY_INTERVAL_MS = 15 * 60_000L
    }
}

/** Only attempt grants for the owner, and never override an explicit administrator denial. */
internal class OwnerPermissionRepair(
    private val isOwner: () -> Boolean,
    private val isGranted: (String) -> Boolean,
    private val isPolicyDenied: (String) -> Boolean,
    private val grant: (String) -> Boolean,
) {
    constructor(context: Context, handle: DpmHandle, grant: (String) -> Boolean) : this(
        isOwner = { handle.dpm.isDeviceOwnerApp(context.packageName) },
        isGranted = { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED },
        isPolicyDenied = {
            handle.dpm.getPermissionGrantState(handle.admin, context.packageName, it) ==
                DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
        },
        grant = grant,
    )

    fun ensure(permissions: List<String>): List<String> {
        val owner = isOwner()
        return permissions.filter { permission ->
            if (!isGranted(permission) && owner && runCatching { !isPolicyDenied(permission) }.getOrDefault(false)) {
                bestEffort { grant(permission) }
            }
            !isGranted(permission)
        }
    }
}
