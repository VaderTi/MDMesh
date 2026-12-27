package com.mdmesh.core.store

import android.os.Debug
import android.os.SystemClock
import com.mdmesh.core.install.DownloadSweep
import com.mdmesh.core.sync.PendingResults
import com.mdmesh.core.telemetry.EventLog
import com.mdmesh.proto.AgentPerformanceReport
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class PerformanceSnapshot(
    val samples: Int = 0,
    val lastMs: Long? = null,
    val averageMs: Long? = null,
    val p95Ms: Long? = null,
    val stateMs: Long? = null,
    val telemetryMs: Long? = null,
    val locationMs: Long? = null,
    val vpnMs: Long? = null,
    val httpMs: Long? = null,
    val successes: Int = 0,
    val failures: Int = 0,
    val coalesced: Int = 0,
    val reconnects: Int = 0,
    val vpnRestores: Int = 0,
    val lastError: String? = null,
    val pssBytes: Long? = null,
    val apkBytes: Long? = null,
    val results: Int? = null,
    val events: Int? = null,
)

/** Local only. No command, endpoint, exception text or device identifiers. */
@Singleton
class AgentPerformance internal constructor(private val clock: () -> Long) {
    @Inject constructor() : this(SystemClock::elapsedRealtime)

    enum class Phase { STATE, TELEMETRY, LOCATION, VPN, HTTP }
    enum class Counter { SUCCESS, FAILURE, COALESCED, RECONNECT, VPN_RESTORE }

    private val durations = ArrayDeque<Long>(WINDOW)
    private val phases = mutableMapOf<Phase, Long>()
    private val minutes = ArrayDeque<Minute>()
    private var lastError: String? = null
    private class Minute(val time: Long) {
        val totals = IntArray(Counter.entries.size)
    }

    private fun expire(now: Long) {
        while (minutes.isNotEmpty() && minutes.first().time <= now - DAY_MINUTES) minutes.removeFirst()
    }

    @Synchronized
    fun count(counter: Counter) {
        val now = TimeUnit.MILLISECONDS.toMinutes(clock())
        expire(now)
        if (minutes.lastOrNull()?.time != now) minutes.addLast(Minute(now))
        minutes.last().totals[counter.ordinal]++
    }

    @Synchronized
    internal fun success(elapsedMs: Long) {
        if (durations.size == WINDOW) durations.removeFirst()
        durations.addLast(elapsedMs)
        count(Counter.SUCCESS)
    }

    @Synchronized
    internal fun failure(error: Throwable) {
        lastError = error.javaClass.simpleName
        count(Counter.FAILURE)
    }

    @Synchronized
    fun record(phase: Phase, elapsedMs: Long) {
        phases[phase] = elapsedMs
    }

    inline fun <T> measure(phase: Phase, action: () -> T): T {
        val started = System.nanoTime()
        return try {
            action()
        } finally {
            record(phase, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        }
    }

    @Synchronized
    internal fun reset() {
        minutes.clear()
        durations.clear()
        phases.clear()
        lastError = null
    }

    @Synchronized
    internal fun snapshot(): PerformanceSnapshot {
        expire(TimeUnit.MILLISECONDS.toMinutes(clock()))
        val sorted = durations.sorted()
        fun total(counter: Counter) = minutes.sumOf { it.totals[counter.ordinal] }
        return PerformanceSnapshot(
            samples = sorted.size,
            lastMs = durations.lastOrNull(),
            averageMs = if (sorted.isEmpty()) null else sorted.sum() / sorted.size,
            p95Ms = sorted.getOrNull((sorted.size * PERCENTILE - 1).floorDiv(PERCENT_SCALE)),
            stateMs = phases[Phase.STATE],
            telemetryMs = phases[Phase.TELEMETRY],
            locationMs = phases[Phase.LOCATION],
            vpnMs = phases[Phase.VPN],
            httpMs = phases[Phase.HTTP],
            successes = total(Counter.SUCCESS),
            failures = total(Counter.FAILURE),
            coalesced = total(Counter.COALESCED),
            reconnects = total(Counter.RECONNECT),
            vpnRestores = total(Counter.VPN_RESTORE),
            lastError = lastError,
        )
    }

    /** Numeric allowlist only. Resource usage and diagnostic details stay behind local approval. */
    fun report(): AgentPerformanceReport = snapshot().let {
        AgentPerformanceReport(
            samples = it.samples,
            successes = it.successes,
            failures = it.failures,
            coalesced = it.coalesced,
            reconnects = it.reconnects,
            vpnRestores = it.vpnRestores,
            lastMs = it.lastMs,
            averageMs = it.averageMs,
            p95Ms = it.p95Ms,
            stateMs = it.stateMs,
            telemetryMs = it.telemetryMs,
            locationMs = it.locationMs,
            vpnMs = it.vpnMs,
            httpMs = it.httpMs,
        )
    }

    private companion object {
        const val WINDOW = 128
        const val DAY_MINUTES = 24 * 60L
        const val PERCENTILE = 95
        const val PERCENT_SCALE = 100
    }
}

/** Read resources only on an approved, off-main diagnostics request. */
class PerformanceReport @Inject constructor(
    private val performance: AgentPerformance,
    private val pending: PendingResults,
    private val events: EventLog,
) {
    internal fun read(cacheDir: File) = performance.snapshot().copy(
        pssBytes = runCatching { Debug.getPss() * BYTES_PER_KIB }.getOrNull(),
        apkBytes = runCatching { DownloadSweep.bytes(cacheDir) }.getOrNull(),
        results = runCatching { pending.count() }.getOrNull(),
        events = runCatching { events.count() }.getOrNull(),
    )

    internal fun reset() = performance.reset()

    private companion object {
        const val BYTES_PER_KIB = 1024L
    }
}
