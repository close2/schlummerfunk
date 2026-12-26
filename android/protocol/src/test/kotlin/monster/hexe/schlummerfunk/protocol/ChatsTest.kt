package monster.hexe.schlummerfunk.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatsTest {
    @Test fun telegramChats() {
        fun message(id: Int, name: String, text: String) = """{"update_id":1,"message":{"message_id":1,"from":{"id":$id},"chat":{"id":$id,"first_name":"$name","type":"private"},"text":"$text"}}"""
        val group = """{"update_id":2,"my_chat_member":{"chat":{"id":-100,"title":"Family","type":"group"},"from":{"id":1}}}"""
        val chats = Telegram.parse("""{"ok":true,"result":[${message(1, "Ann", "/start abc")},${message(1, "Ann", "hello")},${message(2, "Bob", "/start xyz")},$group]}""", "abc")!!
        assertEquals(listOf("-100", "2", "1"), chats.map { it.id })
        assertEquals("Family", chats[0].name)
        assertEquals(listOf("1"), chats.filter { it.mine }.map { it.id })
        assertEquals(emptyList<Telegram.Chat>(), Telegram.parse("""{"ok":true,"result":[]}""", "abc"))
        assertNull(Telegram.parse("nonsense", "abc"))
        assertTrue(Telegram.isToken("123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11"))
        assertFalse(Telegram.isToken("@my_bot"))
        assertTrue(Regex("[A-Za-z0-9_-]{1,64}").matches(Telegram.code))
    }

    @Test fun matrixIds() {
        for (good in listOf("@ann:matrix.org", "@a.b=c:example.org:8448")) assertTrue(good, Matrix.isId(good))
        for (bad in listOf("ann", "@ann", "ann@matrix.org", "@ann:evil.org/path", "@a b:matrix.org", "#room:matrix.org")) assertFalse(bad, Matrix.isId(bad))
        for (good in listOf("https://matrix.example.org", "https://matrix.example.org:8448/subpath")) assertTrue(good, Matrix.isHomeserverUrl(good))
        for (bad in listOf("http://matrix.example.org", "https://user:pw@matrix.example.org", "https://matrix.example.org?x=1", "https://matrix.example.org#frag")) assertFalse(bad, Matrix.isHomeserverUrl(bad))
    }

    @Test fun httpRejectsOversizedBody() {
        val server = java.net.ServerSocket(0)
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            server.accept().use { s ->
                val input = s.getInputStream()
                val buf = ByteArray(1024)
                input.read(buf)
                val out = s.getOutputStream()
                val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${600 * 1024}\r\nConnection: close\r\n\r\n".toByteArray())
                try {
                    repeat(38) { out.write(chunk) }
                    out.flush()
                } catch (_: java.io.IOException) { }
            }
        }
        try {
            assertNull(Http.request("http://127.0.0.1:${server.localPort}/big"))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    /** With a real server: MATRIX_URL, and the accounts "bot" and "ann" with the password "test-password". */
    @Test fun matrixServer() {
        val url = System.getenv("MATRIX_URL") ?: return
        val bot = "@bot:localhost"; val ann = "@ann:localhost"
        assertEquals(Matrix.Problem.LOGIN, assertThrows(Matrix.Failed::class.java) { Matrix.connect(bot, "wrong", ann, url) }.problem)
        assertEquals(Matrix.Problem.SERVER, assertThrows(Matrix.Failed::class.java) { Matrix.connect(bot, "wrong", ann, "http://127.0.0.1:1") }.problem)
        val a = Matrix.connect(bot, "test-password", ann, url)
        assertTrue(a.ownLogin)
        assertEquals(false, Matrix.joined(a.url, a.token, a.room, ann))

        val login = Http.request("$url/_matrix/client/v3/login", """{"type":"m.login.password","identifier":{"type":"m.id.user","user":"ann"},"password":"test-password"}""")!!
        val token = Http.json(login.second)!!.text("access_token")!!
        assertEquals(200, Http.request("$url/_matrix/client/v3/join/${Http.encode(a.room)}", "{}", Matrix.auth(token))!!.first)
        assertEquals(true, Matrix.joined(a.url, a.token, a.room, ann))
        repeat(2) { assertEquals(200, Http.request(Matrix.sendUrl(a.url, a.room, "x1"), Matrix.message(ann, "Mia: loud"), Matrix.auth(a.token), method = "PUT")!!.first) }
        val seen = Http.request("$url/_matrix/client/v3/rooms/${Http.encode(a.room)}/messages?dir=b&limit=50", headers = Matrix.auth(token))!!.second
        assertEquals("sent once: $seen", 1, Regex("Mia: loud").findAll(seen).count())

        val again = Matrix.connect(bot, a.token, ann, url) // with the access token instead of the password
        assertFalse(again.ownLogin)
        Matrix.logout(a.url, a.token)
        assertNull(Matrix.joined(a.url, a.token, a.room, ann))
    }

    @Test fun whatsApp() {
        assertTrue(WhatsApp.isNumber("+43 660 1234567")); assertFalse(WhatsApp.isNumber("0660 1234567"))
        assertTrue(WhatsApp.isTemplate("baby_alert:en_US") && WhatsApp.isTemplate("baby")); assertFalse(WhatsApp.isTemplate("Baby alert"))
        assertEquals("https://api.callmebot.com/whatsapp.php?phone=%2B436601234567&text=Mia%20%26%20Tom&apikey=12", WhatsApp.callMeBotUrl("+43 660 1234567", "12", "Mia & Tom"))
        // Real answers of CallMeBot.
        assertFalse(WhatsApp.accepted(203, "<p>Message to: +1<p>Text to send: Test<p><b>APIKey is invalid.</b>"))
        assertFalse(WhatsApp.accepted(201, "ERROR: phone parameter is <b>missing</b>"))
        assertTrue(WhatsApp.accepted(200, "Message queued."))
        assertEquals("""{"messaging_product":"whatsapp","recipient_type":"individual","to":"436601234567","type":"template","template":{"name":"baby","language":{"code":"de"},""" +
            """"components":[{"type":"body","parameters":[{"type":"text","text":"Mia is loud"}]}]}}""", WhatsApp.metaMessage("+43 660 1234567", "baby:de", "Mia\n  is loud"))
    }
}
