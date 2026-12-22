/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.command.handlers

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION as BACKGROUND
import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.PermissionAppOp
import com.mdmesh.policy.permissionAppOp
import com.mdmesh.policy.wifi.DpmHandle
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Both reports read flags and policy in the calling Android user. The caller holds PermissionGrantLock
 * when checking which pairs are reserved by configuration, including a delivery still being applied. */
internal class AppPermissionReader(
    private val context: Context,
    private val handle: DpmHandle,
    private val store: ConfigStateStore,
) {
    fun configured(): Set<Pair<String, String>> {
        val latest = (store.delivered ?: store.load())?.appPermissions.orEmpty()
        return (store.activeAppPermissions + latest)
            .flatMap { rule -> rule.permissions.keys.map { rule.packageName to it } }.toSet()
    }

    fun locationState(info: PackageInfo, name: String, group: Set<String>): LocationState {
        fun granted(permission: String) =
            context.packageManager.checkPermission(permission, info.packageName) == PackageManager.PERMISSION_GRANTED
        val flag = granted(name)
        // Background location may be enforced by the modes of the foreground permissions alone.
        val blocked = when {
            !flag -> false
            context.permissionAppOp(info.applicationInfo, name)?.blocked == true -> true
            name == BACKGROUND -> {
                val modes = listOf(COARSE, FINE).filter { it in group && granted(it) }
                    .map { context.permissionAppOp(info.applicationInfo, it) }
                modes.isNotEmpty() && modes.all { it == PermissionAppOp.FOREGROUND || it?.blocked == true }
            }
            else -> false
        }
        return LocationState(policy(info.packageName, name), flag, blocked)
    }

    private fun policy(pkg: String, name: String) = runCatching {
        when (handle.dpm.getPermissionGrantState(handle.admin, pkg, name)) {
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED -> "grant"
            DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED -> "deny"
            DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT -> "default"
            else -> "unknown"
        }
    }.getOrDefault("unknown")

    fun permission(
        info: PackageInfo, index: Int, name: String, managed: Boolean, detailed: Boolean = false,
    ) = buildJsonObject {
        put("name", name)
        val flags = info.requestedPermissionsFlags?.getOrNull(index)
        val granted = flags?.let { it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }
        if (granted != null) put("granted", granted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            flags != null && flags and PackageInfo.REQUESTED_PERMISSION_IMPLICIT != 0
        ) put("implicit", true)
        val state = policy(info.packageName, name)
        put("policy", state)
        if (managed) put("configured", true)
        val op = if (detailed) context.permissionAppOp(info.applicationInfo, name)?.code
            else reportedAppOp(info.applicationInfo, name, granted, state)
        op?.let { put("appOp", it) }
    }

    // Keep ordinary grants and denials compact. Preserve all three readings if policy and flag disagree.
    private fun reportedAppOp(app: ApplicationInfo?, name: String, granted: Boolean?, state: String): String? {
        if (granted == false && state != "grant") return null
        val conflict = granted == true && state == "deny" || granted == false && state == "grant"
        return context.permissionAppOp(app, name)
            ?.takeIf { conflict || it.blocked || it == PermissionAppOp.FOREGROUND }?.code
    }
}
