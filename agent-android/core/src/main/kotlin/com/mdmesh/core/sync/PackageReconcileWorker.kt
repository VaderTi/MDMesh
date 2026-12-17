/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mdmesh.core.config.ConfigApplier
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class PackageReconcileWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val applier: ConfigApplier,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val pkg = inputData.getString(PACKAGE)
        return when {
            pkg == null -> Result.failure()
            else -> reconcile(pkg)
        }
    }

    private suspend fun reconcile(pkg: String): Result {
        val result = applier.applyAfterInstall(pkg, inputData.getBoolean(ADDED, false))
        return if (result == null || ConfigApplier.succeeded(result)) Result.success()
        else if (runAttemptCount < 2) Result.retry() else Result.failure()
    }
    companion object {
        private const val PACKAGE = "package"
        private const val ADDED = "added"
        fun schedule(context: Context, pkg: String, added: Boolean) {
            val request = OneTimeWorkRequestBuilder<PackageReconcileWorker>()
                .setInputData(workDataOf(PACKAGE to pkg, ADDED to added)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "package-reconcile:$pkg",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
        }
    }
}
