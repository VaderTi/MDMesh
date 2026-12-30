package com.mdmesh.agent

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.mdmesh.core.net.MdmApi
import com.mdmesh.core.store.AgentDiagnostics
import com.mdmesh.core.store.DeviceIdentity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Local read-only diagnostics, gated by an administrator and kept only for this foreground visit. */
@AndroidEntryPoint
class DiagnosticsActivity : ComponentActivity() {
    @Inject lateinit var identity: DeviceIdentity
    @Inject lateinit var diagnostics: AgentDiagnostics
    @Inject lateinit var api: MdmApi

    private lateinit var panel: DiagnosticsPanel
    private val presenter by lazy { DiagnosticsPresenter(this) }
    private var work: Job? = null
    private var sessionEndsAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        if (!diagnosticsOwnerEligible(this) || StatusActivity.inKiosk(this)) {
            finish()
            return
        }
        bindViews()
    }

    private fun bindViews() {
        setContentView(R.layout.activity_diagnostics)
        panel = DiagnosticsPanel(this, presenter, ::requestApproval)
        findViewById<Button>(R.id.open_support).setOnClickListener {
            startActivity(Intent(this, SupportActivity::class.java))
        }
    }

    override fun onPause() {
        clearSession()
        super.onPause()
    }

    private fun requestApproval() {
        if (work?.isActive == true) return
        panel.starting()
        work = lifecycleScope.launch { runApproval() }
    }

    @Suppress("TooGenericExceptionCaught") // Keep network, parsing and storage failures inside the diagnostics screen.
    private suspend fun runApproval() {
        try {
            val seconds = DiagnosticsApprovalClient(api, identity).request(panel::showCode)
            sessionEndsAt = android.os.SystemClock.elapsedRealtime() + seconds * MILLIS_PER_SECOND
            if (!diagnosticsOwnerEligible(this) || StatusActivity.inKiosk(this)) {
                finish()
                return
            }
            showSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: DiagnosticsApprovalException) {
            showFailure(failure.messageRes)
        } catch (_: IllegalStateException) {
            showFailure(R.string.diagnostics_loading_failed)
        } catch (_: Exception) {
            showFailure(R.string.diagnostics_failed)
        }
    }

    private fun showFailure(messageRes: Int) {
        sessionEndsAt = 0L
        panel.showFailure(messageRes)
    }

    private suspend fun showSnapshot() {
        val snapshot = withContext(Dispatchers.IO) { diagnostics.snapshot() }
        if (!sessionIsActive()) return clearSession(expired = true)
        panel.showSnapshot(snapshot)
        val remaining = (sessionEndsAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        delay(remaining)
        clearSession(expired = true)
    }

    private fun sessionIsActive(): Boolean =
        android.os.SystemClock.elapsedRealtime() < sessionEndsAt &&
            diagnosticsOwnerEligible(this) && !StatusActivity.inKiosk(this)

    private fun clearSession(expired: Boolean = false) {
        work?.cancel()
        work = null
        sessionEndsAt = 0L
        if (::panel.isInitialized) panel.clear(expired)
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
