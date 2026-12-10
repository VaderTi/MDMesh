package com.mdmesh.agent

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.agent.admin.AdminReceiver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BootstrapActivityTest {
    private fun views(root: View): List<View> = listOf(root) +
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()

    private fun visible(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            current = current.parent as? View
        }
        return true
    }

    @Test fun unreachableServerKeepsConfigurationUnlockedAndAllowsRetry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(BootstrapActivity.LOCK_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java)).setDeviceOwner(AdminReceiver.componentName(app))
        val controller = Robolectric.buildActivity(BootstrapActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.checkServer = { ServerReachability.Result.UNREACHABLE }
            val setValues = BootstrapActivity::class.java.getDeclaredMethod("setValues", String::class.java, String::class.java)
            setValues.isAccessible = true
            setValues.invoke(activity, "https://mdm.example.com", "secret")
            val all = views(activity.window.decorView)
            fun text(resource: Int) = all.filterIsInstance<TextView>().first { it.text == activity.getString(resource) }
            (text(R.string.bootstrap_next) as Button).performClick()
            assertTrue(visible(text(R.string.bootstrap_network_unreachable)))
            assertTrue(visible(text(R.string.bootstrap_network_retry)))
            assertFalse(visible(text(R.string.bootstrap_users_step_title)))
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))
            activity.checkServer = { ServerReachability.Result.AVAILABLE }
            (text(R.string.bootstrap_network_retry) as Button).performClick()
            assertTrue(visible(text(R.string.bootstrap_users_step_title)))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun confirmationPrecedesUserSelectionWithoutDisplayingToken() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(BootstrapActivity.LOCK_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java)).setDeviceOwner(AdminReceiver.componentName(app))
        val controller = Robolectric.buildActivity(BootstrapActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.checkServer = { ServerReachability.Result.AVAILABLE }
            val all = views(activity.window.decorView)
            fun text(resource: Int) = all.filterIsInstance<TextView>().first { it.text == activity.getString(resource) }
            val next = text(R.string.bootstrap_next) as Button
            val usersTitle = text(R.string.bootstrap_users_step_title)
            assertTrue(visible(next))
            assertFalse(visible(usersTitle))
            assertFalse(next.isEnabled)

            val secret = "test-enrollment-token"
            val setValues = BootstrapActivity::class.java.getDeclaredMethod("setValues", String::class.java, String::class.java)
            setValues.isAccessible = true
            setValues.invoke(activity, "https://mdm.example.com", secret)
            assertTrue(next.isEnabled)
            assertTrue(next.performClick())
            assertFalse(visible(next))
            assertTrue(visible(usersTitle))
            assertTrue(visible(text(R.string.bootstrap_users_device_limit)))
            assertFalse(all.filterIsInstance<TextView>().any { visible(it) && it.text.toString().contains(secret) })
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))

            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(visible(next))
            assertFalse(visible(usersTitle))
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
