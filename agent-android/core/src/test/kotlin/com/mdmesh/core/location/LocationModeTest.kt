package com.mdmesh.core.location

import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationModeTest {
    @Test fun `interval defers only until the time since the last delivery has elapsed`() {
        val vector = protoVector("location-reporting-interval.json")
        val config = ProtocolJson.json.decodeFromJsonElement<ConfigApplyPayload>(vector)
        val interval = requireNotNull(config.location).intervalMinutes
        val delivered = 1_000L
        assertEquals(30, interval)
        assertTrue(LocationModeStore.reportDeferred(interval, delivered, delivered + 30 * 60_000L - 1))
        assertFalse(LocationModeStore.reportDeferred(interval, delivered, delivered + 30 * 60_000L))
        assertFalse(LocationModeStore.reportDeferred(interval, delivered, delivered - 1))
        assertFalse(LocationModeStore.reportDeferred(interval, 0, delivered))
        assertFalse(LocationModeStore.reportDeferred(0, delivered, delivered))
    }

    @Test fun `off is kept, unknown values fall back to passive`() {
        assertEquals(DeviceAction.LOCATION_OFF, LocationModeStore.normalize("off"))
        assertEquals(DeviceAction.LOCATION_ACTIVE, LocationModeStore.normalize("active"))
        assertEquals(DeviceAction.LOCATION_PASSIVE, LocationModeStore.normalize("passive"))
        assertEquals(DeviceAction.LOCATION_PASSIVE, LocationModeStore.normalize("somethingNew"))
        assertEquals(DeviceAction.LOCATION_PASSIVE, LocationModeStore.normalize(null))
    }

    @Test fun `off reads no location at all, passive reads last-known, active asks for a fresh fix`() {
        assertEquals(LocationCollector.Plan.NONE, LocationCollector.plan(DeviceAction.LOCATION_OFF))
        assertEquals(LocationCollector.Plan.LAST_KNOWN, LocationCollector.plan(DeviceAction.LOCATION_PASSIVE))
        assertEquals(LocationCollector.Plan.FRESH_FIX, LocationCollector.plan(DeviceAction.LOCATION_ACTIVE))
    }
}
