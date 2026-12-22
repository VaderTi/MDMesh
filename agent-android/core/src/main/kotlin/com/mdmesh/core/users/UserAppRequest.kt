/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import com.mdmesh.core.install.ApkPart
import com.mdmesh.core.install.InstallRequest
import com.mdmesh.proto.AndroidUserApps
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Instant

/** Only this allowlisted payload crosses users. No enrollment credentials, filesystem paths or download URLs. */
@Serializable
internal data class UserAppRequest(
    val serialNumber: Long,
    val packageName: String,
    val versionCode: Long,
    val sourceSerialNumber: Long? = null,
    val signerSha256: String? = null,
    val firstInstallTime: Long? = null,
    val confirmSharedUpdate: Boolean = false,
    val url: String? = null,
    val sha256: String? = null,
    val parts: List<Part> = emptyList(),
) {
    @Serializable
    data class Part(val url: String? = null, val sha256: String)

    fun install() = InstallRequest(
        packageName = packageName, versionCode = versionCode, url = url, sha256 = sha256,
        parts = parts.map { ApkPart(url = it.url, sha256 = it.sha256) },
    )

    fun local(command: CommandEnvelope): CommandEnvelope {
        val safe = copy(url = null, parts = parts.map { it.copy(url = null) })
        return command.copy(payload = ProtocolJson.json.encodeToJsonElement(safe).jsonObject)
    }

    fun verifiedSource(scan: AndroidUserApps?) = scan?.apps?.singleOrNull { it.pkg == packageName }
        ?.let { it.versionCode == versionCode && it.signerSha256 == signerSha256 } == true

    private fun validate(type: String, local: Boolean) {
        require(serialNumber in 0..Int.MAX_VALUE.toLong() && versionCode in 0..MAX_CODE)
        require(packageName.length <= MAX_PACKAGE && PACKAGE.matches(packageName))
        if (type == DeviceAction.USER_INSTALL) {
            validateLibrary(local)
        } else {
            require(parts.isEmpty() && url == null && sha256 == null && SIGNER.matches(signerSha256.orEmpty()))
            when (type) {
                DeviceAction.USER_INSTALL_EXISTING ->
                    require(sourceSerialNumber != null && sourceSerialNumber in 0..Int.MAX_VALUE.toLong() &&
                        sourceSerialNumber != serialNumber)
                DeviceAction.USER_UNINSTALL -> require((firstInstallTime ?: 0) > 0)
                else -> error("Unknown user app command")
            }
        }
    }

    private fun validateLibrary(local: Boolean) {
        require(confirmSharedUpdate && parts.size <= MAX_PARTS && versionCode > 0)
        val request = install()
        require(request.integrityProblem == null)
        require(request.apkParts.all { if (local) it.url == null else !it.url.isNullOrBlank() })
        if (local) require(SIGNER.matches(signerSha256.orEmpty()))
    }

    companion object {
        private const val MAX_PACKAGE = 255
        private const val MAX_CODE = 9_007_199_254_740_991L
        private const val MAX_PARTS = 128
        private const val MAX_TTL = 900
        private val PACKAGE = Regex("[A-Za-z0-9_][A-Za-z0-9_.]*")
        private val SIGNER = Regex("[a-f0-9]{64}")

        fun current(command: CommandEnvelope, now: Instant = Instant.now()): Boolean {
            val ttl = command.ttlSeconds ?: 0
            val start = runCatching { Instant.parse(command.issuedAt) }.getOrNull() ?: return false
            return ttl in 1..MAX_TTL && now.epochSecond - start.epochSecond in 0 until ttl.toLong()
        }

        fun parse(command: CommandEnvelope, local: Boolean = false): UserAppRequest {
            require(command.commandId.isNotBlank())
            require(command.requiresCapability == "device.${DeviceAction.ANDROID_USER_APPS_KEY}")
            val body = requireNotNull(command.payload)
            require("localPath" !in body && "runAfterInstall" !in body)
            val request = ProtocolJson.json.decodeFromJsonElement<UserAppRequest>(body)
            request.validate(command.type, local)
            return request
        }
    }
}
