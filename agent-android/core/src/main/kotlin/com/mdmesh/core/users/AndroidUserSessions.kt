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

import android.content.SharedPreferences
import com.mdmesh.proto.AndroidUser
import com.mdmesh.proto.EventType
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

enum class AndroidUserEvent(val type: String) {
    ADDED(EventType.USER_ADDED),
    STARTED(EventType.USER_STARTED),
    SWITCHED(EventType.USER_SWITCHED),
    STOPPED(EventType.USER_STOPPED),
    REMOVED(EventType.USER_REMOVED),
}

internal const val OWNER = 0L
private const val UNKNOWN = "unknown"
private const val FOREGROUND = "foreground"
private const val BACKGROUND = "background"
private const val STOPPED = "stopped"

/** No handle or user id survives a callback. Android can recycle them, unlike serial numbers. */
@Serializable
internal data class UserRecord(
    val createdName: String? = null,
    val switchedTo: Boolean = false,
    val boot: Long = 0,
    val state: String = UNKNOWN,
    val lastActivityAt: Long? = null,
) {
    fun session(currentBoot: Long): String = if (currentBoot > 0 && currentBoot == boot) state else UNKNOWN

    fun report(serial: Long, currentBoot: Long, ownerForeground: Boolean?, outsideOwnerProfiles: Boolean): AndroidUser {
        val owner = serial == OWNER
        val current = session(currentBoot)
        val effective = when {
            owner && ownerForeground != null -> if (ownerForeground) FOREGROUND else BACKGROUND
            // A switch callback may be delayed or lost. Never report two foreground users.
            !owner && ownerForeground == true && current == FOREGROUND -> UNKNOWN
            else -> current
        }
        val removable = !owner && outsideOwnerProfiles && removalAllowed(currentBoot, ownerForeground)
        return AndroidUser(
            serial, if (owner) "owner" else "secondary", createdName, effective, lastActivityAt, removable,
        )
    }

    /** Some ROMs also list private profiles in getSecondaryUsers(). Only a full user can be switched to. */
    fun removalAllowed(currentBoot: Long, ownerForeground: Boolean?): Boolean {
        val current = session(currentBoot)
        return (createdName != null || switchedTo) &&
            current != FOREGROUND && (current == STOPPED || ownerForeground == true)
    }
}

/** Receivers and check-in construct separate instances over one file. Serialize their read-modify-writes. */
internal class AndroidUserSessions(private val prefs: SharedPreferences) {
    fun read(): Map<Long, UserRecord> = prefs.getString(KEY, null)?.let {
        ProtocolJson.json.decodeFromString<Map<Long, UserRecord>>(it)
    }.orEmpty()

    fun created(serial: Long, name: String) = synchronized(LOCK) {
        val records = read()
        val record = records[serial] ?: UserRecord()
        check(write(records + (serial to record.copy(createdName = name))).commit()) { "User name not saved" }
    }

    fun observe(event: AndroidUserEvent, serial: Long?, boot: Long, now: Long) = synchronized(LOCK) {
        val records = read().toMutableMap()
        if (event == AndroidUserEvent.SWITCHED) {
            records.replaceAll { _, record ->
                if (record.session(boot) == FOREGROUND) record.copy(state = BACKGROUND) else record
            }
        }
        if (serial != null) {
            val user = records[serial] ?: UserRecord()
            val active = user.copy(boot = boot, lastActivityAt = now)
            when (event) {
                AndroidUserEvent.ADDED -> Unit
                AndroidUserEvent.STARTED -> records[serial] = active.copy(
                    state = if (user.session(boot) == FOREGROUND) FOREGROUND else BACKGROUND,
                )
                AndroidUserEvent.SWITCHED -> records[serial] = active.copy(state = FOREGROUND, switchedTo = true)
                AndroidUserEvent.STOPPED -> records[serial] = active.copy(state = STOPPED)
                AndroidUserEvent.REMOVED -> records.remove(serial)
            }
        }
        write(records).apply()
    }

    /** Removed users often no longer have a resolvable serial by the time the callback arrives. */
    fun forgetAbsent(observed: Map<Long, UserRecord>, present: Set<Long>) = synchronized(LOCK) {
        val absent = observed.keys - present
        if (absent.isNotEmpty()) {
            val current = read()
            write(current - absent.filter { observed[it] == current[it] }.toSet()).apply()
        }
    }

    private fun write(records: Map<Long, UserRecord>): SharedPreferences.Editor =
        prefs.edit().putString(KEY, ProtocolJson.json.encodeToString(records))

    private companion object {
        const val KEY = "sessions"
        val LOCK = Any()
    }
}
