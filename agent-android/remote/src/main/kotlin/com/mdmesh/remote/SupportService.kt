package com.mdmesh.remote

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import org.json.JSONObject
import org.webrtc.DataChannel
import java.util.UUID

/** Continue releasing independent resources if a platform callback has already disposed one. */
internal inline fun cleanup(action: () -> Unit) {
    runCatching(action).onFailure {
        android.util.Log.w("Support", "Resource cleanup failed: ${it.javaClass.simpleName}")
    }
}

interface SupportListener {
    val controlEnabled: Boolean
    fun onAnswer(sdp: String)
    fun onConnected()
    fun onChat(text: String)
    fun onFile(name: String, data: ByteArray): Boolean
    fun onReceipt(name: String, accepted: Boolean?)
    fun onControl(request: Long)
    fun onEnded()
}

class TurnServer(val urls: String, val username: String, val credential: String)

private class Invitation(
    val id: String, val offer: String, val consent: Intent, val listener: SupportListener,
    val ice: List<TurnServer>, val returnTo: PendingIntent,
)

/** The non-exported service can only consume a pending, in-process local approval once. */
@Suppress("TooManyFunctions") // Android lifecycle and active projection callbacks.
class SupportService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var peer: ScreenPeer? = null
    private var channel: SupportChannel? = null
    private var invite: Invitation? = null
    private var permission: LocalControlConsent? = null
    private var request = 0L
    private var deadline = 0L
    private var orientation = 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = pending
        pending = null
        if (intent?.action == STOP || session == null || active != null) {
            stop()
            stopSelf()
        } else {
            active = this
            invite = session
            runCatching { begin(session) }.onFailure { stop() }
        }
        return START_NOT_STICKY
    }

    private fun begin(session: Invitation) {
        check(unlocked())
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        permission = LocalControlConsent(session.id, SystemClock::elapsedRealtime)
        orientation = resources.configuration.orientation
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val scale = minOf(1.0, SHORT_EDGE.toDouble() / minOf(bounds.width(), bounds.height()))
        val width = (bounds.width() * scale).toInt() and EVEN_MASK
        val height = (bounds.height() * scale).toInt() and EVEN_MASK
        deadline = SystemClock.elapsedRealtime() + CONNECT_MS
        val connection = ScreenPeer(applicationContext, session.listener::onAnswer, ::attach, ::finishSession)
        peer = connection
        connection.open(session.offer, session.consent, width, height, session.ice)
        checkSession()
    }

    private fun notification(): Notification {
        val title = getString(R.string.sharing_screen)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW),
        )
        val stop = Intent(this, SupportService::class.java).setAction(STOP)
        val button = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(invite?.returnTo)
            .setContentTitle(title).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_sharing), button).build()).build()
    }

    private fun attach(data: DataChannel) {
        check(channel == null)
        channel = SupportChannel(data, checkNotNull(invite).listener, ::message, ::finishSession)
        channel?.begin()
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun checkSession() {
        val now = SystemClock.elapsedRealtime()
        if (!unlocked() || now >= deadline) {
            finishSession()
        } else {
            if (request != 0L && permission?.current() == LocalControlConsent.State.VIEW_ONLY) revoke()
            handler.postDelayed(::checkSession, TICK_MS)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Never apply coordinates from a frame with different geometry.
        if (newConfig.orientation != orientation) finishSession()
    }

    private fun message(packet: JSONObject) {
        val session = invite ?: return
        val access = checkNotNull(permission)
        val now = SystemClock.elapsedRealtime()
        if (!unlocked() || now >= deadline) {
            finishSession()
            return
        }
        when (packet.getString("type")) {
            "frame" -> {
                deadline = now + STALE_MS
                access.onShowing(session.id, peer?.inputReady() == true)
            }
            "control" -> {
                val number = packet.getLong("request")
                if (session.listener.controlEnabled && access.requestControl(session.id, number)) {
                    request = number
                    session.listener.onControl(number)
                } else {
                    channel?.send(JSONObject().put("type", "decision").put("request", number).put("grant", ""))
                }
            }
            "gesture" -> {
                val grant = UUID.fromString(packet.getString("grant"))
                if (peer?.inputReady() == true &&
                    access.consumeGesture(session.id, packet.getLong("request"), grant, packet.getLong("sequence"))
                ) {
                    InputInjectionService.perform(packet)
                }
            }
        }
    }

    private fun decision() {
        channel?.send(JSONObject().put("type", "decision").put("request", request)
            .put("grant", permission?.activeGrantId()?.toString().orEmpty()))
        if (permission?.activeGrantId() == null) request = 0
    }

    private fun finishSession() {
        if (active !== this) return
        active = null
        permission?.end()
        handler.removeCallbacksAndMessages(null)
        val listener = invite?.listener
        invite = null
        cleanup { channel?.close() }
        cleanup { peer?.close() }
        cleanup { disableInput(this) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        listener?.onEnded()
    }

    override fun onDestroy() {
        finishSession()
        super.onDestroy()
    }

    companion object {
        private const val STOP = "com.mdmesh.remote.stop"
        private const val CHANNEL = "mdmesh_support"
        private const val NOTIFICATION = 4681
        private const val SHORT_EDGE = 720
        private const val EVEN_MASK = -2
        private const val CONNECT_MS = 45_000L
        private const val STALE_MS = 5_000L
        private const val TICK_MS = 250L
        private var pending: Invitation? = null
        private var active: SupportService? = null

        @Suppress("LongParameterList") // Explicit consent and operator session data must arrive together.
        fun start(
            context: android.app.Activity, sessionId: String, offer: String, consent: Intent,
            listener: SupportListener, ice: List<TurnServer>,
        ) {
            if (pending != null || active != null) {
                listener.onEnded()
                return
            }
            val returnTo = PendingIntent.getActivity(
                context, 0, Intent(context, context.javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            pending = Invitation(sessionId, offer, consent, listener, ice, returnTo)
            runCatching { context.startForegroundService(Intent(context, SupportService::class.java)) }
                .onFailure { stop() }
        }

        fun prepareInput(context: android.app.Activity) {
            val service = checkNotNull(active)
            val listener = checkNotNull(service.invite).listener
            check(listener === context && listener.controlEnabled && service.unlocked())
            check(context.hasWindowFocus() && !context.isInMultiWindowMode && service.channel != null)
            changeInput(context, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        }

        fun disableInput(context: Context) {
            val component = ComponentName(context, InputInjectionService::class.java)
            val state = context.packageManager.getComponentEnabledSetting(component)
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                changeInput(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            }
        }

        private fun changeInput(context: Context, mode: Int) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, InputInjectionService::class.java), mode, PackageManager.DONT_KILL_APP,
            )
        }

        fun chat(text: String) = active?.channel?.chat(text) == true
        fun file(name: String, data: ByteArray) = active?.channel?.file(name, data) == true

        fun inputReady() = InputInjectionService.ready()

        fun decide(listener: SupportListener, request: Long, allow: Boolean) {
            val service = active ?: return
            val session = service.invite?.takeIf { it.listener === listener } ?: return
            val permitted = allow && listener.controlEnabled && service.unlocked() &&
                service.peer?.inputReady() == true && InputInjectionService.ready()
            if (service.permission?.decideLocally(session.id, request, permitted) == true) {
                InputInjectionService.resetWindow(permitted)
                service.decision()
            }
        }

        fun revoke() {
            InputInjectionService.resetWindow()
            val service = active ?: return
            service.permission?.revokeLocally()
            if (service.request != 0L) service.decision()
        }

        fun stop() {
            val waiting = pending
            pending = null
            active?.finishSession()
            waiting?.listener?.onEnded()
        }
    }
}
