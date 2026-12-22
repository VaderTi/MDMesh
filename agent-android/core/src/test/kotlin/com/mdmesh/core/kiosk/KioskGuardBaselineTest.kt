package com.mdmesh.core.kiosk

import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_PROMPT
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.kiosk.KioskResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KioskGuardBaselineTest : GuardTestBase() {
    @Test fun `a limited baseline skips untracked apps and sensor grants it could not have made`() {
        val app = "com.kiosk"
        val contacts = "android.permission.READ_CONTACTS"
        val d = device().apply { sensorsGrantable = false }
        for (pkg in listOf(app, "com.other")) {
            d.installers[pkg] = AGENT
            d.apps[pkg] = listOf(camera, contacts)
            d.fixed[KioskGuard.pair(pkg, camera)] = PERMISSION_GRANT_STATE_GRANTED
            d.fixed[KioskGuard.pair(pkg, contacts)] = PERMISSION_GRANT_STATE_GRANTED
        }
        val store = InMemoryConfigStateStore().apply {
            grantAllManaged = false
            installedByAgent = setOf(app)
        }
        val expected = d.fixed.keys - KioskGuard.pair(app, contacts)
        assertEquals(KioskResult.Ok, guard(d, managed = store).settleBaseline())
        assertEquals(expected, d.fixed.keys)
    }

    @Test fun `a legacy install releases only its old automatic grants once`() {
        val d = device()
        val store = InMemoryConfigStateStore().apply { grantAllManaged = true }
        val app = "com.kiosk"
        d.installers[app] = AGENT
        val old = KioskGuard.pair(app, fine)
        val explicit = KioskGuard.pair(app, camera)
        val background = KioskGuard.pair(app, bgLoc)
        val other = KioskGuard.pair("com.other", camera)
        for (pair in listOf(old, explicit, background, other)) {
            d.granted += pair
            d.fixed[pair] = PERMISSION_GRANT_STATE_GRANTED
        }
        val g = guard(d, rules = setOf(explicit), managed = store)
        d.unreadableStates += old
        assertTrue(g.settleBaseline() is KioskResult.Failed)
        assertEquals(true, store.grantAllManaged)
        d.unreadableStates.clear()
        assertEquals(KioskResult.Ok, g.settleBaseline())
        assertNull(store.grantAllManaged)
        assertEquals(setOf(explicit, background, other), d.fixed.keys)
        assertTrue(old in d.granted)
        d.granted -= old
        d.log.clear()
        assertEquals(KioskResult.Ok, guard(d, managed = store).settleBaseline())
        assertTrue(old !in d.granted && d.log.isEmpty())
    }

    @Test fun `an installed app has no automatic permission changes on repeated startup or kiosk entry`() {
        val d = device()
        d.installers["com.kiosk"] = AGENT
        d.granted += KioskGuard.pair("com.kiosk", camera)
        repeat(2) {
            val g = guard(d)
            assertEquals(KioskResult.Ok, g.settleBaseline())
            assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
            assertEquals(KioskResult.Ok, g.disarm())
        }
        assertEquals(setOf(KioskGuard.pair("com.kiosk", camera)), d.granted)
        assertTrue(d.log.none { it.startsWith("grant:") })
    }

    @Test fun `a legacy auto-granting device returns to prompting`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        assertEquals(KioskResult.Ok, guard(d).settleBaseline())
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
        assertTrue(d.log.none { it.startsWith("grant:") })
    }

    @Test fun `a legacy policy that cannot be changed is reported and retried`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT).apply { ignorePolicy = true }
        val g = guard(d)
        assertTrue(g.settleBaseline() is KioskResult.Failed)
        assertEquals(PERMISSION_POLICY_AUTO_GRANT, d.policy)
        d.ignorePolicy = false
        assertEquals(KioskResult.Ok, g.settleBaseline())
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
    }

    @Test fun `a device that denies keeps its policy`() {
        val d = device(PERMISSION_POLICY_AUTO_DENY)
        assertEquals(KioskResult.Ok, guard(d).settleBaseline())
        assertEquals(PERMISSION_POLICY_AUTO_DENY, d.policy)
        assertTrue(d.log.none { it.startsWith("policy:") })
    }

    @Test fun `a legacy kiosk grant is released before its record is cleared`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        d.requestUnderPolicy("com.kiosk", camera)
        val pair = KioskGuard.pair("com.kiosk", camera)
        val records = LoggedRecords(d).apply {
            record = GuardRecord(PERMISSION_POLICY_PROMPT, setOf("com.kiosk"), fixedBefore = null)
        }
        assertEquals(KioskResult.Ok, guard(d, records).disarm())
        assertNull(d.fixed[pair])
        assertTrue(pair in d.granted)
        assertNull(records.record)
        assertEquals("record:clear", d.log.last())
    }

    @Test fun `an incomplete legacy kiosk migration resumes after restarting the guard`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        d.requestUnderPolicy("com.kiosk", camera)
        val pair = KioskGuard.pair("com.kiosk", camera)
        val records = LoggedRecords(d).apply {
            record = GuardRecord(PERMISSION_POLICY_PROMPT, setOf("com.kiosk"), fixedBefore = null)
        }
        d.unreadableStates += pair
        assertTrue(guard(d, records).arm(setOf("com.kiosk")) is KioskResult.Failed)
        assertEquals(false, records.record?.permissionsReleased)
        assertEquals(PERMISSION_GRANT_STATE_GRANTED, d.fixed[pair])
        d.unreadableStates -= pair
        assertEquals(KioskResult.Ok, guard(d, records).arm(setOf("com.kiosk")))
        assertEquals(true, records.record?.permissionsReleased)
        assertNull(d.fixed[pair])
    }
}
