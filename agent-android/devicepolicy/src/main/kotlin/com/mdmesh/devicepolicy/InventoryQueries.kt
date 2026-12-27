package com.mdmesh.devicepolicy

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo

/**
 * Inventory for the calling Android user. The sideloaded agent declares QUERY_ALL_PACKAGES in
 * the app manifest (ADR 0005, checked by ManifestTest), which library lint cannot see.
 */
@SuppressLint("QueryPermissionsNeeded")
@Suppress("DEPRECATION") // The typed flags overloads require API 33.
object InventoryQueries {
    fun packages(pm: PackageManager, flags: Int = 0): List<PackageInfo> = pm.getInstalledPackages(flags)

    fun applications(pm: PackageManager): List<ApplicationInfo> = pm.getInstalledApplications(0)

    fun activities(pm: PackageManager, intent: Intent, flags: Int = 0): List<ResolveInfo> =
        pm.queryIntentActivities(intent, flags)

    fun services(pm: PackageManager, intent: Intent, flags: Int): List<ResolveInfo> =
        pm.queryIntentServices(intent, flags)

    fun receivers(pm: PackageManager, intent: Intent, flags: Int): List<ResolveInfo> =
        pm.queryBroadcastReceivers(intent, flags)
}
