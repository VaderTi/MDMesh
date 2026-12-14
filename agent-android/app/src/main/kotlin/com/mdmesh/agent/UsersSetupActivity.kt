package com.mdmesh.agent

import android.annotation.TargetApi
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.SyncStatus
import com.mdmesh.agent.ui.SystemBars
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

/** The target is committed once, before enrollment. An interrupted operation is never blindly repeated. */
internal object UserSetupState {
    private fun prefs(context: Context) = context.getSharedPreferences("mdm_user_setup", Context.MODE_PRIVATE)
    fun begin(context: Context, target: Int): Boolean {
        require(UserSetupPlan.isValidTarget(target)) { "Invalid additional user count" }
        return prefs(context).edit().putInt("target", target)
            .putBoolean("pending", true).putInt("created", 0).remove("failure")
            .remove("failure_current").remove("in_flight").commit()
    }
    fun isPending(context: Context) = prefs(context).getBoolean("pending", false)
    fun target(context: Context) = prefs(context).getInt("target", 0)
    fun inFlight(context: Context) = prefs(context).getBoolean("in_flight", false)
    fun markInFlight(context: Context) = prefs(context).edit().putBoolean("in_flight", true).commit()
    fun created(context: Context) = prefs(context).getInt("created", 0)
    fun markCreated(context: Context): Boolean = finishAttempt(context, prefs(context).edit()
        .putInt("created", created(context) + 1).remove("in_flight"))
    fun recordFailure(context: Context, reason: Int, current: Int): Boolean = finishAttempt(context, prefs(context).edit()
        .putInt("failure", reason).putInt("failure_current", current).remove("in_flight"))
    private fun finishAttempt(context: Context, edit: android.content.SharedPreferences.Editor): Boolean {
        if (edit.commit()) return true
        // SharedPreferences changes in memory even if disk persistence fails. Keep retries blocked.
        prefs(context).edit().putBoolean("in_flight", true).commit()
        return false
    }
    fun failure(context: Context): UserSetupFailure? {
        val store = prefs(context)
        return if (store.contains("failure")) UserSetupFailure(
            store.getInt("failure", UserManager.USER_OPERATION_ERROR_UNKNOWN),
            store.getInt("failure_current", 0),
        ) else null
    }
    fun clearFailure(context: Context) = prefs(context).edit().remove("failure").remove("failure_current").commit()
    fun complete(context: Context) = prefs(context).edit().putBoolean("pending", false).commit()
}

internal data class UserSetupFailure(val reason: Int, val current: Int)

internal object UserSetupPlan {
    const val MAX_ADDITIONAL_USERS = 31
    fun isValidTarget(target: Int): Boolean = target in 0..MAX_ADDITIONAL_USERS
    fun missing(target: Int, existing: Int): Int = (target - existing).coerceAtLeast(0)
    fun isConfirmedFailure(code: Int): Boolean = code == UserManager.USER_OPERATION_ERROR_MAX_USERS ||
        code == UserManager.USER_OPERATION_ERROR_LOW_STORAGE
}

@AndroidEntryPoint
class UsersSetupActivity : ComponentActivity() {
    @Inject lateinit var syncStatus: SyncStatus
    private lateinit var status: TextView
    private lateinit var action: MaterialButton
    private lateinit var close: MaterialButton
    private lateinit var finishSetup: MaterialButton
    private var setupStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val surface = colorFromAttr(MaterialR.attr.colorSurface)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val horizontal = dp(16)
            setPadding(horizontal, dp(24), horizontal, dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(surface)
            addView(column)
        }
        setContentView(scroll)
        SystemBars.fit(this, scroll, surface)
        fun add(view: android.view.View) = column.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (view is MaterialButton) topMargin = dp(8)
        })
        add(MaterialTextView(this).apply {
            setText(R.string.users_setup_title)
            textSize = 24f
            setTextColor(colorFromAttr(MaterialR.attr.colorOnSurface))
        })
        status = MaterialTextView(this).apply {
            textSize = 16f
            setTextColor(colorFromAttr(MaterialR.attr.colorOnSurfaceVariant))
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val statusCard = MaterialCardView(this).apply {
            setCardBackgroundColor(colorFromAttr(MaterialR.attr.colorSurfaceContainerLow))
            strokeColor = colorFromAttr(MaterialR.attr.colorOutlineVariant)
            strokeWidth = dp(1)
            val content = LinearLayout(this@UsersSetupActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                addView(status, LinearLayout.LayoutParams(-1, -2))
            }
            addView(content)
        }
        column.addView(statusCard, fieldParams(dp(16)))
        action = materialButton(primary = true, icon = R.drawable.ic_setup_refresh).apply { setText(R.string.users_setup_retry); setOnClickListener { runSetup(retry = true) } }
        add(action)
        finishSetup = materialButton(primary = false, icon = R.drawable.ic_v2_check).apply {
            setText(R.string.users_setup_finish_incomplete)
            visibility = android.view.View.GONE
            setOnClickListener {
                MaterialAlertDialogBuilder(this@UsersSetupActivity)
                    .setTitle(R.string.users_setup_finish_confirm_title)
                    .setMessage(R.string.users_setup_finish_confirm_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.users_setup_finish_incomplete) { _, _ ->
                        if (UserSetupState.complete(this@UsersSetupActivity)) {
                            status.setText(R.string.users_setup_finished_incomplete)
                            visibility = android.view.View.GONE
                            action.isEnabled = false
                        }
                    }.show()
            }
        }
        add(finishSetup)
        close = materialButton(primary = false, icon = R.drawable.ic_setup_arrow_back).apply {
            setText(R.string.users_setup_close)
            setOnClickListener { startActivity(Intent(this@UsersSetupActivity, StatusActivity::class.java)); finish() }
        }
        add(close)
        runSetup()
    }

    private fun materialButton(primary: Boolean, icon: Int): MaterialButton {
        val style = if (primary) MaterialR.attr.materialButtonStyle else MaterialR.attr.materialButtonOutlinedStyle
        return MaterialButton(this, null, style).apply {
            isAllCaps = false
            cornerRadius = dp(14)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(48)
            setIconResource(icon)
            iconSize = dp(18)
            iconPadding = dp(8)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconTint = textColors
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun fieldParams(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = top }

    private fun colorFromAttr(attribute: Int): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(attribute, value, true)
        return if (value.resourceId != 0) getColor(value.resourceId) else value.data
    }

    override fun onResume() {
        super.onResume()
        if (!setupStarted) lifecycleScope.launch {
            while (RUNNING.get()) delay(200)
            if (!setupStarted) runSetup()
        }
    }

    private fun runSetup(retry: Boolean = false) {
        if (!RUNNING.compareAndSet(false, true)) return
        setupStarted = true
        action.isEnabled = false
        status.setText(R.string.users_setup_waiting)
        lifecycleScope.launch {
            try {
                if (!UserSetupState.isPending(this@UsersSetupActivity)) {
                    status.setText(R.string.users_setup_done)
                    return@launch
                }
                if (retry && UserSetupState.failure(this@UsersSetupActivity) != null) {
                    check(UserSetupState.clearFailure(this@UsersSetupActivity))
                }
                // A saved token is not proof of enrollment. Wait for the server-issued device ID.
                while (withContext(Dispatchers.IO) {
                        AgentDataStores.stores(applicationContext).deviceIdStore().current().isNullOrBlank()
                    }) {
                    status.setText(if (syncStatus.lastError.value == null) R.string.users_setup_waiting
                        else R.string.users_setup_enrollment_error)
                    delay(2000)
                }
                status.setText(R.string.users_setup_creating)
                val result = withContext(Dispatchers.IO) { createMissingUsers() }
                status.text = result
                action.isEnabled = UserSetupState.isPending(this@UsersSetupActivity) &&
                    !UserSetupState.inFlight(this@UsersSetupActivity)
                finishSetup.visibility = if (UserSetupState.isPending(this@UsersSetupActivity))
                    android.view.View.VISIBLE else android.view.View.GONE
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = if (UserSetupState.inFlight(this@UsersSetupActivity))
                    getString(R.string.users_setup_uncertain_error, e.message ?: e.javaClass.simpleName)
                else getString(R.string.users_setup_error, e.message ?: e.javaClass.simpleName)
                action.isEnabled = !UserSetupState.inFlight(this@UsersSetupActivity)
                finishSetup.visibility = if (UserSetupState.isPending(this@UsersSetupActivity))
                    android.view.View.VISIBLE else android.view.View.GONE
            } finally {
                RUNNING.set(false)
            }
        }
    }

    private fun createMissingUsers(): String {
        val target = UserSetupState.target(this)
        check(UserSetupPlan.isValidTarget(target)) { "Invalid additional user count" }
        if (target == 0) {
            check(UserSetupState.complete(this))
            return getString(R.string.users_setup_done)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return getString(R.string.bootstrap_users_unsupported)
        return createMissingUsersApi28(target)
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun createMissingUsersApi28(target: Int): String {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        check(dpm.isDeviceOwnerApp(packageName)) { getString(R.string.bootstrap_owner_required) }
        val admin = AdminReceiver.componentName(this)

        // A new user might have been created by another administrator while the app was stopped.
        // Its existence alone cannot prove that our interrupted call succeeded.
        if (UserSetupState.inFlight(this)) return getString(R.string.users_setup_uncertain)
        UserSetupState.failure(this)?.let { return formatFailure(it, target) }
        while (true) {
            val before = dpm.getSecondaryUsers(admin).size
            if (UserSetupPlan.missing(target, before) == 0) {
                check(UserSetupState.complete(this))
                return getString(R.string.users_setup_complete, before)
            }
            check(UserSetupState.markInFlight(this))
            val created = try {
                dpm.createAndManageUser(
                    admin, "User ${before + 1}", admin, null,
                    DevicePolicyManager.LEAVE_ALL_SYSTEM_APPS_ENABLED,
                )
            } catch (failure: UserManager.UserOperationException) {
                val reason = failure.userOperationResult
                if (!UserSetupPlan.isConfirmedFailure(reason)) throw failure
                val current = dpm.getSecondaryUsers(admin).size
                check(UserSetupState.recordFailure(this, reason, current))
                return formatFailure(UserSetupFailure(reason, current), target)
            }
            if (created == null) {
                // Without a result code, retain the marker: the outcome cannot be verified safely.
                return getString(R.string.users_setup_uncertain)
            }
            check(UserSetupState.markCreated(this))
            status.post { status.text = getString(R.string.users_setup_progress, before + 1, target) }
        }
    }

    private fun formatFailure(failure: UserSetupFailure, target: Int): String {
        val reason = when (failure.reason) {
            UserManager.USER_OPERATION_ERROR_MAX_USERS -> getString(R.string.users_setup_reason_max_users)
            UserManager.USER_OPERATION_ERROR_LOW_STORAGE -> getString(R.string.users_setup_reason_low_storage)
            else -> getString(R.string.users_setup_reason_unknown)
        }
        return getString(R.string.users_setup_partial, UserSetupState.created(this), failure.current, target, reason)
    }

    companion object { private val RUNNING = AtomicBoolean(false) }
}
