package com.mdmesh.agent

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.core.store.AgentDataStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** The target is committed once, before enrollment. An interrupted operation is never blindly repeated. */
internal object UserSetupState {
    private fun prefs(context: Context) = context.getSharedPreferences("mdm_user_setup", Context.MODE_PRIVATE)
    fun begin(context: Context, target: Int) = prefs(context).edit().putInt("target", target)
        .putBoolean("pending", true).remove("in_flight").commit()
    fun isPending(context: Context) = prefs(context).getBoolean("pending", false)
    fun target(context: Context) = prefs(context).getInt("target", 0)
    fun inFlight(context: Context) = prefs(context).getBoolean("in_flight", false)
    fun markInFlight(context: Context) = prefs(context).edit().putBoolean("in_flight", true).commit()
    fun clearInFlight(context: Context) = prefs(context).edit().remove("in_flight").commit()
    fun complete(context: Context) = prefs(context).edit().putBoolean("pending", false).commit()
}

internal object UserSetupPlan {
    fun missing(target: Int, existing: Int): Int = (target - existing).coerceAtLeast(0)
}

class UsersSetupActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var action: Button
    private lateinit var close: Button
    private lateinit var finishSetup: Button
    private var setupStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        setContentView(column)
        fun add(view: android.view.View) = column.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        add(TextView(this).apply { setText(R.string.users_setup_title); textSize = 24f })
        status = TextView(this).apply { textSize = 16f; accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE }
        add(status)
        action = Button(this).apply { setText(R.string.users_setup_retry); setOnClickListener { runSetup() } }
        add(action)
        finishSetup = Button(this).apply {
            setText(R.string.users_setup_finish_incomplete)
            visibility = android.view.View.GONE
            setOnClickListener {
                if (UserSetupState.complete(this@UsersSetupActivity)) {
                    status.setText(R.string.users_setup_finished_incomplete)
                    visibility = android.view.View.GONE
                    action.isEnabled = false
                }
            }
        }
        add(finishSetup)
        close = Button(this).apply {
            setText(R.string.users_setup_close)
            setOnClickListener { startActivity(Intent(this@UsersSetupActivity, StatusActivity::class.java)); finish() }
        }
        add(close)
        runSetup()
    }

    override fun onResume() {
        super.onResume()
        if (!setupStarted) lifecycleScope.launch {
            while (RUNNING.get()) delay(200)
            if (!setupStarted) runSetup()
        }
    }

    private fun runSetup() {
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
                // A saved token is not proof of enrollment. Wait for the server-issued device ID.
                while (withContext(Dispatchers.IO) {
                        AgentDataStores.stores(applicationContext).deviceIdStore().current().isNullOrBlank()
                    }) delay(2000)
                status.setText(R.string.users_setup_creating)
                val result = withContext(Dispatchers.IO) { createMissingUsers() }
                status.text = result
                action.isEnabled = UserSetupState.isPending(this@UsersSetupActivity) &&
                    !UserSetupState.inFlight(this@UsersSetupActivity)
                finishSetup.visibility = if (UserSetupState.inFlight(this@UsersSetupActivity))
                    android.view.View.VISIBLE else android.view.View.GONE
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = getString(R.string.users_setup_error, e.message ?: e.javaClass.simpleName)
                action.isEnabled = !UserSetupState.inFlight(this@UsersSetupActivity)
                finishSetup.visibility = if (UserSetupState.inFlight(this@UsersSetupActivity))
                    android.view.View.VISIBLE else android.view.View.GONE
            } finally {
                RUNNING.set(false)
            }
        }
    }

    private fun createMissingUsers(): String {
        val target = UserSetupState.target(this)
        if (target == 0) {
            check(UserSetupState.complete(this))
            return getString(R.string.users_setup_done)
        }
        check(Build.VERSION.SDK_INT >= 28) { getString(R.string.bootstrap_users_unsupported) }
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        check(dpm.isDeviceOwnerApp(packageName)) { getString(R.string.bootstrap_owner_required) }
        val admin = AdminReceiver.componentName(this)

        // A new user might have been created by another administrator while the app was stopped.
        // Its existence alone cannot prove that our interrupted call succeeded.
        if (UserSetupState.inFlight(this)) return getString(R.string.users_setup_uncertain)
        while (true) {
            val before = dpm.getSecondaryUsers(admin).size
            if (UserSetupPlan.missing(target, before) == 0) {
                check(UserSetupState.complete(this))
                return getString(R.string.users_setup_complete, before)
            }
            check(UserSetupState.markInFlight(this))
            val created = dpm.createAndManageUser(
                admin, "User ${before + 1}", admin, null,
                DevicePolicyManager.LEAVE_ALL_SYSTEM_APPS_ENABLED,
            )
            if (created == null) {
                // A null result is a definite platform failure. No successful user was returned.
                check(UserSetupState.clearInFlight(this))
                return getString(R.string.users_setup_failed, before, target)
            }
            check(UserSetupState.clearInFlight(this))
            status.post { status.text = getString(R.string.users_setup_progress, before + 1, target) }
        }
    }

    companion object { private val RUNNING = AtomicBoolean(false) }
}
