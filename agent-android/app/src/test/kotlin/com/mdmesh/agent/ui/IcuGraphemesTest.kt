package com.mdmesh.agent.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android 15 recognises U+0B55 as a combining mark, so a cut before it is forbidden. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IcuGraphemesTest {
    @Test fun categoriesComeFromTheDevicesUnicode() {
        assertTrue(1 !in IcuGraphemes.ends("a\u0B55b").toList())
    }
}
