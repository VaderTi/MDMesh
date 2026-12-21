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

package com.mdmesh.core.users

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import com.mdmesh.core.telemetry.EventSink
import com.mdmesh.kiosk.Boot
import com.mdmesh.proto.AndroidUsersSnapshot

/** Public Android APIs, scoped to the agent in the system user. */
internal interface UserDirectory {
    val owner: UserHandle
    fun isSystemDeviceOwner(): Boolean
    fun ownerForeground(): Boolean?
    fun secondary(): List<UserHandle>
    fun profiles(): List<UserHandle>
    fun serial(user: UserHandle): Long
    fun resolve(serial: Long): UserHandle?
    fun create(name: String): UserHandle?
    fun remove(user: UserHandle): Boolean
}

private class DeviceUsers(context: Context, private val admin: ComponentName) : UserDirectory {
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val users = context.getSystemService(UserManager::class.java)
    override val owner: UserHandle = Process.myUserHandle()

    override fun isSystemDeviceOwner() = users.isSystemUser && dpm.isDeviceOwnerApp(admin.packageName)
    override fun ownerForeground() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) users.isUserForeground else null
    override fun secondary(): List<UserHandle> = dpm.getSecondaryUsers(admin)
    override fun profiles(): List<UserHandle> = users.userProfiles
    override fun serial(user: UserHandle) = users.getSerialNumberForUser(user)
    override fun resolve(serial: Long): UserHandle? = users.getUserForSerialNumber(serial)
    override fun create(name: String): UserHandle? = dpm.createAndManageUser(
        admin, name, admin, null, DevicePolicyManager.LEAVE_ALL_SYSTEM_APPS_ENABLED,
    )
    override fun remove(user: UserHandle) = dpm.removeUser(admin, user)
}

class AndroidUsers internal constructor(
    private val directory: UserDirectory,
    private val sessions: AndroidUserSessions,
    private val bootCount: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, admin: ComponentName) : this(
        DeviceUsers(context, admin),
        AndroidUserSessions(context.getSharedPreferences("mdm_android_users", Context.MODE_PRIVATE)),
        { Boot.count(context) },
    )

    fun available(): Boolean = runCatching {
        directory.isSystemDeviceOwner() && directory.serial(directory.owner) == OWNER
    }.getOrDefault(false)

    /** Missing census = unknown, never an empty fleet. Skip individual unreadable or ambiguous rows. */
    fun snapshot(): AndroidUsersSnapshot? = runCatching {
        if (!available()) return null
        val records = sessions.read()
        val secondary = directory.secondary()
        val bySerial = mutableMapOf(OWNER to directory.owner)
        for (user in secondary) {
            verifiedSecondarySerial(user)?.let { bySerial[it] = user }
        }
        val complete = bySerial.size == secondary.size + 1
        val boot = bootCount()
        val foreground = ownerForeground()
        val profiles = runCatching { directory.profiles() }.getOrNull()
        val rows = bySerial.map { (serial, user) ->
            val outside = profiles != null && directory.owner in profiles && user !in profiles
            (records[serial] ?: UserRecord()).report(serial, boot, foreground, complete && outside)
        }
        if (complete) sessions.forgetAbsent(records, bySerial.keys)
        AndroidUsersSnapshot(complete, now(), rows)
    }.getOrNull()

    fun observe(event: AndroidUserEvent, user: UserHandle, events: EventSink): Boolean {
        if (!available()) return false
        val serial = if (user == directory.owner) OWNER else verifiedSecondarySerial(user)
        events.record(event.type, "serialNumber=${serial ?: "unknown"}")
        sessions.observe(event, serial, bootCount(), now())
        return true
    }

    /** Local setup and remote creation use identical Android provisioning flags and record the original name. */
    fun create(name: String): CreatedUser? {
        check(available()) { "Device Owner required" }
        val user = directory.create(name) ?: return null
        val serial = verifiedSecondarySerial(user)
        if (serial != null) sessions.created(serial, name)
        return CreatedUser(serial)
    }

    data class CreatedUser(val serial: Long?)

    internal fun remove(serial: Long) {
        require(serial > OWNER) { "Cannot remove Owner" }
        val row = snapshot()?.users?.singleOrNull { it.serialNumber == serial }
        check(row?.canRemove == true) { "User missing, active or not confirmed as a full secondary user" }
        // Never translate through a cached handle. Re-resolve and check both directions just before removal.
        val user = checkNotNull(directory.resolve(serial)) { "User no longer exists" }
        check(available() && user != directory.owner) { "Cannot remove Owner" }
        val profiles = directory.profiles()
        check(directory.owner in profiles && user !in profiles) { "Cannot remove a profile" }
        val record = sessions.read()[serial]
        check(record?.removalAllowed(bootCount(), ownerForeground()) == true) {
            "User session changed"
        }
        check(user in directory.secondary() && directory.serial(user) == serial) { "User identity changed" }
        check(directory.remove(user)) { "Android refused to remove the user" }
    }

    private fun verifiedSecondarySerial(user: UserHandle): Long? = runCatching {
        directory.serial(user).takeIf { it > OWNER && user != directory.owner && directory.resolve(it) == user }
    }.getOrNull()

    private fun ownerForeground(): Boolean? = runCatching { directory.ownerForeground() }.getOrNull()
}
