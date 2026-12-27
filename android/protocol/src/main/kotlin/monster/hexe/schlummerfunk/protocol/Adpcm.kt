package monster.hexe.schlummerfunk.protocol

/**
 * IMA ADPCM with 16 kHz, for phones without an encoder for Opus: some with Android 10 have none. It needs no codec of the system.
 * A packet has the same 20 ms as one of Opus and stands alone: first sample (2 bytes, big endian), index of the step, then 4 bits for each sample.
 */
object Adpcm {
    const val RATE = 16_000
    const val SAMPLES = 320
    const val PACKET = 3 + SAMPLES / 2
    private const val PART = OpusPackets.RATE / RATE

    private val STEPS = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)
    private val CHANGE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    private class State(var value: Int, var index: Int) {
        val step get() = STEPS[index]

        fun apply(code: Int) {
            var d = step shr 3
            if (code and 4 != 0) d += step
            if (code and 2 != 0) d += step shr 1
            if (code and 1 != 0) d += step shr 2
            value = (if (code and 8 != 0) value - d else value + d).coerceIn(-32768, 32767)
            index = (index + CHANGE[code and 7]).coerceIn(0, STEPS.size - 1)
        }
    }

    class Encoder {
        private var index = 0

        /** [frame]: see [FrameCutter]. */
        fun encode(frame: ShortArray): ByteArray = pack(ShortArray(SAMPLES) { i -> (0 until PART).sumOf { frame[i * PART + it].toInt() }.div(PART).toShort() })

        fun pack(samples: ShortArray): ByteArray {
            val s = State(samples[0].toInt(), index)
            val out = ByteArray(PACKET)
            out[0] = (s.value shr 8).toByte()
            out[1] = s.value.toByte()
            out[2] = s.index.toByte()
            for (i in 0 until SAMPLES) {
                var d = samples[i] - s.value
                var code = 0
                if (d < 0) { code = 8; d = -d }
                if (d >= s.step) { code = code or 4; d -= s.step }
                if (d >= s.step shr 1) { code = code or 2; d -= s.step shr 1 }
                if (d >= s.step shr 2) code = code or 1
                s.apply(code)
                out[3 + i / 2] = (out[3 + i / 2].toInt() or if (i % 2 == 0) code shl 4 else code).toByte()
            }
            index = s.index
            return out
        }
    }

    class Decoder {
        private var last = 0

        /** As many samples as [FrameCutter] gives, with 48 kHz. Null: the packet is damaged. */
        fun decode(packet: ByteArray): ShortArray? {
            val samples = unpack(packet) ?: return null
            return ShortArray(SAMPLES * PART) { i ->
                val to = samples[i / PART].toInt()
                val from = if (i < PART) last else samples[i / PART - 1].toInt()
                (from + (to - from) * (i % PART + 1) / PART).toShort()
            }.also { last = samples.last().toInt() }
        }
    }

    fun unpack(packet: ByteArray): ShortArray? {
        if (packet.size != PACKET || packet[2] !in 0 until STEPS.size) return null
        val s = State((packet[0].toInt() shl 8) or (packet[1].toInt() and 0xff), packet[2].toInt())
        return ShortArray(SAMPLES) { i ->
            val two = packet[3 + i / 2].toInt()
            s.apply((if (i % 2 == 0) two shr 4 else two) and 15)
            s.value.toShort()
        }
    }
}
