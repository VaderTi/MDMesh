package com.mdmesh.agent

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible
import com.mdmesh.agent.ui.Callout
import com.mdmesh.agent.ui.CalloutTone
import com.mdmesh.agent.ui.SystemBars
import com.mdmesh.agent.ui.Wordmark
import com.mdmesh.agent.ui.colorSystemBars
import com.mdmesh.agent.ui.keepingPadding
import com.mdmesh.core.store.DiagnosticsSnapshot
import com.mdmesh.core.store.PerformanceSnapshot

/** Owns the secure diagnostics screen's transient text and controls. */
internal class DiagnosticsPanel(
    private val activity: Activity,
    private val presenter: DiagnosticsPresenter,
    onRequest: () -> Unit,
) {
    private val message: TextView = activity.findViewById(R.id.diagnostics_message)
    private val code: TextView = activity.findViewById(R.id.diagnostics_code)
    private val results: View = activity.findViewById(R.id.diagnostics_results)
    private val rows = DiagnosticsRows(activity)
    private val performanceCard: View = activity.findViewById(R.id.diagnostics_performance_card)
    private val performanceRows: LinearLayout = activity.findViewById(R.id.diagnostics_performance_rows)
    private val request: Button = activity.findViewById(R.id.diagnostics_request)
    private val commands: Button = activity.findViewById(R.id.diagnostics_filter_commands)
    private val configuration: Button = activity.findViewById(R.id.diagnostics_filter_configuration)
    private val configCard: View = activity.findViewById(R.id.diagnostics_config_card)
    private val configRows: LinearLayout = activity.findViewById(R.id.diagnostics_config_rows)
    private val historyRows: LinearLayout = activity.findViewById(R.id.diagnostics_history_rows)
    private val notice = Callout(activity.findViewById(R.id.diagnostics_notice), announce = true)
    private val staleNotice = Callout(activity.findViewById(R.id.diagnostics_stale_notice))
    private var snapshot: DiagnosticsSnapshot? = null
    private var showCommands = true

    init {
        bindChrome()
        request.setOnClickListener { onRequest() }
        commands.setOnClickListener { showCommands = true; renderHistory() }
        configuration.setOnClickListener { showCommands = false; renderHistory() }
    }

    private fun bindChrome() {
        val background = ContextCompat.getColor(activity, R.color.mdm_app)
        activity.window.setBackgroundDrawable(background.toDrawable())
        activity.colorSystemBars(background)
        SystemBars.fit(activity, activity.findViewById(R.id.diagnostics_scroll), background)
        val column = activity.findViewById<View>(R.id.diagnostics_column)
        val maxWidth = activity.resources.getDimensionPixelSize(R.dimen.mdm_content_max_width)
        if (activity.resources.displayMetrics.widthPixels > maxWidth) {
            column.layoutParams = (column.layoutParams as FrameLayout.LayoutParams).apply { width = maxWidth }
        }
        Wordmark.bind(
            activity.findViewById(R.id.diagnostics_wordmark_mark),
            activity.findViewById(R.id.diagnostics_wordmark_text),
            activity.getString(R.string.brand_name),
            ContextCompat.getColor(activity, R.color.mdm_ink),
            ContextCompat.getColor(activity, R.color.mdm_secondary),
        )
        activity.findViewById<View>(R.id.diagnostics_close).setOnClickListener { activity.finish() }
        val headings = listOf(
            R.id.diagnostics_title, R.id.diagnostics_performance_title,
            R.id.diagnostics_config_title, R.id.diagnostics_history_title,
        )
        for (id in headings) {
            ViewCompat.setAccessibilityHeading(activity.findViewById(id), true)
        }
    }

    fun starting() {
        request.isEnabled = false
        showMessage(activity.getString(R.string.diagnostics_starting))
    }

    fun showCode(value: String, expiresInSeconds: Int) {
        code.text = value
        code.visibility = View.VISIBLE
        showMessage(
            activity.resources.getQuantityString(R.plurals.diagnostics_waiting, expiresInSeconds, expiresInSeconds),
        )
    }

    fun showFailure(messageRes: Int) {
        resetContent()
        showMessage(activity.getString(messageRes), CalloutTone.ALERT)
    }

    fun showSnapshot(value: DiagnosticsSnapshot) {
        showMessage(activity.getString(R.string.diagnostics_granted), CalloutTone.OK)
        code.text = ""
        code.visibility = View.GONE
        snapshot = value
        performanceCard.isVisible = value.performance != null
        rows.render(performanceRows, value.performance?.let { activity.performanceEntries(it) }.orEmpty())
        rows.render(configRows, presenter.configurations(value))
        if (value.reportedStale) {
            staleNotice.show(CalloutTone.WARN, activity.getString(R.string.diagnostics_stale))
        } else {
            staleNotice.hide()
        }
        results.visibility = View.VISIBLE
        request.visibility = View.GONE
        showCommands = true
        renderHistory()
    }

    fun clear(expired: Boolean) {
        resetContent()
        val messageRes = if (expired) R.string.diagnostics_expired else R.string.diagnostics_backgrounded
        showMessage(activity.getString(messageRes), if (expired) CalloutTone.WARN else null)
    }

    private fun resetContent() {
        code.text = ""
        code.visibility = View.GONE
        results.visibility = View.GONE
        performanceCard.visibility = View.GONE
        performanceRows.removeAllViews()
        configCard.visibility = View.GONE
        configRows.removeAllViews()
        historyRows.removeAllViews()
        staleNotice.hide()
        snapshot = null
        request.isEnabled = true
        request.visibility = View.VISIBLE
    }

    private fun showMessage(text: String, tone: CalloutTone? = null) {
        message.isVisible = tone == null
        message.text = if (tone == null) text else ""
        if (tone == null) notice.hide() else notice.show(tone, text)
    }

    private fun renderHistory() {
        val current = snapshot ?: return
        val rendered = presenter.history(current, showCommands)
        commands.text = activity.getString(
            R.string.diagnostics_filter_count, activity.getString(R.string.diagnostics_commands), rendered.commandCount,
        )
        configuration.text = activity.getString(
            R.string.diagnostics_filter_count,
            activity.getString(R.string.diagnostics_configuration),
            rendered.configurationCount,
        )
        renderFilter(commands, showCommands)
        renderFilter(configuration, !showCommands)
        configCard.isVisible = !showCommands
        rows.render(historyRows, rendered.entries.ifEmpty { listOf(DiagnosticsEntry(
            activity.getString(R.string.diagnostics_none), "",
        )) })
    }

    private fun renderFilter(button: Button, selected: Boolean) {
        button.isSelected = selected
        val background = if (selected) R.drawable.mdm_btn_filled else R.drawable.mdm_btn_outlined
        val label = if (selected) R.color.mdm_btn_filled_label else R.color.mdm_btn_label
        button.keepingPadding { button.setBackgroundResource(background) }
        button.setTextColor(ContextCompat.getColorStateList(activity, label))
    }
}

private fun Context.performanceEntries(data: PerformanceSnapshot): List<DiagnosticsEntry> {
    val missing = getString(R.string.diagnostics_performance_missing)
    fun ms(value: Long?) = value?.let { getString(R.string.diagnostics_performance_ms, it) } ?: missing
    fun size(value: Long?) = value?.let { Formatter.formatShortFileSize(this, it) } ?: missing
    return listOf(
        DiagnosticsEntry(
            getString(R.string.diagnostics_performance_samples, data.samples),
            getString(R.string.diagnostics_performance_times, ms(data.lastMs), ms(data.averageMs), ms(data.p95Ms)),
        ),
        DiagnosticsEntry(
            getString(R.string.diagnostics_performance_stages),
            getString(
                R.string.diagnostics_performance_breakdown, ms(data.stateMs), ms(data.telemetryMs),
                ms(data.locationMs), ms(data.vpnMs), ms(data.httpMs),
            ) + (data.lastError?.let { "\n" + getString(R.string.diagnostics_performance_error, it) } ?: ""),
        ),
        DiagnosticsEntry(
            getString(R.string.diagnostics_performance_period),
            getString(
                R.string.diagnostics_performance_counts, data.successes, data.failures, data.coalesced,
                data.reconnects, data.vpnRestores,
            ),
        ),
        DiagnosticsEntry(
            getString(R.string.diagnostics_performance_resources),
            getString(
                R.string.diagnostics_performance_usage, size(data.pssBytes), size(data.apkBytes),
                data.results ?: missing, data.events ?: missing,
            ),
        ),
    )
}

private class DiagnosticsRows(private val activity: Activity) {
    fun render(parent: LinearLayout, entries: List<DiagnosticsEntry>) {
        parent.removeAllViews()
        entries.forEachIndexed { index, entry ->
            val row = activity.layoutInflater.inflate(R.layout.view_diagnostics_entry, parent, false)
            row.findViewById<View>(R.id.diagnostics_entry_divider).isVisible = index != 0
            row.findViewById<TextView>(R.id.diagnostics_entry_title).text = entry.title
            row.findViewById<TextView>(R.id.diagnostics_entry_detail).apply {
                text = entry.detail
                isVisible = entry.detail.isNotEmpty()
            }
            entry.commandId?.let { bindCopy(row.findViewById(R.id.diagnostics_entry_copy), it) }
            parent.addView(row)
        }
    }

    private fun bindCopy(button: ImageButton, id: String) {
        button.visibility = View.VISIBLE
        val label = activity.getString(R.string.diagnostics_command_id, id)
        button.contentDescription = "${activity.getString(R.string.diagnostics_copy_command)}. $label"
        button.setOnClickListener {
            activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, id))
            button.setImageResource(R.drawable.ic_v2_check)
            button.contentDescription = activity.getString(R.string.diagnostics_copied)
        }
    }
}
