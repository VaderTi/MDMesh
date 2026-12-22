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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    private val commands = protoVector("user-app-commands.json").getValue("commands").jsonArray.map {
        val type = it.jsonObject.getValue("type").jsonPrimitive.content
        CommandEnvelope(
            commandId = type, issuedAt = now.toString(), ttlSeconds = 900,
            requiresCapability = "device.androidUserApps", type = type,
            payload = it.jsonObject.getValue("payload").jsonObject,
        )
    }

    private fun command(type: String) = commands.single { it.type == type }

    @Test fun `wire commands are distinct and never use the legacy Owner actions`() {
        assertEquals(UserAppCommands.TYPES, commands.map { it.type }.toSet())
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
