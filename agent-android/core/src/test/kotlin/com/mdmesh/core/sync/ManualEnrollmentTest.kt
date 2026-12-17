package com.mdmesh.core.sync

import com.mdmesh.core.net.ResponseEnvelope
import com.mdmesh.core.store.EnrollTokenProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualEnrollmentTest {
    private class Tokens : EnrollTokenProvider {
        var refused: String? = null
        override suspend fun token() = "code"
        override suspend fun rejected(token: String) { refused = token }
    }

    private fun manager(
        api: FakeMdmApi,
        tokens: Tokens = Tokens(),
        status: SyncStatus = SyncStatus(),
    ) = EnrollmentManager(
        api, FakeIdentity(), tokens, FakeCapabilitySource(), NoopEventSink,
        EnrollmentEnvironment(syncStatus = status),
    )

    @Test fun `only explicit final server rejections allow replacing a code`() = runTest {
        val terminal = listOf("error.agent.token.invalid", "error.agent.token.used", "error.agent.token.expired")
        for (key in terminal + listOf("error.agent.enrollment.failed", "error.agent.token.invalid.other")) {
            val tokens = Tokens()
            val api = FakeMdmApi().apply { enrollResponse = ResponseEnvelope(status = "ERROR", message = key) }
            val result = runCatching { manager(api, tokens).ensureEnrolled() }
            assertTrue(result.exceptionOrNull() is EnrollmentException)
            assertEquals(key, if (key in terminal) "code" else null, tokens.refused)
        }
    }

    @Test fun `an in-flight enrollment prevents a competing setup from changing the server`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val manager = manager(FakeMdmApi().apply { enrollGate = gate })
        val enrollment = async(start = CoroutineStart.UNDISPATCHED) { manager.ensureEnrolled() }
        val edit = async(start = CoroutineStart.UNDISPATCHED) {
            manager.configureBeforeEnrollment { error("must not write") }
        }
        assertFalse(edit.isCompleted)
        gate.complete(Unit)
        assertEquals("srv-1", enrollment.await())
        assertFalse(edit.await())
    }

    @Test fun `a past successful check-in protects a device even when its ID is missing`() = runTest {
        val status = SyncStatus()
        val manager = manager(FakeMdmApi(), status = status)
        assertTrue(manager.configureBeforeEnrollment { true })
        status.recordSuccess()
        assertFalse(manager.configureBeforeEnrollment { error("must not write") })
    }
}
