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

import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UserAppMessageTest {
    private val request = CommandEnvelope(
        commandId = "52",
        type = DeviceAction.USER_INSTALL_EXISTING,
        issuedAt = "2026-08-21T12:23:51Z",
        payload = buildJsonObject { put("serialNumber", 27) },
    )

    private inline fun <reified T> bytes(value: T) = ProtocolJson.json.encodeToString(value).encodeToByteArray()

    @Test fun `only the matching secondary user can receive a remote operation`() {
        val owner = request.copy(payload = buildJsonObject { put("serialNumber", 0) })
        UserAppMessage.validate(owner, 0, 0)
        assertThrows(IllegalArgumentException::class.java) { UserAppMessage.request(bytes(owner), 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { UserAppMessage.request(bytes(request), 26, 0) }
        assertThrows(IllegalArgumentException::class.java) { UserAppMessage.validate(request, 0, 0) }
        assertEquals(request, UserAppMessage.request(bytes(request), 27, 0))
    }

    @Test fun `rejects unknown and unscoped commands before opening descriptors`() {
        for (invalid in listOf(
            request.copy(commandId = ""),
            request.copy(type = "app.uninstall"),
            request.copy(type = DeviceAction.USERS_REMOVE),
            request.copy(type = "users.apps.other"),
            request.copy(payload = null),
            request.copy(payload = buildJsonObject { put("serialNumber", "27") }),
        )) {
            assertThrows(IllegalArgumentException::class.java) { UserAppMessage.request(bytes(invalid), 27, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            UserAppMessage.request(ByteArray(UserAppMessage.MAX_BYTES + 1), 27, 0)
        }
    }

    @Test fun `only catalog installs carry a bounded number of read handles`() {
        val catalog = request.copy(type = DeviceAction.USER_INSTALL)
        assertEquals(catalog, UserAppMessage.request(bytes(catalog), 27, 2))
        for (count in listOf(-1, 0, 129)) {
            assertThrows(IllegalArgumentException::class.java) { UserAppMessage.request(bytes(catalog), 27, count) }
        }
        val noFiles = listOf(
            DeviceAction.USER_UNINSTALL, DeviceAction.USER_INSTALL_EXISTING,
            DeviceAction.USER_PERMISSIONS_SCAN, DeviceAction.USER_PERMISSIONS_SET,
        )
        for (type in noFiles) {
            val command = bytes(request.copy(type = type))
            assertThrows(IllegalArgumentException::class.java) { UserAppMessage.request(command, 27, 1) }
        }
    }

    @Test fun `a permission report survives double JSON escaping without truncation`() {
        val detail = """{"permissions":[""" + "\"x\",".repeat(12_000) + "\"end\"]}"
        val done = CommandResults.done(request.copy(type = DeviceAction.USER_PERMISSIONS_SET), detail)
        val reply = bytes(done)
        assertTrue(reply.size > UserAppMessage.MAX_BYTES)
        assertEquals(done, UserAppMessage.response(reply, request.commandId))
        assertThrows(IllegalArgumentException::class.java) {
            UserAppMessage.response(ByteArray(128 * 1024 + 1), request.commandId)
        }
    }

    @Test fun `the callback needs a final result for this command`() {
        val done = CommandResults.done(request)
        assertEquals(done, UserAppMessage.response(bytes(done), request.commandId))
        assertThrows(IllegalArgumentException::class.java) { UserAppMessage.response(bytes(done), "51") }
        assertThrows(IllegalArgumentException::class.java) {
            UserAppMessage.response(bytes(CommandResults.accepted(request)), request.commandId)
        }
    }
}
