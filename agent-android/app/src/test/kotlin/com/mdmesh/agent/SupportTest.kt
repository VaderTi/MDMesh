package com.mdmesh.agent

import com.mdmesh.core.net.ResponseEnvelope
import com.mdmesh.proto.ProtocolJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportTest {
    @Test fun onlyLiveRepliesForTheExpectedSessionAreAccepted() {
        val json = """{"status":"OK","data":{"state":"pending","sessionId":"abc","expiresAt":100,"operator":"IT"}}"""
        val response = ProtocolJson.json.decodeFromString<ResponseEnvelope<SupportReply>>(json)
        val reply = requireNotNull(response.data)
        assertTrue(reply.validFor("abc", 99))
        assertFalse(reply.validFor("abc", 100))
        assertFalse(reply.validFor("other", 99))
        assertTrue(SupportReply("active", "abc", expiresAt = 100).validFor("abc", 99))
        assertFalse(SupportReply("ended", "abc", expiresAt = 100).validFor("abc", 99))
        assertFalse(SupportReply("pending", "abc").validFor("abc", 99))
    }

    @Test fun pickerNamesDoNotCarryPathsControlsOrDirectionOverrides() {
        assertEquals("invoice.pdf", safeSupportName("../dir\\invo\u202Eice\n.pdf"))
        assertEquals("file.bin", safeSupportName(".."))
        assertTrue(safeSupportName("а".repeat(300)).length <= 100)
        assertEquals("a".repeat(99), safeSupportName("a".repeat(99) + "📄.pdf"))
    }

    @Test fun pickerAcceptsBothInclusiveLimitsAndRejectsOneExtraByte() {
        val bytes = ByteArray(SUPPORT_MAX_BYTES) { it.toByte() }
        assertArrayEquals(bytes, readSupportFile(bytes.inputStream()))
        assertArrayEquals(byteArrayOf(1), readSupportFile(byteArrayOf(1).inputStream()))
        assertThrows(InvalidSupportFileSize::class.java) {
            readSupportFile(ByteArray(SUPPORT_MAX_BYTES + 1).inputStream())
        }
    }

    @Test fun readsAtMostOneByteOverTheLimitEvenIfTheProviderHasMore() {
        val stream = ByteArray(SUPPORT_MAX_BYTES + 2).inputStream()
        assertThrows(IllegalArgumentException::class.java) { readSupportFile(stream) }
        assertEquals(1, stream.available())
        assertThrows(IllegalArgumentException::class.java) { readSupportFile(byteArrayOf().inputStream()) }
        val bytes = byteArrayOf(1, 2, 3)
        assertArrayEquals(bytes, readSupportFile(bytes.inputStream()))
    }
}
