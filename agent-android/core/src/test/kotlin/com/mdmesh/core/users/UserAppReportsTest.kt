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

import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.AndroidUser
import com.mdmesh.proto.AndroidUserApp
import com.mdmesh.proto.AndroidUserApps
import com.mdmesh.proto.AndroidUsersSnapshot
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserAppReportsTest {
    private val wire = protoVector("android-user-apps.json").getValue("androidUsers")
    private val full = ProtocolJson.json.decodeFromJsonElement<AndroidUsersSnapshot>(wire)
    private val base = full.copy(users = full.users.map { it.copy(appInventory = null) })
    private val empty = AndroidUserApps(100, emptyList())

    @Test fun `wire vector distinguishes empty success from absent and includes apps without a launcher`() {
        assertEquals(wire, ProtocolJson.json.encodeToJsonElement(full))
        val owner = full.users.first().appInventory!!
        assertEquals(listOf("org.example.notes", "org.example.service"), owner.apps.map { it.pkg })
        assertEquals(owner, LocalUserApps.decode(LocalUserApps.encode(owner)!!))
        assertTrue(full.users.last().appInventory!!.apps.isEmpty())
        assertFalse(ProtocolJson.json.encodeToJsonElement(base).toString().contains("appInventory"))
        assertNull(LocalUserApps.decode(ByteArray(LocalUserApps.MAX_BYTES + 1)))
        assertNull(LocalUserApps.decode("{}".encodeToByteArray()))
    }

    @Test fun `stopped and incomplete users are never scanned or reported as empty`() = runTest {
        val scanned = mutableListOf<Long>()
        val reports = UserAppReports({ 1 }) { scanned += it; empty }
        assertEquals(base.copy(complete = false), reports.collect(base.copy(complete = false)))
        val result = reports.collect(base)
        assertEquals(listOf(0L), scanned)
        assertEquals(empty, result.users.first().appInventory)
        assertNull(result.users.last().appInventory)
    }

    @Test fun `scans retry after failure and only a delivered report starts five minute cooldown`() = runTest {
        var now = 0L
        var calls = 0
        val reports = UserAppReports({ now }) { calls++; empty }
        reports.collect(base)
        repeat(10) { now += 5_000; reports.collect(base) }
        assertEquals(1, calls)
        now += 10_000
        reports.delivered(reports.collect(base))
        assertEquals(2, calls)
        now += 299_999
        val cached = reports.collect(base)
        assertTrue(cached.users.first().canManageApps)
        assertFalse(cached.users.last().canManageApps)
        assertNull(cached.users.first().appInventory)
        now++
        assertNotNull(reports.collect(base).users.first().appInventory)
        assertEquals(3, calls)
    }

    @Test fun `new active session retries promptly after initial denied bind and after another switch`() = runTest {
        var now = 0L
        var available = false
        val active = base.copy(users = listOf(base.users.last().copy(sessionState = "foreground")))
        val reports = UserAppReports({ now }) {
            check(available)
            empty
        }
        assertEquals(active, reports.collect(active))
        available = true
        now += 15_000
        val afterUnlock = reports.collect(active)
        assertEquals(empty, afterUnlock.users.single().appInventory)
        reports.delivered(afterUnlock)
        val cached = reports.collect(active).users.single()
        assertTrue(cached.canManageApps)
        assertNull(cached.appInventory)
        val switched = active.copy(users = listOf(active.users.single().copy(lastActivityAt = now)))
        assertEquals(empty, reports.collect(switched).users.single().appInventory)
    }

    @Test fun `large complete reports rotate fairly without trimming any list`() = runTest {
        val big = AndroidUserApps(100, List(1000) { AndroidUserApp("org.example.test$it", "Ж".repeat(150)) })
        val users = base.copy(users = (1L..4L).map { AndroidUser(it, "secondary", null, "background", null, true) })
        val reports = UserAppReports({ 1 }) { big }
        val received = mutableListOf<Long>()
        repeat(4) {
            val result = reports.collect(users)
            val attached = result.users.single { it.appInventory != null }
            assertEquals(1000, attached.appInventory!!.apps.size)
            assertTrue(LocalUserApps.encode(attached.appInventory!!)!!.size < LocalUserApps.MAX_BYTES)
            received += attached.serialNumber
            reports.delivered(result)
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), received)
        val tooBig = big.copy(apps = big.apps.map { it.copy(versionName = "語".repeat(120)) })
        val over = UserAppReports({ 1 }) { tooBig }
        assertEquals(users, over.collect(users))
    }

    @Test fun `prioritizes the target and refreshes other users after APK writes`() = runTest {
        val rows = base.copy(users = base.users.map { it.copy(sessionState = "background") })
        val scanned = mutableListOf<Long>()
        val reports = UserAppReports({ 1L }) { scanned += it; empty }
        reports.delivered(reports.collect(rows))
        scanned.clear()
        reports.invalidate(12, all = false)
        reports.delivered(reports.collect(rows))
        assertEquals(listOf(12L), scanned)
        scanned.clear()
        reports.invalidate(12, all = true)
        reports.collect(rows)
        assertEquals(listOf(12L, 0L), scanned)
    }

    @Test fun `concurrent probes cannot scan one user twice and refusal is isolated`() = runTest {
        val scans = mutableListOf<Long>()
        val reports = UserAppReports({ 1 }) {
            scans += it
            delay(1)
            if (it != 0L) error("unavailable")
            empty
        }
        val active = base.copy(users = base.users.map { it.copy(sessionState = "unknown") })
        val results = List(3) { async { reports.collect(active) } }.awaitAll()
        assertEquals(listOf(0L, 12L), scans)
        assertEquals(1, results.sumOf { it.users.count { row -> row.appInventory != null } })
        assertTrue(results.all { it.users.last().appInventory == null })
    }
}
