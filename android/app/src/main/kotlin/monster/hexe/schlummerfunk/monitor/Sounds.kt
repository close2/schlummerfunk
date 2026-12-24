package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.VibrationAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import java.io.IOException
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Rings without needing any file, network or ringtone setting. */
class AlarmPlayer(private val context: Context) {
    enum class Tone { NONE, CHIME, ALARM }

    private val audio = context.getSystemService(AudioManager::class.java)
    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    private var track: AudioTrack? = null
    private var oldVolume: Int? = null
    var tone = Tone.NONE
        private set

    /** [force]: phone loudspeaker even with headphones, and at least 70 % alarm volume. */
    fun play(new: Tone, force: Boolean) {
        if (new == tone) return
        stop()
        tone = new
        if (new == Tone.NONE) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val least = (max * if (new == Tone.ALARM) 0.7 else 0.4).toInt()
        if (force && volume < least) try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, least, 0)
            oldVolume = volume
        } catch (_: SecurityException) { } // not allowed in "do not disturb"

        val pcm = if (new == Tone.ALARM) alarm() else chime()
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().apply {
                    write(pcm, 0, pcm.size)
                    setLoopPoints(0, pcm.size, -1)
                    if (force) audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { preferredDevice = it }
                    play()
                }
        } catch (e: RuntimeException) { // no audio track left: vibration still works
            Diag.log("alarm sound failed: $e")
        }
        val pattern = if (new == Tone.ALARM) longArrayOf(0, 600, 300) else longArrayOf(0, 200, 1800)
        val effect = VibrationEffect.createWaveform(pattern, 0)
        if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }

    fun stop() {
        if (tone == Tone.NONE) return
        tone = Tone.NONE
        track?.run { try { stop() } catch (_: IllegalStateException) { }; release() }
        track = null
        vibrator.cancel()
        oldVolume?.let { try { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } catch (_: SecurityException) { } }
        oldVolume = null
    }

    /** Two alternating tones with overtones: small speakers are loudest around 2 to 4 kHz. */
    private fun alarm() = ShortArray(RATE) { i ->
        val t = i.toDouble() / RATE
        val part = (t * 4).toInt()
        val f = if (part % 2 == 0) 880.0 else 1175.0
        val inPart = t * 4 - part
        val edge = min(1.0, min(inPart, 1 - inPart) * 40)
        val v = 0.5 * sin(2 * PI * f * t) + 0.3 * sin(2 * PI * 3 * f * t) + 0.2 * sin(2 * PI * 2 * f * t)
        (v * edge * 32000).toInt().toShort()
    }

    private fun chime() = ShortArray(RATE * 2) { i ->
        val t = i.toDouble() / RATE
        fun bell(start: Double, f: Double) = if (t < start) 0.0 else exp(-(t - start) * 4) * sin(2 * PI * f * (t - start))
        ((bell(0.0, 1047.0) + bell(0.25, 1319.0) + bell(0.5, 1568.0)) * 10000).toInt().coerceIn(-32000, 32000).toShort()
    }

    private companion object {
        const val RATE = 44100
    }
}

/** Soothing sounds on the baby phone: generated noise or one file of the user. */
class SoundPlayer(private val context: Context) {
    private var track: AudioTrack? = null
    private var player: MediaPlayer? = null
    private var until: Long? = null
    val on: Boolean get() = track != null || player != null

    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    fun play(name: String, volumePercent: Int, minutes: Int, file: String, now: Long) {
        stop()
        val volume = (volumePercent.coerceIn(0, 100) / 100f).let { it * it } // closer to how loudness is heard
        until = if (minutes > 0) now + minutes * 60_000L else null
        if (name == "file") {
            if (file.isEmpty()) return
            player = MediaPlayer().apply {
                try {
                    setAudioAttributes(attributes)
                    setDataSource(context, Uri.parse(file))
                    isLooping = true
                    setVolume(volume, volume)
                    setOnPreparedListener { it.start() }
                    setOnErrorListener { _, what, _ -> Diag.log("sound file error $what"); false }
                    prepareAsync()
                } catch (e: IOException) {
                    release(); player = null; Diag.log("sound file: ${e.javaClass.simpleName}")
                    return
                } catch (e: SecurityException) {
                    release(); player = null; Diag.log("sound file: not allowed")
                    return
                }
            }
            return
        }
        val pcm = noise(name)
        track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().apply {
                write(pcm, 0, pcm.size)
                setLoopPoints(0, pcm.size, -1)
                setVolume(volume)
                play()
            }
    }

    /** Returns true if the timer has just switched the sound off. */
    fun tick(now: Long): Boolean {
        if (!on || now < (until ?: return false)) return false
        stop()
        return true
    }

    fun stop() {
        track?.run { try { stop() } catch (_: IllegalStateException) { }; release() }
        track = null
        player?.release()
        player = null
        until = null
    }

    /** Ten seconds, with the end faded into the beginning so that the loop is not audible. */
    private fun noise(name: String): ShortArray {
        val fade = RATE / 2
        val n = RATE * 10
        val random = Random(1)
        val raw = FloatArray(n + fade)
        var b0 = 0f; var b1 = 0f; var b2 = 0f; var brown = 0f
        for (i in raw.indices) {
            val w = random.nextFloat() * 2 - 1
            raw[i] = when (name) {
                "pink" -> { b0 = 0.99765f * b0 + w * 0.0990460f; b1 = 0.96300f * b1 + w * 0.2965164f; b2 = 0.57000f * b2 + w * 1.0526913f; b0 + b1 + b2 + w * 0.1848f }
                "brown" -> { brown = (brown + 0.02f * w) / 1.02f; brown }
                else -> w
            }
        }
        for (i in 0 until fade) {
            val a = i.toFloat() / fade
            raw[i] = raw[i] * kotlin.math.sqrt(a) + raw[n + i] * kotlin.math.sqrt(1 - a)
        }
        var peak = 0.001f
        for (i in 0 until n) peak = maxOf(peak, kotlin.math.abs(raw[i]))
        return ShortArray(n) { (raw[it] / peak * 26000).toInt().toShort() }
    }

    private companion object {
        const val RATE = 44100
    }
}
