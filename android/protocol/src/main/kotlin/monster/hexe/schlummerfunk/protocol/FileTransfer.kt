package monster.hexe.schlummerfunk.protocol

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable

/** Text message of the `file` channel. Everything binary between `file` and `done` belongs to the file. */
@Serializable
data class FileMessage(val k: String = "", val id: String = "", val kind: String = "", val name: String = "", val size: Long = 0, val ok: Boolean = false) {
    companion object {
        /** A file begins. */
        const val FILE = "file"
        /** Answer: arrived and stored, or refused. */
        const val DONE = "done"
        const val SOUND = "sound"
        const val PHOTO = "photo"
    }
}

/** Files are called by the SHA-256 of their content, so the same one never exists twice and damage is noticed. */
class Blobs(private val dir: File) {
    init { dir.mkdirs() }

    fun file(id: String): File = File(dir, id.also { require(isId(it)) })
    fun has(id: String) = isId(id) && file(id).isFile
    fun delete(id: String) { if (isId(id)) file(id).delete() }

    /** Null if it is larger than [limit] or cannot be read. */
    fun add(from: InputStream, limit: Long): String? {
        val part = File.createTempFile("new", ".part", dir)
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            part.outputStream().use { out ->
                val b = ByteArray(64 * 1024)
                while (true) {
                    val n = from.read(b)
                    if (n < 0) break
                    size += n
                    if (size > limit) return null
                    digest.update(b, 0, n)
                    out.write(b, 0, n)
                }
            }
            if (size == 0L) null else hex(digest.digest()).takeIf { part.renameTo(file(it)) }
        } catch (_: IOException) {
            null
        } finally { part.delete() }
    }

    /** Removes everything else, also what an interrupted transfer has left. */
    fun keepOnly(ids: Set<String>) { dir.listFiles()?.forEach { if (it.name !in ids) it.delete() } }

    internal fun part() = File.createTempFile("part", ".part", dir)
    val free: Long get() = dir.usableSpace

    companion object {
        private val pattern = Regex("[0-9a-f]{64}")
        fun isId(text: String) = pattern.matches(text)
        internal fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Receives one file at a time. Not thread safe.
 * [accept]: whether this file is wanted at all. [done]: it is stored, or could not be.
 */
class FileReceiver(private val blobs: Blobs, private val answer: (FileMessage) -> Unit, private val accept: (FileMessage) -> Boolean, private val done: (FileMessage) -> Unit) {
    private var current: FileMessage? = null
    private var file: File? = null
    private var out: OutputStream? = null
    private var digest = MessageDigest.getInstance("SHA-256")
    private var size = 0L

    fun onMessage(message: FileMessage) {
        if (message.k != FileMessage.FILE) return
        close()
        val m = message.copy(name = message.name.filterNot { it.isISOControl() }.trim().take(80))
        if (!Blobs.isId(m.id) || m.size <= 0 || !accept(m)) return refuse(m)
        if (blobs.has(m.id)) return finish(m)
        if (blobs.free < m.size + RESERVE) return refuse(m)
        try {
            file = blobs.part()
            out = file!!.outputStream()
        } catch (_: IOException) { return refuse(m) }
        current = m
        size = 0
        digest = MessageDigest.getInstance("SHA-256")
    }

    fun onData(data: ByteArray) {
        val m = current ?: return // the rest of a refused file
        size += data.size
        try {
            if (size > m.size) throw IOException("too long")
            out!!.write(data)
            digest.update(data)
            if (size < m.size) return
            out!!.close()
            if (Blobs.hex(digest.digest()) != m.id || !file!!.renameTo(blobs.file(m.id))) throw IOException("damaged")
        } catch (_: IOException) {
            close()
            return refuse(m)
        }
        close()
        finish(m)
    }

    private fun refuse(m: FileMessage) = answer(FileMessage(FileMessage.DONE, m.id, ok = false))

    private fun finish(m: FileMessage) {
        done(m)
        answer(FileMessage(FileMessage.DONE, m.id, ok = true))
    }

    /** The connection has ended, or another file begins. */
    fun close() {
        current = null
        try { out?.close() } catch (_: IOException) { }
        out = null
        file?.delete()
        file = null
    }

    private companion object { const val RESERVE = 200_000_000L }
}
