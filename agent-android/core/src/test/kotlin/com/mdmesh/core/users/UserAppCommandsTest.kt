/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.AndroidUserApp
import com.mdmesh.proto.AndroidUserApps
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserAppCommandsTest {
    private val now = Instant.now()
    private val permissions = protoVector("user-app-permissions.json")
    private val commands = protoVector("user-app-commands.json").getValue("commands").jsonArray.map {
        val type = it.jsonObject.getValue("type").jsonPrimitive.content
        CommandEnvelope(
            commandId = type, issuedAt = now.toString(), ttlSeconds = 900,
            requiresCapability = "device.androidUserApps", type = type,
            payload = it.jsonObject.getValue("payload").jsonObject,
        )
    } + listOf("scan", "set").map { operation ->
        val type = "users.apps.permissions.$operation"
        CommandEnvelope(
            commandId = type, issuedAt = now.toString(), ttlSeconds = 900,
            requiresCapability = "device.androidUserAppPermissions", type = type,
            payload = permissions.getValue(operation).jsonObject,
        )
    }

    @Test fun inventoryUsesSerialOnlyPayload() {
        val body = protoVector("user-permission-inventory.json").getValue("scan").jsonObject
        val command = CommandEnvelope(commandId = "inventory", issuedAt = now.toString(), ttlSeconds = 900,
            type = DeviceAction.USER_PERMISSION_INVENTORY,
            requiresCapability = "device.androidUserPermissionInventory", payload = body)
        val request = UserAppRequest.parse(command)
        assertEquals(12L, request.serialNumber)
        assertEquals(command, request.local(command))
        UserAppRequest.parse(command, local = true)
        for (key in listOf("packageName", "token", "versionCode")) {
            assertThrows(IllegalArgumentException::class.java) {
                UserAppRequest.parse(command.copy(payload = JsonObject(body + (key to JsonPrimitive("x")))))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            UserAppRequest.parse(command.copy(requiresCapability = "device.androidUserAppPermissions"))
        }
    }
    private fun command(type: String) = commands.single { it.type == type }

    @Test fun `wire commands are distinct and never use the legacy Owner actions`() {
        assertEquals(UserAppCommands.TYPES - DeviceAction.USER_PERMISSION_INVENTORY, commands.map { it.type }.toSet())
        commands.forEach {
            val request = UserAppRequest.parse(it)
            assertEquals(it.payload, ProtocolJson.json.encodeToJsonElement(request))
            assertTrue(UserAppRequest.current(it, now))
            assertFalse(UserAppRequest.current(it, now.plusSeconds(900)))
            assertFalse(UserAppRequest.current(it.copy(ttlSeconds = 901), now))
            assertFalse(UserAppRequest.current(it.copy(ttlSeconds = null), now))
            assertFalse(UserAppRequest.current(it, now.minusSeconds(1)))
            assertThrows(IllegalArgumentException::class.java) {
                UserAppRequest.parse(it.copy(requiresCapability = "device.androidUsers"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                UserAppRequest.parse(it.copy(payload = JsonObject(it.payload!!.minus("serialNumber"))))
            }
        }
    }

    @Test fun `refuses ambiguous targets and missing proofs`() {
        fun rejected(type: String, key: String, value: JsonPrimitive? = null) {
            val command = command(type)
            val payload = command.payload!! - key
            val invalid = if (value == null) payload else payload + (key to value)
            assertThrows(IllegalArgumentException::class.java) {
                UserAppRequest.parse(command.copy(payload = JsonObject(invalid)))
            }
        }
        rejected(DeviceAction.USER_INSTALL_EXISTING, "sourceSerialNumber", JsonPrimitive(12))
        rejected(DeviceAction.USER_INSTALL_EXISTING, "signerSha256")
        rejected(DeviceAction.USER_UNINSTALL, "firstInstallTime")
        rejected(DeviceAction.USER_UNINSTALL, "versionCode")
        rejected(DeviceAction.USER_UNINSTALL, "serialNumber", JsonPrimitive(-1))
        rejected(DeviceAction.USER_INSTALL, "confirmSharedUpdate", JsonPrimitive(false))
        rejected(DeviceAction.USER_INSTALL, "sha256", JsonPrimitive("bad"))
        rejected(DeviceAction.USER_INSTALL, "localPath", JsonPrimitive("/data/file.apk"))
        rejected(DeviceAction.USER_PERMISSIONS_SCAN, "firstInstallTime")
        rejected(DeviceAction.USER_PERMISSIONS_SCAN, "versionCode", JsonPrimitive("42"))
        rejected(DeviceAction.USER_PERMISSIONS_SCAN, "token", JsonPrimitive("not for IPC"))
        rejected(DeviceAction.USER_PERMISSIONS_SCAN, "revision", JsonPrimitive("a".repeat(64)))
        rejected(DeviceAction.USER_PERMISSIONS_SET, "revision", JsonPrimitive("bad"))
        rejected(DeviceAction.USER_PERMISSIONS_SET, "firstInstallTime", JsonPrimitive(0))
        rejected(DeviceAction.USER_PERMISSIONS_SET, "signerSha256")
        rejected(DeviceAction.USER_PERMISSIONS_SET, "sourceSerialNumber", JsonPrimitive(1))
    }

    @Test fun `self scans are read only and require permission support in both processes`() {
        for (command in commands) {
            val request = UserAppRequest.parse(command)
            assertEquals(command.type != DeviceAction.USER_PERMISSIONS_SCAN,
                request.targetsProtectedAgent(command.type, request.packageName))
            if (command.type !in UserAppCommands.PERMISSION_TYPES) continue
            val local = request.local(command)
            assertEquals(request, UserAppRequest.parse(local, local = true))
            assertThrows(IllegalArgumentException::class.java) {
                UserAppRequest.parse(command.copy(requiresCapability = "device.androidUserApps"))
            }
        }
    }

    @Test fun `nested changes must be bounded and unique and cannot include hidden fields`() {
        val edit = command(DeviceAction.USER_PERMISSIONS_SET)
        val body = checkNotNull(edit.payload)
        val (single, location) = body.getValue("changes").jsonArray.map { it.jsonObject }
        fun withChanges(rows: List<JsonObject>) = edit.copy(payload = JsonObject(body + ("changes" to JsonArray(rows))))
        fun rejected(vararg rows: JsonObject) {
            val invalid = withChanges(rows.toList())
            for (local in listOf(false, true)) {
                assertThrows(IllegalArgumentException::class.java) { UserAppRequest.parse(invalid, local) }
            }
        }
        rejected()
        rejected(single, single)
        rejected(location, location)
        rejected(JsonObject(single + ("url" to JsonPrimitive("https://private"))))
        rejected(JsonObject(single + ("permission" to JsonPrimitive("android.permission.ACCESS_COARSE_LOCATION"))))
        rejected(JsonObject(single + ("state" to JsonPrimitive("unknown"))))
        rejected(JsonObject(location + ("precise" to JsonPrimitive("false"))))
        rejected(JsonObject(location + ("permissions" to JsonArray(listOf(single.getValue("permission"))))))
        val many = List(33) { index -> buildJsonObject { put("permission", "vendor.P$index"); put("state", "deny") } }
        assertThrows(IllegalArgumentException::class.java) { UserAppRequest.parse(withChanges(many)) }
        assertEquals(32, UserAppRequest.parse(withChanges(many.take(32))).changes.size)
    }

    @Test fun `permission receipts prevent duplicate writes without retaining private reports`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences("permission_journal", Context.MODE_PRIVATE)
        val edit = command(DeviceAction.USER_PERMISSIONS_SET)
        val result = CommandResults.done(edit, permissions.getValue("report").toString())
        assertEquals(result, UserAppJournal(prefs).once(edit) { result })
        assertFalse(prefs.all.toString().contains("android.permission.CAMERA"))
        val replay = UserAppJournal(prefs).once(edit) { error("must not write again") }
        assertEquals(CommandStatus.FAILED, replay.status)
        val collision = edit.copy(payload = JsonObject(edit.payload!! + ("serialNumber" to JsonPrimitive(0))))
        val refused = UserAppJournal(prefs).once(collision) { error("must never fall back to Owner") }
        assertEquals(CommandStatus.FAILED, refused.status)
        val expired = edit.copy(ttlSeconds = 0)
        val stale = UserAppJournal(prefs).once(expired) { error("must not issue expired operation") }
        assertEquals(CommandStatus.EXPIRED, stale.status)
    }

    @Test fun `rechecks package identity against a live scan`() {
        val request = UserAppRequest.parse(command(DeviceAction.USER_INSTALL_EXISTING))
        val app = AndroidUserApp(
            request.packageName, "Notes", versionCode = request.versionCode, signerSha256 = request.signerSha256,
        )
        fun matches(item: AndroidUserApp) = request.verifiedSource(AndroidUserApps(1, listOf(item)))
        assertTrue(matches(app))
        assertFalse(matches(app.copy(versionCode = 43)))
        assertFalse(matches(app.copy(signerSha256 = "a".repeat(64))))
        assertFalse(matches(app.copy(pkg = "other")))
        assertFalse(request.verifiedSource(null))
    }

    @Test fun `every split needs a digest and no download address crosses users`() {
        val command = command(DeviceAction.USER_INSTALL)
        val base = UserAppRequest.parse(command)
        val part = UserAppRequest.Part(base.url, base.sha256!!)
        val split = base.copy(url = null, sha256 = null, parts = listOf(part, part))
        fun wire(value: UserAppRequest) =
            command.copy(payload = ProtocolJson.json.encodeToJsonElement(value).jsonObject)
        val valid = UserAppRequest.parse(wire(split))
        val local = valid.copy(signerSha256 = "a".repeat(64)).local(command)
        assertFalse(local.payload.toString().contains("https://"))
        assertEquals(2, UserAppRequest.parse(local, local = true).install().apkParts.size)
        assertThrows(IllegalArgumentException::class.java) {
            UserAppRequest.parse(wire(split.copy(parts = listOf(part, part.copy(sha256 = "")))))
        }
        assertThrows(IllegalArgumentException::class.java) { UserAppRequest.parse(local) }
    }

    @Test fun `restart replay or id collision cannot uninstall twice even after lost response`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences("journal", Context.MODE_PRIVATE)
        val remove = command(DeviceAction.USER_UNINSTALL)
        val saved = mutableListOf<CommandStatus>()
        var attempts = 0
        try {
            UserAppJournal(prefs).once(remove, { saved += it.status }) {
                attempts++
                throw CancellationException("Simulated disconnect")
            }
        } catch (_: CancellationException) {
            // Simulate process death before the callback.
        }
        val replay = UserAppJournal(prefs).once(remove) { error("must not execute") }
        assertEquals(CommandStatus.FAILED, replay.status)
        assertTrue(replay.detail!!.contains("unknown"))
        val success = remove.copy(commandId = "new")
        val journal = UserAppJournal(prefs)
        val result = journal.once(success, { saved += it.status }) { attempts++; CommandResults.done(success) }
        assertEquals(result, UserAppJournal(prefs).once(success) { error("must not execute") })
        val collision = success.copy(type = DeviceAction.USER_INSTALL)
        assertEquals(CommandStatus.FAILED, journal.once(collision) { error("must not execute") }.status)
        assertEquals(2, attempts)
        assertEquals(listOf(CommandStatus.FAILED, CommandStatus.FAILED, CommandStatus.DONE), saved)
        assertFalse(prefs.all.toString().contains("org.example.notes"))
    }
}
