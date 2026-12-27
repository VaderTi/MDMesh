package com.mdmesh.core.install

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests: status values are plain ints (the same values as the
 * `PackageInstaller.STATUS_*` constants) so the test needs no Android stubs.
 */
class InstallResultBusTest {

    private companion object {
        const val STATUS_SUCCESS = 0
        const val STATUS_FAILURE = 1
        const val STATUS_FAILURE_BLOCKED = 2
    }

    private val bus = InstallResultBus()

    @Test
    fun `await returns the event published for the matching session id`() = runTest {
        val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.submitAndAwait(42, 60_000L) {} }

        bus.publish(sessionId = 42, status = STATUS_SUCCESS, message = "ok")

        val event = checkNotNull(deferred.await())
        assertEquals(42, event.sessionId)
        assertEquals(STATUS_SUCCESS, event.status)
        assertEquals("ok", event.message)
    }

    @Test
    fun `await ignores events for other sessions and returns only its own`() = runTest {
        val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.submitAndAwait(2, 60_000L) {} }

        bus.publish(sessionId = 1, status = STATUS_FAILURE, message = "other")
        bus.publish(sessionId = 3, status = STATUS_FAILURE_BLOCKED, message = "another")
        bus.publish(sessionId = 2, status = STATUS_SUCCESS, message = "mine")

        val event = checkNotNull(deferred.await())
        assertEquals(2, event.sessionId)
        assertEquals(STATUS_SUCCESS, event.status)
        assertEquals("mine", event.message)
    }

    @Test
    fun `result published before await subscribes is not dropped`() = runTest {
        val event = checkNotNull(bus.submitAndAwait(7, 60_000L) {
            bus.publish(sessionId = 7, status = STATUS_SUCCESS, message = null)
            bus.publish(sessionId = 7, status = STATUS_FAILURE, message = "duplicate")
        })
        assertEquals(7, event.sessionId)
        assertEquals(STATUS_SUCCESS, event.status)
    }

    @Test
    fun `await gives up after the timeout when no result ever arrives`() = runTest {
        // A lost broadcast must not suspend forever: the caller holds the check-in mutex while it waits.
        assertNull(bus.submitAndAwait(9, 10 * 60_000L) {})
        // A late result for the abandoned session must not throw.
        bus.publish(sessionId = 9, status = STATUS_FAILURE, message = "late")
    }

    @Test
    fun `a late result for a timed-out session is not handed to the next wait on the same id`() = runTest {
        assertNull(bus.submitAndAwait(-3, 1_000L) {})
        bus.publish(-3, STATUS_FAILURE, "late")
        bus.publish(-3, STATUS_FAILURE, "later")
        assertEquals(0, bus.pendingCount)
        val next = async(start = CoroutineStart.UNDISPATCHED) { bus.submitAndAwait(-3, 60_000L) {} }
        bus.publish(-3, STATUS_SUCCESS, "fresh")
        assertEquals("fresh", next.await()?.message)
    }

    @Test
    fun `a fast result on a reused id is kept even before the wait starts`() = runTest {
        assertNull(bus.submitAndAwait(-4, 1_000L) {})
        val event = bus.submitAndAwait(-4, 60_000L) { bus.publish(-4, STATUS_SUCCESS, "fast") }
        assertEquals("fast", event?.message)
    }

    @Test
    fun `cancellation releases the slot even when no broadcast ever arrives`() = runTest {
        val wait = async(start = CoroutineStart.UNDISPATCHED) { bus.submitAndAwait(2, 60_000L) {} }
        assertEquals(1, bus.pendingCount)
        wait.cancelAndJoin()
        assertEquals(0, bus.pendingCount)
        repeat(1_000) { bus.publish(it, STATUS_FAILURE, "unsolicited") }
        assertEquals(0, bus.pendingCount)
    }

    @Test
    fun `submission error releases the slot and propagates the error`() = runTest {
        val failure = runCatching { bus.submitAndAwait(4, 60_000L) { error("platform") } }
        assertEquals("platform", failure.exceptionOrNull()?.message)
        assertEquals(0, bus.pendingCount)
    }

    @Test
    fun `await with a timeout returns a result that arrives in time`() = runTest {
        val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.submitAndAwait(5, 60_000L) {} }
        bus.publish(sessionId = 5, status = STATUS_SUCCESS, message = null)
        assertEquals(STATUS_SUCCESS, deferred.await()?.status)
    }
}
