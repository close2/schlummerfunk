package monster.hexe.schlummerfunk.protocol

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class Role {
    BABY, PARENT;

    val wire: String get() = name.lowercase()
    val other: Role get() = if (this == BABY) PARENT else BABY
}

fun ByteArray.toBase64(): String = Base64.getEncoder().encodeToString(this)
fun ByteArray.toBase64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

object Crypto {
    private val random = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)
    fun randomId(): String = randomBytes(8).toHex()

    /** HKDF-SHA256 with an empty salt and one block of output. */
    fun hkdf(key: ByteArray, info: String): ByteArray {
        val prk = hmac(ByteArray(32), key)
        return hmac(prk, info.toByteArray() + 1)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun seal(key: ByteArray, plain: ByteArray, aad: String, nonce: ByteArray = randomBytes(12)): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.toByteArray())
        return (nonce + cipher.doFinal(plain)).toBase64()
    }

    /** Null for anything that was not sealed with this key and topic. */
    fun open(key: ByteArray, data: String, aad: String): ByteArray? = try {
        val bytes = Base64.getDecoder().decode(data)
        if (bytes.size < 28) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(aad.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12)
        }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1"), random); generateKeyPair() }

    /** Null if [peer] is not a valid P-256 key. */
    fun agree(own: KeyPair, peer: String): ByteArray? = try {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(peer))) as ECPublicKey
        val curve = (own.public as ECPublicKey).params
        if (key.params.curve != curve.curve || !onCurve(key)) null
        else KeyAgreement.getInstance("ECDH").run { init(own.private); doPhase(key, true); generateSecret() }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Some providers do not check this themselves, which would leak bits of the private key. */
    private fun onCurve(key: ECPublicKey): Boolean {
        val curve = key.params.curve
        val p = (curve.field as java.security.spec.ECFieldFp).p
        val x = key.w.affineX ?: return false
        val y = key.w.affineY ?: return false
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        return (y * y - (x * x * x + curve.a * x + curve.b)).mod(p).signum() == 0
    }
}

/** Everything that is derived from a pair key (or from the one-time secret of a pairing code). */
class PairKeys(key: ByteArray) {
    val serverTopic = Crypto.hkdf(key, "sf1 server-topic").copyOf(16).toHex()
    val lanTopic = Crypto.hkdf(key, "sf1 lan-topic").copyOf(16).toHex()
    private val fromBaby = Crypto.hkdf(key, "sf1 baby-to-parent")
    private val fromParent = Crypto.hkdf(key, "sf1 parent-to-baby")

    private fun keyOf(sender: Role) = if (sender == Role.BABY) fromBaby else fromParent

    fun seal(signal: Signal, sender: Role, topic: String): String =
        Crypto.seal(keyOf(sender), Wire.json.encodeToString(Signal.serializer(), signal).toByteArray(), topic)

    fun open(data: String, sender: Role, topic: String): Signal? {
        val plain = Crypto.open(keyOf(sender), data, topic) ?: return null
        return Wire.decode(Signal.serializer(), String(plain))
    }
}
