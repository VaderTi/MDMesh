/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.agent.service

import android.content.Context
import android.os.Process
import android.os.UserManager
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mdmesh.core.users.UserAppPermissions
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/** No device check-in in a secondary. Apply only that user's previously confirmed permission rules. */
@HiltWorker
class UserPermissionWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val permissions: UserAppPermissions,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val users = applicationContext.getSystemService(UserManager::class.java)
        val serial = users.getSerialNumberForUser(Process.myUserHandle())
        val access = UserAppAccess(applicationContext)
        return try {
            check(access.canServe(serial))
            permissions.reconcile(serial, inputData.getString(PACKAGE), access::canServe)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val PACKAGE = "package"

        fun schedule(context: Context, pkg: String? = null) {
            val users = context.getSystemService(UserManager::class.java)
            if (users.isSystemUser || !users.isUserUnlocked) return
            val request = OneTimeWorkRequestBuilder<UserPermissionWorker>()
                .setInputData(workDataOf(PACKAGE to pkg)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "user-permissions:${pkg ?: "*"}", ExistingWorkPolicy.APPEND_OR_REPLACE, request,
            )
        }
    }
}
