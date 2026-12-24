package monster.hexe.schlummerfunk.protocol

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CryptoTest {
    private val key = ByteArray(32) { it.toByte() }

    /** RFC 5869, test case 3 (empty salt and info), first block. */
    @Test fun hkdfMatchesRfc() {
        val ikm = ByteArray(22) { 0x0b }
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d", Crypto.hkdf(ikm, "").toHex())
    }

    @Test fun vectorsForOtherImplementations() {
        val keys = PairKeys(key)
        val nonce = ByteArray(12) { (it + 100).toByte() }
        val plain = """{"k":"bye","v":1,"min":1,"sid":"0011223344556677","n":1}"""
        val sealed = Crypto.seal(Crypto.hkdf(key, "sf1 baby-to-parent"), plain.toByteArray(), keys.serverTopic, nonce)
        val expected = """
            {
              "pairKey": "${key.toBase64()}",
              "serverTopic": "${keys.serverTopic}",
              "lanTopic": "${keys.lanTopic}",
              "babyToParent": "${Crypto.hkdf(key, "sf1 baby-to-parent").toBase64()}",
              "parentToBaby": "${Crypto.hkdf(key, "sf1 parent-to-baby").toBase64()}",
              "envelope": {
                "sender": "baby", "aad": "server topic",
                "nonce": "${nonce.toBase64()}",
                "plaintext": ${kotlinx.serialization.json.JsonPrimitive(plain)},
                "sealed": "$sealed"
              }
            }
        """.trimIndent() + "\n"
        val file = File("../../protocol/vectors.json")
        if (!file.exists()) file.writeText(expected) // delete the file to create it again
        assertEquals(file.readText(), expected)
        assertEquals("0011223344556677", keys.open(sealed, Role.BABY, keys.serverTopic)?.sid)
    }

    @Test fun envelopeRejectsEverythingElse() {
        val keys = PairKeys(key)
        val sealed = keys.seal(Signal("hello", sid = "a"), Role.PARENT, keys.lanTopic)
        assertEquals("a", keys.open(sealed, Role.PARENT, keys.lanTopic)?.sid)
        assertNull("reflected", keys.open(sealed, Role.BABY, keys.lanTopic))
        assertNull("other topic", keys.open(sealed, Role.PARENT, keys.serverTopic))
        assertNull("other key", PairKeys(ByteArray(32)).open(sealed, Role.PARENT, keys.lanTopic))
        val flipped = java.util.Base64.getDecoder().decode(sealed).also { it[20] = (it[20] + 1).toByte() }
        assertNull("changed", keys.open(flipped.toBase64(), Role.PARENT, keys.lanTopic))
        for (bad in listOf("", "x", "????", "AAAA")) assertNull(keys.open(bad, Role.PARENT, keys.lanTopic))
    }

    @Test fun pairingGivesBothTheSameKey() {
        val secret = Crypto.randomBytes(32)
        val baby = PairingExchange(secret)
        val parent = PairingExchange(secret)
        val key = baby.pairKey(parent.publicKey)!!
        assertArrayEquals(key, parent.pairKey(baby.publicKey))
        assertFalse(key.contentEquals(PairingExchange(ByteArray(32)).pairKey(parent.publicKey)))
        assertNull(baby.pairKey("bm90IGEga2V5"))
        assertNull(baby.pairKey("%%%"))
    }

    @Test fun comparisonCodeShowsWhoIsInBetween() {
        val secret = Crypto.randomBytes(32)
        val baby = PairingExchange(secret); val parent = PairingExchange(secret); val stranger = PairingExchange(secret)
        val code = comparisonCode(secret, fingerprint(baby.publicKey), parent.publicKey)
        assertTrue(code, Regex("[0-9]{3} [0-9]{3}").matches(code))
        assertEquals(code, comparisonCode(secret, fingerprint(baby.publicKey), parent.publicKey))
        assertNotEquals(code, comparisonCode(secret, fingerprint(baby.publicKey), stranger.publicKey))
        assertNotEquals(fingerprint(baby.publicKey), fingerprint(stranger.publicKey))
    }

    @Test fun inviteSurvivesTheQrCode() {
        val invite = Invite.create("Bär & Söhne", "wss://schlummerfunk.hexe.monster", "key", listOf("192.0.2.7:47113"), 1000)
        assertEquals(invite, Invite.decode(" " + invite.encode() + "\n"))
        assertEquals(1300, invite.exp)
        assertNull(Invite.decode("https://example.com"))
        assertNull(Invite.decode("schlummerfunk://pair?d=AAAA"))
        assertNull("no encryption", Invite.decode(invite.copy(server = "ws://example.com").encode()))
        assertNull("short secret", Invite.decode(invite.copy(s = "AAAA").encode()))
    }

    @Test fun unknownFieldsAndKindsAreIgnored() {
        assertEquals("future", Wire.decode(Signal.serializer(), """{"k":"future","new":{"a":[1]}}""")?.k)
        assertNull(Wire.decode(Signal.serializer(), "[]"))
        assertTrue(Signal(v = 5, min = 1).compatible)
        assertFalse(Signal(v = 5, min = 2).compatible)
    }

    @Test fun hostPort() {
        assertEquals(47113, parseHostPort("192.0.2.7:47113")?.port)
        assertEquals(1, parseHostPort("[2001:db8::1]:1")?.port)
        for (bad in listOf("example.com:80", "192.0.2.7", "192.0.2.7:0", ":1", "")) assertNull(bad, parseHostPort(bad))
    }
}
