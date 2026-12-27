import SwiftUI
import UIKit

struct SettingsScreen: View {
    @EnvironmentObject var engine: Engine
    @State private var s = Settings()
    @State private var loaded = false
    @State private var profile = false
    @State private var report: URL?

    private var serverOk: Bool { s.server.isEmpty || isServerUrl(s.server) }
    private var keyOk: Bool { s.relayKey.isEmpty || s.relayKey.trimmingCharacters(in: .whitespacesAndNewlines).count >= 16 }

    var body: some View {
        let state = engine.state
        Page(title: L("settings")) {
            Card {
                Text(L("device_name")).font(.headline)
                TextField(L("device_name"), text: $s.deviceName).textFieldStyle(.roundedBorder)
            }
            if state.role == .parent { parent }
            if state.role == .baby {
                Card {
                    Switch(L("allow_video"), L("allow_video_text"), on: $s.allowVideo)
                    Button(L("baby_profile")) { profile = true }.buttonStyle(QuietButtonStyle())
                }
            }
            Card {
                Switch(L("night_screen"), L("night_screen_text_ios"), on: $s.nightScreen)
                if state.role == .parent && s.nightScreen { Switch(L("brighten"), L("brighten_text"), on: $s.brighten) }
                Switch(L("watchdog"), L("watchdog_text"), on: $s.watchdog)
            }
            SmartHomeSection(s: $s)
            Card {
                Text(L("network")).font(.headline)
                Text(L("server")).font(.subheadline)
                TextField(DEFAULT_SERVER, text: $s.server).textFieldStyle(.roundedBorder).textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                if !serverOk { Problem(L("server_invalid")) }
                Note(L("server_text"))
                Text(L("relay_key")).font(.subheadline)
                SecureField(L("relay_key"), text: $s.relayKey).textFieldStyle(.roundedBorder)
                if !keyOk { Problem(L("relay_key_invalid")) }
                Note(L("relay_key_text"))
                ServerStatus(state: state)
            }
            Card {
                Button(L("report")) { report = Diag.report() }.buttonStyle(QuietButtonStyle())
                Note(L("report_text"))
                Note("schlummerfunk " + (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""))
            }
        }
        .onAppear {
            if !loaded {
                s = state.settings
                loaded = true
            }
        }
        .onChange(of: s) { new in
            var new = new
            new.home = engine.state.settings.home // has its own way to be saved
            if loaded && serverOk && keyOk && new != engine.state.settings { engine.save(new) }
        }
        .onChange(of: s.allowVideo) { on in
            // Without the question the camera would stay off, although it is switched on here.
            if loaded && on && state.role == .baby && !Permissions.cameraAsked { Permissions.askCamera { _ in engine.save(engine.state.settings) } }
        }
        .sheet(isPresented: $profile, onDismiss: { s.babyName = engine.state.settings.babyName; s.babySymbol = engine.state.settings.babySymbol; s.babyPhoto = engine.state.settings.babyPhoto }) {
            ProfileScreen(pair: nil)
        }
        .sheet(isPresented: Binding(get: { report != nil }, set: { if !$0 { report = nil } })) { if let r = report { ShareSheet(items: [r]) } }
    }

    @ViewBuilder private var parent: some View {
        Card {
            Text(L("playback")).font(.headline)
            Picker(L("playback"), selection: $s.playback) {
                Text(L("playback_continuous")).tag(Playback.continuous)
                Text(L("playback_noise")).tag(Playback.noise)
                Text(L("playback_alerts")).tag(Playback.alerts)
            }.pickerStyle(.segmented)
            Text(L("sensitivity")).font(.subheadline)
            Slider(value: Binding(get: { Double(s.sensitivity) }, set: { s.sensitivity = Int($0) }), in: 0...100, step: 5).tint(.moon)
            Text(L("gain", s.gainPercent)).font(.subheadline)
            Slider(value: Binding(get: { Double(s.gainPercent) }, set: { s.gainPercent = Int($0) }), in: 50...800, step: 50).tint(.moon)
            Switch(L("filter"), L("filter_text"), on: $s.filterOthers)
            Switch(L("noise_alert"), on: $s.noiseAlert)
            Switch(L("quiet_later"), L("quiet_later_text"), on: $s.quietLater)
        }
        Card {
            Text(L("set_alarms")).font(.headline)
            Text(L("warn_after", s.warnSeconds)).font(.subheadline)
            Slider(value: Binding(get: { Double(s.warnSeconds) }, set: { s.warnSeconds = Int($0); s.alarmSeconds = max(s.alarmSeconds, s.warnSeconds) }), in: 5...60, step: 5).tint(.moon)
            Text(L("alarm_after", s.alarmSeconds)).font(.subheadline)
            Slider(value: Binding(get: { Double(s.alarmSeconds) }, set: { s.alarmSeconds = max(Int($0), s.warnSeconds) }), in: 15...300, step: 5).tint(.moon)
            Switch(L("force_speaker"), L("force_speaker_text_ios"), on: $s.forceSpeaker)
            Text(L("alarm_volume", s.alarmVolume)).font(.subheadline)
            Slider(value: Binding(get: { Double(s.alarmVolume) }, set: { s.alarmVolume = Int($0) }), in: 10...100, step: 5).tint(.moon)
            Note(L("alarm_volume_text"))
            Button(L("test_alarm")) { engine.testAlarm(true) }.buttonStyle(QuietButtonStyle())
        }
    }
}

/** Where a smart home is told what happens. Saves with a short pause, so that nothing connects to half an address. */
private struct SmartHomeSection: View {
    @EnvironmentObject var engine: Engine
    /** The other settings on this screen. */
    @Binding var s: Settings
    @State private var h = Home()
    @State private var loaded = false

    private var brokerOk: Bool { h.broker.isEmpty || Broker.parse(h.broker) != nil }
    private var webhookOk: Bool { h.webhook.isEmpty || Webhook.isUrl(h.webhook) }

    var body: some View {
        let state = engine.state
        Card {
            Text(L("home")).font(.headline)
            Switch(L("home_on"), L("home_text"), on: $h.on)
            if h.on {
                field("home_broker", $h.broker, "home_broker_text", brokerOk)
                if !h.broker.isEmpty {
                    field("home_user", $h.user)
                    Text(L("home_password")).font(.subheadline)
                    SecureField(L("home_password"), text: $h.password).textFieldStyle(.roundedBorder)
                    switch state.homeBroker {
                    case .connected: Note(L("home_connected"), color: .good)
                    case .refused: Note(L("home_refused"), color: .bad)
                    case .unreachable: Note(L("home_unreachable"), color: .warn)
                    case .connecting: Note(L("home_connecting"))
                    case .none: if !state.running { Note(L("home_later")) }
                    }
                }
                field("home_webhook", $h.webhook, "home_webhook_text", webhookOk)
                if !h.webhook.isEmpty && webhookOk {
                    HStack {
                        Button(L("reach_test")) {
                            save()
                            engine.testHome()
                        }.buttonStyle(QuietButtonStyle())
                        if let ok = state.homeWebhook { Note(L(ok ? "reach_sent" : "reach_failed"), color: ok ? .good : .bad) }
                    }
                }
                if state.role == .baby { // decides here what is a noise
                    Text(L("sensitivity")).font(.subheadline)
                    Slider(value: Binding(get: { Double(s.sensitivity) }, set: { s.sensitivity = Int($0) }), in: 0...100, step: 5).tint(.moon)
                    Switch(L("quiet_later"), L("quiet_later_text"), on: $s.quietLater)
                }
            }
        }
        .onAppear {
            if !loaded {
                h = state.settings.home
                loaded = true
            }
        }
        .task(id: h) {
            try? await Task.sleep(nanoseconds: 600_000_000)
            if !Task.isCancelled { save() }
        }
        .onDisappear { save() }
    }

    private func save() {
        var settings = engine.state.settings
        if !loaded || !brokerOk || !webhookOk || settings.home == h { return }
        settings.home = h
        engine.save(settings)
    }

    @ViewBuilder private func field(_ title: String, _ text: Binding<String>, _ hint: String? = nil, _ ok: Bool = true) -> some View {
        Text(L(title)).font(.subheadline)
        TextField(L(title), text: text).textFieldStyle(.roundedBorder).textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
        if !ok { Problem(L("invalid")) }
        if let h = hint { Note(L(h)) }
    }
}

struct LogScreen: View {
    @EnvironmentObject var engine: Engine
    @State private var entries: [LogEntry] = []

    var body: some View {
        Page(title: L("log")) {
            if entries.isEmpty { Note(L("log_empty")) }
            Card {
                ForEach(entries) { e in
                    HStack(alignment: .firstTextBaseline) {
                        Text(when(e.time)).font(.footnote.monospacedDigit()).foregroundColor(.inkSoft).frame(width: 92, alignment: .leading)
                        Text(text(e)).font(.subheadline).fixedSize(horizontal: false, vertical: true)
                    }
                }
            }.opacity(entries.isEmpty ? 0 : 1)
        }.onAppear { entries = engine.log.latest() }
    }

    private func when(_ ms: Int64) -> String {
        let f = DateFormatter()
        f.setLocalizedDateFormatFromTemplate("dMM HHmm")
        return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    private func text(_ e: LogEntry) -> String {
        let key: String
        switch e.kind {
        case .started: key = "log_started"
        case .stopped: key = "log_stopped"
        case .connected: key = "log_connected"
        case .lost: key = "log_lost"
        case .restored: key = "log_restored"
        case .noise: key = "log_noise"
        case .motion: key = "log_motion"
        case .micFailed: key = "log_mic_failed"
        case .babyBattery: key = "log_baby_battery"
        case .parentBattery: key = "log_parent_battery"
        case .unplugged: key = "log_unplugged"
        case .hot: key = "log_hot"
        case .watchdog: key = "log_watchdog"
        case .listening: key = "log_listening"
        case .left: key = "log_left"
        case .watching: key = "log_watching"
        case .videoOff: key = "log_video_off"
        case .talk: key = "log_talk"
        case .paired: key = "log_paired"
        case .sound: key = "heard"
        case .notified: key = "log_notified"
        case .notifyFailed: key = "log_notify_failed"
        case .soundFailed: key = "sound_failed"
        case .paused: key = "log_paused"
        case .pauseOver: key = "log_pause_over"
        case .light: key = "log_light"
        }
        var detail = e.detail
        if e.kind == .sound {
            let parts = e.detail.split(separator: " ")
            detail = kindText(String(parts.first ?? "")) + (parts.count > 1 ? " " + L("filtered") : "")
        } else if e.kind == .connected || e.kind == .restored {
            detail = Route(rawValue: e.detail.lowercased()).map(routeText) ?? ""
        } else if e.kind == .babyBattery || e.kind == .parentBattery { detail += " %" }
        return ([L(key)] + [e.who, detail].filter { !$0.isEmpty }).joined(separator: " · ")
    }
}

/** What should be right before the night. */
struct CheckScreen: View {
    @EnvironmentObject var engine: Engine
    @State private var now = Date()
    private let refresh = Timer.publish(every: 2, on: .main, in: .common).autoconnect()

    var body: some View {
        let s = engine.state
        let role = s.role ?? .parent
        let power = readPower()
        let _ = now // asks again every two seconds
        Page(title: L("check")) {
            Card {
                if role == .baby {
                    item(Permissions.microphone, L("check_mic"), L("bad_mic"), fix: Permissions.microphoneAsked ? openSettings : { Permissions.askMicrophone { _ in now = Date() } })
                    if s.settings.allowVideo {
                        item(Permissions.camera, L("check_camera"), L("bad_camera"), fix: Permissions.cameraAsked ? openSettings : { Permissions.askCamera { _ in now = Date() } })
                    }
                }
                item(engine.notices.allowed, L("check_notifications"), L("bad_notifications"), L("check_notifications_text")) {
                    engine.notices.ask { now = Date() }
                    if engine.notices.allowed == false { openSettings() }
                }
                item(power.charging, L("check_charging"), L("bad_charging"))
                item(!ProcessInfo.processInfo.isLowPowerModeEnabled, L("check_saver"), L("bad_saver"))
                item(free > 200_000_000, L("check_storage"), L("bad_storage"), L("check_storage_text"))
                if role == .parent {
                    item(Output.volume >= 0.3, L("check_media"), L("bad_media"), L("check_media_text"))
                    item(Output.external() == nil, L("check_output"), L("bad_output"), L("check_output_text"))
                    if s.running { item(!s.babies.isEmpty && s.babies.allSatisfy { $0.health == .ok }, L("check_connection"), L("alarm_connection")) }
                    else { Note(L("check_connection") + ": " + L("check_connection_text")) }
                }
            }
            Card {
                Text(L("check_manual_title")).font(.headline)
                Note("• " + L("check_focus"))
                Note("• " + L("check_ios_updates"))
                Note("• " + L(role == .baby ? "check_baby_open" : "check_parent_open"))
                if role == .baby { Note("• " + L("check_baby_silent")) }
                Note("• " + L("check_not_closed"))
            }
            if role == .parent { Button(L("test_alarm")) { engine.testAlarm(true) }.buttonStyle(QuietButtonStyle()) }
        }
        .onReceive(refresh) { _ in
            engine.notices.refresh()
            now = Date()
        }
    }

    private var free: Int64 {
        let values = try? Store.folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
        return values?.volumeAvailableCapacityForImportantUsage ?? Int64.max
    }

    @ViewBuilder private func item(_ ok: Bool, _ good: String, _ bad: String, _ text: String? = nil, fix: (() -> Void)? = nil) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill").foregroundColor(ok ? .good : .bad)
            VStack(alignment: .leading, spacing: 3) {
                Text(ok ? good : bad).font(.subheadline).fixedSize(horizontal: false, vertical: true)
                if !ok, let t = text { Note(t) }
            }
            Spacer()
            if !ok, let f = fix { Button(L("fix"), action: f).buttonStyle(QuietButtonStyle()) }
        }
    }
}
