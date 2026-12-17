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
import android.annotation.SuppressLint
import android.os.Process
import android.os.UserManager
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.ReleasablePolicy
import com.mdmesh.policy.TogglePolicy
import com.mdmesh.policy.UserRestrictions
import com.mdmesh.policy.OwnerUser
import com.mdmesh.policy.wifi.DpmHandle

/** Controls the Android 17 QPR2 app-install source restriction through the Device Owner admin policy. */
class AppInstallSourcePolicy internal constructor(
    private val access: Access,
) : TogglePolicy, ReleasablePolicy {
    override val capabilityKey: String = CAPABILITY_KEY

    override fun isSupported() = access.isDeviceOwnerInOwnerUser() && access.supportsRestriction()

    /** enabled=true allows external sources; false requests both install-source restrictions. */
    override fun setEnabled(enabled: Boolean): PolicyOutcome {
        val failures = mutableListOf<String>()
        val unconfirmed = mutableListOf<String>()
        for (key in RESTRICTIONS) {
            runCatching {
                access.setBlocked(key, !enabled)
                if (access.isBlockedForCurrentUser(key) != !enabled) unconfirmed.add(key)
            }.onFailure { failures.add("$key: ${it.message ?: it.javaClass.simpleName}") }
        }
        return when {
            failures.isNotEmpty() -> PolicyOutcome.Failed(failures.joinToString("; "))
            unconfirmed.isNotEmpty() -> PolicyOutcome.Deferred(
                "Android did not confirm the app-install restriction for this user: ${unconfirmed.joinToString()}",
            )
            else -> PolicyOutcome.Applied
        }
    }

    override fun release(): PolicyOutcome = setEnabled(true)

    interface Access {
        fun isDeviceOwnerInOwnerUser(): Boolean
        fun supportsRestriction(): Boolean
        fun setBlocked(key: String, blocked: Boolean)
        fun isBlockedForCurrentUser(key: String): Boolean
    }

    companion object {
        const val CAPABILITY_KEY = "appInstallSources"
        const val MIN_ANDROID_MAJOR = 37
        const val MIN_MINOR_SDK = 2
        internal val RESTRICTIONS = listOf(
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserRestrictions.DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES,
        )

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

        // SDK_INT_FULL is the documented input here; lint misclassifies the full SDK value as an SDK level constant.
        @SuppressLint("WrongConstant")
        override fun supportsRestriction(): Boolean = supported(
            Build.VERSION.SDK_INT,
            if (Build.VERSION.SDK_INT >= MIN_ANDROID_MAJOR) {
                Build.getMinorSdkVersion(Build.VERSION.SDK_INT_FULL)
            } else {
                0
            },
        )

        override fun setBlocked(key: String, blocked: Boolean) = handle.writes.restriction(key, blocked)

        override fun isBlockedForCurrentUser(key: String): Boolean = handle.users.userRestrictions.getBoolean(key)
    }
}
