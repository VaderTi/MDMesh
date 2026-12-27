package com.mdmesh.proto

import kotlinx.serialization.Serializable

/** Full device census reported on check-in. All sub-objects except [dynamic] are nullable: a
 *  collector that lacks its permission (or fails) contributes null, so the snapshot is always valid. */
@Serializable
data class TelemetrySnapshot(
    val dynamic: DynamicState,
    val hardware: HardwareInfo? = null,
    val identity: IdentityInfo? = null,
    val security: SecurityPosture? = null,
    val androidUsers: AndroidUsersSnapshot? = null,
    val wireGuard: List<WireGuardTunnelStatus>? = null,
    val performance: AgentPerformanceReport? = null,
)

/** Counts are rolling, never deltas. Only numerical aggregates leave the agent. */
@Serializable
data class AgentPerformanceReport(
    val samples: Int,
    val successes: Int,
    val failures: Int,
    val coalesced: Int,
    val reconnects: Int,
    val vpnRestores: Int,
    val lastMs: Long? = null,
    val averageMs: Long? = null,
    val p95Ms: Long? = null,
    val stateMs: Long? = null,
    val telemetryMs: Long? = null,
    val locationMs: Long? = null,
    val vpnMs: Long? = null,
    val httpMs: Long? = null,
)

/** Device Owner's view of Android users. Only complete snapshots replace the last known census. */
@Serializable
data class AndroidUsersSnapshot(
    val complete: Boolean,
    val collectedAt: Long,
    val users: List<AndroidUser>,
)

@Serializable
data class AndroidUser(
    val serialNumber: Long,
    val type: String, // owner | secondary
    val createdName: String? = null,
    val sessionState: String, // foreground | background | stopped | unknown
    val lastActivityAt: Long? = null,
    val canRemove: Boolean,
    /** A complete local scan only. Absence preserves any previous successful scan for this serial. */
    val appInventory: AndroidUserApps? = null,
    /** A recent scan in this session reached the local administrator. Rechecked at execution. */
    val canManageApps: Boolean = false,
)

@Serializable
data class AndroidUserApps(
    val collectedAt: Long,
    val apps: List<AndroidUserApp>,
)

@Serializable
data class AndroidUserApp(
    val pkg: String,
    val label: String,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val signerSha256: String? = null,
    val firstInstallTime: Long? = null,
)

@Serializable
data class HardwareInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val osRelease: String,
    val sdkInt: Int,
    val securityPatch: String?,
    val buildFingerprint: String,
    val abis: List<String>,
    val totalRamBytes: Long,
    val totalStorageBytes: Long,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val densityDpi: Int,
)

/** Sensitive: identity ATTRIBUTES only — the device identity remains the server-issued id. */
@Serializable
data class IdentityInfo(
    val serial: String? = null,
    val imei: List<String> = emptyList(),
    val imsi: List<String> = emptyList(),
    val iccid: List<String> = emptyList(),
    val phoneNumber: List<String> = emptyList(),
)

@Serializable
data class DynamicState(
    val batteryPct: Int,
    val batteryHealth: String,
    val batteryTempC: Double,
    val batteryVoltageMv: Int,
    val chargingSource: String, // none | ac | usb | wireless
    val freeStorageBytes: Long,
    val freeRamBytes: Long,
    val networkType: String, // wifi | cellular | none
    val wifiSsid: String? = null,
    val wifiBssid: String? = null,
    val ipAddress: String? = null,
    val wifiRssi: Int? = null,
    val wifiLinkSpeedMbps: Int? = null,
    val cellularOperator: String? = null,
    val cellularSignalLevel: Int? = null,
    val roaming: Boolean = false,
    val screenOn: Boolean,
    val locked: Boolean,
    val kioskActive: Boolean,
    val foregroundApp: String? = null,
    val uptimeMs: Long,
    val lastBootAt: Long,
    /** Last-known (or freshly-fixed, in active mode) device location; null without permission/fix. */
    val location: LocationDto? = null,
    /** What a configured kiosk that isn't running waits for: `"setupWizard"`, or absent (protocol 1.13). */
    val kioskWaitsFor: String? = null,
    /** The reporting interval has not elapsed. The server may retain the prior fix and its original timestamp. */
    val locationDeferred: Boolean = false,
)

/** A device location fix. [capturedAt] is the fix's own timestamp (epoch millis), not report time. */
@Serializable
data class LocationDto(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float? = null,
    val provider: String? = null,
    val capturedAt: Long,
)

@Serializable
data class SecurityPosture(
    val storageEncrypted: Boolean,
    val deviceSecure: Boolean,
    val adbEnabled: Boolean,
    val devOptionsEnabled: Boolean,
    val unknownSourcesAllowed: Boolean,
    val patchAgeDays: Int?,
    val isDeviceOwner: Boolean,
)
