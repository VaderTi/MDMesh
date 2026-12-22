/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.command.handlers

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION as BACKGROUND
import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.PermissionAppOp
import com.mdmesh.policy.PermissionOrigins
import com.mdmesh.policy.backgroundLocationRestricted
import com.mdmesh.policy.permissionAppOp
import com.mdmesh.policy.wifi.DpmHandle
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Both reports read flags and policy in the calling Android user. The caller holds PermissionGrantLock
 * when checking which pairs are reserved by configuration, including a delivery still being applied. */
internal class AppPermissionReader(
    private val context: Context,
    private val handle: DpmHandle,
    private val store: ConfigStateStore,
) {
    val origins = PermissionOrigins(context)

    private fun origin(info: PackageInfo, permission: String, state: String, configured: Boolean): String = when {
        configured -> "configuration"
        state == "default" -> "unmanaged"
        // A system restriction can mask a Grant. Never offer an explicit lock as an unknown one.
        else -> origins.get(info, permission, state)
            ?: origins.get(info, permission, "grant")
            ?: origins.get(info, permission, "deny")
            ?: "unknown"
    }

    fun configured(): Set<Pair<String, String>> {
        val latest = (store.delivered ?: store.load())?.appPermissions.orEmpty()
        return (store.activeAppPermissions + latest)
            .flatMap { rule -> rule.permissions.keys.map { rule.packageName to it } }.toSet()
    }

    fun locationState(info: PackageInfo, name: String): LocationState {
        fun granted(permission: String) =
            context.packageManager.checkPermission(permission, info.packageName) == PackageManager.PERMISSION_GRANTED
        val flag = granted(name)
        // Background location may be enforced by the modes of the foreground permissions alone.
        val blocked = when {
            !flag -> false
            context.permissionAppOp(info.applicationInfo, name)?.blocked == true -> true
            name == BACKGROUND -> context.backgroundLocationRestricted(info)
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

    private fun JsonObjectBuilder.putFlags(flags: Int?): Boolean? {
        val granted = flags?.let { it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }
        if (granted != null) put("granted", granted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            flags != null && flags and PackageInfo.REQUESTED_PERMISSION_IMPLICIT != 0
        ) put("implicit", true)
        return granted
    }

    fun permission(
        info: PackageInfo, index: Int, name: String, managed: Boolean, detailed: Boolean = false,
    ) = buildJsonObject {
        put("name", name)
        val granted = putFlags(info.requestedPermissionsFlags?.getOrNull(index))
        val state = policy(info.packageName, name)
        put("policy", state)
        if (managed) put("configured", true)
        val op = if (detailed || granted != false || state == "grant") {
            context.permissionAppOp(info.applicationInfo, name)
        } else null
        val ambiguous = ambiguous(state, granted, op)
        if (detailed || ambiguous || noteworthy(granted, op)) {
            op?.let { put("appOp", it.code) }
        }
        put("origin", origin(info, name, state, managed))
        if (state != "unknown") put("fixed", state != "default")
        put("ambiguous", ambiguous)
        if (locationOff(name)) put("restriction", "location_off")
        else if (ambiguous && op?.blocked == true) put("restriction", "android")
    }

    private fun locationOff(name: String): Boolean =
        name in LOCATION && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && runCatching {
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false
        }.getOrDefault(false)

    private companion object {
        val LOCATION = setOf(COARSE, FINE, BACKGROUND)

        fun ambiguous(state: String, granted: Boolean?, op: PermissionAppOp?): Boolean =
            (state == "deny" && granted == true) || (state == "grant" && (granted == false || op?.blocked == true))

        fun noteworthy(granted: Boolean?, op: PermissionAppOp?): Boolean =
            granted != false && (op?.blocked == true || op == PermissionAppOp.FOREGROUND)
    }
}
