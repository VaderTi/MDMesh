package com.mdmesh.agent

import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.mdmesh.agent.ui.SystemBars
import com.mdmesh.core.di.AgentScope
import com.mdmesh.remote.SupportListener
import com.mdmesh.remote.SupportService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
@Suppress("TooManyFunctions") // Activity and SupportListener callbacks share this screen's lifetime.
class SupportActivity : ComponentActivity(), SupportListener {
    override val controlEnabled = BuildConfig.SUPPORT_CONTROL
    @Inject internal lateinit var client: SupportClient
    @Inject @AgentScope lateinit var agentScope: CoroutineScope
    private lateinit var files: SupportFiles
    private lateinit var status: TextView
    private var invite: SupportReply? = null
    private var poll: Job? = null
    private var accept: Job? = null
    private var control: Job? = null
    private var ended = false
    private var started = false
    private var awaitingConsent = false

    private val projection = registerForActivityResult(StartActivityForResult()) { result ->
        val data = result.data
        val current = invite
        if (!awaitingConsent || ended) return@registerForActivityResult
        awaitingConsent = false
        val approved = result.resultCode == RESULT_OK && eligible()
        if (approved && current != null && data != null) {
            runCatching { startSharing(current, data) }.onFailure { endSession() }
        } else {
            endSession()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!eligible() || savedInstanceState != null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        setContentView(R.layout.activity_support)
        SystemBars.fit(this, findViewById(R.id.support_root), getColor(R.color.mdm_app))
        status = findViewById(R.id.support_status)
        status.setText(R.string.support_waiting)
        files = SupportFiles(this, ::revoke) { addLine(getString(it)) }
        button(R.id.support_stop) {
            endSession()
            finish()
        }
        button(R.id.support_share) { requestProjection() }
        button(R.id.support_send) { sendChat() }
        button(R.id.support_settings) {
            revoke()
            runCatching {
                SupportService.prepareInput(this)
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure { failure() }
        }
        button(R.id.support_revoke, ::revoke)
        poll = network { watchSession() }
    }

    private fun eligible() = diagnosticsOwnerEligible(this) && !StatusActivity.inKiosk(this)

    private fun button(id: Int, click: () -> Unit) {
        findViewById<Button>(id).setOnClickListener {
            if (hasWindowFocus() && !isFinishing) click()
        }
    }

    private fun network(task: suspend () -> Unit) = lifecycleScope.launch {
        runCatching { task() }.onFailure {
            if (it is CancellationException) throw it
            endSession()
        }
    }

    private suspend fun watchSession() {
        while (!ended) {
            check(eligible())
            val id = invite?.sessionId
            val reply = client.post("poll", id)
            if (id == null && reply.state == "pending") {
                check(!reply.offer.isNullOrBlank() && !reply.operator.isNullOrBlank())
                check(reply.validFor(requireNotNull(reply.sessionId), System.currentTimeMillis()))
                invite = reply
                status.text = getString(R.string.support_invite, reply.operator)
                findViewById<Button>(R.id.support_share).isVisible = true
            } else if (id != null) {
                check(reply.validFor(id, System.currentTimeMillis()))
            } else {
                check(reply.state == "idle")
            }
            delay(POLL_MS)
        }
    }

    private fun requestProjection() {
        if (ended || awaitingConsent || started) return
        awaitingConsent = true
        findViewById<Button>(R.id.support_share).isVisible = false
        runCatching {
            val manager = requireNotNull(getSystemService(MediaProjectionManager::class.java))
            val config = MediaProjectionConfig.createConfigForDefaultDisplay()
            projection.launch(manager.createScreenCaptureIntent(config))
        }.onFailure { endSession() }
    }

    private fun startSharing(current: SupportReply, data: Intent) {
        val id = requireNotNull(current.sessionId)
        check(current.validFor(id, System.currentTimeMillis()))
        status.setText(R.string.support_connecting)
        started = true
        val ice = current.iceServers.map { com.mdmesh.remote.TurnServer(it.urls, it.username, it.credential) }
        SupportService.start(this, id, requireNotNull(current.offer), data, this, ice)
    }

    override fun onAnswer(sdp: String) {
        val id = invite?.sessionId ?: return
        if (ended || accept != null) return
        accept = network {
            val reply = client.post("accept", id, sdp)
            check(reply.state == "active" && reply.validFor(id, System.currentTimeMillis()))
        }
    }

    override fun onConnected() {
        if (ended) return
        status.text = getString(R.string.support_active, invite?.operator)
        showConnected(true)
    }

    private fun showConnected(show: Boolean) {
        listOf(
            R.id.support_settings, R.id.support_revoke, R.id.support_message,
            R.id.support_send, R.id.support_file, R.id.support_history,
        ).forEach { findViewById<View>(it).isVisible = show }
        findViewById<View>(R.id.support_settings).isVisible = show && controlEnabled
    }

    override fun onControl(request: Long) {
        if (ended) return
        if (!controlEnabled || !SupportService.inputReady()) {
            if (controlEnabled) addLine(getString(R.string.support_settings))
            SupportService.decide(this, request, false)
            return
        }
        control?.cancel()
        findViewById<TextView>(R.id.support_request).text = getString(R.string.support_request, invite?.operator)
        showRequest(true)
        button(R.id.support_allow) { decide(request, true) }
        button(R.id.support_deny) { decide(request, false) }
        control = lifecycleScope.launch {
            delay(REQUEST_MS)
            showRequest(false)
        }
    }

    private fun showRequest(show: Boolean) {
        listOf(R.id.support_request, R.id.support_allow, R.id.support_deny).forEach {
            findViewById<View>(it).isVisible = show
        }
    }

    private fun revoke() {
        control?.cancel()
        showRequest(false)
        SupportService.revoke()
    }

    private fun decide(request: Long, allow: Boolean) {
        if (ended || !eligible()) return endSession()
        control?.cancel()
        showRequest(false)
        SupportService.decide(this, request, allow && !isInMultiWindowMode)
    }

    private fun sendChat() {
        val field = findViewById<EditText>(R.id.support_message)
        val message = field.text.toString().trim()
        if (message.isBlank()) return
        if (SupportService.chat(message)) {
            field.text.clear()
            addLine(getString(R.string.support_mine, message))
        } else {
            failure()
        }
    }

    private fun failure() = addLine(getString(R.string.support_failure))

    override fun onChat(text: String) {
        if (!ended) addLine(getString(R.string.support_theirs, text.take(MAX_MESSAGE)))
    }

    private fun addLine(line: String) {
        val history = findViewById<TextView>(R.id.support_history)
        history.text = listOf(line, history.text).joinToString("\n").take(MAX_HISTORY)
    }

    override fun onFile(name: String, data: ByteArray) = !ended && files.receive(name, data)

    override fun onReceipt(name: String, accepted: Boolean?) {
        val label = when (accepted) {
            true -> R.string.support_received
            false -> R.string.support_rejected
            null -> R.string.support_unconfirmed
        }
        if (!ended) addLine(getString(label, name))
    }

    override fun onEnded() = endSession()

    override fun onDestroy() {
        if (::status.isInitialized) endSession()
        super.onDestroy()
    }

    private fun endSession() {
        if (ended) return
        ended = true
        poll?.cancel()
        accept?.cancel()
        control?.cancel()
        if (started) SupportService.stop()
        files.close()
        showConnected(false)
        showRequest(false)
        findViewById<View>(R.id.support_share).isVisible = false
        status.setText(R.string.support_ended)
        val id = invite?.sessionId ?: return
        invite = null
        val api = client
        agentScope.launch(Dispatchers.IO) {
            runCatching { api.post("stop", id) }.onFailure { android.util.Log.w("Support", "Stop not acknowledged") }
        }
    }

    private companion object {
        const val POLL_MS = 3_000L
        const val REQUEST_MS = 60_000L
        const val MAX_MESSAGE = 2_000
        const val MAX_HISTORY = 20_000
    }
}
