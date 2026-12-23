package com.mdmesh.core.telemetry

import com.mdmesh.proto.AndroidUsersSnapshot
import com.mdmesh.proto.DynamicState
import com.mdmesh.proto.HardwareInfo
import com.mdmesh.proto.IdentityInfo
import com.mdmesh.proto.SecurityPosture
import com.mdmesh.proto.TelemetrySnapshot
import com.mdmesh.proto.WireGuardTunnelStatus
import com.mdmesh.core.users.UserAppReports
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Composes the census from per-category producers. [dynamic] always succeeds; the others are
 * wrapped in runCatching so a missing permission / failure contributes null (graceful degradation).
 * Producers are lambdas so this is unit-testable without Android.
 */
@Suppress("LongParameterList") // One producer per census section.
class TelemetryAssembler(
    private val hardware: () -> HardwareInfo,
    private val identity: () -> IdentityInfo,
    private val dynamic: () -> DynamicState,
    private val security: () -> SecurityPosture,
    private val androidUsers: () -> AndroidUsersSnapshot? = { null },
    private val userApps: UserAppReports? = null,
    private val locationDelivered: () -> Unit = {},
    private val wireGuard: suspend () -> List<WireGuardTunnelStatus>? = { null },
) : TelemetrySource {
    // A GPS fix can take seconds: collect off the caller's thread (the check-in service calls from Main).
    override suspend fun snapshot(): TelemetrySnapshot = withContext(Dispatchers.IO) {
        TelemetrySnapshot(
            dynamic = dynamic(),
            hardware = runCatching { hardware() }.getOrNull(),
            identity = runCatching { identity() }.getOrNull(),
            security = runCatching { security() }.getOrNull(),
            androidUsers = runCatching { androidUsers() }.getOrNull()?.let { users ->
                userApps?.collect(users) ?: users
            },
            wireGuard = wireGuard(),
        )
    }

    override fun delivered(snapshot: TelemetrySnapshot) {
        if (snapshot.dynamic.location != null) locationDelivered()
        snapshot.androidUsers?.let { userApps?.delivered(it) }
    }
}
