import AVFoundation

/** Soothing sounds on the baby phone: generated noise, or a file that the parents have sent. */
final class SoundPlayer: NSObject, AVAudioPlayerDelegate {
    enum Source: Equatable {
        case noise(String)
        case file(URL)
    }

    private static let rate = 44_100
    private let onFailed: () -> Void
    private var source: Source?
    private var player: AVAudioPlayer?
    private var until: Int64?
    private var percent = 50
    var on: Bool { source != nil }

    /** When it started or became louder or quieter. */
    private(set) var changedAt: Int64 = 0

    /** Quieter while a parent speaks. */
    var ducked = false {
        didSet {
            if ducked == oldValue { return }
            changedAt = monotonicMs()
            player?.volume = gain
        }
    }

    // An iPhone lets no app change the volume of the phone: this is a share of what is set there.
    private var gain: Float { Float(percent) / 100 * (ducked ? 0.15 : 1) }

    init(onFailed: @escaping () -> Void) { self.onFailed = onFailed }

    func play(_ new: Source, percent: Int, minutes: Int, now: Int64) {
        // Moving the slider must not start the song again.
        let same = new == source
        changedAt = now
        if !same { stop() }
        self.percent = min(max(percent, 1), 100)
        until = minutes > 0 ? now + Int64(minutes) * 60_000 : nil
        if same {
            player?.volume = gain
            return
        }
        source = new
        do {
            let p: AVAudioPlayer
            switch new {
            case .noise(let name): p = try AVAudioPlayer(data: wave(SoundPlayer.noise(name), rate: SoundPlayer.rate))
            case .file(let url): p = try AVAudioPlayer(contentsOf: url)
            }
            p.numberOfLoops = -1
            p.volume = gain
            p.delegate = self
            player = p
            if !p.play() { failed("does not start") }
        } catch { failed("\((error as NSError).code)") }
    }

    private func failed(_ why: String) {
        Diag.log("sound failed: \(why)")
        stop()
        onFailed()
    }

    /** After a phone call or the like. */
    func resume() { if on, player?.isPlaying == false { player?.play() } }

    /** Returns true if the timer has just switched the sound off. */
    func tick(_ now: Int64) -> Bool {
        guard on, let end = until, now >= end else { return false }
        stop()
        return true
    }

    func stop() {
        source = nil
        player?.stop()
        player = nil
        until = nil
    }

    func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?) {
        DispatchQueue.main.async { [weak self] in if self?.player === player { self?.failed("decode") } }
    }

    /** Ten seconds, with the end faded into the beginning so that the loop is not audible. */
    private static func noise(_ name: String) -> [Float] {
        let fade = rate / 2
        let n = rate * 10
        var raw = [Float](repeating: 0, count: n + fade)
        var b0: Float = 0, b1: Float = 0, b2: Float = 0, brown: Float = 0
        var random = SystemRandomNumberGenerator()
        for i in raw.indices {
            let w = Float.random(in: -1...1, using: &random)
            switch name {
            case "pink":
                b0 = 0.99765 * b0 + w * 0.0990460; b1 = 0.96300 * b1 + w * 0.2965164; b2 = 0.57000 * b2 + w * 1.0526913
                raw[i] = b0 + b1 + b2 + w * 0.1848
            case "brown":
                brown = (brown + 0.02 * w) / 1.02
                raw[i] = brown
            default: raw[i] = w
            }
        }
        for i in 0..<fade {
            let a = Float(i) / Float(fade)
            raw[i] = raw[i] * a.squareRoot() + raw[n + i] * (1 - a).squareRoot()
        }
        var peak: Float = 0.001
        for i in 0..<n { peak = max(peak, abs(raw[i])) }
        return (0..<n).map { raw[$0] / peak * 0.8 }
    }
}

/**
 * The alarm of the parent phone. It also plays silence all the time: an iPhone lets only apps go on behind the lock
 * screen that play or record, and without the baby phone there would be nothing else to play.
 */
final class AlarmPlayer {
    enum Tone { case none, chime, alarm }

    private static let rate = 22_050
    private(set) var tone = Tone.none
    private var player: AVAudioPlayer?
    private var silence: AVAudioPlayer?
    private var forced = false

    /** Keeps the app running. */
    func keepAlive() {
        if silence?.isPlaying == true { return }
        Rtc.configureSession(.parent, recording: false)
        silence = try? AVAudioPlayer(data: wave([Float](repeating: 0, count: AlarmPlayer.rate * 2), rate: AlarmPlayer.rate))
        silence?.numberOfLoops = -1
        if silence?.play() != true { Diag.log("silence does not play") }
    }

    func play(_ new: Tone, settings: Settings, gradually: Bool) {
        if new == tone { return resume() }
        tone = new
        player?.stop()
        player = nil
        speaker(new == .alarm && settings.forceSpeaker)
        if new == .none { return }
        guard let p = try? AVAudioPlayer(data: wave(new == .alarm ? AlarmPlayer.alarm : AlarmPlayer.chime, rate: AlarmPlayer.rate)) else { return Diag.log("alarm cannot be played") }
        p.numberOfLoops = -1
        let loud = Float(min(max(settings.alarmVolume, 10), 100)) / 100
        if new == .alarm && gradually {
            // Rising, so that nobody is frightened awake.
            p.volume = loud * 0.15
            p.play()
            p.setVolume(loud, fadeDuration: 30)
        } else {
            p.volume = new == .alarm ? loud : loud * 0.6
            p.play()
        }
        player = p
    }

    /** After a phone call or the like. */
    func resume() {
        if silence?.isPlaying == false { silence?.play() }
        if tone != .none, player?.isPlaying == false { player?.play() }
    }

    /** Headphones that lie on the table wake nobody. */
    private func speaker(_ on: Bool) {
        let session = AVAudioSession.sharedInstance()
        if on && Output.external() != nil {
            do {
                try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
                try session.overrideOutputAudioPort(.speaker)
                forced = true
            } catch { Diag.log("alarm stays on the other device: \((error as NSError).code)") }
        } else if !on && forced {
            forced = false
            try? session.overrideOutputAudioPort(.none)
            Rtc.configureSession(.parent, recording: false)
        }
    }

    func stop() {
        play(.none, settings: Settings(), gradually: false)
        silence?.stop()
        silence = nil
    }

    private static func bell(_ into: inout [Float], at: Double, hz: Double, seconds: Double, loud: Float) {
        let start = Int(at * Double(rate))
        let n = Int(seconds * Double(rate))
        for i in 0..<n where start + i < into.count {
            let t = Double(i) / Double(rate)
            let attack = min(1, t / 0.008)
            let envelope = attack * exp(-t * 5 / seconds)
            let v = sin(2 * .pi * hz * t) + 0.35 * sin(2 * .pi * hz * 2 * t) + 0.15 * sin(2 * .pi * hz * 3 * t)
            into[start + i] += Float(v * envelope / 1.5) * loud
        }
    }

    /** Three rising bell notes, every two seconds. */
    private static let alarm: [Float] = {
        var s = [Float](repeating: 0, count: rate * 2)
        bell(&s, at: 0, hz: 659, seconds: 0.5, loud: 0.9)
        bell(&s, at: 0.28, hz: 831, seconds: 0.5, loud: 0.9)
        bell(&s, at: 0.56, hz: 988, seconds: 0.9, loud: 0.9)
        return s
    }()

    /** Two soft notes, every six seconds. */
    private static let chime: [Float] = {
        var s = [Float](repeating: 0, count: rate * 6)
        bell(&s, at: 0, hz: 784, seconds: 0.9, loud: 0.6)
        bell(&s, at: 0.4, hz: 659, seconds: 1.4, loud: 0.6)
        return s
    }()

    /** For the messages of the system, which need a file. */
    static func chimeFile() -> Data { wave(Array(chime.prefix(rate * 2)), rate: rate) }
}
