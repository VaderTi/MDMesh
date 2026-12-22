/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import android.Manifest.permission.CAMERA
import android.Manifest.permission.INTERNET
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserPermissionRulesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("permission-tests", Context.MODE_PRIVATE)
    private val vector = protoVector("user-app-permissions.json")
    private val target = ProtocolJson.json.decodeFromJsonElement<UserAppRequest>(vector.getValue("set"))
    private val rows = vector.getValue("report").jsonObject.getValue("permissions").jsonArray
        .map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }
    private val edits = target.changes.map { PermissionEdit.parse(target.packageName, it, rows.keys) }

    @Test fun `rules follow an update and never follow a reinstall or another user`() {
        val rules = UserPermissionRules(prefs)
        val states = mapOf(CAMERA to "deny", COARSE to "grant", FINE to "deny")
        rules.save(target, states)
        val restarted = UserPermissionRules(prefs)
        assertEquals(states, restarted.read(target.copy(versionCode = 43)))
        listOf(target.copy(serialNumber = 0), target.copy(serialNumber = 13),
            target.copy(packageName = "org.example.other"), target.copy(firstInstallTime = 5000),
            target.copy(signerSha256 = "f".repeat(64))).forEach {
            assertTrue(restarted.edits(it).isEmpty())
        }
        assertEquals(2, restarted.edits(target).size)
        restarted.save(target, emptyMap())
        assertTrue(rules.packages.isEmpty())
        assertTrue(runCatching { rules.save(target.copy(serialNumber = 0), states) }.isFailure)
    }

    @Test fun `a newly requested location member never gains a grant from an older group`() {
        val rules = UserPermissionRules(prefs)
        rules.save(target, mapOf(COARSE to "grant", FINE to "deny"))
        val group = rules.edits(target).single()
        assertTrue(group.allowed(setOf(COARSE, FINE), emptySet(), true))
        assertFalse(group.allowed(rows.keys, emptySet(), true))
        assertFalse(group.allowed(setOf(COARSE, FINE), setOf(FINE), true))
        assertFalse(group.allowed(setOf(COARSE, FINE), emptySet(), false))
        rules.retainRequested(target, rows.keys)
        assertTrue(rules.edits(target).isEmpty())
    }

    @Test fun `a forgotten permission does not silently reappear as an automatic grant`() {
        val rules = UserPermissionRules(prefs)
        rules.save(target, mapOf(CAMERA to "grant", INTERNET to "deny"))
        rules.retainRequested(target.copy(versionCode = 43), setOf(INTERNET))
        rules.retainRequested(target.copy(versionCode = 44), setOf(INTERNET, CAMERA))
        assertEquals(mapOf(INTERNET to "deny"), rules.read(target))
    }

    @Test fun `sensor limits block grants only and GrapheneOS network and other sensors are separate`() {
        assertTrue(edits.first().allowed(rows.keys, emptySet(), false))
        assertFalse(edits.last().allowed(rows.keys, emptySet(), false))
        assertFalse(PermissionEdit.canGrant(CAMERA, false))
        assertFalse(PermissionEdit.canGrant("android.permission.health.READ_STEPS", false))
        assertTrue(PermissionEdit.canGrant(INTERNET, false))
        assertTrue(PermissionEdit.canGrant("android.permission.OTHER_SENSORS", false))
        assertTrue(PermissionEdit.canGrant(CAMERA, true))
    }

    @Test fun `revision binds policy flag app op user and package but ignores changes and order`() {
        val before = UserPermissionSnapshot(target, rows, null)
        val scan = target.copy(revision = null, changes = emptyList())
        val reordered = rows.toList().reversed().toMap()
        assertEquals(before.revision, UserPermissionSnapshot(scan, reordered, null).revision)
        assertTrue(before.revision != UserPermissionSnapshot(scan.copy(serialNumber = 0L), rows, null).revision)
        assertTrue(edits.all { before.confirms(it) })
        fun changed(name: String, key: String, value: JsonPrimitive): UserPermissionSnapshot {
            val row = JsonObject(rows.getValue(name) + (key to value))
            return UserPermissionSnapshot(target, rows + (name to row), null)
        }
        val mismatch = changed(COARSE, "appOp", JsonPrimitive("ignored"))
        assertTrue(before.revision != mismatch.revision)
        assertFalse(mismatch.confirms(edits.last()))
        assertFalse(changed(CAMERA, "granted", JsonPrimitive(true)).confirms(edits.first()))
        assertFalse(changed(FINE, "configured", JsonPrimitive(true)).allows(edits.last()))
        assertFalse(changed(COARSE, "canGrant", JsonPrimitive(false)).allows(edits.last()))
        assertFalse(UserPermissionSnapshot(target, rows, "sharedUid").allows(edits.first()))
    }
}
