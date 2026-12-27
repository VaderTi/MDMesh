package com.mdmesh.agent.ui

import android.content.Context
import android.os.SystemClock
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.mdmesh.agent.R
import com.mdmesh.agent.vpn.LocalVpnDetails
import com.mdmesh.agent.vpn.LocalWireGuardAction
import com.mdmesh.agent.vpn.LocalWireGuardProfile
import com.mdmesh.agent.vpn.LocalWireGuardState
import com.mdmesh.agent.vpn.LocalWireGuardViewModel
import com.mdmesh.agent.vpn.RecoveryStats
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

internal class VpnProfilesView(
    root: View,
    private val change: (String, LocalWireGuardAction) -> Unit,
) {
    private val context = root.context
    private val profiles = root.findViewById<LinearLayout>(R.id.wireguard_profiles)
    private val feedback = root.findViewById<TextView>(R.id.wireguard_feedback)
    private val rows = linkedMapOf<String, ProfileRow>()

    fun render(state: LocalWireGuardViewModel.UiState) {
        val operation = state.operation
        val message = when {
            operation.action == LocalWireGuardAction.CONNECT -> R.string.wireguard_connecting
            operation.action == LocalWireGuardAction.DISCONNECT -> R.string.wireguard_disconnecting
            operation.error != null -> errorMessage(operation.error)
            state.profiles.isEmpty() -> R.string.vpn_no_profiles
            else -> null
        }
        feedback.isVisible = message != null
        message?.let { feedback.show(context.getString(it)) }
        val visibleIds = state.profiles.map { it.profile.id }.toSet()
        val removed = rows.keys - visibleIds
        removed.forEach { id -> rows.remove(id)?.let { profiles.removeView(it.view) } }
        state.profiles.forEach { details ->
            rows.getOrPut(details.profile.id, ::createRow).render(details, operation.action != null)
        }
    }

    private fun createRow(): ProfileRow {
        val view = LayoutInflater.from(context).inflate(R.layout.view_wireguard_profile, profiles, false)
        profiles.addView(view)
        return ProfileRow(view)
    }

    private inner class ProfileRow(val view: View) {
        private val name = view.findViewById<TextView>(R.id.wireguard_profile_name)
        private val status = view.findViewById<TextView>(R.id.wireguard_profile_state)
        private val handshake = view.findViewById<TextView>(R.id.vpn_handshake)
        private val traffic = view.findViewById<TextView>(R.id.vpn_traffic)
        private val settings = view.findViewById<TextView>(R.id.vpn_profile_details)
        private val button = view.findViewById<Button>(R.id.wireguard_profile_action)
        private var rendered: LocalVpnDetails? = null

        fun render(details: LocalVpnDetails, busy: Boolean) {
            val before = rendered
            rendered = details
            val profile = details.profile
            button.isEnabled = !busy
            if (before?.profile != profile) renderProfile(profile)
            if (before?.traffic != details.traffic || before?.profile?.state != profile.state) renderStatistics(details)
            val fields = listOf(
                R.string.vpn_addresses to details.addresses,
                R.string.vpn_endpoints to details.endpoints,
                R.string.vpn_dns to details.dns,
            ).mapNotNull { (label, values) ->
                values.takeIf { it.isNotEmpty() }?.let { context.getString(label, it.joinToString(", ")) }
            } + recoveryFields(details.recovery)
            settings.isVisible = fields.isNotEmpty()
            settings.show(fields.joinToString("\n"))
        }

        private fun renderProfile(profile: LocalWireGuardProfile) {
            name.show(profile.name)
            val statusText = profile.vpnStatusText(context)
            status.show(
                if (!profile.locked && profile.action == null) {
                    context.getString(R.string.wireguard_other_profile, statusText)
                } else statusText,
            )
            val action = profile.action.takeUnless { profile.locked }
            button.isVisible = action != null
            button.setOnClickListener(null)
            if (action != null) {
                button.setText(
                    if (action == LocalWireGuardAction.CONNECT) R.string.wireguard_connect
                    else R.string.wireguard_disconnect,
                )
                button.contentDescription =
                    context.getString(R.string.wireguard_profile_action, button.text, profile.name)
                button.setOnClickListener { change(profile.id, action) }
            }
        }

        private fun renderStatistics(details: LocalVpnDetails) {
            val sample = details.traffic
            val handshakeTime = sample?.lastHandshakeSec
            val placeholder = context.getString(R.string.status_placeholder)
            handshake.show(when {
                handshakeTime != null -> {
                    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                    val date = Date(TimeUnit.SECONDS.toMillis(handshakeTime))
                    context.getString(R.string.vpn_last_handshake, format.format(date))
                }
                sample != null -> context.getString(R.string.vpn_waiting_handshake)
                else -> context.getString(R.string.vpn_last_handshake, placeholder)
            })
            traffic.show(context.getString(
                R.string.vpn_traffic,
                sample?.let { Formatter.formatShortFileSize(context, it.rxBytes) } ?: placeholder,
                sample?.let { Formatter.formatShortFileSize(context, it.txBytes) } ?: placeholder,
            ))
        }
    }

    private fun recoveryFields(stats: RecoveryStats?): List<String> {
        if (stats == null) return emptyList()
        val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        return listOfNotNull(
            context.getString(R.string.vpn_recovery_attempts, stats.attempts),
            stats.lastSuccessMs?.let { context.getString(R.string.vpn_recovery_success, format.format(Date(it))) },
            stats.lastError?.let { context.getString(R.string.vpn_recovery_error, it) },
            stats.nextAttemptElapsedMs?.let {
                val next = System.currentTimeMillis() + (it - SystemClock.elapsedRealtime())
                context.getString(R.string.vpn_recovery_next, format.format(Date(next)))
            },
        )
    }

    private fun TextView.show(value: String) {
        if (text.toString() != value) text = value
    }

    private fun errorMessage(error: String): Int = when (error) {
        "tunnel_locked" -> R.string.wireguard_error_locked
        "tunnel_missing" -> R.string.wireguard_error_missing
        "tunnel_conflict" -> R.string.wireguard_error_conflict
        "rollback_checkin_timeout" -> R.string.wireguard_error_checkin
        else -> R.string.wireguard_error
    }
}

internal fun LocalWireGuardProfile.vpnStatusText(context: Context): String {
    val statusText = context.getString(
        when (state) {
            LocalWireGuardState.ON -> R.string.wireguard_on
            LocalWireGuardState.OFF -> R.string.wireguard_off
            LocalWireGuardState.RESTORING -> R.string.wireguard_restoring
        },
    )
    return if (locked) context.getString(R.string.wireguard_locked, statusText) else statusText
}
