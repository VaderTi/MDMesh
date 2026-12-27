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
import com.mdmesh.core.users.LocalUserApps
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.AndroidUserApps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private const val DESCRIPTOR = "com.mdmesh.agent.userApps.v1"
internal const val CHUNK_BYTES = 32 * 1024
private const val TIMEOUT_MS = 2_000L

/** No extras, general RPC, or package queries from the caller. Exactly one read of the service user's own apps. */
class UserAppInventoryService : Service() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != USER_APP_REQUEST || !calledByOwner()) {
                return false
            }
            data.enforceInterface(DESCRIPTOR)
            val serial = data.readLong()
            val callback = checkNotNull(data.readStrongBinder())
            require(data.dataAvail() == 0)
            if (busy.compareAndSet(false, true)) worker.launch {
                try {
                    bestEffort { respond(serial, callback) }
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
            callback.sendReply(DESCRIPTOR, serial) {
                writeInt(bytes.size)
                writeInt(offset)
                writeByteArray(bytes, offset, minOf(CHUNK_BYTES, bytes.size - offset))
            }
        }
        // A stopped user may miss the package update broadcast. A successful local inventory
        // offers a second opportunity to check persisted rules without starting this user's sync.
        UserPermissionWorker.schedule(applicationContext)
    }
}

/** Only an affiliated full secondary user can be resolved. Binding starts its service, never a user session. */
internal class UserAppClient(private val context: Context) {
    private val access = UserAppAccess(context)
    private val endpoint = UserAppEndpoint(ComponentName(context, UserAppInventoryService::class.java), DESCRIPTOR)

    suspend fun scan(serial: Long): AndroidUserApps? {
        check(access.owner())
        if (serial == 0L) return LocalUserApps.scan(context)
        val chunks = InventoryChunks()
        return access.exchange(serial, endpoint, TIMEOUT_MS) {
            chunks.append(readInt(), readInt(), checkNotNull(createByteArray()))
        }?.let(LocalUserApps::decode)
    }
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
