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
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import com.mdmesh.core.users.LocalUserApps
import com.mdmesh.policy.OwnerUser
import com.mdmesh.proto.AndroidUserApps
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

private const val DESCRIPTOR = "com.mdmesh.agent.userApps.v1"
private const val REQUEST = IBinder.FIRST_CALL_TRANSACTION
private const val CHUNK = REQUEST + 1
internal const val CHUNK_BYTES = 32 * 1024
private const val TIMEOUT_MS = 2_000L

/** No extras, general RPC, or package queries from the caller. Exactly one read of the service user's own apps. */
class UserAppInventoryService : Service() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val caller = Binder.getCallingUid()
            if (code != REQUEST || !OwnerUser.isCurrent(caller) || !OwnerUser.sameApp(caller, Process.myUid())) {
                return false
            }
            data.enforceInterface(DESCRIPTOR)
            val serial = data.readLong()
            val callback = checkNotNull(data.readStrongBinder())
            require(data.dataAvail() == 0)
            if (busy.compareAndSet(false, true)) worker.launch {
                try {
                    runCatching { respond(serial, callback) }
                } finally {
                    busy.set(false)
                }
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint

    override fun onDestroy() {
        worker.cancel()
        super.onDestroy()
    }

    private fun respond(serial: Long, callback: IBinder) {
        val access = UserAppAccess(applicationContext)
        check(access.canServe(serial))
        val apps = checkNotNull(LocalUserApps.scan(this))
        val bytes = checkNotNull(LocalUserApps.encode(apps))
        check(access.canServe(serial))
        for (offset in bytes.indices step CHUNK_BYTES) {
            callback.send(CHUNK, serial) {
                writeInt(bytes.size)
                writeInt(offset)
                writeByteArray(bytes, offset, minOf(CHUNK_BYTES, bytes.size - offset))
            }
        }
    }
}

/** Only an affiliated full secondary user can be resolved. Binding starts its service, never a user session. */
internal class UserAppClient(private val context: Context) {
    private val access = UserAppAccess(context)
    private val component = ComponentName(context, UserAppInventoryService::class.java)

    suspend fun scan(serial: Long): AndroidUserApps? {
        check(access.owner())
        if (serial == 0L) return LocalUserApps.scan(context)
        check(access.prepare())
        val target = checkNotNull(access.target(serial))
        val connection = InventoryConnection(component, serial, target)
        val bytes = try {
            val bound = access.dpm.bindDeviceAdminServiceAsUser(
                access.admin, Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE, target,
            )
            if (bound) withTimeoutOrNull(TIMEOUT_MS) { connection.bytes.await() } else null
        } finally {
            // DPM allocated its dispatcher even when Android refused to start a service in a stopped session.
            runCatching { context.unbindService(connection) }
            connection.bytes.cancel()
        }
        check(bytes != null && access.target(serial) == target)
        return LocalUserApps.decode(bytes)
    }
}

private class InventoryConnection(
    private val expected: ComponentName,
    private val serial: Long,
    private val user: UserHandle,
) : ServiceConnection {
    val bytes = CompletableDeferred<ByteArray?>()

    private val receiver = object : Binder() {
        private val chunks = InventoryChunks()

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val expectedApp = Binder.getCallingUserHandle() == user &&
                OwnerUser.sameApp(Binder.getCallingUid(), Process.myUid())
            if (!bytes.isActive || code != CHUNK || !expectedApp) return false
            runCatching {
                data.enforceInterface(DESCRIPTOR)
                check(data.readLong() == serial)
                val total = data.readInt()
                val offset = data.readInt()
                val chunk = checkNotNull(data.createByteArray())
                check(data.dataAvail() == 0)
                chunks.append(total, offset, chunk)?.let { bytes.complete(it) }
            }.onFailure { bytes.complete(null) }
            return true
        }
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (!bytes.isActive) return
        runCatching {
            check(name == expected)
            service.send(REQUEST, serial) { writeStrongBinder(receiver) }
        }.onFailure { bytes.complete(null) }
    }

    override fun onServiceDisconnected(name: ComponentName) { bytes.complete(null) }
    override fun onNullBinding(name: ComponentName) { bytes.complete(null) }
    override fun onBindingDied(name: ComponentName) { bytes.complete(null) }
}

/** One receiver per connection. A gap, duplicate or interrupted stream can never produce a partial report. */
internal class InventoryChunks {
    private var buffer: ByteArray? = null
    private var position = 0

    @Synchronized
    fun append(total: Int, offset: Int, part: ByteArray): ByteArray? {
        require(total in 1..LocalUserApps.MAX_BYTES && offset == position && offset < total)
        require(part.size == minOf(CHUNK_BYTES, total - offset))
        val all = buffer ?: ByteArray(total).also { buffer = it }
        require(total == all.size)
        part.copyInto(all, position)
        position += part.size
        return all.takeIf { position == total }
    }
}

private inline fun IBinder.send(code: Int, serial: Long, write: Parcel.() -> Unit) {
    val data = Parcel.obtain()
    try {
        data.writeInterfaceToken(DESCRIPTOR)
        data.writeLong(serial)
        data.write()
        check(transact(code, data, null, IBinder.FLAG_ONEWAY))
    } finally {
        data.recycle()
    }
}
