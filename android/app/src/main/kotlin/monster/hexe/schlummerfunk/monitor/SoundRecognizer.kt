package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.os.SystemClock
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import monster.hexe.schlummerfunk.protocol.SoundJudge
import monster.hexe.schlummerfunk.protocol.SoundKind
import monster.hexe.schlummerfunk.protocol.SoundWindow
import monster.hexe.schlummerfunk.protocol.Verdict
import org.tensorflow.lite.Interpreter

/** Recognises sounds on the phone itself. If anything fails, every noise is "unknown" and reaches the parents. */
class SoundRecognizer(private val context: Context) {
    val window = SoundWindow()
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "sounds") }
    private val busy = AtomicBoolean()
    private var model: Interpreter? = null
    private var judge: SoundJudge? = null
    @Volatile private var failed = false
    /** Has recognised something, so the model works on this phone. */
    val working: Boolean get() = !failed && last != null
    @Volatile private var last: Pair<Long, Verdict?>? = null

    /** The judgement about the last moment, null if there is none yet. */
    fun verdict(): Verdict? {
        if (failed) return Verdict(SoundKind.UNKNOWN, false)
        val (time, verdict) = last ?: return null
        return verdict.takeIf { SystemClock.elapsedRealtime() - time < 900 }
    }

    /** Every half second while there is something to hear. */
    fun listen() {
        if (failed || !busy.compareAndSet(false, true)) return
        thread.execute {
            try {
                val sound = window.take() ?: return@execute
                val m = model ?: load()
                val scores = arrayOf(FloatArray(CLASSES))
                m.run(sound, scores)
                if (last == null) Diag.log("sound recognition works")
                last = SystemClock.elapsedRealtime() to judge!!.judge(scores[0])
            } catch (e: IOException) {
                fail(e)
            } catch (e: RuntimeException) {
                fail(e)
            } catch (e: LinkageError) { // no native library for this phone
                fail(e)
            } finally {
                busy.set(false)
            }
        }
    }

    fun quiet() { thread.execute { judge?.reset() } }

    private fun fail(e: Throwable) {
        failed = true
        Diag.log("sound recognition is off: $e")
    }

    private fun load(): Interpreter {
        judge = SoundJudge(context.assets.open("yamnet_labels.txt").bufferedReader().use { it.readLines() }.filter { it.isNotEmpty() })
        val bytes: ByteBuffer = context.assets.openFd("yamnet.tflite").use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) }
        }
        return Interpreter(bytes, Interpreter.Options().setNumThreads(1)).also { model = it }
    }

    fun close() {
        thread.execute { model?.close(); model = null }
        thread.shutdown()
    }

    private companion object {
        const val CLASSES = 521
    }
}
