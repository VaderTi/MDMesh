package com.mdmesh.core.net

import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ResponseEnvelopeTest {
    @Test fun genericEnvelopeSupportsExplicitAndInferredSerializers() {
        val json = ProtocolJson.json
        val encoded = """{"status":"OK","data":"value"}"""
        val explicit = json.decodeFromString(ResponseEnvelope.serializer(String.serializer()), encoded)
        assertEquals(ResponseEnvelope(status = "OK", data = "value"), explicit)
        assertEquals(explicit, json.decodeFromString<ResponseEnvelope<String>>(encoded))
        assertFalse(json.decodeFromString<ResponseEnvelope<String>>("""{"status":"ERROR"}""").isOk)
    }
}
