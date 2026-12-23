package com.mdmesh.agent

import android.content.Context
import com.mdmesh.core.store.DiagnosticConfiguration
import com.mdmesh.core.store.DiagnosticOperation
import com.mdmesh.core.store.DiagnosticsSnapshot
import com.mdmesh.proto.DeviceAction
import java.text.DateFormat
import java.util.Date

internal data class DiagnosticsHistoryRender(
    val text: String,
    val commandCount: Int,
    val configurationCount: Int,
    val commandId: String?,
)

/** Localizes the bounded diagnostic fields before they reach the activity's views. */
internal class DiagnosticsPresenter(private val context: Context) {
    fun history(snapshot: DiagnosticsSnapshot, showCommands: Boolean): DiagnosticsHistoryRender {
        val commands = snapshot.operations.filter(::isCommand).take(MAX_HISTORY_ENTRIES)
        val configurations = snapshot.operations.filterNot(::isCommand).take(MAX_HISTORY_ENTRIES)
        val selected = if (showCommands) commands else configurations
        return DiagnosticsHistoryRender(
            text = render(snapshot, selected),
            commandCount = commands.size,
            configurationCount = configurations.size,
            commandId = selected.firstNotNullOfOrNull(DiagnosticOperation::commandId),
        )
    }

    private fun render(snapshot: DiagnosticsSnapshot, operations: List<DiagnosticOperation>): String = buildString {
        appendLine(context.getString(R.string.diagnostics_config_title))
        appendLine("${context.getString(R.string.diagnostics_delivered_label)}: ${configuration(snapshot.delivered)}")
        appendLine("${context.getString(R.string.diagnostics_applied_label)}: ${configuration(snapshot.applied)}")
        snapshot.delivered?.settings?.let { appendSettings(context.getString(R.string.diagnostics_delivered), it) }
        snapshot.applied?.settings?.let { appendSettings(context.getString(R.string.diagnostics_applied), it) }
        if (snapshot.observed.isNotEmpty()) {
            appendSettings(context.getString(R.string.diagnostics_observed), snapshot.observed)
        }
        if (snapshot.reportedStale) appendLine(context.getString(R.string.diagnostics_stale))
        appendLine()
        appendLine(context.getString(R.string.diagnostics_history_title))
        operations.forEach { appendOperation(it) }
    }

    private fun StringBuilder.appendSettings(title: String, settings: Map<String, String>) {
        appendLine("$title:")
        settings.toSortedMap().forEach { (key, value) ->
            appendLine("  ${label(key, KEY_LABELS)}: ${label(value, VALUE_LABELS)}")
        }
    }

    private fun StringBuilder.appendOperation(operation: DiagnosticOperation) {
        append(timestamp(operation.atMillis))
        operation.receivedAtMillis?.let {
            append(" | ${context.getString(R.string.diagnostics_received_label)}: ${timestamp(it)}")
        }
        append("  ${label(operation.kind, KIND_LABELS)}")
        operation.type?.let { append("/"); append(it) }
        operation.userSerial?.let { append(" | "); append(context.getString(R.string.diagnostics_target_user, it)) }
        append("  ${label(operation.status, STATUS_LABELS)}")
        operation.revision?.let {
            append("  "); append(context.getString(R.string.diagnostics_revision, it))
        }
        operation.commandId?.let {
            append("  "); append(context.getString(R.string.diagnostics_command_id_inline, it))
        }
        if (operation.serverReceived) append("  ${context.getString(R.string.diagnostics_server_received)}")
        appendLine()
        operation.outcomes.toSortedMap().forEach { (key, value) ->
            appendLine("  ${label(key, KEY_LABELS)}: ${label(value, VALUE_LABELS)}")
        }
    }

    private fun configuration(value: DiagnosticConfiguration?): String {
        if (value == null) return context.getString(R.string.diagnostics_none)
        return context.getString(
            R.string.diagnostics_id_time,
            value.configurationId?.toString() ?: context.getString(R.string.diagnostics_none),
            value.revision,
            value.atMillis?.let(::timestamp) ?: context.getString(R.string.diagnostics_none),
        )
    }

    private fun timestamp(value: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(value))

    private fun isCommand(operation: DiagnosticOperation): Boolean =
        operation.kind == KIND_COMMAND && operation.type != DeviceAction.CONFIG_APPLY

    private fun label(value: String, labels: Map<String, Int>): String =
        (labels[value] ?: labels[value.substringAfterLast('.')])?.let(context::getString) ?: value

    private companion object {
        const val MAX_HISTORY_ENTRIES = 100
        const val KIND_COMMAND = "command"
        val KIND_LABELS = mapOf(
            "command" to R.string.diagnostics_kind_command,
            "boot" to R.string.diagnostics_kind_boot,
            "afterInstall" to R.string.diagnostics_kind_after_install,
            "reapply" to R.string.diagnostics_kind_reapply,
        )
        val STATUS_LABELS = mapOf(
            "received" to R.string.diagnostics_status_received,
            "accepted" to R.string.diagnostics_status_accepted,
            "done" to R.string.diagnostics_status_done,
            "failed" to R.string.diagnostics_status_failed_label,
            "deferred" to R.string.diagnostics_status_deferred,
            "waitingForInstall" to R.string.diagnostics_status_waiting,
        )
        val VALUE_LABELS = mapOf(
            "allowed" to R.string.diagnostics_value_allowed,
            "blocked" to R.string.diagnostics_value_blocked,
            "enabled" to R.string.diagnostics_value_enabled,
            "disabled" to R.string.diagnostics_value_disabled,
            "applied" to R.string.diagnostics_key_applied,
            "failed" to R.string.diagnostics_key_failed,
            "unsupported" to R.string.diagnostics_key_unsupported,
            "waitingForInstall" to R.string.diagnostics_key_waitingforinstall,
            "deferred" to R.string.diagnostics_key_deferred,
        )
        val KEY_LABELS = mapOf(
            "kiosk.guard" to R.string.diagnostics_key_kiosk_guard,
            "apps.permissions" to R.string.diagnostics_key_apps_permissions,
            "appUninstall" to R.string.diagnostics_key_app_uninstall,
            "other" to R.string.diagnostics_key_other,
            "applied" to R.string.diagnostics_key_applied,
            "failed" to R.string.diagnostics_key_failed,
            "unsupported" to R.string.diagnostics_key_unsupported,
            "waitingForInstall" to R.string.diagnostics_key_waitingforinstall,
            "deferred" to R.string.diagnostics_key_deferred,
            "camera" to R.string.diagnostics_key_camera,
            "factoryReset" to R.string.diagnostics_key_factory_reset,
            "locationServices" to R.string.diagnostics_key_location_services,
            "safeBoot" to R.string.diagnostics_key_safe_boot,
            "screenshots" to R.string.diagnostics_key_screenshots,
            "wifi" to R.string.diagnostics_key_wifi,
            "wifiRadio" to R.string.diagnostics_key_wifi_radio,
            "wifiRadioKeepOn" to R.string.diagnostics_key_wifi_radio_keep_on,
            "appInstallSources" to R.string.diagnostics_key_app_install_sources,
            "kiosk" to R.string.diagnostics_key_kiosk,
            "location" to R.string.diagnostics_key_location,
            "connectivity" to R.string.diagnostics_key_connectivity,
            "appAccess" to R.string.diagnostics_key_app_access,
        )
    }
}
