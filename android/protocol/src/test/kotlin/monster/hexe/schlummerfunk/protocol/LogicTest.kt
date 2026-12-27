package monster.hexe.schlummerfunk.protocol

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    /** A baby phone and a network that can be broken, driven by a fake clock. */
    private class World : ParentLink.Actions {
        var now = 0L
        var signaling = true
        var mediaPath = true
        var babyAlive = true
        /** Sessions break when the path changes, until an ICE restart. */
        var session = ""
        var sessionWorks = false
        var iceRestartHelps = true
        var hellos = mutableListOf<Long>()
        var restarts = 0
        var lastAlive = -100_000L
        val link = ParentLink(this)

        override fun reset(sid: String) { session = ""; sessionWorks = false; lastAlive = -100_000 }
        override fun sendHello(sid: String) {
            hellos += now
            if (signaling && babyAlive) pendingOffer = sid
        }
        override fun sendRestart() {
            restarts++
            if (signaling && babyAlive && iceRestartHelps && session.isNotEmpty()) sessionWorks = mediaPath
        }
        var pendingOffer: String? = null

        fun run(ms: Long) {
            val end = now + ms
            while (now < end) {
                now += 500
                pendingOffer?.let { sid ->
                    pendingOffer = null
                    if (link.onOffer(now, sid)) { session = sid; sessionWorks = mediaPath }
                }
                if (sessionWorks && babyAlive && now % 2000 == 0L) lastAlive = now
                link.tick(now, now - lastAlive < ParentLink.ALIVE_MS)
            }
        }
    }

    @Test fun connectsAndStaysConnected() = World().run {
        link.start(now); run(5000)
        assertEquals(ParentLink.State.CONNECTED, link.state)
        run(8 * 3600_000L)
        assertEquals(ParentLink.State.CONNECTED, link.state)
        assertEquals(1, hellos.size); assertEquals(0, restarts)
    }

    @Test fun healsAfterShortBreak() = World().run {
        link.start(now); run(5000)
        sessionWorks = false
        run(12_000)
        assertEquals(ParentLink.State.CONNECTED, link.state)
        assertTrue(now - lastAlive < 3000); assertEquals("no new session", 1, hellos.size)
    }

    @Test fun rebuildsWhenRestartDoesNotHelp() = World().run {
        link.start(now); run(5000)
        iceRestartHelps = false; sessionWorks = false
        run(27_000) // below the alarm limit of 30 s
        assertEquals(ParentLink.State.CONNECTED, link.state)
        assertTrue(hellos.size > 1)
    }

    @Test fun neverGivesUp() = World().run {
        link.start(now); run(5000)
        signaling = false; sessionWorks = false; mediaPath = false
        run(5 * 3600_000L)
        val recent = hellos.takeLast(20).zipWithNext { a, b -> b - a }
        assertTrue("retries at least every 15 s: $recent", recent.all { it <= 15_000 })
        signaling = true; mediaPath = true
        run(20_000)
        assertEquals(ParentLink.State.CONNECTED, link.state)
    }

    @Test fun reachableAgainMeansNoWaiting() = World().run {
        babyAlive = false
        link.start(now); run(60_000)
        babyAlive = true
        link.onReachable(now); run(2500)
        assertTrue(now - lastAlive < 2500)
    }

    @Test fun mediaThatNeverConnectsIsRetriedWithNewSession() = World().run {
        mediaPath = false
        link.start(now); run(120_000)
        assertTrue(hellos.size >= 5)
        mediaPath = true; run(30_000)
        assertEquals(ParentLink.State.CONNECTED, link.state)
    }

    @Test fun noHurryWhileTheEmergencyPathWorks() = World().run {
        mediaPath = false
        link.calm = true
        link.start(now); run(10 * 60_000)
        assertTrue("${hellos.size}", hellos.size in 10..13)
        link.onFailed(now); run(1000)
        assertTrue("a failure is no reason to hurry", hellos.size in 10..13)
        mediaPath = true
        run(5000)
        link.onChance(now); run(5000)
        assertEquals("a relay, for example", ParentLink.State.CONNECTED, link.state)
        mediaPath = false; sessionWorks = false
        val before = hellos.size
        run(80_000)
        assertTrue("quick again at first", hellos.size - before >= 3)
        link.calm = false; mediaPath = true
        run(25_000)
        assertEquals("the emergency path is gone as well", ParentLink.State.CONNECTED, link.state)
    }

    @Test fun byeStartsOverAtOnce() = World().run {
        link.start(now); run(5000)
        val old = link.sid
        link.onBye(now); run(3000)
        assertNotEquals(old, link.sid); assertEquals(ParentLink.State.CONNECTED, link.state)
        link.stop(); link.onBye(now); assertEquals(ParentLink.State.STOPPED, link.state)
    }

    @Test fun offerOfAnOldSessionIsIgnored() = World().run {
        link.start(now)
        assertFalse(link.onOffer(now, "other")); assertFalse(link.onOffer(now, null))
        link.stop(); assertFalse(link.onOffer(now, link.sid))
    }

    @Test fun randomFailuresAlwaysEndConnected() {
        repeat(200) { seed ->
            val random = Random(seed)
            World().run {
                link.start(now)
                repeat(40) {
                    link.calm = random.nextBoolean()
                    when (random.nextInt(6)) {
                        0 -> signaling = random.nextBoolean()
                        1 -> { mediaPath = random.nextBoolean(); if (!mediaPath) sessionWorks = false }
                        2 -> { babyAlive = random.nextBoolean(); if (!babyAlive) sessionWorks = false }
                        3 -> iceRestartHelps = random.nextBoolean()
                        4 -> link.onNetworkChange(now)
                        5 -> link.onFailed(now)
                    }
                    run(random.nextLong(1, 60) * 500)
                }
                signaling = true; mediaPath = true; babyAlive = true
                run(if (link.calm) 80_000 else 60_000)
                assertEquals("seed $seed", ParentLink.State.CONNECTED, link.state)
                assertTrue("seed $seed", now - lastAlive < 3000)
            }
        }
    }

    @Test fun linkHealth() {
        val w = LinkWatch(0)
        assertEquals(LinkHealth.WAITING, w.health(59_000, 10_000, 30_000))
        assertEquals(LinkHealth.LOST, w.health(60_000, 10_000, 30_000))
        w.alive(70_000)
        assertEquals(LinkHealth.OK, w.health(79_000, 10_000, 30_000))
        assertEquals(LinkHealth.WARNING, w.health(80_000, 10_000, 30_000))
        assertEquals(LinkHealth.LOST, w.health(100_000, 10_000, 30_000))
    }

    @Test fun silencedConnectionAlarmComesBack() {
        val book = AlarmBook(300_000)
        assertTrue(book.set("a", AlarmReason.CONNECTION, true))
        assertFalse(book.set("a", AlarmReason.CONNECTION, true))
        book.set("a", AlarmReason.MOTION, true)
        assertEquals(2, book.ringing(0).size)
        book.silence(0)
        assertTrue(book.ringing(299_999).isEmpty())
        assertEquals(listOf("a" to AlarmReason.CONNECTION), book.ringing(300_000))
        book.set("a", AlarmReason.CONNECTION, false)
        assertTrue(book.ringing(300_001).isEmpty())
        assertTrue("a new problem rings at once", book.set("a", AlarmReason.CONNECTION, true))
        assertEquals(1, book.ringing(300_002).size)
    }

    @Test fun gentleHintsEndByThemselves() {
        val book = AlarmBook(300_000, 20_000)
        book.set("a", AlarmReason.STOPPED, true)
        assertEquals(1, book.ringing(1000).size)
        assertEquals(1, book.ringing(20_999).size)
        assertTrue(book.ringing(21_000).isEmpty())
        book.set("a", AlarmReason.STOPPED, true)
        assertTrue("does not start again", book.ringing(400_000).isEmpty())
        assertEquals("but stays visible", 1, book.active().size)
        book.set("a", AlarmReason.CONNECTION, true)
        assertEquals("a real alarm goes on", 1, book.ringing(500_000).size)
        assertEquals(1, book.ringing(900_000).size)
        assertEquals(listOf(AlarmReason.CONNECTION, AlarmReason.MICROPHONE, AlarmReason.BABY_HOT, AlarmReason.PLAYBACK), AlarmReason.entries.filter { it.urgent })
    }

    @Test fun missingBabyPhoneIsNotForgotten() {
        val book = AlarmBook(300_000, 20_000, 600_000)
        book.set("a", AlarmReason.NOT_CONNECTED, true)
        assertEquals(1, book.ringing(0).size)
        assertTrue(book.ringing(20_000).isEmpty())
        assertTrue(book.ringing(619_999).isEmpty())
        assertEquals("reminds", 1, book.ringing(620_000).size)
        assertEquals(1, book.ringing(639_999).size)
        assertTrue("briefly", book.ringing(640_000).isEmpty())
        book.silence(641_000)
        assertTrue("somebody knows about it", book.ringing(9_000_000).isEmpty())
    }

    @Test fun batteryWarnsOncePerLimit() {
        val b = BatteryWatch()
        val warned = (100 downTo 1).filter { b.update(it, false) }
        assertEquals(listOf(20, 10, 5), warned)
        assertFalse(b.update(5, true)); assertTrue(b.update(5, false)); assertFalse(b.update(null, null))
    }

    private fun tone(amplitude: Int, samples: Int = 480) = ByteArray(samples * 2).also {
        for (i in 0 until samples) {
            val v = (amplitude * sin(2 * PI * 1000 * i / 48000)).toInt()
            it[2 * i] = v.toByte(); it[2 * i + 1] = (v shr 8).toByte()
        }
    }

    @Test fun micLevelAndFailures() {
        var now = 0L
        val mic = MicMeter { now }
        fun feed(ms: Int, amplitude: Int) = repeat(ms / 10) { now += 10; mic.onSamples(tone(amplitude), 48000, 1) }
        feed(1000, 32767)
        assertEquals(-3f, mic.takeLevel(), 0.2f)
        feed(1000, 33)
        assertEquals(-63f, mic.takeLevel(), 1.5f)
        assertEquals(MicMeter.Status.OK, mic.status())
        feed(9000, 0); assertEquals(MicMeter.Status.OK, mic.status())
        feed(2000, 0); assertEquals(MicMeter.Status.SILENT, mic.status())
        feed(20, 5); assertEquals(MicMeter.Status.OK, mic.status())
        now += 6000; assertEquals(MicMeter.Status.DEAD, mic.status())
        mic.reset(); assertEquals(MicMeter.Status.OK, mic.status())
    }

    @Test fun noiseGate() {
        val gate = NoiseGate()
        val limit = NoiseGate.threshold(50)
        assertEquals(-40f, limit)
        var alerts = 0
        fun feed(from: Long, to: Long, db: Float) { for (t in from until to step 250) if (gate.onLevel(t, db, limit)) alerts++ }
        feed(0, 5000, -60f); assertFalse(gate.open)
        gate.onLevel(5000, -10f, limit); assertTrue(gate.open) // one bang
        feed(5250, 20_000, -60f); assertFalse(gate.open); assertEquals(0, alerts)
        feed(20_000, 30_000, -20f); assertEquals("one alert per crying", 1, alerts)
        feed(30_000, 60_000, -60f); feed(60_000, 62_000, -20f); assertEquals(2, alerts)
    }

    /** Runs a gate in steps of 250 ms. Returns after how many seconds it alerts, or null. */
    private fun alertAfter(seconds: Int, patient: Boolean = false, baby: Boolean = false, level: (Int) -> Float): Float? {
        val gate = NoiseGate()
        return (0 until seconds * 4).firstOrNull { gate.onLevel(100_000L + it * 250, level(it), -40f, baby, patient) }?.let { it / 4f }
    }

    @Test fun clicksAreNoBaby() {
        for (every in listOf(3, 4, 5, 8, 12, 28)) assertNull("click every $every reports", alertAfter(1800) { if (it % every == 0) -10f else -70f })
        assertNull("a click on the border of two reports, now and then", alertAfter(1800) { if (it % 40 < 2) -10f else -70f })
        assertEquals("crying", 1f, alertAfter(60) { if (it % 6 < 5) -10f else -70f })
        assertTrue("short whimpers", alertAfter(60) { if (it % 12 < 2) -35f else -70f }!! <= 4f)
        assertTrue("so many clicks that they are a noise", alertAfter(60) { if (it % 2 == 0) -10f else -70f }!! <= 9f)
        assertTrue("recognised as a baby", alertAfter(60, baby = true) { if (it % 6 == 0) -10f else -70f }!! <= 3f)
        assertNull("a bang", alertAfter(60) { if (it == 20) -5f else -70f })
    }

    @Test fun louderRingsSooner() {
        fun grizzle(db: Float) = alertAfter(120, patient = true) { if (it % 4 < 2) db else -70f }!!
        assertTrue("${grizzle(-20f)}", grizzle(-20f) <= 1.5f)
        assertTrue("${grizzle(-34f)}", grizzle(-34f) in 3f..8f)
        assertTrue("${grizzle(-40f)}", grizzle(-40f) in 15f..25f)
        assertTrue("quiet, but without a pause", alertAfter(60, patient = true) { -40f }!! in 8f..13f)
        assertTrue("without the option as before", alertAfter(60) { -40f }!! <= 1f)
        assertEquals("the scream at the end counts at once", 6f, alertAfter(60, patient = true) { if (it < 20) -40f else -10f }!!, 1f)
    }

    @Test fun alertsWaitUntilTheBabySleeps() {
        val min = 60_000L
        val pause = AlertPause()
        assertFalse(pause.on); assertFalse(pause.update(0, true)); assertNull(pause.left(0))
        pause.start(0)
        assertEquals(5 * min to 45 * min, pause.left(0))
        assertFalse(pause.update(4 * min, true)); assertFalse(pause.update(8 * min, false)); assertTrue(pause.on)
        assertEquals(1 * min to 37 * min, pause.left(8 * min))
        assertTrue(pause.update(9 * min, false)); assertFalse(pause.on); assertFalse(pause.update(9 * min + 1, false))
        pause.start(0)
        for (t in 0 until 45) assertFalse(pause.update(t * min, true))
        assertTrue("not for the whole night, however much it cries", pause.update(45 * min, true))
        pause.start(0); pause.stop(); assertFalse(pause.update(50 * min, false))
    }

    @Test fun soothingSoundIsNotTheBaby() {
        val limit = NoiseGate.threshold(50)
        val random = Random(3)
        /** Runs a night in steps of 250 ms and returns the seconds in which somebody would be told. */
        fun alerts(seconds: Int, late: Boolean = false, playing: (Int) -> Boolean = { true }, changed: (Int) -> Long = { 1 }, level: (Int) -> Float): Set<Int> {
            val floor = SoundFloor(); val alert = NoiseAlert(); val result = sortedSetOf<Int>()
            for (i in 0 until seconds * 4) {
                val s = i / 4; val now = 100_000L + i * 250
                val db = level(i)
                alert.onLevel(now, db, limit, floor.onLevel(now, db, playing(s), changed(s)), db >= limit, late)
                if (alert.active) result += s
            }
            return result
        }
        fun rain(db: Float) = db + random.nextInt(-10, 11) / 10f
        /** Cries of about a second with a short breath in between. */
        fun cry(i: Int, db: Float, behind: Float) = if (i % 6 < 5) db else rain(behind)

        assertEquals("rain alone", emptySet<Int>(), alerts(3600) { rain(-32f) })
        assertTrue("without any sound it is a baby", alerts(20, playing = { false }) { rain(-32f) }.size > 15)
        val cries = alerts(400) { i -> if (i / 4 in 200..260) cry(i, -22f, -32f) else rain(-32f) }
        assertTrue("$cries", cries.first() in 200..203 && cries.last() in 260..269 && cries.size > 60)
        assertTrue("the baby cries already when the sound starts", alerts(120) { cry(it, -22f, -35f) }.let { it.first() < 10 && it.size > 100 })
        assertTrue("and never becomes part of it", 3590 in alerts(3600) { if (it / 4 < 60) rain(-35f) else -25f })
        assertTrue("very loud next to very loud", alerts(60) { -12f }.size > 50)
        assertEquals("louder on purpose", emptySet<Int>(), alerts(600, changed = { if (it < 300) 1 else 2 }) { rain(if (it / 4 < 300) -38f else -30f) })
        assertTrue("after the sound", alerts(400, playing = { it < 200 }) { if (it / 4 < 200) rain(-32f) else if (it / 4 > 300) -36f else -60f }.min() in 300..305)
        assertEquals("a bang", emptySet<Int>(), alerts(300) { if (it == 800) -15f else rain(-32f) })
        assertTrue("late decision of the filter", alerts(300, late = true) { i -> if (i / 4 in 200..220) cry(i, -22f, -32f) else rain(-32f) }.any { it in 200..204 })
    }

    @Test fun noiseRingsAgain() {
        val book = AlarmBook(300_000)
        book.set("a", AlarmReason.NOISE, true)
        book.ringing(0)
        assertEquals(70_000, book.age("a", AlarmReason.NOISE, 70_000))
        book.silence(70_000)
        assertEquals(0, book.age("a", AlarmReason.NOISE, 80_000))
        assertTrue(book.ringing(369_000).isEmpty())
        assertEquals(1, book.ringing(370_000).size)
        assertEquals("gentle again", 1_000, book.age("a", AlarmReason.NOISE, 371_000))
    }

    @Test fun motion() {
        val size = MotionDetector.WIDTH * MotionDetector.HEIGHT
        val random = Random(1)
        fun scene(light: Int, movedPixels: Int = 0) = IntArray(size) { 80 + light + random.nextInt(-4, 5) + if (it < movedPixels) 60 else 0 }
        val d = MotionDetector()
        var now = 0L
        fun feed(n: Int, light: Int = 0, moved: Int = 0) = (1..n).count { now += 500; d.onImage(now, scene(light, if (it % 2 == 0) moved else 0), 2) }
        assertEquals("noise of the camera", 0, feed(200))
        assertEquals("light goes on", 0, feed(20, light = 70))
        assertEquals(1, feed(20, light = 70, moved = 80))
        assertEquals("pause between alerts", 0, feed(20, light = 70, moved = 80))
        assertEquals(1, feed(60, light = 70, moved = 80))
    }
}
