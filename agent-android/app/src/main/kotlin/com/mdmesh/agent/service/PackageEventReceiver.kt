package com.mdmesh.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import dagger.hilt.android.AndroidEntryPoint
import com.mdmesh.core.sync.PackageReconcileWorker
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.EventType

/** Records app install/uninstall events into the telemetry [EventLog]. */
@AndroidEntryPoint
class PackageEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.data?.schemeSpecificPart
        // ACTION_PACKAGE_ADDED fires on update too; EXTRA_REPLACING distinguishes a fresh install.
        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        if (!context.getSystemService(UserManager::class.java).isSystemUser) {
            if (pkg != null && shouldReconcile(intent.action, replacing)) UserPermissionWorker.schedule(context, pkg)
            return
        }
        when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED ->
                if (!replacing) bestEffort { EventLog(context).record(EventType.APP_INSTALLED, pkg) }
            Intent.ACTION_PACKAGE_REMOVED ->
                if (!replacing) bestEffort { EventLog(context).record(EventType.APP_UNINSTALLED, pkg) }
        }
        if (pkg != null && shouldReconcile(intent.action, replacing)) {
            PackageReconcileWorker.schedule(context, pkg, intent.action == Intent.ACTION_PACKAGE_ADDED)
        }
    }

    private fun shouldReconcile(action: String?, replacing: Boolean): Boolean =
        action == Intent.ACTION_PACKAGE_ADDED ||
            (action == Intent.ACTION_PACKAGE_REMOVED && !replacing)
}
