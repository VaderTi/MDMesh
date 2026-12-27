package com.mdmesh.core.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.TimeUnit

class AgentPerformanceTest {
    @Test fun `nearest rank P95 and average only cover the latest 128 successes`() {
        val metrics = AgentPerformance { 0L }
        assertNull(metrics.snapshot().p95Ms)
        (1L..20L).forEach(metrics::success)
        assertEquals(19L, metrics.snapshot().p95Ms)
        (21L..148L).forEach(metrics::success)
        val snapshot = metrics.snapshot()
        assertEquals(128, snapshot.samples)
        assertEquals(148, snapshot.successes)
        assertEquals(148L, snapshot.lastMs)
        assertEquals(84L, snapshot.averageMs)
        assertEquals(142L, snapshot.p95Ms)
    }

    @Test fun `rolling counters expire without new activity and re-enrollment clears all samples`() {
        var now = 0L
        val metrics = AgentPerformance { now }
        metrics.success(17)
        metrics.count(AgentPerformance.Counter.VPN_RESTORE)
        metrics.record(AgentPerformance.Phase.LOCATION, 12)
        metrics.record(AgentPerformance.Phase.VPN, 7)
        now += TimeUnit.MINUTES.toMillis(1)
        metrics.failure(IllegalStateException("never display this"))
        assertEquals(1, metrics.snapshot().vpnRestores)
        now = TimeUnit.DAYS.toMillis(1)
        val stats = metrics.snapshot()
        assertEquals(0, stats.successes)
        assertEquals(0, stats.vpnRestores)
        assertEquals(1, stats.failures)
        assertEquals(12L, stats.locationMs)
        assertEquals(7L, stats.vpnMs)
        assertEquals("IllegalStateException", stats.lastError)
        val report = metrics.report()
        assertEquals(1, report.failures)
        assertEquals(17L, report.lastMs)
        assertEquals(12L, report.locationMs)
        assertEquals(7L, report.vpnMs)
        assertEquals(0, report.successes)
        metrics.reset()
        assertEquals(PerformanceSnapshot(), metrics.snapshot())
    }
}
