package com.mdmesh.core.telemetry

import com.mdmesh.proto.TelemetrySnapshot

/** Builds the device census snapshot from the available collectors. Null only if even the
 *  always-available dynamic state can't be built (it always can). */
fun interface TelemetrySource {
    suspend fun snapshot(): TelemetrySnapshot?

    /** Throttle large inventories only once a successful check-in has carried them. */
    fun delivered(snapshot: TelemetrySnapshot) = Unit
}
