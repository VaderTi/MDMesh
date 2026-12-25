package com.mdmesh.core.telemetry

import com.mdmesh.proto.DynamicState
import com.mdmesh.proto.SecurityPosture
import com.mdmesh.proto.WireGuardTunnelStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryAssemblerTest {
    private fun dyn() = DynamicState(
        batteryPct = 50, batteryHealth = "good", batteryTempC = 25.0, batteryVoltageMv = 4000,
        chargingSource = "none", freeStorageBytes = 1, freeRamBytes = 1, networkType = "wifi",
        screenOn = true, locked = false, kioskActive = false, uptimeMs = 1, lastBootAt = 1,
    )

    @Test fun dynamicAlwaysPresent_failingCollectorsOmitted() = runTest {
        val a = TelemetryAssembler(
            hardware = { error("no perm") },
            identity = { error("no perm") },
            dynamic = { dyn() },
            security = { error("boom") },
            androidUsers = { error("unavailable") },
        )
        val snap = a.snapshot()
        assertNotNull(snap)
        assertEquals(50, snap.dynamic.batteryPct)
        assertNull(snap.hardware)
        assertNull(snap.identity)
        assertNull(snap.security)
        assertNull(snap.androidUsers)
    }

    @Test fun includesSecurityWhenAvailable() = runTest {
        val sec = SecurityPosture(true, true, false, false, false, 10, true)
        val a = TelemetryAssembler({ error("x") }, { error("x") }, { dyn() }, { sec })
        assertEquals(sec, a.snapshot().security)
    }

    @Test fun networkChangeDefersFreshLocationAndStillReportsWireGuard() = runTest {
        val tunnel = WireGuardTunnelStatus("test", "Office", "up", locked = false, wantedUp = true)
        val requests = mutableListOf<Boolean>()
        val source = TelemetryAssembler(
            hardware = { error("no hardware") },
            identity = { error("no identity") },
            dynamic = { defer -> dyn().copy(locationDeferred = defer) },
            security = { error("no security") },
            wireGuard = { afterNetworkChange ->
                requests += afterNetworkChange
                listOf(tunnel)
            },
        )
        val quick = source.snapshotAfterNetworkChange()
        assertTrue(quick.dynamic.locationDeferred)
        assertEquals(tunnel, quick.wireGuard?.single())
        assertEquals(false, source.snapshot().dynamic.locationDeferred)
        assertEquals(listOf(true, false), requests)
    }
}
