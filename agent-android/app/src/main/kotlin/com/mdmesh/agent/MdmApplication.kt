package com.mdmesh.agent

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.mdmesh.agent.provisioning.EnrollmentHideDevice
import com.mdmesh.agent.service.WakeKeepAlive
import com.mdmesh.agent.service.UserAppAccess
import com.mdmesh.agent.vpn.WireGuardController
import com.mdmesh.core.config.ConfigApplier
import com.mdmesh.core.di.AgentScope
import com.mdmesh.core.kiosk.AndroidUserSetup
import com.mdmesh.core.kiosk.KioskGuard
import com.mdmesh.core.kiosk.SetupQuiet
import com.mdmesh.core.sync.CheckInWorker
import com.mdmesh.core.sync.KioskGuardWorker
import com.mdmesh.kiosk.OverlayAccess
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Hilt application root. Also supplies the Hilt-aware [HiltWorkerFactory] so
 * WorkManager can construct injected workers ([CheckInWorker]), and schedules the
 * periodic check-in on startup.
 */
@HiltAndroidApp
class MdmApplication : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var userSetup: AndroidUserSetup
    @Inject lateinit var setupQuiet: SetupQuiet
    @Inject lateinit var kioskGuard: KioskGuard
    @Inject lateinit var configApplier: Lazy<ConfigApplier>
    @Inject @AgentScope lateinit var scope: CoroutineScope
    @Inject internal lateinit var wireGuard: WireGuardController

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    @Inject lateinit var protection: ExploitProtection

    override fun onCreate() {
        super.onCreate()
        // A killed pilot session can leave a persistent component override across upgrades.
        runCatching { com.mdmesh.remote.SupportService.disableInput(this) }
            .onFailure { Log.w("MdmApplication", "Could not reset support input", it) }
        // Also runs when an older secondary installation first starts after upgrading.
        scope.launch(Dispatchers.IO) { UserAppAccess(this@MdmApplication).prepare() }
        if (!(getSystemService(USER_SERVICE) as android.os.UserManager).isSystemUser) return
        protection.watch(scope)
        wireGuard.watch()
        CheckInWorker.schedule(this)   // periodic reconcile (WorkManager floor)
        CheckInWorker.scheduleOnProcessStart(this) // prompt check-in on every cold start (install, reboot, kill)
        WakeKeepAlive.schedule(this)   // doze-proof reconcile heartbeat
        scope.launch {
            runCatching { configApplier.get().maintainWifiRadio() }
                .onSuccess { if (it != null) Log.w("MdmApplication", "Wi-Fi maintenance failed: $it") }
                .onFailure {
                    if (it is CancellationException) throw it
                    Log.w("MdmApplication", "Wi-Fi maintenance failed", it)
                }
        }
        // Overlay access is read again once per process, and whenever a kiosk app's changes (KioskGuard).
        OverlayAccess(this).watch { pkg -> if (kioskGuard.overlayAccessChanged(pkg)) KioskGuardWorker.schedule(this) }
        KioskGuardWorker.schedule(this)
        // A kiosk still waiting for the setup wizard (a killed process, a reboot): off the main thread.
        scope.launch { runCatching { userSetup.resume() }.onFailure { Log.w("MdmApplication", "setup wait", it) } }
        // Crash dialogs held back since enrollment, lifted once setup completed or the wait's cap passed.
        scope.launch { runCatching { setupQuiet.resume() }.onFailure { Log.w("MdmApplication", "setup quiet", it) } }
        // The wizard restarts after enrollment hid an OEM's setup apps, if a process death cut them short.
        scope.launch {
            runCatching { EnrollmentHideDevice.resume(this@MdmApplication, setupQuiet, scope) }
                .onFailure { Log.w("MdmApplication", "enrollment hide", it) }
            runCatching { EnrollmentHideDevice.homeRecovery(this@MdmApplication).check() }
                .onFailure { Log.w("MdmApplication", "launcher recovery", it) }
        }
    }
}
