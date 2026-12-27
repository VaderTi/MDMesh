package com.mdmesh.core.command.handlers

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.kiosk.KioskApplier
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.core.users.PermissionEdit
import com.mdmesh.core.users.sensors
import com.mdmesh.devicepolicy.InventoryQueries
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
    store: ConfigStateStore,
    private val kiosk: KioskApplier? = null,
) : CommandHandler {
    override val type = "apps.permissions"
    private val reader = AppPermissionReader(context, handle, store)
    private val pm get() = context.packageManager

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val payload = command.payload
        if (payload != null) {
            if (payload.isNotEmpty()) lock.withLock {
                if ("release" in payload) {
                    check(handle.dpm.isDeviceOwnerApp(context.packageName)) { "Owner required" }
                    PermissionRelease(context, reader, writer) { info ->
                        releaseProtected(info, admins())
                    }.apply(payload)
                } else if ("locationMode" in payload) {
                    require("permission" !in payload && "state" !in payload) { "Ambiguous permissions command" }
                    changeLocation(ProtocolJson.json.decodeFromJsonElement(LocationChange.serializer(), payload))
                } else {
                    applyChange(PermissionChange.parse(payload))
                }
            }
        }
        CommandResults.done(command, snapshot().toString())
    }.getOrElse { CommandResults.failed(command, it.message ?: "Permission scan failed") }

    private fun changeLocation(change: LocationChange) {
        val pkg = change.pkg
        require(pkg != context.packageName) { "The management agent is protected" }
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val runtime = info.requestedPermissions.orEmpty()
            .filterTo(mutableSetOf()) { pm.isRuntimePermission(it) == true }
        val plan = change.plan(runtime, reader.configured())
        applyLocation(
            plan,
            { name -> reader.locationState(info, name) },
            { name, state -> applyChange(PermissionChange(pkg, name, state), record = false) },
        )
        val current = pm.getPackageInfo(pkg, 0)
        check(current.firstInstallTime == info.firstInstallTime) { "Installation changed during the permission update" }
        plan.forEach { (name, state) -> reader.origins.record(current, name, state, "manual") }
    }

    private fun applyChange(change: PermissionChange, record: Boolean = true) {
        val (pkg, name, state) = change
        require(pkg != context.packageName) { "The management agent is protected" }
        require((pkg to name) !in reader.configured()) { "Edit this permission on the device or in its configuration" }
        val info = pm.getPackageInfo(pkg, 0)
        when (val result = writer.set(pkg, name, state)) {
            AppPermissionOutcome.Applied -> {
                val current = pm.getPackageInfo(pkg, 0)
                check(current.firstInstallTime == info.firstInstallTime) { "Installation changed. Scan again." }
                if (record) reader.origins.record(current, name, state, "manual")
            }
            AppPermissionOutcome.NotInstalled -> error("App no longer installed")
            AppPermissionOutcome.NotRequested -> error("Permission not requested")
            AppPermissionOutcome.Unsupported -> error("Unsupported owner or Android version")
            is AppPermissionOutcome.Failed -> error(result.reason)
        }
    }

    private fun admins() = handle.dpm.activeAdmins.orEmpty().map { it.packageName }.toSet()

    private fun releaseProtected(info: PackageInfo, admins: Set<String>): Boolean {
        val pkg = info.packageName
        if (pkg == context.packageName || pkg in admins || kiosk?.protectsApp(pkg) == true) return true
        return info.applicationInfo?.let { pm.getPackagesForUid(it.uid)?.singleOrNull() } != pkg
    }

    private fun snapshot() = buildJsonObject {
        val admins = runCatching { admins() }.getOrNull()
        val managed = lock.withLock { reader.configured() }
        val types = mutableMapOf<String, Boolean>()
        val sensors = handle.sensors()
        put("agent", context.packageName)
        put("locationModes", true)
        if (admins != null && handle.dpm.isDeviceOwnerApp(context.packageName)) put("releaseVersion", 1)
        put("apps", buildJsonArray {
            for (info in InventoryQueries.packages(pm, PackageManager.GET_PERMISSIONS)) {
                val app = info.applicationInfo
                val flags = app?.flags ?: 0
                add(buildJsonObject {
                    put("pkg", info.packageName)
                    put("firstInstallTime", info.firstInstallTime)
                    if (admins != null && runCatching { releaseProtected(info, admins) }.getOrDefault(true)) {
                        put("releaseProtected", true)
                    }
                    val version = info.longVersionCode
                    if (version in 1..MAX_SAFE_VERSION_CODE) put("versionCode", version)
                    val label = runCatching { app?.loadLabel(pm)?.toString()?.take(MAX_LABEL_LENGTH) }
                    put("label", label.getOrNull() ?: info.packageName)
                    val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                    put("system", flags and systemFlags != 0)
                    put("permissions", buildJsonArray {
                        info.requestedPermissions?.forEachIndexed { index, name ->
                            if (types.getOrPut(name) { pm.isRuntimePermission(name) == true }) {
                                val configured = (info.packageName to name) in managed
                                val row = reader.permission(info, index, name, configured)
                                val canGrant = JsonPrimitive(PermissionEdit.canGrant(name, sensors))
                                add(JsonObject(row + ("canGrant" to canGrant)))
                            }
                        }
                    })
                })
            }
        })
    }
}
