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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.policy.OwnerUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal const val USER_APP_REQUEST = IBinder.FIRST_CALL_TRANSACTION
private const val REPLY = USER_APP_REQUEST + 1
private const val BIND_TIMEOUT_MS = 5_000L

internal fun calledByOwner(): Boolean {
    val caller = Binder.getCallingUid()
    return OwnerUser.isCurrent(caller) && OwnerUser.sameApp(caller, Process.myUid())
}

internal class UserAppEndpoint(val component: ComponentName, val descriptor: String)

/** A fresh callback for each exchange. Losing the binding never sends the request a second time. */
internal suspend fun <T : Any> UserAppAccess.exchange(
    serial: Long,
    endpoint: UserAppEndpoint,
    timeoutMs: Long,
    write: Parcel.() -> Unit = {},
    read: Parcel.() -> T?,
): T? {
    val start = SystemClock.elapsedRealtime()
    val user = (if (prepare()) target(serial) else null) ?: return null
    val connection = UserAppConnection(endpoint.component, endpoint.descriptor, serial, user, read)
    val binding = SystemClock.elapsedRealtime()
    var connected: Long? = null
    try {
        val bound = dpm.bindDeviceAdminServiceAsUser(
            admin, Intent().setComponent(endpoint.component), connection, Context.BIND_AUTO_CREATE, user,
        )
        return if (!bound) null else withTimeoutOrNull(timeoutMs) {
            val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connection.bound.await() }
            if (service != null) connected = SystemClock.elapsedRealtime()
            if (service == null || !connection.result.isActive || target(serial) != user) return@withTimeoutOrNull null
            service.send(endpoint.descriptor, USER_APP_REQUEST, serial) {
                writeStrongBinder(connection.receiver)
                write()
            }
            connection.result.await()?.takeIf { target(serial) == user }
        }
    } finally {
        // The dispatcher may exist even when Android refused to start a service in a stopped session.
        bestEffort { context.unbindService(connection) }
        connection.close()
        val end = SystemClock.elapsedRealtime()
        Log.i(
            "UsersLatency",
            "phase=${endpoint.component.shortClassName} prepareMs=${binding - start} " +
                "bindMs=${(connected ?: end) - binding} connected=${connected != null} elapsedMs=${end - start}",
        )
    }
}

private class UserAppConnection<T : Any>(
    private val expected: ComponentName,
    descriptor: String,
    serial: Long,
    user: UserHandle,
    read: Parcel.() -> T?,
) : ServiceConnection {
    val bound = CompletableDeferred<IBinder?>()
    val result = CompletableDeferred<T?>()

    val receiver = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val expectedApp = Binder.getCallingUserHandle() == user &&
                OwnerUser.sameApp(Binder.getCallingUid(), Process.myUid())
            if (!result.isActive || code != REPLY || !expectedApp) return false
            runCatching {
                data.enforceInterface(descriptor)
                check(data.readLong() == serial)
                val response = data.read()
                check(data.dataAvail() == 0)
                if (response != null) result.complete(response)
            }.onFailure { result.complete(null) }
            return true
        }
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        bound.complete(service.takeIf { name == expected })
    }

    fun close() {
        bound.complete(null)
        result.complete(null)
    }

    override fun onServiceDisconnected(name: ComponentName) = close()
    override fun onNullBinding(name: ComponentName) = close()
    override fun onBindingDied(name: ComponentName) = close()
}

internal fun IBinder.sendReply(descriptor: String, serial: Long, write: Parcel.() -> Unit) =
    send(descriptor, REPLY, serial, write)

private fun IBinder.send(descriptor: String, code: Int, serial: Long, write: Parcel.() -> Unit) {
    val data = Parcel.obtain()
    try {
        data.writeInterfaceToken(descriptor)
        data.writeLong(serial)
        data.write()
        check(transact(code, data, null, IBinder.FLAG_ONEWAY))
    } finally {
        data.recycle()
    }
}
