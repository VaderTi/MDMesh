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
    suspend fun apply(pkg: String): String = try {
        require(pkg.isNotBlank() && pkg == pkg.trim()) { "Invalid package name" }
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val info = try { pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }
            catch (_: PackageManager.NameNotFoundException) { null }
        if (info == null || info.flags and ApplicationInfo.FLAG_INSTALLED == 0) ConfigOutcome.APPLIED else {
            val home = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            val keyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.let { ComponentName.unflattenFromString(it)?.packageName }
            val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
            val protected = pkg == context.packageName || kioskProtected(pkg) || pkg == home || pkg == keyboard ||
                pkg == dialer || info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
                pkg in EssentialPackages(context).reasons(listOf(pkg))
            if (protected) ConfigOutcome.failed("Protected package: $pkg") else when (val r = installs.uninstall(pkg)) {
                InstallOutcome.Success -> {
                    @Suppress("DEPRECATION")
                    val remaining = try { pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }
                        catch (_: PackageManager.NameNotFoundException) { null }
                    if (remaining != null && remaining.flags and ApplicationInfo.FLAG_INSTALLED != 0)
                        ConfigOutcome.failed("Android still reports $pkg installed") else ConfigOutcome.APPLIED
                }
                is InstallOutcome.Skipped -> ConfigOutcome.APPLIED
                is InstallOutcome.Failure -> ConfigOutcome.failed(r.reason)
            }
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        ConfigOutcome.failed(e.message ?: "Could not inspect $pkg")
    }
}
