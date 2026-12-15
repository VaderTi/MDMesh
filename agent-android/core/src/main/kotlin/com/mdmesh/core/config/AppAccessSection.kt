/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.mdmesh.core.config

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.app.role.RoleManager
import android.os.Build
import android.provider.Settings
import com.mdmesh.core.apps.EssentialPackages
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.policy.PackageSuspension
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.proto.ConfigAppAccess
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigOutcome

/** Suspends installed packages outside a configuration's per-user app execution allowlist. */
class AppAccessSection(
    private val context: Context,
    private val store: ConfigStateStore,
    private val suspension: PackageSuspension,
    private val essentialPackages: EssentialPackages = EssentialPackages(context),
) : ValueSection<ConfigAppAccess>(NAME) {
    override fun desired(doc: ConfigApplyPayload): ConfigAppAccess? = doc.appAccess

    override fun set(value: ConfigAppAccess): PolicyOutcome = when {
        !value.enabled -> releaseManaged()
        value.allowedPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().isEmpty() ->
            PolicyOutcome.Failed(EMPTY_ALLOWLIST)
        !suspension.isSupported() -> PolicyOutcome.Unsupported
        else -> reconcile(value.allowedPackages.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
    }

    override fun release(): PolicyOutcome = releaseManaged()

    /** An external or MDMesh installation can add a package after config.apply; reconcile the whole local inventory. */
    override fun names(doc: ConfigApplyPayload, pkg: String): Boolean = doc.appAccess?.enabled == true
    override fun applyPackage(doc: ConfigApplyPayload, pkg: String): Map<String, String> =
        doc.appAccess?.let { mapOf(NAME to toOutcome(set(it))) }.orEmpty()

    private fun reconcile(allowed: Set<String>): PolicyOutcome {
        val inventory = runCatching {
            context.packageManager.getInstalledApplications(0)
        }.getOrElse { return PolicyOutcome.Failed("could not list installed apps: ${it.message ?: it.javaClass.simpleName}") }
        val installed = inventory.map { it.packageName }.toSet()
        val userInstalled = inventory.filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { it.packageName }.toSet()
        val candidates = userInstalled - allowed
        val protected = runCatching {
            essentialPackages.reasons(candidates).keys + activeUserCriticalApps(candidates)
        }
            .getOrElse { return PolicyOutcome.Failed("could not identify essential apps: ${it.message ?: it.javaClass.simpleName}") }
        val tracked = store.suspendedByAppAccess
        // Don't adopt a package already suspended by GrapheneOS or another policy. The ledger only records packages
        // this agent is about to manage, so disabling the feature cannot release a pre-existing suspension.
        val alreadySuspended = runCatching {
            (candidates - tracked).filterTo(mutableSetOf(), suspension::isPackageSuspended)
        }.getOrElse { return PolicyOutcome.Failed("could not inspect app suspension state: ${it.message ?: it.javaClass.simpleName}") }
        val toSuspend = (candidates - protected - alreadySuspended).sorted()
        val toResume = (tracked intersect (allowed + (installed - userInstalled) + protected)).sorted()
        val removed = tracked - installed
        // Record intended suspensions before the system call: a process death between the call and its result must
        // still leave enough evidence to resume these packages if a later policy releases them.
        store.suspendedByAppAccess = tracked + toSuspend - removed
        val resumeFailures = suspension.setSuspended(toResume, false)
        val suspendFailures = suspension.setSuspended(toSuspend, true)
        val failedResume = toResume.toSet() intersect resumeFailures
        val failedSuspend = toSuspend.toSet() intersect suspendFailures
        store.suspendedByAppAccess = ((tracked - toResume.toSet() - removed) +
            (toResume.toSet() intersect resumeFailures) + (toSuspend.toSet() - suspendFailures))
        val problems = failedSuspend + failedResume
        return if (problems.isEmpty()) PolicyOutcome.Applied
        else PolicyOutcome.Failed("Android refused package suspension changes for ${problems.sorted().joinToString()}")
    }

    private fun releaseManaged(): PolicyOutcome {
        if (!suspension.isSupported()) return if (store.suspendedByAppAccess.isEmpty()) PolicyOutcome.Applied
        else PolicyOutcome.Unsupported
        val tracked = store.suspendedByAppAccess
        val failed = suspension.setSuspended(tracked.sorted(), false)
        store.suspendedByAppAccess = tracked intersect failed
        return if (failed.isEmpty()) PolicyOutcome.Applied
        else PolicyOutcome.Failed("Android refused to resume ${failed.sorted().joinToString()}")
    }

    private fun activeUserCriticalApps(candidates: Set<String>): Set<String> {
        val pm = context.packageManager
        val active = mutableSetOf<String>()
        val home = pm.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        home?.takeIf(candidates::contains)?.let(active::add)
        val selectedInputMethod = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD,
        )?.let { ComponentName.unflattenFromString(it)?.packageName }
        selectedInputMethod?.takeIf(candidates::contains)?.let(active::add)
        val defaultDialer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(RoleManager::class.java)?.getRoleHolders(RoleManager.ROLE_DIALER).orEmpty()
        } else emptyList()
        active += defaultDialer.filter(candidates::contains)
        // Always preserve the agent's own package even if EssentialPackages' package queries fail to resolve it.
        active += context.packageName.takeIf(candidates::contains).orEmpty()
        return active
    }

    companion object {
        const val NAME = "appAccess"
        const val EMPTY_ALLOWLIST = "allowlist is empty; no packages were changed"
    }
}

private fun toOutcome(outcome: PolicyOutcome): String = when (outcome) {
    PolicyOutcome.Applied -> ConfigOutcome.APPLIED
    PolicyOutcome.Unsupported -> ConfigOutcome.UNSUPPORTED
    is PolicyOutcome.Failed -> ConfigOutcome.failed(outcome.reason)
    is PolicyOutcome.Deferred -> ConfigOutcome.deferred(outcome.reason)
}
