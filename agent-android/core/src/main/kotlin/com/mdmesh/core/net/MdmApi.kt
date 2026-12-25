package com.mdmesh.core.net

import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.AgentCheckInResponse
import com.mdmesh.proto.AgentEnrollRequest
import com.mdmesh.proto.AgentEnrollResponse
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Tag

/** Transport choice for the check-in after Android's default network path changes. */
enum class CheckInConnection { POOLED, FRESH }

/**
 * Retrofit contract for the device <-> server agent v1 protocol.
 * Paths and shapes mirror `proto/endpoints.md`.
 *
 * Calls return the server's `{status,message,data}` envelope. The sync loop is
 * the source of truth; push (MQTT/long-poll) is only an optimisation that triggers an
 * early check-in.
 */
interface MdmApi {
    /** Request a short lived, administrator approved, read only local diagnostics session. */
    @POST("rest/public/agent/v1/diagnostics/start")
    suspend fun startDiagnostics(
        @Header("Authorization") authorization: String,
        @Body request: DiagnosticsStartRequest,
    ): ResponseEnvelope<DiagnosticsStartResponse>

    /** Poll the administrator approval state for a diagnostics request. */
    @POST("rest/public/agent/v1/diagnostics/redeem")
    suspend fun redeemDiagnostics(
        @Header("Authorization") authorization: String,
        @Body request: DiagnosticsRedeemRequest,
    ): ResponseEnvelope<DiagnosticsRedeemResponse>

    @POST("rest/public/agent/v1/command-results")
    suspend fun userResult(
        @Header("Authorization") authorization: String,
        @Body request: AgentCheckInRequest,
    ): ResponseEnvelope<String>

    /** Publish outcomes without running another check-in or claiming commands. */
    @POST("rest/public/agent/v1/config-progress")
    suspend fun configProgress(
        @Header("Authorization") authorization: String,
        @Body request: AgentCheckInRequest,
    ): ResponseEnvelope<String>

    /** Token-gated enrollment. Returns the server-issued opaque device id. */
    @POST("rest/public/agent/v1/enroll")
    suspend fun enroll(@Body request: AgentEnrollRequest): ResponseEnvelope<AgentEnrollResponse>

    /**
     * Advertise capabilities + ack prior commands; receive the next gated batch.
     * [authorization] is `Bearer <deviceSecret>` (the per-device secret from enrollment).
     */
    @POST("rest/public/agent/v1/checkin")
    suspend fun checkIn(
        @Header("Authorization") authorization: String,
        @Body request: AgentCheckInRequest,
        @Tag connection: CheckInConnection = CheckInConnection.POOLED,
    ): ResponseEnvelope<AgentCheckInResponse>
}
