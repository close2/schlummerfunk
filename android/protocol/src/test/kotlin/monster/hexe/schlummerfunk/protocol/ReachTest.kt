package monster.hexe.schlummerfunk.protocol

import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReachTest {
    @get:Rule val folder = TemporaryFolder()

    /** Attempts within a time, one look per second. */
    private fun Escalation.run(from: Int, to: Int, delay: Int, repeat: Int, active: (Int) -> Boolean) =
        (from until to).mapNotNull { s -> update(s * 1000L, active(s), delay * 1000L, repeat * 1000L)?.let { s to it } }

    @Test fun callsOnlyIfNobodyReacts() {
        assertEquals(emptyList<Any>(), Escalation().run(1, 170, 180, 300) { true })
        assertEquals(listOf(181 to 0, 481 to 1, 781 to 2), Escalation().run(1, 1000, 180, 300) { true })
        val e = Escalation()
        e.run(1, 100, 180, 300) { true }
        e.confirm()
        assertEquals("silenced", emptyList<Any>(), e.run(100, 2000, 180, 300) { true })
        // After a quiet minute it is a new problem.
        assertEquals(listOf(2280 to 0), e.run(2000, 2400, 180, 300) { it > 2099 })
    }

    @Test fun shortPausesDoNotMatterButTheProblemMayEnd() {
        val short = Escalation().run(1, 400, 180, 300) { it % 40 < 20 }
        assertEquals(1, short.size); assertTrue(short.single().first in 181..201)
        assertEquals("over in time", emptyList<Any>(), Escalation().run(1, 1000, 180, 300) { it < 150 })
        assertEquals("never while it is over", emptyList<Any>(), Escalation().run(1, 1000, 180, 300) { it < 179 })
    }

    @Test fun aRestlessNightIsNotACallEveryMinute() {
        // Ten seconds of crying every two minutes, without delay: a pause of five minutes in between.
        val calls = Escalation().run(1, 3600, 0, 300) { it % 120 < 10 }.map { it.first }
        assertTrue(calls.zipWithNext().all { (a, b) -> b - a >= 300 })
        assertTrue("$calls", calls.size in 8..12)
        // Something that never ends becomes rare.
        assertTrue(Escalation().run(1, 8 * 3600, 0, 300) { true }.size < 25)
    }

    @Test fun failedDeliveryIsRepeatedSoon() {
        val e = Escalation()
        assertEquals(0, e.update(1000, true, 0, 300_000))
        e.failed(1000)
        assertNull(e.update(60_000, true, 0, 300_000))
        assertEquals(1, e.update(61_000, true, 0, 300_000))
    }

    @Test fun numbersAndLinks() {
        for (n in listOf("+43 660 1234567", "0660/123 45 67", "(0043) 1-234567")) assertTrue(n, isPhoneNumber(n))
        for (n in listOf("112", "911", "", "12345", "0660abc123", "00+436601234", "*21*0660123456#", "1234567890123456")) assertFalse(n, isPhoneNumber(n))
        assertEquals("https://open.spotify.com/track/x?si=1", findWebLink("Hör mal: https://open.spotify.com/track/x?si=1 toll"))
        for (l in listOf("http://a.b/", "file:///etc", "intent://x", "https://", "https://a@b.c/", "javascript:alert(1)")) assertFalse(l, isWebLink(l))
    }

    @Test fun files() {
        val from = Blobs(File(folder.root, "a")); val to = Blobs(File(folder.root, "b"))
        val content = Random(1).nextBytes(100_000)
        val id = from.add(content.inputStream(), 1_000_000)!!
        assertNull("too large", from.add(content.inputStream(), 99_999))
        val answers = mutableListOf<FileMessage>(); val stored = mutableListOf<String>()
        val receiver = FileReceiver(to, { answers += it }, { it.kind == FileMessage.SOUND && it.size < 1_000_000 }) { stored += it.name }
        val begin = FileMessage(FileMessage.FILE, id, FileMessage.SOUND, "  Lied\n.mp3 ", content.size.toLong())
        fun send(m: FileMessage, bytes: ByteArray) {
            receiver.onMessage(m)
            bytes.toList().chunked(16_000).forEach { receiver.onData(it.toByteArray()) }
        }
        send(begin, content.copyOf().also { it[50_000] = (it[50_000] + 1).toByte() })
        assertFalse("damaged", answers.removeLast().ok); assertFalse(to.has(id))
        send(begin.copy(kind = "app"), content); assertFalse(answers.removeLast().ok)
        send(begin.copy(id = "../../x"), content); assertFalse(answers.removeLast().ok)
        send(begin.copy(size = 50_000), content); assertFalse(answers.removeLast().ok)
        assertTrue(stored.isEmpty())

        receiver.onMessage(begin); receiver.onData(content.copyOf(1000)); receiver.close() // interrupted
        send(begin, content)
        assertTrue(answers.removeLast().ok); assertEquals(listOf("Lied.mp3"), stored)
        assertArrayEquals(content, to.file(id).readBytes())
        receiver.onMessage(begin); assertTrue("known already", answers.removeLast().ok)
        assertEquals("nothing is left over", 1, File(folder.root, "b").list()!!.size)
        to.keepOnly(emptySet()); assertFalse(to.has(id))
    }
}
