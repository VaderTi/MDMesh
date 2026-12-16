package com.mdmesh.policy.appinstall

import com.mdmesh.policy.PolicyOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInstallSourcePolicyTest {
    @Test fun `only the supported Android extension can enforce this restriction`() {
        assertFalse(AppInstallSourcePolicy.supported(36, 9))
        assertFalse(AppInstallSourcePolicy.supported(37, 1))
        assertTrue(AppInstallSourcePolicy.supported(37, 2))
        assertTrue(AppInstallSourcePolicy.supported(38, 0))
    }

    @Test fun `block and allow are read back from the current user restriction`() {
        val access = FakeAccess()
        val policy = AppInstallSourcePolicy(access)
        assertEquals(PolicyOutcome.Applied, policy.setEnabled(false))
        assertTrue(access.currentlyBlocked)
        assertEquals(PolicyOutcome.Applied, policy.setEnabled(true))
        assertFalse(access.currentlyBlocked)
        assertEquals(PolicyOutcome.Applied, policy.release())
    }

    @Test fun `restriction set that does not stick is deferred`() {
        val access = FakeAccess(stick = false)
        assertTrue(AppInstallSourcePolicy(access).setEnabled(false) is PolicyOutcome.Deferred)
    }

    private class FakeAccess(private val stick: Boolean = true) : AppInstallSourcePolicy.Access {
        var currentlyBlocked = false
        override fun isDeviceOwnerInOwnerUser() = true
        override fun supportsRestriction() = true
        override fun setBlocked(blocked: Boolean) { if (stick) currentlyBlocked = blocked }
        override fun isBlockedForCurrentUser() = currentlyBlocked
    }
}
