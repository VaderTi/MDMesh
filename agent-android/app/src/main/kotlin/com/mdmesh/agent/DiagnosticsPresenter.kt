package com.mdmesh.agent

import android.content.Context
import com.mdmesh.core.store.DiagnosticConfiguration
import com.mdmesh.core.store.DiagnosticOperation
import com.mdmesh.core.store.DiagnosticsSnapshot
import com.mdmesh.proto.DeviceAction
import java.text.DateFormat
import java.util.Date

internal data class DiagnosticsEntry(val title: String, val detail: String, val commandId: String? = null)

internal data class DiagnosticsHistoryRender(
    val entries: List<DiagnosticsEntry>,
    val commandCount: Int,
    val configurationCount: Int,
)

/** Localizes the bounded diagnostic fields before they reach the activity's views. */
internal class DiagnosticsPresenter(private val context: Context) {
    fun history(snapshot: DiagnosticsSnapshot, showCommands: Boolean): DiagnosticsHistoryRender {
        val commands = snapshot.operations.filter(::isCommand).take(MAX_HISTORY_ENTRIES)
        val configurations = snapshot.operations.filterNot(::isCommand).take(MAX_HISTORY_ENTRIES)
        val selected = if (showCommands) commands else configurations
        return DiagnosticsHistoryRender(
            entries = selected.map(::operation),
            commandCount = commands.size,
            configurationCount = configurations.size,
        )
    }

    fun configurations(snapshot: DiagnosticsSnapshot): List<DiagnosticsEntry> = buildList {
        add(configuration(R.string.diagnostics_delivered, snapshot.delivered))
        add(configuration(R.string.diagnostics_applied, snapshot.applied))
        if (snapshot.observed.isNotEmpty()) {
            add(DiagnosticsEntry(context.getString(R.string.diagnostics_observed), settings(snapshot.observed)))
        }
    }

    private fun configuration(title: Int, value: DiagnosticConfiguration?): DiagnosticsEntry {
        val detail = buildList {
            add(configurationSummary(value))
            if (value != null && value.settings.isNotEmpty()) add(settings(value.settings))
        }
        return DiagnosticsEntry(context.getString(title), detail.joinToString("\n\n"))
    }

    private fun settings(values: Map<String, String>): String =
        values.toSortedMap().entries.joinToString("\n") { (key, value) ->
            "${label(key, KEY_LABELS)}: ${label(value, VALUE_LABELS)}"
        }

    private fun operation(value: DiagnosticOperation): DiagnosticsEntry {
        val title = listOf(value.type ?: label(value.kind, KIND_LABELS), label(value.status, STATUS_LABELS))
            .joinToString(" · ")
        val detail = buildList {
            val date = timestamp(value.atMillis)
            add(if (value.type == null) date else "${label(value.kind, KIND_LABELS)} · $date")
            value.receivedAtMillis?.let {
                add("${context.getString(R.string.diagnostics_received_label)}: ${timestamp(it)}")
            }
            value.userSerial?.let { add(context.getString(R.string.diagnostics_target_user, it)) }
            value.revision?.let { add(context.getString(R.string.diagnostics_revision, it)) }
            value.commandId?.let { add(context.getString(R.string.diagnostics_command_id_inline, it)) }
            if (value.serverReceived) add(context.getString(R.string.diagnostics_server_received))
            if (value.outcomes.isNotEmpty()) add(settings(value.outcomes))
        }
        return DiagnosticsEntry(title, detail.joinToString("\n"), value.commandId)
    }

    private fun configurationSummary(value: DiagnosticConfiguration?): String {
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
