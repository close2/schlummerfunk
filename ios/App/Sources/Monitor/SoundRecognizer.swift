import AVFoundation
import SoundAnalysis

/**
 * Names what the microphone hears, with the sound classifier of the system. Nothing leaves the phone.
 * It only names: whether a noise may be ignored is decided for the names of the Android app, which are surer of that.
 */
final class SoundRecognizer: NSObject, SNResultsObserving {
    private let work = DispatchQueue(label: "sounds")
    private let lock = NSLock()
    private var analyzer: SNAudioStreamAnalyzer?
    private var rate = 0
    private var position: AVAudioFramePosition = 0
    private var wanted = false
    private var latest: (kind: SoundKind, at: Int64)?
    private var waiting = 0

    /** Only while there is something to hear: the classifier needs power. */
    var active: Bool {
        get { lock.lock(); defer { lock.unlock() }; return wanted }
        set { lock.lock(); wanted = newValue; lock.unlock() }
    }

    /** Between -1 and 1, on an audio thread. */
    func onSamples(_ samples: UnsafeBufferPointer<Float>, sampleRate: Int) {
        lock.lock()
        let go = wanted && waiting < 20
        if go { waiting += 1 }
        lock.unlock()
        guard go, sampleRate > 0, let format = AVAudioFormat(standardFormatWithSampleRate: Double(sampleRate), channels: 1),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples.count)), let to = buffer.floatChannelData,
              let from = samples.baseAddress else {
            if go { lock.lock(); waiting -= 1; lock.unlock() }
            return
        }
        to[0].update(from: from, count: samples.count)
        buffer.frameLength = AVAudioFrameCount(samples.count)
        work.async { [weak self] in
            guard let s = self else { return }
            s.lock.lock(); s.waiting -= 1; s.lock.unlock()
            if s.analyzer == nil || s.rate != sampleRate { s.create(format, sampleRate) }
            s.analyzer?.analyze(buffer, atAudioFramePosition: s.position)
            s.position += AVAudioFramePosition(buffer.frameLength)
        }
    }

    private func create(_ format: AVAudioFormat, _ sampleRate: Int) {
        rate = sampleRate
        position = 0
        let a = SNAudioStreamAnalyzer(format: format)
        do {
            let request = try SNClassifySoundRequest(classifierIdentifier: .version1)
            request.overlapFactor = 0.75
            try a.add(request, withObserver: self)
            analyzer = a
        } catch {
            Diag.log("sounds cannot be named: \((error as NSError).code)")
            analyzer = nil
        }
    }

    func request(_ request: SNRequest, didProduce result: SNResult) {
        guard let r = result as? SNClassificationResult else { return }
        let scores = r.classifications.prefix(8).map { (identifier: $0.identifier, confidence: $0.confidence) }
        let kind = SoundKind.name(scores: scores)
        lock.lock()
        latest = kind.map { ($0, monotonicMs()) }
        lock.unlock()
    }

    func request(_ request: SNRequest, didFailWithError error: Error) {
        Diag.log("sound classifier: \((error as NSError).code)")
        work.async { [weak self] in self?.analyzer = nil }
    }

    /** What is heard right now, if the classifier is sure enough. */
    func verdict() -> Verdict? {
        lock.lock(); defer { lock.unlock() }
        guard let l = latest, monotonicMs() - l.at < 2000 else { return nil }
        return Verdict(kind: l.kind, other: false)
    }

    func close() {
        active = false
        work.async { [weak self] in self?.analyzer = nil }
    }
}
