package com.mdmesh.agent

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mdmesh.agent.service.CheckInService
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.agent.ui.SystemBars
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.config.ServerUrls
import com.mdmesh.core.store.AgentDataStores
import com.mdmesh.core.sync.CheckInWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.R as MaterialR

/** Kept only in memory across configuration changes, never in saved state or an intent. */
class BootstrapSession : ViewModel() {
    var server: String? = null
    var token: String? = null
    var initialServer: String? = null
    var initialToken: String? = null
    var selectingUsers = false
    var reviewing = false
    var userTarget = 0
    var waitingForNetworkSettings = false
    var pendingNetworkAction: Int? = null
    internal var wifi: BootstrapWifi? = null
    @Volatile internal var wifiNetworkId: Int? = null
    internal var wifiConnected = false
    internal var useExistingConnection = false
    override fun onCleared() { token = null; server = null; initialToken = null; initialServer = null; wifi = null }
}

/** QR or ADB bootstrap for devices that cannot use Android QR provisioning. */
class BootstrapActivity : ComponentActivity() {
    private val session: BootstrapSession by viewModels()
    private lateinit var serverInput: TextView
    private lateinit var tokenStatus: TextView
    private lateinit var wifiStatus: TextView
    private lateinit var scan: MaterialButton
    private lateinit var connectionPanel: LinearLayout
    private lateinit var usersPanel: LinearLayout
    private lateinit var reviewPanel: LinearLayout
    private lateinit var reviewDetails: TextView
    private lateinit var confirm: MaterialButton
    private lateinit var reviewBack: MaterialButton
    private lateinit var progress: ProgressBar
    private lateinit var next: MaterialButton
    private lateinit var back: MaterialButton
    private var saving = false
    private var checking = false
    private var ready = false
    internal var checkServer: suspend (String) -> ServerReachability.Result = ServerReachability::check
    private val usersBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!saving && !checking) {
                if (session.reviewing) showReviewStep(false) else showUsersStep(false)
            }
        }
    }
    private lateinit var message: TextView
    private lateinit var submit: MaterialButton
    private lateinit var users: NumberPicker
    private lateinit var userCount: TextView
    private lateinit var retryNetwork: MaterialButton
    private lateinit var networkSettings: MaterialButton
    private lateinit var useCurrentNetwork: MaterialButton
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val values = runCatching {
            val json = JSONObject(raw)
            val extras = json.getJSONObject("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE")
            Triple(extras.getString(EXTRA_SERVER_URL), extras.getString(EXTRA_ENROLL_TOKEN), BootstrapWifiQr.parse(json))
        }.getOrNull()
        if (values == null || values.third is BootstrapWifiQr.Result.Invalid || !setValues(values.first, values.second)) {
            session.wifi = null
            session.server = null
            session.token = null
            serverInput.text = ""
            tokenStatus.text = ""
            wifiStatus.text = ""
            next.isEnabled = false
            showMessage(if (values?.third is BootstrapWifiQr.Result.Invalid) R.string.bootstrap_wifi_invalid else R.string.bootstrap_invalid_qr)
        } else {
            session.wifi = (values.third as? BootstrapWifiQr.Result.Valid)?.wifi
            session.wifiNetworkId = null
            session.wifiConnected = false
            session.useExistingConnection = false
            renderWifiStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun params(width: Int, height: Int) = LinearLayout.LayoutParams(width, height)
        val surface = colorFromAttr(MaterialR.attr.colorSurface)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(surface)
            addView(column)
        }
        setContentView(scroll)
        SystemBars.fit(this, scroll, surface)
        onBackPressedDispatcher.addCallback(this, usersBack)
        connectionPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        usersPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        reviewPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        column.addView(stepCard(connectionPanel), fieldParams(dp(8)))
        column.addView(stepCard(usersPanel), fieldParams(dp(8)))
        column.addView(stepCard(reviewPanel), fieldParams(dp(8)))

        connectionPanel.addView(TextView(this).apply {
            text = getString(R.string.bootstrap_title)
            textSize = 24f
            setTextColor(colorFromAttr(MaterialR.attr.colorOnSurface))
        }, params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        connectionPanel.addView(TextView(this).apply {
            text = getString(R.string.bootstrap_instructions)
            textSize = 16f
            setTextColor(colorFromAttr(MaterialR.attr.colorOnSurfaceVariant))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        serverInput = TextView(this).apply { textSize = 16f; setTextColor(colorFromAttr(MaterialR.attr.colorOnSurface)) }
        connectionPanel.addView(serverInput, fieldParams(dp(20)))
        tokenStatus = TextView(this).apply { textSize = 14f; setTextColor(colorFromAttr(MaterialR.attr.colorOnSurfaceVariant)) }
        connectionPanel.addView(tokenStatus, fieldParams(dp(8)))
        wifiStatus = TextView(this).apply { textSize = 14f; setTextColor(colorFromAttr(MaterialR.attr.colorOnSurfaceVariant)) }
        connectionPanel.addView(wifiStatus, fieldParams(dp(8)))
        scan = materialButton(primary = false, icon = R.drawable.ic_setup_qr).apply {
            text = getString(R.string.bootstrap_scan)
            setOnClickListener {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE))
            }
        }
        connectionPanel.addView(scan, fieldParams(dp(12)))
        next = materialButton(primary = true, icon = R.drawable.ic_setup_arrow_forward).apply {
            setText(R.string.bootstrap_next)
            isEnabled = false
            setOnClickListener {
                val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                if (!dpm.isDeviceOwnerApp(packageName)) showMessage(R.string.bootstrap_owner_required)
                else checkConnection(ACTION_NEXT)
            }
        }
        connectionPanel.addView(next, fieldParams(dp(16)))
        usersPanel.addView(TextView(this).apply { setText(R.string.bootstrap_users_step_title); textSize = 24f }, fieldParams(0))
        usersPanel.addView(TextView(this).apply { text = getString(R.string.bootstrap_users_title); textSize = 16f }, fieldParams(dp(20)))
        usersPanel.addView(TextView(this).apply { setText(R.string.bootstrap_users_device_limit) }, fieldParams(dp(8)))
        userCount = TextView(this)
        usersPanel.addView(userCount, fieldParams(dp(8)))
        users = NumberPicker(this).apply {
            minValue = 0
            maxValue = UserSetupPlan.MAX_ADDITIONAL_USERS
            value = session.userTarget.coerceIn(minValue, maxValue)
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
            setOnValueChangedListener { _, _, selected -> session.userTarget = selected; refreshUserCount() }
        }
        usersPanel.addView(users, fieldParams(dp(8)))
        submit = materialButton(primary = true, icon = R.drawable.ic_setup_arrow_forward).apply {
            text = getString(R.string.bootstrap_review_next)
            setOnClickListener { showReviewStep(true) }
        }
        usersPanel.addView(submit, fieldParams(dp(16)))
        back = materialButton(primary = false, icon = R.drawable.ic_setup_arrow_back).apply {
            setText(R.string.bootstrap_back)
            setOnClickListener { showUsersStep(false) }
        }
        usersPanel.addView(back, fieldParams(dp(8)))
        reviewPanel.addView(TextView(this).apply { setText(R.string.bootstrap_review_title); textSize = 24f }, fieldParams(0))
        reviewDetails = TextView(this).apply { textSize = 16f }
        reviewPanel.addView(reviewDetails, fieldParams(dp(20)))
        reviewPanel.addView(TextView(this).apply { setText(R.string.bootstrap_review_locked) }, fieldParams(dp(12)))
        confirm = materialButton(primary = true, icon = R.drawable.ic_v2_check).apply { setText(R.string.bootstrap_connect); setOnClickListener { checkConnection(ACTION_ENROLL) } }
        reviewPanel.addView(confirm, fieldParams(dp(16)))
        reviewBack = materialButton(primary = false, icon = R.drawable.ic_setup_arrow_back).apply { setText(R.string.bootstrap_back); setOnClickListener { showReviewStep(false) } }
        reviewPanel.addView(reviewBack, fieldParams(dp(8)))
        progress = ProgressBar(this).apply { visibility = View.GONE; isIndeterminate = true }
        column.addView(progress, fieldParams(dp(8)))
        message = TextView(this).apply {
            textSize = 14f
            setTextColor(colorFromAttr(MaterialR.attr.colorOnSurfaceVariant))
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(message, fieldParams(dp(12)))
        retryNetwork = materialButton(primary = false, icon = R.drawable.ic_setup_refresh).apply {
            setText(R.string.bootstrap_network_retry)
            visibility = View.GONE
            setOnClickListener { session.pendingNetworkAction?.let(::checkConnection) }
        }
        column.addView(retryNetwork, fieldParams(dp(8)))
        networkSettings = materialButton(primary = false, icon = R.drawable.ic_setup_settings).apply {
            setText(R.string.bootstrap_network_settings)
            visibility = View.GONE
            setOnClickListener { openNetworkSettings() }
        }
        column.addView(networkSettings, fieldParams(dp(8)))
        useCurrentNetwork = materialButton(primary = false, icon = R.drawable.ic_setup_wifi).apply {
            setText(R.string.bootstrap_wifi_use_current)
            visibility = View.GONE
            setOnClickListener {
                session.useExistingConnection = true
                session.pendingNetworkAction?.let(::checkConnection)
            }
        }
        column.addView(useCurrentNetwork, fieldParams(dp(8)))

        // An explicit ADB launch may provide these values; confirmation is always required.
        val server = intent.getStringExtra(EXTRA_SERVER_URL).orEmpty()
        val token = intent.getStringExtra(EXTRA_ENROLL_TOKEN).orEmpty()
        intent.removeExtra(EXTRA_SERVER_URL)
        intent.removeExtra(EXTRA_ENROLL_TOKEN)
        if (server.isNotEmpty() || token.isNotEmpty()) {
            session.initialServer = server
            session.initialToken = token
        }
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
                session.server = null
                session.token = null
                session.initialServer = null
                session.initialToken = null
                session.wifi = null
                session.selectingUsers = false
                showMessage(R.string.bootstrap_already_configured)
            } else {
                scan.isEnabled = true
                if (session.server != null && session.token != null) {
                    serverInput.text = session.server
                    tokenStatus.setText(R.string.bootstrap_token_received)
                    renderWifiStatus()
                    next.isEnabled = true
                    if (session.selectingUsers) {
                        val reviewing = session.reviewing
                        showUsersStep(true)
                        if (reviewing) showReviewStep(true)
                    }
                } else if (session.initialServer != null || session.initialToken != null) {
                    val initialServer = session.initialServer.orEmpty()
                    val initialToken = session.initialToken.orEmpty()
                    session.initialServer = null
                    session.initialToken = null
                    if (!setValues(initialServer, initialToken)) showMessage(R.string.bootstrap_invalid_qr)
                }
                ready = true
                recheckAfterSettings()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        recheckAfterSettings()
    }

    private fun recheckAfterSettings() {
        if (!ready || !session.waitingForNetworkSettings) return
        session.waitingForNetworkSettings = false
        session.pendingNetworkAction?.let(::checkConnection)
    }

    private fun openNetworkSettings() {
        val intent = Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS)
        try {
            session.waitingForNetworkSettings = true
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            session.waitingForNetworkSettings = false
            showMessage(R.string.bootstrap_network_settings_unavailable)
        } catch (_: SecurityException) {
            session.waitingForNetworkSettings = false
            showMessage(R.string.bootstrap_network_settings_unavailable)
        }
    }

    private fun checkConnection(action: Int) {
        if (checking || saving || !ready) return
        val server = session.server ?: return
        if (session.token.isNullOrBlank()) return
        session.pendingNetworkAction = action
        checking = true
        next.isEnabled = false
        scan.isEnabled = false
        submit.isEnabled = false
        back.isEnabled = false
        confirm.isEnabled = false
        reviewBack.isEnabled = false
        progress.visibility = View.VISIBLE
        retryNetwork.visibility = View.GONE
        networkSettings.visibility = View.GONE
        useCurrentNetwork.visibility = View.GONE
        showMessage(R.string.bootstrap_network_checking)
        lifecycleScope.launch {
            try {
                val wifi = session.wifi
                if (action == ACTION_NEXT && wifi != null && !session.wifiConnected && !session.useExistingConnection) {
                    showMessage(R.string.bootstrap_wifi_connecting)
                    val wifiResult = BootstrapWifiConnector.connect(applicationContext, wifi, session.wifiNetworkId) {
                        session.wifiNetworkId = it
                    }
                    if (wifiResult != BootstrapWifiConnector.Result.CONNECTED) {
                        showNetworkFailure(if (wifiResult == BootstrapWifiConnector.Result.EXISTING_NETWORK)
                            R.string.bootstrap_wifi_existing else R.string.bootstrap_wifi_failed)
                        useCurrentNetwork.visibility = View.VISIBLE
                        return@launch
                    }
                    session.wifiConnected = true
                }
                showMessage(R.string.bootstrap_network_checking)
                when (checkServer(server)) {
                    ServerReachability.Result.AVAILABLE -> {
                        session.pendingNetworkAction = null
                        if (action == ACTION_NEXT) showUsersStep(true) else saveAndEnroll()
                    }
                    ServerReachability.Result.SERVER_ERROR -> showNetworkFailure(R.string.bootstrap_network_server_error)
                    ServerReachability.Result.TLS_ERROR -> showNetworkFailure(R.string.bootstrap_network_tls_error)
                    ServerReachability.Result.UNREACHABLE -> {
                        if (action == ACTION_NEXT && !session.useExistingConnection) session.wifiConnected = false
                        showNetworkFailure(R.string.bootstrap_network_unreachable)
                    }
                }
            } finally {
                checking = false
                progress.visibility = View.GONE
                if (!saving) {
                    next.isEnabled = true
                    scan.isEnabled = true
                    submit.isEnabled = true
                    back.isEnabled = true
                    confirm.isEnabled = true
                    reviewBack.isEnabled = true
                }
            }
        }
    }

    private fun showNetworkFailure(resource: Int) {
        showMessage(resource)
        retryNetwork.visibility = View.VISIBLE
        networkSettings.visibility = View.VISIBLE
    }

    private fun setValues(server: String, token: String): Boolean {
        session.pendingNetworkAction = null
        retryNetwork.visibility = View.GONE
        networkSettings.visibility = View.GONE
        useCurrentNetwork.visibility = View.GONE
        val normalized = ServerUrls.normalize(server)
        val valid = normalized != null && normalized.startsWith("https://") && token.isNotBlank()
        session.server = normalized.takeIf { valid }
        session.token = token.trim().takeIf { valid }
        serverInput.text = session.server.orEmpty()
        if (valid) tokenStatus.setText(R.string.bootstrap_token_received) else tokenStatus.text = ""
        next.isEnabled = valid && !isConfigurationLocked(applicationContext)
        if (valid) message.text = ""
        return valid
    }

    private fun showUsersStep(show: Boolean) {
        session.reviewing = false
        session.pendingNetworkAction = null
        retryNetwork.visibility = View.GONE
        networkSettings.visibility = View.GONE
        useCurrentNetwork.visibility = View.GONE
        session.selectingUsers = show
        connectionPanel.visibility = if (show) View.GONE else View.VISIBLE
        usersPanel.visibility = if (show) View.VISIBLE else View.GONE
        reviewPanel.visibility = View.GONE
        usersBack.isEnabled = show
        message.text = ""
        if (show) refreshUserCount()
    }

    private fun showReviewStep(show: Boolean) {
        session.reviewing = show
        session.selectingUsers = true
        session.pendingNetworkAction = null
        retryNetwork.visibility = View.GONE
        networkSettings.visibility = View.GONE
        useCurrentNetwork.visibility = View.GONE
        connectionPanel.visibility = View.GONE
        usersPanel.visibility = if (show) View.GONE else View.VISIBLE
        reviewPanel.visibility = if (show) View.VISIBLE else View.GONE
        usersBack.isEnabled = true
        message.text = ""
        if (show) reviewDetails.text = getString(R.string.bootstrap_review_details, session.server.orEmpty(), users.value, userCount.text)
        else refreshUserCount()
    }

    private fun renderWifiStatus() {
        val wifi = session.wifi
        wifiStatus.text = if (wifi == null) "" else getString(R.string.bootstrap_wifi_network, wifi.ssid)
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

    private fun stepCard(content: LinearLayout): MaterialCardView = MaterialCardView(this).apply {
        setCardBackgroundColor(colorFromAttr(MaterialR.attr.colorSurfaceContainerLow))
        strokeColor = colorFromAttr(MaterialR.attr.colorOutlineVariant)
        strokeWidth = dp(1)
        content.setPadding(dp(20), dp(20), dp(20), dp(20))
        addView(content)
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

    private fun colorFromAttr(attribute: Int): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(attribute, value, true)
        return if (value.resourceId != 0) getColor(value.resourceId) else value.data
    }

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
        val server = session.server
        if (server == null || !server.startsWith("https://")) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_invalid_server)
            return
        }
        val token = session.token
        if (token.isNullOrBlank()) {
            SETUP_IN_PROGRESS.set(false)
            showMessage(R.string.bootstrap_token_required)
            return
        }

        saving = true
        submit.isEnabled = false
        back.isEnabled = false
        confirm.isEnabled = false
        reviewBack.isEnabled = false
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
                    session.token = null
                    session.wifi = null
                    com.mdmesh.agent.admin.AdminReceiver.setStableOrganizationId(applicationContext)
                    CheckInWorker.schedule(this@BootstrapActivity)
                    CheckInWorker.scheduleNow(this@BootstrapActivity)
                    CheckInService.start(this@BootstrapActivity)
                    startActivity(Intent(this@BootstrapActivity, UsersSetupActivity::class.java))
                    setResult(RESULT_OK)
                    finish()
                } else {
                    if (isConfigurationLocked(applicationContext)) {
                        submit.isEnabled = false
                        scan.isEnabled = false
                        showMessage(R.string.bootstrap_save_failed_locked)
                    } else {
                        saving = false
                        scan.isEnabled = true
                        next.isEnabled = true
                        submit.isEnabled = true
                        back.isEnabled = true
                        confirm.isEnabled = true
                        reviewBack.isEnabled = true
                        showMessage(R.string.bootstrap_save_failed)
                    }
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
        private const val ACTION_NEXT = 1
        private const val ACTION_ENROLL = 2
        val SETUP_IN_PROGRESS = AtomicBoolean(false)

        /** Whether the manual configuration has been committed; an exported activity cannot edit it again. */
        fun isConfigurationLocked(context: android.content.Context): Boolean =
            context.getSharedPreferences(LOCK_FILE, android.content.Context.MODE_PRIVATE).getBoolean(LOCK_KEY, false)

        private fun lockConfiguration(context: android.content.Context): Boolean =
            context.getSharedPreferences(LOCK_FILE, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(LOCK_KEY, true).commit()
    }
}
