package com.mdmesh.core.state

import com.mdmesh.proto.AgentDeviceStateDto
import com.mdmesh.proto.ProtocolJson
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceStateCollectorTest {
    @Test fun mapsBatteryPercentFromLevelAndScale() {
        // 50 of 200 scale -> 25%
        assertEquals(25, DeviceStateCollector.batteryPercent(level = 50, scale = 200))
    }

    @Test fun unknownScaleYieldsMinusOne() {
        assertEquals(-1, DeviceStateCollector.batteryPercent(level = 50, scale = 0))
    }

    @Test fun unknownLevelYieldsMinusOne() {
        assertEquals(-1, DeviceStateCollector.batteryPercent(level = -1, scale = 100))
    }

    @Test fun locationFieldsAreOptionalForOlderAgentSnapshots() {
        val dto = AgentDeviceStateDto(1, false, false, false, "14", 0L)
        val decoded = ProtocolJson.json.decodeFromString(AgentDeviceStateDto.serializer(),
            ProtocolJson.json.encodeToString(AgentDeviceStateDto.serializer(), dto))
        assertEquals(null, decoded.locationServicesEnabled)
        assertEquals(null, decoded.locationReportingMode)
    }
}
