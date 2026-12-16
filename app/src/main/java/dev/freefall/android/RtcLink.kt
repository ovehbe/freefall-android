package dev.freefall.android

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private suspend fun sdp(start: (SdpObserver) -> Unit): SessionDescription? =
    suspendCancellableCoroutine { cont ->
        start(object : SdpObserver {
            override fun onCreateSuccess(value: SessionDescription) { cont.resume(value) }
            override fun onSetSuccess() { cont.resume(null) }
            override fun onCreateFailure(message: String) {
                cont.resumeWithException(PublicError("Could not prepare the WebRTC offer."))
            }
            override fun onSetFailure(message: String) {
                cont.resumeWithException(PublicError("The WebRTC descriptions are incompatible."))
            }
        })
    }

/** Android owns the projection and its token. A new instance is used for every share. */
class RtcLink(
    private val context: Context, private val screen: Screen,
    private val receive: (JSONObject) -> Unit, private val end: (String) -> Unit
) {
    companion object {
        private var initialized = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var thread: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    private var source: VideoSource? = null
    private var video: VideoTrack? = null
    private var mic: AudioSource? = null
    private var audio: AudioTrack? = null
    private var peer: PeerConnection? = null
    private var commands: DataChannel? = null
    private var localPeer: PeerConnection? = null
    private var localChannel: DataChannel? = null
    @Volatile private var lastFrame = 0L
    @Volatile var decoded = false
        private set
    var format = ""
        private set
    fun fresh() = lastFrame > 0L && SystemClock.elapsedRealtime() - lastFrame < 3500

    private fun finish(reason: String) {
        main.post { if (!closed) end(reason) }
    }

    private fun newPeer(local: Boolean): PeerConnection {
        val config = RTCConfiguration(emptyList()).apply {
            sdpSemantics = SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = ContinualGatheringPolicy.GATHER_ONCE
        }
        return checkNotNull(factory!!.createPeerConnection(config, object : Observer {
            override fun onSignalingChange(state: SignalingState) = Unit
            override fun onIceConnectionChange(state: IceConnectionState) {
                if (state == IceConnectionState.FAILED || state == IceConnectionState.DISCONNECTED)
                    finish("Connection lost. Screen sharing stopped.")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: IceGatheringState) = Unit
            override fun onIceCandidate(candidate: IceCandidate) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
                if (local) (receiver.track() as? VideoTrack)?.addSink { decoded = true }
            }
        }))
    }

    private fun channel(p: PeerConnection, local: Boolean): DataChannel {
        val dc = checkNotNull(p.createDataChannel("", DataChannel.Init().apply {
            negotiated = true
            ordered = true
            id = 0
        }))
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) = Unit
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.CLOSED) finish("Command channel closed.")
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (local) return
                if (buffer.binary || buffer.data.remaining() > 512_000) {
                    finish("Unsupported message. Session stopped.")
                    return
                }
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                main.post {
                    if (!closed) try {
                        receive(JSONObject(String(bytes, Charsets.UTF_8)))
                    } catch (_: Exception) {
                        end("Could not read a session event.")
                    }
                }
            }
        })
        return dc
    }

    private fun transmit(dc: DataChannel?, message: JSONObject): Boolean {
        if (closed || dc?.state() != DataChannel.State.OPEN) return false
        val payload = ByteBuffer.wrap(message.toString().toByteArray())
        return dc.send(DataChannel.Buffer(payload, false))
    }

    fun send(event: JSONObject) {
        if (!transmit(commands, event)) finish("Could not send a command result.")
    }

    fun simulate(event: JSONObject) {
        if (!transmit(localChannel, event)) finish("Local test connection closed.")
    }

    private suspend fun describe(p: PeerConnection, offer: Boolean): SessionDescription {
        val description = sdp {
            if (offer) p.createOffer(it, MediaConstraints()) else p.createAnswer(it, MediaConstraints())
        }!!
        sdp { p.setLocalDescription(it, description) }
        // The signaling endpoint accepts one complete SDP, no trickle candidates.
        withTimeout(8000) {
            while (p.iceGatheringState() != IceGatheringState.COMPLETE) delay(50)
        }
        return p.localDescription
    }

    suspend fun start(token: Intent, voice: Boolean, touch: Boolean, prompt: String, account: String?) {
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
        val gl = EglBase.create().also { egl = it }.eglBaseContext
        val encoder = AndroidAvcFactory(gl)
        val f = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(gl)).createPeerConnectionFactory().also { factory = it }
        val p = newPeer(false).also { peer = it }
        val record = voice && account != null
        p.setAudioRecording(record)
        if (record) {
            val src = f.createAudioSource(MediaConstraints()).also { mic = it }
            val track = f.createAudioTrack("mic", src).also { audio = it }
            p.addTransceiver(track, RtpTransceiverInit(RtpTransceiverDirection.SEND_RECV))
        } else {
            p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiverInit(RtpTransceiverDirection.RECV_ONLY))
        }

        val src = f.createVideoSource(true).also { source = it }
        src.adaptOutputFormat(screen.videoWidth, screen.videoHeight, 12)
        val track = f.createVideoTrack("screen", src).also { video = it }
        val tx = p.addTransceiver(track, RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY))
        val caps = f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        val h264 = caps.filter { it.name.equals("H264", true) }
        if (h264.isNotEmpty()) {
            tx.setCodecPreferences(h264).throwError()
            format = "H.264"
        } else {
            if (account != null) throw PublicError("This device has no WebRTC H.264 encoder. Try the local test.")
            format = "WebRTC"
        }
        commands = channel(p, false)
        val helper = SurfaceTextureHelper.create("Freefall capture", gl).also { thread = it }
        val capturer = ScreenCapturerAndroid(token, object : MediaProjection.Callback() {
            override fun onStop() = finish("Screen sharing stopped.")
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width != screen.width || height != screen.height)
                    finish("Display changed. Restart and select the entire screen.")
            }
        }).also { capture = it }
        val observer = src.capturerObserver
        capturer.initialize(helper, context, object : CapturerObserver by observer {
            override fun onFrameCaptured(frame: VideoFrame) {
                lastFrame = SystemClock.elapsedRealtime()
                observer.onFrameCaptured(frame)
            }
        })
        capturer.startCapture(screen.videoWidth, screen.videoHeight, 12)
        withTimeout(7000) { while (!fresh()) delay(50) }
        val offer = describe(p, true)
        if (account == null) {
            // A real second peer on the same phone. No STUN, TURN or HTTP.
            val other = newPeer(true).also { localPeer = it }
            other.setAudioRecording(false)
            localChannel = channel(other, true)
            sdp { other.setRemoteDescription(it, offer) }
            val answer = describe(other, false)
            sdp { p.setRemoteDescription(it, answer) }
            withTimeout(12000) {
                while (localChannel?.state() != DataChannel.State.OPEN ||
                    commands?.state() != DataChannel.State.OPEN || !decoded) delay(100)
            }
            simulate(Wire.event("session.created"))
        } else {
            val credential = Accounts(context).credentials(account)
            val body = Wire.offer(screen, offer.description, prompt, touch)
            val answer = SessionDescription(SessionDescription.Type.ANSWER, Api.signal(body, credential))
            sdp { p.setRemoteDescription(it, answer) }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        capture?.let {
            runCatching { it.stopCapture() }
            runCatching { it.dispose() }
        }
        listOfNotNull(commands, localChannel).forEach { it.unregisterObserver(); it.dispose() }
        peer?.dispose()
        localPeer?.dispose()
        video?.dispose()
        audio?.dispose()
        source?.dispose()
        mic?.dispose()
        thread?.dispose()
        factory?.dispose()
        egl?.release()
    }
}
