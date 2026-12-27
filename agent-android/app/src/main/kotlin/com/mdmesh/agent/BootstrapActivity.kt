package com.mdmesh.agent

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.provider.Settings
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mdmesh.devicepolicy.commitChanges
import com.mdmesh.agent.service.CheckInService
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.agent.di.AgentModule
import com.mdmesh.core.sync.LocalNetworkAccess
import com.mdmesh.core.config.ServerUrls
import com.mdmesh.core.sync.CheckInWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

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
    private lateinit var ui: BootstrapViews
    private val session: BootstrapSession by viewModels()
    private var saving = false
    private var checking = false
    private var ready = false
    internal var configurationAvailable: suspend () -> Boolean = { canConfigure(applicationContext) }
    internal var checkServer: suspend (String) -> ServerReachability.Result = ServerReachability::check
    private val usersBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!saving && !checking) {
                if (session.reviewing) showReviewStep(false) else showUsersStep(false)
            }
        }
    }
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val values = runCatching {
            val json = JSONObject(raw)
            val extras = json.getJSONObject("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE")
            Triple(
                extras.getString(EXTRA_SERVER_URL), extras.getString(EXTRA_ENROLL_TOKEN), BootstrapWifiQr.parse(json),
            )
        }.getOrNull()
        val badWifi = values?.third is BootstrapWifiQr.Result.Invalid
        if (values == null || badWifi || !setValues(values.first, values.second)) {
            session.wifi = null
            session.server = null
            session.token = null
            ui.serverInput.text = ""
            ui.tokenStatus.text = ""
            ui.wifiStatus.text = ""
            ui.next.isEnabled = false
            ui.message.setText(if (badWifi) R.string.bootstrap_wifi_invalid else R.string.bootstrap_invalid_qr)
        } else {
            session.wifi = (values.third as? BootstrapWifiQr.Result.Valid)?.wifi
            session.wifiNetworkId = null
            session.wifiConnected = false
            session.useExistingConnection = false
            ui.renderWifiStatus(session.wifi)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ui = BootstrapViews(this, session.userTarget)
        onBackPressedDispatcher.addCallback(this, usersBack)
        bindControls()
        // An explicit ADB launch may provide these values; confirmation is always required.
        val server = intent.getStringExtra(EXTRA_SERVER_URL).orEmpty()
        val token = intent.getStringExtra(EXTRA_ENROLL_TOKEN).orEmpty()
        intent.removeExtra(EXTRA_SERVER_URL)
        intent.removeExtra(EXTRA_ENROLL_TOKEN)
        if (server.isNotEmpty() || token.isNotEmpty()) {
            session.initialServer = server
            session.initialToken = token
        }
        ui.scan.isEnabled = false
        ui.refreshUserCount(this@BootstrapActivity)
        lifecycleScope.launch {
            val locked = withContext(Dispatchers.IO) {
                !runCatching { configurationAvailable() }.getOrDefault(false)
            }
            if (locked) {
                session.server = null
                session.token = null
                session.initialServer = null
                session.initialToken = null
                session.wifi = null
                session.selectingUsers = false
                ui.message.setText(R.string.bootstrap_already_configured)
            } else {
                ui.scan.isEnabled = true
                if (intent.getBooleanExtra(RETRY_ENROLLMENT, false)) {
                    ui.message.setText(R.string.users_setup_token_rejected)
                }
                if (session.server != null && session.token != null) {
                    ui.serverInput.text = session.server
                    ui.tokenStatus.setText(R.string.bootstrap_token_received)
                    ui.renderWifiStatus(session.wifi)
                    ui.next.isEnabled = true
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
                    if (!setValues(initialServer, initialToken)) ui.message.setText(R.string.bootstrap_invalid_qr)
                }
                ready = true
                recheckAfterSettings()
            }
        }
    }

    private fun bindControls() = with(ui) {
        scan.setOnClickListener {
            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setOrientationLocked(false))
        }
        next.setOnClickListener {
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isDeviceOwnerApp(packageName)) checkConnection(ACTION_NEXT)
            else ui.message.setText(R.string.bootstrap_owner_required)
        }
        users.setOnValueChangedListener { _, _, selected ->
            session.userTarget = selected
            ui.refreshUserCount(this@BootstrapActivity)
        }
        submit.setOnClickListener { showReviewStep(true) }
        back.setOnClickListener { showUsersStep(false) }
        confirm.setOnClickListener { checkConnection(ACTION_ENROLL) }
        reviewBack.setOnClickListener { showReviewStep(false) }
        retryNetwork.setOnClickListener { session.pendingNetworkAction?.let(::checkConnection) }
        networkSettings.setOnClickListener { openNetworkSettings() }
        useCurrentNetwork.setOnClickListener {
            session.useExistingConnection = true
            session.pendingNetworkAction?.let(::checkConnection)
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
        val intent = Intent(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            else Settings.ACTION_WIFI_SETTINGS,
        )
        try {
            session.waitingForNetworkSettings = true
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            session.waitingForNetworkSettings = false
            ui.message.setText(R.string.bootstrap_network_settings_unavailable)
        } catch (_: SecurityException) {
            session.waitingForNetworkSettings = false
            ui.message.setText(R.string.bootstrap_network_settings_unavailable)
        }
    }

    private fun checkConnection(action: Int) {
        val server = session.server ?: return
        val busy = checking || saving
        if (busy || !ready || session.token.isNullOrBlank()) return
        session.pendingNetworkAction = action
        checking = true
        ui.setBusy(true)
        ui.hideNetworkActions()
        ui.message.setText(R.string.bootstrap_network_checking)
        lifecycleScope.launch {
            try {
                if (action == ACTION_NEXT && !session.connectWifi(this@BootstrapActivity, ui)) return@launch
                ui.message.setText(R.string.bootstrap_network_checking)
                withContext(Dispatchers.IO) {
                    LocalNetworkAccess(applicationContext, AgentModule.provideDpmHandle(applicationContext)).ensure()
                }
                if (session.serverReady(checkServer(server), action == ACTION_NEXT, ui)) {
                    session.pendingNetworkAction = null
                    if (action == ACTION_NEXT) showUsersStep(true) else saveAndEnroll()
                }
            } finally {
                checking = false
                if (!saving) ui.setBusy(false) else ui.progress.visibility = View.GONE
            }
        }
    }


    private fun setValues(server: String, token: String): Boolean {
        session.pendingNetworkAction = null
        ui.hideNetworkActions()
        val normalized = ServerUrls.normalize(server)
        val valid = normalized != null && normalized.startsWith("https://") && token.isNotBlank()
        session.server = normalized.takeIf { valid }
        session.token = token.trim().takeIf { valid }
        ui.serverInput.text = session.server.orEmpty()
        if (valid) ui.tokenStatus.setText(R.string.bootstrap_token_received) else ui.tokenStatus.text = ""
        ui.next.isEnabled = valid && !isConfigurationLocked(applicationContext)
        if (valid) ui.message.text = ""
        return valid
    }

    private fun showUsersStep(show: Boolean) {
        session.reviewing = false
        session.pendingNetworkAction = null
        ui.hideNetworkActions()
        session.selectingUsers = show
        ui.connectionPanel.visibility = if (show) View.GONE else View.VISIBLE
        ui.usersPanel.visibility = if (show) View.VISIBLE else View.GONE
        ui.reviewPanel.visibility = View.GONE
        usersBack.isEnabled = show
        ui.message.text = ""
        if (show) ui.refreshUserCount(this@BootstrapActivity)
    }

    private fun showReviewStep(show: Boolean) {
        session.reviewing = show
        session.selectingUsers = true
        session.pendingNetworkAction = null
        ui.hideNetworkActions()
        ui.connectionPanel.visibility = View.GONE
        ui.usersPanel.visibility = if (show) View.GONE else View.VISIBLE
        ui.reviewPanel.visibility = if (show) View.VISIBLE else View.GONE
        usersBack.isEnabled = true
        ui.message.text = ""
        if (show) {
            ui.reviewDetails.text = getString(
                R.string.bootstrap_review_details, session.server.orEmpty(), ui.users.value, ui.userCount.text,
            )
        } else ui.refreshUserCount(this@BootstrapActivity)
    }



    private fun saveAndEnroll() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val server = session.server
        val token = session.token
        when {
            isConfigurationLocked(applicationContext) -> return
            !dpm.isDeviceOwnerApp(packageName) -> ui.message.setText(R.string.bootstrap_owner_required)
            server == null || !server.startsWith("https://") -> ui.message.setText(R.string.bootstrap_invalid_server)
            token.isNullOrBlank() -> ui.message.setText(R.string.bootstrap_token_required)
            SETUP_IN_PROGRESS.compareAndSet(false, true) -> {
                saving = true
                ui.setBusy(true)
                ui.message.setText(R.string.bootstrap_saving)
                lifecycleScope.launch {
                    val saved = try {
                        runCatching { saveEnrollment(applicationContext, server, token, ui.users.value) }
                            .getOrDefault(false)
                    } finally {
                        SETUP_IN_PROGRESS.set(false)
                    }
                    if (saved || isConfigurationLocked(applicationContext)) {
                        session.token = null
                        session.wifi = null
                        if (saved) startEnrollment(applicationContext)
                        startActivity(Intent(this@BootstrapActivity, UsersSetupActivity::class.java))
                        setResult(if (saved) RESULT_OK else RESULT_CANCELED)
                        finish()
                    } else {
                        saving = false
                        ui.setBusy(false)
                        ui.message.setText(R.string.bootstrap_save_failed)
                    }
                }
            }
        }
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

        internal fun setLocked(context: android.content.Context, locked: Boolean): Boolean =
            context.getSharedPreferences(LOCK_FILE, android.content.Context.MODE_PRIVATE)
                .commitChanges { putBoolean(LOCK_KEY, locked) }
    }
}

private fun startEnrollment(context: android.content.Context) {
    AdminReceiver.setStableOrganizationId(context)
    CheckInWorker.schedule(context)
    CheckInWorker.scheduleNow(context)
    CheckInService.start(context)
}

private suspend fun BootstrapSession.connectWifi(activity: Activity, ui: BootstrapViews): Boolean {
    val network = wifi
    if (network == null || wifiConnected || useExistingConnection) return true
    ui.message.setText(R.string.bootstrap_wifi_connecting)
    val result = BootstrapWifiConnector.connect(activity.applicationContext, network, wifiNetworkId) {
        wifiNetworkId = it
    }
    wifiConnected = result == BootstrapWifiConnector.Result.CONNECTED
    if (!wifiConnected) {
        ui.message.setText(
            if (result == BootstrapWifiConnector.Result.EXISTING_NETWORK) R.string.bootstrap_wifi_existing
            else R.string.bootstrap_wifi_failed,
        )
        ui.retryNetwork.visibility = View.VISIBLE
        ui.networkSettings.visibility = View.VISIBLE
        ui.useCurrentNetwork.visibility = View.VISIBLE
    }
    return wifiConnected
}

private fun BootstrapSession.serverReady(
    result: ServerReachability.Result,
    connecting: Boolean,
    ui: BootstrapViews,
): Boolean {
    val error = when (result) {
        ServerReachability.Result.AVAILABLE -> return true
        ServerReachability.Result.SERVER_ERROR -> R.string.bootstrap_network_server_error
        ServerReachability.Result.TLS_ERROR -> R.string.bootstrap_network_tls_error
        ServerReachability.Result.UNREACHABLE -> {
            if (connecting && !useExistingConnection) wifiConnected = false
            R.string.bootstrap_network_unreachable
        }
    }
    ui.message.setText(error)
    ui.retryNetwork.visibility = View.VISIBLE
    ui.networkSettings.visibility = View.VISIBLE
    return false
}

private fun BootstrapViews.renderWifiStatus(wifi: BootstrapWifi?) {
    wifiStatus.text = if (wifi == null) "" else wifiStatus.context.getString(R.string.bootstrap_wifi_network, wifi.ssid)
}

private fun BootstrapViews.refreshUserCount(activity: Activity) = with(activity) {
    val count = runCatching {
        val dpm = getSystemService(Activity.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) null
        else dpm.getSecondaryUsers(AdminReceiver.componentName(this)).size
    }.getOrNull()
    userCount.text = if (count == null) getString(R.string.bootstrap_users_unavailable)
        else getString(R.string.bootstrap_users_count, count, UserSetupPlan.missing(users.value, count))
}
