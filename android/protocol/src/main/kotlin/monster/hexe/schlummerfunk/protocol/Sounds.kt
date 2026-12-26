package monster.hexe.schlummerfunk.protocol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the baby phone can recognise, from the names of the YAMNet model.
 * [filter]: least score and highest allowed score of [PROTECTED] sounds, for the few kinds that may ever be hidden.
 * The limits were measured with recordings: they never hid a crying baby or a talking child on its own. Bells, music and
 * household machines are only named, because they cover up voices too well.
 */
enum class SoundKind(val names: List<String>, val filter: Pair<Float, Float>? = null) {
    CRY(listOf("Crying, sobbing", "Baby cry, infant cry", "Whimper", "Wail, moan", "Screaming")),
    VOICE(listOf("Speech", "Child speech, kid speaking", "Conversation", "Narration, monologue", "Babbling", "Shout", "Yell", "Whoop",
        "Children shouting", "Whispering", "Laughter", "Baby laughter", "Giggle", "Singing", "Child singing", "Humming", "Children playing")),
    COUGH(listOf("Cough", "Throat clearing", "Sneeze")),
    DOG(listOf("Dog", "Bark", "Yip", "Bow-wow", "Growling"), 0.6f to 0.05f),
    CAT(listOf("Cat", "Meow", "Caterwaul", "Purr")),
    BIRD(listOf("Bird", "Bird vocalization, bird call, bird song", "Chirp, tweet", "Crow", "Caw", "Pigeon, dove", "Owl", "Chicken, rooster")),
    TRAFFIC(listOf("Vehicle", "Motor vehicle (road)", "Car", "Vehicle horn, car horn, honking", "Toot", "Car passing by", "Truck", "Bus",
        "Motorcycle", "Traffic noise, roadway noise", "Engine", "Idling", "Accelerating, revving, vroom", "Rail transport", "Train",
        "Railroad car, train wagon", "Aircraft", "Aircraft engine", "Jet engine", "Propeller, airscrew", "Helicopter",
        "Fixed-wing aircraft, airplane", "Medium engine (mid frequency)", "Light engine (high frequency)", "Heavy engine (low frequency)",
        "Air horn, truck horn", "Train horn"), 0.7f to 0.02f),
    SIREN(listOf("Siren", "Emergency vehicle", "Police car (siren)", "Ambulance (siren)", "Fire engine, fire truck (siren)", "Civil defense siren", "Car alarm")),
    WEATHER(listOf("Thunderstorm", "Thunder", "Rain", "Raindrop", "Rain on surface", "Wind"), 0.7f to 0.02f),
    HOUSEHOLD(listOf("Vacuum cleaner", "Blender", "Hair dryer", "Microwave oven", "Toilet flush", "Mechanical fan", "Water tap, faucet",
        "Sink (filling or washing)", "Dishes, pots, and pans", "Drill", "Power tool", "Lawn mower", "Chainsaw")),
    BELL(listOf("Doorbell", "Ding-dong", "Church bell", "Bell", "Telephone", "Telephone bell ringing", "Ringtone", "Alarm clock")),
    MUSIC(listOf("Music", "Musical instrument", "Song", "Lullaby")),
    DOOR(listOf("Door", "Sliding door", "Slam", "Knock", "Cupboard open or close", "Drawer open or close", "Creak")),
    BANG(listOf("Thump, thud", "Bang", "Smash, crash", "Shatter", "Breaking", "Glass", "Explosion", "Gunshot, gunfire", "Fireworks", "Firecracker")),
    SMOKE_ALARM(listOf("Smoke detector, smoke alarm", "Fire alarm")),
    /** Something, but the model is not sure what. */
    UNKNOWN(emptyList());

    val id: String get() = name.lowercase()
    /** Comes from a person and therefore is no click. */
    val human: Boolean get() = this == CRY || this == VOICE || this == COUGH

    companion object {
        fun of(id: String?): SoundKind? = entries.find { it.id == id }

        /** Every human sound, what resembles a baby, and everything the parents must hear. */
        val PROTECTED: List<String> = CRY.names + VOICE.names + COUGH.names + SMOKE_ALARM.names + BANG.names + SIREN.names + listOf("Alarm", "Alarm clock", "Buzzer", "Beep, bleep", "Speech synthesizer", "Bellow",
            "Snicker", "Belly laugh", "Chuckle, chortle", "Sigh", "Choir", "Chant", "Synthetic singing", "Groan", "Grunt", "Whistling", "Breathing",
            "Wheeze", "Snoring", "Gasp", "Pant", "Snort", "Sniff", "Gargling", "Burping, eructation", "Hiccup", "Cheering", "Chatter", "Crowd",
            "Hubbub, speech noise, speech babble", "Whimper (dog)", "Howl", "Cat", "Meow", "Caterwaul", "Goat", "Bleat", "Sheep", "Squeak", "Squeal",
            "Music for children", "Lullaby")
    }
}

/** [other]: certainly not the baby. */
data class Verdict(val kind: SoundKind, val other: Boolean)

/** Turns the scores of the model, one set for every half second, into a cautious judgement. */
class SoundJudge(private val labels: List<String>) {
    private fun indices(names: List<String>) = names.map { n -> labels.indexOf(n).also { require(it >= 0) { "unknown sound: $n" } } }.toIntArray()
    private val kinds = SoundKind.entries.filter { it.names.isNotEmpty() }.associateWith { indices(it.names) }
    private val protected = indices(SoundKind.PROTECTED)
    private var agreed = 0

    /** Null: probably not the baby, but the next half second has to confirm it. */
    fun judge(scores: FloatArray): Verdict? {
        val best = kinds.mapValues { (_, list) -> list.maxOf { scores[it] } }
        val (kind, score) = best.maxBy { it.value }
        val limits = kind.filter
        if (limits != null && score >= limits.first && protected.maxOf { scores[it] } <= limits.second) {
            agreed++
            return if (agreed >= 2) Verdict(kind, true) else null
        }
        agreed = 0
        // The kinds that matter are named even if something else is louder.
        val name = listOf(SoundKind.SMOKE_ALARM, SoundKind.CRY).firstOrNull { best.getValue(it) >= 0.3f } ?: kind.takeIf { score >= 0.3f }
        return Verdict(name ?: SoundKind.UNKNOWN, false)
    }

    fun reset() { agreed = 0 }
}

/** Decides which loud moments count as noise of the baby. In doubt they count. */
class NoiseFilter {
    private var pendingSince: Long? = null
    private var otherSince: Long? = null
    private var lastLoud = 0L
    private var lastCall = 0L
    private val ignored = ArrayDeque<Pair<Long, Long>>() // when, and for how long
    /** Until the baby phone has recognised something, nobody knows whether it can. Then there is nothing to wait for. */
    private var works = true

    /** [verdict]: null while the baby phone has not decided. Returns true if the parents should hear about it. */
    fun counts(now: Long, loud: Boolean, verdict: Verdict?): Boolean {
        val passed = (now - lastCall).coerceIn(0, 500)
        lastCall = now
        if (verdict != null) works = true
        if (loud) lastLoud = now
        if (now - lastLoud > PAUSE_MS || (verdict != null && !verdict.other)) otherSince = null
        if (verdict?.other == true) {
            pendingSince = null
            if (!loud) return false
            val since = otherSince ?: now.also { otherSince = it }
            if (now - since >= LONGEST_MS) return true // a long noise might cover up the baby
            // Short ones again and again: perhaps the model is wrong about this child.
            while (ignored.isNotEmpty() && now - ignored.first().first > BUDGET_WINDOW_MS) ignored.removeFirst()
            if (ignored.sumOf { it.second } + passed > BUDGET_MS) return true
            ignored.addLast(now to passed)
            return false
        }
        val pending = pendingSince
        if (verdict != null) {
            pendingSince = null
            return loud || pending != null
        }
        if (pending == null) {
            if (!loud) return false
            pendingSince = now
            return !works
        }
        if (now - pending < WAIT_MS) return !works
        works = false
        if (!loud) pendingSince = null
        return true
    }

    companion object {
        /** Longer than recognition takes. After that the noise counts. */
        const val WAIT_MS = 2_000L
        const val LONGEST_MS = 5_000L
        const val PAUSE_MS = 3_000L
        /** No more than this much noise is ignored within [BUDGET_WINDOW_MS]. */
        const val BUDGET_MS = 10_000L
        const val BUDGET_WINDOW_MS = 120_000L
    }
}

/** Keeps the last second of sound as the model needs it: 16 kHz, one channel, -1 to 1. Thread safe. */
class SoundWindow {
    private val ring = FloatArray(SIZE)
    private var at = 0
    private var filled = 0
    private var position = 0.0 // of the next output sample, in input samples
    private var before = 0f

    @Synchronized
    fun onSamples(pcm: ByteArray, sampleRate: Int, channels: Int) {
        val n = pcm.size / 2 / channels
        if (n == 0) return
        fun sample(i: Int) = ((pcm[2 * i * channels].toInt() and 0xff) or (pcm[2 * i * channels + 1].toInt() shl 8)) / 32768f
        val step = sampleRate / 16000.0
        val width = max(1, step.roundToInt()) // averaging removes most of what 16 kHz cannot hold
        while (position < n) {
            val i = position.toInt()
            val value = if (width > 1) {
                val end = min(n, i + width)
                var sum = 0f
                for (k in i until end) sum += sample(k)
                sum / (end - i)
            } else {
                val a = if (i == 0) before else sample(i - 1)
                a + (sample(i) - a) * (position - i).toFloat()
            }
            ring[at] = value
            at = (at + 1) % SIZE
            if (filled < SIZE) filled++
            position += step
        }
        position -= n
        before = sample(n - 1)
    }

    /** Null until a whole window was heard. Quiet sounds are amplified up to ten times. */
    @Synchronized
    fun take(): FloatArray? {
        if (filled < SIZE) return null
        var peak = 0.001f
        for (v in ring) peak = max(peak, abs(v))
        val gain = (0.5f / peak).coerceIn(1f, 10f)
        return FloatArray(SIZE) { ring[(at + it) % SIZE] * gain }
    }

    companion object {
        const val SIZE = 15_600
    }
}
