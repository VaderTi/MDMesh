package com.mdmesh.agent

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.agent.di.AgentModule
import com.mdmesh.core.sync.LocalNetworkAccess
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalNetworkAccessTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val handle = AgentModule.provideDpmHandle(app)
    private val access = LocalNetworkAccess(app, handle)
    private val permission = Manifest.permission.ACCESS_LOCAL_NETWORK

    private fun policy() = handle.dpm.getPermissionGrantState(handle.admin, app.packageName, permission)

    @Test fun olderAndroidDoesNotRequestALanGrant() {
        shadowOf(handle.dpm).setDeviceOwner(handle.admin)
        shadowOf(app).denyPermissions(permission)
        access.ensure()
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, policy())
    }

    @Test fun olderAndroidLeavesExistingPolicyUntouched() {
        shadowOf(handle.dpm).setDeviceOwner(handle.admin)
        handle.dpm.setPermissionGrantState(
            handle.admin, app.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED,
        )
        access.ensure()
        assertEquals(DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED, policy())
    }
}
