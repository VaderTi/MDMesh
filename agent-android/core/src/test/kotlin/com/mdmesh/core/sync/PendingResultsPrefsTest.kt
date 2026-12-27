package com.mdmesh.core.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.store.AgentPerformance
import com.mdmesh.core.store.PerformanceReport
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.CommandStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The buffer on the real SharedPreferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingResultsPrefsTest {

    @Test
    fun `approved resource snapshot includes in-flight items and tolerates unreadable preferences`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pending = PendingResults()
        val events = EventLog(context)
        val report = PerformanceReport(AgentPerformance { 0L }, pending, events)
        val result = CommandResult(commandId = "a", status = CommandStatus.DONE, completedAt = "2026-12-03T00:00:00Z")
        pending.add(listOf(result))
        val batch = pending.drain()
        events.record("boot")
        events.drain()
        val snapshot = report.read(context.cacheDir)
        assertEquals(1, snapshot.results)
        assertEquals(1, snapshot.events)
        events.delivered(1)
        pending.delivered(batch)
        context.getSharedPreferences("mdm_events", Context.MODE_PRIVATE).edit().putInt("events", 1).commit()
        val damaged = report.read(context.cacheDir)
        assertEquals(0, damaged.results)
        assertEquals(null, damaged.events)
    }

    @Test
    fun `coalescing preserves unacknowledged results across a partial ack and restart`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val writer = Executors.newSingleThreadExecutor()
        val backup = PendingResults.PrefsBackup(context, writer)
        val pending = PendingResults(backup)
        val release = CountDownLatch(1)
        val first = CommandResult(commandId = "a", status = CommandStatus.DONE, completedAt = "2026-12-03T00:00:00Z")
        val second = first.copy(commandId = "b")
        val third = first.copy(commandId = "c")
        try {
            writer.execute { release.await(5, TimeUnit.SECONDS) }
            pending.add(listOf(first, second))
            val batch = pending.drain()
            pending.add(listOf(third))
            pending.delivered(batch, accepted = 1)
            release.countDown()
            backup.flush()
            assertEquals(listOf(second, third), PendingResults(context).drain())
        } finally {
            release.countDown()
            writer.shutdown()
        }
    }

    @Test
    fun `a busy writer encodes only the latest waiting snapshot and flush persists it`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val writer = Executors.newSingleThreadExecutor()
        val backup = PendingResults.PrefsBackup(context, writer)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val encoded = AtomicInteger()
        try {
            backup.writeSnapshot {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                "first"
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(100) { index ->
                backup.writeSnapshot {
                    encoded.incrementAndGet()
                    "saved $index"
                }
            }
            release.countDown()
            backup.flush()
            assertEquals(1, encoded.get())
            assertEquals("saved 99", backup.read())
            backup.writeSnapshot { null }
            backup.flush()
            assertEquals(null, backup.read())
        } finally {
            release.countDown()
            writer.shutdown()
        }
    }

    @Test
    fun `a result saved with addNow is there for a new process`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rebooting = CommandResult(
            commandId = "c1",
            status = CommandStatus.DONE,
            detail = "rebooting",
            completedAt = "2026-12-03T00:00:00Z",
        )

        PendingResults(context).addNow(rebooting)

        // On disk, not only in the preferences this process caches (the second PendingResults shares them).
        val file = File(context.dataDir, "shared_prefs/mdm_pending_results.xml")
        assertTrue(file.readText(), file.readText().contains("rebooting"))
        assertEquals(listOf(rebooting), PendingResults(context).drain())
    }

    @Test
    fun `flush never throws, and waits for the write through an interrupt, keeping it set`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stopped = Executors.newSingleThreadExecutor().apply { shutdown() }
        PendingResults.PrefsBackup(context, stopped).flush() // submit is rejected

        val busy = CountDownLatch(1)
        val writer = Executors.newSingleThreadExecutor().apply { execute { busy.await() } }
        val backup = PendingResults.PrefsBackup(context, writer)
        backup.write("saved")
        val caller = Thread.currentThread()
        thread(isDaemon = true) { // frees the writer once flush is waiting
            while (caller.state != Thread.State.WAITING) Thread.yield()
            busy.countDown()
        }
        try {
            caller.interrupt()
            backup.flush()
            assertEquals("on disk", "saved", backup.read())
            assertTrue("the interrupt is still set", Thread.interrupted())
        } finally {
            Thread.interrupted()
            busy.countDown()
            writer.shutdown()
        }
    }
}
