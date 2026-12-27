package com.mdmesh.core.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.EventType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.measureNanoTime

/** Reproducible queue workloads. Report host timings, assert only ordering and retention. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueStorageLoadTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun fullEventBuffer() {
        val events = EventLog(context)
        repeat(EventLog.CAP) { events.record("seed", it.toString()) }
        val record = LongArray(EVENT_WRITES) { index ->
            measureNanoTime { events.record("new", index.toString()) }
        }
        report("EventLog.record at cap=${EventLog.CAP} (apply)", record)

        val sent = events.drain(EventLog.CAP)
        assertEquals(EventLog.CAP, sent.size)
        assertEquals(EventType.EVENTS_DROPPED, sent.first().type)
        assertEquals(EVENT_WRITES + 1, EventLog.droppedCount(sent.first()))
        val retained = EVENT_WRITES - EventLog.CAP + 1 until EVENT_WRITES
        assertEquals(retained.map { it.toString() }, sent.drop(1).map { it.detail })
        val reader = EventLog(context)
        assertEquals(sent, reader.drain(EventLog.CAP))
        reader.delivered(SAMPLES)
        val remaining = EventLog(context).drain(EventLog.CAP)
        assertEquals(sent.drop(SAMPLES), remaining)
        reader.delivered(remaining.size)
        assertEquals(0, events.count())
    }

    @Test fun typicalResultQueue() = exerciseResults(SAMPLES)

    @Test fun fullResultBatch() = exerciseResults(PendingResults.MAX_BATCH_RESULTS)

    private fun exerciseResults(size: Int) {
        val writer = Executors.newSingleThreadExecutor()
        try {
            val backup = PendingResults.PrefsBackup(context, writer)
            val pending = PendingResults(backup)
            val expected = MutableList(size) {
                CommandResult(commandId = "id-$it", status = CommandStatus.DONE, completedAt = "2026-12-03T00:00:00Z")
            }
            pending.add(expected)
            backup.flush()
            val save = LongArray(SAMPLES) { index ->
                expected[index] = expected[index].copy(detail = "updated-$index")
                measureNanoTime { pending.addNow(expected[index]) }
            }
            report("PendingResults.addNow size=$size (commit)", save)
            assertEquals(expected, pending.drain())
            exerciseAcknowledgements(backup, expected)
        } finally {
            writer.shutdown()
        }
    }

    private fun exerciseAcknowledgements(backup: PendingResults.Backup, expected: List<CommandResult>) {
        val drain = LongArray(SAMPLES)
        val ack = LongArray(SAMPLES)
        repeat(SAMPLES) { index ->
            // Recreate the queue each time. The framework preferences object is shared within this process.
            val reader = PendingResults(backup)
            val started = System.nanoTime()
            val batch = reader.drain()
            drain[index] = System.nanoTime() - started
            assertEquals(expected.drop(index), batch)
            ack[index] = measureNanoTime {
                reader.delivered(batch, accepted = 1)
                backup.flush()
            }
        }
        report("PendingResults.reload+drain initial=${expected.size}", drain)
        report("PendingResults.ackOne+flush initial=${expected.size}", ack)
        val last = PendingResults(backup)
        val tail = last.drain()
        assertEquals(expected.drop(SAMPLES), tail)
        last.delivered(tail)
        backup.flush()
        assertEquals(0, PendingResults(backup).count())
    }

    private fun report(label: String, timings: LongArray) {
        val nearestRank = (timings.size * 95 - 1) / 100
        val micros = TimeUnit.NANOSECONDS.toMicros(timings.sortedArray()[nearestRank])
        println("QueueStorageLoadTest $label n=${timings.size} p95=${micros}us")
    }

    private companion object {
        const val EVENT_WRITES = 1_000
        const val SAMPLES = 100
    }
}
