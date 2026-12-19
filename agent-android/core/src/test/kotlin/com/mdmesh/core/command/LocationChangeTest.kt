package com.mdmesh.core.command

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION as BACKGROUND
import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import com.mdmesh.core.command.handlers.LocationChange
import com.mdmesh.core.command.handlers.LocationState
import com.mdmesh.core.command.handlers.applyLocation
import com.mdmesh.core.config.AppPermissionsSection
import com.mdmesh.core.config.SectionRun
import com.mdmesh.core.install.PendingInstalls
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ProtocolJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationChangeTest {
    private val names = listOf(COARSE, FINE, BACKGROUND)
    private val pkg = "org.example.maps"
    private val always = LocationChange(pkg, "always", true, names)

    @Test fun allModesAndAccuracy() {
        val json = """{"pkg":"$pkg","locationMode":"always","precise":true,
            "permissions":["$COARSE","$FINE","$BACKGROUND"]}"""
        assertEquals(always, ProtocolJson.json.decodeFromString(LocationChange.serializer(), json))
        fun plan(mode: String, precise: Boolean) =
            always.copy(locationMode = mode, precise = precise).plan(names.toSet(), emptySet()).values.toList()
        assertEquals(listOf("grant", "grant", "grant"), plan("always", true))
        assertEquals(listOf("grant", "deny", "grant"), plan("always", false))
        assertEquals(listOf("grant", "deny", "deny"), plan("foreground", false))
        assertEquals(listOf("grant", "grant", "deny"), plan("foreground", true))
        assertEquals(List(3) { "default" }, plan("default", false))
        assertEquals(List(3) { "deny" }, plan("deny", false))
    }

    @Test fun rejectStaleAndManagedPermissionsBeforeWriting() {
        val foreground = names.take(2)
        assertTrue(runCatching { always.plan(foreground.toSet(), emptySet()) }.isFailure)
        assertTrue(runCatching { always.plan(names.toSet(), setOf(pkg to FINE)) }.isFailure)
        assertTrue(runCatching { always.copy(permissions = foreground).plan(foreground.toSet(), emptySet()) }.isFailure)
        val coarse = LocationChange(pkg, "foreground", false, listOf(COARSE))
        assertEquals(mapOf(COARSE to "grant"), coarse.plan(setOf(COARSE), emptySet()))
        assertTrue(runCatching { coarse.copy(precise = true).plan(setOf(COARSE), emptySet()) }.isFailure)
    }

    @Test fun failedBackgroundGrantRestoresDefaultLocksAndGrants() {
        val original = names.associateWith { LocationState("default", false) }
        val actual = original.toMutableMap()
        val writes = mutableListOf<String>()
        val result = runCatching {
            applyLocation(always.plan(names.toSet(), emptySet()), actual::getValue) { name, state ->
                writes += name
                check(name != BACKGROUND)
                val granted = state == "grant" || state == "default" && actual.getValue(name).granted
                actual[name] = LocationState(state, granted)
            }
        }
        assertTrue(result.isFailure)
        assertEquals(names, writes.take(3))
        assertEquals(original, actual)
    }

    @Test fun appOpCanEnforceDenialWhilePermissionRemainsGranted() {
        var actual = LocationState("default", true)
        applyLocation(mapOf(COARSE to "deny"), { actual }) { _, state ->
            actual = LocationState(state, true, blocked = true)
        }
        assertEquals(LocationState("deny", true, blocked = true), actual)
        // A policy change without lifting the restriction does not confirm access.
        val result = runCatching {
            applyLocation(mapOf(COARSE to "grant"), { actual }) { _, state -> actual = actual.copy(policy = state) }
        }
        assertTrue(result.isFailure)
        assertEquals(LocationState("deny", true, blocked = true), actual)
    }

    @Test fun defaultRestoresAnAppOpDenialEvenWhenTheGrantFlagNeverChanged() {
        val before = LocationState("default", true, blocked = true)
        var actual = before
        val result = runCatching {
            applyLocation(mapOf(COARSE to "grant", FINE to "grant"), { actual }) { name, state ->
                check(name != FINE)
                actual = LocationState(state, true, blocked = state == "deny" || state == "default" && actual.blocked)
            }
        }
        assertTrue(result.isFailure)
        assertEquals(before, actual)
    }

    private fun recordingSection(writes: MutableList<String>): AppPermissionsSection {
        val writer = object : AppRuntimePermissions {
            override fun set(packageName: String, permission: String, state: String): AppPermissionOutcome {
                writes += permission
                return AppPermissionOutcome.Applied
            }
        }
        return AppPermissionsSection(
            InMemoryConfigStateStore(), writer, PermissionGrantLock(), PendingInstalls(),
        )
    }

    @Test fun configurationAndPostInstallReplayOrderLocationGrantsAndDenials() {
        val writes = mutableListOf<String>()
        val section = recordingSection(writes)
        for (state in listOf("grant", "deny")) {
            val rules = ConfigAppPermissions(pkg, names.associateWith { state }.toSortedMap())
            val doc = ConfigApplyPayload(revision = state, appPermissions = listOf(rules))
            section.apply(SectionRun(doc, emptyList(), emptySet(), mutableMapOf()))
            section.applyPackage(doc, pkg)
            val expected = if (state == "grant") names else names.reversed()
            assertEquals(expected + expected, writes)
            writes.clear()
        }
    }

    @Test fun inheritedPartialLocationPolicyReleasesBackgroundBeforeFine() {
        val writes = mutableListOf<String>()
        val section = recordingSection(writes)
        fun apply(revision: String, names: List<String>) {
            val rules = ConfigAppPermissions(pkg, names.associateWith { "grant" })
            val doc = ConfigApplyPayload(revision, appPermissions = listOf(rules))
            section.apply(SectionRun(doc, emptyList(), emptySet(), mutableMapOf()))
        }
        apply("device", names)
        writes.clear()
        apply("inherited", listOf(COARSE))
        assertEquals(listOf(COARSE, BACKGROUND, FINE), writes)
    }
}
