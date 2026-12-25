import Foundation
import WebRTC

protocol SessionListener: AnyObject {
    func send(_ session: Session, signal: Signal)
    func onLive(_ session: Session, message: Live)
    func onCtl(_ session: Session, message: Ctl)
    func onControlOpen(_ session: Session)
    func onTracks(_ session: Session, audio: RTCAudioTrack?, video: RTCVideoTrack?)
    func onState(_ session: Session, connected: Bool, failed: Bool)
    func onFile(_ session: Session, message: FileMessage)
    func onFileData(_ session: Session, data: Data)
}

/**
 * One WebRTC connection between a baby phone and a parent phone.
 * All methods and callbacks run in [queue], which must be serial.
 */
final class Session: NSObject, RTCPeerConnectionDelegate, RTCDataChannelDelegate {
    struct Stats {
        var audioPackets: Int64
        var route: Route
        var rttMs: Int?
        var lost: Int64
        var relayUrl: String?
    }

    // kbit/s
    private static let maxVideo = 1000
    private static let minVideo = 100

    private let queue: DispatchQueue
    private let role: Role
    let sid: String
    private let deviceName: String
    private var servers: [IceServer]
    private weak var listener: SessionListener?

    private var pc: RTCPeerConnection!
    private var live: RTCDataChannel?
    private var ctl: RTCDataChannel?
    private var file: RTCDataChannel?
    private var sendingFile = 0
    private let sequence = SignalSequence()
    private var closed = false
    private var audio: RTCRtpTransceiver?
    private var video: RTCRtpTransceiver?
    private var remoteReady = false
    private var waiting: [RTCIceCandidate] = []

    /** Session id of the other phone. */
    var peerSid: String?
    private var offerNumber = 0
    private var lastOffer: String?
    private var answeredOffer = 0
    private var lastAnswer: String?
    private var serversVersion = 0

    private(set) var connected = false
    private(set) var controlOpen = false

    /** Nil if WebRTC cannot create a connection at the moment. */
    init?(queue: DispatchQueue, rtc: Rtc, role: Role, sid: String, deviceName: String, servers: [IceServer], listener: SessionListener) {
        self.queue = queue
        self.role = role
        self.sid = sid
        self.deviceName = deviceName
        self.servers = servers
        self.listener = listener
        super.init()
        let none = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let made = rtc.factory.peerConnection(with: Rtc.configuration(servers), constraints: none, delegate: self)
            ?? rtc.factory.peerConnection(with: Rtc.configuration([]), constraints: none, delegate: self) else { return nil }
        pc = made
        live = channel("live", 0, reliable: false)
        ctl = channel("ctl", 1, reliable: true)
        file = channel("file", 2, reliable: true)
    }

    private func channel(_ label: String, _ id: Int32, reliable: Bool) -> RTCDataChannel? {
        let c = RTCDataChannelConfiguration()
        c.isNegotiated = true
        c.channelId = id
        if !reliable { c.isOrdered = false; c.maxRetransmits = 0 }
        let dc = pc.dataChannel(forLabel: label, configuration: c)
        dc?.delegate = self
        return dc
    }

    /** WebRTC calls back on its own threads. */
    private func post(_ block: @escaping () -> Void) {
        queue.async { [weak self] in if let s = self, !s.closed { block() } }
    }

    private func signal(_ kind: String) -> Signal { Signal.make(kind, sid: sid, to: peerSid) }

    func send(_ signal: Signal) { listener?.send(self, signal: sequence.number(signal)) }
    func send(_ message: Live) { send(live, Wire.encode(message)) }
    func send(_ message: FileMessage) { send(file, Wire.encode(message)) }
    func send(_ message: Ctl) { send(ctl, Wire.encode(message)) }

    private func send(_ channel: RTCDataChannel?, _ text: String) {
        if !closed, let c = channel, c.readyState == .open { c.sendData(RTCDataBuffer(data: Data(text.utf8), isBinary: false)) }
    }

    /** Slowly enough that sound and heartbeat are not held up. The other phone answers when it is complete. */
    func sendFile(_ message: FileMessage, from: URL, progress: @escaping (Int) -> Void = { _ in }) {
        sendingFile += 1
        let token = sendingFile
        guard !closed, let handle = try? FileHandle(forReadingFrom: from) else { return Diag.log("file cannot be sent") }
        send(message)
        var sent: Int64 = 0
        func step() {
            // Checked again after every pause: a closed channel must not be touched.
            guard !closed, token == sendingFile, let channel = file, channel.readyState == .open else { try? handle.close(); return }
            if channel.bufferedAmount > 128 * 1024 { return queue.asyncAfter(deadline: .now() + 0.02) { step() } }
            guard let data = try? handle.read(upToCount: 16_000), !data.isEmpty else { try? handle.close(); return }
            channel.sendData(RTCDataBuffer(data: data, isBinary: true))
            sent += Int64(data.count)
            progress(Int(sent * 100 / max(message.size, 1)))
            queue.async { step() }
        }
        step()
    }

    /**
     * They arrive after the connection to the server, and are renewed later. WebRTC uses them from the next repair on.
     * If the phones are not connected by then, they probably need them, for example the relay.
     */
    func setServers(_ new: [IceServer]) {
        if closed || new == servers || new.isEmpty { return }
        servers = new
        serversVersion += 1
        let version = serversVersion
        if !pc.setConfiguration(Rtc.configuration(new)) { return Diag.log("new ice servers refused") }
        if connected { return }
        queue.asyncAfter(deadline: .now() + (role == .baby ? 2 : 3)) { [weak self] in // in the local network it is faster
            guard let s = self, !s.closed, !s.connected, s.serversVersion == version, s.peerSid != nil else { return }
            if s.role == .baby { s.offer(iceRestart: true) } else { s.askForRepair() }
        }
    }

    func askForRepair() { send(signal(Signal.restart)) }

    // Baby phone

    func startAsBaby(peerSid: String, microphone: RTCAudioTrack) {
        self.peerSid = peerSid
        let both = RTCRtpTransceiverInit()
        both.direction = .sendRecv
        both.streamIds = ["baby"]
        let out = RTCRtpTransceiverInit()
        out.direction = .sendOnly
        out.streamIds = ["baby"]
        audio = pc.addTransceiver(with: microphone, init: both)
        video = pc.addTransceiver(of: .video, init: out)
        offer(iceRestart: false)
    }

    /** Nil switches the picture off for this parent phone. */
    func setVideo(_ track: RTCVideoTrack?) {
        if !closed { video?.sender.track = track }
    }

    func offer(iceRestart: Bool) {
        if closed { return }
        let constraints = RTCMediaConstraints(mandatoryConstraints: iceRestart ? [kRTCMediaConstraintsIceRestart: kRTCMediaConstraintsValueTrue] : nil,
            optionalConstraints: nil)
        offerNumber += 1
        let number = offerNumber
        pc.offer(for: constraints) { [weak self] description, error in
            guard let description = description else { return Diag.log("create offer: \(error?.localizedDescription ?? "")") }
            self?.post {
                guard let s = self, number == s.offerNumber else { return }
                s.pc.setLocalDescription(description) { error in
                    if let error = error { return Diag.log("set offer: \(error.localizedDescription)") }
                    s.post {
                        if number != s.offerNumber { return }
                        s.lastOffer = description.sdp
                        s.repeatOffer()
                    }
                }
            }
        }
    }

    func repeatOffer() {
        guard let sdp = lastOffer else { return }
        var s = signal(Signal.offer)
        s.sdp = sdp
        s.re = offerNumber
        s.name = deviceName
        send(s)
    }

    private func onAnswer(_ signal: Signal) {
        guard signal.re == offerNumber, pc.signalingState == .haveLocalOffer, let sdp = signal.sdp else { return }
        pc.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: sdp)) { [weak self] error in
            if let error = error { return Diag.log("set answer: \(error.localizedDescription)") }
            self?.post {
                self?.becomeReady()
                self?.limitBandwidth()
            }
        }
    }

    /** In kbit/s. The relay lets no more through. Nil: no limit. */
    var videoLimit: Int? {
        didSet { if videoLimit != oldValue && !closed { limitBandwidth() } }
    }

    /** Sound goes first when the network is weak. */
    private func limitBandwidth() {
        if let s = audio?.sender {
            let p = s.parameters
            for e in p.encodings { e.maxBitrateBps = NSNumber(value: 32_000); e.bitratePriority = 4; e.networkPriority = .high }
            s.parameters = p
        }
        if let s = video?.sender {
            let p = s.parameters
            let kbps = min(max(videoLimit ?? Session.maxVideo, Session.minVideo), Session.maxVideo)
            for e in p.encodings {
                e.maxBitrateBps = NSNumber(value: kbps * 1000)
                e.bitratePriority = 0.5
                e.networkPriority = .veryLow
                e.scaleResolutionDownBy = NSNumber(value: kbps < 500 ? 2.0 : 1.0) // a small sharp picture is better than a large blurred one
            }
            s.parameters = p
        }
    }

    func remoteAudio() -> RTCAudioTrack? { audio?.receiver.track as? RTCAudioTrack }

    // Parent phone

    func onOffer(_ signal: Signal) {
        peerSid = signal.sid
        guard let number = signal.re else { return }
        if number == answeredOffer {
            if let sdp = lastAnswer { // the answer was lost
                var s = self.signal(Signal.answer)
                s.sdp = sdp
                s.re = number
                send(s)
            }
            return
        }
        guard number > answeredOffer, let sdp = signal.sdp else { return }
        answeredOffer = number
        lastAnswer = nil
        pc.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: sdp)) { [weak self] error in
            if let error = error { return Diag.log("set offer: \(error.localizedDescription)") }
            self?.post { self?.answer(number) }
        }
    }

    private func answer(_ number: Int) {
        becomeReady()
        if audio == nil {
            let all = pc.transceivers
            audio = all.first { $0.mediaType == .audio }
            video = all.first { $0.mediaType == .video }
            var error: NSError?
            audio?.setDirection(.sendRecv, error: &error)
        }
        pc.answer(for: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { [weak self] description, error in
            guard let description = description else { return Diag.log("create answer: \(error?.localizedDescription ?? "")") }
            self?.post {
                guard let s = self else { return }
                s.pc.setLocalDescription(description) { error in
                    if let error = error { return Diag.log("set answer: \(error.localizedDescription)") }
                    s.post {
                        if number != s.answeredOffer { return }
                        s.lastAnswer = description.sdp
                        var a = s.signal(Signal.answer)
                        a.sdp = description.sdp
                        a.re = number
                        s.send(a)
                        s.listener?.onTracks(s, audio: s.audio?.receiver.track as? RTCAudioTrack, video: s.video?.receiver.track as? RTCVideoTrack)
                    }
                }
            }
        }
    }

    /** The track exists only while the button is held, so the microphone is off otherwise. */
    func setTalk(_ track: RTCAudioTrack?) {
        if !closed { audio?.sender.track = track }
    }

    // Both

    func onSignal(_ signal: Signal) {
        if closed { return }
        switch signal.k {
        case Signal.offer: if role == .parent { onOffer(signal) }
        case Signal.answer: if role == .baby { onAnswer(signal) }
        case Signal.restart: if role == .baby { offer(iceRestart: true) }
        case Signal.candidate:
            guard let sdp = signal.cand else { return }
            let c = RTCIceCandidate(sdp: sdp, sdpMLineIndex: Int32(signal.mline ?? 0), sdpMid: signal.mid ?? "")
            if remoteReady { add(c) } else if waiting.count < 200 { waiting.append(c) }
        default: break
        }
    }

    private func add(_ candidate: RTCIceCandidate) { pc.add(candidate) { _ in } }

    private func becomeReady() {
        remoteReady = true
        waiting.forEach(add)
        waiting.removeAll()
    }

    func stats(_ done: @escaping (Stats) -> Void) {
        if closed { return }
        pc.statistics { [weak self] report in self?.post { done(Session.read(report)) } }
    }

    private static func read(_ report: RTCStatisticsReport) -> Stats {
        let all = report.statistics
        let audio = all.values.first { $0.type == "inbound-rtp" && ($0.values["kind"] as? String) == "audio" }
        func number(_ v: NSObject?) -> Int64 { (v as? NSNumber)?.int64Value ?? 0 }
        let transport = all.values.first { $0.type == "transport" }
        let pair = (transport?.values["selectedCandidatePairId"] as? String).flatMap { all[$0] }
        let local = (pair?.values["localCandidateId"] as? String).flatMap { all[$0] }?.values
        let remote = (pair?.values["remoteCandidateId"] as? String).flatMap { all[$0] }?.values
        let types = [local?["candidateType"] as? String, remote?["candidateType"] as? String]
        let address = (remote?["address"] as? String) ?? (remote?["ip"] as? String)
        let route: Route
        if pair == nil { route = .none }
        else if types.contains("relay") { route = .relay }
        else if types.allSatisfy({ $0 == "host" || $0 == "prflx" }) && isLocal(address) { route = .local }
        else { route = .direct }
        return Stats(audioPackets: number(audio?.values["packetsReceived"]), route: route,
            rttMs: (pair?.values["currentRoundTripTime"] as? NSNumber).map { Int($0.doubleValue * 1000) },
            lost: number(audio?.values["packetsLost"]), relayUrl: local?["url"] as? String)
    }

    static func isLocal(_ ip: String?) -> Bool {
        guard let ip = ip, !ip.isEmpty else { return false }
        var a4 = in_addr()
        if inet_pton(AF_INET, ip, &a4) == 1 {
            let b = withUnsafeBytes(of: &a4) { Array($0) }
            return b[0] == 10 || b[0] == 127 || (b[0] == 172 && (b[1] & 0xf0) == 16) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
        }
        var a6 = in6_addr()
        if inet_pton(AF_INET6, ip, &a6) == 1 {
            let b = withUnsafeBytes(of: &a6) { Array($0) }
            return (b[0] & 0xfe) == 0xfc || (b[0] == 0xfe && (b[1] & 0xc0) == 0x80) || (b[0..<15].allSatisfy { $0 == 0 } && b[15] == 1)
        }
        return false
    }

    func close() {
        if closed { return }
        closed = true
        sendingFile += 1
        for c in [live, ctl, file] { c?.delegate = nil; c?.close() }
        pc.delegate = nil
        pc.close()
    }

    // RTCPeerConnectionDelegate

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        post { [weak self] in
            guard let s = self else { return }
            Diag.log("session \(s.sid.prefix(4)): \(newState.rawValue)")
            s.connected = newState == .connected
            s.listener?.onState(s, connected: s.connected, failed: newState == .failed)
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        post { [weak self] in
            guard let s = self else { return }
            var c = s.signal(Signal.candidate)
            c.cand = candidate.sdp
            c.mid = candidate.sdpMid
            c.mline = Int(candidate.sdpMLineIndex)
            s.send(c)
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    // RTCDataChannelDelegate

    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        let open = dataChannel.readyState == .open
        post { [weak self] in
            guard let s = self, dataChannel === s.ctl else { return }
            s.controlOpen = open
            if open { s.listener?.onControlOpen(s) }
        }
    }

    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        let data = buffer.data
        if data.count > 16_384 { return }
        let binary = buffer.isBinary
        post { [weak self] in
            guard let s = self, let l = s.listener else { return }
            if dataChannel === s.file && binary { return l.onFileData(s, data: data) }
            guard let text = String(data: data, encoding: .utf8) else { return }
            if dataChannel === s.file { if let m = Wire.decode(FileMessage.self, text) { l.onFile(s, message: m) } }
            else if dataChannel === s.live { if let m = Wire.decode(Live.self, text) { l.onLive(s, message: m) } }
            else if let m = Wire.decode(Ctl.self, text) { l.onCtl(s, message: m) }
        }
    }
}
