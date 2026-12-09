package com.mdmesh.agent

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import android.content.Context
import android.os.UserManager
import org.junit.Assert.*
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
        assertTrue(UserSetupState.recordFailure(context, UserManager.USER_OPERATION_ERROR_MAX_USERS, 3))
        assertFalse(UserSetupState.inFlight(context))
        assertTrue(UserSetupState.isPending(context))
        assertEquals(UserSetupFailure(UserManager.USER_OPERATION_ERROR_MAX_USERS, 3), UserSetupState.failure(context))
        assertEquals(1, UserSetupState.created(context))
        assertTrue(UserSetupState.clearFailure(context))
        assertNull(UserSetupState.failure(context))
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
