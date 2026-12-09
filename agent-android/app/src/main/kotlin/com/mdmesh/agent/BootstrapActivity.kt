package com.mdmesh.agent

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mdmesh.agent.service.CheckInService
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.config.ServerUrls
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.CheckInWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Manual server and one-time token entry for devices that cannot use Android QR provisioning. */
class BootstrapActivity : ComponentActivity() {
    private lateinit var serverInput: TextView
    private lateinit var scan: Button
    private var pendingServer: String? = null
    private var pendingToken: String? = null
    private lateinit var message: TextView
    private lateinit var submit: Button
    private lateinit var users: NumberPicker
    private lateinit var userCount: TextView
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val values = runCatching {
            val extras = JSONObject(raw).getJSONObject("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE")
            extras.getString(EXTRA_SERVER_URL) to extras.getString(EXTRA_ENROLL_TOKEN)
        }.getOrNull()
        if (values == null || !setValues(values.first, values.second)) showMessage(R.string.bootstrap_invalid_qr)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun params(width: Int, height: Int) = LinearLayout.LayoutParams(width, height)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val scroll = ScrollView(this).apply { addView(column) }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = getString(R.string.bootstrap_title)
            textSize = 24f
            setTextColor(getColor(R.color.mdm_ink))
        }, params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(TextView(this).apply {
            text = getString(R.string.bootstrap_instructions)
            textSize = 16f
            setTextColor(getColor(R.color.mdm_text))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        serverInput = TextView(this).apply { textSize = 16f; setTextColor(getColor(R.color.mdm_text)) }
        column.addView(serverInput, fieldParams(dp(20)))
        scan = Button(this).apply {
            text = getString(R.string.bootstrap_scan)
            setOnClickListener {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE))
            }
        }
        column.addView(scan, fieldParams(dp(12)))
        column.addView(TextView(this).apply { text = getString(R.string.bootstrap_users_title); textSize = 16f }, fieldParams(dp(20)))
        userCount = TextView(this)
        column.addView(userCount, fieldParams(dp(8)))
        users = NumberPicker(this).apply {
            minValue = 0
            maxValue = 20
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
            setOnValueChangedListener { _, _, _ -> refreshUserCount() }
        }
        column.addView(users, fieldParams(dp(8)))
        message = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.mdm_text))
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(message, fieldParams(dp(12)))
        submit = Button(this).apply {
            text = getString(R.string.bootstrap_connect)
            isEnabled = false
            setOnClickListener { saveAndEnroll() }
        }
        column.addView(submit, fieldParams(dp(16)))

        // An explicit ADB launch may provide these values; confirmation is always required.
        val server = intent.getStringExtra(EXTRA_SERVER_URL).orEmpty()
        val token = intent.getStringExtra(EXTRA_ENROLL_TOKEN).orEmpty()
        intent.removeExtra(EXTRA_SERVER_URL)
        intent.removeExtra(EXTRA_ENROLL_TOKEN)
        scan.isEnabled = false
        refreshUserCount()
        lifecycleScope.launch {
            val locked = withContext(Dispatchers.IO) {
                runCatching {
                    isConfigurationLocked(applicationContext) ||
                        !AgentDataStores.stores(applicationContext).deviceIdStore().current().isNullOrBlank()
                }.getOrDefault(true)
            }
            if (locked) {
                showMessage(R.string.bootstrap_already_configured)
            } else {
                scan.isEnabled = true
                if (server.isNotEmpty() || token.isNotEmpty()) {
                    if (!setValues(server, token)) showMessage(R.string.bootstrap_invalid_qr)
                }
            }
        }
    }

    private fun setValues(server: String, token: String): Boolean {
        val normalized = ServerUrls.normalize(server)
        val valid = normalized != null && normalized.startsWith("https://") && token.isNotBlank()
        pendingServer = normalized.takeIf { valid }
        pendingToken = token.trim().takeIf { valid }
        serverInput.text = pendingServer.orEmpty()
        submit.isEnabled = valid && !isConfigurationLocked(applicationContext)
        if (valid) message.text = ""
        return valid
    }

    private fun refreshUserCount() {
        val count = runCatching {
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (Build.VERSION.SDK_INT < 28 || !dpm.isDeviceOwnerApp(packageName)) null
            else dpm.getSecondaryUsers(AdminReceiver.componentName(this)).size
        }.getOrNull()
        userCount.text = if (count == null) getString(R.string.bootstrap_users_unavailable)
            else getString(R.string.bootstrap_users_count, count, UserSetupPlan.missing(users.value, count))
    }

    private fun fieldParams(top: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = top }

    private fun saveAndEnroll() {
        if (isConfigurationLocked(applicationContext)) return
        if (!SETUP_IN_PROGRESS.compareAndSet(false, true)) return
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_owner_required)
            return
        }
        if (users.value > 0 && Build.VERSION.SDK_INT < 28) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_users_unsupported)
            return
        }
        val targetUsers = users.value
        val server = pendingServer
        if (server == null || !server.startsWith("https://")) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_invalid_server)
            return
        }
        val token = pendingToken
        if (token.isNullOrBlank()) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_token_required)
            return
        }

        submit.isEnabled = false
        showMessage(R.string.bootstrap_saving)
        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        check(AgentDataStores.stores(applicationContext).deviceIdStore().current().isNullOrBlank())
                        check(UserSetupState.begin(applicationContext, targetUsers)) { "User setup could not be saved" }
                        check(lockConfiguration(applicationContext)) { "Enrollment settings could not be locked" }
                        val config = ServerConfigStore(applicationContext)
                        check(config.save(server)) { "Server address was not saved" }
                        AgentDataStores.stores(applicationContext).enrollTokenStore().save(token)
                    }.isSuccess
                }
                if (saved) {
                    com.mdmesh.agent.admin.AdminReceiver.setStableOrganizationId(applicationContext)
                    CheckInWorker.schedule(this@BootstrapActivity)
                    CheckInWorker.scheduleNow(this@BootstrapActivity)
                    CheckInService.start(this@BootstrapActivity)
                    startActivity(Intent(this@BootstrapActivity, UsersSetupActivity::class.java))
                    setResult(RESULT_OK)
                    finish()
                } else {
                    submit.isEnabled = false
                    scan.isEnabled = false
                    showMessage(R.string.bootstrap_save_failed)
                }
            } finally {
                if (!isConfigurationLocked(applicationContext)) SETUP_IN_PROGRESS.set(false)
            }
        }
    }

    private fun showMessage(resource: Int) {
        message.setText(resource)
    }

    companion object {
        const val EXTRA_SERVER_URL = "com.mdmesh.SERVER_URL"
        const val EXTRA_ENROLL_TOKEN = "com.mdmesh.ENROLL_TOKEN"
        const val LOCK_FILE = "mdm_bootstrap"
        const val LOCK_KEY = "configuration_locked"
        val SETUP_IN_PROGRESS = AtomicBoolean(false)

        /** Whether the manual configuration has been committed; an exported activity cannot edit it again. */
        fun isConfigurationLocked(context: android.content.Context): Boolean =
            context.getSharedPreferences(LOCK_FILE, android.content.Context.MODE_PRIVATE).getBoolean(LOCK_KEY, false)

        private fun lockConfiguration(context: android.content.Context): Boolean =
            context.getSharedPreferences(LOCK_FILE, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(LOCK_KEY, true).commit()
    }
}
