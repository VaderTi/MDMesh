package com.mdmesh.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowGrantTest {
    private val first = InputWindow("one/Activity", 10)

    @Test fun onlyFreshWindowsWithAnIdCanReceiveInputAfterApproval() {
        val grant = WindowGrant()
        grant.observe(first, 1)
        assertFalse(grant.allowsInput())
        grant.reset(10)
        grant.observe(first, 9)
        grant.observe(first.copy(id = -1), 11)
        assertFalse(grant.allowsInput())
        grant.observe(first, 12)
        assertTrue(grant.observe(first, 13))
        assertTrue(grant.allowsInput())
        grant.reset(null)
        assertFalse(grant.allowsInput())
    }

    @Test fun switchingAppsWindowsOrEnteringSystemUiRequiresNewApprovalEvenAfterReturn() {
        for (next in listOf(first.copy(activity = "two/Activity"), first.copy(id = 11), null)) {
            val grant = WindowGrant()
            grant.reset(10)
            grant.observe(first, 11)
            assertFalse(grant.observe(next, 12))
            grant.observe(first, 13)
            assertFalse(grant.allowsInput())
            grant.reset(14)
            grant.observe(first, 15)
            assertTrue(grant.allowsInput())
        }
    }
}
