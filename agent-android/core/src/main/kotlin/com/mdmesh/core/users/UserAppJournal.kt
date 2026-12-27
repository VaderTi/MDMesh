/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.content.SharedPreferences
import androidx.core.content.edit
import com.mdmesh.core.command.CommandResults
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.time.Instant

/**
 * Reserve before handing an operation to another user or to Android. A crash or lost Binder response
 * never authorizes a second mutation. A fresh inventory resolves what actually happened on the device.
 */
internal class UserAppJournal(private val prefs: SharedPreferences) {
    private val lock = Mutex()

    @Serializable
    private data class Receipt(val fingerprint: String, val until: Long, val result: CommandResult)

    suspend fun once(
        command: CommandEnvelope,
        save: (CommandResult) -> Unit = {},
        action: suspend () -> CommandResult,
    ): CommandResult = lock.withLock {
        val now = Instant.now()
        if (!UserAppRequest.current(command, now)) {
            return@withLock CommandResults.expired(command, "Expired user app command")
        }
        val fingerprint = LocalUserApps.sha256(ProtocolJson.json.encodeToString(command).encodeToByteArray())
        val key = command.commandId
        val old = prefs.getString(key, null)?.let { ProtocolJson.json.decodeFromString<Receipt>(it) }
        if (old != null) {
            return@withLock if (old.fingerprint == fingerprint) old.result.also(save)
            else CommandResults.failed(command, "User app command id already used")
        }
        val hint = if (command.type in UserAppCommands.PERMISSION_TYPES) "refresh permissions" else "check the app list"
        val unknown = CommandResults.failed(command, "User app outcome unknown, $hint")
        val reserved = Receipt(fingerprint, now.epochSecond + RETAIN_SECONDS, unknown)
        val edit = prefs.edit()
        for ((id, raw) in prefs.all) {
            if (raw is String && ProtocolJson.json.decodeFromString<Receipt>(raw).until < now.epochSecond) {
                edit.remove(id)
            }
        }
        if (!edit.putString(key, ProtocolJson.json.encodeToString(reserved)).commit()) {
            return@withLock CommandResults.failed(command, "Cannot reserve user app command")
        }
        save(unknown)
        val result = try {
            action().also { check(it.commandId == key) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics may include the signed APK URL. Keep only a bounded, safe error.
            unknown
        }
        // A permission report is sensitive and can be large. PendingResults already persists it until
        // the server acknowledges it. Keep only the replay guard in the two operation journals.
        if (command.type !in UserAppCommands.PERMISSION_TYPES) {
            prefs.edit(commit = true) {
                putString(key, ProtocolJson.json.encodeToString(reserved.copy(result = result)))
            }
        }
        result.also(save)
    }

    private companion object {
        const val RETAIN_SECONDS = 24 * 60 * 60L
    }
}
