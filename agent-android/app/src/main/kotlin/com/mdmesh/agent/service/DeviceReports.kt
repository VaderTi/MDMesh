package com.mdmesh.agent.service

import android.content.Intent
import android.net.ConnectivityManager
import com.mdmesh.core.sync.CheckInCoordinator.Trigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Service main thread. A burst produces one report of the latest state; never cancel a running check-in. */
internal class DeviceReports(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val activeNetwork: () -> Long?,
    private val send: suspend (Trigger) -> Unit,
) {
    private var network = activeNetwork()
    private var pending: Trigger? = null
    private var job: Job? = null

    @Suppress("DEPRECATION")
    fun receive(action: String?, initialSticky: Boolean) {
        if (initialSticky) return
        when (action) {
            ConnectivityManager.CONNECTIVITY_ACTION -> networkChanged()
            Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED, Intent.ACTION_BATTERY_LOW ->
                enqueue(Trigger.POWER)
        }
    }

    fun networkChanged() {
        val current = activeNetwork()
        if (current != network) {
            network = current
            if (current != null) enqueue(Trigger.NETWORK)
        }
    }

    private fun enqueue(trigger: Trigger) {
        if (!enabled()) return
        if (pending != Trigger.NETWORK) pending = trigger
        if (job?.isActive == true) return
        job = scope.launch {
            delay(SETTLE_MS)
            while (pending != null) {
                val next = checkNotNull(pending)
                pending = null
                if (enabled() && activeNetwork() != null) send(next)
                delay(COOLDOWN_MS)
            }
        }
    }

    private companion object {
        const val SETTLE_MS = 2_000L
        const val COOLDOWN_MS = 30_000L
    }
}
