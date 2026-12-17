package com.mdmesh.agent

import android.app.Activity
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textview.MaterialTextView
import com.mdmesh.agent.ui.SystemBars
import com.google.android.material.R as MaterialR

private const val TITLE_SIZE = 24f
private const val BODY_SIZE = 16f
private const val NOTE_SIZE = 14f
private const val HORIZONTAL = 16
private const val VERTICAL = 24
private const val CARD_PADDING = 20
private const val BUTTON_RADIUS = 14
private const val BUTTON_HEIGHT = 48
private const val ICON_SIZE = 18
private const val GAP = 8
private const val PARAGRAPH = 12
private const val SECTION = 16

/** Common spacing and controls for the enrollment and user creation screens. */
internal class SetupLayout(private val activity: Activity) {
    val column = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(HORIZONTAL), dp(VERTICAL), dp(HORIZONTAL), dp(VERTICAL))
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        val surface = color(MaterialR.attr.colorSurface)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(surface)
            addView(column)
        }
        activity.setContentView(scroll)
        SystemBars.fit(activity, scroll, surface)
    }

    fun card(top: Int = GAP): LinearLayout {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val inset = dp(CARD_PADDING)
            setPadding(inset, inset, inset, inset)
        }
        add(column, MaterialCardView(activity).apply {
            setCardBackgroundColor(color(MaterialR.attr.colorSurfaceContainerLow))
            strokeColor = color(MaterialR.attr.colorOutlineVariant)
            strokeWidth = dp(1)
            addView(panel)
        }, top)
        return panel
    }

    fun <T : View> add(parent: LinearLayout, view: T, top: Int = GAP): T {
        parent.addView(view, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(top) })
        return view
    }

    fun title(parent: LinearLayout, label: Int) = text(parent, label, TITLE_SIZE, 0)

    fun text(parent: LinearLayout, label: Int = 0, size: Float = BODY_SIZE, top: Int = GAP): TextView =
        add(parent, MaterialTextView(activity).apply {
            if (label != 0) setText(label)
            textSize = size
            val attr = if (size == TITLE_SIZE) MaterialR.attr.colorOnSurface else MaterialR.attr.colorOnSurfaceVariant
            setTextColor(color(attr))
        }, top)

    fun button(parent: LinearLayout, label: Int, image: Int, primary: Boolean = false, top: Int = GAP): MaterialButton {
        val style = if (primary) MaterialR.attr.materialButtonStyle else MaterialR.attr.materialButtonOutlinedStyle
        return add(parent, MaterialButton(activity, null, style).apply {
            setText(label)
            isAllCaps = false
            cornerRadius = dp(BUTTON_RADIUS)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(BUTTON_HEIGHT)
            setIconResource(image)
            iconSize = dp(ICON_SIZE)
            iconPadding = dp(GAP)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconTint = textColors
        }, top)
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun color(attribute: Int): Int {
        val value = TypedValue()
        activity.theme.resolveAttribute(attribute, value, true)
        return if (value.resourceId != 0) activity.getColor(value.resourceId) else value.data
    }
}

internal class BootstrapViews(activity: Activity, target: Int) {
    private val layout = SetupLayout(activity)
    val connectionPanel = layout.card()
    val usersPanel = layout.card()
    val reviewPanel = layout.card()

    init {
        layout.title(connectionPanel, R.string.bootstrap_title)
        layout.text(connectionPanel, R.string.bootstrap_instructions, top = PARAGRAPH)
        layout.title(usersPanel, R.string.bootstrap_users_step_title)
        layout.text(usersPanel, R.string.bootstrap_users_title, top = CARD_PADDING)
        layout.text(usersPanel, R.string.bootstrap_users_device_limit, NOTE_SIZE)
        layout.title(reviewPanel, R.string.bootstrap_review_title)
    }

    val serverInput = layout.text(connectionPanel, top = CARD_PADDING)
    val tokenStatus = layout.text(connectionPanel, size = NOTE_SIZE)
    val wifiStatus = layout.text(connectionPanel, size = NOTE_SIZE)
    val scan = layout.button(connectionPanel, R.string.bootstrap_scan, R.drawable.ic_setup_qr, top = PARAGRAPH)
    val next = layout.button(connectionPanel, R.string.bootstrap_next, R.drawable.ic_setup_arrow_forward, true, SECTION)
    val userCount = layout.text(usersPanel, size = NOTE_SIZE)
    val users = layout.add(usersPanel, NumberPicker(activity).apply {
        minValue = 0
        maxValue = UserSetupPlan.MAX_ADDITIONAL_USERS
        value = target.coerceIn(minValue, maxValue)
        descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
    })
    val submit = layout.button(
        usersPanel, R.string.bootstrap_review_next, R.drawable.ic_setup_arrow_forward, true, SECTION,
    )
    val back = layout.button(usersPanel, R.string.bootstrap_back, R.drawable.ic_setup_arrow_back)
    val reviewDetails = layout.text(reviewPanel, top = CARD_PADDING)

    init {
        layout.text(reviewPanel, R.string.bootstrap_review_locked, NOTE_SIZE, PARAGRAPH)
    }

    val confirm = layout.button(reviewPanel, R.string.bootstrap_connect, R.drawable.ic_v2_check, true, SECTION)
    val reviewBack = layout.button(reviewPanel, R.string.bootstrap_back, R.drawable.ic_setup_arrow_back)
    val progress = layout.add(layout.column, ProgressBar(activity))
    val message = layout.text(layout.column, size = NOTE_SIZE, top = PARAGRAPH)
    val retryNetwork = layout.button(layout.column, R.string.bootstrap_network_retry, R.drawable.ic_setup_refresh)
    val networkSettings = layout.button(
        layout.column, R.string.bootstrap_network_settings, R.drawable.ic_setup_settings,
    )
    val useCurrentNetwork = layout.button(layout.column, R.string.bootstrap_wifi_use_current, R.drawable.ic_setup_wifi)

    init {
        scan.isEnabled = false
        next.isEnabled = false
        progress.isIndeterminate = true
        message.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        listOf(usersPanel, reviewPanel, progress, retryNetwork, networkSettings, useCurrentNetwork)
            .forEach { it.visibility = View.GONE }
    }

    fun setBusy(busy: Boolean) {
        listOf(scan, next, submit, back, confirm, reviewBack).forEach { it.isEnabled = !busy }
        progress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    fun hideNetworkActions() {
        retryNetwork.visibility = View.GONE
        networkSettings.visibility = View.GONE
        useCurrentNetwork.visibility = View.GONE
    }
}
