package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.VolumeShaper
import android.net.Uri
import android.os.VibrationAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import java.io.IOException
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import monster.hexe.schlummerfunk.common.Settings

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

    /** As loud as set in the app, not as the alarm clock. [gradually]: starts quietly, so that nobody is startled. */
    fun play(new: Tone, settings: Settings, gradually: Boolean) {
        if (new == tone) return
        stop()
        tone = new
        if (new == Tone.NONE) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val force = settings.forceSpeaker
        val wanted = (max * settings.alarmVolume / 100f).roundToInt().coerceIn(1, max)
        var factor = 1f
        if (volume > wanted) factor = quieter(volume, wanted)
        else if (force && volume < wanted) try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, wanted, 0)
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
                    setVolume(factor)
                    if (gradually && new == Tone.ALARM) createVolumeShaper(VolumeShaper.Configuration.Builder().setDuration(RISE_MS)
                        .setCurve(floatArrayOf(0f, 1f), floatArrayOf(0.1f, 1f)).setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR)
                        .build()).apply(VolumeShaper.Operation.PLAY)
                    play()
                }
        } catch (e: RuntimeException) { // no audio track left: vibration still works
            Diag.log("alarm sound failed: $e")
        }
        val pattern = if (new == Tone.ALARM) longArrayOf(0, 400, 1600) else longArrayOf(0, 150, 5850)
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

    /** How much the sound must be turned down to be as loud as with the lower volume [wanted]. */
    private fun quieter(volume: Int, wanted: Int): Float {
        fun db(index: Int) = audio.getStreamVolumeDb(AudioManager.STREAM_ALARM, index, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val difference = db(wanted) - db(volume)
        return if (difference.isFinite()) 10f.pow(difference / 20).coerceIn(0.01f, 1f) else wanted.toFloat() / volume
    }

    private fun bell(t: Double, start: Double, f: Double, fade: Double) = if (t < start) 0.0 else {
        val x = t - start
        min(1.0, x * 100) * exp(-x * fade) * (sin(2 * PI * f * x) + 0.25 * sin(4 * PI * f * x))
    }

    /** Three notes up and a pause: insistent, but no siren. */
    private fun alarm() = ShortArray(RATE * 2) { i ->
        val t = i.toDouble() / RATE
        (((0..2).sumOf { bell(t, it * 0.3, listOf(659.0, 831.0, 988.0)[it], 5.0) }) * 16000).toInt().coerceIn(-32000, 32000).toShort()
    }

    /** Two soft notes every six seconds. */
    private fun chime() = ShortArray(RATE * 6) { i ->
        val t = i.toDouble() / RATE
        ((bell(t, 0.0, 784.0, 4.0) + bell(t, 0.35, 659.0, 4.0)) * 8000).toInt().coerceIn(-32000, 32000).toShort()
    }

    private companion object {
        const val RATE = 44100
        const val RISE_MS = 30_000L
    }
}

/** Talking to the baby must be audible even if the media volume of the baby phone is at zero. */
class TalkVolume(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var on = false
    private var before: Int? = null
    private var raised = 0

    fun on() {
        if (on) return
        on = true
        val volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        raised = (audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.4).roundToInt()
        if (volume < raised) try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, raised, 0)
            before = volume
        } catch (e: SecurityException) {
            Diag.log("cannot change the volume: ${e.message}")
        }
    }

    /** Returns true if it was on. */
    fun off(): Boolean {
        if (!on) return false
        on = false
        // Not if somebody has changed it in the meantime.
        before?.let { if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == raised) audio.setStreamVolume(AudioManager.STREAM_MUSIC, it, 0) }
        before = null
        return true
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
