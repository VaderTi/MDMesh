package com.mdmesh.agent

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.remote.InputInjectionService
import com.mdmesh.remote.SupportService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SupportRecoveryTest {
    @Test fun resetOnlyRemovesExplicitEnablement() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val component = ComponentName(app, InputInjectionService::class.java)
        val pm = app.packageManager
        pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0)
        repeat(2) { SupportService.disableInput(app) }
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, pm.getComponentEnabledSetting(component))
        pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0)
        SupportService.disableInput(app)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(component))
    }

    @Test fun occupiedOrClosedInboxDeclinesDelivery() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        host.setContentView(R.layout.activity_support)
        val messages = mutableListOf<Int>()
        val files = SupportFiles(host, {}) { messages.add(it) }
        assertTrue(files.receive("first", byteArrayOf(1)))
        assertFalse(files.receive("second", byteArrayOf(2)))
        assertEquals(listOf(R.string.support_pending_file), messages)
        files.close()
        assertFalse(files.receive("third", byteArrayOf(3)))
    }
}
