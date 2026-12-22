package com.mdmesh.core.kiosk

import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
import android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT
import android.app.admin.DevicePolicyManager.PERMISSION_POLICY_PROMPT
import android.os.UserManager
import android.util.Log
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.core.store.InMemoryConfigStateStore
import com.mdmesh.kiosk.KioskGuardControl
import com.mdmesh.kiosk.KioskResult
import com.mdmesh.kiosk.OverlayReads
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.policy.factoryreset.FactoryResetKioskHold
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Protects kiosk apps while lock task is active. While armed it holds:
 * - `DISALLOW_APPS_CONTROL` and an uninstall block on every kiosk app;
 * - no installs from unknown sources ([KioskGuardControl.unknownSourcesRestriction]);
 * - `DISALLOW_FACTORY_RESET`, except while a wipe the admin asked for is under way ([wiping]);
 * - `DISALLOW_CREATE_WINDOWS` (no other app draws over the kiosk), unless a kiosk app has overlay access granted.
 *
 * On upgrade, releases permission states left by the former kiosk auto-grant policy.
 *
 * Every operation makes the device so and reads it back; none toggles, so each can run again any time. A [GuardRecord]
 * is saved before the device is changed and cleared only when everything is put back: a failure, or a death between
 * steps, leaves the device more locked down, never less, and the next run finishes it.
 *
 * Driven by [KioskApplier] under its lock and off the main thread. [held] and [protects] are safe from any thread.
 *
 * @param factoryResetSetting the configuration's `factoryReset` policy: true = Allow, false = Block, null = not
 *   managed.
 * @param permissionRules the `package|permission` pairs owned by the configuration and preserved during cleanup.
 * @param wiping whether a wipe is under way ([com.mdmesh.policy.factoryreset.FactoryResetWipeHold]): Factory reset is
 *   then not blocked, since some vendor recoveries refuse to format past the block.
 */
// The guard's operations, each split into the steps a test can fault one by one; its inputs are the configuration's
// settings and the device's (each its own lambda, read at the moment it decides).
@Suppress("TooManyFunctions", "LongParameterList")
class KioskGuard(
    private val control: KioskGuardControl,
    private val records: GuardRecordStore,
    private val ownPackage: String,
    private val factoryResetSetting: () -> Boolean? = { null },
    private val permissionRules: () -> Set<String> = { emptySet() },
    private val wiping: () -> Boolean = { false },
    /** Shared with the configuration's rules, the other writer of grant states ([PermissionGrantLock]). */
    private val grantLock: PermissionGrantLock = PermissionGrantLock(),
    /** The kiosk apps' overlay access ([com.mdmesh.kiosk.OverlayAccess]). No default: without it no app could draw. */
    private val overlays: OverlayReads,
    managed: ConfigStateStore = InMemoryConfigStateStore(),
    /**
     * Whether lock task is active now. A record marked releasing whose re-arm couldn't be saved still holds Factory
     * reset while the device is locked: the next process reads the older record, not what the arm set. No default:
     * a guard built without it would not hold there.
     */
    private val isLockTaskActive: () -> Boolean,
) : FactoryResetKioskHold {

    /**
     * Held while armed and lifted when kiosk ends: app control, overlays, and installs from unknown sources (blocked
     * while in kiosk). Nothing else in the agent sets them, so this admin's value before kiosk is off, and lifting them
     * restores it.
     */
    private val kioskRestrictions = KIOSK_RESTRICTIONS + control.unknownSourcesRestriction

    @Volatile
    private var cached: GuardRecord? = null

    /**
     * Guards [cached] and the record's writes against [remember], which runs outside the kiosk lock, and makes
     * [rememberIfHeld] and the disarm's Factory reset step one step each. Lock order: the configuration's lock, the
     * kiosk lock, [grantLock], then this; under it only this object's own monitor ([record]), the wipe hold's
     * ([wiping]), device calls, and the record store (which waits on its own write lock, private to it and taking no
     * other), none of which takes a lock above it.
     */
    private val recordLock = Any()
    @Volatile private var pendingSave = false

    /** A setting was [remember]ed in this process: a save from an older copy keeps it. */
    @Volatile
    private var remembered = false

    @Volatile
    private var loaded = false

    /** The last read of the record failed: unknown, not "none". */
    @Volatile
    private var unreadable = false

    /** Set while an arm runs over an unreadable record: nothing is saved (an older record must not be overwritten). */
    private var transientArm = false

    /**
     * Apps whose overlay access this process has read, and not heard change since ([overlayAccessChanged]). Any other
     * app's may have changed unseen: before this process, or while it wasn't a kiosk app.
     */
    private val accessRead: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val legacy = LegacyGrantRelease(control, managed, ownPackage, permissionRules, grantLock)

    /**
     * True while the guard holds Factory reset: Block ([FactoryResetKioskHold]): armed, and not past a disarm's Factory
     * reset step, unless the device is locked (a record marked releasing then means a re-arm wasn't saved).
     */
    override fun held(): Boolean = record()?.let { !it.releasing || isLockTaskActive() } ?: unreadable

    /**
     * Whether the guard has a record (or one that can't be read): armed, or partway through a disarm a later run
     * finishes. What [KioskApplier] decides on; [held] is only about Factory reset.
     */
    fun armed(): Boolean = record() != null || unreadable

    /** Whether [pkg] is a kiosk app the guard protects (its uninstall is blocked). */
    fun protects(pkg: String): Boolean = record()?.packages?.contains(pkg) == true

    /**
     * Arms the guard for the kiosk apps [apps] (the agent's own package left out). A guard already armed keeps what
     * it saved first and protects them as well (a kiosk switch protects both until [commit]). A step that fails is
     * reported, and the others are still made.
     */
    fun arm(apps: Set<String>): KioskResult {
        if (!control.isDeviceOwner()) return KioskResult.Unsupported
        val current = record()
        // Unreadable: the device is still protected, from a record held only for this arm (never saved over the
        // one that couldn't be read), and the failure is reported.
        transientArm = current == null && unreadable
        return try {
            armSteps(apps - ownPackage, current) // the agent protects itself (it is the Device Owner)
        } finally {
            transientArm = false
        }
    }

    private fun armSteps(target: Set<String>, current: GuardRecord?): KioskResult {
        val failures = mutableListOf<String>()
        if (transientArm) failures += RECORD_NOT_READ
        val rec = current?.let { it.copy(packages = it.packages + target, releasing = false) } ?: firstRecord(target)
        // Saved before the device is changed; a re-arm that changes nothing writes nothing.
        val needsSave = rec != current || pendingSave
        if (!transientArm && needsSave && !save(rec)) failures += RECORD_NOT_SAVED
        if (current == null) info("armed for ${rec.packages}; permission policy was ${rec.priorPolicy}")
        val permissionFailures = mutableListOf<String>()
        if (transientArm) stopAutoGrant(null, permissionFailures) else migrateKioskPermissions(rec, permissionFailures)
        failures += permissionFailures
        setUninstallBlocked(rec.packages, true, failures)
        kioskRestrictions.forEach { setRestriction(it, held(it, rec.packages), failures) }
        if (!wiping()) setRestriction(FACTORY_RESET, true, failures)
        return result(failures)
    }

    /**
     * The device is now in the kiosk of [apps]: stop protecting apps of a kiosk it has left (a switch). Whatever
     * can't be released stays protected, and is released at the next commit or the disarm.
     */
    fun commit(apps: Set<String>): KioskResult {
        val rec = record()
        val kiosk = apps - ownPackage
        val gone = rec?.packages.orEmpty() - kiosk
        if (rec == null || gone.isEmpty() || !control.isDeviceOwner()) return KioskResult.Ok
        val failures = mutableListOf<String>()
        val kept = gone.filterNot { pkg -> control.setUninstallBlocked(pkg, false) }.toSet()
        kept.forEach { failures += "$it's uninstall block could not be lifted" }
        val packages = rec.packages - gone + kept
        if (!save(rec.copy(packages = packages))) failures += RECORD_NOT_SAVED
        // The kiosk's own apps: an old app still protected (its block stuck) mustn't keep overlays open.
        setRestriction(CREATE_WINDOWS, held(CREATE_WINDOWS, kiosk), failures)
        return result(failures)
    }

    /** Whether a kiosk restriction is held for the kiosk apps [apps]: all are, overlays only while none needs them. */
    private fun held(restriction: String, apps: Set<String>): Boolean =
        restriction != CREATE_WINDOWS || !overlaysAllowed(apps)

    /**
     * Whether a kiosk app has overlay access. The restriction blinds the read, so when an app's access may have changed
     * unseen (not read in this process since its last change: also an app that joins the kiosk) and the guard holds it,
     * it is lifted for one read. The caller sets it back unless access is granted: a lift app ops hasn't applied in
     * time reads "denied".
     */
    private fun overlaysAllowed(apps: Set<String>): Boolean {
        if (overlays.grantedToAny(apps)) return true
        val unread = apps.filter(accessRead::add)
        return unread.isNotEmpty() && control.holdsRestriction(CREATE_WINDOWS) == true &&
            overlays.requestedByAny(unread) && control.setRestriction(CREATE_WINDOWS, false) && liftApplied() &&
            overlays.grantedToAny(apps)
    }

    /** App ops applies a restriction's change after the call returns: waits for it, at most [LIFT_WAIT_MS]. */
    private fun liftApplied(): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIFT_WAIT_MS)
        while (overlays.restricted() && System.nanoTime() < end) Thread.sleep(LIFT_POLL_MS)
        return !overlays.restricted()
    }

    /**
     * [pkg]'s overlay access changed: read again when it is next a kiosk app's. True when it is one now, for a run to
     * read it. A change naming no app (null: the guard's own lift, or any restriction moving) is not one.
     */
    fun overlayAccessChanged(pkg: String?): Boolean = pkg != null && run {
        accessRead -= pkg
        protects(pkg)
    }

    /**
     * Kiosk has ended: put back what the guard changed, then forget it. Call only once lock task is known to have
     * ended ([KioskApplier] checks). [alsoUnblock]: kiosk apps to unblock even when the record was lost.
     */
    fun disarm(alsoUnblock: Set<String> = emptySet()): KioskResult {
        if (!control.isDeviceOwner()) return KioskResult.Unsupported
        val rec = record()
        // Unknown (unreadable): nothing is undone yet.
        return if (rec == null && unreadable) result(listOf(RECORD_NOT_READ)) else disarmSteps(rec, alsoUnblock)
    }

    private fun disarmSteps(rec: GuardRecord?, alsoUnblock: Set<String>): KioskResult {
        val failures = mutableListOf<String>()
        val unblock = if (rec != null) {
            migrateKioskPermissions(rec, failures)
            rec.packages + alsoUnblock
        } else {
            warn("disarmed without its record")
            stopAutoGrant(null, failures)
            val blocked = blockedApps()
            if (blocked == null) failures += APPS_NOT_LISTED
            alsoUnblock + blocked.orEmpty()
        }
        setUninstallBlocked(unblock, false, failures)
        kioskRestrictions.forEach { setRestriction(it, false, failures) }
        val resetBefore = failures.size
        // One step against [rememberIfHeld], from the record as it is now: a setting remembered since the read above is
        // the one put back, and one that comes after finds Factory reset no longer held and applies itself.
        synchronized(recordLock) {
            val live = rec?.let { cached ?: it }
            factoryResetAfterKiosk(live)?.let { blocked ->
                // A wipe under way keeps it lifted; its own end re-applies the configuration.
                if (!(blocked && wiping())) setRestriction(FACTORY_RESET, blocked, failures)
            }
            // Factory reset is the configuration's again: from here on the guard no longer holds it, even if a later
            // step leaves the record for another run (an Allow then applies, never reported deferred on an unblocked
            // device).
            if (live != null && failures.size == resetBefore) save(live.copy(releasing = true))
        }
        // Forgotten last, and only when everything is back: otherwise the next run finishes it.
        if (failures.isEmpty() && !forget()) failures += "its record could not be cleared"
        if (failures.isEmpty()) info("disarmed")
        return result(failures)
    }

    /**
     * Outside kiosk (nothing wants the guard): disarms a guard that is armed, and also one whose record was lost but
     * whose restrictions this admin still holds. Only the guard sets [kioskRestrictions], so holding any is
     * proof the guard set them. An unreadable record is unknown: nothing is done until it can be read.
     */
    fun settleOutsideKiosk(): KioskResult {
        val armed = control.isDeviceOwner() &&
            (record() != null || unreadable || kioskRestrictions.any { control.holdsRestriction(it) == true })
        return if (armed) disarm() else KioskResult.Ok
    }

    /** Installed apps this admin blocks from uninstall (only the guard does); null when they can't be listed. */
    private fun blockedApps(): Set<String>? =
        otherApps()?.filter { control.isUninstallBlocked(it) == true }?.toSet()

    /** Stops the old policy before releasing its fixed grants, then records successful cleanup. */
    private fun migrateKioskPermissions(rec: GuardRecord, failures: MutableList<String>) {
        stopAutoGrant(rec, failures)
        if (failures.isNotEmpty() || rec.permissionsReleased) return
        val apps = control.runtimePermissionsByApp()?.filterKeys { it != ownPackage }
        if (apps == null) {
            failures += APPS_NOT_LISTED
            return
        }
        apps.forEach { (pkg, perms) ->
            grantLock.withLock {
                val rules = permissionRules()
                perms.forEach { perm ->
                    val pair = pair(pkg, perm)
                    if (pair !in rules && !releaseLegacyKioskPair(rec, pkg, perm)) {
                        failures += "$pair could not be released"
                    }
                }
            }
        }
        if (failures.isEmpty() && !save(rec.copy(permissionsReleased = true), cacheOnFailure = false)) {
            failures += RECORD_NOT_SAVED
        }
    }

    private fun releaseLegacyKioskPair(rec: GuardRecord, pkg: String, perm: String): Boolean {
        val pair = pair(pkg, perm)
        if (pair in rec.fixedBefore.orEmpty() && pair !in rec.denied) return true
        val legacyState = if (pair in rec.denied) PERMISSION_GRANT_STATE_DENIED else PERMISSION_GRANT_STATE_GRANTED
        return when (control.grantState(pkg, perm)) {
            null -> false
            legacyState -> control.setGrantState(pkg, perm, PERMISSION_GRANT_STATE_DEFAULT)
            else -> true
        }
    }

    private fun stopAutoGrant(rec: GuardRecord?, failures: MutableList<String>) {
        when (control.permissionPolicy()) {
            PERMISSION_POLICY_AUTO_GRANT -> {
                val prior = rec?.priorPolicy
                setPolicy(if (prior == PERMISSION_POLICY_AUTO_DENY) prior else PERMISSION_POLICY_PROMPT, failures)
            }
            null -> failures += "the permission policy could not be read"
        }
        if (failures.isEmpty() && !legacy.release()) failures += "legacy app permission grants could not be released"
    }

    /** What Factory reset goes back to: the configuration's setting, else what it was; null: leave it as it is. */
    private fun factoryResetAfterKiosk(rec: GuardRecord?): Boolean? = when (factoryResetSetting()) {
        false -> true
        true -> false
        null -> rec?.factoryResetBefore
    }

    private fun firstRecord(target: Set<String>): GuardRecord {
        return GuardRecord(
            priorPolicy = control.permissionPolicy() ?: PERMISSION_POLICY_PROMPT,
            packages = target,
            fixedBefore = null,
            factoryResetBefore = control.holdsRestriction(FACTORY_RESET) ?: true,
            permissionsReleased = true,
        )
    }

    /** Stops legacy auto-grant and releases the former managed baseline grants. */
    fun settleBaseline(): KioskResult {
        if (!control.isDeviceOwner()) return KioskResult.Unsupported
        val failures = mutableListOf<String>()
        stopAutoGrant(record(), failures)
        return result(failures)
    }

    private fun setPolicy(policy: Int, failures: MutableList<String>) {
        if (control.permissionPolicy() != policy && !control.setPermissionPolicy(policy)) {
            failures += "the permission policy could not be set to $policy"
        }
    }

    /** Only installed apps: an app not installed yet is protected at the arm after its install. */
    private fun setUninstallBlocked(apps: Set<String>, blocked: Boolean, failures: MutableList<String>) {
        apps.filter(::installed).filterNot { control.setUninstallBlocked(it, blocked) }
            .forEach { failures += "$it's uninstall block could not be set to $blocked" }
    }

    private fun setRestriction(key: String, on: Boolean, failures: MutableList<String>) {
        if (!control.setRestriction(key, on)) failures += "$key could not be set to $on"
    }

    private fun otherApps(): List<String>? = control.installedPackages()?.filter { it != ownPackage }

    private fun installed(pkg: String) = control.requestedRuntimePermissions(pkg) != null

    /**
     * The record, read once and then kept in memory. A read that fails leaves it unknown ([unreadable]) and is tried
     * again next time: unknown is never taken for "none" (that would overwrite the prior policy, or settle a device
     * from the wrong evidence).
     */
    private fun record(): GuardRecord? {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    runCatching { records.load() }
                        .onSuccess { cached = it; loaded = true; unreadable = false }
                        .onFailure { unreadable = true; warn("its record could not be read: $it") }
                }
            }
        }
        return cached
    }

    /** Clears the record, and only then forgets it in memory. */
    private fun forget(): Boolean = synchronized(recordLock) {
        if (!runCatching { records.clear() }.getOrDefault(false)) return false
        cached = null
        return true
    }

    /**
     * Kept in memory either way: an unsaved record still guides this process, and the failure is reported. A factory
     * reset setting [remember]ed meanwhile is kept in it, whatever the caller read before.
     */
    private fun save(rec: GuardRecord, cacheOnFailure: Boolean = true): Boolean = synchronized(recordLock) {
        if (transientArm) return false
        val kept = cached?.takeIf { it.factoryResetBefore != rec.factoryResetBefore && remembered }
            ?.let { rec.copy(factoryResetBefore = it.factoryResetBefore) } ?: rec
        if (cacheOnFailure) {
            cached = kept
            loaded = true
        }
        val saved = runCatching { records.save(kept) }.getOrDefault(false)
        if (saved || cacheOnFailure) pendingSave = !saved
        if (saved && !cacheOnFailure) {
            cached = kept
            loaded = true
        }
        return saved
    }

    /**
     * A factory reset setting that reached the device while the guard holds the block (a `policy.apply`, or a
     * document): kept in the record as the value to put back when kiosk ends, so it is applied then, not lost. A
     * configuration that manages the setting still has the last word at exit ([factoryResetAfterKiosk]). Called from
     * the policy's writers, outside the kiosk lock, so it takes the record's own lock. True only once persisted or
     * managed by the configuration: the caller reports anything else as failed, so it is sent again, never lost.
     */
    override fun remember(blocked: Boolean): Boolean = persist(blocked) || factoryResetSetting() != null

    /** Under the record's lock, so no disarm passes its Factory reset step between the check and the record. */
    override fun rememberIfHeld(blocked: Boolean): Boolean? = synchronized(recordLock) {
        when {
            held() -> remember(blocked)
            // A disarm left unfinished: the run that finishes it puts back what the record says, so it must say this.
            // Applied now only once kept, so that run can't undo it.
            record()?.releasing == true -> if (remember(blocked)) null else false
            else -> null
        }
    }

    private fun persist(blocked: Boolean): Boolean = synchronized(recordLock) {
        // No readable record (lost, or unreadable now): nothing would carry it to the exit, so it isn't kept.
        val before = record() ?: return false
        val next = before.copy(factoryResetBefore = blocked)
        remembered = true
        cached = next // first: a save merges from it
        // Not persisted: not kept in memory either, so this process acts on exactly what the record says.
        save(next).also { kept -> if (!kept) cached = before }
    }

    private fun result(failures: List<String>): KioskResult =
        if (failures.isEmpty()) {
            KioskResult.Ok
        } else {
            warn(failures.joinToString("; "))
            KioskResult.Failed("kiosk guard: ${failures.joinToString("; ")}")
        }

    private fun info(message: String) { runCatching { Log.i(TAG, message) } }

    private fun warn(message: String) { runCatching { Log.w(TAG, message) } }

    companion object {
        private const val TAG = "KioskGuard"
        private const val RECORD_NOT_SAVED = "its record could not be saved"
        private const val RECORD_NOT_READ = "its record could not be read"
        private const val APPS_NOT_LISTED = "the installed apps could not be listed"
        private const val SEPARATOR = "|"
        private const val FACTORY_RESET = UserManager.DISALLOW_FACTORY_RESET

        private const val CREATE_WINDOWS = UserManager.DISALLOW_CREATE_WINDOWS

        /** How long a lift may take to reach app ops (applied after the call returns), and how often it is read. */
        internal const val LIFT_WAIT_MS = 500L
        private const val LIFT_POLL_MS = 20L

        /** Held while armed ([held]), lifted when kiosk ends (nothing else in the agent sets them). */
        private val KIOSK_RESTRICTIONS = listOf(UserManager.DISALLOW_APPS_CONTROL, CREATE_WINDOWS)

        fun pair(pkg: String, permission: String) = "$pkg$SEPARATOR$permission"

        /** No guard: for tests and wiring that have none (not the Device Owner, nothing is done). */
        fun none() = KioskGuard(
            KioskGuardControl.None, InMemoryGuardRecordStore(), ownPackage = "", overlays = OverlayReads.None,
        ) { false }
    }
}
