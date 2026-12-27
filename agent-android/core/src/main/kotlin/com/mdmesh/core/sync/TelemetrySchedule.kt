package com.mdmesh.core.sync

import android.os.SystemClock
import com.mdmesh.core.store.ConfigStateStore
import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.AgentCheckInResponse
import com.mdmesh.proto.ConfigConnectivity
import com.mdmesh.proto.EventType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.random.Random

/** Owned by the check-in mutex. Every process starts with a full exchange to negotiate server support. */
class TelemetrySchedule internal constructor(
    private val intervalMinutes: () -> Int?,
    private val firstOffset: (Long) -> Long = { Random.nextLong(it + 1) },
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    @Inject constructor(store: ConfigStateStore) : this({ store.load()?.connectivity?.telemetryIntervalMinutes })

    private var deliveredAt: Long? = null
    private var offset: Long? = null
    private val next = MutableStateFlow<Long?>(null)
    val active: Boolean get() = next.value != null
    var requested = false
        private set

    fun request() {
        requested = true
    }

    fun defer(request: AgentCheckInRequest, compact: Boolean): Boolean {
        if (requested || request.events.any { it.type in URGENT_EVENTS }) return false
        // The active timer or next background check-in will handle a report that is already due.
        return deadline()?.let { compact || elapsed() < it } ?: false
    }

    private fun deadline(): Long? {
        val last = deliveredAt ?: return null
        val minutes = intervalMinutes()?.takeIf { it in ConfigConnectivity.TELEMETRY_MINUTES }
        return minutes?.let { last + adjustedInterval(TimeUnit.MINUTES.toMillis(it.toLong())) }
    }

    private fun adjustedInterval(interval: Long): Long {
        // Spread the first report after a fleet restart, never accumulate jitter on subsequent intervals.
        val limit = minOf(interval / SPREAD_DIVISOR, TimeUnit.MINUTES.toMillis(1))
        val spread = offset ?: firstOffset(limit).also { offset = it }
        return interval + minOf(spread, limit)
    }

    /** Re-read policy after the batch. A changed interval replaces the active timer. */
    fun schedule() { next.value = deadline() }

    /** A timer never wakes a sleeping phone. The existing heartbeat and worker cover that case. */
    suspend fun waitUntilDue(): Long {
        while (true) {
            val due = requireNotNull(next.first { it != null })
            val changed = withTimeoutOrNull(due - elapsed()) { next.first { it != due }; true }
            if (changed == null) return due
        }
    }

    /** Verify under the check-in lock. On network failure, let the existing retry mechanisms take over. */
    fun claim(due: Long): Boolean = next.compareAndSet(due, null)

    fun accepted(request: AgentCheckInRequest, response: AgentCheckInResponse) {
        requested = request.telemetryDeferred && (response.telemetryRequested || !response.telemetryIntervalSupported)
        when {
            !response.telemetryIntervalSupported -> deliveredAt = null
            request.telemetry != null -> {
                if (offset != null) offset = 0
                deliveredAt = elapsed()
            }
            !request.telemetryDeferred -> deliveredAt = null // snapshot failed, retry next time
        }
    }
}

private const val SPREAD_DIVISOR = 10

private val URGENT_EVENTS = setOf(
    EventType.USER_ADDED, EventType.USER_REMOVED, EventType.USER_STARTED, EventType.USER_STOPPED,
    EventType.USER_SWITCHED, EventType.APP_INSTALLED, EventType.APP_UNINSTALLED,
)
