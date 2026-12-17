package com.mdmesh.agent.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The guards read general categories from the device's own data (`android.icu`, as its iterator), not the host JVM's:
 * on Android 9 (Unicode 11), U+0B55 (a combining mark since Unicode 13) is unassigned, so a cut before it is allowed,
 * exactly as the device does it. Under the JVM's newer data the test would see a mark.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IcuGraphemes28Test {
    @Test fun categoriesComeFromTheDevicesUnicode() {
        assertTrue(1 in IcuGraphemes.ends("aࢅb").toList())
    }
}
