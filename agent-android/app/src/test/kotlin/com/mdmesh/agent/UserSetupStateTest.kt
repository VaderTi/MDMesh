package com.mdmesh.agent

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import android.content.Context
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
        assertTrue(UserSetupState.clearInFlight(context))
        assertFalse(UserSetupState.inFlight(context))
    }

    @Test fun existingUsersReduceTheNumberToCreate() {
        assertEquals(1, UserSetupPlan.missing(2, 1))
        assertEquals(0, UserSetupPlan.missing(2, 3))
        assertEquals(2, UserSetupPlan.missing(2, 0))
    }

}
