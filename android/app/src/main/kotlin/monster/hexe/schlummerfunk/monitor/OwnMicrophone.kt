package monster.hexe.schlummerfunk.monitor

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import monster.hexe.schlummerfunk.connection.Rtc

/** WebRTC listens only while a parent phone is connected. This listens when there is none. */
class OwnMicrophone(private val onSamples: (ByteArray, Int, Int) -> Unit) {
    @Volatile private var running = true
    private val thread = Thread(::run, "microphone").apply { start() }

    @SuppressLint("MissingPermission") // monitoring does not start without it
    private fun run() {
        while (running) {
            var record: AudioRecord? = null
            try {
                val bytes = RATE / 100 * 2
                record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(bytes * 20, AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                record.startRecording()
                val buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
                while (running) {
                    buffer.clear()
                    val n = record.read(buffer, bytes)
                    if (n <= 0) error("read $n")
                    Rtc.babyVoice?.invoke(buffer)
                    onSamples(ByteArray(n).also { buffer.position(0); buffer.get(it) }, RATE, 1)
                }
                record.stop()
            } catch (e: RuntimeException) {
                Diag.log("own microphone: $e")
                if (running) Thread.sleep(2000)
            } finally { record?.release() }
        }
    }

    fun stop() {
        running = false
        thread.join(1000)
    }

    private companion object { const val RATE = 48000 }
}
