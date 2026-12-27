package com.mdmesh.agent.vpn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WireGuardRecoveryTest {
    @Test fun `a failed policy write retries without restarting a healthy tunnel`() = runTest {
        var starts = 0
        var writes = 0
        lateinit var recovery: WireGuardRecovery
        recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            try {
                val restored = recovery.restoreIfNeeded("office", starts > 0, start = { starts++ }) {
                    if (++writes == 1) throw VpnFailure("storage_unavailable")
                }
                if (restored) RestoreResult.Restored("office") else RestoreResult.Idle
            } catch (e: VpnFailure) {
                RestoreResult.Retry("office", e.code)
            }
        }
        recovery.request()
        advanceTimeBy(2_000)
        assertEquals("storage_unavailable", recovery.snapshot("office")?.lastError)
        advanceUntilIdle()
        assertEquals(null, recovery.snapshot("office")?.lastError)
        recovery.request()
        advanceUntilIdle()
        assertEquals(1, starts)
        assertEquals(2, writes)
    }

    @Test fun `a second DOWN inside cooldown is retried once without any more callbacks`() = runTest {
        val attempts = mutableListOf<Long>()
        val recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            attempts += testScheduler.currentTime
            RestoreResult.Restored("a")
        }
        recovery.request()
        advanceTimeBy(4_000)
        repeat(10) { recovery.request() }
        advanceUntilIdle()
        assertEquals(listOf(1_000L, 16_000L), attempts)
    }

    @Test fun `DOWN during recovery is not lost and an already UP check stops the worker`() = runTest {
        val attempts = mutableListOf<Long>()
        lateinit var recovery: WireGuardRecovery
        recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            attempts += testScheduler.currentTime
            if (attempts.size == 1) {
                recovery.request()
                RestoreResult.Restored("a")
            } else RestoreResult.Idle
        }
        recovery.request()
        advanceUntilIdle()
        assertEquals(listOf(1_000L, 16_000L), attempts)
    }

    @Test fun `errors back off autonomously up to five minutes even during status polling`() = runTest {
        val attempts = mutableListOf<Long>()
        val recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            attempts += testScheduler.currentTime
            if (attempts.size < 7) RestoreResult.Retry("a", "vpn_unavailable") else RestoreResult.Restored("a")
        }
        recovery.request()
        repeat(100) {
            advanceTimeBy(2_500)
            recovery.request()
        }
        advanceUntilIdle()
        assertEquals(listOf(1_000L, 16_000L, 46_000L, 106_000L, 226_000L, 526_000L, 826_000L), attempts)
    }

    @Test fun `manual disconnect cancels pending retry and clears cooldown for a later connection`() = runTest {
        val attempts = mutableListOf<Long>()
        val recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            attempts += testScheduler.currentTime
            if (attempts.size == 1) RestoreResult.Retry("a", "vpn_unavailable") else RestoreResult.Idle
        }
        recovery.request()
        advanceTimeBy(2_000)
        recovery.cancel()
        advanceTimeBy(2_000)
        recovery.request()
        advanceUntilIdle()
        assertEquals(listOf(1_000L, 5_000L), attempts)
    }

    @Test fun `a newly confirmed tunnel gets its own check during the previous backoff`() = runTest {
        val attempts = mutableListOf<Long>()
        val recovery = WireGuardRecovery(this, { testScheduler.currentTime }) {
            attempts += testScheduler.currentTime
            if (attempts.size == 1) RestoreResult.Retry("a", "vpn_unavailable") else RestoreResult.Restored("b")
        }
        recovery.request()
        advanceTimeBy(2_000)
        recovery.activated()
        advanceUntilIdle()
        assertEquals(listOf(1_000L, 3_000L), attempts)
        assertEquals(null, recovery.snapshot("a"))
        assertEquals(1, recovery.snapshot("b")?.attempts)
    }

    @Test fun `diagnostics follow the active profile and clear on disconnect`() = runTest {
        var changes = 0
        var fail = false
        val recovery = WireGuardRecovery(this, { testScheduler.currentTime }, onChange = { changes++ }) {
            if (fail) RestoreResult.Retry("a", "endpoint_dns_unavailable") else RestoreResult.Restored("a")
        }
        recovery.request()
        advanceUntilIdle()
        val success = requireNotNull(recovery.snapshot("a")?.lastSuccessMs)
        fail = true
        recovery.request()
        advanceTimeBy(15_001)
        assertEquals(RecoveryStats(2, success, "endpoint_dns_unavailable", 31_000L), recovery.snapshot("a"))
        assertEquals(null, recovery.snapshot("b"))
        assertEquals(2, changes)
        fail = false
        advanceUntilIdle()
        val recovered = requireNotNull(recovery.snapshot("a"))
        assertEquals(3, recovered.attempts)
        assertEquals(null, recovered.lastError)
        assertEquals(null, recovered.nextAttemptElapsedMs)
        recovery.cancel()
        assertEquals(null, recovery.snapshot("a"))
        assertEquals(4, changes)
    }

    @Test fun `only controlled error codes reach recovery logs and status`() {
        assertEquals("vpn_unavailable", restoreFailureCode(IllegalArgumentException("private config")))
        assertEquals("endpoint_dns_unavailable", restoreFailureCode(VpnFailure("endpoint_dns_unavailable")))
    }
}
