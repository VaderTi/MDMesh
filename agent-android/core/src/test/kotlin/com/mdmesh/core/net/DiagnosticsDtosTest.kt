package com.mdmesh.core.net

import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.ProtocolJson
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticsDtosTest {
    private val wire = protoVector("diagnostics-access.json")

    @Test
    fun `diagnostics calls send the enrolled id and request id`() {
        val json = ProtocolJson.json
        assertEquals(
            wire.getValue("startRequest"),
            json.encodeToJsonElement(DiagnosticsStartRequest.serializer(), DiagnosticsStartRequest("device-1")),
        )
        assertEquals(
            wire.getValue("redeemRequest"),
            json.encodeToJsonElement(
                DiagnosticsRedeemRequest.serializer(),
                DiagnosticsRedeemRequest("device-1", "abcd1234abcd1234abcd1234abcd1234abcd1234abc"),
            ),
        )
    }

    @Test
    fun `pending approval response does not require session duration`() {
        val decoded = ProtocolJson.json.decodeFromJsonElement(
            DiagnosticsRedeemResponse.serializer(),
            wire.getValue("pending"),
        )
        assertEquals(DiagnosticsRedeemResponse("pending"), decoded)
    }

    @Test
    fun `diagnostics starts with code and returns bounded session duration`() {
        val json = ProtocolJson.json
        val start = json.decodeFromJsonElement(DiagnosticsStartResponse.serializer(), wire.getValue("start"))
        assertEquals("abcd1234abcd1234abcd1234abcd1234abcd1234abc", start.requestId)
        assertEquals("01234567", start.code)
        assertEquals(120, start.expiresInSeconds)
        assertEquals(DiagnosticsRedeemResponse("granted", 180),
            json.decodeFromJsonElement(DiagnosticsRedeemResponse.serializer(), wire.getValue("granted")))
    }
}
