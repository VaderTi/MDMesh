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

import android.content.Context
import android.os.Process
import android.os.UserHandle
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.command.CommandDispatcher
import com.mdmesh.core.sync.PendingResults
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.EventType
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUsersTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("users", Context.MODE_PRIVATE)
    private val journal = context.getSharedPreferences("commands", Context.MODE_PRIVATE)
    private val events = EventLog(context)
    private val pending = PendingResults()
    private val vector = protoVector("android-users.json")
    private val directory = FakeDirectory()
    private var boot = 5L
    private var clock = 1797856928000L
    private var setupPending = false

    private fun users() = AndroidUsers(directory, AndroidUserSessions(prefs), { boot }, { clock })
    private fun dispatcher(): CommandDispatcher {
        val commands = AndroidUserCommands(users(), journal, { setupPending }, pending::addNow) {
            Instant.ofEpochMilli(clock)
        }
        return CommandDispatcher(
            listOf(commands.handler(DeviceAction.USERS_CREATE), commands.handler(DeviceAction.USERS_REMOVE)),
            nowEpochSeconds = { clock / 1000 },
        )
    }

    private fun command(action: String, id: String = action) = CommandEnvelope(
        commandId = id,
        issuedAt = Instant.ofEpochMilli(clock).toString(),
        ttlSeconds = 900,
        type = "users.$action",
        requiresCapability = "device.androidUsers",
        payload = vector.getValue(action).jsonObject,
    )

    private fun observe(event: AndroidUserEvent, handle: UserHandle = directory.other) =
        users().observe(event, handle, events)

    private fun other() = users().snapshot()!!.users.single { it.serialNumber == 12L }

    @Test fun `shared creation census and removal vector replays after process death`() = runTest {
        val original = dispatcher()
        val create = command("create")
        val created = original.dispatch(create)
        assertEquals(CommandStatus.DONE, created.status)
        assertEquals("serialNumber=12", created.detail)
        assertEquals(created, original.dispatch(create))
        assertEquals(created, dispatcher().dispatch(create))
        assertEquals(1, directory.creations)

        clock -= 10000
        observe(AndroidUserEvent.STOPPED)
        clock += 9000
        observe(AndroidUserEvent.SWITCHED, directory.owner)
        clock += 1000
        val report = ProtocolJson.json.encodeToJsonElement(users().snapshot())
        assertEquals(vector["androidUsers"], report)

        val remove = command("remove")
        val removed = dispatcher().dispatch(remove)
        assertEquals(CommandStatus.DONE, removed.status)
        assertEquals("serialNumber=12", removed.detail)
        assertEquals(removed, dispatcher().dispatch(remove))
        assertEquals(listOf(directory.other), directory.removals)
        assertEquals(listOf(created, removed), pending.drain())
        assertEquals(1, users().snapshot()!!.users.size)
        assertTrue(AndroidUserSessions(prefs).read()[12L] == null)
    }

    @Test fun `unreadable or partial census never permits a removal`() {
        directory.isOwner = false
        assertNull(users().snapshot())
        assertFalse(observe(AndroidUserEvent.ADDED))
        assertTrue(events.drain().isEmpty())
        directory.isOwner = true
        directory.throwOnList = true
        assertNull(users().snapshot())
        directory.throwOnList = false
        users().create("A")
        directory.extra = listOf(UserHandle.getUserHandleForUid(1100000))
        assertFalse(users().snapshot()!!.complete)
        assertFalse(other().canRemove)
        directory.extra = listOf(directory.other)
        assertFalse(users().snapshot()!!.complete)
        assertFalse(other().canRemove)
        directory.extra = emptyList()
        assertTrue(users().snapshot()!!.complete)
        assertTrue(other().canRemove)
    }

    @Test fun `unconfirmed users and profiles stay visible but protected`() = runTest {
        directory.present = true
        observe(AndroidUserEvent.ADDED)
        assertNull(other().createdName)
        assertEquals("unknown", other().sessionState)
        observe(AndroidUserEvent.STARTED)
        observe(AndroidUserEvent.STOPPED)
        assertFalse(other().canRemove)
        assertEquals(CommandStatus.FAILED, dispatcher().dispatch(command("remove", "1")).status)
        observe(AndroidUserEvent.SWITCHED)
        assertEquals("unknown", other().sessionState)
        assertFalse(other().canRemove)
        observe(AndroidUserEvent.SWITCHED, directory.owner)
        assertTrue(other().canRemove)
        directory.profile = true
        assertFalse(other().canRemove)
        assertEquals(CommandStatus.FAILED, dispatcher().dispatch(command("remove", "2")).status)
        assertTrue(directory.removals.isEmpty())
    }

    @Test fun `switching proves full user but current foreground is protected and stopped expires on reboot`() {
        directory.present = true
        directory.foreground = null
        observe(AndroidUserEvent.STARTED)
        assertEquals("background", other().sessionState)
        observe(AndroidUserEvent.SWITCHED)
        assertEquals("foreground", other().sessionState)
        assertFalse(other().canRemove)
        observe(AndroidUserEvent.SWITCHED, directory.owner)
        assertEquals("background", other().sessionState)
        assertFalse(other().canRemove)
        observe(AndroidUserEvent.STOPPED)
        assertTrue(other().canRemove)
        boot++
        assertEquals("unknown", other().sessionState)
        assertEquals(clock, other().lastActivityAt)
        assertFalse(other().canRemove)
        directory.foreground = true
        assertTrue(other().canRemove)
        directory.present = false
        observe(AndroidUserEvent.REMOVED)
        val timeline = events.drain()
        assertEquals(
            listOf(EventType.USER_STARTED, EventType.USER_SWITCHED, EventType.USER_SWITCHED,
                EventType.USER_STOPPED, EventType.USER_REMOVED),
            timeline.map { it.type },
        )
        assertEquals("serialNumber=12", timeline.first().detail)
        assertEquals("serialNumber=unknown", timeline.last().detail)
    }

    @Test fun `local setup name is attached only to its own serial and never a reused handle`() {
        users().create("User 1")
        assertEquals("User 1", other().createdName)
        directory.otherSerial = 42
        val replacement = users().snapshot()!!.users.last()
        assertEquals(42L, replacement.serialNumber)
        assertNull(replacement.createdName)
        assertFalse(replacement.canRemove)
    }

    @Test fun `reject owner serial mismatched confirmation malformed numbers and blank or unsafe names`() = runTest {
        users().create("Work")
        listOf(
            """{"serialNumber":0,"confirmSerialNumber":0}""",
            """{"serialNumber":-1,"confirmSerialNumber":-1}""",
            """{"serialNumber":12,"confirmSerialNumber":13}""",
            """{"serialNumber":12}""",
            """{"serialNumber":"12","confirmSerialNumber":12}""",
            """{"serialNumber":12.0,"confirmSerialNumber":12}""",
        ).forEachIndexed { index, payload ->
            val remove = command("remove", "r$index").copy(
                payload = ProtocolJson.json.parseToJsonElement(payload).jsonObject,
            )
            assertEquals(CommandStatus.FAILED, dispatcher().dispatch(remove).status)
        }
        listOf("""{"name":" "}""", """{"name":"a\nb"}""", """{"name":"${"a".repeat(65)}"}""", """{"name":1}""")
            .forEachIndexed { index, payload ->
                val create = command("create", "c$index").copy(
                    payload = ProtocolJson.json.parseToJsonElement(payload).jsonObject,
                )
                assertEquals(CommandStatus.FAILED, dispatcher().dispatch(create).status)
            }
        assertTrue(directory.removals.isEmpty())
        assertEquals(1, directory.creations)
    }

    @Test fun `direct delivery without role fresh TTL capability or completed setup is rejected`() = runTest {
        val create = command("create")
        directory.isOwner = false
        assertEquals(CommandStatus.UNSUPPORTED, dispatcher().dispatch(create).status)
        directory.isOwner = true
        setupPending = true
        assertEquals(CommandStatus.FAILED, dispatcher().dispatch(command("create", "setup")).status)
        setupPending = false
        val commands = dispatcher()
        val issued = Instant.ofEpochMilli(clock)
        listOf(
            create.copy(ttlSeconds = null), create.copy(ttlSeconds = 0), create.copy(ttlSeconds = 901),
            create.copy(issuedAt = "yesterday"), create.copy(issuedAt = issued.minusSeconds(900).toString()),
            create.copy(issuedAt = issued.plusSeconds(5).toString()),
        ).forEachIndexed { index, cmd ->
            assertEquals(CommandStatus.EXPIRED, commands.dispatch(cmd.copy(commandId = "ttl$index")).status)
        }
        val noCapability = create.copy(commandId = "cap", requiresCapability = null)
        assertEquals(CommandStatus.FAILED, commands.dispatch(noCapability).status)
        assertEquals(0, directory.creations)
    }

    @Test fun `recheck denies handle reuse disappearance and owner foreground change before Android call`() = runTest {
        users().create("Work")
        directory.beforeFinalList = { directory.otherSerial = 44L }
        val original = dispatcher()
        val request = command("remove", "reused")
        val refused = original.dispatch(request)
        assertEquals(CommandStatus.FAILED, refused.status)
        directory.otherSerial = 12L
        assertEquals(refused, original.dispatch(request))
        directory.beforeFinalList = { directory.present = false }
        assertEquals(CommandStatus.FAILED, original.dispatch(command("remove", "gone")).status)
        directory.present = true
        directory.beforeSecondForeground = { directory.foreground = false }
        assertEquals(CommandStatus.FAILED, original.dispatch(command("remove", "active")).status)
        assertTrue(directory.removals.isEmpty())
    }

    @Test fun `interruption before acknowledgement cannot repeat a mutation`() = runTest {
        val command = command("create")
        var crashImage: String? = null
        directory.beforeCreate = { crashImage = journal.getString(command.commandId, null) }
        assertEquals(CommandStatus.DONE, dispatcher().dispatch(command).status)
        // Restore the disk image from the moment Android was called, before its reply reached the agent.
        journal.edit().putString(command.commandId, checkNotNull(crashImage)).commit()
        val replay = dispatcher().dispatch(command)
        assertEquals(CommandStatus.FAILED, replay.status)
        assertTrue(replay.detail!!.contains("unknown"))
        assertEquals(1, directory.creations)
    }

    @Test fun `reused id with different type or issue time never replays success`() = runTest {
        assertEquals(CommandStatus.DONE, dispatcher().dispatch(command("create", "12")).status)
        assertEquals(CommandStatus.FAILED, dispatcher().dispatch(command("remove", "12")).status)
        clock += 1000
        assertEquals(CommandStatus.FAILED, dispatcher().dispatch(command("create", "12")).status)
        assertTrue(directory.removals.isEmpty())
        assertEquals(1, directory.creations)
    }

    @Test fun `unreadable serial after creation does not attach a name or permission to a later account`() = runTest {
        directory.otherSerial = -1L
        val create = command("create")
        val result = dispatcher().dispatch(create)
        assertEquals(CommandStatus.DONE, result.status)
        assertEquals("serialNumber=unknown", result.detail)
        assertFalse(users().snapshot()!!.complete)
        directory.otherSerial = 12L
        assertNull(other().createdName)
        assertFalse(other().canRemove)
        assertEquals(result, dispatcher().dispatch(create))
        assertEquals(1, directory.creations)
    }

    private class FakeDirectory : UserDirectory {
        override val owner: UserHandle = Process.myUserHandle()
        val other: UserHandle = UserHandle.getUserHandleForUid(1000000)
        var isOwner = true
        var otherSerial = 12L
        var present = false
        var profile = false
        var foreground: Boolean? = true
        var throwOnList = false
        var extra = emptyList<UserHandle>()
        var creations = 0
        val removals = mutableListOf<UserHandle>()
        var beforeCreate: () -> Unit = {}
        var beforeFinalList: () -> Unit = {}
        var beforeSecondForeground: () -> Unit = {}
        private var lists = 0
        private var foregroundReads = 0

        override fun isSystemDeviceOwner() = isOwner
        override fun ownerForeground(): Boolean? {
            if (++foregroundReads % 2 == 0) beforeSecondForeground()
            return foreground
        }
        override fun secondary(): List<UserHandle> {
            check(!throwOnList)
            if (++lists % 2 == 0) beforeFinalList()
            return if (present) listOf(other) + extra else emptyList()
        }
        override fun profiles() = if (profile) listOf(owner, other) else listOf(owner)
        override fun serial(user: UserHandle) = when {
            user == owner -> 0L
            user == other && present -> otherSerial
            else -> -1L
        }
        override fun resolve(serial: Long) = other.takeIf { present && otherSerial == serial }
        override fun create(name: String): UserHandle {
            beforeCreate()
            creations++
            present = true
            return other
        }
        override fun remove(user: UserHandle): Boolean {
            removals += user
            present = false
            return true
        }
    }
}
