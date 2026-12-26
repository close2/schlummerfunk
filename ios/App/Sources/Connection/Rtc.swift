import AVFoundation
import WebRTC

/** Hands the sound that passes through WebRTC to the app: what the microphone hears, or what is played. */
final class AudioTap: NSObject, RTCAudioCustomProcessingDelegate {
    private let handler: (UnsafeBufferPointer<Float>, Int) -> Void
    private var rate = 48_000
    private var scaled = [Float](repeating: 0, count: 480)

    /** Samples between -1 and 1 of the first channel, and their rate. Called on an audio thread. */
    init(_ handler: @escaping (UnsafeBufferPointer<Float>, Int) -> Void) { self.handler = handler }

    func audioProcessingInitialize(sampleRate sampleRateHz: Int, channels: Int) { rate = sampleRateHz }

    func audioProcessingProcess(audioBuffer: RTCAudioBuffer) {
        let n = audioBuffer.frames
        if n == 0 || audioBuffer.channels == 0 { return }
        if scaled.count != n { scaled = [Float](repeating: 0, count: n) }
        let raw = audioBuffer.rawBuffer(forChannel: 0) // in the range of 16 bit
        for i in 0..<n { scaled[i] = raw[i] / 32768 }
        scaled.withUnsafeBufferPointer { handler($0, rate) }
    }

    func audioProcessingRelease() {}
}

/** The WebRTC engine with audio settings that suit a baby monitor instead of a phone call. */
final class Rtc: NSObject, RTCAudioDeviceModuleDelegate {
    let factory: RTCPeerConnectionFactory
    private let role: Role
    private let captured: AudioTap
    private let played: AudioTap
    private let processing: RTCDefaultAudioProcessingModule
    /** The parent holds the talk button. */
    private var talking = false

    init(role: Role, onPlayed: @escaping (UnsafeBufferPointer<Float>, Int) -> Void, onSamples: @escaping (UnsafeBufferPointer<Float>, Int) -> Void) {
        self.role = role
        captured = AudioTap(onSamples)
        played = AudioTap(onPlayed)
        processing = RTCDefaultAudioProcessingModule(config: nil, capturePostProcessingDelegate: captured, renderPreProcessingDelegate: played)
        // The baby phone without the system's processing for phone calls: it removes exactly the quiet sounds we want to hear.
        // Holding the talk button is the parent's only use of the microphone; there it is right.
        factory = RTCPeerConnectionFactory(audioDeviceModuleType: .audioEngine, bypassVoiceProcessing: role == .baby,
            encoderFactory: RTCDefaultVideoEncoderFactory(), decoderFactory: RTCDefaultVideoDecoderFactory(), audioProcessingModule: processing)
        super.init()
        factory.audioDeviceModule.observer = self
        Rtc.configureSession(role, recording: role == .baby)
    }

    /** Opens or closes the microphone of the parent phone. While it is closed, WebRTC sends silence. */
    func setMicrophone(_ on: Bool) {
        talking = on
        Rtc.configureSession(role, recording: on || role == .baby)
        let result = on ? factory.audioDeviceModule.initAndStartRecording() : factory.audioDeviceModule.stopRecording()
        if result != 0 { Diag.log("microphone \(on ? "on" : "off"): \(result)") }
    }

    func dispose() {
        factory.audioDeviceModule.observer = nil
        processing.capturePostProcessingDelegate = nil
        processing.renderPreProcessingDelegate = nil
    }

    /**
     * Baby phone: loudspeaker and microphone, without processing. Parent phone: only playing, which also works with the
     * silent switch on and needs no permission; the microphone joins while somebody talks.
     */
    static func configureSession(_ role: Role, recording: Bool) {
        let session = AVAudioSession.sharedInstance()
        do {
            if role == .baby {
                if session.category != .playAndRecord || session.mode != .default { try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker]) }
            } else if recording {
                if session.category != .playAndRecord { try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker, .allowBluetooth, .allowBluetoothA2DP]) }
            } else if session.category != .playback {
                try session.setCategory(.playback, mode: .default, options: [])
            }
            try session.setActive(true)
        } catch { Diag.log("audio session: \((error as NSError).code)") }
    }

    /** No processing: no noise suppression that swallows breathing, no automatic gain that pumps up silence. */
    static func babyAudioConstraints() -> RTCMediaConstraints {
        var all: [String: String] = [:]
        for k in ["googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter"] { all[k] = "false" }
        return RTCMediaConstraints(mandatoryConstraints: all, optionalConstraints: nil)
    }

    /** For tests: no direct connection, as between two difficult networks. */
    static var onlyRelay = false

    /** The list comes from the server. One bad address would make WebRTC refuse the whole connection. */
    private static func usable(_ servers: [IceServer]) -> [IceServer] {
        let pattern = "^(stun|stuns|turn|turns):[A-Za-z0-9._:\\[\\]-]{1,255}(\\?transport=(udp|tcp))?$"
        return servers.prefix(8).map { s in
            var copy = s
            copy.urls = s.urls.prefix(8).filter { $0.range(of: pattern, options: .regularExpression) != nil }
            return copy
        }.filter { s in
            !s.urls.isEmpty && (!s.urls.contains { $0.hasPrefix("turn") } || !(s.username ?? "").isEmpty && !(s.credential ?? "").isEmpty)
        }
    }

    static func configuration(_ servers: [IceServer]) -> RTCConfiguration {
        let c = RTCConfiguration()
        c.iceServers = usable(servers).map { RTCIceServer(urlStrings: $0.urls, username: $0.username ?? "", credential: $0.credential ?? "") }
        c.sdpSemantics = .unifiedPlan
        if onlyRelay { c.iceTransportPolicy = .relay }
        c.bundlePolicy = .maxBundle
        c.rtcpMuxPolicy = .require
        c.tcpCandidatePolicy = .disabled
        // Keeps looking for better paths, for example when a phone returns to the Wi-Fi.
        c.continualGatheringPolicy = .gatherContinually
        c.iceBackupCandidatePairPingInterval = 5000
        return c
    }

    // RTCAudioDeviceModuleDelegate. The app decides about the audio session, WebRTC only reports what it needs.

    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, didReceiveSpeechActivityEvent speechActivityEvent: RTCSpeechActivityEvent) {}
    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, didCreateEngine engine: AVAudioEngine) -> Int { 0 }

    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, willEnableEngine engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool,
                           isVoiceProcessingEnabled: Bool) -> Int {
        Rtc.configureSession(role, recording: isRecordingEnabled)
        return 0
    }

    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, willStartEngine engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool) -> Int { 0 }
    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, didStopEngine engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool) -> Int { 0 }

    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, didDisableEngine engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool) -> Int {
        if role == .parent && !isRecordingEnabled { Rtc.configureSession(role, recording: false) }
        return 0
    }

    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, willReleaseEngine engine: AVAudioEngine) -> Int { 0 }
    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, engine: AVAudioEngine, configureInputFromSource source: AVAudioNode?,
                           toDestination destination: AVAudioNode, format: AVAudioFormat, context: [AnyHashable: Any]) -> Int { 0 }
    func audioDeviceModule(_ audioDeviceModule: RTCAudioDeviceModule, engine: AVAudioEngine, configureOutputFromSource source: AVAudioNode,
                           toDestination destination: AVAudioNode?, format: AVAudioFormat, context: [AnyHashable: Any]) -> Int { 0 }
    func audioDeviceModuleDidUpdateDevices(_ audioDeviceModule: RTCAudioDeviceModule) {}
}
