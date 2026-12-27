package com.mdmesh.agent

import android.app.Application
import android.content.ClipboardManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.mdmesh.core.store.DiagnosticConfiguration
import com.mdmesh.core.store.DiagnosticOperation
import com.mdmesh.core.store.DiagnosticsSnapshot
import com.mdmesh.core.store.PerformanceSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class DiagnosticsPanelTest {
    @Test fun `performance is transient and available only after approval`() = withPanel { activity, panel ->
        val card = activity.findViewById<View>(R.id.diagnostics_performance_card)
        val rows = activity.findViewById<ViewGroup>(R.id.diagnostics_performance_rows)
        fun detail(index: Int) = rows.getChildAt(index).findViewById<TextView>(R.id.diagnostics_entry_detail)
        val empty = DiagnosticsSnapshot(null, null, emptyMap(), emptyList(), reportedStale = false)
        val metrics = PerformanceSnapshot(
            samples = 12, lastMs = 101, averageMs = 123, p95Ms = 145, stateMs = 11, telemetryMs = 22,
            locationMs = null, vpnMs = 0, httpMs = 68, successes = 18, failures = 1, coalesced = 3,
            reconnects = 4, vpnRestores = 2, lastError = "IOException", pssBytes = 8192,
            apkBytes = null, results = 9, events = 15,
        )
        panel.starting()
        panel.showCode("TEST-123", 60)
        assertEquals(View.GONE, card.visibility)
        assertEquals(0, rows.childCount)
        panel.showSnapshot(empty.copy(performance = metrics))
        assertEquals(View.VISIBLE, card.visibility)
        assertEquals(4, rows.childCount)
        assertFalse(detail(0).isSaveEnabled)
        assertEquals("Latest: 101 ms · Average: 123 ms · P95: 145 ms", detail(0).text.toString())
        assertTrue("Location: —" in detail(1).text)
        assertTrue("VPN: 0 ms" in detail(1).text)
        assertTrue("IOException" in detail(1).text)
        assertEquals(activity.getString(R.string.diagnostics_performance_counts, 18, 1, 3, 4, 2), detail(2).text)
        assertTrue("Temporary APKs: —" in detail(3).text)
        assertTrue("Pending results: 9 · Events: 15" in detail(3).text)
        panel.clear(expired = true)
        assertEquals(View.GONE, card.visibility)
        assertEquals(0, rows.childCount)

        panel.showSnapshot(empty.copy(performance = PerformanceSnapshot()))
        assertFalse("IOException" in detail(1).text)
        panel.clear(expired = false)
        assertEquals(0, rows.childCount)
        panel.showSnapshot(empty)
        assertEquals(View.GONE, card.visibility)
    }

    @Test fun `access card shows the code only while waiting and lets the user retry`() = withPanel { activity, panel ->
        val request = activity.findViewById<Button>(R.id.diagnostics_request)
        val code = activity.findViewById<TextView>(R.id.diagnostics_code)
        assertTrue(request.isEnabled)
        assertEquals(View.GONE, code.visibility)

        panel.starting()
        panel.showCode("TEST-123", 60)
        assertFalse(request.isEnabled)
        assertEquals("TEST-123", code.text.toString())
        assertFalse(code.isSaveEnabled)

        panel.showFailure(R.string.diagnostics_expired)
        assertEquals("", code.text.toString())
        assertEquals(View.GONE, code.visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.diagnostics_notice).visibility)
        assertTrue(request.isEnabled)
    }

    @Test fun `approved data is grouped by tab and each operation copies its own ID`() = withPanel { activity, panel ->
        val config = activity.findViewById<View>(R.id.diagnostics_config_card)
        val commands = activity.findViewById<Button>(R.id.diagnostics_filter_commands)
        val configuration = activity.findViewById<Button>(R.id.diagnostics_filter_configuration)
        val history = activity.findViewById<ViewGroup>(R.id.diagnostics_history_rows)
        val applied = DiagnosticConfiguration(5, "abcd", mapOf("wifiRadio" to "enabled"), 2)
        panel.showSnapshot(
            DiagnosticsSnapshot(null, applied, mapOf("locationServices" to "off"), listOf(
                DiagnosticOperation(3, commandId = "42", type = "device.lock", status = "done"),
                DiagnosticOperation(2, commandId = "41", type = "device.wifi", status = "failed"),
                DiagnosticOperation(1, commandId = "40", type = "config.apply", status = "done"),
            ), reportedStale = true),
        )
        assertTrue(commands.isSelected)
        assertEquals(View.GONE, config.visibility)
        assertEquals(2, history.childCount)
        val close = activity.findViewById<ImageButton>(R.id.diagnostics_close)
        val copy = history.getChildAt(1).findViewById<ImageButton>(R.id.diagnostics_entry_copy)
        assertEquals(activity.getColor(R.color.mdm_ink), close.imageTintList?.defaultColor)
        assertEquals(activity.getColor(R.color.mdm_control_border), copy.imageTintList?.defaultColor)
        copy.performClick()
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        assertEquals("41", clipboard.primaryClip!!.getItemAt(0).text.toString())

        configuration.performClick()
        assertTrue(configuration.isSelected)
        assertEquals(View.VISIBLE, config.visibility)
        val configRows = activity.findViewById<ViewGroup>(R.id.diagnostics_config_rows)
        assertEquals(3, configRows.childCount)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.diagnostics_stale_notice).visibility)
        assertEquals(1, history.childCount)

        panel.clear(expired = false)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.diagnostics_results).visibility)
        assertEquals(0, configRows.childCount)
        assertEquals(0, history.childCount)
        assertTrue(activity.findViewById<View>(R.id.diagnostics_request).isEnabled)
    }

    private fun withPanel(check: (ComponentActivity, DiagnosticsPanel) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_MdmAgent)
        controller.setup()
        try {
            activity.setContentView(R.layout.activity_diagnostics)
            check(activity, DiagnosticsPanel(activity, DiagnosticsPresenter(activity)) {})
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
