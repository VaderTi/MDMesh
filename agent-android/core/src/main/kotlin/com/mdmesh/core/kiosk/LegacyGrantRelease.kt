/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.kiosk

import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.kiosk.KioskGuardControl

/** DEFAULT unlocks the existing decision without granting or denying. */
internal class LegacyGrantRelease(
    private val control: KioskGuardControl,
    private val store: ConfigStateStore,
    private val ownPackage: String,
    private val rules: () -> Set<String>,
    private val legacyState: (String, Long, String) -> Int?,
    private val clearLegacyState: (String, Long, String, Int) -> Boolean,
) {
    /** Called under the shared permission lock. */
    fun release(): Boolean {
        if (store.legacyGrantMigrationVersion >= VERSION) return true
        return control.runtimePermissionsByApp()?.let { migrate(it) } ?: false
    }

    private fun migrate(apps: Map<String, List<String>>): Boolean {
        val managed = rules()
        var complete = true
        for ((pkg, permissions) in apps.filterKeys { it != ownPackage }) {
            val candidates = permissions.filter { KioskGuard.pair(pkg, it) !in managed }
            if (candidates.isNotEmpty() && !releaseApp(pkg, candidates)) complete = false
        }
        return complete && store.finishLegacyGrants(VERSION)
    }

    private fun releaseApp(pkg: String, candidates: List<String>): Boolean {
        val installed = control.firstInstallTime(pkg) ?: return false
        var complete = true
        for (name in candidates) {
            // Old installer preferences and GuardRecord.denied do not identify an installation.
            val expected = legacyState(pkg, installed, name)
            if (expected != null && !releaseGrant(pkg, installed, name, expected)) {
                complete = false
            }
        }
        return complete
    }

    private fun releaseGrant(pkg: String, installed: Long, name: String, expected: Int): Boolean {
        val current = control.grantState(pkg, name)
        if (control.firstInstallTime(pkg) != installed) return false
        return when (current) {
            PERMISSION_GRANT_STATE_DEFAULT -> clearLegacyState(pkg, installed, name, expected)
            expected -> control.setGrantState(pkg, name, PERMISSION_GRANT_STATE_DEFAULT) &&
                clearLegacyState(pkg, installed, name, expected)
            // DPM can read GRANTED as DENIED while sensor privacy restricts access. Retry without changing it.
            else -> false
        }
    }

    private companion object {
        const val VERSION = 2
    }
}
