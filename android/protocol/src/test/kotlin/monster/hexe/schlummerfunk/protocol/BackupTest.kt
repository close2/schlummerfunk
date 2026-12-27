package monster.hexe.schlummerfunk.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class BackupTest {
    private val asker = BackupAsker()
    private val sender = BackupSender()
    private val level = Live(Live.LEVEL, db = -50f)

    /** Until sound flows. Returns the time. */
    private fun connect(start: Long): Long {
        asker.start(start)
        val first = asker.tick(start)!!
        assertNull("nobody is known yet", first.to)
        assertEquals("a request alone gets no sound", BackupSender.Reply.GREETING, sender.onAsk(start + 100, first))
        assertFalse(sender.active(start + 100))
        assertTrue(asker.accepts(start + 200, sender.greeting(first)))
        val second = asker.tick(start + 200)!! // at once
        assertEquals(BackupSender.Reply.SOUND, sender.onAsk(start + 300, second))
        return start + 300
    }

    @Test fun soundFlowsAndEnds() {
        var now = connect(1000)
        repeat(30) {
            now += 1000
            asker.tick(now)?.let { assertEquals(BackupSender.Reply.SOUND, sender.onAsk(now, it)) }
            assertTrue(sender.active(now))
            val s = sender.sound(now, listOf(level), byteArrayOf(0, 1, 5))
            assertTrue(asker.accepts(now, s))
            assertFalse("the copy through the LAN", asker.accepts(now, s))
        }
        asker.stop()
        assertNull(asker.tick(now + 5000))
        assertFalse(sender.active(now + BackupSender.PATIENCE))
        assertFalse("late sound after the end", asker.accepts(now, sender.sound(now, emptyList(), null)))
    }

    @Test fun oldSoundIsRefused() {
        val now = connect(1000)
        val recorded = sender.sound(now, listOf(level), byteArrayOf(0, 1, 5))
        assertFalse("held back for too long", asker.accepts(now + BackupAsker.FRESH_MS + 200, recorded))
        val slow = sender.sound(now, emptyList(), null)
        assertTrue(asker.accepts(now + 5000, slow))
        assertFalse("an older one after a newer one", asker.accepts(now + 5000, recorded))
        // The next night.
        asker.stop()
        connect(100_000)
        assertFalse(asker.accepts(100_400, recorded))
        assertFalse("without a request", asker.accepts(100_400, sender.sound(100_400, emptyList(), null).copy(re = null)))
        assertFalse("answer to a request that never was", asker.accepts(100_400, sender.sound(100_400, emptyList(), null).copy(re = 99)))
    }

    @Test fun recordedRequestsSwitchNothingOn() {
        val now = connect(1000)
        val ask = asker.tick(now + 2000)!!
        assertEquals(BackupSender.Reply.SOUND, sender.onAsk(now + 2000, ask))
        assertEquals("twice", BackupSender.Reply.NONE, sender.onAsk(now + 2100, ask))
        val later = now + 2000 + BackupSender.PATIENCE + 1000
        assertEquals("only the id", BackupSender.Reply.GREETING, sender.onAsk(later, ask))
        assertFalse(sender.active(later))
        assertEquals("not a flood of answers", BackupSender.Reply.NONE, sender.onAsk(later + 10, ask))
    }

    @Test fun recordedRequestsOfTwoInterruptions() {
        val now = connect(1000)
        val x = asker.tick(now + 2000)!!
        assertEquals(BackupSender.Reply.SOUND, sender.onAsk(now + 2000, x))
        val y = x.copy(sid = "another") // a newer interruption
        assertEquals(BackupSender.Reply.SOUND, sender.onAsk(now + 3000, y))
        for (t in now + 4000..now + 60_000 step 1000) for (old in listOf(x, y)) assertNotEquals(BackupSender.Reply.SOUND, sender.onAsk(t, old))
        assertFalse(sender.active(now + 60_000))
    }

    /** How often the path changes if WebRTC delivers something every [pause] ms. */
    private fun switches(pause: Long): Int {
        val switch = BackupSwitch(0)
        var last = false
        var count = 0
        for (now in 500L..300_000L step 500) {
            val on = switch.needed(now, now / pause * pause)
            if (on != last) count++
            last = on
        }
        return count
    }

    @Test fun singlePacketsDoNotEndIt() {
        assertEquals("a good connection never needs it", 0, switches(2000))
        for (pause in listOf(7000L, 8000L, 10_000L)) assertEquals("$pause", 1, switches(pause))
        val switch = BackupSwitch(0)
        assertFalse(switch.needed(5500, 0))
        assertTrue(switch.needed(6000, 0))
        for (now in 6500L until 10_000 step 500) assertTrue(switch.needed(now, 0))
        for (now in 10_000L..17_000 step 500) assertTrue("$now", switch.needed(now, now / 2000 * 2000))
        assertFalse(switch.needed(18_000, 18_000))
        assertFalse(switch.needed(23_500, 18_000))
        assertTrue(switch.needed(24_000, 18_000))
    }

    @Test fun playbackMustProveItself() {
        val watch = PlayWatch()
        for (now in 100_000L..110_000L step 500) assertFalse(watch.restart(now, false, 0))
        for (now in 110_500L..115_000L step 500) assertFalse(watch.restart(now, true, 0))
        assertTrue(watch.restart(115_500, true, 0))
        assertFalse("not again at once", watch.restart(116_000, true, 0))
        assertFalse(watch.failed(116_000))
        watch.restart(126_000, true, 0)
        assertTrue(watch.failed(126_000))
        assertFalse(watch.restart(127_000, true, 126_900))
        assertFalse("plays again", watch.failed(127_000))
    }

    /** Share of the sound that arrives in time over a line of [kbit], and the longest time without any. Requests take 100 ms. */
    private fun slowLine(kbit: Int): Pair<Double, Long> {
        val asker = BackupAsker()
        val sender = BackupSender()
        val line = ArrayDeque<Pair<Long, Signal>>()
        var free = 0L
        fun send(now: Long, s: Signal) {
            free = maxOf(free, now) + (if (s.opus != null) 6000 else 900) * 8 / kbit
            line.addLast(free to s)
        }
        var ask: Pair<Long, Signal>? = null
        var good = 0
        var last = 0L
        var longest = 0L
        asker.start(0)
        for (now in 0L..600_000L step 100) {
            asker.tick(now)?.let { ask = now + 100 to it }
            ask?.takeIf { it.first <= now }?.let { (_, a) ->
                ask = null
                if (sender.onAsk(now, a) == BackupSender.Reply.GREETING) send(now, sender.greeting(a))
            }
            if (now % 1000 == 0L && sender.active(now)) send(now, sender.sound(now, listOf(level), byteArrayOf(0, 1, 5)))
            while (line.isNotEmpty() && line.first().first <= now) if (line.removeFirst().second.let { asker.accepts(now, it) && it.opus != null }) {
                good++
                longest = maxOf(longest, now - last)
                last = now
            }
        }
        return good / 600.0 to maxOf(longest, 600_000 - last)
    }

    @Test fun slowLineLeavesOutSound() {
        for ((kbit, share) in listOf(1000 to 0.98, 64 to 0.98, 40 to 0.6, 30 to 0.4, 20 to 0.2)) {
            val (good, longest) = slowLine(kbit)
            println("$kbit kbit/s: $good, $longest ms")
            assertTrue("$kbit kbit/s: $good", good >= share)
            assertTrue("$kbit kbit/s: $longest ms without sound", longest < 10_000)
        }
    }

    @Test fun babyPhoneStartsAgain() {
        val now = connect(1000)
        val fresh = BackupSender()
        val ask = asker.tick(now + 2000)!!
        assertEquals(BackupSender.Reply.GREETING, fresh.onAsk(now + 2000, ask))
        assertTrue(asker.accepts(now + 2100, fresh.greeting(ask)))
        assertEquals(BackupSender.Reply.SOUND, fresh.onAsk(now + 2200, asker.tick(now + 2200)!!))
        assertTrue(asker.accepts(now + 2300, fresh.sound(now + 2300, listOf(level), null)))
    }

    @Test fun levelsKeepTheirDistance() {
        var last = 0L
        var now = 10_000L
        repeat(20) { i ->
            now += if (i % 2 == 0) 1300 else 700 // the network is not even
            for (t in asker.levelTimes(now, 4)) {
                if (last > 0) assertEquals(250, t - last)
                last = t
            }
            assertTrue(abs(now - last) < 1000)
        }
        val after = asker.levelTimes(now + 60_000, 4) // a gap
        assertEquals(now + 60_000, after.last())
    }

    @Test fun packets() {
        val all = List(50) { i -> ByteArray(i + 1) { it.toByte() } }
        val split = OpusPackets.split(OpusPackets.join(all)!!)
        assertEquals(50, split.size)
        all.zip(split).forEach { (a, b) -> assertArrayEquals(a, b) }
        assertNull(OpusPackets.join(emptyList()))
        for (bad in listOf(byteArrayOf(1), byteArrayOf(0, 5, 1), byteArrayOf(0, 0))) assertTrue(OpusPackets.split(bad).isEmpty())
        assertTrue(OpusPackets.decode("no base64!").isEmpty())
        val large = OpusPackets.join(List(150) { ByteArray(1275) { 1 } })!!
        assertTrue("fits into a message", large.size <= 36_000)
        val key = PairKeys(ByteArray(32) { 3 })
        val sealed = key.seal(BackupSender().sound(0, List(20) { level }, large), Role.BABY, key.lanTopic)
        assertTrue("${sealed.length}", Frame("msg", topic = key.lanTopic, data = sealed).encode().length < 64 * 1024)
        assertEquals(large.toBase64(), key.open(sealed, Role.BABY, key.lanTopic)!!.opus)
    }

    @Test fun soundWithoutOpus() {
        // The same numbers as on the iPhone.
        val encoder = Adpcm.Encoder()
        var hash = 0L
        repeat(3) { f ->
            val packet = encoder.pack(ShortArray(Adpcm.SAMPLES) { ((f * 320 + it) * 7919 % 20001 - 10000).toShort() })
            for (b in packet) hash = (hash * 31 + (b.toInt() and 0xff)) % 1_000_000_007
        }
        assertEquals(150737887L, hash)

        val tone = ShortArray(48_000) { (sin(2 * PI * 440 * it / 48_000) * 10_000).toInt().toShort() }
        val e = Adpcm.Encoder()
        val packets = tone.toList().chunked(OpusPackets.FRAME) { e.encode(it.toShortArray()) }
        val message = sender.sound(0, emptyList(), OpusPackets.join(packets), adpcm = true)
        assertNull(message.opus)
        val d = Adpcm.Decoder()
        val heard = OpusPackets.decode(message.adpcm!!).flatMap { d.decode(it)!!.toList() }
        assertEquals(tone.size, heard.size)
        assertTrue(heard.zipWithNext().count { (a, b) -> a < 0 && b >= 0 } in 438..441)
        assertTrue("${heard.max()}", heard.drop(4800).max() in 9000..11_000)
        assertNull(Adpcm.unpack(ByteArray(10)))
        assertNull("no such step", Adpcm.unpack(ByteArray(Adpcm.PACKET).also { it[2] = 89 }))
        assertNull(Adpcm.unpack(ByteArray(Adpcm.PACKET).also { it[2] = -1 }))
    }

    @Test fun framesOfAnyRate() {
        for ((rate, channels) in listOf(48000 to 1, 48000 to 2, 44100 to 1, 16000 to 1, 96000 to 1)) {
            val frames = mutableListOf<ShortArray>()
            val cutter = FrameCutter { frames += it }
            val pcm = ByteArray(rate * 2 * channels) { i ->
                val s = (sin(2 * PI * 440 * (i / 2 / channels) / rate) * 10000).toInt()
                if (i % 2 == 0) s.toByte() else (s shr 8).toByte()
            }
            for (at in pcm.indices step rate / 100 * 2 * channels) cutter.onSamples(pcm.copyOfRange(at, minOf(pcm.size, at + rate / 100 * 2 * channels)), rate, channels)
            assertTrue("$rate: ${frames.size}", frames.size in 49..50)
            val all = frames.flatMap { it.toList() }
            val crossings = all.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
            assertTrue("$rate: $crossings Hz", crossings in 428..441)
            val steps = all.zipWithNext().maxOf { (a, b) -> abs(a - b) }
            assertTrue("$rate: no clicks, $steps", steps < 700)
        }
    }

    @Test fun whoseFault() {
        assertEquals(Fault.HERE, Fault.of(network = false, server = false, baby = false))
        assertEquals(Fault.THERE, Fault.of(network = true, server = true, baby = false))
        assertEquals(Fault.BETWEEN, Fault.of(network = true, server = true, baby = true))
        assertEquals("the server may be down", Fault.UNKNOWN, Fault.of(network = true, server = false, baby = false))
    }

    @Test fun reconnectsAreSpread() {
        val all = List(1000) { ServerClient.spread(ServerClient.LONGEST_PAUSE) }
        assertTrue(all.all { it in 7_500..15_000 })
        assertTrue(all.toSet().size > 500)
    }
}
