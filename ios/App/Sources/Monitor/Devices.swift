import AVFoundation
import UIKit

enum Limits {
    static let maxPairs = 4
    /** Every picture is encoded separately. */
    static let maxViewers = 2
    static let maxSound: Int64 = 300_000_000
    static let maxSounds = 30
    static let maxPhoto: Int64 = 300_000
}

struct Power {
    var percent: Int?
    var charging: Bool
    var hot: Bool
}

func readPower() -> Power {
    let device = UIDevice.current
    if !device.isBatteryMonitoringEnabled { device.isBatteryMonitoringEnabled = true }
    let level = device.batteryLevel // negative: unknown, as in the simulator
    let thermal = ProcessInfo.processInfo.thermalState
    return Power(percent: level < 0 ? nil : Int((level * 100).rounded()), charging: device.batteryState == .charging || device.batteryState == .full,
        hot: thermal == .serious || thermal == .critical)
}

/** Where the sound of this phone goes. */
enum Output {
    /** Name of headphones, a car or a speaker. Nil: the phone itself. */
    static func external() -> String? {
        AVAudioSession.sharedInstance().currentRoute.outputs.first { $0.portType != .builtInSpeaker && $0.portType != .builtInReceiver }?.portName
    }

    static var muted: Bool { AVAudioSession.sharedInstance().outputVolume <= 0.001 }
    static var volume: Float { AVAudioSession.sharedInstance().outputVolume }
}

enum Permissions {
    static var microphone: Bool { AVAudioSession.sharedInstance().recordPermission == .granted }
    static var microphoneAsked: Bool { AVAudioSession.sharedInstance().recordPermission != .undetermined }
    static var camera: Bool { AVCaptureDevice.authorizationStatus(for: .video) == .authorized }
    static var cameraAsked: Bool { AVCaptureDevice.authorizationStatus(for: .video) != .notDetermined }

    static func askMicrophone(_ done: @escaping (Bool) -> Void) {
        AVAudioSession.sharedInstance().requestRecordPermission { ok in DispatchQueue.main.async { done(ok) } }
    }

    static func askCamera(_ done: @escaping (Bool) -> Void) {
        AVCaptureDevice.requestAccess(for: .video) { ok in DispatchQueue.main.async { done(ok) } }
    }
}

/**
 * The microphone of the baby phone while no parent phone is connected. It also keeps the app running behind the lock
 * screen: an iPhone lets only apps go on that record or play.
 */
final class OwnMicrophone {
    private let engine = AVAudioEngine()
    private(set) var running = false

    /** [onSamples]: between -1 and 1, on an audio thread. */
    init(onSamples: @escaping (UnsafeBufferPointer<Float>, Int) -> Void) {
        Rtc.configureSession(.baby, recording: true)
        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)
        if format.sampleRate <= 0 || format.channelCount == 0 {
            Diag.log("own microphone: no input")
            return
        }
        input.installTap(onBus: 0, bufferSize: 4096, format: format) { buffer, _ in
            guard let data = buffer.floatChannelData else { return }
            onSamples(UnsafeBufferPointer(start: data[0], count: Int(buffer.frameLength)), Int(format.sampleRate))
        }
        do {
            try engine.start()
            running = true
        } catch { Diag.log("own microphone: \((error as NSError).code)") }
    }

    func stop() {
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        running = false
    }
}

/** Sound as a file in memory, which the system can repeat without a gap. */
func wave(_ samples: [Float], rate: Int) -> Data {
    var d = Data(capacity: 44 + samples.count * 2)
    func u32(_ v: Int) { withUnsafeBytes(of: UInt32(v).littleEndian) { d.append(contentsOf: $0) } }
    func u16(_ v: Int) { withUnsafeBytes(of: UInt16(v).littleEndian) { d.append(contentsOf: $0) } }
    d.append(contentsOf: Array("RIFF".utf8)); u32(36 + samples.count * 2); d.append(contentsOf: Array("WAVEfmt ".utf8))
    u32(16); u16(1); u16(1); u32(rate); u32(rate * 2); u16(2); u16(16)
    d.append(contentsOf: Array("data".utf8)); u32(samples.count * 2)
    var pcm = [Int16](repeating: 0, count: samples.count)
    for i in samples.indices { pcm[i] = Int16(max(-32767, min(32767, samples[i] * 32767))) }
    pcm.withUnsafeBytes { d.append(contentsOf: $0) }
    return d
}
