/*
 * Headwind MDM: Open Source Android MDM Software
 * https://h-mdm.com
 *
 * Ported from hmdm-android InstallUtils.java and XapkUtils.java and changed for MDMesh:
 * rewritten in Kotlin with coroutines and OkHttp, split parts sent by the server rather
 * than unpacked from an XAPK, and SHA-256 checks added.
 *
 * Copyright (C) 2019 Headwind Solutions LLC (http://h-sms.com)
 * Modifications Copyright (C) 2026 the MDMesh contributors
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

package com.mdmesh.core.install

import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

private const val TRANSFER_BUFFER_BYTES = 64 * 1024

/** Download, hash a local file or stage a session part, checking cancellation between blocks. */
internal fun CoroutineContext.transfer(
    input: InputStream,
    output: OutputStream?,
    digest: MessageDigest?,
    limit: Long = Long.MAX_VALUE,
): Long {
    val buffer = ByteArray(TRANSFER_BUFFER_BYTES)
    var total = 0L
    while (true) {
        ensureActive()
        val read = input.read(buffer)
        if (read < 0) return total
        if (total + read > limit) throw PrefetchTooLarge()
        output?.write(buffer, 0, read)
        digest?.update(buffer, 0, read)
        total += read
    }
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal class PrefetchTooLarge : java.io.IOException()
