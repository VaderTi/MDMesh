package com.mdmesh.remote

import com.mdmesh.remote.LocalControlConsent.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class LocalControlConsentTest {
    private var now = 100L
    private var token = UUID.randomUUID()
    private val consent = LocalControlConsent("session") { now }

    private fun request() {
        consent.onShowing("session", true)
        assertTrue(consent.requestControl("session", 1))
    }

    private fun grant() {
        request()
        assertTrue(consent.decideLocally("session", 1, true))
        token = requireNotNull(consent.activeGrantId())
    }

    private fun advanceWithFrames(ms: Long) {
        val until = now + ms
        while (now < until) {
            now = minOf(now + 1_000L, until)
            consent.onShowing("session", true)
        }
    }

    @Test fun viewAndRequestDoNotGrantInput() {
        consent.onShowing("other", true)
        assertEquals(State.WAITING_FOR_VIDEO, consent.current())
        assertFalse(consent.requestControl("session", 1))
        request()
        assertEquals(State.REQUESTED, consent.current())
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        assertFalse(consent.decideLocally("other", 1, true))
        assertTrue(consent.decideLocally("session", 1, false))
        assertEquals(State.VIEW_ONLY, consent.current())
        assertFalse(consent.requestControl("session", 1))
        assertTrue(consent.requestControl("session", 2))
        assertFalse(consent.decideLocally("session", 1, true))
    }

    @Test fun deadlinesAreIndependentAndNotExtendedByInput() {
        request()
        advanceWithFrames(60_000)
        assertFalse(consent.decideLocally("session", 1, true))
        assertTrue(consent.requestControl("session", 2))
        advanceWithFrames(59_999)
        assertTrue(consent.decideLocally("session", 2, true))
        token = requireNotNull(consent.activeGrantId())
        advanceWithFrames(899_999)
        assertTrue(consent.consumeGesture("session", 2, token, 1))
        now++
        assertFalse(consent.consumeGesture("session", 2, token, 2))
        assertEquals(State.VIEW_ONLY, consent.current())
    }

    @Test fun staleVideoBlocksRequestsAndLocalApproval() {
        consent.onShowing("session", true)
        now += 3_000
        assertFalse(consent.requestControl("session", 1))
        request()
        now += 3_000
        assertFalse(consent.decideLocally("session", 1, true))
        consent.onShowing("session", true)
        assertFalse(consent.decideLocally("session", 1, true))
        assertTrue(consent.requestControl("session", 2))
    }

    @Test fun skippedSampleIsToleratedButGesturesAndOtherSessionsCannotRefreshVideo() {
        grant()
        now += 2_999
        assertTrue(consent.consumeGesture("session", 1, token, 1))
        consent.onShowing("other", true)
        now++
        assertFalse(consent.consumeGesture("session", 1, token, 2))
        assertNull(consent.activeGrantId())
        assertEquals(State.VIEW_ONLY, consent.current())
    }

    @Test fun delayedFrameCannotRestoreExpiredGrantBetweenWatchdogTicks() {
        grant()
        now += 3_000
        consent.onShowing("session", true)
        assertEquals(State.VIEW_ONLY, consent.current())
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        assertTrue(consent.requestControl("session", 2))
    }

    @Test fun watchdogRevokesOnClockRollbackOrSilence() {
        grant()
        now += 3_000
        assertEquals(State.VIEW_ONLY, consent.current())
        consent.onShowing("session", true)
        assertTrue(consent.requestControl("session", 2))
        now--
        assertEquals(State.VIEW_ONLY, consent.current())
        assertFalse(consent.requestControl("session", 3))
    }

    @Test fun gesturesAreBoundToSessionGrantAndSequence() {
        grant()
        assertFalse(consent.consumeGesture("other", 1, token, 2))
        assertFalse(consent.consumeGesture("session", 2, token, 2))
        assertTrue(consent.consumeGesture("session", 1, token, 2))
        assertFalse(consent.consumeGesture("session", 1, token, 2))
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        consent.revokeLocally()
        assertFalse(consent.consumeGesture("session", 1, token, 3))
        assertTrue(consent.requestControl("session", 2))
        assertTrue(consent.decideLocally("session", 2, true))
        assertFalse(consent.consumeGesture("session", 1, token, 3))
    }

    @Test fun packetsCreatedBeforeConsentCannotBeReplayedAfterGrant() {
        request()
        assertNull(consent.activeGrantId())
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        assertTrue(consent.decideLocally("session", 1, true))
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        val first = requireNotNull(consent.activeGrantId())
        assertTrue(consent.consumeGesture("session", 1, first, 1))
        consent.revokeLocally()
        assertNull(consent.activeGrantId())
        assertTrue(consent.requestControl("session", 2))
        assertTrue(consent.decideLocally("session", 2, true))
        assertFalse(consent.consumeGesture("session", 2, first, 1))
        val second = requireNotNull(consent.activeGrantId())
        assertTrue(consent.consumeGesture("session", 2, second, 1))
    }

    @Test fun singleWindowRevokesAndNeverRestoresControl() {
        grant()
        consent.onShowing("session", false)
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        assertFalse(consent.requestControl("session", 2))
        consent.onShowing("session", true)
        assertEquals(State.VIEW_ONLY, consent.current())
    }

    @Test fun lossIsTerminalEvenWithLateCallbacks() {
        grant()
        consent.end()
        consent.onShowing("session", true)
        assertFalse(consent.consumeGesture("session", 1, token, 1))
        assertFalse(consent.requestControl("session", 2))
        assertEquals(State.ENDED, consent.current())
    }
}
