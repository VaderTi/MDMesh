/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.config

import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.core.store.reportedRevision
import com.mdmesh.core.testing.fixedToggles
import com.mdmesh.core.testing.protoVector
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigApplyResult
import com.mdmesh.proto.ConfigOutcome
import com.mdmesh.proto.PermissionOutcomes
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredPermissionsTest : ConfigApplierTestFixtures() {
    private val photos = "org.example.photos"
    private val camera = "android.permission.CAMERA"
    private val rule = ConfigAppPermissions(photos, mapOf(camera to "deny"))
    private val doc = ConfigApplyPayload(revision = "r1", appPermissions = listOf(rule))
    private val store = InMemoryConfigStateStore()
    private val permissions = FakeAppPermissions()
    private fun agent() = applier(fixedToggles(), kiosk(FakeController()), {}, store, permissions)

    @Test fun `missing app is final until installation, even after restart and without a broadcast`() = runTest {
        val vector = protoVector("deferred-permissions.json")
        val first = agent().apply(doc, "123")
        assertEquals(vector["waiting"], ProtocolJson.json.encodeToJsonElement(ConfigApplyResult.serializer(), first))
        assertEquals("r1", store.reportedRevision())
        permissions.calls.clear()
        val restarted = agent()
        repeat(3) { assertNull(restarted.permissionOutcomes()) }
        assertTrue(permissions.calls.isEmpty())
        permissions.installed += photos
        val delta = checkNotNull(restarted.permissionOutcomes())
        assertEquals(vector["installed"], ProtocolJson.json.encodeToJsonElement(PermissionOutcomes.serializer(), delta))
        val retry = agent()
        assertEquals(delta, retry.permissionOutcomes())
        retry.acknowledgePermissions(delta)
        assertNull(retry.permissionOutcomes())
        assertEquals(listOf(Triple(photos, camera, "deny")), permissions.calls)
        assertEquals("r1", store.reportedRevision())
    }

    @Test fun `upgrade observes legacy rules without changing them until a reinstall`() = runTest {
        store.delivered = doc
        store.save(doc)
        store.activeAppPermissions = listOf(rule)
        permissions.installed += photos
        repeat(2) { assertNull(agent().permissionOutcomes()) }
        assertTrue(permissions.calls.isEmpty())
        permissions.installed.clear()
        assertNull(agent().permissionOutcomes())
        permissions.calls.clear()
        permissions.installed += photos
        repeat(2) { assertNull(agent().permissionOutcomes()) }
        assertEquals(listOf(Triple(photos, camera, "deny")), permissions.calls)
        assertEquals(doc.revision, store.reportedRevision())
    }

    @Test fun `update and reinstall touch only the changed app and keep a newer result across an old ack`() = runTest {
        val agent = agent()
        agent.apply(doc.copy(appPermissions = listOf(rule, rule.copy(packageName = "org.example.other"))), "123")
        permissions.calls.clear()
        permissions.installed += photos
        agent.applyAfterInstall(photos)
        val installed = checkNotNull(agent.permissionOutcomes())
        assertEquals(mapOf("appPermissions.$photos.$camera" to ConfigOutcome.APPLIED), installed.outcomes)
        permissions.installed -= photos
        val missing = checkNotNull(agent.permissionOutcomes())
        assertEquals(listOf(AppPermissionsSection.ABSENT), missing.outcomes.values.toList())
        agent.acknowledgePermissions(installed)
        assertEquals(missing, agent.permissionOutcomes())
        agent.acknowledgePermissions(missing)
        assertNull(agent.permissionOutcomes())
        permissions.installed += photos
        assertEquals(installed, agent.permissionOutcomes())
        agent.acknowledgePermissions(installed)
        permissions.updateTime++
        repeat(2) { assertNull(agent.permissionOutcomes()) }
        assertEquals(List(4) { Triple(photos, camera, "deny") }, permissions.calls)
    }

    @Test fun `new commands replace old rules and an old ack cannot consume the same revision again`() = runTest {
        val agent = agent()
        agent.apply(doc, "123")
        permissions.installed += photos
        val old = checkNotNull(agent.permissionOutcomes())
        agent.apply(doc.copy(revision = "r2", appPermissions = emptyList()), "124")
        permissions.installed.clear()
        permissions.calls.clear()
        assertNull(agent.permissionOutcomes())
        assertNull(agent.applyAfterInstall(photos))
        assertTrue(permissions.calls.isEmpty())
        agent.apply(doc, "125")
        permissions.installed += photos
        agent.reapplyPersisted()
        agent.acknowledgePermissions(old)
        assertEquals(old.copy(commandId = "125"), agent.permissionOutcomes())
    }

    @Test fun `a real failure during late application still requests a fresh configuration`() = runTest {
        val agent = agent()
        agent.apply(doc, "123")
        permissions.installed += photos
        permissions.answer = AppPermissionOutcome.Failed("policy refused")
        assertNull(agent.permissionOutcomes())
        assertEquals(ConfigStateStore.STALE_REVISION, store.reportedRevision())
        permissions.answer = AppPermissionOutcome.Applied
        agent.apply(doc, "124")
        assertEquals(doc.revision, store.reportedRevision())
        assertNull(agent.permissionOutcomes())
    }

    @Test fun `a different section failure keeps its retry without blocking a late local permission`() = runTest {
        val toggle = FakeToggle("camera", PolicyOutcome.Failed("refused"))
        val agent = applier(fixedToggles("camera" to toggle), kiosk(FakeController()), {}, store, permissions)
        val result = agent.apply(doc.copy(policies = mapOf("camera" to true)), "123")
        assertTrue(result.outcomes.values.any(ConfigOutcome::isFailed))
        permissions.calls.clear()
        permissions.installed += photos
        repeat(2) { assertNull(agent.permissionOutcomes()) }
        assertEquals(listOf(Triple(photos, camera, "deny")), permissions.calls)
        assertEquals(ConfigStateStore.STALE_REVISION, store.reportedRevision())
    }

    @Test fun `unrequested and unsupported rules are final until another package update`() = runTest {
        val agent = agent()
        agent.apply(doc, "123")
        permissions.installed += photos
        permissions.answer = AppPermissionOutcome.NotRequested
        val first = checkNotNull(agent.permissionOutcomes())
        assertEquals(listOf("not-requested"), first.outcomes.values.toList())
        agent.acknowledgePermissions(first)
        assertNull(agent.permissionOutcomes())
        permissions.answer = AppPermissionOutcome.Unsupported
        permissions.updateTime++
        val next = checkNotNull(agent.permissionOutcomes())
        assertEquals(listOf(ConfigOutcome.UNSUPPORTED), next.outcomes.values.toList())
        agent.acknowledgePermissions(next)
        assertNull(agent.permissionOutcomes())
        assertEquals(doc.revision, store.reportedRevision())
    }

    @Test fun `a large set of changed rules is sent incrementally without discarding the remainder`() = runTest {
        val agent = agent()
        val rules = List(513) { rule.copy(packageName = "$photos$it") }
        agent.apply(doc.copy(appPermissions = rules), "123")
        permissions.installed += rules.map { it.packageName }
        val first = checkNotNull(agent.permissionOutcomes())
        agent.acknowledgePermissions(first)
        val next = checkNotNull(agent.permissionOutcomes())
        assertEquals(rules.size, (first.outcomes.keys + next.outcomes.keys).size)
        assertTrue(first.outcomes.keys.intersect(next.outcomes.keys).isEmpty())
        agent.acknowledgePermissions(next)
        assertNull(agent.permissionOutcomes())
    }
}
