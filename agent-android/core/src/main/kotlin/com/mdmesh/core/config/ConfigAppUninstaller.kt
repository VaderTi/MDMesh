/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.config

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.telecom.TelecomManager
import com.mdmesh.core.apps.EssentialPackages
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.install.InstallOutcome
import com.mdmesh.proto.ConfigOutcome
import kotlinx.coroutines.CancellationException

class ConfigAppUninstaller(private val context: Context, private val installs: InstallManager,
    private val kioskProtected: (String) -> Boolean) {
    suspend fun apply(pkg: String): String {
        return try {
            require(pkg.isNotBlank() && pkg == pkg.trim()) { "Invalid package name" }
            @Suppress("DEPRECATION")
            val info = try { context.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }
                catch (_: PackageManager.NameNotFoundException) { null }
            if (info == null || !info.isInstalled()) ConfigOutcome.APPLIED
            else if (isProtected(pkg, info)) ConfigOutcome.failed("Protected package: $pkg")
            else uninstallInstalled(pkg)
        } catch (e: CancellationException) { throw e } catch (e: SecurityException) {
            ConfigOutcome.failed(e.message ?: "Could not inspect $pkg")
        } catch (e: IllegalArgumentException) {
            ConfigOutcome.failed(e.message ?: "Could not inspect $pkg")
        } catch (e: IllegalStateException) {
            ConfigOutcome.failed(e.message ?: "Could not inspect $pkg")
        }
    }

    private fun ApplicationInfo.isInstalled() = flags and ApplicationInfo.FLAG_INSTALLED != 0

    internal fun isProtected(pkg: String, info: ApplicationInfo): Boolean {
        val home = context.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        val keyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let { ComponentName.unflattenFromString(it)?.packageName }
        val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        val systemApp = info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val essential = pkg in EssentialPackages(context).reasons(listOf(pkg))
        return pkg == context.packageName || kioskProtected(pkg) || pkg == home || pkg == keyboard ||
            pkg == dialer || systemApp || essential
    }

    private suspend fun uninstallInstalled(pkg: String) = when (val result = installs.uninstall(pkg)) {
        InstallOutcome.Success -> if (isInstalled(pkg)) {
            ConfigOutcome.failed("Android still reports $pkg installed")
        } else ConfigOutcome.APPLIED
        is InstallOutcome.Skipped -> ConfigOutcome.APPLIED
        is InstallOutcome.Failure -> ConfigOutcome.failed(result.reason)
    }

    @Suppress("DEPRECATION")
    private fun isInstalled(pkg: String): Boolean = try {
        context.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES).isInstalled()
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
