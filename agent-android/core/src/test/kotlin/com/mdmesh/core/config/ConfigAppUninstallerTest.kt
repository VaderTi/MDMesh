package com.mdmesh.core.config

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.install.InstallIntegrityPolicy
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.install.InstallResultBus
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConfigAppUninstallerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val installs = InstallManager(context, InstallResultBus(), OkHttpClient(), InstallIntegrityPolicy())
    private val uninstaller = ConfigAppUninstaller(context, installs) { false }

    @Test fun `system apps are protected from configuration uninstall`() = runTest {
        install(PKG_SYSTEM, ApplicationInfo.FLAG_SYSTEM)

        assertEquals("failed: Protected package: $PKG_SYSTEM", uninstaller.apply(PKG_SYSTEM))
    }

    @Test fun `active device admin is protected from configuration uninstall`() = runTest {
        install(PKG_ADMIN, 0)
        shadowOf(context.getSystemService(DevicePolicyManager::class.java))
            .setActiveAdmin(ComponentName(PKG_ADMIN, "$PKG_ADMIN.Admin"))

        assertEquals("failed: Protected package: $PKG_ADMIN", uninstaller.apply(PKG_ADMIN))
    }

    private fun install(pkg: String, flags: Int) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    this.flags = ApplicationInfo.FLAG_INSTALLED or flags
                }
            },
        )
    }

    private companion object {
        const val PKG_SYSTEM = "com.example.system"
        const val PKG_ADMIN = "com.example.admin"
    }
}
