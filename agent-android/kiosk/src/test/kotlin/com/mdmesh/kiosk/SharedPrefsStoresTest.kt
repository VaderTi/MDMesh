package com.mdmesh.kiosk

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class SharedPrefsStoresTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun `resetting the hold keeps the fault counter in the shared file`() {
        SharedPrefsFaultStore(app).write(3, 500L)
        SharedPrefsHoldStore(app).writeHeld(4L, 600L)
        val hold = SharedPrefsHoldStore(app)
        assertEquals(4L, hold.heldBoot)
        assertEquals(600L, hold.heldElapsed)
        hold.writeHeld(null, 0L)
        assertNull(SharedPrefsHoldStore(app).heldBoot)
        val faults = SharedPrefsFaultStore(app)
        assertEquals(3, faults.counter)
        assertEquals(500L, faults.lastFaultTime)
    }

    @Test fun `PIN attempts persist with their schema and can be reset`() {
        val attempts = PinAttempts(failures = 3, lastFailureAt = 42L, pinKey = "fingerprint")
        assertTrue(SharedPrefsPinAttemptStore(app).write(attempts))
        assertEquals(attempts, SharedPrefsPinAttemptStore(app).read())
        assertTrue(SharedPrefsPinAttemptStore(app).write(PinAttempts()))
        assertEquals(PinAttempts(), SharedPrefsPinAttemptStore(app).read())
    }
}
