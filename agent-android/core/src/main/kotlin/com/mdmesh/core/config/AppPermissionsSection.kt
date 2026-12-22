package com.mdmesh.core.config

import com.mdmesh.core.command.handlers.permissionOrder
import com.mdmesh.core.install.PendingInstalls
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.AppPermissionOutcome
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.policy.PermissionGrantLock
import com.mdmesh.proto.ConfigAppPermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigOutcome

/**
 * Per-app runtime permission rules, one outcome key per pair (`appPermissions.<package>.<permission>`). An omitted
 * section (an older server) leaves every rule alone; an explicit empty one releases them. The record is
 * [ConfigStateStore.activeAppPermissions], which the kiosk guard also reads.
 *
 * @param grantLock shared with the kiosk guard, the other writer of grant states ([PermissionGrantLock]).
 * @param installs the apps this check-in installs: a rule for one not installed yet is [INSTALL_PENDING], not failed.
 */
class AppPermissionsSection(
    private val store: ConfigStateStore,
    private val appPermissions: AppRuntimePermissions,
    private val grantLock: PermissionGrantLock,
    private val installs: PendingInstalls,
) : KeyedSection<AppPermissionsSection.Rule>(NAME) {
    internal val installTracker = PermissionInstallTracker(store, appPermissions)

    data class Rule(val packageName: String, val permission: String, val state: String)

    override fun entries(doc: ConfigApplyPayload): Map<String, Rule>? = doc.appPermissions?.let(::rulesOf)

    override fun apply(run: SectionRun) {
        if (run.doc.appPermissions == null) return
        val released = store.releasedAppPermissions
        if (released.isNotEmpty()) {
            val priorKeys = run.previous.flatMapTo(run.unreleased.toMutableSet()) { entries(it).orEmpty().keys }
            val retained = released.intersect(priorKeys)
            if (retained != released) store.releasedAppPermissions = retained
        }
        super.apply(run)
    }

    /** A state this agent doesn't know (a newer server's) is unsupported, never applied as something else. */
    override fun set(key: String, entry: Rule): String =
        if (entry.state != AppRuntimePermissions.GRANT && entry.state != AppRuntimePermissions.DENY) {
            ConfigOutcome.UNSUPPORTED
        } else {
            val outcome = grantLock.withLock {
                if (key in store.releasedAppPermissions) store.releasedAppPermissions -= key
                appPermissions.set(entry.packageName, entry.permission, entry.state)
            }
            val onItsWay = outcome == AppPermissionOutcome.NotInstalled && entry.packageName in installs
            if (onItsWay) INSTALL_PENDING else outcome.asConfigOutcome()
        }

    /** A rule's release to default, under the same lock as its write ([releasing]). */
    override fun release(key: String, entry: Rule?): String? = entry?.let {
        if (key in store.releasedAppPermissions) return ConfigOutcome.APPLIED
        val outcome = when (val result = appPermissions.release(it.packageName, it.permission)) {
            // A removed app or a permission dropped by an update has no policy left to release.
            AppPermissionOutcome.NotInstalled, AppPermissionOutcome.NotRequested -> ConfigOutcome.APPLIED
            // Losing owner privileges is not confirmation that the earlier policy was removed.
            AppPermissionOutcome.Unsupported -> ConfigOutcome.failed("cannot release permission without owner access")
            else -> result.asConfigOutcome()
        }
        if (outcome == ConfigOutcome.APPLIED) store.releasedAppPermissions += key
        outcome
    }

    /** The release and the record write under one hold of the lock the kiosk guard reads the record under. */
    override fun <T> releasing(block: () -> T): T = grantLock.withLock(block)

    override fun releaseOrder(entry: Rule): Int = permissionOrder(entry.permission, AppRuntimePermissions.DEFAULT)

    override fun entryOf(key: String): Rule? {
        val parts = key.removePrefix("$name.").split(".android.permission.", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return Rule(parts[0], "android.permission.${parts[1]}", AppRuntimePermissions.DEFAULT)
    }

    override fun packageOf(key: String, entry: Rule): String = entry.packageName
    override fun record(): Map<String, Rule> = rulesOf(store.activeAppPermissions)

    override fun saveRecord(record: Map<String, Rule>) {
        store.activeAppPermissions = record.values.groupBy { it.packageName }.map { (packageName, rules) ->
            ConfigAppPermissions(packageName, rules.associate { it.permission to it.state })
        }
    }

    companion object {
        const val NAME = "appPermissions"

        private fun rulesOf(entries: List<ConfigAppPermissions>): Map<String, Rule> =
            entries.flatMap { entry ->
                entry.permissions.entries.sortedBy { permissionOrder(it.key, it.value) }.map { (permission, state) ->
                    "$NAME.${entry.packageName}.$permission" to Rule(entry.packageName, permission, state)
                }
            }.toMap()

        /**
         * The document stays stale until each waiting app finishes or the server resends it.
         */
        val INSTALL_PENDING = ConfigOutcome.deferred("install pending")
        val ABSENT = ConfigOutcome.deferred("app not installed")
    }
}

private fun AppPermissionOutcome.asConfigOutcome(): String = when (this) {
    AppPermissionOutcome.Applied -> ConfigOutcome.APPLIED
    AppPermissionOutcome.Unsupported -> ConfigOutcome.UNSUPPORTED
    AppPermissionOutcome.NotRequested -> "not-requested"
    AppPermissionOutcome.NotInstalled -> AppPermissionsSection.ABSENT
    is AppPermissionOutcome.Failed -> ConfigOutcome.failed(reason)
}
