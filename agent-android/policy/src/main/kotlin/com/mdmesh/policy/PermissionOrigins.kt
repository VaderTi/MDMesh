/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.policy

import android.content.Context
import android.content.pm.PackageInfo

/** Provenance from confirmed writes. Preferences are private to the calling Android user. */
class PermissionOrigins(context: Context) {
    private val preferences by lazy {
        context.getSharedPreferences("permission_origins", Context.MODE_PRIVATE)
    }

    fun get(info: PackageInfo, permission: String, state: String): String? =
        get(info.packageName, info.firstInstallTime, permission, state)

    fun get(packageName: String, firstInstallTime: Long, permission: String, state: String): String? {
        if (firstInstallTime <= 0) return null
        val prefix = "$firstInstallTime:$state:"
        return preferences.getString("$packageName:$permission", null)
            ?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
    }

    fun record(info: PackageInfo, permission: String, state: String, origin: String) =
        record(info.packageName, info.firstInstallTime, permission, state, origin)

    // Retire the older proof before the setter. A crash must not unlock an explicit decision later.
    fun invalidateLegacy(info: PackageInfo, permission: String, state: String): String? {
        if (state == AppRuntimePermissions.DEFAULT) return null
        return listOf(AppRuntimePermissions.GRANT, AppRuntimePermissions.DENY)
            .firstOrNull { get(info, permission, it) == "legacy" }
            ?.also { record(info, permission, AppRuntimePermissions.DEFAULT, "legacy") }
    }

    fun clearLegacy(packageName: String, firstInstallTime: Long, permission: String, state: String): Boolean {
        val key = "$packageName:$permission"
        val expected = "$firstInstallTime:$state:legacy"
        if (preferences.getString(key, null) != expected) return true
        val saved = preferences.edit().remove(key).commit()
        if (!saved) {
            // A failed commit updates SharedPreferences in memory. Keep the evidence available for retry.
            preferences.edit().putString(key, expected).commit()
        }
        return saved
    }

    fun record(packageName: String, firstInstallTime: Long, permission: String, state: String, origin: String) {
        require(firstInstallTime > 0)
        val key = "$packageName:$permission"
        val edit = preferences.edit()
        if (state == AppRuntimePermissions.DEFAULT) {
            edit.remove(key)
        } else {
            require(state == AppRuntimePermissions.GRANT || state == AppRuntimePermissions.DENY)
            require(origin in setOf("configuration", "manual", "user", "legacy"))
            edit.putString(key, "$firstInstallTime:$state:$origin")
        }
        check(edit.commit()) { "Could not save permission provenance" }
    }
}
