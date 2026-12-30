package com.mdmesh.remote

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

private val iceCandidate =
    Regex("""^a=candidate:\S+(?:[ \t]+\S+){5}[ \t]+typ[ \t]+(host|srflx|prflx|relay)(?:[ \t]|$)""")

internal fun hasIceCandidate(sdp: String, requireRelay: Boolean = false): Boolean =
    sdp.lineSequence().any { line ->
        val type = iceCandidate.find(line)?.groupValues?.last()
        type != null && (!requireRelay || type == "relay")
    }

/** One locally approved projection. Marshal native callbacks onto main before touching session state. */
@Suppress("TooManyFunctions") // PeerConnection.Observer requires all signalling callbacks.
internal class ScreenPeer(
    private val context: Context,
    private val onAnswer: (String) -> Unit,
    private val onChannel: (DataChannel) -> Unit,
    private val onStop: () -> Unit,
) : PeerConnection.Observer {
    private val main = Handler(Looper.getMainLooper())
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var texture: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var capture: ScreenCapturerAndroid? = null
    private var connection: PeerConnection? = null
    private var closed = false
    private var answered = false
    private var waitingForRelay = false
    private class CaptureSize(val width: Int, val height: Int) {
        @Volatile var lastFrameMs = 0L
    }

    @Volatile private var captureSize: CaptureSize? = null
    @Volatile private var stopped = false
    private val frameSink = VideoSink { captureSize?.lastFrameMs = SystemClock.elapsedRealtime() }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopped = true
            post(this@ScreenPeer.onStop)
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (!isVisible) onStop()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            captureSize = CaptureSize(width, height)
        }
    }

    /** A remote acknowledgement cannot substitute for a local frame after the latest resize. */
    fun inputReady(): Boolean {
        val size = captureSize ?: return false
        val bounds = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        val fullSize = bounds?.width() == size.width && bounds.height() == size.height
        val last = size.lastFrameMs
        val fresh = last > 0L && SystemClock.elapsedRealtime() - last in 0L until FRAME_TIMEOUT_MS
        val live = !closed && !stopped
        return live && fullSize && fresh && size === captureSize
    }

    private fun post(action: () -> Unit) {
        main.post { if (!closed) runCatching(action).onFailure { onStop() } }
    }

    fun open(offer: String, consent: Intent, width: Int, height: Int, ice: List<TurnServer>) {
        waitingForRelay = ice.any { it.urls.startsWith("turn:") || it.urls.startsWith("turns:") }
        val options = PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        PeerConnectionFactory.initialize(options)
        val gl = EglBase.create().also { egl = it }
        val builder = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(gl.eglBaseContext, true, true))
            .createPeerConnectionFactory().also { factory = it }
        val servers = ice.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username)
                .setPassword(it.credential).createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val peer = checkNotNull(builder.createPeerConnection(config, this)).also { connection = it }
        val video = builder.createVideoSource(true).also { source = it }
        val helper = checkNotNull(SurfaceTextureHelper.create("SupportCapture", gl.eglBaseContext))
            .also { texture = it }
        val capturer = ScreenCapturerAndroid(consent, projectionCallback).also { capture = it }
        capturer.initialize(helper, context, video.capturerObserver)
        capturer.startCapture(width, height, FPS)
        video.adaptOutputFormat(width, height, FPS)
        val screen = builder.createVideoTrack("screen", video).also { track = it }
        screen.addSink(frameSink)
        answer(peer, screen, offer)
    }

    private fun answer(peer: PeerConnection, screen: VideoTrack, offer: String) {
        peer.setRemoteDescription(object : Sdp() {
            override fun onSetSuccess() = post {
                checkNotNull(peer.addTrack(screen, listOf("support")))
                createAnswer(peer)
            }
        }, SessionDescription(SessionDescription.Type.OFFER, offer))
    }

    private fun createAnswer(peer: PeerConnection) {
        peer.createAnswer(object : Sdp() {
            override fun onCreateSuccess(description: SessionDescription) = post {
                peer.setLocalDescription(object : Sdp() {
                    override fun onSetSuccess() = post {
                        if (waitingForRelay && !answered) main.postDelayed(relayDeadline, RELAY_WAIT_MS)
                        publish()
                    }
                }, description)
            }
        }, MediaConstraints())
    }

    // One SDP answer, no trickle ICE. A burst of host candidates must not shorten
    // or extend the TURN budget. NetworkMonitor may report an interface after COMPLETE.
    private val publishCandidates = Runnable { post { publish(settled = true) } }
    private val relayDeadline = Runnable {
        post {
            waitingForRelay = false
            publish(settled = true)
        }
    }

    private fun publish(settled: Boolean = false) {
        val peer = connection ?: return
        val ready = waitingForRelay || settled || peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE
        if (!answered && ready) {
            val answer = peer.localDescription?.description?.takeIf { hasIceCandidate(it, waitingForRelay) } ?: return
            answered = true
            main.removeCallbacks(relayDeadline)
            main.removeCallbacks(publishCandidates)
            onAnswer(answer)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(publishCandidates)
        main.removeCallbacks(relayDeadline)
        cleanup { capture?.stopCapture() }
        cleanup { track?.removeSink(frameSink) }
        cleanup { capture?.dispose() }
        cleanup { connection?.dispose() }
        cleanup { track?.dispose() }
        cleanup { source?.dispose() }
        cleanup { texture?.dispose() }
        cleanup { factory?.dispose() }
        cleanup { egl?.release() }
    }

    private open inner class Sdp : SdpObserver {
        override fun onCreateFailure(reason: String) = post(onStop)
        override fun onSetFailure(reason: String) = post(onStop)
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
    }

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = post { publish() }
    override fun onDataChannel(channel: DataChannel) = post { onChannel(channel) }
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
        when (state) {
            PeerConnection.IceConnectionState.DISCONNECTED, PeerConnection.IceConnectionState.FAILED,
            PeerConnection.IceConnectionState.CLOSED -> post(onStop)
            else -> Unit
        }
    }
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = post {
        if (waitingForRelay) {
            publish()
        } else if (!answered) {
            main.removeCallbacks(publishCandidates)
            main.postDelayed(publishCandidates, GATHER_SETTLE_MS)
        }
    }
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onRenegotiationNeeded() = Unit

    private companion object {
        const val FRAME_TIMEOUT_MS = 2_000L
        const val FPS = 30
        const val GATHER_SETTLE_MS = 2_000L
        const val RELAY_WAIT_MS = 8_000L
    }
}
