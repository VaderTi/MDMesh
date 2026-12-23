package com.mdmesh.core.net

import kotlinx.serialization.Serializable

@Serializable
data class DiagnosticsStartRequest(val deviceId: String)

@Serializable
data class DiagnosticsStartResponse(
    val requestId: String,
    val code: String,
    val expiresInSeconds: Int,
)

@Serializable
data class DiagnosticsRedeemRequest(val deviceId: String, val requestId: String)

@Serializable
data class DiagnosticsRedeemResponse(
    val status: String,
    val sessionSeconds: Int? = null,
)
