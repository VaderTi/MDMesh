package com.mdmesh.core.command.handlers

import android.Manifest.permission
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

/** An explicit device command. Never replace a configuration rule with a local override. */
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
            if (payload.isNotEmpty()) lock.withLock { applyChange(PermissionChange.parse(payload)) }
        }
        CommandResults.done(command, snapshot().toString())
    }.getOrElse { CommandResults.failed(command, it.message ?: "Permission scan failed") }

    private fun configured() = (store.activeAppPermissions + store.delivered?.appPermissions.orEmpty())
        .flatMap { rule -> rule.permissions.keys.map { rule.packageName to it } }.toSet()

    private fun runtime(name: String): Boolean = try {
        pm.getPermissionInfo(name, 0).protection == PermissionInfo.PROTECTION_DANGEROUS
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun applyChange(change: PermissionChange) {
        val (pkg, name, state) = change
        require(pkg != context.packageName) { "The management agent is protected" }
        require((pkg to name) !in configured()) { "Edit this rule in the configuration" }
        require(runtime(name)) { "Not a runtime permission" }
        if (name == permission.ACCESS_BACKGROUND_LOCATION && state == "grant") {
            require(listOf(permission.ACCESS_COARSE_LOCATION, permission.ACCESS_FINE_LOCATION).any {
                pm.checkPermission(it, pkg) == PackageManager.PERMISSION_GRANTED
            }) { "Grant foreground location first" }
        }
        when (val result = writer.set(pkg, name, state)) {
            AppPermissionOutcome.Applied -> check(policy(pkg, name) == state) { "Android did not confirm this policy" }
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

    private fun snapshot() = buildJsonObject {
        val managed = lock.withLock { configured() }
        val types = mutableMapOf<String, Boolean>()
        put("agent", context.packageName)
        put("apps", buildJsonArray {
            for (info in pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
                val app = info.applicationInfo
                val flags = app?.flags ?: 0
                add(buildJsonObject {
                    put("pkg", info.packageName)
                    put("label", runCatching { app?.loadLabel(pm)?.toString()?.take(128) }.getOrNull() ?: info.packageName)
                    put("system", flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
                    put("permissions", buildJsonArray {
                        info.requestedPermissions?.forEachIndexed { index, name ->
                            if (types.getOrPut(name) { runtime(name) }) {
                                add(buildJsonObject {
                                    put("name", name)
                                    info.requestedPermissionsFlags?.getOrNull(index)?.let {
                                        put("granted", it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0)
                                    }
                                    put("policy", policy(info.packageName, name))
                                    if ((info.packageName to name) in managed) put("configured", true)
                                })
                            }
                        }
                    })
                })
            }
        })
    }
}
