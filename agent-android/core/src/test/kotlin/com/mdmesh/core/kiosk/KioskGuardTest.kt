package com.mdmesh.core.kiosk

import android.Manifest
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_PROMPT
import android.os.UserManager
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.kiosk.KioskResult
import com.mdmesh.kiosk.OverlayReads
import com.mdmesh.policy.PermissionGrantLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared device and guard of the [KioskGuard] tests. */
abstract class GuardTestBase {
    protected val camera = Manifest.permission.CAMERA
    protected val fine = Manifest.permission.ACCESS_FINE_LOCATION
    protected val bgLoc = Manifest.permission.ACCESS_BACKGROUND_LOCATION

    internal fun device(policy: Int = PERMISSION_POLICY_PROMPT) = FakeGuardDevice(
        policy = policy,
        apps = mutableMapOf(
            "com.kiosk" to listOf(camera, fine, bgLoc),
            "com.other" to listOf(camera),
            AGENT to listOf(fine),
        ),
    )

    @Suppress("LongParameterList")
    internal fun guard(
        d: FakeGuardDevice,
        records: GuardRecordStore = LoggedRecords(d),
        factoryReset: Boolean? = null,
        rules: Set<String> = emptySet(),
        wiping: Boolean = false,
        managed: ConfigStateStore = InMemoryConfigStateStore(),
    ) = KioskGuard(
        d, records, AGENT, { factoryReset }, { rules }, { wiping }, managed = managed, overlays = OverlayReads.None,
        legacyPermissionState = d::legacyState,
        clearLegacyPermissionState = d::clearLegacyState,
    ) { false }

    protected companion object {
        const val AGENT = "com.mdmesh.agent"
    }
}

class KioskGuardTest : GuardTestBase() {
    private val appsControl = UserManager.DISALLOW_APPS_CONTROL
    private val windows = UserManager.DISALLOW_CREATE_WINDOWS
    private val reset = UserManager.DISALLOW_FACTORY_RESET
    private val unknownSources = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES

    @Test fun `arming saves its record before it changes the device, then holds every protection`() {
        val d = device()
        val g = guard(d)
        assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
        assertEquals("the record comes first", "record:save", d.log.first())
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
        assertEquals(setOf("com.kiosk"), d.uninstallBlocked)
        assertEquals(setOf(appsControl, windows, unknownSources, reset), d.restrictions)
        assertTrue(g.held())
        assertTrue(g.protects("com.kiosk"))
        assertFalse(g.protects("com.other"))
    }

    @Test fun `the agent itself is never among the kiosk apps it protects`() {
        val d = device()
        val g = guard(d)
        g.arm(setOf("com.kiosk", AGENT))
        assertEquals(setOf("com.kiosk"), d.uninstallBlocked)
        assertFalse(g.protects(AGENT))
    }

    @Test fun `arming again changes nothing and never rewrites what was saved first`() {
        val d = device()
        val records = LoggedRecords(d)
        val g = guard(d, records)
        g.arm(setOf("com.kiosk"))
        val first = records.record
        d.log.clear()
        assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
        assertEquals("no change, no write", emptyList<String>(), d.log.filterNot { it.startsWith("uninstallBlocked") })
        // A new process keeps the saved state.
        guard(d, records).arm(setOf("com.kiosk"))
        assertEquals(first, records.record)
        assertEquals(PERMISSION_POLICY_PROMPT, records.record?.priorPolicy)
    }

    @Test fun `a failed legacy policy change is retried while keeping the kiosk protected`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT).apply { ignorePolicy = true }
        val g = guard(d)
        assertTrue(g.arm(setOf("com.kiosk")) is KioskResult.Failed)
        assertEquals(PERMISSION_POLICY_AUTO_GRANT, d.policy)
        assertTrue("kiosk protected", "com.kiosk" in d.uninstallBlocked && appsControl in d.restrictions)
        d.ignorePolicy = false
        assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
    }

    @Test fun `an app of the kiosk not installed yet is protected once it is, without failing the arm`() {
        val d = device()
        val g = guard(d)
        assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk", "com.later")))
        assertEquals(setOf("com.kiosk"), d.uninstallBlocked)
        d.apps["com.later"] = listOf(camera)
        g.arm(setOf("com.kiosk", "com.later"))
        assertEquals(setOf("com.kiosk", "com.later"), d.uninstallBlocked)
    }

    @Test fun `arming and disarming do not write app permission states`() {
        for (sensorsGrantable in listOf(true, false)) {
            val d = device().apply { this.sensorsGrantable = sensorsGrantable }
            val fixed = KioskGuard.pair("com.kiosk", fine)
            d.fixed[fixed] = PERMISSION_GRANT_STATE_GRANTED
            val allowed = KioskGuard.pair("com.kiosk", camera)
            d.granted += allowed
            val g = guard(d)
            assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
            assertEquals(KioskResult.Ok, g.disarm())
            assertEquals(mapOf(fixed to PERMISSION_GRANT_STATE_GRANTED), d.fixed)
            assertTrue(allowed in d.granted)
            assertTrue(d.log.none { it.startsWith("grant:") })
        }
    }

    @Test fun `legacy denials are released while kiosk stays locked and explicit rules are preserved`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        val denial = KioskGuard.pair("com.kiosk", bgLoc)
        val rule = KioskGuard.pair("com.kiosk", fine)
        val fixedBefore = KioskGuard.pair("com.other", camera)
        val grant = KioskGuard.pair("com.kiosk", camera)
        d.fixed[denial] = PERMISSION_GRANT_STATE_DENIED
        d.fixed[rule] = PERMISSION_GRANT_STATE_DENIED
        d.fixed[fixedBefore] = PERMISSION_GRANT_STATE_GRANTED
        d.legacyPermissions[Triple("com.kiosk", 1L, bgLoc)] = PERMISSION_GRANT_STATE_DENIED
        d.legacyPermissions[Triple("com.kiosk", 1L, fine)] = PERMISSION_GRANT_STATE_DENIED
        d.requestUnderPolicy("com.kiosk", camera)
        val records = LoggedRecords(d).apply {
            record = GuardRecord(
                PERMISSION_POLICY_PROMPT, setOf("com.kiosk"), setOf(fixedBefore), denied = setOf(denial, rule),
            )
        }
        val lock = PermissionGrantLock()
        val unlocked = mutableListOf<String>()
        d.beforeChange = { if (it.startsWith("grant:") && !lock.isHeldByCurrentThread()) unlocked += it }
        val g = KioskGuard(
            d, records, AGENT, permissionRules = { setOf(rule) }, grantLock = lock, overlays = OverlayReads.None,
            legacyPermissionState = d::legacyState,
            clearLegacyPermissionState = d::clearLegacyState,
        ) { true }
        assertEquals(KioskResult.Ok, g.arm(setOf("com.kiosk")))
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
        assertNull(d.fixed[denial])
        assertEquals(PERMISSION_GRANT_STATE_GRANTED, d.fixed[grant])
        assertTrue(grant in d.granted)
        assertEquals(PERMISSION_GRANT_STATE_DENIED, d.fixed[rule])
        assertEquals(PERMISSION_GRANT_STATE_GRANTED, d.fixed[fixedBefore])
        assertTrue(g.protects("com.kiosk"))
        assertTrue(records.record?.permissionsReleased == true)
        assertTrue(d.log.any { it.startsWith("grant:") })
        assertEquals(emptyList<String>(), unlocked)
    }

    @Test fun `arming after a device that asked reads no app's grant state`() {
        val d = device()
        val records = LoggedRecords(d)
        assertEquals(KioskResult.Ok, guard(d, records).arm(setOf("com.kiosk")))
        assertEquals(0, d.stateReads)
        assertNull(records.record?.fixedBefore)
    }

    @Test fun `an older kiosk snapshot does not establish who fixed a permission`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        val before = KioskGuard.pair("com.other", camera)
        d.fixed[before] = PERMISSION_GRANT_STATE_DENIED
        val records = LoggedRecords(d)
        records.record = GuardRecord(PERMISSION_POLICY_PROMPT, setOf("com.kiosk"), fixedBefore = setOf(before))
        d.requestUnderPolicy("com.kiosk", camera)
        assertEquals(KioskResult.Ok, guard(d, records).disarm())
        assertEquals("in the snapshot: kept", PERMISSION_GRANT_STATE_DENIED, d.fixed[before])
        assertEquals(PERMISSION_GRANT_STATE_GRANTED, d.fixed[KioskGuard.pair("com.kiosk", camera)])
    }

    @Test fun `a device that denied goes back to denying`() {
        val d = device(PERMISSION_POLICY_AUTO_DENY)
        val g = guard(d)
        g.arm(setOf("com.kiosk"))
        g.disarm()
        assertEquals(PERMISSION_POLICY_AUTO_DENY, d.policy)
    }

    @Test fun `factory reset after kiosk follows the configuration, else what it was`() {
        for ((setting, before, after) in listOf(
            Triple(false, false, true), Triple(true, true, false), Triple(null, true, true), Triple(null, false, false),
        )) {
            val d = device()
            if (before) d.restrictions += reset
            val g = guard(d, factoryReset = setting)
            g.arm(setOf("com.kiosk"))
            assertTrue(reset in d.restrictions)
            g.disarm()
            assertEquals("setting=$setting before=$before", after, reset in d.restrictions)
        }
    }

    @Test fun `factory reset is not blocked while a wipe is under way`() {
        val d = device()
        guard(d, wiping = true).arm(setOf("com.kiosk"))
        assertFalse(reset in d.restrictions)
        assertTrue(appsControl in d.restrictions)
    }

    @Test fun `a switch protects both kiosks until the commit, which releases the old one's apps`() {
        val d = device().apply { sensorsGrantable = false }
        d.apps["com.next"] = listOf(camera)
        val records = LoggedRecords(d)
        val g = guard(d, records)
        g.arm(setOf("com.kiosk"))
        g.arm(setOf("com.next"))
        assertEquals(setOf("com.kiosk", "com.next"), d.uninstallBlocked)
        assertEquals(KioskResult.Ok, g.commit(setOf("com.next")))
        assertEquals(setOf("com.next"), d.uninstallBlocked)
        assertEquals(setOf("com.next"), records.record?.packages)
        assertNull("its denial released too", d.fixed[KioskGuard.pair("com.kiosk", bgLoc)])
        assertEquals(emptySet<String>(), records.record?.denied)
        assertEquals("still armed", PERMISSION_POLICY_PROMPT, d.policy)
    }

    @Test fun `an unwritable record still arms the device, and says so`() {
        val d = device()
        val records = LoggedRecords(d).apply { writable = false }
        val g = guard(d, records)
        assertTrue(g.arm(setOf("com.kiosk")) is KioskResult.Failed)
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
        assertEquals(setOf("com.kiosk"), d.uninstallBlocked)
        assertTrue("this process still knows it is armed", g.held())
        assertTrue("a record that can't be cleared is kept for the next run", g.disarm() is KioskResult.Failed)
        assertTrue(g.protects("com.kiosk"))
        assertFalse("but factory reset is the configuration's again", g.held())
    }

    @Test fun `a lost record disarms what it can and asks again`() {
        val d = device()
        guard(d).arm(setOf("com.kiosk"))
        val fresh = guard(d, LoggedRecords(d)) // the record is gone
        assertEquals(KioskResult.Ok, fresh.disarm(alsoUnblock = setOf("com.kiosk")))
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
        assertTrue(d.uninstallBlocked.isEmpty())
        assertFalse(appsControl in d.restrictions)
        assertTrue("not managed and unknown before: left as it is", reset in d.restrictions)
    }

    @Test fun `outside kiosk, a lost record is settled from the restrictions only the guard sets`() {
        val d = device()
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        records.record = null // storage lost
        val fresh = guard(d, records)
        assertEquals(KioskResult.Ok, fresh.settleOutsideKiosk())
        assertFalse(appsControl in d.restrictions)
        assertFalse(windows in d.restrictions)
        assertTrue("every app it blocked is unblocked", d.uninstallBlocked.isEmpty())
        assertEquals("asking again, as after any kiosk", PERMISSION_POLICY_PROMPT, d.policy)
    }

    @Test fun `installs from unknown sources are blocked in kiosk and allowed again after`() {
        val d = device()
        val g = guard(d)
        g.arm(setOf("com.kiosk"))
        assertTrue(unknownSources in d.restrictions)
        g.disarm()
        assertFalse(unknownSources in d.restrictions)
    }

    @Test fun `a lost record is settled even when only the unknown-sources restriction is left`() {
        val d = device()
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        records.record = null
        d.restrictions -= appsControl // a cut-off disarm got this far
        d.restrictions -= windows
        assertEquals(KioskResult.Ok, guard(d, records).settleOutsideKiosk())
        assertFalse(unknownSources in d.restrictions)
    }

    @Test fun `outside kiosk with no record and none of its restrictions, nothing is touched`() {
        val d = device()
        d.restrictions += reset // a configuration's Block
        d.uninstallBlocked += "com.other"
        assertEquals(KioskResult.Ok, guard(d).settleOutsideKiosk())
        assertTrue(d.log.isEmpty())
    }

    @Test fun `a lost record settled outside kiosk puts factory reset to the configuration's setting`() {
        val d = device()
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        records.record = null
        guard(d, records, factoryReset = true).settleOutsideKiosk()
        assertFalse(reset in d.restrictions)
    }

    @Test fun `an unreadable record is never overwritten, nor undone`() {
        val d = device()
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        val saved = records.record
        records.unreadable = true

        val g = guard(d, records)
        assertTrue("reported", g.arm(setOf("com.kiosk")) is KioskResult.Failed)
        assertEquals("still protected", PERMISSION_POLICY_PROMPT, d.policy)
        assertEquals("the saved record is untouched", saved, records.record)
        assertTrue(g.held())
        assertTrue(g.disarm() is KioskResult.Failed)
        assertTrue(g.settleOutsideKiosk() is KioskResult.Failed)
        assertTrue("nothing undone", appsControl in d.restrictions && "com.kiosk" in d.uninstallBlocked)
        records.unreadable = false
        assertEquals("once readable, it is used", KioskResult.Ok, g.disarm())
        assertEquals(PERMISSION_POLICY_PROMPT, d.policy)
    }

    @Test fun `a guard whose record can't be read counts as armed`() {
        val d = device()
        val records = LoggedRecords(d).apply { unreadable = true }
        val g = guard(d, records)
        assertTrue(g.armed())
        records.unreadable = false
        assertFalse("readable, and none: not armed", g.armed())
    }

    @Test fun `a kiosk ending during a wipe never blocks factory reset again`() {
        val d = device()
        var wiping = false
        val g = KioskGuard(
            d, LoggedRecords(d), AGENT, factoryResetSetting = { false }, wiping = { wiping },
            overlays = OverlayReads.None,
        ) { false }
        g.arm(setOf("com.kiosk"))
        wiping = true
        d.restrictions -= reset // the wipe lifted it
        assertEquals(KioskResult.Ok, g.disarm())
        assertFalse(reset in d.restrictions)
    }

    @Test fun `an app whose block can't be lifted stays protected, and is tried again`() {
        val d = device()
        d.apps["com.next"] = listOf(camera)
        val records = LoggedRecords(d)
        val g = guard(d, records)
        g.arm(setOf("com.kiosk"))
        d.stuckBlocked += "com.kiosk"
        g.arm(setOf("com.next"))
        assertTrue(g.commit(setOf("com.next")) is KioskResult.Failed)
        assertEquals(setOf("com.kiosk", "com.next"), records.record?.packages)
        d.stuckBlocked.clear()
        assertEquals(KioskResult.Ok, g.commit(setOf("com.next")))
        assertEquals(setOf("com.next"), d.uninstallBlocked)
    }

    @Test fun `a factory reset setting received in kiosk is what the device gets at exit`() {
        for (blocked in listOf(true, false)) {
            val d = device()
            d.apps["com.next"] = listOf(camera)
            val g = guard(d) // the configuration doesn't manage it
            g.arm(setOf("com.kiosk"))
            g.remember(blocked) // a policy.apply while in kiosk
            g.arm(setOf("com.next")) // a later save from the guard keeps it
            g.disarm()
            assertEquals("blocked=$blocked", blocked, reset in d.restrictions)
        }
    }

    @Test fun `a setting received while a guard step runs survives that step's own save`() {
        val d = device(PERMISSION_POLICY_AUTO_GRANT)
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        records.record = records.record!!.copy(permissionsReleased = false)
        val g = guard(d, records)
        d.policy = PERMISSION_POLICY_AUTO_GRANT
        d.beforeChange = { if (it == "policy:$PERMISSION_POLICY_PROMPT") g.remember(true) }
        g.arm(setOf("com.kiosk", "com.kiosk2"))
        d.beforeChange = {}
        g.disarm()
        assertTrue(reset in d.restrictions)
    }

    @Test fun `a factory reset setting counts as kept only once it is persisted`() {
        val d = device()
        val records = LoggedRecords(d)
        val g = guard(d, records)
        assertFalse("no record: nothing would carry it to the exit", g.remember(true))
        g.arm(setOf("com.kiosk"))
        assertTrue(g.remember(true))
        assertEquals(true, records.record?.factoryResetBefore)
        records.writable = false
        assertFalse("not saved", g.remember(false))
        records.writable = true
        g.disarm()
        assertTrue("the exit follows what was persisted, the block", reset in d.restrictions)
        g.arm(setOf("com.kiosk"))
        records.unreadable = true
        assertFalse("unreadable in a new process", guard(d, records).remember(false))
    }

    @Test fun `once a disarm has put factory reset back, the guard no longer holds it, even if it stops there`() {
        val d = device()
        val g = guard(d, factoryReset = true)
        g.arm(setOf("com.kiosk"))
        d.stuckBlocked += "com.kiosk" // a later step the device won't take: the record stays
        assertTrue(g.disarm() is KioskResult.Failed)
        assertFalse("factory reset is the configuration's again", reset in d.restrictions)
        assertFalse(g.held())
        g.arm(setOf("com.kiosk"))
        assertTrue("held again in kiosk", g.held())
    }

    @Test fun `a re-arm that couldn't be saved still holds factory reset after a restart while locked`() {
        val d = device()
        val records = LoggedRecords(d)
        guard(d, records).arm(setOf("com.kiosk"))
        // A disarm put Factory reset back but stopped there: the record stays, marked releasing.
        records.record = records.record!!.copy(releasing = true)
        // Kiosk again; the arm's record write fails (storage), the device is armed anyway.
        records.writable = false
        var locked = true
        KioskGuard(d, records, AGENT, overlays = OverlayReads.None) { locked }.arm(setOf("com.kiosk"))
        assertTrue(reset in d.restrictions)
        // A restart while still locked reads the older record.
        val after = KioskGuard(d, records, AGENT, overlays = OverlayReads.None) { locked }
        assertTrue("held while locked", after.held())
        locked = false
        assertFalse("out of kiosk, the configuration's again", after.held())
        assertTrue("still armed for the run that finishes it", after.armed())
    }

    @Test fun `a managed configuration still has the last word at exit`() {
        val d = device()
        val records = LoggedRecords(d)
        val g = guard(d, records, factoryReset = true)
        g.arm(setOf("com.kiosk"))
        assertTrue(g.remember(true))
        assertEquals("still kept, should it stop managing it", true, records.record?.factoryResetBefore)
        records.writable = false
        assertTrue("managed: not lost, saved or not", g.remember(true))
        records.writable = true
        g.disarm()
        assertFalse(reset in d.restrictions)
    }

    @Test fun `not the Device Owner, nothing is done`() {
        val d = device().apply { owner = false }
        val g = guard(d)
        assertEquals(KioskResult.Unsupported, g.arm(setOf("com.kiosk")))
        assertEquals(KioskResult.Unsupported, g.disarm())
        assertTrue(d.log.isEmpty())
    }

    /**
     * Cut the process off before each change an arm and a disarm make, then let a new process (a new guard on the
     * same record and device) run the same operation again: it always ends fully armed or fully disarmed, with the
     * policy that came before.
     */
    @Test fun `a death between any two steps is finished by the next run`() {
        val steps = runSteps { g -> g.arm(setOf("com.kiosk")) }
        for (k in 0 until steps) {
            val d = device().apply { sensorsGrantable = false }
            val records = LoggedRecords(d)
            cutAt(d, k) { guard(d, records).arm(setOf("com.kiosk")) }
            assertEquals("arm, cut at $k", KioskResult.Ok, guard(d, records).arm(setOf("com.kiosk")))
            assertArmed(d, records, "arm cut at $k")
            assertEquals(KioskResult.Ok, guard(d, records).disarm())
            assertDisarmed(d, records, "arm cut at $k, then disarmed")
        }
        val disarmSteps = runSteps { g -> g.arm(setOf("com.kiosk")); g.disarm() } - steps
        for (k in 0 until disarmSteps) {
            val d = device().apply { sensorsGrantable = false }
            val records = LoggedRecords(d)
            guard(d, records).arm(setOf("com.kiosk"))
            cutAt(d, k) { guard(d, records).disarm() }
            assertEquals("disarm, cut at $k", KioskResult.Ok, guard(d, records).disarm())
            assertDisarmed(d, records, "disarm cut at $k")
        }
    }

    private fun runSteps(op: (KioskGuard) -> Unit): Int {
        val d = device().apply { sensorsGrantable = false }
        var n = 0
        d.beforeChange = { n++ }
        op(guard(d, LoggedRecords(d)))
        return n
    }

    private fun cutAt(d: FakeGuardDevice, k: Int, op: () -> Unit) {
        var n = 0
        // A caught storage failure must not let a simulated dead process make later writes.
        d.beforeChange = { if (n++ >= k) throw ProcessCut() }
        runCatching(op).onFailure { if (it !is ProcessCut) throw it }
        d.beforeChange = {}
    }

    private fun assertArmed(d: FakeGuardDevice, records: LoggedRecords, why: String) {
        assertEquals(why, PERMISSION_POLICY_PROMPT, d.policy)
        assertEquals(why, PERMISSION_POLICY_PROMPT, records.record?.priorPolicy)
        assertEquals(why, setOf("com.kiosk"), d.uninstallBlocked)
        assertEquals(why, setOf(appsControl, windows, unknownSources, reset), d.restrictions)
        assertNull(why, d.fixed[KioskGuard.pair("com.kiosk", bgLoc)])
    }

    private fun assertDisarmed(d: FakeGuardDevice, records: LoggedRecords, why: String) {
        assertEquals(why, PERMISSION_POLICY_PROMPT, d.policy)
        assertTrue(why, d.uninstallBlocked.isEmpty())
        assertTrue(why, d.restrictions.isEmpty())
        assertNull(why, d.fixed[KioskGuard.pair("com.kiosk", bgLoc)])
        assertNull(why, records.record)
    }
}
