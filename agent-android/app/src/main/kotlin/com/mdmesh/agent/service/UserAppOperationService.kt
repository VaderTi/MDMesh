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

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.mdmesh.agent.UserSetupState
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.users.UserAppCommands
import com.mdmesh.core.users.UserAppCommands.Companion.UNAVAILABLE
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

private const val DESCRIPTOR = "com.mdmesh.agent.userAppOperation.v1"
private const val INSTALL_TIMEOUT_MS = 12 * 60_000L // Includes copying the parts and PackageInstaller's result.
private const val OPERATION_TIMEOUT_MS = 45_000L

private fun unknown(command: CommandEnvelope): String =
    if (command.type in UserAppCommands.PERMISSION_TYPES) "Permission outcome unknown, refresh permissions"
    else "User app operation outcome unknown, check the app list"

/** Only the local Profile Owner performs the operation. The caller never supplies a local filesystem path. */
@AndroidEntryPoint
class UserAppOperationService : Service() {
    @Inject lateinit var commands: UserAppCommands
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != USER_APP_REQUEST || !calledByOwner()) return false
            data.enforceInterface(DESCRIPTOR)
            val serial = data.readLong()
            val callback = checkNotNull(data.readStrongBinder())
            val bytes = checkNotNull(data.createByteArray())
            val count = data.readInt()
            val command = UserAppMessage.request(bytes, serial, count)
            if (!busy.compareAndSet(false, true)) {
                callback.report(serial, CommandResults.failed(command, "User app operation already in progress"))
            } else {
                submit(command, serial, callback, data, count)
            }
            return true
        }

        private fun submit(command: CommandEnvelope, serial: Long, callback: IBinder, data: Parcel, count: Int) {
            val files = mutableListOf<ParcelFileDescriptor>()
            runCatching<Unit> {
                repeat(count) { files.add(ParcelFileDescriptor.CREATOR.createFromParcel(data)) }
                require(data.dataAvail() == 0)
                worker.launch {
                    val access = UserAppAccess(applicationContext)
                    fun authorized(target: Long) =
                        target == serial && isActive && callback.isBinderAlive && access.canServe(target)
                    val start = SystemClock.elapsedRealtime()
                    val result = runCatching {
                        commands.executeLocal(command, files, ::authorized)
                    }.getOrElse { CommandResults.failed(command, unknown(command)) }
                    Log.i("UsersLatency", "phase=profileExecute elapsedMs=${SystemClock.elapsedRealtime() - start}")
                    callback.report(serial, result)
                }.invokeOnCompletion {
                    // Also covers cancellation before the worker gets to start.
                    files.closeParts()
                    busy.set(false)
                }
            }.onFailure {
                files.closeParts()
                busy.set(false)
            }.getOrThrow()
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint

    override fun onDestroy() {
        worker.cancel()
        super.onDestroy()
    }

    private fun IBinder.report(serial: Long, result: CommandResult) {
        bestEffort {
            sendReply(DESCRIPTOR, serial) {
                writeByteArray(ProtocolJson.json.encodeToString(result).encodeToByteArray())
            }
        }
    }
}

/** Core has validated the command, downloaded its APKs in Owner and stripped download URLs. */
internal class UserAppRouter(context: Context, private val commands: UserAppCommands) {
    private val access = UserAppAccess(context)
    private val endpoint = UserAppEndpoint(ComponentName(context, UserAppOperationService::class.java), DESCRIPTOR)

    suspend fun route(command: CommandEnvelope, serial: Long, files: List<File>): CommandResult =
        withContext(Dispatchers.IO) {
            val parts = mutableListOf<ParcelFileDescriptor>()
            var submitted = false
            try {
                UserAppMessage.validate(command, serial, files.size)
                check(access.owner() && !UserSetupState.isPending(access.context))
                files.forEach { parts.add(ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)) }
                if (serial == 0L) {
                    submitted = true
                    commands.executeLocal(command, parts) {
                        it == 0L && access.owner() && !UserSetupState.isPending(access.context)
                    }
                } else {
                    val request = ProtocolJson.json.encodeToString(command).encodeToByteArray()
                    require(request.size <= UserAppMessage.MAX_BYTES)
                    val timeout = when (command.type) {
                        DeviceAction.USER_INSTALL, DeviceAction.USER_PERMISSIONS_SET -> INSTALL_TIMEOUT_MS
                        else -> OPERATION_TIMEOUT_MS
                    }
                    val result = access.exchange(serial, endpoint, timeout, write = {
                        check(!UserSetupState.isPending(access.context))
                        writeByteArray(request)
                        writeInt(parts.size)
                        parts.forEach { it.writeToParcel(this, 0) }
                        submitted = true
                    }) {
                        UserAppMessage.response(checkNotNull(createByteArray()), command.commandId)
                    }
                    result ?: CommandResults.failed(command, if (submitted) unknown(command) else UNAVAILABLE)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                CommandResults.failed(command, if (submitted) unknown(command) else UNAVAILABLE)
            } finally {
                parts.closeParts()
            }
        }
}

private fun List<ParcelFileDescriptor>.closeParts() = forEach { bestEffort { it.close() } }

/** Bind payload, Android user and callback to one operation. Only APK installs carry descriptors. */
internal object UserAppMessage {
    const val MAX_BYTES = 64 * 1024
    // The 48 KiB permission report is JSON escaped a second time inside CommandResult.detail.
    private const val MAX_RESPONSE_BYTES = 128 * 1024
    private const val MAX_PARTS = 128

    fun validate(command: CommandEnvelope, serial: Long, count: Int) {
        require(command.commandId.isNotBlank() && command.type in UserAppCommands.TYPES)
        require(serial >= 0 && command.payload?.get("serialNumber") == JsonPrimitive(serial))
        require(if (command.type == DeviceAction.USER_INSTALL) count in 1..MAX_PARTS else count == 0)
    }

    fun request(bytes: ByteArray, serial: Long, count: Int): CommandEnvelope {
        require(serial > 0 && bytes.size in 1..MAX_BYTES)
        return ProtocolJson.json.decodeFromString<CommandEnvelope>(bytes.decodeToString(throwOnInvalidSequence = true))
            .also { validate(it, serial, count) }
    }

    fun response(bytes: ByteArray, id: String): CommandResult {
        require(bytes.size in 1..MAX_RESPONSE_BYTES)
        return ProtocolJson.json.decodeFromString<CommandResult>(bytes.decodeToString(throwOnInvalidSequence = true))
            .also { require(it.commandId == id && it.status != CommandStatus.ACCEPTED) }
    }
}
