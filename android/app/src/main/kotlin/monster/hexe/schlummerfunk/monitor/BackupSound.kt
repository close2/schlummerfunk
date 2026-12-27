package monster.hexe.schlummerfunk.monitor

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import monster.hexe.schlummerfunk.protocol.Adpcm
import monster.hexe.schlummerfunk.protocol.FrameCutter
import monster.hexe.schlummerfunk.protocol.OpusPackets

private const val MIME = "audio/opus"
private const val WAIT_US = 10_000L

/** Baby phone: turns what the microphone hears into Opus for the emergency path. Has its own thread, because Android's codecs may block.
 * If there is no such codec, or it fails, [Adpcm] does the work. */
class BackupEncoder {
    @Volatile private var running = true
    private val frames = LinkedBlockingQueue<ShortArray>(OpusPackets.MAX_PACKETS)
    private val packets = ArrayDeque<ByteArray>()
    private var plain = false // guarded by packets
    private val cutter = FrameCutter { frames.offer(it) }
    private val thread = Thread(::run, "backup-encoder").apply { start() }

    @Synchronized
    fun onSamples(pcm: ByteArray, rate: Int, channels: Int) = cutter.onSamples(pcm, rate, channels)

    /** Everything since the last call, see [OpusPackets], and whether it is [Adpcm]. Null: the microphone delivers nothing. */
    fun take(): Pair<ByteArray?, Boolean> = synchronized(packets) { (OpusPackets.join(packets.toList()) to plain).also { packets.clear() } }

    private fun add(packet: ByteArray) = synchronized(packets) {
        packets.addLast(packet)
        if (packets.size > OpusPackets.MAX_PACKETS) packets.removeFirst()
    }

    private fun run() {
        try {
            opus()
        } catch (e: Exception) { // also CodecException and InterruptedException
            if (!running) return
            Diag.log("backup encoder: $e")
        }
        synchronized(packets) {
            packets.clear()
            plain = true
        }
        val adpcm = Adpcm.Encoder()
        try {
            while (running) frames.poll(100, TimeUnit.MILLISECONDS)?.let { add(adpcm.encode(it)) }
        } catch (_: InterruptedException) { }
    }

    private fun opus() {
        val codec = MediaCodec.createEncoderByType(MIME)
        try {
            val format = MediaFormat.createAudioFormat(MIME, OpusPackets.RATE, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, OpusPackets.BITRATE)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var time = 0L
            while (running) {
                // One frame in each buffer, so that there is one packet in each buffer that comes out.
                frames.poll(100, TimeUnit.MILLISECONDS)?.let { frame ->
                    var index = -1
                    while (running && index < 0) {
                        index = codec.dequeueInputBuffer(WAIT_US)
                        if (index < 0) drain(codec, info)
                    }
                    if (index < 0) return
                    val buffer = codec.getInputBuffer(index)!!
                    buffer.clear()
                    buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(frame)
                    codec.queueInputBuffer(index, 0, frame.size * 2, time, 0)
                    time += 20_000
                }
                drain(codec, info)
            }
        } finally { try { codec.release() } catch (_: RuntimeException) { } }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val packet = ByteArray(info.size)
                codec.getOutputBuffer(index)!!.apply { position(info.offset); get(packet) }
                add(packet)
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    fun stop() {
        running = false
        thread.interrupt()
    }
}

/** Parent phone: plays the sound of the emergency path. [onPlayed]: this phone really plays, even if it is silence. */
class BackupPlayer(private val onPlayed: () -> Unit) {
    @Volatile private var running = true
    /** 1: as it is. */
    @Volatile var gain = 0f
    /** When sound was last unpacked successfully. Before that it does not count as heard. */
    @Volatile var decodedAt = 0L
        private set
    private class Packet(val data: ByteArray, val adpcm: Boolean)
    private val waiting = LinkedBlockingQueue<Packet>()
    private val thread = Thread(::run, "backup-player").apply { start() }

    fun add(packets: List<ByteArray>, adpcm: Boolean) {
        // After a stall everything arrives at once. Rather a gap than being late for the rest of the night.
        if (waiting.size > LATE) while (waiting.size > CUSHION * 5) waiting.poll()
        packets.forEach { waiting.add(Packet(it, adpcm)) }
    }

    private fun run() {
        while (running) {
            var codec: MediaCodec? = null
            var track: AudioTrack? = null
            try {
                codec = MediaCodec.createDecoderByType(MIME)
                codec.configure(decoderFormat(), null, null, 0)
                codec.start()
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(OpusPackets.RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(OpusPackets.RATE / 5 * 2, AudioTrack.getMinBufferSize(OpusPackets.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                    .build()
                track.play()
                play(codec, track)
            } catch (e: Exception) {
                Diag.log("backup player: $e")
                if (running) try { Thread.sleep(2000) } catch (_: InterruptedException) { }
            } finally {
                try { codec?.release() } catch (_: RuntimeException) { }
                track?.release()
            }
        }
    }

    private fun play(codec: MediaCodec, track: AudioTrack) {
        val info = MediaCodec.BufferInfo()
        val silence = ShortArray(OpusPackets.FRAME * 5)
        var time = 0L
        var channels = 1
        var starved = true
        val adpcm = Adpcm.Decoder()
        fun play(size: Int, sample: (Int) -> Short) {
            if (size == 0) return
            val g = gain
            decodedAt = SystemClock.elapsedRealtime()
            write(track, ShortArray(size) { (sample(it) * g).toInt().coerceIn(-32768, 32767).toShort() })
        }
        fun drain() {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (index < 0) continue
                val sound = codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val pcm = ShortArray(sound.remaining() / channels) { sound.get(it * channels) }
                codec.releaseOutputBuffer(index, false)
                play(pcm.size, pcm::get)
            }
        }
        while (running) {
            // Between two messages the track still has some sound left.
            val packet = if (starved) waiting.poll() else waiting.poll(150, TimeUnit.MILLISECONDS)
            if (packet == null) { // silence sets the pace, and shows that this phone could play
                starved = true
                write(track, silence)
                drain()
                continue
            }
            // Messages do not arrive evenly. This much delay hides it.
            if (starved) repeat(CUSHION) { write(track, silence) }
            starved = false
            if (packet.adpcm) {
                adpcm.decode(packet.data)?.let { play(it.size, it::get) }
                continue
            }
            var index = -1
            while (running && index < 0) {
                index = codec.dequeueInputBuffer(WAIT_US)
                if (index < 0) drain()
            }
            if (index < 0) return
            val buffer = codec.getInputBuffer(index)!!
            buffer.clear()
            val size = if (packet.data.size <= buffer.capacity()) packet.data.size else 0 // no packet of ours is that large
            buffer.put(packet.data, 0, size)
            codec.queueInputBuffer(index, 0, size, time, 0)
            time += 20_000
            drain()
        }
    }

    private fun write(track: AudioTrack, pcm: ShortArray) {
        var at = 0
        while (running && at < pcm.size) {
            val n = track.write(pcm, at, pcm.size - at)
            if (n <= 0) error("write $n")
            at += n
            onPlayed()
        }
    }

    private fun decoderFormat() = MediaFormat.createAudioFormat(MIME, OpusPackets.RATE, 1).apply {
        // What the head of an Opus file would say: version 1, one channel, no samples to skip.
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(OpusPackets.RATE).putShort(0).put(0)
        head.flip()
        setByteBuffer("csd-0", head)
        for (name in listOf("csd-1", "csd-2")) setByteBuffer(name, ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
    }

    fun stop() {
        running = false
        thread.interrupt()
    }

    private companion object {
        /** Packets of 20 ms. */
        const val LATE = 75
        /** Times 100 ms. */
        const val CUSHION = 4
    }
}
