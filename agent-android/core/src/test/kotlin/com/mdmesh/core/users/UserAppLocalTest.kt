/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Process
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.config.ConfigApplier
import com.mdmesh.core.install.InstallIntegrityPolicy
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.install.InstallResultBus
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.core.testing.noKiosk
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.ConfigAppAccess
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.DeviceAction
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserAppLocalTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val users = context.getSystemService(UserManager::class.java)
    private val handle = DpmHandle(
        context.getSystemService(DevicePolicyManager::class.java), ComponentName(context, "TestAdmin"), users,
    )
    private val kiosk = noKiosk()
    private val store = InMemoryConfigStateStore()
    private val local = UserAppLocal(
        context, handle, InstallManager(context, InstallResultBus(), OkHttpClient(), InstallIntegrityPolicy()),
        store, kiosk, ConfigApplier({ error("unexpected policy change") }, kiosk, store, emptyList()),
        dagger.Lazy { error("Package operations must not access the permission engine") },
    )
    private val target = UserAppRequest(0L, "org.example.notes", 42, sourceSerialNumber = 12L,
        signerSha256 = "b".repeat(64))

    private suspend fun rejection(
        type: String = DeviceAction.USER_INSTALL_EXISTING,
        request: UserAppRequest = target,
    ): String {
        val command = CommandEnvelope(
            commandId = "1", issuedAt = Instant.now().toString(), type = type, ttlSeconds = 900,
        )
        val result = local.perform(command, request, emptyList()) { error("must stop before mutation") }
        assertEquals(CommandStatus.FAILED, result.status)
        return checkNotNull(result.detail)
    }

    private fun installed(flags: Int = 0) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = target.packageName
            firstInstallTime = 5000L
            longVersionCode = target.versionCode
            applicationInfo = ApplicationInfo().apply {
                packageName = target.packageName
                this.flags = flags or ApplicationInfo.FLAG_INSTALLED
            }
        })
    }

    @Test fun `protected and updated system packages cannot be managed`() = runTest {
        assertEquals("Protected package", rejection(request = target.copy(packageName = context.packageName)))
        installed(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
        assertEquals("Protected package", rejection(DeviceAction.USER_UNINSTALL))
    }

    @Test fun `replaced installation and downgrades stop before invoking Android`() = runTest {
        installed()
        assertTrue(rejection(DeviceAction.USER_UNINSTALL, target.copy(firstInstallTime = 1L)).contains("changed"))
        assertTrue(rejection().contains("changed"))
        assertEquals("Downgrade blocked", rejection(DeviceAction.USER_INSTALL, target.copy(versionCode = 41)))
    }

    @Suppress("DEPRECATION") // Simulate restrictions imposed outside this agent, without acting as an admin.
    @Test fun `both forms of install respect local configuration and user restrictions`() = runTest {
        store.delivered = ConfigApplyPayload(appUninstallPackages = listOf(target.packageName))
        assertTrue(rejection().contains("policy"))
        store.delivered = ConfigApplyPayload(appAccess = ConfigAppAccess(true, listOf("other.package")))
        assertTrue(rejection(DeviceAction.USER_INSTALL).contains("policy"))
        store.delivered = null
        shadowOf(users).setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_INSTALL_APPS, true)
        assertTrue(rejection().contains("Android policy"))
        assertTrue(rejection(DeviceAction.USER_INSTALL).contains("Android policy"))
        shadowOf(users).setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_UNINSTALL_APPS, true)
        assertTrue(rejection(DeviceAction.USER_UNINSTALL).contains("Android policy"))
    }
}
