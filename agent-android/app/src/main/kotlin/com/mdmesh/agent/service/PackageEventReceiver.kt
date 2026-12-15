package com.mdmesh.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import com.mdmesh.core.config.ConfigApplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.proto.EventType

/** Records app install/uninstall events into the telemetry [EventLog]. */
@AndroidEntryPoint
class PackageEventReceiver : BroadcastReceiver() {
    @Inject lateinit var configApplier: ConfigApplier

    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.data?.schemeSpecificPart
        // ACTION_PACKAGE_ADDED fires on update too; EXTRA_REPLACING distinguishes a fresh install.
        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED ->
                if (!replacing) runCatching { EventLog(context).record(EventType.APP_INSTALLED, pkg) }
            Intent.ACTION_PACKAGE_REMOVED ->
                if (!replacing) runCatching { EventLog(context).record(EventType.APP_UNINSTALLED, pkg) }
        }
        if (pkg != null && !replacing && intent.action in setOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED)) {
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    configApplier.applyAfterInstall(pkg)
                } catch (e: Exception) {
                    android.util.Log.w("PackageEventReceiver", "app access reconciliation failed for $pkg", e)
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
