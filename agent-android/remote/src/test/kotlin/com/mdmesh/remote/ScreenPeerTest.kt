package com.mdmesh.remote

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPeerTest {
    @Test fun onlyRelayIsReadyBeforeTheTurnDeadlineAndFallbackStillRequiresACandidate() {
        val vectors = File("../../proto/vectors/support-ice.json")
        for (row in Json.parseToJsonElement(vectors.readText()).jsonArray) {
            val sdp = row.jsonObject.getValue("sdp").jsonPrimitive.content
            val name = row.jsonObject.getValue("name").jsonPrimitive.content
            assertEquals(name, row.jsonObject.getValue("relay").jsonPrimitive.boolean, hasIceCandidate(sdp, true))
            assertEquals(name, row.jsonObject.getValue("candidate").jsonPrimitive.boolean, hasIceCandidate(sdp))
        }
    }

    @Test fun onlyAnAnswerWithACandidateCanBePublished() {
        val initial = "v=0\r\na=ice-options:trickle\r\na=end-of-candidates\r\n"
        assertFalse(hasIceCandidate(initial))
        assertFalse(hasIceCandidate("a=candidate:  \r\n"))
        assertFalse(hasIceCandidate("a=other:a=candidate:1\n"))
        val candidate = "a=candidate:1 1 UDP 2122260223 192.0.2.1 5000 typ host"
        assertTrue(hasIceCandidate("v=0\r\n$candidate\r\n"))
        assertTrue(hasIceCandidate("v=0\n$candidate"))
    }
}
