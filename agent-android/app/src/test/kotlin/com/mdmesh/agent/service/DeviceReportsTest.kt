package com.mdmesh.agent.service

import android.content.Intent
import com.mdmesh.core.sync.CheckInCoordinator.Trigger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeviceReportsTest {
    @Test fun startupAndDuplicateCallbacksDoNotSync() = runTest {
        var enabled = false
        var network: Long? = 1L
        val sent = mutableListOf<Trigger>()
        val reports = DeviceReports(this, { enabled }, { network }) { sent += it }
        reports.receive(Intent.ACTION_BATTERY_LOW, false)
        network = 2L
        reports.networkChanged()
        enabled = true
        reports.networkChanged()
        reports.receive(Intent.ACTION_BATTERY_LOW, true)
        reports.receive(Intent.ACTION_SCREEN_ON, false)
        network = null
        reports.networkChanged()
        testScheduler.advanceUntilIdle()
        assertTrue(sent.isEmpty())
    }

    @Test fun groupedNetworkAndPowerChangesAreBounded() = runTest {
        var network = 1L
        val sent = mutableListOf<Pair<Long, Trigger>>()
        val reports = DeviceReports(this, { true }, { network }) { sent += testScheduler.currentTime to it }
        reports.receive(Intent.ACTION_POWER_CONNECTED, false)
        network = 2L
        reports.networkChanged()
        reports.receive(Intent.ACTION_BATTERY_LOW, false)
        testScheduler.advanceTimeBy(2_001L)
        repeat(30) {
            reports.networkChanged()
            reports.receive(Intent.ACTION_POWER_DISCONNECTED, false)
        }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(2_000L to Trigger.NETWORK, 32_000L to Trigger.POWER), sent)
    }
}
