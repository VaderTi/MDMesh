package com.mdmesh.agent

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mdmesh.proto.ProtocolJson
import com.mdmesh.proto.TelemetrySnapshot
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Collect and encode only. The instrumentation output contains no payloads, coordinates or identifiers. */
class TelemetryProfileTest {
    @Test fun profileCollectors() = runBlocking(Dispatchers.IO) {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext.applicationContext
        val access = EntryPointAccessors.fromApplication(context, TelemetryProfileAccess::class.java)
        val state = access.state()
        val performance = access.performance()
        val telemetry = access.telemetry()
        val results = Bundle()
        val timings = mutableMapOf<String, MutableList<Long>>()
        fun sample(stage: String, start: Long) {
            timings.getOrPut(stage) { mutableListOf() }.add(SystemClock.elapsedRealtimeNanos() - start)
        }
        repeat(SAMPLES + 1) { index ->
            val start = SystemClock.elapsedRealtimeNanos()
            val previous = performance.report()
            val stateStart = SystemClock.elapsedRealtimeNanos()
            checkNotNull(state.snapshot())
            sample("state", stateStart)
            val collect = SystemClock.elapsedRealtimeNanos()
            val snapshot = checkNotNull(telemetry.snapshot()).copy(performance = previous)
            sample("telemetry", collect)
            val encode = SystemClock.elapsedRealtimeNanos()
            val encoded = ProtocolJson.json.encodeToString(TelemetrySnapshot.serializer(), snapshot)
            check(encoded.isNotEmpty())
            sample("encode", encode)
            sample("total", start)
            if (index == 0) {
                results.putLong("cold_us", TimeUnit.NANOSECONDS.toMicros(timings.getValue("total").single()))
                timings.clear()
            }
        }
        for ((stage, times) in timings) {
            times.sort()
            results.putLong("${stage}_median_us", TimeUnit.NANOSECONDS.toMicros(times[(SAMPLES - 1) / 2]))
            results.putLong("${stage}_p95_us", TimeUnit.NANOSECONDS.toMicros(times[SAMPLES * 95 / 100 - 1]))
        }
        results.putLong("pss_kib", Debug.getPss())
        results.putInt("samples", SAMPLES)
        runner.sendStatus(0, results)
    }

    private companion object {
        const val SAMPLES = 40
    }
}
