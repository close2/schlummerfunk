package monster.hexe.schlummerfunk.protocol

import java.net.URI
import java.util.Base64
import kotlinx.serialization.Serializable

/** Content of the QR code. */
@Serializable
data class Invite(
    val v: Int = 0,
    val s: String = "",
    val exp: Long = 0,
    val name: String = "",
    val server: String = "",
    val relayKey: String? = null,
    val lan: List<String> = emptyList(),
) {
    val secret: ByteArray get() = Base64.getUrlDecoder().decode(s)

    fun encode(): String = PREFIX + Wire.json.encodeToString(serializer(), this).toByteArray().toBase64Url()

    companion object {
        private const val PREFIX = "schlummerfunk://pair?d="
        const val LIFETIME_SECONDS = 300L

        fun create(name: String, server: String, relayKey: String?, lan: List<String>, nowSeconds: Long) =
            Invite(PROTOCOL_VERSION, Crypto.randomBytes(32).toBase64Url(), nowSeconds + LIFETIME_SECONDS, name, server, relayKey, lan)

        fun decode(text: String): Invite? {
            val body = text.trim().takeIf { it.startsWith(PREFIX) && it.length < 8192 }?.removePrefix(PREFIX) ?: return null
            return try {
                Wire.decode(serializer(), String(Base64.getUrlDecoder().decode(body)))
                    ?.takeIf { it.v >= 1 && it.secret.size == 32 && isServerUrl(it.server) }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/** Only encrypted connections, except to the phone itself for tests. Empty means "no server". */
fun isServerUrl(url: String): Boolean {
    if (url.isEmpty()) return true
    val uri = try { URI(url) } catch (_: Exception) { return false }
    if (uri.host.isNullOrEmpty() || uri.userInfo != null) return false
    return uri.scheme == "wss" || (uri.scheme == "ws" && (uri.host == "127.0.0.1" || uri.host == "localhost"))
}

/** One side of the key exchange. Both sides end up with the same [pairKey]. */
class PairingExchange(private val secret: ByteArray) {
    private val own = Crypto.newKeyPair()
    val publicKey: String = own.public.encoded.toBase64()

    fun pairKey(peerPublicKey: String): ByteArray? =
        Crypto.agree(own, peerPublicKey)?.let { Crypto.hkdf(it + secret, "sf1 pair-key") }
}
