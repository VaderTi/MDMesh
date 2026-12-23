package com.mdmesh.agent

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.mdmesh.core.store.DiagnosticsSnapshot

/** Owns the secure diagnostics screen's transient text and controls. */
internal class DiagnosticsPanel(
    private val activity: Activity,
    private val presenter: DiagnosticsPresenter,
    onRequest: () -> Unit,
) {
    private val message: TextView = activity.findViewById(R.id.diagnostics_message)
    private val code: TextView = activity.findViewById(R.id.diagnostics_code)
    private val results: TextView = activity.findViewById(R.id.diagnostics_results)
    private val request: Button = activity.findViewById(R.id.diagnostics_request)
    private val filters: View = activity.findViewById(R.id.diagnostics_filters)
    private val commands: Button = activity.findViewById(R.id.diagnostics_filter_commands)
    private val configuration: Button = activity.findViewById(R.id.diagnostics_filter_configuration)
    private val copyCommand: Button = activity.findViewById(R.id.diagnostics_copy_command)
    private var snapshot: DiagnosticsSnapshot? = null
    private var showCommands = true
    private var commandId: String? = null

    init {
        request.setOnClickListener { onRequest() }
        commands.setOnClickListener { showCommands = true; renderHistory() }
        configuration.setOnClickListener { showCommands = false; renderHistory() }
        copyCommand.setOnClickListener { copyCommandId() }
    }

    fun starting() {
        request.isEnabled = false
        message.setText(R.string.diagnostics_starting)
    }

    fun showCode(value: String, expiresInSeconds: Int) {
        code.text = value
        code.visibility = View.VISIBLE
        message.text = activity.getString(R.string.diagnostics_waiting, expiresInSeconds)
    }

    fun showFailure(messageRes: Int) {
        code.text = ""
        code.visibility = View.GONE
        results.visibility = View.GONE
        message.setText(messageRes)
        request.isEnabled = true
    }

    fun showSnapshot(value: DiagnosticsSnapshot) {
        message.setText(R.string.diagnostics_granted)
        code.text = ""
        code.visibility = View.GONE
        snapshot = value
        filters.visibility = View.VISIBLE
        request.visibility = View.GONE
        showCommands = true
        renderHistory()
    }

    fun clear(expired: Boolean) {
        code.text = ""
        code.visibility = View.GONE
        results.text = ""
        results.visibility = View.GONE
        filters.visibility = View.GONE
        copyCommand.visibility = View.GONE
        snapshot = null
        commandId = null
        message.setText(if (expired) R.string.diagnostics_expired else R.string.diagnostics_backgrounded)
        request.isEnabled = true
        request.setText(R.string.diagnostics_request)
        request.visibility = View.VISIBLE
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
        results.text = rendered.text
        results.visibility = View.VISIBLE
        commandId = rendered.commandId
        copyCommand.visibility = if (commandId == null) View.GONE else View.VISIBLE
        copyCommand.setText(R.string.diagnostics_copy_command)
    }

    private fun copyCommandId() {
        val id = commandId ?: return
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(
            ClipData.newPlainText(activity.getString(R.string.diagnostics_command_id, id), id),
        )
        copyCommand.setText(R.string.diagnostics_copied)
    }
}
