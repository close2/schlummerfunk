package monster.hexe.schlummerfunk.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundsTest {
    private val labels = javaClass.getResource("/yamnet_labels.txt")!!.readText().lines().filter { it.isNotEmpty() }
    private fun scores(vararg s: Pair<String, Float>) = FloatArray(labels.size).also { for ((n, v) in s) it[labels.indexOf(n)] = v }

    @Test fun onlyCertainOtherSoundsAreFiltered() {
        val j = SoundJudge(labels)
        val dog = scores("Dog" to 0.9f, "Animal" to 0.95f)
        assertNull("needs a second look", j.judge(dog))
        assertEquals(Verdict(SoundKind.DOG, true), j.judge(dog))
        for (n in listOf("Baby cry, infant cry", "Child speech, kid speaking", "Babbling", "Speech", "Baby laughter", "Cough", "Thump, thud", "Smoke detector, smoke alarm")) {
            val v = j.judge(scores("Dog" to 0.95f, n to 0.1f))
            assertEquals("dog and a trace of $n", Verdict(SoundKind.DOG, false), v)
            assertNull(j.judge(dog)) // starts again
        }
        for (name in SoundKind.PROTECTED) repeat(3) { assertFalse(name, j.judge(scores(name to 0.99f))!!.other) }
        repeat(3) { assertFalse(j.judge(scores("Vacuum cleaner" to 0.99f))!!.other) }
        assertEquals(SoundKind.UNKNOWN, j.judge(scores("Dog" to 0.2f))!!.kind)
        assertEquals("crying is named first", SoundKind.CRY, j.judge(scores("Music" to 0.9f, "Baby cry, infant cry" to 0.4f))!!.kind)
    }

    private val dog = Verdict(SoundKind.DOG, true)
    private val baby = Verdict(SoundKind.VOICE, false)

    @Test fun filterLetsThroughInDoubt() {
        val f = NoiseFilter()
        // Undecided: counts after two seconds, also if it is over by then.
        assertFalse(f.counts(0, true, null)); assertFalse(f.counts(1750, true, null)); assertTrue(f.counts(2000, true, null))
        val g = NoiseFilter()
        assertFalse(g.counts(0, true, null)); assertFalse(g.counts(500, false, null)); assertTrue(g.counts(2000, false, null)); assertFalse(g.counts(2250, false, null))
        // The baby is recognised after the sound has ended.
        val h = NoiseFilter()
        assertFalse(h.counts(0, true, null)); assertTrue(h.counts(500, false, baby)); assertFalse(h.counts(750, false, baby))
    }

    @Test fun dogIsIgnoredButNotForLong() {
        val f = NoiseFilter()
        assertFalse(f.counts(0, true, null)); assertFalse(f.counts(1000, true, dog)); assertFalse(f.counts(3000, false, null))
        assertFalse(f.counts(5750, true, dog))
        val g = NoiseFilter()
        val counted = (0L..8000L step 250).firstOrNull { g.counts(it, true, dog) }
        assertEquals(5000L, counted)
        // The baby starts while the dog is still barking.
        val h = NoiseFilter()
        h.counts(0, true, dog)
        assertTrue(h.counts(250, true, baby))
    }

    @Test fun repeatedShortNoiseIsNotIgnoredForever() {
        // Two seconds of "dog", four seconds of quiet, again and again: the model could be wrong about this child.
        val f = NoiseFilter()
        val counted = (0L..60_000L step 250).firstOrNull { t -> f.counts(t, t % 6000 < 2000, if (t % 6000 < 2000) dog else null) }
        assertNotNull(counted)
        assertTrue("$counted", counted!! in 20_000..40_000)
        val rare = NoiseFilter()
        assertTrue((0L..600_000L step 250).none { t -> rare.counts(t, t % 60_000 < 2000, if (t % 60_000 < 2000) dog else null) })
    }

    @Test fun withoutRecognitionNothingIsDelayedAgain() {
        val f = NoiseFilter()
        assertEquals(2000L, (0L..5000L step 250).first { f.counts(it, true, null) })
        f.counts(6000, false, null)
        assertTrue(f.counts(20_000, true, null))
        f.counts(20_250, true, baby)
        f.counts(20_500, false, null)
        assertFalse("works after all", f.counts(40_000, true, null))
    }

    @Test fun windowConvertsSampleRates() {
        for (rate in listOf(8000, 16000, 44100, 48000)) {
            val w = SoundWindow()
            assertNull(w.take())
            var n = 0
            repeat(150) {
                val size = rate / 100
                w.onSamples(ByteArray(size * 2).also { b ->
                    for (i in 0 until size) {
                        val v = (16000 * sin(2 * PI * 500 * n++ / rate)).toInt()
                        b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte()
                    }
                }, rate, 1)
            }
            val x = w.take()
            assertNotNull(x)
            val crossings = (1 until x!!.size).count { (x[it - 1] < 0) != (x[it] < 0) }
            assertTrue("$rate Hz: $crossings", abs(crossings - 975) < 15) // 500 Hz for 0.975 s
            assertTrue(x.max() in 0.4f..0.6f)
        }
    }
}
