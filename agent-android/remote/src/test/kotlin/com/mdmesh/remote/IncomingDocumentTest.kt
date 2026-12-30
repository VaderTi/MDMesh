package com.mdmesh.remote

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingDocumentTest {
    @Test fun onlyMatchingBooleanReceiptCompletesOnce() {
        val events = mutableListOf<Pair<String, Boolean?>>()
        val receipt = FileReceipt { name, accepted -> events.add(name to accepted) }
        receipt.expect("1", "first")
        receipt.accept("2", true)
        receipt.accept("1", "true")
        assertTrue(events.isEmpty())
        receipt.accept("1", false)
        receipt.accept("1", true)
        receipt.expect("2", "legacy")
        receipt.expect("3", "last")
        receipt.accept("3", true)
        receipt.expire("2")
        receipt.accept("2", true)
        receipt.expire("3")
        assertEquals(listOf("first" to false, "last" to true, "legacy" to null), events)
    }

    @Test fun maximumFileFitsWireLimitEvenForSlashHeavyBase64() {
        val bytes = ByteArray(MAX_FILE) { 0xff.toByte() }
        val file = IncomingDocument("проверка.bin", bytes.size)
        for (start in bytes.indices step CHUNK) {
            val block = bytes.copyOfRange(start, minOf(bytes.size, start + CHUNK))
            val packet = chunkPacket(Base64.getEncoder().encodeToString(block))
            assertTrue(packet.length <= 20_000)
            val json = Json.parseToJsonElement(packet).jsonObject
            assertEquals("chunk", json.getValue("type").jsonPrimitive.content)
            file.append(Base64.getDecoder().decode(json.getValue("data").jsonPrimitive.content))
        }
        assertArrayEquals(bytes, file.finish())
    }

    @Test fun sharedDocumentContract() {
        val vectors = File("../../proto/vectors/support-file.json")
        for (row in Json.parseToJsonElement(vectors.readText()).jsonArray) {
            val name = row.jsonObject.getValue("name").jsonPrimitive.content
            val size = row.jsonObject.getValue("size").jsonPrimitive.int
            val allowed = row.jsonObject.getValue("allowed").jsonPrimitive.boolean
            val id = row.jsonObject["id"]?.jsonPrimitive?.content
            val ack = row.jsonObject["ack"]?.jsonPrimitive?.boolean ?: false
            assertEquals(name, ack, receiptId(id) != null)
            assertEquals(name, allowed, runCatching { IncomingDocument(name, size) }.isSuccess)
        }
    }

    @Test fun exactLengthAndOrderedBytes() {
        val file = IncomingDocument("пример.pdf", 3)
        file.append(byteArrayOf(1, 2))
        assertThrows(IllegalArgumentException::class.java) { file.finish() }
        file.append(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(1, 2, 3), file.finish())
        assertThrows(IllegalArgumentException::class.java) { file.append(byteArrayOf(4)) }
    }

    @Test fun rejectInvalidMetadataAndOversizedChunks() {
        for (invalid in listOf("", "../test", "dir\\name", "a\nb")) {
            assertThrows(IllegalArgumentException::class.java) { IncomingDocument(invalid, 1) }
        }
        for (invalid in listOf(-1, 0, MAX_FILE + 1)) {
            assertThrows(IllegalArgumentException::class.java) { IncomingDocument("file", invalid) }
        }
        val file = IncomingDocument("file", MAX_FILE)
        assertThrows(IllegalArgumentException::class.java) { file.append(ByteArray(12 * 1024 + 1)) }
    }
}
