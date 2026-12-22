/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.kiosk

import android.Manifest
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.kiosk.KioskGuardControl
import com.mdmesh.policy.PermissionGrantLock

/** Retire the old install baseline once. DEFAULT unlocks the existing decision without granting or denying. */
internal class LegacyGrantRelease(
    private val control: KioskGuardControl,
    private val store: ConfigStateStore,
    private val ownPackage: String,
    private val rules: () -> Set<String>,
    private val lock: PermissionGrantLock,
) {
    fun release(): Boolean = lock.withLock {
        val all = store.grantAllManaged ?: return@withLock true
        val apps = control.runtimePermissionsByApp() ?: return@withLock false
        val tracked = store.installedByAgent
        val managed = rules()
        val excluded = if (control.canAdminGrantSensors()) background else restricted
        var complete = true
        for ((pkg, permissions) in apps) {
            if (!wasManaged(pkg, all, tracked)) continue
            for (name in permissions) {
                if (name in excluded || KioskGuard.pair(pkg, name) in managed) continue
                if (!releaseGrant(pkg, name)) complete = false
            }
        }
        complete && store.finishLegacyGrants()
    }

    private fun releaseGrant(pkg: String, name: String) = when (control.grantState(pkg, name)) {
        null -> false
        PERMISSION_GRANT_STATE_GRANTED -> control.setGrantState(pkg, name, PERMISSION_GRANT_STATE_DEFAULT)
        else -> true
    }

    private fun wasManaged(pkg: String, all: Boolean, tracked: Set<String>): Boolean {
        val inScope = all || pkg in tracked
        return inScope && pkg != ownPackage && control.installerOf(pkg) == ownPackage
    }

    private val background = setOf(
        Manifest.permission.ACCESS_BACKGROUND_LOCATION, "android.permission.BODY_SENSORS_BACKGROUND",
    )
    private val restricted = background + setOf(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.BODY_SENSORS,
        "android.permission.ACTIVITY_RECOGNITION",
    )
}
