package com.mdmesh.core.command.handlers

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.isRuntimePermission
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
        val requested = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        val runtime = requested.filterTo(mutableSetOf()) { pm.isRuntimePermission(it) == true }
        val plan = change.plan(runtime, configured())
        applyLocation(
            plan,
            { name ->
                LocationState(policy(pkg, name), pm.checkPermission(name, pkg) == PackageManager.PERMISSION_GRANTED)
            },
            { name, state -> applyChange(PermissionChange(pkg, name, state)) },
        )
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
                    val label = runCatching { app?.loadLabel(pm)?.toString()?.take(MAX_LABEL_LENGTH) }
                    put("label", label.getOrNull() ?: info.packageName)
                    val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                    put("system", flags and systemFlags != 0)
                    put("permissions", buildJsonArray {
                        info.requestedPermissions?.forEachIndexed { index, name ->
                            if (types.getOrPut(name) { pm.isRuntimePermission(name) == true }) {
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
