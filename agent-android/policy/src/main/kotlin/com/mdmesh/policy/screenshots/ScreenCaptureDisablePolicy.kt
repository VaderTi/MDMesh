package com.mdmesh.policy.screenshots

import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.wifi.DpmHandle

/**
 * Screenshot strategy for API 21+ (Device-Owner
 * [android.app.admin.DevicePolicyManager.setScreenCaptureDisabled]).
 */
internal class ScreenCaptureDisablePolicy(
    private val handle: DpmHandle,
) : ScreenshotsPolicy {

    override val capabilityKey: String = ScreenshotsPolicy.CAPABILITY_KEY

    override fun isSupported(): Boolean = handle.dpm.isDeviceOwnerApp(handle.admin.packageName)

    override fun setEnabled(enabled: Boolean): PolicyOutcome = runCatching {
        // DPM takes "disabled"; feature ON (enabled=true) => capture not disabled.
        handle.writes.screenCaptureDisabled(!enabled)
        PolicyOutcome.Applied
    }.getOrElse { PolicyOutcome.Failed(it.message ?: "screenshots setEnabled failed") }
}
