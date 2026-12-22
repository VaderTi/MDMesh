/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.command.handlers

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.isRuntimePermission
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val MAX_RELEASES = 100
private const val MAX_INSTALL_TIME = 9_007_199_254_740_991L
private val fields = setOf("pkg", "firstInstallTime", "permission", "origin")
private val location = setOf(ACCESS_BACKGROUND_LOCATION, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
private val identifier = Regex("[A-Za-z0-9_.]{1,255}")

internal data class ReleaseEntry(
    val pkg: String,
    val firstInstallTime: Long,
    val permission: String,
    val origin: String,
) {
    fun reserved(managed: Set<Pair<String, String>>) = (pkg to permission) in managed ||
        (permission in location && location.any { (pkg to it) in managed })

    companion object {
        fun parse(payload: JsonObject): List<ReleaseEntry> {
            require(payload.keys == setOf("release"))
            val items = payload.getValue("release").jsonArray
            require(items.size in 1..MAX_RELEASES)
            val seen = mutableSetOf<Pair<String, String>>()
            return items.map {
                val row = it.jsonObject
                require(row.keys == fields)
                fun text(key: String) = row.getValue(key).jsonPrimitive.also { value ->
                    require(value.isString && identifier.matches(value.content))
                }.content
                val installed = row.getValue("firstInstallTime").jsonPrimitive
                require(!installed.isString && installed.long in 1..MAX_INSTALL_TIME)
                val entry = ReleaseEntry(text("pkg"), installed.long, text("permission"), text("origin"))
                require(entry.origin == "unknown" || entry.origin == "legacy")
                require(seen.add(entry.pkg to entry.permission))
                entry
            }.sortedBy { permissionOrder(it.permission, AppRuntimePermissions.DEFAULT) }
        }
    }
}

/** Validate the whole preview before writing, then check each installation again under PermissionGrantLock. */
internal class PermissionRelease(
    private val context: Context,
    private val reader: AppPermissionReader,
    private val writer: AppRuntimePermissions,
    private val protected: (PackageInfo) -> Boolean,
) {
    fun apply(payload: JsonObject) {
        val entries = ReleaseEntry.parse(payload)
        val managed = reader.configured()
        entries.forEach { verify(it, managed) }
        entries.forEachIndexed { index, entry ->
            val result = runCatching {
                verify(entry, reader.configured())
                writer.release(entry.pkg, entry.permission)
            }
            check(result.getOrNull() == AppPermissionOutcome.Applied) {
                "Confirmed $index of ${entries.size}. Scan again to verify remaining permissions."
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verify(entry: ReleaseEntry, managed: Set<Pair<String, String>>) {
        val (pkg, time, name) = entry
        require(pkg != context.packageName && !entry.reserved(managed)) { "Protected permission. Scan again." }
        val pm = context.packageManager
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        require(info.firstInstallTime == time) { "Installation changed. Scan again." }
        require(!protected(info)) { "Protected or shared UID" }
        val index = info.requestedPermissions.orEmpty().indexOf(name)
        require(index >= 0 && pm.isRuntimePermission(name) == true) { "Permission changed. Scan again." }
        val row = reader.permission(info, index, name, managed = false)
        val fixed = row["fixed"]?.jsonPrimitive?.content == "true"
        require(fixed && row["origin"]?.jsonPrimitive?.content == entry.origin) {
            "Permission ownership changed. Scan again."
        }
    }
}
