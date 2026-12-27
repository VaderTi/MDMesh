/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.Manifest.permission.CAMERA
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PermissionInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.command.RuntimePermissionPolicyTest.PolicyManager
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.core.testing.noKiosk
import com.mdmesh.policy.DeviceOwnerAppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.PermissionOrigins
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [PolicyManager::class])
class UserAppPermissionsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val admin = ComponentName(context, "TestAdmin")
    private val handle = DpmHandle(context.getSystemService(DevicePolicyManager::class.java), admin,
        context.getSystemService(UserManager::class.java))
    private val policy = Shadow.extract<PolicyManager>(handle.dpm)
    private val config = InMemoryConfigStateStore()
    private val writer = DeviceOwnerAppRuntimePermissions(context, handle)
    private val engine = UserAppPermissions(context, handle, writer, PermissionGrantLock(), noKiosk(), config)
    private val signature = Signature(byteArrayOf(1, 2, 3))
    private val target = UserAppRequest(12, "org.example.notes", 42, firstInstallTime = 5000,
        signerSha256 = LocalUserApps.sha256(signature.toByteArray()))
    private val scan = CommandEnvelope(commandId = "scan", issuedAt = Instant.now().toString(),
        type = DeviceAction.USER_PERMISSIONS_SCAN, ttlSeconds = 900)
    private val set = scan.copy(commandId = "set", type = DeviceAction.USER_PERMISSIONS_SET)

    @Before fun setup() {
        @Suppress("DEPRECATION") // Synthetic permission metadata for the package manager shadow.
        shadowOf(context.packageManager).addPermissionInfo(PermissionInfo().apply {
            name = CAMERA
            protectionLevel = PermissionInfo.PROTECTION_DANGEROUS
        })
        install(target)
    }

    private fun install(request: UserAppRequest, granted: Boolean = false) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = request.packageName
            firstInstallTime = checkNotNull(request.firstInstallTime)
            longVersionCode = request.versionCode
            signingInfo = SigningInfo().also { Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(signature)) }
            requestedPermissions = arrayOf(CAMERA)
            requestedPermissionsFlags = intArrayOf(if (granted) PackageInfo.REQUESTED_PERMISSION_GRANTED else 0)
            applicationInfo = ApplicationInfo().apply {
                packageName = request.packageName
                flags = ApplicationInfo.FLAG_INSTALLED
                uid = 11345
            }
        })
    }

    @Test fun inventoryExcludesSystemAppsAndBoundsWholeApps() = runTest {
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        for (index in 0 until 450) {
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = "org.example.inventory$index"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "org.example.inventory$index"
                    flags = ApplicationInfo.FLAG_INSTALLED
                    nonLocalizedLabel = "L".repeat(160)
                }
            })
        }
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "org.example.system"
            applicationInfo = ApplicationInfo().apply {
                packageName = "org.example.system"
                flags = ApplicationInfo.FLAG_INSTALLED or ApplicationInfo.FLAG_SYSTEM
            }
        })
        val result = engine.perform(scan.copy(type = DeviceAction.USER_PERMISSION_INVENTORY),
            UserAppRequest(12)) { it == 12L }
        assertEquals(result.detail, CommandStatus.DONE, result.status)
        val detail = checkNotNull(result.detail)
        assertTrue(detail.encodeToByteArray().size <= 48 * 1024)
        val report = ProtocolJson.json.parseToJsonElement(detail).jsonObject
        assertEquals("false", report.getValue("complete").jsonPrimitive.content)
        assertTrue(report.getValue("apps").jsonArray.none {
            it.jsonObject.getValue("pkg").jsonPrimitive.content == "org.example.system"
        })
    }
    private suspend fun report(request: UserAppRequest = target, command: CommandEnvelope = scan): JsonObject {
        val result = engine.perform(command, request) { it == request.serialNumber }
        assertEquals(result.detail, CommandStatus.DONE, result.status)
        return ProtocolJson.json.parseToJsonElement(checkNotNull(result.detail)).jsonObject
    }

    private fun JsonObject.row() = getValue("permissions").jsonArray.single().jsonObject
    private fun JsonObject.edit(state: String) = target.copy(
        serialNumber = getValue("serialNumber").jsonPrimitive.content.toLong(),
        revision = getValue("revision").jsonPrimitive.content,
        changes = listOf(buildJsonObject { put("permission", CAMERA); put("state", state) }),
    )

    @Test fun `secondary denies survive upgrades but not a fresh installation`() = runTest {
        policy.setProfileOwner(admin)
        config.activeAppPermissions = listOf(ConfigAppPermissions(target.packageName, mapOf(CAMERA to "grant")))
        val initial = report()
        assertFalse(initial.toString(), initial.containsKey("readOnlyReason"))
        assertFalse(initial.row().containsKey("configured"))
        val denied = report(initial.edit("deny"), set)
        assertEquals(denied.toString(), JsonPrimitive("deny"), denied.row()["rule"])
        assertEquals(JsonPrimitive("user"), denied.row()["origin"])
        assertEquals(CommandStatus.FAILED, engine.perform(set, initial.edit("default")) { true }.status)
        writer.set(target.packageName, CAMERA, "default")
        val upgrade = target.copy(versionCode = 43)
        install(upgrade)
        engine.reconcile(12, null) { it == 12L }
        assertEquals(JsonPrimitive("deny"), report(upgrade).row()["policy"])
        writer.set(target.packageName, CAMERA, "default")
        val reinstall = upgrade.copy(firstInstallTime = 6000)
        install(reinstall)
        engine.reconcile(12, target.packageName) { it == 12L }
        assertFalse(report(reinstall).row().containsKey("rule"))
        assertEquals(JsonPrimitive("default"), report(reinstall).row()["policy"])
    }

    @Test fun `failed release preserves deny then a confirmed default stops enforcement`() = runTest {
        policy.setProfileOwner(admin)
        val denied = report(report().edit("deny"), set)
        policy.rejectWrites = true
        val failed = report(denied.edit("default"), set)
        assertEquals(JsonPrimitive("deny"), failed.row()["rule"])
        assertEquals(JsonPrimitive("failed"), failed.getValue("results").jsonArray.single().jsonObject["status"])
        policy.rejectWrites = false
        val released = report(failed.edit("default"), set)
        assertFalse(released.row().containsKey("rule"))
        engine.reconcile(12, null) { it == 12L }
        assertEquals(JsonPrimitive("default"), report().row()["policy"])
    }

    @Test fun `default removes the policy lock without revoking an existing grant`() = runTest {
        policy.setProfileOwner(admin)
        handle.dpm.setPermissionGrantState(admin, target.packageName, CAMERA,
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        install(target, granted = true)
        policy.writes.clear()

        val released = report(report().edit("default"), set)
        assertEquals(JsonPrimitive("default"), released.row()["policy"])
        assertEquals(JsonPrimitive(true), released.row()["granted"])
        assertEquals(JsonPrimitive(false), released.row()["fixed"])
        assertEquals(JsonPrimitive("unmanaged"), released.row()["origin"])
        engine.reconcile(12, target.packageName) { it == 12L }
        assertEquals(listOf(PERMISSION_GRANT_STATE_DEFAULT), policy.writes)
    }

    @Test fun `Owner configuration and stale or unauthorized writes cannot change Android`() = runTest {
        policy.setDeviceOwner(admin)
        val owner = target.copy(serialNumber = 0)
        val original = report(owner)
        config.activeAppPermissions = listOf(ConfigAppPermissions(owner.packageName, mapOf(CAMERA to "grant")))
        val managed = report(owner)
        assertEquals(JsonPrimitive(true), managed.row()["configured"])
        assertEquals(CommandStatus.FAILED, engine.perform(set, original.edit("deny")) { true }.status)
        val refused = report(managed.edit("deny"), set)
        assertEquals(JsonPrimitive("blocked"), refused.getValue("results").jsonArray.single().jsonObject["reason"])
        assertEquals(CommandStatus.FAILED, engine.perform(scan, target) { false }.status)
        val replaced = owner.copy(signerSha256 = "f".repeat(64))
        assertEquals(CommandStatus.FAILED, engine.perform(scan, replaced) { true }.status)
        assertTrue(policy.writes.isEmpty())
        config.activeAppPermissions = emptyList()
        val actual = report(report(owner).edit("deny"), set)
        assertEquals(JsonPrimitive("deny"), actual.row()["policy"])
        assertFalse(actual.row().containsKey("rule"))
    }

    @Test fun `a masked denial cannot replace a confirmation from Android`() = runTest {
        policy.setProfileOwner(admin)
        install(target, granted = true)
        handle.dpm.setPermissionGrantState(admin, target.packageName, CAMERA,
            DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
        shadowOf(context.getSystemService(AppOpsManager::class.java))
            .setMode(AppOpsManager.OPSTR_CAMERA, 11345, target.packageName, AppOpsManager.MODE_IGNORED)
        val origins = PermissionOrigins(context)
        val time = checkNotNull(target.firstInstallTime)
        origins.record(target.packageName, time, CAMERA, "grant", "user")
        policy.rejectWrites = true
        val initial = report()
        assertEquals(JsonPrimitive(true), initial.row()["ambiguous"])
        assertEquals(JsonPrimitive("user"), initial.row()["origin"])
        val denied = report(initial.edit("deny"), set)
        assertEquals(JsonPrimitive("failed"), denied.getValue("results").jsonArray.single().jsonObject["status"])
        assertFalse(denied.row().containsKey("rule"))
        assertEquals("user", origins.get(target.packageName, time, CAMERA, "grant"))
        assertEquals(null, origins.get(target.packageName, time, CAMERA, "deny"))
    }
}
