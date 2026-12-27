package com.mdmesh.core.action

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import com.mdmesh.core.location.LocationPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class RuntimePermissionNamesTest {
    private val foreground = listOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
    private val background = "android.permission.ACCESS_BACKGROUND_LOCATION"

    @Test @Config(sdk = [28])
    fun androidNineRecognizesBackgroundRulesButOnlyGrantsForeground() {
        assertEquals((foreground + background).toSet(), LocationPermissions.NAMES)
        assertEquals(foreground, LocationPermissions.forThisDevice())
        assertNull(notificationPermission())
    }

    @Test @Config(sdk = [30])
    fun backgroundIsRequestedAfterForeground() {
        assertEquals(foreground + background, LocationPermissions.forThisDevice())
        assertNull(notificationPermission())
    }

    @Test @Config(sdk = [33])
    fun androidThirteenAddsNotificationPermission() {
        assertEquals("android.permission.POST_NOTIFICATIONS", notificationPermission())
    }
}
