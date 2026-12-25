package com.mdmesh.agent.ui

import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.mdmesh.agent.R
import com.mdmesh.agent.vpn.LocalWireGuardAction
import com.mdmesh.agent.vpn.LocalWireGuardProfile
import com.mdmesh.agent.vpn.LocalWireGuardState
import com.mdmesh.agent.vpn.LocalWireGuardViewModel

internal class LocalWireGuardCard(
    private val card: View,
    private val change: (String, LocalWireGuardAction) -> Unit,
) {
    private val profiles = card.findViewById<LinearLayout>(R.id.wireguard_profiles)
    private val feedback = card.findViewById<TextView>(R.id.wireguard_feedback)
    private var rendered = emptyList<LocalWireGuardProfile>()

    fun render(state: LocalWireGuardViewModel.UiState) {
        val operation = state.operation
        card.isVisible = state.profiles.isNotEmpty() || operation.error != null || operation.action != null
        val message = when {
            operation.action == LocalWireGuardAction.CONNECT -> R.string.wireguard_connecting
            operation.action == LocalWireGuardAction.DISCONNECT -> R.string.wireguard_disconnecting
            operation.error != null -> errorMessage(operation.error)
            else -> null
        }
        feedback.isVisible = message != null
        message?.let(feedback::setText)
        if (rendered != state.profiles) {
            rendered = state.profiles
            profiles.removeAllViews()
            rendered.forEach(::addProfile)
        }
        for (index in 0 until profiles.childCount) {
            profiles.getChildAt(index).findViewById<Button>(R.id.wireguard_profile_action)
                .isEnabled = operation.action == null
        }
    }

    private fun addProfile(profile: LocalWireGuardProfile) {
        val row = LayoutInflater.from(card.context).inflate(R.layout.view_wireguard_profile, profiles, false)
        row.findViewById<TextView>(R.id.wireguard_profile_name).text = profile.name
        val status = when (profile.state) {
            LocalWireGuardState.ON -> R.string.wireguard_on
            LocalWireGuardState.OFF -> R.string.wireguard_off
            LocalWireGuardState.RESTORING -> R.string.wireguard_restoring
        }
        val context = card.context
        val statusText = context.getString(status)
        row.findViewById<TextView>(R.id.wireguard_profile_state).text = when {
            profile.locked -> context.getString(R.string.wireguard_locked, statusText)
            profile.action == null -> context.getString(R.string.wireguard_other_profile, statusText)
            else -> statusText
        }
        val button = row.findViewById<Button>(R.id.wireguard_profile_action)
        val action = profile.action
        button.isVisible = action != null
        if (action != null) {
            button.setText(
                if (action == LocalWireGuardAction.CONNECT) R.string.wireguard_connect else R.string.wireguard_disconnect,
            )
            button.contentDescription = context.getString(R.string.wireguard_profile_action, button.text, profile.name)
            button.setOnClickListener { change(profile.id, action) }
        }
        profiles.addView(row)
    }

    private fun errorMessage(error: String): Int = when (error) {
        "tunnel_locked" -> R.string.wireguard_error_locked
        "tunnel_missing" -> R.string.wireguard_error_missing
        "tunnel_conflict" -> R.string.wireguard_error_conflict
        "rollback_checkin_timeout" -> R.string.wireguard_error_checkin
        else -> R.string.wireguard_error
    }
}
