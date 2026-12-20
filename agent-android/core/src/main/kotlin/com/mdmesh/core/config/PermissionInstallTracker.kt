/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.config

import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.core.store.PermissionInstallState
import com.mdmesh.core.store.reportedRevision
import com.mdmesh.policy.AppRuntimePermissions
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigApplyResult
import com.mdmesh.proto.ConfigOutcome
import com.mdmesh.proto.PermissionOutcomes

/** All calls run under ConfigApplier's mutex. A check-in never waits for the server under that lock. */
internal class PermissionInstallTracker(
    private val store: ConfigStateStore,
    private val permissions: AppRuntimePermissions,
) {
    private fun installTime(pkg: String): Long? = runCatching { permissions.installTime(pkg) }.getOrNull()

    fun start(commandId: String?, doc: ConfigApplyPayload, result: ConfigApplyResult) {
        store.permissionInstalls = if (doc.appPermissions.isNullOrEmpty()) null else
            updated(PermissionInstallState(commandId, doc.revision), doc, result.outcomes, reported = true)
    }

    fun record(doc: ConfigApplyPayload, outcomes: Map<String, String>, reported: Boolean = false) {
        val old = store.permissionInstalls?.takeIf { it.revision == doc.revision } ?: return
        val next = updated(old, doc, outcomes, reported)
        if (next != old) store.permissionInstalls = next
    }

    private fun updated(
        old: PermissionInstallState,
        doc: ConfigApplyPayload,
        outcomes: Map<String, String>,
        reported: Boolean,
    ): PermissionInstallState {
        val times = old.installTimes.toMutableMap()
        val values = old.outcomes.toMutableMap()
        val pending = old.pending.toMutableSet()
        for (app in doc.appPermissions.orEmpty()) {
            val pkg = app.packageName
            val results = app.permissions.keys.mapNotNull { name ->
                val key = "${AppPermissionsSection.NAME}.$pkg.$name"
                outcomes[key]?.let { key to it }
            }
            if (results.isEmpty()) continue
            val stamp = observedTime(pkg, results.map { it.second })
            if (stamp == null) times.remove(pkg) else times[pkg] = stamp
            for ((key, value) in results) {
                val previous = values.put(key, value)
                if (reported || ConfigOutcome.isFailed(value) || value == AppPermissionsSection.INSTALL_PENDING) {
                    pending.remove(key)
                } else if (value != previous && old.commandId != null) pending.add(key)
            }
        }
        return old.copy(installTimes = times, outcomes = values, pending = pending)
    }

    /** A package may appear or disappear between the write and the following PackageManager lookup. */
    private fun observedTime(pkg: String, results: List<String>): Long? {
        if (AppPermissionsSection.ABSENT in results) return 0L
        val time = installTime(pkg)
        return if (time == 0L && results.any { it == ConfigOutcome.APPLIED || it == "not-requested" }) null else time
    }

    /** A pre-1.21 document has no command id. Observe future changes without rewriting existing grants. */
    private fun rememberExisting(doc: ConfigApplyPayload) {
        val rules = doc.appPermissions?.takeIf { it.isNotEmpty() } ?: return
        val times = rules.mapNotNull { app -> installTime(app.packageName)?.let { app.packageName to it } }.toMap()
        store.permissionInstalls = PermissionInstallState(null, doc.revision, installTimes = times)
    }

    /** Android may suppress implicit package broadcasts. Probe only packages with current rules. */
    fun prepare(section: AppPermissionsSection): PermissionOutcomes? {
        val doc = store.delivered ?: store.load() ?: return null
        val old = store.permissionInstalls
        return if (old?.revision == doc.revision) {
            reconcile(section, doc, old)?.report()
        } else {
            rememberExisting(doc)
            null
        }
    }

    private fun reconcile(
        section: AppPermissionsSection,
        doc: ConfigApplyPayload,
        old: PermissionInstallState,
    ): PermissionInstallState? {
        val changed = doc.appPermissions.orEmpty().map { it.packageName }.filterTo(mutableSetOf()) { pkg ->
            val time = installTime(pkg)
            time != null && time != old.installTimes[pkg]
        }
        if (changed.isEmpty()) return old
        val keys = section.entries(doc).orEmpty().filterValues { it.packageName in changed }.keys
        val outcomes = section.applyKeys(doc, keys)
        record(doc, outcomes)
        if (outcomes.values.any(ConfigOutcome::isFailed)) store.markStale()
        return store.permissionInstalls
    }

    /** A failure in a different section cannot prevent a local write, but the revision stays stale. */
    private fun PermissionInstallState.report(): PermissionOutcomes? {
        if (commandId == null || pending.isEmpty() || store.reportedRevision() != revision) return null
        val keys = pending.take(MAX_OUTCOMES).toSet()
        return PermissionOutcomes(commandId, revision, outcomes.filterKeys { it in keys })
    }

    fun acknowledge(sent: PermissionOutcomes) {
        val state = store.permissionInstalls ?: return
        if (state.commandId != sent.commandId || state.revision != sent.revision) return
        val accepted = sent.outcomes.filter { (key, value) -> state.outcomes[key] == value }
        store.permissionInstalls = state.copy(pending = state.pending - accepted.keys)
    }

    private companion object {
        // Leave room for command results and telemetry in the same check-in.
        const val MAX_OUTCOMES = 512
    }
}
