package com.mdmesh.agent

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Looper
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
    private fun awaitUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for setup UI", condition())
    }

    private fun awaitReady(activity: BootstrapActivity) {
        val field = BootstrapActivity::class.java.getDeclaredField("ready").apply { isAccessible = true }
        awaitUi { field.getBoolean(activity) }
    }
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

    @Test fun scannerAllowsRotationDuringEnrollment() {
        val controller = Robolectric.buildActivity(BootstrapActivity::class.java).apply {
            get().configurationAvailable = { true }
        }.setup()
        try {
            val activity = controller.get()
            awaitReady(activity)
            views(activity.window.decorView).filterIsInstance<Button>()
                .first { it.text == activity.getString(R.string.bootstrap_scan) }.performClick()
            val intent = shadowOf(activity).nextStartedActivityForResult.intent
            assertFalse(intent.getBooleanExtra(com.google.zxing.client.android.Intents.Scan.ORIENTATION_LOCKED, true))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun unreachableServerKeepsConfigurationUnlockedAndAllowsRetry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(BootstrapActivity.LOCK_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java)).setDeviceOwner(AdminReceiver.componentName(app))
        val controller = Robolectric.buildActivity(BootstrapActivity::class.java).apply {
            get().configurationAvailable = { true }
        }.setup()
        try {
            val activity = controller.get()
            awaitReady(activity)
            activity.checkServer = { ServerReachability.Result.UNREACHABLE }
            val setValues = BootstrapActivity::class.java.getDeclaredMethod(
                "setValues", String::class.java, String::class.java,
            )
            setValues.isAccessible = true
            setValues.invoke(activity, "https://mdm.example.com", "secret")
            val all = views(activity.window.decorView)
            fun text(resource: Int) = all.filterIsInstance<TextView>().first { it.text == activity.getString(resource) }
            (text(R.string.bootstrap_next) as Button).performClick()
            awaitUi { all.filterIsInstance<TextView>().any {
                it.text == activity.getString(R.string.bootstrap_network_unreachable)
            } }
            assertTrue(visible(text(R.string.bootstrap_network_unreachable)))
            assertTrue(visible(text(R.string.bootstrap_network_retry)))
            assertFalse(visible(text(R.string.bootstrap_users_step_title)))
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))
            activity.checkServer = { ServerReachability.Result.AVAILABLE }
            (text(R.string.bootstrap_network_retry) as Button).performClick()
            awaitUi { visible(text(R.string.bootstrap_users_step_title)) }
            assertTrue(visible(text(R.string.bootstrap_users_step_title)))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun confirmationPrecedesUserSelectionWithoutDisplayingToken() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(BootstrapActivity.LOCK_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java)).setDeviceOwner(AdminReceiver.componentName(app))
        val controller = Robolectric.buildActivity(BootstrapActivity::class.java).apply {
            get().configurationAvailable = { true }
        }.setup()
        try {
            val activity = controller.get()
            awaitReady(activity)
            activity.checkServer = { ServerReachability.Result.AVAILABLE }
            val all = views(activity.window.decorView)
            fun text(resource: Int) = all.filterIsInstance<TextView>().first { it.text == activity.getString(resource) }
            val next = text(R.string.bootstrap_next) as Button
            val usersTitle = text(R.string.bootstrap_users_step_title)
            assertTrue(visible(next))
            assertFalse(visible(usersTitle))
            assertFalse(next.isEnabled)

            val secret = "test-enrollment-token"
            val setValues = BootstrapActivity::class.java.getDeclaredMethod(
                "setValues", String::class.java, String::class.java,
            )
            setValues.isAccessible = true
            setValues.invoke(activity, "https://mdm.example.com", secret)
            assertTrue(next.isEnabled)
            assertTrue(next.performClick())
            awaitUi { visible(usersTitle) }
            assertFalse(visible(next))
            assertTrue(visible(usersTitle))
            assertTrue(visible(text(R.string.bootstrap_users_device_limit)))
            assertFalse(all.filterIsInstance<TextView>().any { visible(it) && it.text.toString().contains(secret) })
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))

            (text(R.string.bootstrap_review_next) as Button).performClick()
            assertTrue(visible(text(R.string.bootstrap_review_title)))
            assertFalse(all.filterIsInstance<TextView>().any { visible(it) && it.text.toString().contains(secret) })
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(visible(usersTitle))

            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(visible(next))
            assertFalse(visible(usersTitle))
            assertFalse(BootstrapActivity.isConfigurationLocked(activity))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
