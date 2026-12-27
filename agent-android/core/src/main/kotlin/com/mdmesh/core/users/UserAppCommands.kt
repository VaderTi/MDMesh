/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.sync.PendingResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.DeviceAction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private typealias Route = suspend (CommandEnvelope, Long, List<File>) -> CommandResult

/** Only Owner communicates with the server. Each target has its own durable execution guard. */
@Singleton
class UserAppCommands @Inject constructor(
    @ApplicationContext private val context: Context,
    private val users: AndroidUsers,
    private val pending: PendingResults,
    private val reports: UserAppReports,
    private val installer: InstallManager,
    private val local: UserAppLocal,
) {
    private val dispatch by lazy { journal("dispatch") }
    private val execution by lazy { journal("execution") }

    private fun journal(name: String) =
        UserAppJournal(context.getSharedPreferences("mdm_user_apps_$name", Context.MODE_PRIVATE))

    fun handler(type: String, route: Route): CommandHandler = object : CommandHandler {
        override val type = type
        override val persistsResult = true

        override suspend fun handle(command: CommandEnvelope): CommandResult = withContext(Dispatchers.IO) {
            require(command.type == type && users.available())
            val request = UserAppRequest.parse(command)
            if (request.targetsProtectedAgent(type, context.packageName)) {
                return@withContext CommandResults.failed(command, "Protected package")
            }
            dispatch.once(command, pending::addNow) {
                try {
                    deliver(command, request, route)
                } finally {
                    if (type !in PERMISSION_TYPES) {
                        reports.invalidate(request.serialNumber, all = type == DeviceAction.USER_INSTALL)
                    }
                }
            }
        }
    }

    private suspend fun deliver(command: CommandEnvelope, request: UserAppRequest, route: Route): CommandResult {
        if (command.type != DeviceAction.USER_INSTALL) {
            val existing = command.type == DeviceAction.USER_INSTALL_EXISTING
            return if (existing && !request.verifiedSource(reports.live(checkNotNull(request.sourceSerialNumber)))) {
                CommandResults.failed(command, "Source unavailable or changed, refresh the app list")
            } else route(request.local(command), request.serialNumber, emptyList())
        }
        return installer.withVerifiedApks(request.install(), {
            CommandResults.failed(command, "APK download or integrity check failed")
        }) { files ->
            val signer = archiveSigner(files, request)
            if (signer == null) CommandResults.failed(command, "APK package, signature or version mismatch")
            else route(request.copy(signerSha256 = signer).local(command), request.serialNumber, files)
        }
    }

    /** Parse the base APK on the device. PackageInstaller additionally checks the full split set at commit. */
    @Suppress("DEPRECATION")
    private fun archiveSigner(files: List<File>, request: UserAppRequest): String? =
        files.firstNotNullOfOrNull { file ->
            context.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
                ?.takeIf { it.packageName == request.packageName && it.longVersionCode == request.versionCode }
                ?.let(LocalUserApps::signer)
        }

    suspend fun executeLocal(
        command: CommandEnvelope,
        files: List<ParcelFileDescriptor>,
        authorized: (Long) -> Boolean,
    ): CommandResult = withContext(Dispatchers.IO) {
        val request = UserAppRequest.parse(command, local = true)
        // Check before journal replay as well as under the operation lock in the local handler.
        if (!authorized(request.serialNumber)) return@withContext CommandResults.failed(command, UNAVAILABLE)
        if (request.targetsProtectedAgent(command.type, context.packageName)) {
            return@withContext CommandResults.failed(command, "Protected package")
        }
        val count = if (command.type == DeviceAction.USER_INSTALL) request.install().apkParts.size else 0
        require(files.size == count)
        require(command.type == DeviceAction.USER_PERMISSION_INVENTORY || request.signerSha256 != null)
        execution.once(command) {
            local.perform(command, request, files, authorized)
        }
    }

    companion object {
        const val UNAVAILABLE = "Managed user is unavailable, start and unlock the session"
        val PERMISSION_TYPES = setOf(
            DeviceAction.USER_PERMISSION_INVENTORY,
            DeviceAction.USER_PERMISSIONS_SCAN,
            DeviceAction.USER_PERMISSIONS_SET,
        )
        val TYPES = setOf(DeviceAction.USER_INSTALL_EXISTING, DeviceAction.USER_INSTALL, DeviceAction.USER_UNINSTALL) +
            PERMISSION_TYPES
    }
}
