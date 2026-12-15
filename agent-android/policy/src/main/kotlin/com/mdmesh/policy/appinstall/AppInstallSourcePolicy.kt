/*
 * Copyright (C) 2026 the MDMesh contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mdmesh.policy.appinstall

import android.os.Build
import android.os.Process
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.ReleasablePolicy
import com.mdmesh.policy.TogglePolicy
import com.mdmesh.policy.UserRestrictions
import com.mdmesh.policy.OwnerUser
import com.mdmesh.policy.wifi.DpmHandle

/** Controls the Android 17 QPR2 restriction globally; it blocks stores and sideloading, not MDMesh's own trust. */
class AppInstallSourcePolicy internal constructor(
    private val access: Access,
) : TogglePolicy, ReleasablePolicy {
    override val capabilityKey: String = CAPABILITY_KEY

    override fun isSupported() = access.isDeviceOwnerInOwnerUser() && access.supportsRestriction()

    /** enabled=true allows external sources; false blocks them globally. */
    override fun setEnabled(enabled: Boolean): PolicyOutcome = runCatching {
        access.setBlocked(!enabled)
        when {
            access.isBlockedGlobally() == !enabled -> PolicyOutcome.Applied
            else -> PolicyOutcome.Deferred("Android did not confirm the global app-install restriction")
        }
    }.getOrElse { PolicyOutcome.Failed(it.message ?: "appInstallSources policy failed") }

    override fun release(): PolicyOutcome = setEnabled(true)

    interface Access {
        fun isDeviceOwnerInOwnerUser(): Boolean
        fun supportsRestriction(): Boolean
        fun setBlocked(blocked: Boolean)
        fun isBlockedGlobally(): Boolean
    }

    companion object {
        const val CAPABILITY_KEY = "appInstallSources"
        const val MIN_ANDROID_MAJOR = 37
        const val MIN_MINOR_SDK = 2

        fun create(handle: DpmHandle): AppInstallSourcePolicy? {
            val access = DpmAccess(handle)
            return AppInstallSourcePolicy(access).takeIf { it.isSupported() }
        }

        fun supported(sdkInt: Int, minorSdkVersion: Int) =
            sdkInt > MIN_ANDROID_MAJOR || (sdkInt == MIN_ANDROID_MAJOR && minorSdkVersion >= MIN_MINOR_SDK)
    }

    private class DpmAccess(private val handle: DpmHandle) : Access {
        override fun isDeviceOwnerInOwnerUser(): Boolean =
            OwnerUser.isCurrent(Process.myUid()) && handle.dpm.isDeviceOwnerApp(handle.admin.packageName)

        override fun supportsRestriction(): Boolean = supported(
            Build.VERSION.SDK_INT,
            if (Build.VERSION.SDK_INT >= MIN_ANDROID_MAJOR) {
                Build.getMinorSdkVersion(Build.VERSION.SDK_INT_FULL)
            } else {
                0
            },
        )

        override fun setBlocked(blocked: Boolean) {
            val key = UserRestrictions.DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES
            if (blocked) handle.dpm.addUserRestriction(handle.admin, key)
            else handle.dpm.clearUserRestriction(handle.admin, key)
        }

        override fun isBlockedGlobally(): Boolean = handle.dpm.getUserRestrictionsGlobally().getBoolean(
            UserRestrictions.DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES,
        )
    }
}
