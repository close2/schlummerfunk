import AVFoundation

/** Baby phone: turns what the microphone hears into Opus for the emergency path. */
final class BackupEncoder {
    private let lock = NSLock()
    private let queue = DispatchQueue(label: "backup-encoder", qos: .userInitiated)
    private var active = false
    private var packets: [Data] = []
    private var waiting = 0
    private var ownAt: Int64 = 0
    private var own: FrameCutter?
    private var shared: FrameCutter?
    // On the queue only.
    private var codec: OpusEncoder?
    private var failedAt: Int64 = 0

    func start() {
        lock.lock(); defer { lock.unlock() }
        if active { return }
        active = true
        packets = []
        ownAt = 0
        own = FrameCutter { [weak self] in self?.add($0) }
        shared = FrameCutter { [weak self] in self?.add($0) }
        queue.async { self.codec = nil }
    }

    func stop() {
        lock.lock(); defer { lock.unlock() }
        active = false
        packets = []
    }

    /** On an audio thread. [ownMicrophone]: not from WebRTC. For a moment both can run, and mixed up they would be noise. */
    func onSamples(_ samples: UnsafeBufferPointer<Float>, sampleRate: Int, ownMicrophone: Bool) {
        lock.lock(); defer { lock.unlock() }
        if !active { return }
        let now = monotonicMs()
        if ownMicrophone {
            ownAt = now
            own?.onSamples(samples, sampleRate: sampleRate)
        } else if ownAt == 0 || now - ownAt > 500 { shared?.onSamples(samples, sampleRate: sampleRate) }
    }

    /** While the lock is held. */
    private func add(_ frame: [Float]) {
        if waiting >= OpusPackets.maxPackets { return }
        waiting += 1
        queue.async { self.encode(frame) }
    }

    private func encode(_ frame: [Float]) {
        if codec == nil && (failedAt == 0 || monotonicMs() - failedAt > 2_000) { codec = OpusEncoder() }
        let new = codec?.encode(frame)
        if new == nil && (codec != nil || failedAt == 0) {
            Diag.log("backup encoder failed")
            codec = nil
            failedAt = monotonicMs()
        }
        lock.lock(); defer { lock.unlock() }
        waiting -= 1
        if !active { return }
        packets += new ?? []
        if packets.count > OpusPackets.maxPackets { packets.removeFirst(packets.count - OpusPackets.maxPackets) }
    }

    /** Everything since the last call, see OpusPackets. Nil: the microphone or the encoder delivers nothing. */
    func take() -> Data? {
        lock.lock(); defer { lock.unlock() }
        defer { packets = [] }
        return OpusPackets.join(packets)
    }
}

/** Parent phone: plays the sound of the emergency path. On the main queue. */
final class BackupPlayer {
    /** So much is played late, because messages do not arrive evenly. */
    private static let cushionMs = 400
    private static let longestMs = 3_000

    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private let format = AVAudioFormat(standardFormatWithSampleRate: Double(OpusPackets.rate), channels: 1)
    private let decoder = OpusDecoder()
    private let onPlayed: () -> Void
    private var waitingMs = 0
    private var epoch = 0
    /** 1: as it is. */
    var gain: Float = 0
    /** When sound was last unpacked and handed to the running audio system. Before that it does not count as heard. */
    private(set) var decodedAt: Int64 = 0

    /** [onPlayed]: this phone really plays. On any thread. */
    init(onPlayed: @escaping () -> Void) {
        self.onPlayed = onPlayed
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        if decoder == nil { Diag.log("backup player: no decoder") }
    }

    /** The engine stops by itself, for example when headphones are connected. */
    private func ready() -> Bool {
        if engine.isRunning && node.isPlaying { return true }
        restart()
        do {
            try engine.start()
            node.play()
        } catch { Diag.log("backup player: \((error as NSError).code)") }
        return engine.isRunning
    }

    /** What waits is lost. The next message starts it again. */
    func restart() {
        epoch += 1
        waitingMs = 0
        node.stop()
        engine.stop()
    }

    func add(_ packets: [Data]) {
        if packets.isEmpty || !ready() { return }
        if waitingMs > BackupPlayer.longestMs { return } // too far behind: rather a gap than old sound
        var samples: [Float] = []
        for p in packets { samples += decoder?.decode(p) ?? [] }
        if samples.isEmpty { return }
        if waitingMs == 0 { schedule([Float](repeating: 0, count: OpusPackets.rate / 1000 * BackupPlayer.cushionMs)) }
        for i in samples.indices { samples[i] = min(max(samples[i] * gain, -1), 1) }
        let part = OpusPackets.rate / 5
        for at in stride(from: 0, to: samples.count, by: part) { schedule(Array(samples[at..<min(at + part, samples.count)])) }
        decodedAt = monotonicMs()
    }

    private func schedule(_ samples: [Float]) {
        guard let f = format, let buffer = AVAudioPCMBuffer(pcmFormat: f, frameCapacity: AVAudioFrameCount(samples.count)), let to = buffer.floatChannelData else { return }
        for i in samples.indices { to[0][i] = samples[i] }
        buffer.frameLength = AVAudioFrameCount(samples.count)
        let ms = samples.count * 1000 / OpusPackets.rate
        let mine = epoch
        waitingMs += ms
        node.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            DispatchQueue.main.async {
                guard let s = self, s.epoch == mine else { return } // else: thrown away
                s.waitingMs -= ms
                s.onPlayed()
            }
        }
    }

    /** Twice per second. Without anything to play, its silence proves nothing. */
    func tick() { if waitingMs == 0 { onPlayed() } }

    func stop() { restart() }
}
