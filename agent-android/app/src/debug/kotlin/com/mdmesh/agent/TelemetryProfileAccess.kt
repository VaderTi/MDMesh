package com.mdmesh.agent

import com.mdmesh.core.state.DeviceStateSource
import com.mdmesh.core.store.AgentPerformance
import com.mdmesh.core.telemetry.TelemetrySource
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Instrumentation uses the real collectors without invoking the check-in API. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TelemetryProfileAccess {
    fun performance(): AgentPerformance
    fun state(): DeviceStateSource
    fun telemetry(): TelemetrySource
}
