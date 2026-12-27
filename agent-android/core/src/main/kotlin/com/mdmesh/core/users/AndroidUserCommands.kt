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
import android.os.UserManager
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.devicepolicy.commitChanges
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration
import java.time.Instant

/**
 * User mutations are not repeatable. Persist an uncertain outcome before entering Android, even if a process
 * death prevents returning from the call. A redelivery always replays that outcome or the final one.
 */
class AndroidUserCommands(
    private val users: AndroidUsers,
    private val journal: SharedPreferences,
    private val setupPending: () -> Boolean,
    private val save: (CommandResult) -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    fun handler(action: String): CommandHandler = object : CommandHandler {
        override val type = action
        override val persistsResult = true
        override suspend fun handle(command: CommandEnvelope): CommandResult = synchronized(LOCK) {
            require(command.type == type)
            execute(command)
        }
    }

    private fun execute(command: CommandEnvelope): CommandResult {
        val key = command.commandId
        if (key.isBlank()) return CommandResults.failed(command, "Missing command id")
        val previous = journal.getString(key, null)?.let { ProtocolJson.json.decodeFromString<Receipt>(it) }
        return when {
            previous == null -> executeOnce(command)
            previous.type == command.type && previous.issuedAt == command.issuedAt -> previous.result.also(save)
            else -> CommandResults.failed(command, "User command id already used").also(save)
        }
    }

    private fun executeOnce(command: CommandEnvelope): CommandResult {
        val uncertain = CommandResults.failed(command, "User operation outcome unknown, check the user list")
        if (!persist(command, uncertain)) return CommandResults.failed(command, "Cannot reserve user operation")
        save(uncertain)
        val result = runCatching { perform(command) }.getOrElse { failure ->
            val reason = when (failure) {
                is UserManager.UserOperationException -> "Android user error ${failure.userOperationResult}"
                is IllegalArgumentException, is IllegalStateException -> failure.message
                else -> null
            }
            CommandResults.failed(command, reason ?: "User operation failed, check the user list")
        }
        persist(command, result)
        save(result)
        return result
    }

    /** A restored server database could issue a numeric command id a second time. Never reuse its old success. */
    @Serializable
    private data class Receipt(val type: String, val issuedAt: String, val result: CommandResult)

    private fun persist(command: CommandEnvelope, result: CommandResult): Boolean {
        val receipt = Receipt(command.type, command.issuedAt, result)
        return journal.commitChanges { putString(result.commandId, ProtocolJson.json.encodeToString(receipt)) }
    }

    private fun perform(command: CommandEnvelope): CommandResult {
        val ttl = command.ttlSeconds
        val age = runCatching { Duration.between(Instant.parse(command.issuedAt), now()).seconds }.getOrNull()
        return when {
            !users.available() -> CommandResults.unsupported(command, "System Device Owner required")
            command.requiresCapability != "device.${DeviceAction.ANDROID_USERS_KEY}" ->
                CommandResults.failed(command, "Missing Android users capability")
            ttl == null || ttl !in 1..MAX_TTL || age == null || age < 0 || age >= ttl ->
                CommandResults.expired(command, "Invalid or expired user command")
            setupPending() -> CommandResults.failed(command, "Local user setup unfinished")
            command.type == DeviceAction.USERS_CREATE -> create(command)
            command.type == DeviceAction.USERS_REMOVE -> remove(command)
            else -> CommandResults.unsupported(command)
        }
    }

    private fun create(command: CommandEnvelope): CommandResult {
        val value = command.payload?.get("name") as? JsonPrimitive
        val raw = value?.takeIf { it.isString }?.content
        val name = raw?.trim()
        require(!name.isNullOrEmpty() && raw.length <= MAX_NAME && raw.codePoints().noneMatch(::invalidCharacter)) {
            "Invalid user name"
        }
        val created = checkNotNull(users.create(name)) { "User creation outcome unknown, check the user list" }
        return CommandResults.done(command, "serialNumber=${created.serial ?: "unknown"}")
    }

    private fun remove(command: CommandEnvelope): CommandResult {
        val payload = command.payload
        val serial = payload?.number("serialNumber")
        require(serial != null && serial > OWNER && serial == payload.number("confirmSerialNumber")) {
            "A matching positive user serial number is required"
        }
        users.remove(serial)
        return CommandResults.done(command, "serialNumber=$serial")
    }

    private fun JsonObject.number(field: String) =
        (get(field) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()

    private fun invalidCharacter(code: Int): Boolean =
        Character.isISOControl(code) || Character.getType(code) == Character.SURROGATE.toInt()

    private companion object {
        const val MAX_NAME = 64
        const val MAX_TTL = 900
        val LOCK = Any()
    }
}
