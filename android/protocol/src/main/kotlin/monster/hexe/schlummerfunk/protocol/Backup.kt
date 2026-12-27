package monster.hexe.schlummerfunk.protocol

import java.io.ByteArrayOutputStream

/**
 * When the parent phone needs the emergency path. It begins without sound over WebRTC, and ends only after WebRTC has worked steadily:
 * in a bad network single packets get through now and then, and must not switch off the path that works.
 */
class BackupSwitch(private val startedAt: Long) {
    private var on = false
    private var steadySince = startedAt

    /** [heard]: last sound and heartbeat over WebRTC, 0 if there was nothing. */
    fun needed(now: Long, heard: Long): Boolean {
        if (heard <= 0 || now - heard >= LONGEST_GAP) steadySince = now
        on = if (on) now - steadySince < STEADY_MS else now - maxOf(heard, startedAt) >= ParentLink.ALIVE_MS
        return on
    }

    companion object {
        /** Both are noticed every two seconds, so one may be missing. */
        const val LONGEST_GAP = 4_500L
        const val STEADY_MS = 8_000L
    }
}

/** One way to play sound. It has to prove all the time that it plays. Other ways do not count: they may work while this one is dead. */
class PlayWatch {
    private var expectedSince = 0L
    private var expectedAt = 0L
    private var failedAt = 0L
    private var restartedAt = -RESTART_PAUSE

    /** True if it has to be started again now. */
    fun restart(now: Long, expected: Boolean, playedAt: Long): Boolean {
        if (!expected) {
            expectedSince = now
            // Long enough for a new connection after the repair. Without one there is nothing to play.
            if (now - expectedAt > 40_000) failedAt = 0
        } else expectedAt = now
        if (playedAt > failedAt && now - playedAt < 1000) failedAt = 0
        if (now - maxOf(playedAt, expectedSince) <= 5_000) return false
        if (failedAt == 0L) failedAt = now
        if (now - restartedAt < RESTART_PAUSE) return false
        restartedAt = now
        return true
    }

    fun failed(now: Long): Boolean = failedAt != 0L && now - failedAt > 10_000

    private companion object { const val RESTART_PAUSE = 30_000L }
}

/**
 * The emergency path of the parent phone: if WebRTC does not get through, the baby phone sends sound and heartbeat in the same
 * encrypted envelopes as the signals, through LAN and servers. About a second late, no picture, no talking.
 * Pure logic, not thread safe. See PROTOCOL.md.
 */
class BackupAsker {
    private var sid = ""
    /** Id of the baby phone's answers. It sends sound only to somebody who knows it: an old request that was recorded does not. */
    private var peer: String? = null
    private var n = 0
    private var nextAsk = 0L
    private var lastIn = 0
    private val asked = ArrayDeque<Pair<Int, Long>>()
    private var levelAt = 0L

    var active = false
        private set

    fun start(now: Long) {
        if (active) return
        active = true
        sid = Crypto.randomId()
        peer = null
        n = 0
        lastIn = 0
        nextAsk = now
        asked.clear()
    }

    fun stop() {
        active = false
    }

    /** What has to be sent now, if anything. */
    fun tick(now: Long): Signal? {
        if (!active || now < nextAsk) return null
        nextAsk = now + ASK_PAUSE
        n++
        asked.addLast(n to now)
        while (now - asked.first().second > FRESH_MS) asked.removeFirst()
        return Signal(Signal.ASK, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, sid, peer, n, re = lastIn)
    }

    /**
     * True if this is new and was sent just now: it names one of the latest requests. So nobody can play an old quiet night to the
     * parents, and a connection that delivers late does not count as one.
     */
    fun accepts(now: Long, signal: Signal): Boolean {
        if (!active || signal.to != sid || asked.none { it.first == signal.re && now - it.second <= FRESH_MS }) return false
        if (signal.sid != peer) { // the first answer, or the baby phone has started again
            peer = signal.sid
            lastIn = 0
            nextAsk = now
        }
        if (signal.n <= lastIn) return false // through LAN and server
        lastIn = signal.n
        return true
    }

    /** When each of the [count] level reports of a message was measured. They arrive together, but came one after the other. */
    fun levelTimes(now: Long, count: Int): List<Long> = List(count) { i ->
        val ideal = now - (count - 1 - i) * LEVEL_PAUSE
        val next = levelAt + LEVEL_PAUSE
        levelAt = if (kotlin.math.abs(next - ideal) < 1000) next else maxOf(ideal, levelAt)
        levelAt
    }

    companion object {
        const val ASK_PAUSE = 2_000L
        const val FRESH_MS = 8_000L
        const val LEVEL_PAUSE = 250L
    }
}

/** The baby phone's side of the emergency path for one parent phone. */
class BackupSender {
    enum class Reply { NONE, GREETING, SOUND }

    private var sid = Crypto.randomId()
    private var peer = ""
    private var lastAsk = 0
    private var n = 0
    private var until = 0L
    private var greetedAt = -GREETING_PAUSE
    /** Ids of earlier interruptions. A parent phone never uses one again, but somebody may have recorded its requests. */
    private val over = HashSet<String>()

    private class Sent(val n: Int, val at: Long, val sound: Boolean)
    /** What the parent phone has not confirmed yet. */
    private val sent = ArrayDeque<Sent>()
    /** The connection is too slow. Everything would arrive later and later, until it is too old to count. */
    private var lagging = false

    fun active(now: Long): Boolean = now < until

    /** What the request deserves: nothing, one message that only tells our id, or sound for the next seconds. */
    fun onAsk(now: Long, signal: Signal): Reply {
        if (!active(now) && until > 0 || over.size >= MOST_IDS) { // old requests that somebody has recorded are worth nothing any more
            until = 0
            sid = Crypto.randomId()
            n = 0
            peer = ""
            over.clear()
            sent.clear()
            lagging = false
        }
        if (signal.to != sid) {
            if (now - greetedAt < GREETING_PAUSE) return Reply.NONE
            greetedAt = now
            return Reply.GREETING
        }
        if (signal.sid in over || signal.sid == peer && signal.n <= lastAsk) return Reply.NONE
        if (signal.sid != peer) {
            if (peer.isNotEmpty()) over += peer
            sent.clear()
            lagging = false
        }
        while (sent.isNotEmpty() && sent.first().n <= (signal.re ?: Int.MAX_VALUE)) sent.removeFirst()
        lagging = sent.isNotEmpty() && now - sent.first().at > if (lagging) LAG_OVER else LAG
        peer = signal.sid
        lastAsk = signal.n
        until = now + PATIENCE
        return Reply.SOUND
    }

    fun greeting(ask: Signal): Signal = message(ask.sid, ask.n)

    /**
     * [packets]: see [OpusPackets]. [adpcm]: they are not Opus, but [Adpcm]. If the connection cannot keep up they are left out for
     * a moment: rather gaps than sound that arrives too late. The rest is small and must arrive.
     */
    fun sound(now: Long, live: List<Live>, packets: ByteArray?, adpcm: Boolean = false): Signal {
        val data = if (lagging || sent.count { it.sound } >= MOST_WAITING) null else packets?.toBase64()
        return message(peer, lastAsk).copy(live = live, opus = data.takeUnless { adpcm }, adpcm = data.takeIf { adpcm })
            .also { sent.addLast(Sent(it.n, now, data != null)) }
    }

    private fun message(to: String, re: Int) = Signal(Signal.SOUND, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, sid, to, ++n, re = re)

    companion object {
        const val PATIENCE = 8_000L
        const val GREETING_PAUSE = 500L
        private const val MOST_IDS = 100
        private const val LAG = 2_000L
        private const val LAG_OVER = 1_000L
        /** Requests come every two seconds, so some are always on the way. */
        private const val MOST_WAITING = 5
    }
}

/** Opus packets of 20 ms, one channel, each with its length in two bytes before it. */
object OpusPackets {
    const val RATE = 48_000
    const val FRAME = 960
    const val BITRATE = 24_000
    /** Two seconds. More than that in one message is a mistake. */
    const val MAX_PACKETS = 100
    private const val MAX_BYTES = 36_000

    /** Leaves out the oldest ones if there are too many. Null if there is nothing. */
    fun join(packets: List<ByteArray>): ByteArray? {
        var size = 0
        val fitting = packets.asReversed().take(MAX_PACKETS).takeWhile { size += it.size + 2; size <= MAX_BYTES }.asReversed()
        val out = ByteArrayOutputStream()
        for (p in fitting) if (p.isNotEmpty() && p.size <= 0xffff) {
            out.write(p.size shr 8)
            out.write(p.size)
            out.write(p)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** Empty if the message is damaged. */
    fun split(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var at = 0
        while (at < data.size) {
            if (at + 2 > data.size || result.size == MAX_PACKETS) return emptyList()
            val size = (data[at].toInt() and 0xff shl 8) or (data[at + 1].toInt() and 0xff)
            at += 2
            if (size == 0 || at + size > data.size) return emptyList()
            result += data.copyOfRange(at, at + size)
            at += size
        }
        return result
    }

    fun decode(base64: String): List<ByteArray> = try { split(java.util.Base64.getDecoder().decode(base64)) } catch (_: IllegalArgumentException) { emptyList() }
}

/** Cuts 16 bit sound of any rate into frames of [OpusPackets.FRAME] samples with 48 kHz and one channel. Not thread safe. */
class FrameCutter(private val onFrame: (ShortArray) -> Unit) {
    private var frame = ShortArray(OpusPackets.FRAME)
    private var filled = 0
    private var position = 0.0 // of the next output sample, in input samples; 0 is the last one of the previous call
    private var before = 0
    private var rate = 0

    fun onSamples(pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (sampleRate <= 0 || channels <= 0) return
        if (sampleRate != rate) {
            rate = sampleRate
            position = 1.0
        }
        val count = pcm.size / 2 / channels
        fun sample(i: Int) = if (i == 0) before else ((pcm[2 * (i - 1) * channels].toInt() and 0xff) or (pcm[2 * (i - 1) * channels + 1].toInt() shl 8))
        val step = sampleRate.toDouble() / OpusPackets.RATE
        while (position <= count) {
            val i = position.toInt()
            val part = position - i
            val a = sample(i)
            frame[filled++] = (if (part == 0.0 || i == count) a.toDouble() else a + (sample(i + 1) - a) * part).toInt().toShort()
            if (filled == frame.size) {
                onFrame(frame)
                frame = ShortArray(OpusPackets.FRAME)
                filled = 0
            }
            position += step
        }
        position -= count
        if (count > 0) before = sample(count)
    }
}

/** Why the baby is not heard, as far as this phone can tell. */
enum class Fault {
    UNKNOWN,
    /** This phone has no network at all. */
    HERE,
    /** This phone reaches the server, but the baby phone does not answer. */
    THERE,
    /** The phones exchange messages, but no sound gets through. */
    BETWEEN;

    companion object {
        const val RECENT_MS = 12_000L

        /** [server]: it has answered just now. [baby]: the baby phone has answered just now, over whatever path. */
        fun of(network: Boolean, server: Boolean, baby: Boolean): Fault = when {
            baby -> BETWEEN
            !network -> HERE
            server -> THERE
            else -> UNKNOWN
        }
    }
}
