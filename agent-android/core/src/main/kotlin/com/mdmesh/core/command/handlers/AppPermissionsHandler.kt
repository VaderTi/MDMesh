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
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionAppOp
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.isRuntimePermission
import com.mdmesh.policy.permissionAppOp
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_LABEL_LENGTH = 128
private const val MAX_SAFE_VERSION_CODE = 9_007_199_254_740_991L

internal data class PermissionChange(val pkg: String, val name: String, val state: String) {
    companion object {
        fun parse(payload: JsonObject): PermissionChange {
            fun field(key: String) = (payload[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }
                ?.content ?: error("Missing $key")
            return PermissionChange(field("pkg"), field("permission"), field("state")).also {
                require(it.state in setOf("default", "grant", "deny")) { "Unknown policy" }
            }
        }
    }
}

/** A scan or a one-time command. A one-time command cannot replace a managed rule. */
@Suppress("DEPRECATION")
class AppPermissionsHandler(
    private val context: Context,
    private val handle: DpmHandle,
    private val writer: AppRuntimePermissions,
    private val lock: PermissionGrantLock,
    private val store: ConfigStateStore,
) : CommandHandler {
    override val type = "apps.permissions"
    private val pm get() = context.packageManager

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val payload = command.payload
        if (payload != null) {
            if (payload.isNotEmpty()) lock.withLock {
                if ("locationMode" in payload) {
                    require("permission" !in payload && "state" !in payload) { "Ambiguous permissions command" }
                    changeLocation(ProtocolJson.json.decodeFromJsonElement(LocationChange.serializer(), payload))
                } else {
                    applyChange(PermissionChange.parse(payload))
                }
            }
        }
        CommandResults.done(command, snapshot().toString())
    }.getOrElse { CommandResults.failed(command, it.message ?: "Permission scan failed") }

    private fun configured(): Set<Pair<String, String>> {
        val latest = (store.delivered ?: store.load())?.appPermissions.orEmpty()
        return (store.activeAppPermissions + latest)
            .flatMap { rule -> rule.permissions.keys.map { rule.packageName to it } }.toSet()
    }

    private fun changeLocation(change: LocationChange) {
        val pkg = change.pkg
        require(pkg != context.packageName) { "The management agent is protected" }
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val runtime = info.requestedPermissions.orEmpty()
            .filterTo(mutableSetOf()) { pm.isRuntimePermission(it) == true }
        val plan = change.plan(runtime, configured())
        applyLocation(
            plan,
            { name -> locationState(info, name, plan.keys) },
            { name, state -> applyChange(PermissionChange(pkg, name, state)) },
        )
    }

    private fun locationState(info: PackageInfo, name: String, group: Set<String>): LocationState {
        fun granted(permission: String) =
            pm.checkPermission(permission, info.packageName) == PackageManager.PERMISSION_GRANTED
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

    private fun applyChange(change: PermissionChange) {
        val (pkg, name, state) = change
        require(pkg != context.packageName) { "The management agent is protected" }
        require((pkg to name) !in configured()) { "Edit this permission on the device or in its configuration" }
        when (val result = writer.set(pkg, name, state)) {
            AppPermissionOutcome.Applied -> Unit
            AppPermissionOutcome.NotInstalled -> error("App no longer installed")
            AppPermissionOutcome.NotRequested -> error("Permission not requested")
            AppPermissionOutcome.Unsupported -> error("Unsupported owner or Android version")
            is AppPermissionOutcome.Failed -> error(result.reason)
        }
    }

    private fun policy(pkg: String, name: String) = runCatching {
        when (handle.dpm.getPermissionGrantState(handle.admin, pkg, name)) {
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED -> "grant"
            DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED -> "deny"
            DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT -> "default"
            else -> "unknown"
        }
    }.getOrDefault("unknown")

    private fun permission(info: PackageInfo, index: Int, name: String, managed: Boolean) = buildJsonObject {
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
        reportedAppOp(info.applicationInfo, name, granted, state)?.let { put("appOp", it) }
    }

    // Keep ordinary grants and denials compact. Preserve all three readings if policy and flag disagree.
    private fun reportedAppOp(app: ApplicationInfo?, name: String, granted: Boolean?, state: String): String? {
        if (granted == false && state != "grant") return null
        val conflict = granted == true && state == "deny" || granted == false && state == "grant"
        return context.permissionAppOp(app, name)
            ?.takeIf { conflict || it.blocked || it == PermissionAppOp.FOREGROUND }?.code
    }

    private fun snapshot() = buildJsonObject {
        val managed = lock.withLock { configured() }
        val types = mutableMapOf<String, Boolean>()
        put("agent", context.packageName)
        put("locationModes", true)
        put("apps", buildJsonArray {
            for (info in pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
                val app = info.applicationInfo
                val flags = app?.flags ?: 0
                add(buildJsonObject {
                    put("pkg", info.packageName)
                    val version = info.longVersionCode
                    if (version in 1..MAX_SAFE_VERSION_CODE) put("versionCode", version)
                    val label = runCatching { app?.loadLabel(pm)?.toString()?.take(MAX_LABEL_LENGTH) }
                    put("label", label.getOrNull() ?: info.packageName)
                    val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                    put("system", flags and systemFlags != 0)
                    put("permissions", buildJsonArray {
                        info.requestedPermissions?.forEachIndexed { index, name ->
                            if (types.getOrPut(name) { pm.isRuntimePermission(name) == true }) {
                                add(permission(info, index, name, (info.packageName to name) in managed))
                            }
                        }
                    })
                })
            }
        })
    }
}
