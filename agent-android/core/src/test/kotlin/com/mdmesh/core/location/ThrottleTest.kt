package com.mdmesh.core.location

import java.util.concurrent.Executors
import java.util.concurrent.Phaser
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThrottleTest {
    private var uptimeMs = 0L
    private val throttle = Throttle(windowMs = 15 * 60_000L) { uptimeMs }

    @Test fun `the first use is allowed, then not again within the window`() {
        assertTrue(throttle.tryUse())
        uptimeMs += 14 * 60_000L
        assertFalse(throttle.tryUse())
        uptimeMs += 60_000L
        assertTrue(throttle.tryUse())
    }

    @Test fun `a refused use doesn't restart the window`() {
        assertTrue(throttle.tryUse())
        uptimeMs += 10 * 60_000L
        assertFalse(throttle.tryUse())
        uptimeMs += 5 * 60_000L
        assertTrue("15 min after the first use, not after the refused one", throttle.tryUse())
    }

    @Test fun `uptime zero counts as a previous use`() {
        assertTrue(throttle.tryUse())
        assertFalse(throttle.tryUse())
    }

    @Test fun `concurrent callers get exactly one permit per window`() {
        val callers = 4
        val windows = 10_000
        val barrier = Phaser(callers)
        // The clock advances only when every caller has finished the previous window.
        val shared = Throttle(windowMs = 1L) { barrier.phase.toLong() }
        val permits = AtomicIntegerArray(windows)
        val pool = Executors.newFixedThreadPool(callers)
        try {
            val workers = List(callers) {
                pool.submit {
                    for (window in 0 until windows) {
                        if (barrier.arriveAndAwaitAdvance() < 0) break
                        if (shared.tryUse()) permits.incrementAndGet(window)
                    }
                }
            }
            workers.forEach { it.get(30, TimeUnit.SECONDS) }
            for (window in 0 until windows) assertEquals("window $window", 1, permits.get(window))
        } finally {
            barrier.forceTermination()
            pool.shutdownNow()
        }
    }
}
