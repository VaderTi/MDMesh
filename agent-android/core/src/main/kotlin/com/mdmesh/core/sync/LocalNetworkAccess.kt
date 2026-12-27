package com.mdmesh.core.sync

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.mdmesh.core.location.Throttle
import com.mdmesh.core.telemetry.OwnerPermissionRepair
import com.mdmesh.policy.wifi.DpmHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** QR enrollment and upgrades can start management without ever showing an activity. */
class LocalNetworkAccess @Inject constructor(
    @ApplicationContext private val context: Context,
    private val handle: DpmHandle,
) {
    private val retry = Throttle(RETRY_INTERVAL_MS) { SystemClock.elapsedRealtime() }
    private val repair = OwnerPermissionRepair(context, handle) { permission ->
        // A previous policy grant can outlive the effective runtime grant.
        handle.writes.grantState(
            context.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
        ) { false }
    }

    /** A refusal must not prevent a connection over the internet or a VPN. */
    fun ensure() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return
        val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
        runCatching {
            if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED || !retry.tryUse()) return
            if (repair.ensure(listOf(permission)).isNotEmpty()) {
                Log.w("LocalNetworkAccess", "Local network permission unavailable")
            }
        }.onFailure { Log.w("LocalNetworkAccess", "Cannot check local network permission", it) }
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 15 * 60_000L
    }
}
