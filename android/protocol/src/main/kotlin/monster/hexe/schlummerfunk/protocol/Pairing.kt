package monster.hexe.schlummerfunk.protocol

import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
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
    /** [fingerprint] of the baby phone's public key, so that nobody else can answer in its place. */
    val pk: String = "",
) {
    val secret: ByteArray get() = Base64.getUrlDecoder().decode(s)

    fun encode(prefix: String = PREFIX): String = prefix + Wire.json.encodeToString(serializer(), this).toByteArray().toBase64Url()

    companion object {
        private const val PREFIX = "schlummerfunk://pair?d="
        /** Shown by a browser that wants to watch: [pk] is its own key, and the baby phone scans the code. */
        const val WATCH = "schlummerfunk://watch?d="
        const val LIFETIME_SECONDS = 300L

        fun create(name: String, server: String, relayKey: String?, lan: List<String>, nowSeconds: Long) =
            Invite(PROTOCOL_VERSION, Crypto.randomBytes(32).toBase64Url(), nowSeconds + LIFETIME_SECONDS, name, server, relayKey, lan)

        fun decode(text: String, prefix: String = PREFIX): Invite? {
            val body = text.trim().takeIf { it.startsWith(prefix) && it.length < 8192 }?.removePrefix(prefix) ?: return null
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

fun fingerprint(publicKey: String): String = MessageDigest.getInstance("SHA-256").digest(publicKey.toByteArray()).toBase64Url()

/**
 * Six digits that both phones show. They differ if somebody with a photo of the code has put themselves in between.
 * Slow on purpose: nobody can try enough keys to hit the same digits while the parents are waiting.
 */
fun comparisonCode(secret: ByteArray, babyFingerprint: String, parentPublicKey: String): String {
    val spec = PBEKeySpec((babyFingerprint + parentPublicKey).toCharArray(), secret, 20_000, 32)
    val b = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    val n = b.fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xff) } % 1_000_000
    return "%03d %03d".format(java.util.Locale.ROOT, n / 1000, n % 1000)
}

/** One side of the key exchange. Both sides end up with the same [pairKey]. */
class PairingExchange(private val secret: ByteArray) {
    private val own = Crypto.newKeyPair()
    val publicKey: String = own.public.encoded.toBase64()

    fun pairKey(peerPublicKey: String): ByteArray? =
        Crypto.agree(own, peerPublicKey)?.let { Crypto.hkdf(it + secret, "sf1 pair-key") }
}
