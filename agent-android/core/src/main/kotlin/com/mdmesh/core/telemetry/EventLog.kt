package com.mdmesh.core.telemetry

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import com.mdmesh.proto.EventType
import com.mdmesh.proto.TelemetryEventDto
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonUnquotedLiteral
import javax.inject.Inject
import javax.inject.Singleton

/** Drain/restore contract for buffered events, so the Android-free sync logic (and tests) don't
 *  depend on the persistent store. Implemented by [EventLog]. */
interface EventSink {
    fun record(type: String, detail: String? = null)
    /** Take the oldest [max] events for the check-in about to run. */
    fun drain(max: Int = EventLog.OLD_SERVER_EVENTS): List<TelemetryEventDto>
    fun restore(events: List<TelemetryEventDto>)
    /**
     * The check-in carrying the last [drain] succeeded, and the server consumed the first [accepted] of its events
     * (protocol 1.12 `eventsAccepted`; null from an older server, which keeps the first [EventLog.OLD_SERVER_EVENTS]).
     * The rest go out again on the next check-in.
     */
    fun delivered(accepted: Int? = null) {}
}

/**
 * Persistent buffer of device lifecycle events. SharedPreferences-backed so events survive offline
 * AND process restart. At most [CAP] events wait besides the batch a check-in is sending: past that the oldest are
 * dropped and counted in one [EventType.EVENTS_DROPPED] marker at the front, so the timeline shows the gap. Delivery
 * is at least once: a process death after the server took a batch but before [delivered] sends it again.
 * Lightweight enough to construct directly from a BroadcastReceiver (no Hilt) as well as via DI.
 */
@Singleton
class EventLog internal constructor(private val store: Store) : EventSink {

    /** Where events are kept. [put] applies all its changes in one write, visible at once, on disk later. */
    interface Store {
        fun get(key: String): String?
        fun put(vararg changes: Pair<String, String?>)
        /** Returns once everything [put] so far is on disk. */
        fun flush()
    }

    private class PrefsStore(context: Context) : Store {
        private val prefs = context.getSharedPreferences("mdm_events", Context.MODE_PRIVATE)
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(vararg changes: Pair<String, String?>) = prefs.edit {
            for ((key, value) in changes) if (value == null) remove(key) else putString(key, value)
        }

        // An empty commit(): documented to block until every outstanding apply() is written, then itself.
        override fun flush() {
            prefs.edit(commit = true) { /* Flush previously queued writes without changing any key. */ }
        }
    }

    @Inject constructor(@ApplicationContext context: Context) : this(PrefsStore(context))

    // One lock for the process, not per instance: the receivers build their own EventLog on the same prefs file
    // while the check-in drains the injected one, and a per-instance lock let their read-modify-writes interleave
    // (events lost).
    override fun record(type: String, detail: String?) = synchronized(LOCK) {
        val previous = load(KEY)
        val added = TelemetryEventDto(type, System.currentTimeMillis(), detail)
        val events = cap(previous + added)
        val cached = waiting?.takeIf { it.events === previous }
        val encoded = when {
            cached == null -> events.map(::encodeEvent)
            previous.size < CAP -> cached.encoded + encodeEvent(added)
            // cap replaces the two oldest entries with a new marker and retains the rest.
            else -> listOf(encodeEvent(events.first())) + cached.encoded.drop(2) + encodeEvent(added)
        }
        // Register apply() before the receiver returns. Android tracks these writes through process teardown.
        store.put(KEY to snapshot(events, encoded))
    }

    // drain/restore/delivered run in the check-in, off the main thread, so they wait for the disk before returning: a
    // process death right after can neither lose the batch nor send a confirmed one again. They wait outside the
    // lock, so a record() on the main thread (receivers, the kiosk) never waits for the disk; its own write stays
    // asynchronous.

    /**
     * Take the oldest [max] events for the check-in about to run; the rest wait for the next ones. The batch stays
     * stored (in flight) until [delivered] or [restore], like [com.mdmesh.core.sync.PendingResults], so a process death
     * mid-check-in sends it again rather than losing it. Whatever a dead process left in flight is older, so it goes
     * first.
     */
    override fun drain(max: Int): List<TelemetryEventDto> {
        val batch = synchronized(LOCK) {
            val all = cap(load(IN_FLIGHT) + load(KEY))
            all.take(max).also { batch ->
                store.put(IN_FLIGHT to encodeOrNull(batch), KEY to snapshot(all.drop(max)))
            }
        }
        store.flush()
        return batch
    }

    /** The check-in failed: put the drained [events] back in front of anything recorded since. */
    override fun restore(events: List<TelemetryEventDto>) {
        synchronized(LOCK) {
            store.put(KEY to snapshot(cap(events + load(KEY))), IN_FLIGHT to null)
        }
        store.flush()
    }

    override fun delivered(accepted: Int?) {
        synchronized(LOCK) {
            // An in-flight batch that can't be read is not what the check-in sent: keep its marker, never sent.
            val sent = decodeOrNull(store.get(IN_FLIGHT))
            val rest = sent?.drop((accepted ?: OLD_SERVER_EVENTS).coerceAtLeast(0)) ?: load(IN_FLIGHT)
            if (rest.isEmpty()) {
                store.put(IN_FLIGHT to null)
            } else {
                store.put(KEY to snapshot(cap(rest + load(KEY))), IN_FLIGHT to null)
            }
        }
        store.flush()
    }

    internal fun count(): Int = synchronized(LOCK) { load(IN_FLIGHT).size + load(KEY).size }

    /** Everything kept, in flight included, oldest first; for tests, which must not take a batch away. */
    @VisibleForTesting
    fun buffered(): List<TelemetryEventDto> = synchronized(LOCK) { load(IN_FLIGHT) + load(KEY) }

    /** What [key] holds; a value that can't be read becomes one [EventType.EVENTS_DROPPED] marker, not silence. */
    private fun load(key: String): List<TelemetryEventDto> {
        val raw = store.get(key)
        if (key == KEY) {
            waiting = waiting?.takeIf { it.raw == raw }
            waiting?.let { return it.events }
        }
        return decodeOrNull(raw) ?: listOf(
            TelemetryEventDto(EventType.EVENTS_DROPPED, System.currentTimeMillis(), UNREADABLE_DETAIL),
        )
    }

    /** One bounded cache shared by receivers and DI. The exact stored string guards against clears and imports. */
    private class Waiting(val raw: String, val events: List<TelemetryEventDto>, val encoded: List<JsonElement>)

    /** Prepare the remaining entries during check-in so the next receiver only serializes its new event. */
    private fun snapshot(
        events: List<TelemetryEventDto>,
        encoded: List<JsonElement> = events.map(::encodeEvent),
    ): String? {
        waiting = if (events.isEmpty()) null else Waiting(JsonArray(encoded).toString(), events, encoded)
        return waiting?.raw
    }

    companion object {
        private val LOCK = Any()
        private var waiting: Waiting? = null
        /** Buffered events. The key older agents used; kept so an upgrade sends what they buffered. */
        private const val KEY = "events"
        /** Drained for a check-in that has not been confirmed yet. */
        private const val IN_FLIGHT = "events_in_flight"
        /** Events waiting, the [EventType.EVENTS_DROPPED] marker included; also the most a check-in sends. */
        const val CAP = 500
        /**
         * What a server before protocol 1.12 keeps of a check-in's events: the first 100, the rest dropped without a
         * word. So the agent sends at most this many until a response carries `eventsAccepted`.
         */
        const val OLD_SERVER_EVENTS = 100
        /** A stored buffer that couldn't be read; counts as one dropped event. */
        const val UNREADABLE_DETAIL = "Older events dropped: the device couldn't read the ones it kept"
        private val json = Json { ignoreUnknownKeys = true }

        /** Only reuse complete objects produced by the serializer. Never insert an unescaped detail or type. */
        @OptIn(ExperimentalSerializationApi::class)
        private fun encodeEvent(event: TelemetryEventDto): JsonElement =
            JsonUnquotedLiteral(json.encodeToString(TelemetryEventDto.serializer(), event))

        /**
         * Keep the most recent [CAP] - 1 events behind one [EventType.EVENTS_DROPPED] marker counting what was dropped
         * (earlier markers' counts included), dated like the newest dropped event.
         */
        fun cap(list: List<TelemetryEventDto>): List<TelemetryEventDto> {
            if (list.size <= CAP) return list
            val dropped = list.dropLast(CAP - 1)
            val count = dropped.sumOf { if (it.type == EventType.EVENTS_DROPPED) droppedCount(it) else 1 }
            return listOf(droppedMarker(count, dropped.last().ts)) + list.takeLast(CAP - 1)
        }

        /** The marker for [count] dropped events, the newest of them at [ts]. Its detail starts with the count. */
        fun droppedMarker(count: Int, ts: Long) = TelemetryEventDto(
            EventType.EVENTS_DROPPED,
            ts,
            "$count older ${if (count == 1) "event" else "events"} dropped: the device keeps at most $CAP " +
                "while it couldn't deliver them",
        )

        /** How many events an [EventType.EVENTS_DROPPED] marker counts: 1 when its detail doesn't say. */
        fun droppedCount(marker: TelemetryEventDto): Int =
            marker.detail?.substringBefore(' ')?.toIntOrNull()?.coerceAtLeast(1) ?: 1

        fun encode(list: List<TelemetryEventDto>): String =
            json.encodeToString(ListSerializer(TelemetryEventDto.serializer()), list)

        private fun encodeOrNull(list: List<TelemetryEventDto>): String? =
            list.takeIf { it.isNotEmpty() }?.let(::encode)

        fun decode(s: String?): List<TelemetryEventDto> = decodeOrNull(s) ?: emptyList()

        /** Null when [s] holds something that can't be read. */
        private fun decodeOrNull(s: String?): List<TelemetryEventDto>? =
            if (s.isNullOrBlank()) emptyList()
            else runCatching {
                json.decodeFromString(ListSerializer(TelemetryEventDto.serializer()), s)
            }.getOrNull()
    }
}
