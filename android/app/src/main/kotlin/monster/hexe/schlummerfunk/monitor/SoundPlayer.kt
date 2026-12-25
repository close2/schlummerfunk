package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The media volume of the baby phone. It is often at zero, and then neither the parents nor any sound could be heard.
 * Afterwards it goes back to what it was.
 */
class MediaVolume(context: Context, private val store: Store) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    private var before: Int? = null
    private var set = 0

    /** Percent of the loudest volume. Null: no sound is playing. */
    var sound: Int? = null
        set(value) { if (field != value) { field = value; apply() } }

    /** A parent speaks: at least loud enough to be understood. */
    var talk = false
        set(value) { if (field != value) { field = value; apply() } }

    /** After a crash the volume is still the one for the baby. */
    fun restore() {
        val d = store.data
        if (d.mediaBefore < 0) return
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == d.mediaSet) change(d.mediaBefore)
        store.update { it.copy(mediaBefore = -1, mediaSet = -1) }
    }

    private fun apply() {
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val forSound = sound?.let { (max * it / 100f).roundToInt().coerceIn(1, max) }
        val forTalk = if (talk) (max * 0.4).roundToInt() else 0
        if (forSound == null && !talk) {
            // Not if somebody has changed it in the meantime.
            before?.let { if (now == set) change(it) }
            before = null
            store.update { it.copy(mediaBefore = -1, mediaSet = -1) }
            return
        }
        val old = before ?: now
        val wanted = maxOf(forSound ?: old, forTalk)
        if (wanted == now) return
        if (change(wanted)) {
            before = old
            set = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            store.update { it.copy(mediaBefore = old, mediaSet = set) }
        }
    }

    private fun change(volume: Int) = try {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        true
    } catch (e: SecurityException) { // "do not disturb"
        Diag.log("cannot change the volume: ${e.message}")
        false
    }
}

/** Soothing sounds on the baby phone: generated noise, a file, or another app that plays music. */
class SoundPlayer(private val context: Context, private val scope: CoroutineScope, private val volume: MediaVolume, private val onFailed: () -> Unit) {
    sealed interface Source {
        data class Noise(val name: String) : Source
        data class File(val uri: Uri) : Source
        /** Whatever app has played last on this phone goes on. */
        data object App : Source
        data class Link(val url: String) : Source
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private var source: Source? = null
    private var noise: NoiseThread? = null
    private var player: MediaPlayer? = null
    private var check: Job? = null
    private var until: Long? = null
    val on: Boolean get() = source != null

    /** When it started or became louder or quieter. */
    var changedAt = 0L
        private set

    /** Quieter while a parent speaks. Other apps cannot be made quieter, so they pause. */
    var ducked = false
        set(value) {
            if (field == value) return
            field = value
            changedAt = SystemClock.elapsedRealtime()
            if ((source == Source.App || source is Source.Link) && check?.isActive != true)
                key(if (value) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
            noise?.gain = gain
            try { player?.setVolume(gain, gain) } catch (_: IllegalStateException) { }
        }
    private val gain get() = if (ducked) 0.15f else 1f

    /** Sound really leaves this app. Of other apps this is unknown. */
    val audible: Boolean get() = noise?.let { SystemClock.elapsedRealtime() - it.written < 2000 } ?: (player?.isPlaying == true)

    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    fun play(new: Source, percent: Int, minutes: Int, now: Long) {
        // Moving the slider must not start the song again.
        val same = new == source && new !is Source.Link
        changedAt = now
        if (!same) stop()
        volume.sound = percent.coerceIn(1, 100)
        until = if (minutes > 0) now + minutes * 60_000L else null
        if (same) return
        source = new
        Diag.log("sound starts: ${new.javaClass.simpleName}")
        when (new) {
            is Source.Noise -> noise = NoiseThread(new.name).also { it.gain = gain; it.start() }
            is Source.File -> playFile(new.uri)
            Source.App -> { val others = playing(); key(KeyEvent.KEYCODE_MEDIA_PLAY); expect(others, false) }
            is Source.Link -> openLink(new.url)
        }
    }

    private fun failed(why: String) {
        Diag.log("sound failed: $why")
        stop()
        onFailed()
    }

    private fun playFile(uri: Uri) {
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(attributes)
            p.setDataSource(context, uri)
            p.isLooping = true
            p.setOnPreparedListener { it.setVolume(gain, gain); it.start(); changedAt = SystemClock.elapsedRealtime() }
            p.setOnErrorListener { _, what, _ -> scope.launch { if (player === p) failed("file error $what") }; true }
            p.prepareAsync()
        } catch (e: IOException) {
            failed(e.javaClass.simpleName)
        } catch (e: RuntimeException) { // not allowed, or not an address at all
            failed(e.javaClass.simpleName)
        }
    }

    // Other apps

    /** How many players are active on this phone. Android does not tell whose they are. */
    private fun playing() = audio.activePlaybackConfigurations.count { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }

    private fun key(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    fun next() { if (source == Source.App || source is Source.Link) { changedAt = SystemClock.elapsedRealtime(); key(KeyEvent.KEYCODE_MEDIA_NEXT) } }

    /** [others]: players that were active before. */
    private fun expect(others: Int, press: Boolean) {
        // The voice of the parents is one player. Another one is what the parents have asked for.
        if (!press && others > 1) return
        check = scope.launch {
            repeat(if (press) 24 else 12) { i ->
                delay(500)
                if (playing() > others) { changedAt = SystemClock.elapsedRealtime(); return@launch }
                // Some apps only show the song and wait for somebody to press "play".
                if (press && i == 11) key(KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            failed("no other app plays")
        }
    }

    private fun openLink(url: String) {
        val others = playing()
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: RuntimeException) {
            return failed(e.javaClass.simpleName)
        }
        expect(others, true)
    }

    /** Returns true if the timer has just switched the sound off. */
    fun tick(now: Long): Boolean {
        if (!on || now < (until ?: return false)) return false
        stop()
        return true
    }

    fun stop() {
        check?.cancel()
        check = null
        if (source == Source.App || source is Source.Link) key(KeyEvent.KEYCODE_MEDIA_PAUSE)
        source = null
        noise?.running = false
        noise = null
        player?.release()
        player = null
        until = null
        volume.sound = null
    }

    /** Written piece by piece: that needs little memory, and starts again if Android's audio service crashes. */
    private inner class NoiseThread(private val name: String) : Thread("soothing") {
        @Volatile var running = true
        @Volatile var gain = 1f
        @Volatile var written = 0L

        override fun run() {
            val pcm = noise(name)
            var at = 0
            var failures = 0
            while (running) {
                var track: AudioTrack? = null
                try {
                    val size = maxOf(RATE, AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT))
                    track = AudioTrack.Builder().setAudioAttributes(attributes)
                        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(size).build()
                    track.play()
                    while (running) {
                        track.setVolume(gain)
                        val n = track.write(pcm, at, minOf(4096, pcm.size - at))
                        if (n <= 0) error("write $n")
                        at = (at + n) % pcm.size
                        written = SystemClock.elapsedRealtime()
                        failures = 0
                    }
                    track.pause() // otherwise half a second would follow
                } catch (e: RuntimeException) {
                    Diag.log("soothing sound: $e")
                    if (running && ++failures > 8) {
                        scope.launch { if (noise === this@NoiseThread) failed("no audio track") }
                        return
                    }
                    if (running) sleep(1000)
                } finally { track?.release() }
            }
        }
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

    private companion object { const val RATE = 44100 }
}
