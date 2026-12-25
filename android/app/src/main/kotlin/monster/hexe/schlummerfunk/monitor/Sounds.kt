package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.VolumeShaper
import android.os.VibrationAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import monster.hexe.schlummerfunk.common.Settings

/** Rings without needing any file, network or ringtone setting. */
class AlarmPlayer(private val context: Context) {
    enum class Tone { NONE, CHIME, ALARM }

    private val audio = context.getSystemService(AudioManager::class.java)
    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    private var track: AudioTrack? = null
    private var oldVolume: Int? = null
    private var factor = 1f
    private var missed = 0
    var tone = Tone.NONE
        private set

    /** As loud as set in the app, not as the alarm clock. [gradually]: starts quietly, so that nobody is startled. */
    fun play(new: Tone, settings: Settings, gradually: Boolean) {
        if (new == tone) { // if the sound has failed, try again now and then
            if (tone != Tone.NONE && track == null && ++missed % 10 == 0) track = sound(tone, settings.forceSpeaker, gradually = false)
            return
        }
        stop()
        tone = new
        if (new == Tone.NONE) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val force = settings.forceSpeaker
        val wanted = (max * settings.alarmVolume / 100f).roundToInt().coerceIn(1, max)
        factor = 1f
        if (volume > wanted) factor = quieter(volume, wanted)
        else if (force && volume < wanted) try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, wanted, 0)
            oldVolume = volume
        } catch (_: SecurityException) { } // not allowed in "do not disturb"

        track = sound(new, force, gradually)
        val pattern = if (new == Tone.ALARM) longArrayOf(0, 400, 1600) else longArrayOf(0, 150, 5850)
        val effect = VibrationEffect.createWaveform(pattern, 0)
        if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }

    /** Null if Android has no audio track left. Vibration still works then. */
    private fun sound(tone: Tone, force: Boolean, gradually: Boolean): AudioTrack? {
        val pcm = if (tone == Tone.ALARM) alarm() else chime()
        var t: AudioTrack? = null
        return try {
            t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
            t.apply {
                check(write(pcm, 0, pcm.size) == pcm.size) { "nothing written" }
                setLoopPoints(0, pcm.size, -1)
                if (force) audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { preferredDevice = it }
                setVolume(factor)
                if (gradually && tone == Tone.ALARM) createVolumeShaper(VolumeShaper.Configuration.Builder().setDuration(RISE_MS)
                    .setCurve(floatArrayOf(0f, 1f), floatArrayOf(0.1f, 1f)).setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR)
                    .build()).apply(VolumeShaper.Operation.PLAY)
                play()
            }
        } catch (e: RuntimeException) {
            Diag.log("alarm sound failed: $e")
            t?.release()
            null
        }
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

/** Where the sound of the baby comes out. */
class Output(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    val muted: Boolean get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    /** Headphones or the like: easily forgotten, and then nobody hears anything. */
    fun external(): String? = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in EXTERNAL }
        ?.let { it.productName?.toString()?.ifBlank { null } ?: "?" }

    private companion object {
        val EXTERNAL = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HEARING_AID, 26, 27) // BLE headset and speaker
    }
}
