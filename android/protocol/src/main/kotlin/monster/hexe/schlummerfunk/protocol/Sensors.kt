package monster.hexe.schlummerfunk.protocol

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

const val SILENCE_DB = -96f

/** Measures the microphone and notices when it is dead or muted by the system. Thread safe. */
class MicMeter(private val clock: () -> Long) {
    enum class Status { OK, SILENT, DEAD }

    private var startedAt = clock()
    private var lastSamples = 0L
    private var lastSignal = 0L
    private var peak = SILENCE_DB
    private var sum = 0.0
    private var count = 0
    private var window = 960

    @Synchronized
    fun reset() {
        startedAt = clock()
        lastSamples = 0
        lastSignal = 0
        peak = SILENCE_DB
        sum = 0.0
        count = 0
    }

    /** Something was heard since the last [reset]. Until then [status] may be OK only because it is too early to tell. */
    val proven: Boolean @Synchronized get() = lastSignal > 0

    /** 16 bit little endian PCM. */
    @Synchronized
    fun onSamples(pcm: ByteArray, sampleRate: Int, channels: Int) {
        val now = clock()
        lastSamples = now
        window = max(1, sampleRate * channels / 50) // 20 ms
        var signal = false
        var i = 0
        while (i + 1 < pcm.size) {
            val s = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
            if (s != 0) signal = true
            sum += s.toDouble() * s
            if (++count >= window) {
                val rms = sqrt(sum / count)
                peak = max(peak, if (rms < 0.5) SILENCE_DB else (20 * log10(rms / 32768)).toFloat())
                sum = 0.0
                count = 0
            }
            i += 2
        }
        if (signal) lastSignal = now
    }

    /** Loudest 20 ms since the last call, in dBFS. */
    @Synchronized
    fun takeLevel(): Float = peak.also { peak = SILENCE_DB }

    @Synchronized
    fun status(): Status {
        val now = clock()
        return when {
            now - max(lastSamples, startedAt) > DEAD_MS -> Status.DEAD
            // A real microphone always has some noise. Exact zeros mean that Android muted it.
            now - max(lastSignal, startedAt) > SILENT_MS -> Status.SILENT
            else -> Status.OK
        }
    }

    companion object {
        const val DEAD_MS = 5_000L
        const val SILENT_MS = 10_000L
    }
}

/** Decides from the level reports when the baby is noisy. */
class NoiseGate {
    private var loudUntil = 0L
    private var firstLoud = 0L
    private var hits = 0
    /** The current noise is more than a single bang. */
    var alerted = false
        private set

    var open = false
        private set

    /** Returns true once when noise has lasted long enough to be an alert. */
    fun onLevel(now: Long, db: Float, thresholdDb: Float): Boolean {
        if (db >= thresholdDb) {
            if (now > loudUntil) {
                firstLoud = now
                hits = 0
                alerted = false
            }
            hits++
            loudUntil = now + HOLD_MS
        }
        open = now <= loudUntil && loudUntil > 0
        if (open && !alerted && hits >= ALERT_HITS && now - firstLoud >= ALERT_MS) {
            alerted = true
            return true
        }
        return false
    }

    companion object {
        /** Playback stays on this long after the last noise. */
        const val HOLD_MS = 8_000L
        /** A single bang is no alert: several loud reports within this time are. */
        const val ALERT_MS = 1_000L
        const val ALERT_HITS = 3

        /** Sensitivity 0 (only screaming) to 100 (everything) as a level in dBFS. */
        fun threshold(sensitivity: Int): Float = -15f - sensitivity.coerceIn(0, 100) * 0.5f
    }
}

/** Compares small brightness images. The caller scales camera frames down to [WIDTH] x [HEIGHT]. */
class MotionDetector {
    private var background: FloatArray? = null
    private var hits = 0
    private var quietUntil = 0L

    /** [level] 1 (large movements) to 3 (small). Returns true for a new motion alert. */
    fun onImage(now: Long, luma: IntArray, level: Int): Boolean {
        require(luma.size == WIDTH * HEIGHT)
        val old = background
        if (old == null) {
            background = FloatArray(luma.size) { luma[it].toFloat() }
            return false
        }
        // Remove brightness changes of the whole picture: exposure, clouds, a lamp.
        val shift = luma.indices.map { luma[it] - old[it] }.sorted()[luma.size / 2]
        var changed = 0
        for (i in luma.indices) {
            if (abs(luma[i] - old[i] - shift) > PIXEL_LIMIT) changed++
            old[i] += (luma[i] - old[i]) * 0.3f
        }
        val share = changed.toFloat() / luma.size
        // Nearly everything changed: the phone was moved or the light was switched on.
        val moving = share >= SHARE[level.coerceIn(1, 3) - 1] && share < 0.7f
        hits = if (moving) hits + 1 else 0
        if (hits < 2 || now < quietUntil) return false
        quietUntil = now + PAUSE_MS
        return true
    }

    fun reset() {
        background = null
        hits = 0
    }

    companion object {
        const val WIDTH = 32
        const val HEIGHT = 24
        const val PAUSE_MS = 30_000L
        private const val PIXEL_LIMIT = 14f
        private val SHARE = floatArrayOf(0.10f, 0.04f, 0.015f)
    }
}
