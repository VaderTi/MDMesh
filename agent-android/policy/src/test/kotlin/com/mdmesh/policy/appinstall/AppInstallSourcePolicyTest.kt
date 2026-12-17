package com.mdmesh.policy.appinstall

import android.os.UserManager
import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.UserRestrictions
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
        assertEquals(AppInstallSourcePolicy.RESTRICTIONS.toSet(), access.blocked)
        assertEquals(PolicyOutcome.Applied, policy.setEnabled(true))
        assertTrue(access.blocked.isEmpty())
        assertEquals(PolicyOutcome.Applied, policy.release())
    }

    @Test fun `restriction set that does not stick is deferred`() {
        val access = FakeAccess(ignoredKey = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        assertTrue(AppInstallSourcePolicy(access).setEnabled(false) is PolicyOutcome.Deferred)
        assertTrue(
            access.blocked.contains(
                UserRestrictions.DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES,
            ),
        )
    }

    @Test fun `one failed restriction does not prevent applying the other`() {
        val key = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
        val access = FakeAccess(failedKey = key)
        val outcome = AppInstallSourcePolicy(access).setEnabled(false)
        assertTrue(outcome is PolicyOutcome.Failed && outcome.reason.contains(key))
        assertTrue(
            access.blocked.contains(
                UserRestrictions.DISALLOW_INSTALL_UNKNOWN_SOURCES_INCLUDING_REGISTERED_APP_STORES,
            ),
        )
    }

    @Test fun `allow is deferred while another policy still blocks a restriction`() {
        val key = UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
        val access = FakeAccess(ignoredKey = key).apply { blocked.add(key) }
        assertTrue(AppInstallSourcePolicy(access).setEnabled(true) is PolicyOutcome.Deferred)
    }

    private class FakeAccess(
        private val ignoredKey: String? = null,
        private val failedKey: String? = null,
    ) : AppInstallSourcePolicy.Access {
        val blocked = mutableSetOf<String>()
        override fun isDeviceOwnerInOwnerUser() = true
        override fun supportsRestriction() = true
        override fun setBlocked(key: String, blocked: Boolean) {
            if (key == failedKey) throw SecurityException("denied")
            if (key != ignoredKey) {
                if (blocked) this.blocked.add(key) else this.blocked.remove(key)
            }
        }
        override fun isBlockedForCurrentUser(key: String) = key in blocked
    }
}
