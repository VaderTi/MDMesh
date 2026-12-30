package com.mdmesh.remote

import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * One instance per unique session. Call onShowing only after local capture consent
 * and the first visible frame. Use elapsedRealtime for the local clock.
 * The transport must authenticate the session and bind it to a single operator.
 */
class LocalControlConsent(
    private val sessionId: String,
    private val elapsedMs: () -> Long,
) {
    enum class State { WAITING_FOR_VIDEO, VIEW_ONLY, REQUESTED, GRANTED, ENDED }

    init { require(sessionId.isNotBlank()) }

    private var state = State.WAITING_FOR_VIDEO
    private var lastFullFrame: Long? = null
    private var request = 0L
    private var grantId: UUID? = null
    private var lastSequence = 0L
    private var started = 0L

    @Synchronized
    fun current(): State {
        val now = elapsedMs()
        lastFullFrame?.let { frame ->
            if (now - frame !in 0L until FRAME_TIMEOUT_MS) {
                lastFullFrame = null
                revokeLocally()
            }
        }
        val ttl = when (state) {
            State.REQUESTED -> TimeUnit.MINUTES.toMillis(1)
            State.GRANTED -> TimeUnit.MINUTES.toMillis(GRANT_MINUTES)
            else -> return state
        }
        if (now < started || now - started >= ttl) state = State.VIEW_ONLY
        return state
    }

    @Synchronized
    fun onShowing(id: String, entireDisplay: Boolean) {
        if (id != sessionId || state == State.ENDED) return
        // Expire the old grant before refreshing, even if the watchdog was delayed.
        if (current() == State.WAITING_FOR_VIDEO || !entireDisplay) state = State.VIEW_ONLY
        lastFullFrame = if (entireDisplay) elapsedMs() else null
    }

    /** Positive, strictly increasing request numbers within this session. */
    @Synchronized
    fun requestControl(id: String, number: Long): Boolean {
        val fresh = id == sessionId && number > request
        if (!fresh || current() != State.VIEW_ONLY || lastFullFrame == null) return false
        request = number
        started = elapsedMs()
        state = State.REQUESTED
        return true
    }

    /** Only the device UI may resolve the exact request displayed to the user. */
    @Synchronized
    fun decideLocally(id: String, number: Long, allow: Boolean): Boolean {
        if (id != sessionId || number != request || current() != State.REQUESTED) return false
        grantId = if (allow) UUID.randomUUID() else null
        state = if (allow) State.GRANTED else State.VIEW_ONLY
        started = elapsedMs()
        lastSequence = 0L
        return true
    }

    @Synchronized
    fun activeGrantId(): UUID? = if (current() == State.GRANTED) grantId else null

    @Synchronized
    fun revokeLocally() {
        if (state == State.REQUESTED || state == State.GRANTED) state = State.VIEW_ONLY
    }

    /** Require the grant ID sent by the peer. Never stamp incoming gestures with the current ID. */
    @Synchronized
    fun consumeGesture(id: String, number: Long, grant: UUID, sequence: Long): Boolean {
        val fresh = id == sessionId && number == request && sequence > lastSequence
        if (!fresh || grant != activeGrantId()) return false
        lastSequence = sequence
        return true
    }

    /** Terminal on video loss, device lock, disconnect or local stop. */
    @Synchronized
    fun end() {
        state = State.ENDED
    }

    private companion object {
        // The console samples once per second. A static screen may skip a sample.
        const val FRAME_TIMEOUT_MS = 3_000L
        const val GRANT_MINUTES = 15L
    }
}
