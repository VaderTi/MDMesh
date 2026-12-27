/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.command.handlers.AppPermissionReader
import com.mdmesh.core.command.handlers.applyLocation
import com.mdmesh.core.kiosk.KioskApplier
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.devicepolicy.InventoryQueries
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.PermissionOrigins
import com.mdmesh.policy.backgroundLocationRestricted
import com.mdmesh.policy.isRuntimePermission
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.DeviceAction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/** Runs in the target Android user's process. No caller-supplied user id is passed to PackageManager or DPM. */
class UserAppPermissions @Inject constructor(
    @ApplicationContext private val context: Context,
    private val handle: DpmHandle,
    private val writer: AppRuntimePermissions,
    private val lock: PermissionGrantLock,
    private val kiosk: KioskApplier,
    store: ConfigStateStore,
) {
    private val pm get() = context.packageManager
    private val reader = AppPermissionReader(context, handle, store)
    private val rules by lazy {
        UserPermissionRules(context.getSharedPreferences("mdm_user_permission_rules", Context.MODE_PRIVATE))
    }

    internal suspend fun perform(
        command: CommandEnvelope, request: UserAppRequest, authorized: (Long) -> Boolean,
    ): CommandResult {
        val job = currentCoroutineContext()
        fun ready() {
            job.ensureActive()
            check(UserAppRequest.current(command) && authorized(request.serialNumber))
        }
        return try {
            lock.withLock {
                ready()
                if (command.type == DeviceAction.USER_PERMISSION_INVENTORY) {
                    return@withLock CommandResults.done(command, inventory(request.serialNumber, ::ready))
                }
                val before = snapshot(request)
                if (command.type == DeviceAction.USER_PERMISSIONS_SCAN) {
                    CommandResults.done(command, before.detail(emptyList()))
                } else if (command.type != DeviceAction.USER_PERMISSIONS_SET || before.readOnlyReason != null ||
                    request.revision != before.revision) {
                    CommandResults.failed(command, "Permissions changed, scan again")
                } else {
                    val detail = executeBatch(request, before, ::ready)
                    CommandResults.done(command, detail)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: PackageManager.NameNotFoundException) {
            CommandResults.failed(command, "Installation changed, refresh the app list")
        } catch (_: Exception) {
            CommandResults.failed(command, "User permissions unavailable, scan again")
        }
    }

    private fun inventory(serial: Long, ready: () -> Unit): String {
        ready()
        val users = context.getSystemService(android.os.UserManager::class.java)
        check(users.isUserUnlocked)
        val packages = InventoryQueries.packages(pm, PackageManager.GET_PERMISSIONS)
        check(packages.any { it.packageName == context.packageName })
        val eligible = packages.filter { it.isInstalledUserApp() }.sortedBy { it.packageName }
        val collectedAt = System.currentTimeMillis()
        val apps = mutableListOf<kotlinx.serialization.json.JsonObject>()
        fun detail(complete: Boolean = apps.size == eligible.size) = buildJsonObject {
            put("serialNumber", serial)
            put("collectedAt", collectedAt)
            put("totalApps", eligible.size)
            put("complete", complete)
            put("apps", kotlinx.serialization.json.JsonArray(apps))
        }.toString()
        var usedBytes = detail(complete = false).encodeToByteArray().size
        for (info in eligible) {
            ready()
            val permissions = pm.runtimePermissions(info)
            if (permissions.size > MAX_PERMISSIONS) continue
            val rows = permissions.map { (index, name) ->
                reader.permission(info, index, name, false, detailed = true)
            }
            val app = buildJsonObject {
                put("pkg", info.packageName)
                put("label", runCatching { pm.getApplicationLabel(checkNotNull(info.applicationInfo)).toString() }
                    .getOrDefault(info.packageName).take(MAX_LABEL_LENGTH))
                put("permissions", kotlinx.serialization.json.JsonArray(rows))
            }
            val bytes = app.toString().encodeToByteArray().size + if (apps.isEmpty()) 0 else 1
            if (usedBytes + bytes <= MAX_INVENTORY_BYTES) {
                apps.add(app)
                usedBytes += bytes
            }
        }
        ready()
        check(users.isUserUnlocked)
        return detail()
    }

    private fun executeBatch(
        target: UserAppRequest, before: UserPermissionSnapshot, ready: () -> Unit,
    ): String {
        val edits = target.changes.map { PermissionEdit.parse(target.packageName, it, before.rows.keys) }
        val saved = rules.read(target)
        val results = edits.map { edit ->
            if (!before.allows(edit)) PermissionResult(edit.key, "blocked")
            else applyEdit(target, edit, remember = target.serialNumber > 0, ready)
        }
        ready()
        // The last write can affect an earlier member of the same group. Only the final read-back
        // may authorize automatic grants on subsequent boots. Keep old denials on a partial failure.
        val after = snapshot(target)
        val verified = results.zip(edits) { result, edit ->
            if (result.reason != null) result
            else if (!after.confirms(edit, written = true)) PermissionResult(edit.key, "unconfirmed")
            else {
                ready()
                reader.origins.record(current(target), target.serialNumber, edit)
                result
            }
        }
        if (target.serialNumber == 0L) return snapshot(target).resultDetail(edits, verified)
        val next = rules.read(target).toMutableMap()
        edits.zip(verified).forEach { (edit, result) ->
            if (result.reason == null) {
                next.keys.removeAll(edit.values.keys)
                next.putAll(edit.values.filterValues { it != "default" })
            } else if (after.unchanged(before, edit)) {
                next.putAll(saved.filterKeys { it in edit.values })
            }
        }
        ready()
        current(target)
        rules.save(target, next)
        return snapshot(target).resultDetail(edits, verified)
    }

    private fun current(target: UserAppRequest): PackageInfo {
        val info = pm.installedUserApp(target.packageName)
        if (!info.matches(target) || info.firstInstallTime != target.firstInstallTime) {
            throw PackageManager.NameNotFoundException()
        }
        return info
    }

    private fun readOnly(info: PackageInfo): String? {
        val pkg = info.packageName
        return when {
            pkg == context.packageName || handle.dpm.activeAdmins.orEmpty().any { it.packageName == pkg } -> "protected"
            pm.getPackagesForUid(checkNotNull(info.applicationInfo).uid)?.singleOrNull() != pkg -> "sharedUid"
            kiosk.protectsApp(pkg) -> "kiosk"
            else -> null
        }
    }

    private fun managed(target: UserAppRequest) = if (target.serialNumber == 0L)
        reader.configured().filter { it.first == target.packageName }.map { it.second }.toSet() else emptySet()

    private fun snapshot(target: UserAppRequest): UserPermissionSnapshot {
        val info = current(target)
        val configured = managed(target)
        val canGrantSensors = handle.sensors()
        val saved = rules.read(target)
        val permissions = pm.runtimePermissions(info)
        check(permissions.size <= MAX_PERMISSIONS)
        val rows = permissions.associate { (index, name) ->
            name to buildJsonObject {
                reader.permission(info, index, name, name in configured, detailed = true)
                    .forEach { (key, value) -> put(key, value) }
                put("canGrant", PermissionEdit.canGrant(name, canGrantSensors))
                saved[name]?.let { put("rule", it) }
            }
        }
        val recordedDenials = rows.keys.filterTo(mutableSetOf()) { name ->
            reader.origins.get(info, name, "deny") in setOf("manual", "user")
        }
        val backgroundRestricted = context.backgroundLocationRestricted(info)
        return UserPermissionSnapshot(target, rows, readOnly(info), recordedDenials, backgroundRestricted)
    }

    private fun applyEdit(
        target: UserAppRequest, edit: PermissionEdit, remember: Boolean, ready: () -> Unit,
    ): PermissionResult {
        val info = current(target)
        val names = pm.runtimePermissions(info).map { it.value }.toSet()
        if (readOnly(info) != null || !edit.allowed(names, managed(target), handle.sensors())) {
            return PermissionResult(edit.key, "blocked")
        }
        fun write(name: String, state: String) {
            ready()
            check(readOnly(current(target)) == null)
            check(state != "grant" || PermissionEdit.canGrant(name, handle.sensors()))
            check(writer.set(target.packageName, name, state) == AppPermissionOutcome.Applied)
        }
        ready()
        // Retire any previous automatic grants before asking Android to revoke them. A process death
        // or a partly confirmed change must never cause a later startup to grant them again.
        if (remember) rules.suspendGrants(target, edit)
        return try {
            if (edit.key == PermissionEdit.LOCATION) {
                applyLocation(edit.values, { reader.locationState(info, it) }, ::write)
            } else {
                write(edit.key, edit.values.getValue(edit.key))
            }
            ready()
            PermissionResult(edit.key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PermissionResult(edit.key, "failed")
        }
    }

    /** Called only by the secondary's worker on startup and package replacement. Missed broadcasts
     * cannot carry an old rule into a fresh installation. Unavailable users never fall back to Owner. */
    suspend fun reconcile(serial: Long, pkg: String?, authorized: (Long) -> Boolean) {
        val job = currentCoroutineContext()
        fun ready() {
            job.ensureActive()
            check(serial > 0 && authorized(serial))
        }
        ready()
        val packages = lock.withLock { rules.packages.filter { pkg == null || it == pkg } }
        var failed = false
        for (name in packages) {
            ready()
            try {
                lock.withLock {
                    ready()
                    if (!reconcilePackage(serial, name, ::ready)) failed = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // One temporarily unreadable package must not prevent an unrelated denial.
                failed = true
            }
        }
        check(!failed) { "Some permission rules need a fresh check" }
    }

    private fun reconcilePackage(serial: Long, name: String, ready: () -> Unit): Boolean {
        val info = try {
            pm.installedUserApp(name)
        } catch (_: PackageManager.NameNotFoundException) {
            rules.forget(name)
            return true
        }
        val target = UserAppRequest(serial, name, info.longVersionCode,
            signerSha256 = checkNotNull(LocalUserApps.signer(info)), firstInstallTime = info.firstInstallTime)
        val requested = pm.runtimePermissions(info).map { it.value }.toSet()
        rules.retainRequested(target, requested)
        val edits = rules.edits(target)
        val scan = snapshot(target)
        val missing = edits.filter { scan.allows(it) && !scan.confirms(it) }
        val written = missing.filter { applyEdit(target, it, remember = false, ready).reason == null }
        val verified = if (written.isEmpty()) emptyList() else {
            val after = snapshot(target)
            written.filter { after.confirms(it, written = true) }
        }
        verified.forEach { edit ->
            ready()
            reader.origins.record(current(target), target.serialNumber, edit)
        }
        return verified.size == missing.size
    }

    private companion object {
        const val MAX_LABEL_LENGTH = 160
        const val MAX_INVENTORY_BYTES = 48 * 1024
        const val MAX_PERMISSIONS = 256
    }
}

private fun PackageInfo.isInstalledUserApp(): Boolean {
    val flags = checkNotNull(applicationInfo).flags
    val system = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
    return flags and ApplicationInfo.FLAG_INSTALLED != 0 && flags and system == 0
}

@Suppress("DEPRECATION")
private fun PackageManager.installedUserApp(pkg: String): PackageInfo =
    getPackageInfo(pkg, PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES)
        .also { check(it.isInstalledUserApp()) }

private fun PermissionOrigins.record(info: PackageInfo, serial: Long, edit: PermissionEdit) {
    val origin = if (serial == 0L) "manual" else "user"
    edit.values.forEach { (name, state) -> record(info, name, state, origin) }
}

private fun UserPermissionSnapshot.resultDetail(edits: List<PermissionEdit>, results: List<PermissionResult>): String =
    detail(results.zip(edits) { result, edit ->
        if (result.reason == null && !confirms(edit)) PermissionResult(edit.key, "unconfirmed") else result
    })

private fun PackageManager.runtimePermissions(info: PackageInfo) = info.requestedPermissions.orEmpty().withIndex()
    .filter { isRuntimePermission(it.value) == true }

internal fun DpmHandle.sensors() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
    runCatching { dpm.canAdminGrantSensorsPermissions() }.getOrDefault(false)
