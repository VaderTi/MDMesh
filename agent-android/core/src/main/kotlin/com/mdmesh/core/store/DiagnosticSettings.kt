package com.mdmesh.core.store

import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.DeviceAction

internal val KNOWN_POLICIES = setOf("appInstallSources", "bluetooth", "camera", "factoryReset", "locationServices",
    "modifyAccounts", "safeBoot", "screenshots", "usbStorage", "wifi", "wifiRadio", "wifiRadioKeepOn")
private val REVISION = Regex("[a-f0-9]{64}")

internal fun String.diagnosticRevision(): String? = takeIf(REVISION::matches)
internal fun Boolean.policyValue(): String = if (this) "allowed" else "blocked"

/** Project only values safe to show in a local diagnostics session. */
internal fun ConfigApplyPayload.diagnostic(at: Long?): DiagnosticConfiguration? {
    val safeRevision = revision.diagnosticRevision() ?: return null
    val values = buildMap {
        for ((key, value) in policies) if (key in KNOWN_POLICIES) put(key, value.policyValue())
        put("kiosk", (kiosk != null).modeValue())
        location?.mode?.diagnosticLocation()?.let { put("location", it) }
        connectivity?.managedMode?.diagnosticConnectivity()?.let { put("connectivity", it) }
        appAccess?.let { put("appAccess", it.enabled.modeValue()) }
        appPermissions?.let { put("apps.permissions", it.sumOf { app -> app.permissions.size }.toString()) }
        if (appUninstallPackages.isNotEmpty()) put("appUninstall", appUninstallPackages.size.toString())
    }
    return DiagnosticConfiguration(configurationId, safeRevision, values, at)
}

internal fun String.diagnosticLocation(): String? = when (this) {
    DeviceAction.LOCATION_PASSIVE, DeviceAction.LOCATION_ACTIVE, DeviceAction.LOCATION_OFF -> this
    else -> null
}

internal fun String.diagnosticConnectivity(): String? = when (this) {
    DeviceAction.POWER_ADAPTIVE, DeviceAction.POWER_ALWAYS_ON -> this
    else -> null
}

private fun Boolean.modeValue(): String = if (this) "enabled" else "disabled"
