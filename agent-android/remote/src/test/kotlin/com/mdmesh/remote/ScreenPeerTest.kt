package com.mdmesh.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPeerTest {
    @Test fun onlyAnAnswerWithACandidateCanBePublished() {
        val initial = "v=0\r\na=ice-options:trickle\r\na=end-of-candidates\r\n"
        assertFalse(hasIceCandidate(initial))
        assertFalse(hasIceCandidate("a=candidate:  \r\n"))
        assertFalse(hasIceCandidate("a=other:a=candidate:1\n"))
        val candidate = "a=candidate:1 1 UDP 2122260223 192.0.2.1 5000 typ host"
        assertTrue(hasIceCandidate("v=0\r\n$candidate\r\n"))
        assertTrue(hasIceCandidate("v=0\n$candidate"))
    }
}
