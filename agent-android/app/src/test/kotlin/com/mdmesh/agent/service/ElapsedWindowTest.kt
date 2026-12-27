package com.mdmesh.agent.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElapsedWindowTest {
    @Test fun `a shorter overlapping wake does not cut short the active window and a wake at expiry restarts it`() {
        var elapsed = 0L
        val window = ElapsedWindow { elapsed }
        window.start(120_000)
        elapsed = 10_000
        window.start(5_000)
        elapsed = 119_999
        assertTrue(window.active())
        elapsed++
        assertFalse(window.active())
        window.start(5_000)
        assertTrue(window.active())
        elapsed += 5_000
        assertFalse(window.active())
    }

    @Test fun `grace and interactive deadlines use only elapsed time and expire at the boundary`() {
        var elapsed = 0L
        val grace = ElapsedWindow { elapsed }
        val interactive = ElapsedWindow { elapsed }
        assertFalse(grace.active())
        assertFalse(interactive.active())
        grace.start(30_000)
        interactive.start(120_000)
        elapsed = 29_999
        assertTrue(grace.active())
        elapsed++
        assertFalse(grace.active())
        assertTrue(interactive.active())
        interactive.start(120_000)
        elapsed = 120_000
        assertTrue(interactive.active())
        elapsed = 150_000
        assertFalse(interactive.active())
    }
}
