package com.mdmesh.policy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerUserTest {
    @Test fun `only uid range zero is the device Owner`() {
        assertTrue(OwnerUser.isCurrent(10_000))
        assertFalse(OwnerUser.isCurrent(1_010_000))
        assertFalse(OwnerUser.isCurrent(2_010_000))
    }
}
