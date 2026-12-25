package monster.hexe.schlummerfunk.connection

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import monster.hexe.schlummerfunk.monitor.Diag
import monster.hexe.schlummerfunk.protocol.IceServer
import monster.hexe.schlummerfunk.protocol.Role
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/** The WebRTC engine with audio settings that suit a baby monitor instead of a phone call. */
class Rtc(context: Context, role: Role, onPlayed: ((ByteArray, Int, Int) -> Unit)? = null, onSamples: ((ByteArray, Int, Int) -> Unit)? = null) {
    val egl: EglBase
    val factory: PeerConnectionFactory
    private val audio: JavaAudioDeviceModule

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        egl = EglBase.create()
        audio = JavaAudioDeviceModule.builder(context.applicationContext)
            // Not VOICE_COMMUNICATION: its processing removes exactly the quiet sounds we want to hear.
            // Holding the talk button is the parent's only use of the microphone; there it is right.
            .setAudioSource(if (role == Role.BABY) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(role == Role.PARENT)
            .setUseHardwareNoiseSuppressor(role == Role.PARENT)
            // Media, not voice call: loudspeaker or headphones, media volume, and the screen may be off.
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setPlaybackSamplesReadyCallback { s -> onPlayed?.invoke(s.data, s.sampleRate, s.channelCount) }
            .setAudioBufferCallback { buffer, _, _, _, bytes, time ->
                if (bytes == 0) waitForNextSilence() // the microphone is closed
                else (if (role == Role.PARENT) parentVoice else babyVoice)?.invoke(buffer)
                time
            }
            .setSamplesReadyCallback { s -> onSamples?.invoke(s.data, s.sampleRate, s.channelCount) }
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(message: String?) = Diag.log("microphone init: $message")
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, message: String?) =
                    Diag.log("microphone start: $code $message")
                override fun onWebRtcAudioRecordError(message: String?) = Diag.log("microphone: $message")
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(message: String?) = Diag.log("playback init: $message")
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, message: String?) =
                    Diag.log("playback start: $code $message")
                override fun onWebRtcAudioTrackError(message: String?) = Diag.log("playback: $message")
            })
            .createAudioDeviceModule()
        // WebRTC opens the microphone as soon as phones are connected, and gives up for good if that fails.
        // On the parent phone it must be off, and the permission may come later.
        if (role == Role.PARENT) setMicrophone(false)
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    private var nextSilence = 0L

    /** An open microphone sets the pace. Without it WebRTC would send silence as fast as it can and use up all memory. */
    private fun waitForNextSilence() {
        val now = System.nanoTime()
        if (now - nextSilence > 100_000_000) nextSilence = now // the first one, or far behind
        nextSilence += 10_000_000 // one buffer holds 10 ms
        val wait = nextSilence - now
        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
    }

    /** Opens or closes the microphone at once. While it is closed, WebRTC sends silence. */
    fun setMicrophone(on: Boolean) = audio.setAudioRecordEnabled(on)

    fun dispose() {
        factory.dispose()
        audio.release()
        egl.release()
    }

    companion object {
        /** For tests: replaces what the microphone hears. Emulators often deliver nothing at all. */
        @Volatile var parentVoice: ((java.nio.ByteBuffer) -> Unit)? = null
        @Volatile var babyVoice: ((java.nio.ByteBuffer) -> Unit)? = null

        /** For tests: no direct connection, as between two difficult networks. */
        @Volatile var onlyRelay = false
        /** For tests: a busy relay, see [Session.videoLimit]. */
        @Volatile var videoLimit: Int? = null

        /** No processing: no noise suppression that swallows breathing, no automatic gain that pumps up silence. */
        fun babyAudioConstraints() = MediaConstraints().apply {
            for (k in listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter"))
                mandatory.add(MediaConstraints.KeyValuePair(k, "false"))
        }

        private val iceUrl = Regex("(stun|stuns|turn|turns):[A-Za-z0-9._:\\[\\]-]{1,255}(\\?transport=(udp|tcp))?")

        /** The list comes from the server. One bad address would make WebRTC refuse the whole connection. */
        private fun usable(servers: List<IceServer>) = servers.take(8).map { s -> s.copy(urls = s.urls.take(8).filter(iceUrl::matches)) }
            .filter { s -> s.urls.isNotEmpty() && (s.urls.none { it.startsWith("turn") } || !s.username.isNullOrEmpty() && !s.credential.isNullOrEmpty()) }

        fun configuration(servers: List<IceServer>) = PeerConnection.RTCConfiguration(usable(servers).map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username.orEmpty()).setPassword(it.credential.orEmpty()).createIceServer()
        }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            if (onlyRelay) iceTransportsType = PeerConnection.IceTransportsType.RELAY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            // Keeps looking for better paths, for example when a phone returns to the Wi-Fi.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceBackupCandidatePairPingInterval = 5000
        }
    }
}
