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

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.UserManager
import com.mdmesh.proto.AndroidUserApp
import com.mdmesh.proto.AndroidUserApps
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.encodeToString
import java.security.MessageDigest

/** Always use this process's own PackageManager. Launcher visibility is irrelevant to installed apps. */
object LocalUserApps {
    const val MAX_BYTES = 500 * 1024
    private const val MAX_APPS = 1024
    private const val MAX_PACKAGE = 255
    private const val MAX_LABEL = 160
    private const val MAX_VERSION = 128
    private const val MAX_VERSION_CODE = 9_007_199_254_740_991L
    private const val SYSTEM = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
    private val packageName = Regex("[A-Za-z0-9_][A-Za-z0-9_.]*")

    @Suppress("DEPRECATION") // The PackageInfoFlags overload requires API 33.
    fun scan(context: Context): AndroidUserApps? = runCatching {
        val users = context.getSystemService(UserManager::class.java)
        check(users.isUserUnlocked)
        val pm = context.packageManager
        val packages = pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES)
        // The agent must be visible to itself, even when it is a system app. An empty PM reply isn't a scan.
        check(packages.any { it.packageName == context.packageName })
        val result = collect(packages) { pm.getApplicationLabel(it).toString() }
        check(users.isUserUnlocked)
        result
    }.getOrNull()

    internal fun collect(packages: List<PackageInfo>, label: (ApplicationInfo) -> String): AndroidUserApps {
        val apps = packages.asSequence().mapNotNull { info ->
            val app = checkNotNull(info.applicationInfo)
            if (app.flags and SYSTEM != 0) return@mapNotNull null
            val pkg = info.packageName
            check(pkg.length <= MAX_PACKAGE && packageName.matches(pkg))
            val title = runCatching { label(app) }.getOrDefault(pkg).clean(MAX_LABEL)
            AndroidUserApp(
                pkg = pkg,
                label = title.ifBlank { pkg.take(MAX_LABEL) },
                versionName = info.versionName?.clean(MAX_VERSION)?.takeIf { it.isNotBlank() },
                versionCode = info.longVersionCode.takeIf { it in 0..MAX_VERSION_CODE },
                signerSha256 = signer(info),
                firstInstallTime = info.firstInstallTime.takeIf { it > 0 },
            )
        }.take(MAX_APPS + 1).toList()
        check(apps.size <= MAX_APPS && apps.distinctBy { it.pkg }.size == apps.size)
        return AndroidUserApps(System.currentTimeMillis(), apps.sortedBy { it.pkg })
    }

    /** Match the current signer set, independent of order. Never use a past rotated key as current. */
    internal fun signer(info: PackageInfo): String? {
        val signers = info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: return null
        val digests = signers.map { sha256(it.toByteArray()) }.sorted()
        return digests.singleOrNull() ?: sha256(digests.joinToString("").encodeToByteArray())
    }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Bound every string by UTF-16 units, without emitting a split surrogate pair. */
    private fun String.clean(limit: Int): String = buildString {
        var index = 0
        while (index < this@clean.length && length < limit) {
            val code = this@clean.codePointAt(index)
            val units = Character.charCount(code)
            index += units
            if (length + units > limit) break
            if (!Character.isISOControl(code) && Character.getType(code) != Character.SURROGATE.toInt()) {
                appendCodePoint(code)
            }
        }
    }.trim()

    fun encode(value: AndroidUserApps): ByteArray? =
        ProtocolJson.json.encodeToString(value).encodeToByteArray().takeIf { it.size <= MAX_BYTES }

    fun decode(encoded: ByteArray): AndroidUserApps? = runCatching {
        require(encoded.size <= MAX_BYTES)
        ProtocolJson.json.decodeFromString<AndroidUserApps>(encoded.decodeToString(throwOnInvalidSequence = true))
            .also { require(it.apps.size <= MAX_APPS) }
    }.getOrNull()
}
