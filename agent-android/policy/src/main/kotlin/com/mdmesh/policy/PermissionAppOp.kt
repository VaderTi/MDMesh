/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.policy

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build

enum class PermissionAppOp(val code: String, val blocked: Boolean = false) {
    ALLOWED("allowed"),
    DEFAULT("default"),
    FOREGROUND("foreground"),
    IGNORED("ignored", blocked = true),
    ERRORED("errored", blocked = true),
}

/** Raw mode preserves foreground-only access even when the scanned app is in the background. */
@Suppress("DEPRECATION")
fun Context.permissionAppOp(app: ApplicationInfo?, permission: String): PermissionAppOp? = runCatching {
    if (app == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    val op = AppOpsManager.permissionToOp(permission) ?: return null
    val ops = getSystemService(AppOpsManager::class.java)
    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        ops.checkOpRawNoThrow(op, app.uid, app.packageName, null)
    } else {
        ops.unsafeCheckOpRawNoThrow(op, app.uid, app.packageName)
    }
    when (mode) {
        AppOpsManager.MODE_ALLOWED -> PermissionAppOp.ALLOWED
        AppOpsManager.MODE_DEFAULT -> PermissionAppOp.DEFAULT
        AppOpsManager.MODE_FOREGROUND -> PermissionAppOp.FOREGROUND
        AppOpsManager.MODE_IGNORED -> PermissionAppOp.IGNORED
        AppOpsManager.MODE_ERRORED -> PermissionAppOp.ERRORED
        else -> null
    }
}.getOrNull()
