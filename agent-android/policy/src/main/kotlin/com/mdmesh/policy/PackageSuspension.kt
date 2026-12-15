/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.mdmesh.policy

import android.app.admin.DevicePolicyManager
import android.os.Build
import com.mdmesh.policy.wifi.DpmHandle

/** Per-user Device Owner/Profile Owner control for suspending installed packages. */
interface PackageSuspension {
    fun isSupported(): Boolean

    /** Whether Android currently reports the package suspended by any active policy. */
    fun isPackageSuspended(packageName: String): Boolean

    /** Returns package names Android could not change. */
    fun setSuspended(packages: List<String>, suspended: Boolean): Set<String>

    companion object {
        const val CAPABILITY = "suspendPackages"

        fun create(handle: DpmHandle): PackageSuspension = DpmPackageSuspension(handle)
    }
}

private class DpmPackageSuspension(private val handle: DpmHandle) : PackageSuspension {
    override fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
        (handle.dpm.isDeviceOwnerApp(handle.admin.packageName) ||
            handle.dpm.isProfileOwnerApp(handle.admin.packageName))

    override fun setSuspended(packages: List<String>, suspended: Boolean): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val failed = handle.dpm.setPackagesSuspended(handle.admin, packages.toTypedArray(), suspended)
        return failed.toSet()
    }

    override fun isPackageSuspended(packageName: String): Boolean =
        handle.dpm.isPackageSuspended(handle.admin, packageName)
}
