import SwiftUI
import UniformTypeIdentifiers
import WebRTC

/** What both roles show about server and relay. */
struct ServerStatus: View {
    var state: UiState
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let connected = state.serverConnected {
                Label(L(connected ? "server_ok" : "server_off"), systemImage: connected ? "cloud" : "cloud.slash").font(.footnote).foregroundColor(connected ? .inkSoft : .warn)
            }
            if state.relayAvailable { Label(L("relay_ok"), systemImage: "arrow.triangle.swap").font(.footnote).foregroundColor(.inkSoft) }
            if state.relayKeyRejected { Problem(L("relay_rejected")) }
            if state.relayMissing { Note(L("relay_missing"), color: .warn) }
            if state.relayPaused { Note(L("relay_paused"), color: .warn) }
        }
    }
}

struct StopButton: View {
    @EnvironmentObject var engine: Engine
    @State private var asking = false
    var body: some View {
        Button(L("stop")) { asking = true }.buttonStyle(BigButtonStyle(color: .cardHigh, text: .bad))
            .alert(L("stop_question"), isPresented: $asking) {
                Button(L("stop"), role: .destructive) { engine.stop() }
                Button(L("cancel"), role: .cancel) {}
            } message: { Text(L(engine.state.role == .baby ? "stop_warning" : "stop_warning_parent")) }
    }
}

struct Interrupted: View {
    @EnvironmentObject var engine: Engine
    var body: some View {
        if engine.state.interrupted {
            Card {
                Problem(L("alarm_watchdog"))
                Note(L("interrupted_text"))
                Button(L("ok")) { engine.confirmInterrupted() }.buttonStyle(QuietButtonStyle())
            }
        }
    }
}

struct BabyScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var pairing: Bool
    @Binding var night: Bool

    var body: some View {
        let s = engine.state
        Page(title: L("status_title_baby")) {
            Interrupted()
            Card {
                if !s.micOk { Problem(L("status_mic_failed")) }
                if s.listeners.allSatisfy({ $0.viewer }) {
                    Label(L(s.alone ? "baby_alone" : "baby_nobody"), systemImage: s.alone ? "paperplane" : "hourglass").foregroundColor(.inkSoft)
                }
                ForEach(s.listeners) { l in
                    HStack {
                        Image(systemName: l.viewer ? "tv" : "ear.fill").foregroundColor(l.viewer ? .inkSoft : .good)
                        Text(l.name)
                        Spacer()
                        Text(([routeText(l.route)] + (l.watching ? [L("watching")] : []) + (l.talking ? [L("speaks")] : [])).joined(separator: " · "))
                            .font(.footnote).foregroundColor(.inkSoft)
                    }
                }
                if let level = s.micLevel {
                    LevelBar(db: level, color: .good)
                    if s.listeners.contains(where: { !$0.viewer }) { Note(L("baby_heard")) }
                }
                if s.cameraOn { Label(L("camera_on"), systemImage: "video.fill").font(.footnote).foregroundColor(.warn) }
                if s.soundOn { Label(L("sounds"), systemImage: "music.note").font(.footnote).foregroundColor(.inkSoft) }
                if s.hot { Problem(L("hot")) }
                ServerStatus(state: s)
            }
            Card {
                Note(L("baby_screen_text"))
                Button(L("dark")) { night = true }.buttonStyle(QuietButtonStyle())
            }
            if s.pairs.filter({ $0.role == .baby && !$0.viewer }).count < Limits.maxPairs {
                Button(L("pair_another")) {
                    engine.createInvite()
                    pairing = true
                }.buttonStyle(QuietButtonStyle())
            }
            AddBrowserButton()
            StopButton()
        }
    }
}

struct ParentScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var pairing: Bool
    @Binding var night: Bool

    var body: some View {
        let s = engine.state
        Page(title: L("status_title_parent")) {
            Interrupted()
            let general = s.problems.filter { $0.source.isEmpty }
            if s.ringing || !general.isEmpty {
                Card {
                    ForEach(general, id: \.self) { Problem(alarmText($0.reason)) }
                    if general.contains(where: { $0.reason == .muted }) { Note(L("louder")) }
                    if s.ringing { Button(L("silence")) { engine.silence() }.buttonStyle(BigButtonStyle(color: .bad, text: .night)) }
                }
            }
            if s.babies.isEmpty { Card { Note(L("status_no_pairs")) } }
            ForEach(s.babies) { b in BabyCard(baby: b, state: s) }
            if let output = s.output { Note(L("output", output), color: .warn) }
            Card { ServerStatus(state: s) }
            HStack {
                Button(L("dark")) { night = true }.buttonStyle(QuietButtonStyle())
                NavigationLink(L("settings")) { SettingsScreen() }.buttonStyle(QuietButtonStyle())
                NavigationLink(L("log")) { LogScreen() }.buttonStyle(QuietButtonStyle())
            }
            if s.pairs.filter({ $0.role == .parent }).count < Limits.maxPairs {
                Button(L("pair_add_baby")) { pairing = true }.buttonStyle(QuietButtonStyle())
            }
            StopButton()
        }
    }
}

/** Everything about one baby phone. */
struct BabyCard: View {
    @EnvironmentObject var engine: Engine
    var baby: BabyState
    var state: UiState
    @State private var more = false
    @State private var talking = false
    @State private var noMicrophone = false
    @State private var ratio: CGFloat = 4.0 / 3
    @State private var editing = false

    private var want: Want { state.pairs.first { $0.id == baby.id }?.want ?? Want() }
    /** Everything but sound needs more than the emergency path. */
    private var full: Bool { baby.health == .ok && baby.route != .backup }
    private var color: Color { baby.stopped ? .warn : baby.health == .ok ? .good : baby.health == .lost ? .bad : .warn }

    var body: some View {
        let problems = state.problems.filter { $0.source == baby.id && $0.reason != .stopped }
        Card {
            HStack(spacing: 12) {
                Button { editing = true } label: { Face(symbol: baby.symbol, photo: baby.photo) }
                VStack(alignment: .leading, spacing: 2) {
                    Text(baby.name).font(.title3.weight(.semibold))
                    Text(baby.stopped ? L("baby_stopped") : healthText(baby.health)).font(.subheadline).foregroundColor(color)
                }
                Spacer()
                if let battery = baby.battery {
                    Label("\(battery) %", systemImage: baby.charging == true ? "battery.100.bolt" : "battery.50").font(.footnote).foregroundColor(.inkSoft)
                }
            }
            if baby.outdated { Problem(L("outdated")) }
            ForEach(problems, id: \.self) { Problem(alarmText($0.reason, baby.fault)) }
            if baby.health == .warning, !baby.stopped, let text = faultText(baby.fault) { Note(text, color: .warn) }
            if baby.health == .ok && !full { Note(L("backup_text"), color: .warn) }
            if baby.health == .warning || baby.health == .lost, baby.secondsSilent > 0 { Note(L("silent_for", baby.secondsSilent), color: .warn) }
            LevelBar(db: baby.level, threshold: baby.talking ? nil : NoiseGate.threshold(state.settings.sensitivity), color: baby.talking ? .moon : baby.noisy ? .warn : .sky)
            quiet
            pause
            if want.video && baby.videoAllowed && baby.route != .backup { video }
            controls
            if more { MoreControls(baby: baby, want: want) }
        }
        .sheet(isPresented: $editing) { if let p = state.pairs.first(where: { $0.id == baby.id }) { ProfileScreen(pair: p) } }
    }

    @ViewBuilder private var quiet: some View {
        if baby.health == .ok {
            HStack {
                if baby.noisy { Text(L("noisy")).foregroundColor(.warn) }
                else if baby.quietSince > 0 {
                    let minutes = max(0, (wallClockMs() - baby.quietSince) / 60_000)
                    Text(minutes < 2 ? L("not_quiet") : L("quiet_for") + " " + L("hours", Int(minutes / 60), Int(minutes % 60)))
                }
                Spacer()
                if baby.lastNoise > 0 { Text(L("last_noise", timeText(baby.lastNoise))).foregroundColor(.inkSoft) }
            }.font(.footnote)
            let named = baby.sounds.filter { $0.kind != SoundKind.unknown.id }.suffix(4)
            if !named.isEmpty {
                Text(L("heard") + ": " + named.reversed().map { h in timeText(h.to) + " " + kindText(h.kind) + (h.filtered ? " " + L("filtered") : "") }.joined(separator: ", "))
                    .font(.footnote).foregroundColor(.inkSoft).fixedSize(horizontal: false, vertical: true)
            }
        }
        if baby.loud { Note(L("baby_loud"), color: .warn) }
        if !baby.gaps.isEmpty { Note(L("baby_gaps", baby.gaps.map { L("gap_" + $0) }.joined(separator: ", ")), color: .warn) }
        if baby.alarmAt > 0 { Note(L("baby_clock", timeText(baby.alarmAt)), color: .warn) }
    }

    @ViewBuilder private var pause: some View {
        if baby.pausedLatest > 0 {
            HStack {
                Note(L("paused", timeText(baby.pausedLatest)), color: .warn)
                Spacer()
                Button(L("pause_end")) { engine.pause(baby.id, false) }.buttonStyle(QuietButtonStyle())
            }
        } else if baby.health == .ok && (state.settings.noiseAlert || state.settings.playback == .alerts) {
            Button(L("pause")) { engine.pause(baby.id, true) }.buttonStyle(QuietButtonStyle())
        }
    }

    @ViewBuilder private var video: some View {
        if baby.videoLimit == 0 { Note(L("video_paused"), color: .warn) } else {
            VideoView(track: engine.videoTrack(baby.id), epoch: baby.videoEpoch, ratio: $ratio)
                .aspectRatio(ratio, contentMode: .fit).frame(maxWidth: .infinity).background(Color.black)
                .overlay {
                    // An old picture must not look like a quiet child.
                    if baby.pictureAge > 0 {
                        Label(L("video_frozen", baby.pictureAge), systemImage: "exclamationmark.triangle.fill").font(.subheadline).foregroundColor(.warn).padding(24)
                            .frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.cardHigh)
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
            if let limit = baby.videoLimit, limit < 500 { Note(L("video_small")) }
        }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text(talking ? L("talking") : L("talk")).font(.subheadline.weight(.semibold)).foregroundColor(talking ? .onMoon : .sky)
                    .padding(.vertical, 10).padding(.horizontal, 14).frame(maxWidth: .infinity)
                    .background(talking ? Color.moon : Color.cardHigh, in: RoundedRectangle(cornerRadius: 12))
                    .gesture(DragGesture(minimumDistance: 0).onChanged { _ in talk(true) }.onEnded { _ in talk(false) })
                    .opacity(full ? 1 : 0.4)
                Button { toggleVideo() } label: { Image(systemName: want.video ? "video.fill" : "video") }.buttonStyle(QuietButtonStyle())
                    .opacity(baby.videoAllowed ? 1 : 0.4)
                Button { more.toggle() } label: { Image(systemName: more ? "chevron.up" : "ellipsis") }.buttonStyle(QuietButtonStyle())
            }
            if noMicrophone {
                Problem(L("bad_mic_parent"))
                Button(L("fix")) { openSettings() }.buttonStyle(QuietButtonStyle())
            }
            if want.video && !baby.videoAllowed { Note(L("video_not_allowed"), color: .warn) }
        }
    }

    private func talk(_ on: Bool) {
        if on == talking { return }
        if !on {
            talking = false
            return engine.talk(baby.id, false)
        }
        if !full { return }
        if !Permissions.microphone {
            // The question of the system would end the touch anyway.
            return Permissions.askMicrophone { ok in noMicrophone = !ok }
        }
        talking = true
        engine.talk(baby.id, true)
    }

    private func toggleVideo() {
        var w = want
        w.video.toggle()
        engine.setWant(baby.id, w)
    }
}

struct MoreControls: View {
    @EnvironmentObject var engine: Engine
    var baby: BabyState
    var want: Want
    @State private var sound = "white"
    @State private var file = ""
    @State private var volume = 40.0
    @State private var minutes = 30
    @State private var picking = false
    @State private var brightness = 30.0
    @State private var lightMinutes = 30

    private func set(_ change: (inout Want) -> Void) {
        var w = want
        change(&w)
        engine.setWant(baby.id, w)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Divider().overlay(Color.line)
            Text(L("video")).font(.headline)
            Toggle(L("front_camera"), isOn: Binding(get: { want.camera == "front" }, set: { on in set { $0.camera = on ? "front" : "back" } })).tint(.moon)
            Toggle(L("torch"), isOn: Binding(get: { want.torch }, set: { on in set { $0.torch = on } })).tint(.moon)
            Toggle(L("boost"), isOn: Binding(get: { want.boost }, set: { on in set { $0.boost = on } })).tint(.moon)
            Toggle(L("motion_alert"), isOn: Binding(get: { want.motion }, set: { on in set { $0.motion = on } })).tint(.moon)
            if want.motion {
                Note(L("motion_hint"))
                Picker(L("motion_level"), selection: Binding(get: { want.motionLevel }, set: { level in set { $0.motionLevel = level } })) {
                    ForEach(1...3, id: \.self) { Text("\($0)").tag($0) }
                }.pickerStyle(.segmented)
            }
            Divider().overlay(Color.line)
            Text(L("sounds")).font(.headline)
            Picker(L("sounds"), selection: $sound) {
                Text(L("sound_white")).tag("white")
                Text(L("sound_pink")).tag("pink")
                Text(L("sound_brown")).tag("brown")
                Text(L("sound_app")).tag("app")
                ForEach(baby.files ?? []) { f in Text(f.name).tag("file:" + f.id) }
            }.pickerStyle(.menu).tint(.sky)
            if sound == "app" { Note(L("sound_app_text")) }
            HStack {
                Text(L("sound_volume")).font(.footnote)
                Slider(value: $volume, in: 5...100, step: 5) { editing in if !editing && baby.soundOn { play(true) } }.tint(.moon)
            }
            Picker(L("sound_minutes", minutes), selection: $minutes) {
                ForEach([15, 30, 60, 120], id: \.self) { Text(L("sound_minutes", $0)).tag($0) }
                Text(L("sound_endless")).tag(0)
            }.pickerStyle(.segmented)
            HStack {
                Button(L(baby.soundOn ? "stop" : "play")) { play(!baby.soundOn) }.buttonStyle(QuietButtonStyle())
                if baby.soundOn && sound == "app" { Button(L("sound_next")) { engine.sound(baby.id, on: true, name: "next", volume: Int(volume), minutes: minutes) }.buttonStyle(QuietButtonStyle()) }
                if sound.hasPrefix("file:") && !baby.soundOn {
                    Button(L("remove")) {
                        engine.deleteFile(baby.id, String(sound.dropFirst(5)))
                        sound = "white"
                    }.buttonStyle(QuietButtonStyle())
                }
            }
            if baby.soundFailed { Problem(L(sound == "app" ? "sound_app_failed" : "sound_failed")) }
            Note(L("sound_hint"))
            if baby.files != nil {
                if let sending = baby.sending, sending >= 0 { Note(L("sound_sending", sending)) } else {
                    Button(L("sound_send")) { picking = true }.buttonStyle(QuietButtonStyle())
                    if baby.sending == -1 { Problem(L("sound_send_failed")) }
                }
            }
            if let light = baby.light { nightLight(light > 0) }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.audio]) { result in
            if case .success(let url) = result { engine.sendFile(baby.id, url) }
        }
    }

    @ViewBuilder private func nightLight(_ on: Bool) -> some View {
        Divider().overlay(Color.line)
        Text(L("light")).font(.headline)
        Switch(L("light_on"), L("light_text"), on: Binding(get: { on }, set: { shine($0) }))
        Text(L("light_brightness") + " \(Int(brightness)) %").font(.footnote)
        Slider(value: $brightness, in: 5...100, step: 5) { editing in if !editing && on { shine(true) } }.tint(.moon)
        Picker(L("light"), selection: $lightMinutes) {
            ForEach([15, 30, 60], id: \.self) { Text(L("sound_minutes", $0)).tag($0) }
            Text(L("sound_endless")).tag(0)
        }.pickerStyle(.segmented)
            .onChange(of: lightMinutes) { _ in if on { shine(true) } }
        if on && baby.lightHidden { Note(L("light_hidden"), color: .warn) }
    }

    private func shine(_ on: Bool) { engine.light(baby.id, percent: on ? Int(brightness) : 0, minutes: on ? lightMinutes : 0) }

    private func play(_ on: Bool) {
        let isFile = sound.hasPrefix("file:")
        engine.sound(baby.id, on: on, name: isFile ? "file" : sound, volume: Int(volume), minutes: minutes, file: isFile ? String(sound.dropFirst(5)) : "")
    }
}

func kindText(_ id: String) -> String {
    switch SoundKind.of(id) ?? .unknown {
    case .smokeAlarm: return L("kind_smoke")
    case let k: return L("kind_" + k.id)
    }
}

/** The picture of the baby phone. */
struct VideoView: UIViewRepresentable {
    var track: RTCVideoTrack?
    /** Changes with the connection, so that SwiftUI asks again. */
    var epoch: Int
    @Binding var ratio: CGFloat

    final class Coordinator: NSObject, RTCVideoViewDelegate {
        var track: RTCVideoTrack?
        var onSize: (CGSize) -> Void = { _ in }
        func videoView(_ videoView: RTCVideoRenderer, didChangeVideoSize size: CGSize) {
            DispatchQueue.main.async { self.onSize(size) }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView()
        view.videoContentMode = .scaleAspectFit
        view.delegate = context.coordinator
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        let c = context.coordinator
        c.onSize = { size in if size.width > 0 && size.height > 0 { ratio = size.width / size.height } }
        if c.track !== track {
            c.track?.remove(view)
            c.track = track
            track?.add(view)
        }
    }

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Coordinator) {
        coordinator.track?.remove(view)
        coordinator.track = nil
    }
}
