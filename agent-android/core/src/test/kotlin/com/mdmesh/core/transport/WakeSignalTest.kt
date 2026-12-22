package com.mdmesh.core.transport

import com.mdmesh.core.testing.protoVector
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared wake frames (`proto/vectors/wake-signal.json`), which the server's AgentWakeHubTest reads too. */
class WakeSignalTest {
    private val vectors = protoVector("wake-signal.json")

    @Test fun readsEveryFrameTheServerSends() = assertReads("messages")

    @Test fun readsOrDropsOtherFrames() = assertReads("agentReads")

    @Test fun acknowledgesOnlyTrackedHints() {
        val tracked = vectors.getValue("tracked").jsonObject
        val signal = WakeSignal.parse(tracked.getValue("text").jsonPrimitive.content)
        assertEquals(tracked.getValue("receipt").jsonPrimitive.content, signal?.receipt())
        assertEquals(null, WakeSignal.parse("""{"wake":"commands","wakeId":-1}""")?.receipt())
    }

    private fun assertReads(group: String) {
        val cases = vectors.getValue(group).jsonArray
        assertTrue("the vector has $group", cases.isNotEmpty())
        for (case in cases) {
            val text = case.jsonObject.getValue("text").jsonPrimitive.content
            val reads = case.jsonObject.getValue("reads")
            val expected = if (reads is JsonNull) null else reads.jsonObject.let {
                WakeSignal(it.getValue("kind").jsonPrimitive.content, it.getValue("ttlSec").jsonPrimitive.intOrNull)
            }
            assertEquals(text, expected, WakeSignal.parse(text))
        }
    }
}
