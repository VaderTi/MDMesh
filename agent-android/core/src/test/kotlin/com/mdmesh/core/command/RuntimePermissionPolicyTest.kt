/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.command

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION as BACKGROUND
import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import android.Manifest.permission.CAMERA
import android.Manifest.permission.INTERNET
import android.Manifest.permission.RECORD_AUDIO
import android.app.AppOpsManager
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
import com.mdmesh.core.testing.protoVector
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.DeviceOwnerAppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.PermissionOrigins
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandStatus
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigOutcome
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowAppOpsManager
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
    private val pkg = "org.example.photos"
    private val future = "android.permission.FUTURE_PERMISSION"
    private val uid = 10_001

    @Suppress("DEPRECATION")
    @Before fun install() {
        val pm = shadowOf(context.packageManager)
        for (permission in listOf(CAMERA, RECORD_AUDIO, FINE, COARSE, BACKGROUND)) {
            pm.addPermissionInfo(PermissionInfo().apply {
                name = permission
                protectionLevel = PermissionInfo.PROTECTION_DANGEROUS
            })
        }
        pm.addPermissionInfo(PermissionInfo().apply {
            name = INTERNET
            protectionLevel = PermissionInfo.PROTECTION_NORMAL
        })
        installApp(arrayOf(CAMERA, INTERNET, future))
    }

    private fun installApp(permissions: Array<String>, grants: IntArray? = null, version: Long = 2) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            longVersionCode = version
            firstInstallTime = 100
            lastUpdateTime = 100 + version
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = "Photos"
                flags = ApplicationInfo.FLAG_INSTALLED
                uid = this@RuntimePermissionPolicyTest.uid
            }
            requestedPermissions = permissions
            requestedPermissionsFlags = grants
        })
    }

    @Test fun `install time distinguishes missing packages and updates for this profile`() {
        assertEquals(0L, writer.installTime("org.example.absent"))
        assertEquals(102L, writer.installTime(pkg))
        installApp(arrayOf(CAMERA), version = 3)
        assertEquals(103L, writer.installTime(pkg))
    }

    private suspend fun scanApp(): JsonObject {
        val handler = AppPermissionsHandler(context, handle, writer, PermissionGrantLock(), InMemoryConfigStateStore())
        val report = handler.handle(CommandEnvelope(commandId = "1", issuedAt = "", type = handler.type))
        assertEquals(report.detail, CommandStatus.DONE, report.status)
        val apps = ProtocolJson.json.parseToJsonElement(checkNotNull(report.detail)).jsonObject.getValue("apps")
        return apps.jsonArray.map { it.jsonObject }.single { it["pkg"] == JsonPrimitive(pkg) }
    }

    private fun mode(op: String, mode: Int) =
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(op, uid, pkg, mode)

    @Test fun `a retained grant flag and denied policy include the raw operation independently`() = runTest {
        installApp(arrayOf(CAMERA), intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED))
        policy.setDeviceOwner(admin)
        mode(AppOpsManager.OPSTR_CAMERA, AppOpsManager.MODE_IGNORED)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, CAMERA, "deny"))
        for ((raw, code) in mapOf(
            AppOpsManager.MODE_FOREGROUND to "foreground",
            AppOpsManager.MODE_IGNORED to "ignored",
            AppOpsManager.MODE_ERRORED to "errored",
            AppOpsManager.MODE_ALLOWED to "allowed",
            AppOpsManager.MODE_DEFAULT to "default",
        )) {
            mode(AppOpsManager.OPSTR_CAMERA, raw)
            val row = scanApp().getValue("permissions").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(true), row["granted"])
            assertEquals(JsonPrimitive("deny"), row["policy"])
            assertEquals(JsonPrimitive(code), row["appOp"])
            assertEquals(JsonPrimitive(true), row["ambiguous"])
            assertEquals(JsonPrimitive(true), row["fixed"])
        }
        assertEquals(listOf(PERMISSION_GRANT_STATE_DENIED), policy.writes)
    }

    @Test fun `the shared report preserves implicit runtime permissions with their own flags`() = runTest {
        val granted = PackageInfo.REQUESTED_PERMISSION_GRANTED
        val implicit = PackageInfo.REQUESTED_PERMISSION_IMPLICIT or granted
        installApp(arrayOf(INTERNET, FINE, COARSE, BACKGROUND, RECORD_AUDIO, future),
            intArrayOf(0, 0, implicit, 0, granted, 0))
        policy.setDeviceOwner(admin)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, FINE, "deny"))
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_FOREGROUND)
        mode(AppOpsManager.OPSTR_RECORD_AUDIO, AppOpsManager.MODE_IGNORED)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, RECORD_AUDIO, "deny"))
        val expected = protoVector("apps-permissions.json").getValue("apps").jsonArray.single().jsonObject
        val actual = scanApp()
        assertEquals(JsonPrimitive(100L), actual["firstInstallTime"])
        val fields = expected.getValue("permissions").jsonArray.map { it.jsonObject }
        val observed = actual.getValue("permissions").jsonArray.map { it.jsonObject }
        assertTrue(observed.all { it["canGrant"] in setOf(JsonPrimitive(true), JsonPrimitive(false)) })
        val extra = setOf("origin", "fixed", "ambiguous", "restriction", "canGrant")
        assertEquals(fields, observed.map { JsonObject(it - extra) })
        assertEquals(expected - "permissions", actual - setOf("permissions", "firstInstallTime"))
    }

    @Test @Config(shadows = [RawOperations::class])
    fun `an unavailable operation does not hide a grant and denial or stop the scan`() = runTest {
        installApp(arrayOf(CAMERA, RECORD_AUDIO), IntArray(2) { PackageInfo.REQUESTED_PERMISSION_GRANTED })
        policy.setDeviceOwner(admin)
        for (permission in listOf(CAMERA, RECORD_AUDIO)) {
            handle.dpm.setPermissionGrantState(admin, pkg, permission, PERMISSION_GRANT_STATE_DENIED)
        }
        mode(AppOpsManager.OPSTR_RECORD_AUDIO, AppOpsManager.MODE_IGNORED)
        val permissions = scanApp().getValue("permissions").jsonArray
        val camera = permissions.first().jsonObject
        assertEquals(JsonPrimitive(true), camera["granted"])
        assertEquals(JsonPrimitive("deny"), camera["policy"])
        assertNull(camera["appOp"])
        assertEquals(JsonPrimitive("ignored"), permissions.last().jsonObject["appOp"])
    }

    @Implements(AppOpsManager::class)
    class RawOperations : ShadowAppOpsManager() {
        @Implementation
        override fun unsafeCheckOpRawNoThrow(op: String, uid: Int, pkg: String): Int {
            if (op == AppOpsManager.OPSTR_CAMERA) throw SecurityException("Operation not visible")
            return super.unsafeCheckOpRawNoThrow(op, uid, pkg)
        }
    }

    @Test @Config(sdk = [28])
    fun `older devices omit unsupported fields and retain conflicting observations`() = runTest {
        val flags = PackageInfo.REQUESTED_PERMISSION_IMPLICIT or PackageInfo.REQUESTED_PERMISSION_GRANTED
        installApp(arrayOf(CAMERA), intArrayOf(flags), version = 0)
        policy.setDeviceOwner(admin)
        handle.dpm.setPermissionGrantState(admin, pkg, CAMERA, PERMISSION_GRANT_STATE_DENIED)
        val app = scanApp()
        assertNull(app["versionCode"])
        val row = app.getValue("permissions").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), row["granted"])
        assertEquals(JsonPrimitive("deny"), row["policy"])
        assertNull(row["appOp"])
        assertNull(row["implicit"])
    }

    @Test fun `background access requires an unblocked foreground grant`() {
        policy.setDeviceOwner(admin)
        val granted = PackageInfo.REQUESTED_PERMISSION_GRANTED
        installApp(arrayOf(COARSE, BACKGROUND), intArrayOf(granted, granted))
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_IGNORED)
        assertEquals(AppPermissionOutcome.Failed("Grant foreground location first"),
            writer.set(pkg, BACKGROUND, "grant"))
        assertTrue(policy.writes.isEmpty())
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_ALLOWED)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, BACKGROUND, "grant"))
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_IGNORED)
        assertEquals(AppPermissionOutcome.Applied, writer.set(pkg, COARSE, "deny"))
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_DEFAULT)
        assertEquals(AppPermissionOutcome.Failed("Grant foreground location first"),
            writer.set(pkg, BACKGROUND, "grant"))
    }

    @Test fun `a foreground-only mode can confirm a background denial with retained flags`() = runTest {
        val granted = PackageInfo.REQUESTED_PERMISSION_GRANTED
        installApp(arrayOf(COARSE, BACKGROUND), intArrayOf(granted, granted))
        policy.setDeviceOwner(admin)
        mode(AppOpsManager.OPSTR_COARSE_LOCATION, AppOpsManager.MODE_FOREGROUND)
        val payload = buildJsonObject {
            put("pkg", pkg)
            put("locationMode", "foreground")
            put("precise", false)
            put("permissions", JsonArray(listOf(JsonPrimitive(COARSE), JsonPrimitive(BACKGROUND))))
        }
        val handler = AppPermissionsHandler(context, handle, writer, PermissionGrantLock(), InMemoryConfigStateStore())
        val result = handler.handle(CommandEnvelope(commandId = "2", issuedAt = "", type = handler.type,
            payload = payload))
        assertEquals(result.detail, CommandStatus.DONE, result.status)
        assertEquals(PERMISSION_GRANT_STATE_DENIED, policy.writes.first())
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
        installApp(arrayOf(CAMERA), intArrayOf(0))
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
        installApp(arrayOf(CAMERA), intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED))
        assertEquals(CommandStatus.DONE, handler.handle(change).status)
        assertEquals(JsonPrimitive("manual"), scanApp().getValue("permissions").jsonArray.single().jsonObject["origin"])
    }

    @Test fun `release checks the whole preview before writing and keeps the existing decision`() = runTest {
        policy.setDeviceOwner(admin)
        installApp(arrayOf(CAMERA, RECORD_AUDIO), intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED, 0))
        val store = InMemoryConfigStateStore()
        val handler = AppPermissionsHandler(context, handle, writer, PermissionGrantLock(), store)
        val grant = DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        dpm.setPermissionGrantState(admin, pkg, CAMERA, grant)
        dpm.setPermissionGrantState(admin, pkg, RECORD_AUDIO, PERMISSION_GRANT_STATE_DENIED)
        policy.writes.clear()
        fun entry(name: String, time: Long) = buildJsonObject {
            put("pkg", pkg)
            put("permission", name)
            put("firstInstallTime", time)
            put("origin", "unknown")
        }
        fun request(time: Long) = CommandEnvelope(commandId = "1", issuedAt = "", type = handler.type,
            payload = buildJsonObject {
                put("release", JsonArray(listOf(entry(CAMERA, 100), entry(RECORD_AUDIO, time))))
            },
        )
        assertEquals(CommandStatus.FAILED, handler.handle(request(99)).status)
        store.activeAppPermissions = listOf(ConfigAppPermissions(pkg, mapOf(RECORD_AUDIO to "deny")))
        assertEquals(CommandStatus.FAILED, handler.handle(request(100)).status)
        store.activeAppPermissions = emptyList()
        assertTrue(policy.writes.isEmpty())
        val result = handler.handle(request(100))
        assertEquals(result.detail, CommandStatus.DONE, result.status)
        assertEquals(listOf(PERMISSION_GRANT_STATE_DEFAULT, PERMISSION_GRANT_STATE_DEFAULT), policy.writes)
        assertEquals(CommandStatus.FAILED, handler.handle(request(100)).status)
        assertEquals(2, policy.writes.size)
    }

    @Test fun `a masked grant preserves provenance and explicit deny still calls Android`() = runTest {
        installApp(arrayOf(CAMERA), intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED))
        policy.setDeviceOwner(admin)
        val origins = PermissionOrigins(context)
        origins.record(pkg, 100, CAMERA, "grant", "manual")
        handle.dpm.setPermissionGrantState(admin, pkg, CAMERA, PERMISSION_GRANT_STATE_DENIED)
        mode(AppOpsManager.OPSTR_CAMERA, AppOpsManager.MODE_IGNORED)
        val row = scanApp().getValue("permissions").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("manual"), row["origin"])
        assertEquals(JsonPrimitive(true), row["ambiguous"])
        assertNull(origins.get(pkg, 101, CAMERA, "grant"))
        policy.writes.clear()
        policy.ignoreWrites = true
        assertTrue(writer.set(pkg, CAMERA, "deny") is AppPermissionOutcome.Failed)
        assertEquals(listOf(PERMISSION_GRANT_STATE_DENIED), policy.writes)
        policy.ignoreWrites = false
        assertEquals(AppPermissionOutcome.Applied, writer.release(pkg, CAMERA))
        assertNull(origins.get(pkg, 100, CAMERA, "grant"))
    }

    /** Simulates platform refusal and silent no-ops independently of the grant flags. */
    @Implements(DevicePolicyManager::class)
    class PolicyManager : ShadowDevicePolicyManager() {
        val writes = mutableListOf<Int>()
        var rejectWrites = false
        var ignoreWrites = false
        var readable = true
        private val current = mutableMapOf<Pair<String, String>, Int>()

        @Implementation
        override fun setPermissionGrantState(admin: ComponentName, pkg: String, name: String, state: Int): Boolean {
            writes += state
            if (!ignoreWrites && !rejectWrites) current[pkg to name] = state
            return !rejectWrites
        }

        @Implementation
        override fun getPermissionGrantState(admin: ComponentName, pkg: String, name: String): Int {
            check(readable) { "policy unreadable" }
            return current[pkg to name] ?: PERMISSION_GRANT_STATE_DEFAULT
        }
    }
}
