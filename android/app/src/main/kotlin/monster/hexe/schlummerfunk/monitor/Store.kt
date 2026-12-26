package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import monster.hexe.schlummerfunk.common.AppJson
import monster.hexe.schlummerfunk.common.LogEntry
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.SoundFile
import monster.hexe.schlummerfunk.protocol.Want

@Serializable
data class StoredPair(
    val id: String,
    val name: String,
    /** The role of this phone in the pair. */
    val role: Role,
    val key: String,
    val server: String,
    val relayKey: String = "",
    val lan: List<String> = emptyList(),
    val want: Want = Want(),
    /** Survives a restart of the app during the night. */
    val quietSince: Long = 0,
    val symbol: String = "",
    val photo: String = "",
    /** Name and picture were chosen on this phone, so those of the baby phone do not replace them. */
    val ownProfile: Boolean = false,
    /** Baby phone: the other side is a browser that may only watch. */
    val viewer: Boolean = false,
)

@Serializable
data class Stored(
    val role: Role? = null,
    /** True while monitoring, so that a restart after a crash can be noticed. */
    val running: Boolean = false,
    val settings: Settings = Settings(),
    val pairs: List<StoredPair> = emptyList(),
    val lanPort: Int = 0,
    /** Server address to the other servers of the same operator. */
    val otherServers: Map<String, List<String>> = emptyMap(),
    /** Version 0.1.5 has switched on "do not disturb" of the whole phone. */
    val quieted: Boolean = false,
    /** Id of this app's own "do not disturb" profile. */
    val zenRule: String = "",
    /** Which version of this app's profile Android has. */
    val zenVersion: Int = 0,
    /** Media volume before the app has changed it, and what it was changed to. -1: not changed. */
    val mediaBefore: Int = -1,
    val mediaSet: Int = -1,
    /** Random name of this phone for a smart home. */
    val homeId: String = "",
    /** Baby phone: sounds that parents have sent. */
    val files: List<SoundFile> = emptyList(),
)

/** Settings and pair keys, encrypted with a key that only exists in the Android Keystore. */
class Store(context: Context, name: String = "store.bin") {
    private val file = AtomicFile(File(context.filesDir, name))

    /** The file exists but its key does not work. Then nobody knows whether monitoring was running. */
    var unreadable = false
        private set

    var data: Stored = load()
        private set

    fun update(change: (Stored) -> Stored) {
        val new = change(data)
        if (new == data) return
        data = new
        save()
    }

    private fun key(): SecretKey {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keystore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private fun load(): Stored = read().let { if (it.settings.deviceName.isEmpty()) it.copy(settings = it.settings.copy(deviceName = Build.MODEL)) else it }

    private fun read(): Stored {
        val bytes = try { file.readFully() } catch (_: IOException) { return Stored() } // the first start
        // The keystore of some phones fails now and then.
        repeat(4) { attempt ->
            if (attempt > 0) Thread.sleep(150)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
                return AppJson.decodeFromString(Stored.serializer(), String(cipher.doFinal(bytes, 12, bytes.size - 12)))
            } catch (e: GeneralSecurityException) {
                Diag.log("store cannot be decrypted: ${e.javaClass.simpleName}")
            } catch (e: RuntimeException) { // ProviderException of the keystore, or damaged content
                Diag.log("store cannot be read: ${e.javaClass.simpleName}")
            }
        }
        unreadable = true
        return Stored()
    }

    /** The latest change exists only in memory. */
    private var failed = false

    /** Perhaps there is space again. */
    fun retry() { if (failed) save() }

    private fun save() {
        failed = true
        if (unreadable) { // perhaps it can be read after a restart of the phone, so keep it
            unreadable = false
            try { file.baseFile.copyTo(File(file.baseFile.path + ".unreadable"), true) } catch (_: IOException) { }
        }
        val bytes = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.iv + cipher.doFinal(AppJson.encodeToString(Stored.serializer(), data).toByteArray())
        } catch (e: GeneralSecurityException) {
            return Diag.log("store cannot be encrypted: ${e.javaClass.simpleName}")
        } catch (e: ProviderException) {
            return Diag.log("store cannot be encrypted: ${e.javaClass.simpleName}")
        }
        var out: java.io.FileOutputStream? = null
        try {
            out = file.startWrite()
            out.write(bytes)
            file.finishWrite(out)
            failed = false
        } catch (e: IOException) {
            out?.let(file::failWrite)
            Diag.log("store cannot be written: ${e.message}")
        }
    }

    private companion object {
        const val ALIAS = "store"
    }
}

/** The activity log for the user. It stays on this phone for two weeks. */
class EventLog(context: Context) {
    private val file = File(context.filesDir, "events.jsonl")

    init {
        val limit = System.currentTimeMillis() - 14 * 24 * 3600_000L
        val entries = read()
        if (entries.any { it.time < limit } || entries.size > 5000) {
            try { file.writeText(entries.filter { it.time >= limit }.takeLast(4000).joinToString("") { AppJson.encodeToString(LogEntry.serializer(), it) + "\n" }) }
            catch (_: IOException) { } // storage is full
        }
    }

    private fun read(): List<LogEntry> = try {
        file.readLines().mapNotNull {
            try { AppJson.decodeFromString(LogEntry.serializer(), it) } catch (_: IllegalArgumentException) { null }
        }
    } catch (_: IOException) {
        emptyList()
    }

    @Synchronized
    fun add(kind: LogKind, who: String = "", detail: String = "") {
        Diag.log("event $kind $detail")
        try {
            file.appendText(AppJson.encodeToString(LogEntry.serializer(), LogEntry(System.currentTimeMillis(), kind, who, detail)) + "\n")
        } catch (_: IOException) { }
    }

    @Synchronized
    fun latest(): List<LogEntry> = read().takeLast(300).reversed()
}

/** Technical report about a night, for finding errors. Contains no addresses, names or keys. */
object Diag {
    private var file: File? = null
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val address = Regex("""\b\d{1,3}(\.\d{1,3}){3}\b|\b(?:[0-9a-fA-F]{1,4}:){3,}[0-9a-fA-F:]*|(?:[0-9a-fA-F]{1,4}:)*[0-9a-fA-F]{0,4}::[0-9a-fA-F:]*""")

    @Synchronized
    fun init(context: Context) {
        val dir = File(context.filesDir, "report").apply { mkdirs() }
        file = File(dir, "report.txt")
    }

    @Synchronized
    fun log(text: String) {
        val message = text.replace(address, "<address>")
        android.util.Log.i("schlummerfunk", message)
        val f = file ?: return
        try {
            if (f.length() > 2_000_000) f.renameTo(File(f.parentFile, "report-old.txt"))
            f.appendText(format.format(Date()) + " " + message + "\n")
        } catch (_: IOException) { }
    }
}
