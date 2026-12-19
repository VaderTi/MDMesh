/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.command

import android.Manifest.permission.CAMERA
import android.Manifest.permission.INTERNET
import android.Manifest.permission.RECORD_AUDIO
import android.app.admin.DevicePolicyManager
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PermissionInfo
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.command.handlers.AppPermissionsHandler
import com.mdmesh.core.config.ConfigApplier
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.core.testing.fixedToggles
import com.mdmesh.core.testing.noKiosk
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.DeviceOwnerAppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigOutcome
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDevicePolicyManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RuntimePermissionPolicyTest.PolicyManager::class])
class RuntimePermissionPolicyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val policy: PolicyManager = Shadow.extract(dpm)
    private val admin = ComponentName(context, "Admin")
    private val handle = DpmHandle(dpm, admin, context.getSystemService(UserManager::class.java))
    private val writer = DeviceOwnerAppRuntimePermissions(context, handle)
    private val pkg = "org.example"
    private val future = "android.permission.FUTURE_PERMISSION"

    @Suppress("DEPRECATION")
    @Before fun install() {
        val pm = shadowOf(context.packageManager)
        pm.addPermissionInfo(PermissionInfo().apply {
            name = CAMERA
            protectionLevel = PermissionInfo.PROTECTION_DANGEROUS
        })
        pm.addPermissionInfo(PermissionInfo().apply {
            name = INTERNET
            protectionLevel = PermissionInfo.PROTECTION_NORMAL
        })
        pm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                flags = ApplicationInfo.FLAG_INSTALLED
            }
            requestedPermissions = arrayOf(CAMERA, INTERNET, future)
        })
    }

    @Test fun `only requested runtime permissions of another app can be managed`() {
        assertEquals(AppPermissionOutcome.Unsupported, writer.set(pkg, CAMERA, "grant"))
        policy.setDeviceOwner(admin)
        assertEquals(AppPermissionOutcome.Unsupported, writer.set(context.packageName, CAMERA, "deny"))
        assertTrue(writer.set(pkg, INTERNET, "grant") is AppPermissionOutcome.Failed)
        assertEquals(AppPermissionOutcome.NotRequested, writer.set(pkg, RECORD_AUDIO, "grant"))
        assertEquals(AppPermissionOutcome.NotInstalled, writer.set("org.missing", CAMERA, "grant"))
        assertEquals(AppPermissionOutcome.Applied, writer.release(context.packageName, CAMERA))
        assertTrue(policy.writes.isEmpty())
    }

    @Test fun `legacy self rules and permissions unknown on this API cannot block application or release`() = runTest {
        policy.setDeviceOwner(admin)
        policy.readable = false
        val store = InMemoryConfigStateStore()
        val applier = ConfigApplier(fixedToggles(), noKiosk(), {}, store, appPermissions = writer)
        val rules = listOf(
            ConfigAppPermissions(context.packageName, mapOf(CAMERA to "grant")),
            ConfigAppPermissions(pkg, mapOf(future to "grant")),
        )
        val applied = applier.apply(ConfigApplyPayload("old", appPermissions = rules))
        assertEquals(ConfigOutcome.UNSUPPORTED, applied.outcomes["appPermissions.${context.packageName}.$CAMERA"])
        assertEquals(ConfigOutcome.UNSUPPORTED, applied.outcomes["appPermissions.$pkg.$future"])
        assertEquals("old", store.revision())
        val released = applier.apply(ConfigApplyPayload("new", appPermissions = emptyList()))
        assertTrue(ConfigApplier.succeeded(released))
        assertTrue(store.activeAppPermissions.isEmpty())
        assertTrue(store.unreleased.isEmpty())
        assertTrue(policy.writes.isEmpty())
    }

    @Test fun `hidden installed apps still need a confirmed release`() {
        policy.setDeviceOwner(admin)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, CAMERA, "deny"))
        assertTrue(dpm.setApplicationHidden(admin, pkg, true))
        policy.ignoreWrites = true
        assertTrue(writer.release(pkg, CAMERA) is AppPermissionOutcome.Failed)
        policy.ignoreWrites = false
        assertEquals(AppPermissionOutcome.Applied, writer.release(pkg, CAMERA))
        assertEquals(listOf(PERMISSION_GRANT_STATE_DENIED, PERMISSION_GRANT_STATE_DEFAULT,
            PERMISSION_GRANT_STATE_DEFAULT), policy.writes)
    }

    @Test fun `a refused write, an unconfirmed change and a failed read are reported separately`() {
        policy.setDeviceOwner(admin)
        policy.rejectWrites = true
        assertEquals(AppPermissionOutcome.Failed("Android rejected the permission change"),
            writer.set(pkg, CAMERA, "grant"))
        policy.rejectWrites = false
        policy.ignoreWrites = true
        assertEquals(AppPermissionOutcome.Failed("Android did not confirm this policy"),
            writer.set(pkg, CAMERA, "grant"))
        policy.readable = false
        assertEquals(AppPermissionOutcome.Failed("policy unreadable"), writer.release(pkg, CAMERA))
    }

    @Test fun `a scan works while one-off writes respect delivered and pending release rules`() = runTest {
        policy.setDeviceOwner(admin)
        val store = InMemoryConfigStateStore()
        val handler = AppPermissionsHandler(context, handle, writer, PermissionGrantLock(), store)
        val scan = CommandEnvelope(commandId = "1", issuedAt = "", type = handler.type)
        fun grant(target: String) = scan.copy(payload = buildJsonObject {
            put("pkg", target)
            put("permission", CAMERA)
            put("state", "grant")
        })
        val change = grant(pkg)
        assertEquals(CommandStatus.FAILED, handler.handle(grant(context.packageName)).status)
        val rules = listOf(ConfigAppPermissions(pkg, mapOf(CAMERA to "deny")))
        store.delivered = ConfigApplyPayload("1", appPermissions = rules)
        assertEquals(CommandStatus.DONE, handler.handle(scan).status)
        assertEquals(CommandStatus.FAILED, handler.handle(change).status)
        store.activeAppPermissions = rules
        store.delivered = ConfigApplyPayload("2", appPermissions = emptyList())
        assertEquals(CommandStatus.FAILED, handler.handle(change).status)
        assertTrue(policy.writes.isEmpty())
        store.activeAppPermissions = emptyList()
        assertEquals(CommandStatus.DONE, handler.handle(change).status)
    }

    /** Simulates platform refusal and silent no-ops for one permission independently of the grant flag. */
    @Implements(DevicePolicyManager::class)
    class PolicyManager : ShadowDevicePolicyManager() {
        val writes = mutableListOf<Int>()
        var rejectWrites = false
        var ignoreWrites = false
        var readable = true
        private var current = PERMISSION_GRANT_STATE_DEFAULT

        @Implementation
        override fun setPermissionGrantState(admin: ComponentName, pkg: String, name: String, state: Int): Boolean {
            writes += state
            if (!ignoreWrites && !rejectWrites) current = state
            return !rejectWrites
        }

        @Implementation
        override fun getPermissionGrantState(admin: ComponentName, pkg: String, name: String): Int {
            check(readable) { "policy unreadable" }
            return current
        }
    }
}
