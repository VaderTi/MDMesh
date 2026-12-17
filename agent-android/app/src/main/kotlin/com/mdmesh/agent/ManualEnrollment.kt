package com.mdmesh.agent

import android.content.Context
import android.content.Intent
import android.widget.TextView
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.EnrollmentManager
import com.mdmesh.core.sync.SyncStatus
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ManualEnrollment {
    fun enrollment(): EnrollmentManager
}

private fun manager(context: Context) =
    EntryPointAccessors.fromApplication(context, ManualEnrollment::class.java).enrollment()

internal suspend fun canConfigure(context: Context): Boolean =
    manager(context).configureBeforeEnrollment { !BootstrapActivity.isConfigurationLocked(context) }

/** Publish the code last. A missing code after a restart can be retried from the pending screen. */
internal suspend fun saveEnrollment(context: Context, server: String, token: String, target: Int): Boolean =
    withContext(Dispatchers.IO + NonCancellable) {
        manager(context).configureBeforeEnrollment {
            val tokens = AgentDataStores.stores(context).enrollTokenStore()
            check(!BootstrapActivity.isConfigurationLocked(context))
            check(ServerConfigStore(context).save(server))
            check(UserSetupState.begin(context, target))
            check(BootstrapActivity.setLocked(context, true))
            tokens.save(token)
            true
        }
    }

/** Unlock before clearing pending so an interrupted retry never strands a locked device. */
internal suspend fun recoverPendingSetup(context: Context, discardRejectedOrMissing: suspend () -> Boolean): Boolean {
    val notStarted = !UserSetupState.inFlight(context) && UserSetupState.created(context) == 0
    if (!notStarted || !UserSetupState.isPending(context) || !discardRejectedOrMissing()) return false
    check(BootstrapActivity.setLocked(context, false))
    check(UserSetupState.complete(context))
    return true
}

internal const val RETRY_ENROLLMENT = "retry_enrollment"
private const val POLL_MS = 2_000L

internal suspend fun awaitUserEnrollment(activity: UsersSetupActivity, sync: SyncStatus, status: TextView): Boolean {
    val context = activity.applicationContext
    val stores = AgentDataStores.stores(context)
    while (stores.deviceIdStore().current().isNullOrBlank()) {
        val retry = withContext(Dispatchers.IO) {
            manager(context).configureBeforeEnrollment {
                recoverPendingSetup(context) { stores.enrollTokenStore().discardRejectedOrMissing() }
            }
        }
        if (retry) {
            activity.startActivity(
                Intent(activity, BootstrapActivity::class.java).putExtra(RETRY_ENROLLMENT, true),
            )
            activity.finish()
            return false
        }
        status.setText(if (sync.lastError.value == null) R.string.users_setup_waiting
            else R.string.users_setup_enrollment_error)
        delay(POLL_MS)
    }
    return true
}
