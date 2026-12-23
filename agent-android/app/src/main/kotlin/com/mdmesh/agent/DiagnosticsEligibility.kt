package com.mdmesh.agent

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager

/** Diagnostics are available only in the system-user session owned by this app's DPC. */
internal fun diagnosticsOwnerEligible(context: Context): Boolean =
    context.getSystemService(UserManager::class.java)?.isSystemUser == true &&
        context.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(context.packageName) == true
