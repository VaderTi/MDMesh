package com.mdmesh.policy.camera

import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.ReleasablePolicy
import com.mdmesh.policy.wifi.DpmHandle

/**
 * Camera strategy for API 21+ (the minimum at which a Device Owner may call
 * [android.app.admin.DevicePolicyManager.setCameraDisabled]).
 *
 * All raw DPM calls are confined here; the inversion (`enabled` -> `disabled`) is
 * applied exactly once, at the boundary.
 */
internal class CameraDisablePolicy(
    private val handle: DpmHandle,
) : CameraPolicy, ReleasablePolicy {

    override val capabilityKey: String = CameraPolicy.CAPABILITY_KEY

    override fun isSupported(): Boolean = handle.dpm.isDeviceOwnerApp(handle.admin.packageName)

    override fun setEnabled(enabled: Boolean): PolicyOutcome = runCatching {
        // DPM takes "disabled"; feature ON (enabled=true) => not disabled.
        handle.writes.cameraDisabled(!enabled)
        PolicyOutcome.Applied
    }.getOrElse { PolicyOutcome.Failed(it.message ?: "camera setEnabled failed") }

    override fun release(): PolicyOutcome = setEnabled(true)
}
