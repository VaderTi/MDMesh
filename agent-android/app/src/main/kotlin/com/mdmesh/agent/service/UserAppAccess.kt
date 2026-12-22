/*
 * Copyright (C) 2026 the MDMesh contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mdmesh.agent.service

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import com.mdmesh.agent.admin.AdminReceiver
import java.security.MessageDigest
import java.util.Base64

/** Only the local DPC may join the device's affiliation. No enrollment credentials cross the user boundary. */
internal class UserAppAccess(val context: Context) {
    val admin = AdminReceiver.componentName(context)
    val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val users = context.getSystemService(UserManager::class.java)
    private val self = Process.myUserHandle()

    fun owner(): Boolean = users.isSystemUser && users.isUserUnlocked &&
        users.getSerialNumberForUser(self) == 0L && dpm.isDeviceOwnerApp(admin.packageName)

    private fun secondary(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        !users.isSystemUser && users.isUserUnlocked && dpm.isProfileOwnerApp(admin.packageName) &&
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) !users.isProfile else !users.isManagedProfile

    /** Reject a recycled handle, a related profile, or an owner that no longer has the right to bind. */
    fun target(serial: Long): UserHandle? = runCatching {
        require(serial > 0 && owner())
        val user = checkNotNull(users.getUserForSerialNumber(serial))
        check(user != self && user !in users.userProfiles)
        check(user in dpm.getSecondaryUsers(admin) && user in dpm.getBindDeviceAdminTargetUsers(admin))
        user.takeIf { users.getSerialNumberForUser(it) == serial }
    }.getOrNull()

    fun canServe(serial: Long): Boolean = runCatching {
        serial > 0 && users.getSerialNumberForUser(self) == serial && prepare(secondaryOnly = true) &&
            users.getUserForSerialNumber(serial) == self && dpm.isAffiliatedUser &&
            users.getUserForSerialNumber(0) in dpm.getBindDeviceAdminTargetUsers(admin)
    }.getOrDefault(false)

    /** Same package and organization on the same hardware give the same enrollment-specific ID (API 31+).
     * No shared fleet constant or fallback Android ID. Preserve unrelated affiliations. */
    fun prepare(): Boolean = prepare(secondaryOnly = false)

    private fun prepare(secondaryOnly: Boolean): Boolean = synchronized(LOCK) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@synchronized false
        runCatching {
            check((!secondaryOnly && owner()) || secondary())
            // Android rejects a conflicting organization. Validate once per process even for an existing ESID.
            val current = dpm.enrollmentSpecificId.takeIf { it.isNotBlank() }?.let { affiliation(it) }
            val required = if (current == null || current != verified) {
                dpm.setOrganizationId(AdminReceiver.ORGANIZATION_ID)
                affiliation(dpm.enrollmentSpecificId)
            } else current
            verified = required
            ensureAffiliation(required, { dpm.getAffiliationIds(admin) }, { dpm.setAffiliationIds(admin, it) })
        }.getOrDefault(false)
    }

    companion object {
        private val LOCK = Any()
        private var verified: String? = null

        /** Read live policy on every check. Only a write needs a second read for confirmation. */
        internal fun ensureAffiliation(
            required: String,
            read: () -> Set<String>,
            write: (Set<String>) -> Unit,
        ): Boolean {
            val existing = read()
            if (required in existing) return true
            write(existing + required)
            return required in read()
        }

        internal fun affiliation(id: String): String {
            require(id.isNotBlank())
            val digest = MessageDigest.getInstance("SHA-256").digest("mdmesh/user-apps/v1/$id".encodeToByteArray())
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }
    }
}

/** Existing secondary installs don't receive a new onEnabled when the agent is upgraded. */
internal fun BroadcastReceiver.secondaryUser(context: Context): Boolean {
    if (context.getSystemService(UserManager::class.java).isSystemUser) return false
    runAsync("joining the device owner's inventory") { UserAppAccess(context.applicationContext).prepare() }
    return true
}
