import Foundation

/**
 * IMA ADPCM with 16 kHz, for phones without an encoder for Opus: some with Android 10 have none. It needs no codec of the system.
 * A packet has the same 20 ms as one of Opus and stands alone: first sample (2 bytes, big endian), index of the step, then 4 bits for each sample.
 */
enum Adpcm {
    static let samples = 320
    static let packet = 3 + samples / 2
    private static let part = OpusPackets.frame / samples

    private static let steps: [Int] = [
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767]
    private static let change = [-1, -1, -1, -1, 2, 4, 6, 8]

    private struct State {
        var value: Int
        var index: Int
        var step: Int { Adpcm.steps[index] }

        mutating func apply(_ code: Int) {
            var d = step >> 3
            if code & 4 != 0 { d += step }
            if code & 2 != 0 { d += step >> 1 }
            if code & 1 != 0 { d += step >> 2 }
            value = min(max(code & 8 != 0 ? value - d : value + d, -32768), 32767)
            index = min(max(index + Adpcm.change[code & 7], 0), Adpcm.steps.count - 1)
        }
    }

    final class Encoder {
        private var index = 0

        init() {}

        /** `frame`: see `FrameCutter`. */
        func encode(_ frame: [Float]) -> Data {
            pack((0..<Adpcm.samples).map { i in
                var sum: Float = 0
                for j in 0..<Adpcm.part { sum += frame[i * Adpcm.part + j] }
                return Int16(min(max(sum / Float(Adpcm.part), -1), 1) * 32767)
            })
        }

        func pack(_ samples: [Int16]) -> Data {
            var s = State(value: Int(samples[0]), index: index)
            var out = [UInt8](repeating: 0, count: Adpcm.packet)
            out[0] = UInt8((s.value >> 8) & 0xff)
            out[1] = UInt8(s.value & 0xff)
            out[2] = UInt8(s.index)
            for i in 0..<Adpcm.samples {
                var d = Int(samples[i]) - s.value
                var code = 0
                if d < 0 { code = 8; d = -d }
                if d >= s.step { code |= 4; d -= s.step }
                if d >= s.step >> 1 { code |= 2; d -= s.step >> 1 }
                if d >= s.step >> 2 { code |= 1 }
                s.apply(code)
                out[3 + i / 2] |= UInt8(i % 2 == 0 ? code << 4 : code)
            }
            index = s.index
            return Data(out)
        }
    }

    final class Decoder {
        private var last: Float = 0

        init() {}

        /** As many samples as `FrameCutter` gives, with 48 kHz. Nil: the packet is damaged. */
        func decode(_ packet: Data) -> [Float]? {
            guard let samples = Adpcm.unpack(packet) else { return nil }
            var out: [Float] = []
            out.reserveCapacity(OpusPackets.frame)
            for sample in samples {
                let to = Float(sample) / 32768
                for j in 1...Adpcm.part { out.append(last + (to - last) * Float(j) / Float(Adpcm.part)) }
                last = to
            }
            return out
        }
    }

    static func unpack(_ data: Data) -> [Int16]? {
        let bytes = [UInt8](data)
        if bytes.count != packet || Int(bytes[2]) >= steps.count { return nil }
        var s = State(value: Int(Int16(bitPattern: UInt16(bytes[0]) << 8 | UInt16(bytes[1]))), index: Int(bytes[2]))
        return (0..<samples).map { i in
            let two = Int(bytes[3 + i / 2])
            s.apply((i % 2 == 0 ? two >> 4 : two) & 15)
            return Int16(s.value)
        }
    }
}
