/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.UserManager
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.command.handlers.AppInstallHandler
import com.mdmesh.core.config.ConfigAppUninstaller
import com.mdmesh.core.config.ConfigApplier
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.install.InstallOutcome
import com.mdmesh.core.kiosk.KioskApplier
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.DeviceAction
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject

/** In the target process only. Android uses this caller's user. */
@Suppress("LongParameterList") // Explicit bindings for the package and permission operations.
class UserAppLocal @Inject constructor(
    @ApplicationContext private val context: Context,
    private val handle: DpmHandle,
    private val installer: InstallManager,
    private val store: ConfigStateStore,
    private val kiosk: KioskApplier,
    applier: ConfigApplier,
    private val permissions: Lazy<UserAppPermissions>,
) {
    private val afterInstall = AppInstallHandler.afterInstall(
        store, { applier.applyAfterInstall(it, allowUninstall = false) }, kiosk,
    )
    private val protection = ConfigAppUninstaller(context, installer, kiosk::protectsApp)

    @Suppress("DEPRECATION")
    private fun info(pkg: String): PackageInfo? = try {
        context.packageManager.getPackageInfo(
            pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.GET_SIGNING_CERTIFICATES,
        )
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun PackageInfo?.installed() =
        this != null && checkNotNull(applicationInfo).flags and ApplicationInfo.FLAG_INSTALLED != 0

    private fun blocked(request: UserAppRequest, current: PackageInfo?, remove: Boolean): String? {
        val pkg = request.packageName
        val restriction = if (remove) UserManager.DISALLOW_UNINSTALL_APPS else UserManager.DISALLOW_INSTALL_APPS
        return when {
            pkg == context.packageName || current.isSystem() -> "Protected package"
            handle.users.hasUserRestriction(restriction) -> "Android policy blocks this operation"
            remove -> removalProblem(request, current)
            conflictsWithConfig(pkg) -> "Conflicts with the app policy"
            current != null && current.longVersionCode > request.versionCode -> "Downgrade blocked"
            request.sourceSerialNumber != null && current != null && !current.matches(request) ->
                "Device package changed, refresh the app list"
            else -> null
        }
    }

    private fun PackageInfo?.isSystem() = this != null && checkNotNull(applicationInfo).flags and SYSTEM != 0

    private fun conflictsWithConfig(pkg: String): Boolean {
        val config = store.delivered ?: store.load() ?: return false
        val access = config.appAccess
        return pkg in config.appUninstallPackages || (access?.enabled == true && pkg !in access.allowedPackages)
    }

    private fun removalProblem(request: UserAppRequest, current: PackageInfo?): String? {
        val pkg = request.packageName
        return when {
            current == null || !current.installed() || !current.matches(request) ||
                current.firstInstallTime != request.firstInstallTime -> "Installation changed, refresh the app list"
            protection.isProtected(pkg, checkNotNull(current.applicationInfo)) ||
                handle.dpm.isUninstallBlocked(handle.admin, pkg) -> "Protected package"
            else -> null
        }
    }

    internal suspend fun perform(
        command: CommandEnvelope,
        request: UserAppRequest,
        files: List<ParcelFileDescriptor>,
        authorized: (Long) -> Boolean,
    ): CommandResult = when (command.type) {
        in UserAppCommands.PERMISSION_TYPES -> permissions.get().perform(command, request, authorized)
        DeviceAction.USER_UNINSTALL, DeviceAction.USER_INSTALL_EXISTING, DeviceAction.USER_INSTALL ->
            changePackage(command, request, files, authorized)
        else -> CommandResults.unsupported(command, "Unknown user app command")
    }

    private suspend fun changePackage(
        command: CommandEnvelope,
        request: UserAppRequest,
        files: List<ParcelFileDescriptor>,
        authorized: (Long) -> Boolean,
    ): CommandResult {
        val pkg = request.packageName
        val remove = command.type == DeviceAction.USER_UNINSTALL
        val existing = command.type == DeviceAction.USER_INSTALL_EXISTING
        val current = info(pkg)
        blocked(request, current, remove)?.let { return CommandResults.failed(command, it) }
        val job = currentCoroutineContext()
        fun ready() {
            job.ensureActive()
            check(UserAppRequest.current(command) && authorized(request.serialNumber))
        }
        ready()
        val outcome = when {
            remove -> installer.uninstall(pkg, request.versionCode)
            current != null && current.installed() && current.matches(request) -> InstallOutcome.Success
            existing -> if (handle.dpm.installExistingPackage(handle.admin, pkg)) InstallOutcome.Success
                else InstallOutcome.Failure(null, "Device package unavailable")
            else -> installer.installForUser(request.install(), files) {
                check(blocked(request, info(pkg), false) == null)
                ready()
            }
        }
        return if (outcome == InstallOutcome.Success) verify(command, request, remove)
        else CommandResults.failed(command, reason(outcome))
    }

    private suspend fun verify(command: CommandEnvelope, request: UserAppRequest, remove: Boolean): CommandResult {
        val pkg = request.packageName
        val after = info(pkg)
        val verified = if (remove) !after.installed() else after != null && after.installed() && after.matches(request)
        if (!verified) return CommandResults.failed(command, "Package may have changed, check the app list")
        if (!remove && request.serialNumber == OWNER) afterInstall(pkg)
        return CommandResults.done(command, "serialNumber=${request.serialNumber}")
    }

    private fun reason(outcome: InstallOutcome): String = when ((outcome as? InstallOutcome.Failure)?.status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> "Android requires user confirmation"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked this operation"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "Insufficient device storage"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "Package or signature conflict"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Incompatible app"
        PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid APK"
        else -> "Operation not confirmed, check the app list"
    }

    private companion object {
        const val SYSTEM = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
    }
}

internal fun PackageInfo.matches(request: UserAppRequest) = longVersionCode == request.versionCode &&
    request.signerSha256 != null && LocalUserApps.signer(this) == request.signerSha256
