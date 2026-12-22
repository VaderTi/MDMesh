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

import android.os.SystemClock
import com.mdmesh.proto.AndroidUser
import com.mdmesh.proto.AndroidUserApps
import com.mdmesh.proto.AndroidUsersSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun interface UserAppScanner {
    suspend fun scan(serial: Long): AndroidUserApps?
}

/**
 * The check-in may poll every five seconds. Scan only due users, and resume where the last byte or
 * attempt budget ran out. No installed apps, labels or package names are kept between check-ins.
 */
class UserAppReports(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val scan: suspend (Long) -> AndroidUserApps?,
) {
    private data class Probe(val session: String, val activity: Long?, val next: Long, val reachable: Boolean)

    private val probes = mutableMapOf<Long, Probe>()
    private val mutex = Mutex()
    private var cursor = OWNER
    private var priority: Long? = null

    /** A command needs the source's live identity even when periodic inventory is on cooldown. */
    internal suspend fun live(serial: Long): AndroidUserApps? = mutex.withLock { scan(serial) }

    /** The next check-in carries the result and a fresh scan. Library installs can update every user. */
    @Synchronized
    fun invalidate(serial: Long, all: Boolean) {
        if (all) probes.clear() else probes.remove(serial)
        priority = serial
    }

    suspend fun collect(census: AndroidUsersSnapshot): AndroidUsersSnapshot = mutex.withLock {
        if (!census.complete) return@withLock census
        val included = mutableMapOf<Long, AndroidUserApps>()
        var remaining = LocalUserApps.MAX_BYTES
        for (row in due(census)) {
            val serial = row.serialNumber
            cursor = serial + 1
            val apps = read(row)
            val cost = apps?.let { LocalUserApps.encode(it) }?.let { it.size + FIELD_BYTES }
            if (cost != null && cost > remaining && included.isNotEmpty()) {
                cursor = serial
                remember(row, 0)
                break
            }
            if (apps != null && cost != null && cost <= remaining) {
                remaining -= cost
                included[serial] = apps
            }
        }
        census.copy(users = census.users.map { row ->
            val scan = included[row.serialNumber]
            row.copy(appInventory = scan, canManageApps = scan != null || reachable(row))
        })
    }

    /** A refused bind or failed package query leaves other users and the census intact. */
    private suspend fun read(row: AndroidUser): AndroidUserApps? {
        val result = runCatching { scan(row.serialNumber) }
            .onFailure { if (it is CancellationException) throw it }.getOrNull()
        val waitingForUnlock = row.serialNumber != OWNER && result == null && newSession(row)
        remember(row, if (waitingForUnlock) UNLOCK_RETRY_MS else RETRY_MS)
        return result
    }

    /** A successful HTTP exchange starts the longer interval. Offline, the shorter retry interval stands. */
    fun delivered(census: AndroidUsersSnapshot) {
        census.users.filter { it.appInventory != null }.forEach { remember(it, INTERVAL_MS, true) }
    }

    @Synchronized
    private fun remember(row: AndroidUser, delay: Long, reachable: Boolean = false) {
        if (priority == row.serialNumber) priority = null
        probes[row.serialNumber] = Probe(row.sessionState, row.lastActivityAt, now() + delay, reachable)
    }

    @Synchronized
    private fun reachable(row: AndroidUser): Boolean {
        val probe = probes[row.serialNumber] ?: return false
        return !newSession(row) && probe.reachable && now() < probe.next
    }

    @Synchronized
    private fun newSession(row: AndroidUser): Boolean {
        val probe = probes[row.serialNumber]
        return probe == null || probe.session != row.sessionState || probe.activity != row.lastActivityAt
    }

    @Synchronized
    private fun due(census: AndroidUsersSnapshot): List<AndroidUser> {
        val active = census.users.filter { it.sessionState != "stopped" }
        probes.keys.retainAll(active.map { it.serialNumber }.toSet())
        return active.filter { row ->
            newSession(row) || probes.getValue(row.serialNumber).next <= now()
        }.sortedWith(
            compareByDescending<AndroidUser> { it.serialNumber == priority }
                .thenByDescending { it.sessionState == "foreground" && newSession(it) }
                .thenBy { it.serialNumber < cursor }.thenBy { it.serialNumber },
        )
            .take(MAX_SCANS)
    }

    private companion object {
        const val FIELD_BYTES = 16 // ,"appInventory":
        const val MAX_SCANS = 3
        const val UNLOCK_RETRY_MS = 15_000L
        const val RETRY_MS = 60_000L
        const val INTERVAL_MS = 300_000L
    }
}
