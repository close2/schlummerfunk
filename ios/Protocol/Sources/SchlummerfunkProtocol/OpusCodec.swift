#if canImport(AVFoundation)
import AVFoundation

/** Opus as `OpusPackets` describes it, with the codec of the system. Not thread safe. */
private func opusFormat() -> AVAudioFormat? {
    var d = AudioStreamBasicDescription(mSampleRate: Double(OpusPackets.rate), mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
        mFramesPerPacket: UInt32(OpusPackets.frame), mBytesPerFrame: 0, mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0)
    return AVAudioFormat(streamDescription: &d)
}

private func pcmFormat() -> AVAudioFormat? { AVAudioFormat(standardFormatWithSampleRate: Double(OpusPackets.rate), channels: 1) }

/** Hands over one buffer, and says afterwards that there is nothing more for now. */
private func once(_ buffer: AVAudioBuffer) -> AVAudioConverterInputBlock {
    var given = false
    return { _, status in
        status.pointee = given ? .noDataNow : .haveData
        defer { given = true }
        return given ? nil : buffer
    }
}

final class OpusEncoder {
    private let from: AVAudioFormat
    private let to: AVAudioFormat
    private let converter: AVAudioConverter

    init?() {
        guard let from = pcmFormat(), let to = opusFormat(), let c = AVAudioConverter(from: from, to: to) else { return nil }
        c.bitRate = OpusPackets.bitrate
        self.from = from
        self.to = to
        converter = c
    }

    /** `frame`: `OpusPackets.frame` samples between -1 and 1. The first ones may give nothing yet. Nil: the codec has failed. */
    func encode(_ frame: [Float]) -> [Data]? {
        guard let input = AVAudioPCMBuffer(pcmFormat: from, frameCapacity: AVAudioFrameCount(frame.count)), let samples = input.floatChannelData else { return nil }
        for i in frame.indices { samples[0][i] = frame[i] }
        input.frameLength = AVAudioFrameCount(frame.count)
        let output = AVAudioCompressedBuffer(format: to, packetCapacity: 4, maximumPacketSize: max(converter.maximumOutputPacketSize, 1500))
        var error: NSError?
        if converter.convert(to: output, error: &error, withInputFrom: once(input)) == .error { return nil }
        guard output.packetCount > 0, let descriptions = output.packetDescriptions else { return [] }
        return (0..<Int(output.packetCount)).map { i in
            Data(bytes: output.data.advanced(by: Int(descriptions[i].mStartOffset)), count: Int(descriptions[i].mDataByteSize))
        }
    }
}

final class OpusDecoder {
    private let from: AVAudioFormat
    private let to: AVAudioFormat
    private let converter: AVAudioConverter

    init?() {
        guard let from = opusFormat(), let to = pcmFormat(), let c = AVAudioConverter(from: from, to: to) else { return nil }
        self.from = from
        self.to = to
        converter = c
    }

    /** Samples between -1 and 1. Nil: the packet is damaged. */
    func decode(_ packet: Data) -> [Float]? {
        if packet.isEmpty || packet.count > 4000 { return nil }
        let input = AVAudioCompressedBuffer(format: from, packetCapacity: 1, maximumPacketSize: packet.count)
        packet.withUnsafeBytes { raw in if let base = raw.baseAddress { input.data.copyMemory(from: base, byteCount: packet.count) } }
        input.byteLength = UInt32(packet.count)
        input.packetCount = 1
        input.packetDescriptions?.pointee = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count))
        guard let output = AVAudioPCMBuffer(pcmFormat: to, frameCapacity: AVAudioFrameCount(OpusPackets.frame * 6)) else { return nil }
        var error: NSError?
        if converter.convert(to: output, error: &error, withInputFrom: once(input)) == .error { return nil }
        guard let samples = output.floatChannelData else { return nil }
        return Array(UnsafeBufferPointer(start: samples[0], count: Int(output.frameLength)))
    }
}
#endif
