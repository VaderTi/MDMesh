package com.mdmesh.agent

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.mdmesh.devicepolicy.commitChanges
import android.os.UserManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UserSetupStateTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun reset() {
        context.getSharedPreferences("mdm_user_setup", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun failedSynchronousWritesAreReportedAndBlockRetries() {
        val prefs = context.getSharedPreferences("mdm_user_setup", Context.MODE_PRIVATE)
        val failedEditor = object : SharedPreferences.Editor by prefs.edit() {
            override fun commit() = false
        }
        val failingStore = object : SharedPreferences by prefs {
            override fun edit() = failedEditor
        }
        assertFalse(failingStore.commitChanges { putBoolean("pending", true) })
        assertFalse(UserSetupState.finishAttempt(context, failedEditor))
        assertTrue(UserSetupState.inFlight(context))
    }

    @Test fun onlyAnIncompleteSetupCanBeRetried() = runBlocking {
        assertTrue(UserSetupState.begin(context, 1))
        assertTrue(BootstrapActivity.setLocked(context, true))
        assertFalse(recoverPendingSetup(context) { false })
        assertTrue(BootstrapActivity.isConfigurationLocked(context))
        assertTrue(UserSetupState.isPending(context))
        assertTrue(recoverPendingSetup(context) { true })
        assertFalse(BootstrapActivity.isConfigurationLocked(context))
        assertFalse(UserSetupState.isPending(context))
        assertFalse(recoverPendingSetup(context) { error("already completed") })
    }

    @Test fun interruptedUserCreationNeverUnlocksRegistration() = runBlocking {
        assertTrue(UserSetupState.begin(context, 2))
        assertTrue(BootstrapActivity.setLocked(context, true))
        assertTrue(UserSetupState.markInFlight(context))
        assertFalse(recoverPendingSetup(context) { error("user operation in flight") })
        assertTrue(UserSetupState.markCreated(context))
        assertFalse(recoverPendingSetup(context) { error("user already created") })
        assertTrue(BootstrapActivity.isConfigurationLocked(context))
    }

    @Test fun targetAndPendingSurviveUntilCompletion() {
        assertTrue(UserSetupState.begin(context, 2))
        assertEquals(2, UserSetupState.target(context))
        assertTrue(UserSetupState.isPending(context))
        assertTrue(UserSetupState.complete(context))
        assertFalse(UserSetupState.isPending(context))
    }

    @Test fun inFlightMarkerSurvivesUntilCleared() {
        assertTrue(UserSetupState.begin(context, 2))
        assertTrue(UserSetupState.markInFlight(context))
        assertTrue(UserSetupState.inFlight(context))
        assertTrue(UserSetupState.markCreated(context))
        assertFalse(UserSetupState.inFlight(context))
        assertEquals(1, UserSetupState.created(context))
    }

    @Test fun confirmedFailureIsSavedWithoutAnInFlightMarker() {
        assertTrue(UserSetupState.begin(context, 5))
        assertTrue(UserSetupState.markInFlight(context))
        assertTrue(UserSetupState.markCreated(context))
        assertTrue(UserSetupState.markInFlight(context))
        assertTrue(UserSetupFailure.record(context, UserManager.USER_OPERATION_ERROR_MAX_USERS, 3))
        assertFalse(UserSetupState.inFlight(context))
        assertTrue(UserSetupState.isPending(context))
        assertEquals(UserSetupFailure(UserManager.USER_OPERATION_ERROR_MAX_USERS, 3), UserSetupFailure.read(context))
        assertEquals(1, UserSetupState.created(context))
        assertTrue(UserSetupFailure.clear(context))
        assertNull(UserSetupFailure.read(context))
        assertEquals(1, UserSetupState.created(context))
    }

    @Test fun onlyKnownPlatformFailuresPermitRetry() {
        assertTrue(UserSetupPlan.isConfirmedFailure(UserManager.USER_OPERATION_ERROR_MAX_USERS))
        assertTrue(UserSetupPlan.isConfirmedFailure(UserManager.USER_OPERATION_ERROR_LOW_STORAGE))
        assertFalse(UserSetupPlan.isConfirmedFailure(UserManager.USER_OPERATION_ERROR_UNKNOWN))
    }

    @Test fun existingUsersReduceTheNumberToCreate() {
        assertEquals(1, UserSetupPlan.missing(2, 1))
        assertEquals(0, UserSetupPlan.missing(2, 3))
        assertEquals(2, UserSetupPlan.missing(2, 0))
        assertEquals(30, UserSetupPlan.missing(31, 1))
        assertEquals(0, UserSetupPlan.missing(31, 31))
    }

    @Test fun targetIsLimitedTo31AdditionalUsers() {
        assertTrue(UserSetupPlan.isValidTarget(0))
        assertTrue(UserSetupPlan.isValidTarget(31))
        assertFalse(UserSetupPlan.isValidTarget(-1))
        assertFalse(UserSetupPlan.isValidTarget(32))
    }

    @Test fun invalidTargetDoesNotStartSetup() {
        assertThrows(IllegalArgumentException::class.java) { UserSetupState.begin(context, 32) }
        assertFalse(UserSetupState.isPending(context))
    }

}
