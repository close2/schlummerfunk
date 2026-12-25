package monster.hexe.schlummerfunk.protocol

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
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
    private var lastLoud = -10_000L
    private var weight = 0f
    /** A loud report without a loud neighbour: perhaps only a click. */
    private var alone = 0f
    /** When there were loud reports lately, and what they weigh. */
    private val recent = ArrayDeque<Pair<Long, Float>>()
    /** The current noise is more than a single bang. */
    var alerted = false
        private set

    var open = false
        private set

    /**
     * Returns true once when noise has lasted long enough to be an alert. Loud reports have to follow each other: a clicking
     * microphone or a ticking heater is no baby. But so many of them that the clicks are nearly a noise count as well.
     * [baby]: this was recognised as a baby, so it cannot be a click.
     * [patient]: the quieter the noise is, the longer it has to last.
     */
    fun onLevel(now: Long, db: Float, thresholdDb: Float, baby: Boolean = false, patient: Boolean = false): Boolean {
        if (db >= thresholdDb) {
            if (now > loudUntil) {
                firstLoud = now
                weight = 0f
                alone = 0f
                recent.clear()
                alerted = false
            }
            val w = if (patient) weight(db - thresholdDb) else 1f
            recent.addLast(now to w)
            if (baby || now - lastLoud <= NEIGHBOUR_MS) {
                weight += w + alone
                alone = 0f
            } else alone = w
            lastLoud = now
            loudUntil = now + HOLD_MS
        }
        while (recent.isNotEmpty() && now - recent.first().first > DENSE_MS) recent.removeFirst()
        open = now <= loudUntil && loudUntil > 0
        val enough = weight >= ALERT_WEIGHT || recent.size >= DENSE_HITS && recent.sumOf { it.second.toDouble() } >= ALERT_WEIGHT
        if (open && !alerted && enough && now - firstLoud >= ALERT_MS) {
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
        /** Three loud reports, a little less because of rounding. */
        private const val ALERT_WEIGHT = 2.99f
        /** Reports come every 250 ms, but not exactly. */
        private const val NEIGHBOUR_MS = 400L
        private const val DENSE_MS = 10_000L
        private const val DENSE_HITS = 17

        /** So much above the threshold a noise is loud enough not to wait. */
        private const val LOUD_DB = 12f
        /** A noise at the threshold needs that many times more reports: about 20 seconds of grizzling with pauses. */
        private const val PATIENCE = 14.0

        private fun weight(above: Float): Float = PATIENCE.pow((above / LOUD_DB).coerceIn(0f, 1f) - 1.0).toFloat()

        /** Sensitivity 0 (only screaming) to 100 (everything) as a level in dBFS. */
        fun threshold(sensitivity: Int): Float = -15f - sensitivity.coerceIn(0, 100) * 0.5f
    }
}

/**
 * How loud the soothing sound of the baby phone is at its own microphone, so that it does not count as a noisy baby.
 * Takes the quietest moments: between two cries only the sound itself remains. In doubt the baby counts.
 */
class SoundFloor {
    private val levels = ArrayDeque<Float>()
    private var change = -1L
    private var startedAt = 0L
    private var learned: Float? = null

    /**
     * Returns from which level on a noise is louder than the sound. Null: there is no sound.
     * [changedAt]: when the sound started or became louder or quieter.
     */
    fun onLevel(now: Long, db: Float, playing: Boolean, changedAt: Long): Float? {
        if (!playing) {
            change = -1
            return null
        }
        if (changedAt != change) {
            change = changedAt
            startedAt = now
            learned = null
            levels.clear()
        }
        if (now - startedAt >= SETTLE_MS) levels.addLast(db) // it does not start at once
        if (levels.size > WINDOW) levels.removeFirst()
        if (now - startedAt < FIRST_MS || levels.isEmpty()) return LIMIT_DB
        val quietest = levels.sorted()[levels.size / 20]
        val known = learned
        // Later it never rises: a baby that cries for long must not become part of the sound.
        if (known == null && now - startedAt >= LEARN_MS) learned = quietest
        return minOf(if (known == null) quietest + MARGIN_DB else minOf(quietest, known) + MARGIN_DB, LIMIT_DB)
    }

    companion object {
        private const val WINDOW = 120
        private const val SETTLE_MS = 2_000L
        private const val FIRST_MS = 5_000L
        private const val LEARN_MS = 30_000L
        const val MARGIN_DB = 8f
        /** Something this loud always counts, whatever is playing. */
        const val LIMIT_DB = -20f
    }
}

/** Decides when somebody has to be told that the baby is noisy, also while a soothing sound plays. */
class NoiseAlert {
    private val gate = NoiseGate()
    private var aboveAt = -10_000L

    /** The baby is noisy right now, and it was more than a single bang. */
    val active: Boolean get() = gate.open && gate.alerted

    /**
     * [floor]: of [SoundFloor]. [counts]: the noise is louder than [threshold] and was not ignored.
     * [late]: that decision may arrive after the noise. [baby] and [patient]: see [NoiseGate.onLevel]. Returns true once per noise.
     */
    fun onLevel(now: Long, db: Float, threshold: Float, floor: Float?, counts: Boolean, late: Boolean, baby: Boolean = false, patient: Boolean = false): Boolean {
        val limit = max(threshold, floor ?: SILENCE_DB)
        if (db >= limit) aboveAt = now
        val real = counts && (floor == null || now - aboveAt <= if (late) LATE_MS else 0L)
        return gate.onLevel(now, if (real) max(db, limit) else SILENCE_DB, limit, baby, patient)
    }

    private companion object { const val LATE_MS = 2_500L }
}

/**
 * The parents have put the baby to bed and hear by themselves that it still cries. Noise alerts wait until it was quiet for a
 * while. This ends by itself, because nobody remembers to switch the alerts on again.
 */
class AlertPause {
    private var since: Long? = null
    private var quietSince = 0L

    val on: Boolean get() = since != null

    fun start(now: Long) {
        since = now
        quietSince = now
    }

    fun stop() {
        since = null
    }

    /** Returns true when the pause has just ended by itself. */
    fun update(now: Long, noisy: Boolean): Boolean {
        val start = since ?: return false
        if (noisy) quietSince = now
        if (now - quietSince < QUIET_MS && now - start < LONGEST_MS) return false
        since = null
        return true
    }

    /** Milliseconds until it ends: if it stays quiet, and at the latest. */
    fun left(now: Long): Pair<Long, Long>? = since?.let { start ->
        val longest = (start + LONGEST_MS - now).coerceAtLeast(0)
        minOf((quietSince + QUIET_MS - now).coerceAtLeast(0), longest) to longest
    }

    companion object {
        const val QUIET_MS = 5 * 60_000L
        const val LONGEST_MS = 45 * 60_000L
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
