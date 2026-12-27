package com.mdmesh.core.sync

import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingResultsTest {

    /** Stands in for SharedPreferences: survives a "process restart" (a new PendingResults on the same backup). */
    private class FakeBackup : PendingResults.Backup {
        var raw: String? = null
        val calls = mutableListOf<String>()
        var onFlush: () -> Unit = {}
        override fun read(): String? = raw
        override fun write(raw: String?) {
            this.raw = raw
            calls += "write"
        }
        override fun flush() {
            calls += "flush"
            onFlush()
        }
    }


    @Test
    fun `suppressed duplicates skip persistence and counts include unsent and in-flight results`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        pending.addNow(result("a"))
        pending.add(listOf(result("a", "duplicate")))
        assertEquals(listOf("write", "flush"), backup.calls)
        val batch = pending.drain()
        pending.add(listOf(result("b")))
        assertEquals(2, pending.count())
        assertEquals(2, PendingResults(backup).count())
        pending.delivered(batch)
        assertEquals(1, pending.count())
    }

    @Test
    fun `a replacement after a failed delivery gets its own escaped size`() {
        val pending = PendingResults()
        pending.add(listOf(result("a"), result("b")))
        pending.restore(pending.drain())
        val big = result("a", "\n".repeat(PendingResults.MAX_DETAIL_CHARS))
        pending.addNow(big)
        val batch = pending.drain()
        assertEquals(listOf(big), batch)
        pending.delivered(batch)
        assertEquals(listOf(result("b")), pending.drain())
    }

    @Test
    fun `results survive a process restart`() {
        val backup = FakeBackup()
        PendingResults(backup).add(listOf(result("a"), result("b")))

        assertEquals(listOf("a", "b"), PendingResults(backup).drain().map { it.commandId })
    }

    @Test
    fun `drained results stay persisted until the check-in that carried them succeeded`() {
        val backup = FakeBackup()
        val before = PendingResults(backup)
        before.add(listOf(result("a")))
        before.drain() // the process dies while this check-in is in flight

        val after = PendingResults(backup)
        val batch = after.drain()
        assertEquals(listOf("a"), batch.map { it.commandId })
        after.delivered(batch)
        assertTrue(PendingResults(backup).drain().isEmpty())
    }

    @Test
    fun `restore puts drained results back in front`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        pending.add(listOf(result("a")))
        val acks = pending.drain()
        pending.add(listOf(result("b")))
        pending.restore(acks)

        assertEquals(listOf("a", "b"), PendingResults(backup).drain().map { it.commandId })
    }

    @Test
    fun `unreadable stored results are dropped, not fatal`() {
        val backup = FakeBackup().apply { raw = "not json" }
        assertTrue(PendingResults(backup).drain().isEmpty())
    }

    private fun result(id: String, detail: String? = null, status: CommandStatus = CommandStatus.DONE) =
        CommandResult(
            commandId = id,
            status = status,
            detail = detail,
            completedAt = "2026-10-12T00:00:00Z",
        )

    @Test
    fun `addNow writes, then flushes outside the lock`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        var lockedAtFlush: Boolean? = null
        backup.onFlush = { lockedAtFlush = Thread.holdsLock(pending) }

        pending.addNow(result("a"))

        assertEquals(listOf("write", "flush"), backup.calls)
        assertEquals(false, lockedAtFlush)
    }

    @Test
    fun `adding the result addNow saved keeps one`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        val rebooting = result("a", "rebooting")
        pending.addNow(rebooting)
        pending.add(listOf(rebooting)) // the coordinator saving what the handler returned

        assertEquals(listOf(rebooting), PendingResults(backup).drain())
    }

    @Test
    fun `addNow replaces the buffered result for its command in place`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        pending.add(listOf(result("x")))
        pending.addNow(result("a", "rebooting"))
        pending.add(listOf(result("y")))
        val refused = result("a", "refused", CommandStatus.FAILED)

        pending.addNow(refused)

        assertEquals(listOf(result("x"), refused, result("y")), PendingResults(backup).drain())
    }

    @Test
    fun `add drops a later result for a command addNow saved, drained or not`() {
        val pending = PendingResults(FakeBackup())
        val rebooting = result("a", "rebooting")
        pending.addNow(rebooting)
        pending.add(listOf(result("a", "handler threw", CommandStatus.FAILED))) // the dispatcher's, if save threw

        val batch = pending.drain()
        assertEquals(listOf(rebooting), batch)
        pending.add(listOf(result("a", "handler threw", CommandStatus.FAILED)))
        pending.delivered(batch)
        assertEquals(emptyList<CommandResult>(), pending.drain())
    }

    @Test
    fun `only acknowledged IDs leave duplicate protection after partial delivery and retry`() {
        val pending = PendingResults()
        pending.addNow(result("a"))
        pending.addNow(result("b"))
        val retry = result("b", "duplicate")
        pending.restore(pending.drain())
        pending.add(listOf(retry))
        val batch = pending.drain()
        assertEquals(listOf(result("a"), result("b")), batch)
        pending.delivered(batch, accepted = 1)
        val next = result("a", "new")
        pending.add(listOf(next, retry))
        assertEquals(listOf(result("b"), next), pending.drain())
    }

    @Test
    fun `acknowledging the old result protects its queued replacement until its own ack`() {
        val pending = PendingResults()
        pending.addNow(result("a"))
        val first = pending.drain()
        val replacement = result("a", "updated")
        pending.addNow(replacement)
        pending.delivered(first)
        pending.add(listOf(result("a")))
        val second = pending.drain()
        assertEquals(listOf(replacement), second)
        pending.delivered(second)
        pending.add(listOf(result("a")))
        assertEquals(listOf(result("a")), pending.drain())
    }

    @Test
    fun `many completed commands do not permanently reserve their IDs`() {
        val pending = PendingResults()
        val commands = List(2000) { result(it.toString()) }
        commands.forEach {
            pending.addNow(it)
            pending.delivered(pending.drain())
        }
        pending.add(commands)
        val batch = pending.drain()
        assertEquals(commands.take(PendingResults.MAX_BATCH_RESULTS), batch)
        pending.delivered(batch)
        assertEquals(commands.drop(PendingResults.MAX_BATCH_RESULTS), pending.drain())
    }

    @Test
    fun `addNow in a new process keeps what the last one left`() {
        val backup = FakeBackup()
        PendingResults(backup).add(listOf(result("a")))

        PendingResults(backup).addNow(result("r"))

        assertEquals(listOf("a", "r"), PendingResults(backup).drain().map { it.commandId })
    }

    @Test
    fun `drain hands out at most one batch by count`() {
        val pending = PendingResults(FakeBackup())
        val total = 2 * PendingResults.MAX_BATCH_RESULTS + 5
        pending.add((1..total).map { result("c$it") })

        val first = pending.drain()
        assertEquals(PendingResults.MAX_BATCH_RESULTS, first.size)
        assertEquals("c1", first.first().commandId)
        pending.delivered(first)
        val second = pending.drain()
        assertEquals(PendingResults.MAX_BATCH_RESULTS, second.size)
        pending.delivered(second)
        assertEquals(5, pending.drain().size)
    }

    @Test
    fun `drain hands out at most one batch by size, but always at least one result`() {
        val pending = PendingResults(FakeBackup())
        val big = "x".repeat(PendingResults.MAX_DETAIL_CHARS - 1000)
        pending.add(listOf(result("a", big), result("b", big), result("c", big), result("d", big)))

        // Two of these fit in MAX_BATCH_CHARS, a third does not.
        val first = pending.drain()
        assertEquals(listOf("a", "b"), first.map { it.commandId })
        pending.delivered(first)
        val second = pending.drain()
        assertEquals(listOf("c", "d"), second.map { it.commandId })
        pending.delivered(second)
        assertTrue(pending.drain().isEmpty())

        // A single result larger than a batch still goes out on its own.
        pending.add(listOf(result("e", "x".repeat(PendingResults.MAX_DETAIL_CHARS))))
        assertEquals(listOf("e"), pending.drain().map { it.commandId })
    }

    @Test
    fun `an oversized result is kept as a short failure`() {
        val backup = FakeBackup()
        PendingResults(backup).add(listOf(result("huge", "x".repeat(PendingResults.MAX_DETAIL_CHARS + 1))))

        val sent = PendingResults(backup).drain().single()
        assertEquals("huge", sent.commandId)
        assertEquals(CommandStatus.FAILED, sent.status)
        assertTrue(sent.detail!!.startsWith("result too large"))
        assertTrue(backup.raw!!.length < 1000)
    }

    @Test
    fun `results the server did not accept go back to the front`() {
        val backup = FakeBackup()
        val pending = PendingResults(backup)
        pending.add(listOf(result("a"), result("b"), result("c")))
        val batch = pending.drain()
        pending.add(listOf(result("d")))

        pending.delivered(batch, accepted = 1)

        assertEquals(listOf("b", "c", "d"), PendingResults(backup).drain().map { it.commandId })
    }

    @Test
    fun `a stale acknowledgement cannot clear a retried batch with identical contents`() {
        val pending = PendingResults()
        pending.add(listOf(result("a")))
        val original = pending.drain()
        pending.restore(original)
        val retry = pending.drain()
        assertTrue(runCatching { pending.delivered(original) }.exceptionOrNull() is IllegalStateException)
        pending.restore(retry)
        assertEquals(original, pending.drain())
    }
}
