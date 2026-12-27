package com.mdmesh.devicepolicy

import org.junit.Assert.assertEquals
import org.junit.Test

class BestEffortTest {
    @Test fun failureDoesNotRetryOrBlockLaterEffects() {
        val calls = mutableListOf<String>()
        bestEffort {
            calls.add("first")
            error("optional effect failed")
        }
        bestEffort { calls.add("second") }
        assertEquals(listOf("first", "second"), calls)
    }
}
