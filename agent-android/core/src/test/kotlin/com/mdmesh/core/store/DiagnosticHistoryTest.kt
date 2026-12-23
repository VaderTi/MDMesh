package com.mdmesh.core.store

import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.ConfigApplyResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticHistoryTest {
    @Test fun boundedAcrossCommandsAndLocalApplies() {
        val journal = DiagnosticHistory()
        repeat(101) { index -> journal.received(command(index + 1), index.toLong()) }
        journal.configResult(null, ConfigApplyResult(revision, emptyMap()), "reapply", false, 101)
        val operations = journal.state().operations
        assertEquals(100, operations.size)
        assertEquals("reapply", operations.first().kind)
        assertEquals("3", operations.last().commandId)
        assertNull(operations.first().commandId)
    }

    @Test fun checksServerReceiptAgainstExactLocalResultAndKeepsDuplicateOutcome() {
        val journal = DiagnosticHistory()
        val first = CommandResult(commandId = "1", status = CommandStatus.FAILED, detail = "sensitive",
            completedAt = "2026-01-01T10:00:00Z")
        val newer = first.copy(status = CommandStatus.DONE, completedAt = "2026-01-01T10:00:01Z")
        journal.received(command(1), 0)
        journal.completed(first, 1)
        journal.received(command(1), 2)
        journal.completed(first.copy(status = CommandStatus.DONE, detail = "duplicate ignored"), 2)
        assertEquals("failed", journal.state().operations.single().status)
        journal.completed(newer, 3)
        journal.serverReceived(listOf(first))
        assertFalse(journal.state().operations.single().serverReceived)
        journal.serverReceived(listOf(newer))
        assertTrue(journal.state().operations.single().serverReceived)
    }

    @Test fun onlySafeOutcomesSurviveSerializationAndNewEnrollment() {
        val journal = DiagnosticHistory()
        journal.received(command(1).copy(type = "users.apps.permissions.set"), 1)
        journal.delivered(revision, 2)
        val outcomes = mapOf("policies.camera" to "applied", "appPermissions.secret.pkg.secretKey" to "failed: secret",
            "unknown secret key" to "secret value")
        journal.configResult("1", ConfigApplyResult(revision, outcomes), null, false, 3)
        val encoded = ProtocolJson.json.encodeToString(DiagnosticState.serializer(), journal.state())
        assertFalse(encoded.contains("secret"))
        val restored = DiagnosticHistory(ProtocolJson.json.decodeFromString(DiagnosticState.serializer(), encoded))
        val entry = restored.state().operations.single()
        assertEquals(10L, entry.userSerial)
        assertEquals(mapOf("policies.camera" to "applied", "apps.permissions.failed" to "1", "other.other" to "1"),
            entry.outcomes)
        assertNull(restored.state().appliedRevision)
        restored.reset()
        assertTrue(restored.state().operations.isEmpty())
        assertNull(restored.state().deliveredRevision)
        restored.configResult(null, ConfigApplyResult(revision, outcomes), "reapply", false, 4)
        assertTrue(restored.state().operations.isEmpty())
        restored.delivered(revision, 5)
        restored.configResult(null, ConfigApplyResult(revision, outcomes), "reapply", true, 6)
        assertEquals("reapply", restored.state().operations.single().kind)
    }

    private fun command(id: Int) = CommandEnvelope(commandId = id.toString(), issuedAt = "2026-01-01T10:00:00Z",
        type = "config.apply", payload = buildJsonObject {
            put("revision", revision)
            put("secret", "secret-value")
            put("serialNumber", 10)
        })

    private val revision = "a".repeat(64)
}
