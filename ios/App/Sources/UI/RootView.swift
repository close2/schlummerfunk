import SwiftUI
import UIKit
import UIKit.UIGestureRecognizerSubclass

struct RootView: View {
    @EnvironmentObject var engine: Engine
    @Environment(\.scenePhase) private var phase
    @State private var night = false
    @State private var touched = Date()
    @State private var pairing = false
    private let clockTick = Timer.publish(every: 5, on: .main, in: .common).autoconnect()

    var body: some View {
        let s = engine.state
        let lit = s.running && s.role == .baby && s.light > 0
        // Only a noisy baby: then the night screen itself is the signal, if the parents want that.
        let wakes = s.ringing && !(s.settings.brighten && s.problems.allSatisfy { $0.reason == .noise })
        ZStack {
            NavigationStack {
                Group {
                    if s.role == nil { RoleScreen() }
                    else if !s.running { HomeScreen(pairing: $pairing) }
                    else if s.role == .baby { BabyScreen(pairing: $pairing, night: $night) }
                    else { ParentScreen(pairing: $pairing, night: $night) }
                }
            }
            .tint(.moon)
            if night && s.running { NightScreen(night: $night) }
        }
        .preferredColorScheme(.dark)
        .fullScreenCover(isPresented: $pairing, onDismiss: { engine.endPairing() }) { PairScreen(shown: $pairing) }
        .fullScreenCover(isPresented: $engine.addingBrowser, onDismiss: { engine.endPairing() }) { WatchScreen(shown: $engine.addingBrowser) }
        .onOpenURL { url in
            // The camera of the phone has read the code of a baby phone. Never the code of a browser: a link must not be enough to let somebody watch.
            guard url.absoluteString.hasPrefix(Invite.prefix), s.role != .baby else { return }
            if s.role == nil { engine.setRole(.parent) }
            engine.joinInvite(url.absoluteString)
            pairing = true
        }
        .onReceive(clockTick) { _ in
            // The screen stays on, but black: only an app on the screen may use the camera, and nothing puts it to sleep.
            let keep = (s.running && s.settings.nightScreen) || lit
            touched = max(touched, TouchSeen.watch())
            if UIApplication.shared.isIdleTimerDisabled != keep { UIApplication.shared.isIdleTimerDisabled = keep }
            let watching = s.babies.contains { b in b.videoOn && s.pairs.contains { $0.id == b.id && $0.want.video } }
            if keep && !night && !pairing && !engine.addingBrowser && !s.ringing && !watching && phase == .active && Date().timeIntervalSince(touched) > 45
                && (lit || readPower().charging) { night = true }
        }
        .onChange(of: wakes) { wakes in if wakes { night = false; touched = Date() } }
        .onChange(of: lit) { lit in if lit && !pairing && !engine.addingBrowser { night = true } }
        .onChange(of: s.running) { running in
            touched = Date()
            if !running { night = false; UIApplication.shared.isIdleTimerDisabled = false }
        }
    }
}

struct RoleScreen: View {
    @EnvironmentObject var engine: Engine

    var body: some View {
        Page(title: L("app_name")) {
            Text(L("welcome")).font(.title2.weight(.semibold)).padding(.top, 24)
            choice(.baby, "moon.zzz.fill", L("role_baby"), L("role_baby_text"))
            choice(.parent, "ear.fill", L("role_parent"), L("role_parent_text"))
            Note(L("not_medical")).padding(.top, 12)
        }
    }

    private func choice(_ role: Role, _ icon: String, _ title: String, _ text: String) -> some View {
        Button { engine.setRole(role) } label: {
            Card {
                HStack(spacing: 14) {
                    Image(systemName: icon).font(.system(size: 30)).foregroundColor(.moon).frame(width: 44)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(title).font(.headline).foregroundColor(.ink)
                        Text(text).font(.subheadline).foregroundColor(.inkSoft).multilineTextAlignment(.leading)
                    }
                }
            }
        }
    }
}

/** Notices every touch without taking it away from anything, so that the night screen only comes when nobody uses the phone. */
final class TouchSeen: UIGestureRecognizer, UIGestureRecognizerDelegate {
    private static var last = Date()
    private static weak var installed: TouchSeen?

    /** When the screen was touched last. */
    static func watch() -> Date {
        if installed == nil, let window = UIApplication.shared.connectedScenes.compactMap({ ($0 as? UIWindowScene)?.keyWindow }).first {
            let seen = TouchSeen(target: nil, action: nil)
            seen.cancelsTouchesInView = false
            seen.delaysTouchesBegan = false
            seen.delaysTouchesEnded = false
            seen.delegate = seen
            window.addGestureRecognizer(seen)
            installed = seen
        }
        return last
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        TouchSeen.last = Date()
        state = .failed
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { true }
}

/** A role is chosen, but nothing is watching. */
struct HomeScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var pairing: Bool
    @State private var noMicrophone = false

    var body: some View {
        let s = engine.state
        let role = s.role ?? .parent
        let own = s.pairs.filter { $0.role == role && !$0.viewer }
        Page(title: L(role == .baby ? "role_baby" : "role_parent")) {
            if own.isEmpty { Note(L(role == .baby ? "first_baby" : "first_parent"), color: .ink) }
            PairList(pairing: $pairing)
            if !own.isEmpty || role == .baby && s.settings.reach.ready {
                Button(L("start")) { start(role) }.buttonStyle(BigButtonStyle())
            }
            if noMicrophone {
                Problem(L("bad_mic"))
                Button(L("fix")) { openSettings() }.buttonStyle(QuietButtonStyle())
            }
            MainMenu(role: role)
            Button(L("change_role")) { engine.setRole(nil) }.buttonStyle(QuietButtonStyle())
            Note(L("not_medical"))
        }
    }

    private func start(_ role: Role) {
        if role == .parent { return engine.start() }
        // The baby phone is nothing without its microphone.
        Permissions.askMicrophone { ok in
            noMicrophone = !ok
            if !ok { return }
            if engine.state.settings.allowVideo && !Permissions.cameraAsked { Permissions.askCamera { _ in engine.start() } } else { engine.start() }
        }
    }
}

/** The ways to the other screens. */
struct MainMenu: View {
    var role: Role
    var body: some View {
        Card {
            NavigationLink { CheckScreen() } label: { row("checklist", L("check")) }
            Divider().overlay(Color.line)
            NavigationLink { SettingsScreen() } label: { row("gearshape", L("settings")) }
            Divider().overlay(Color.line)
            NavigationLink { ReachScreen() } label: { row("paperplane", L("reach")) }
            Divider().overlay(Color.line)
            NavigationLink { LogScreen() } label: { row("list.bullet", L("log")) }
        }
    }

    private func row(_ icon: String, _ text: String) -> some View {
        HStack {
            Image(systemName: icon).foregroundColor(.sky).frame(width: 28)
            Text(text).foregroundColor(.ink)
            Spacer()
            Image(systemName: "chevron.right").font(.footnote).foregroundColor(.inkSoft)
        }.padding(.vertical, 4)
    }
}

/** The phones this one is paired with, and the way to add one. */
struct PairList: View {
    @EnvironmentObject var engine: Engine
    @Binding var pairing: Bool
    @State private var removing: PairInfo?
    @State private var editing: PairInfo?

    var body: some View {
        let s = engine.state
        let role = s.role ?? .parent
        let all = s.pairs.filter { $0.role == role }
        let own = all.filter { !$0.viewer }
        Card {
            if !all.isEmpty { Text(L("pairs")).font(.headline) }
            ForEach(all) { p in
                HStack(spacing: 12) {
                    if role == .parent { Face(symbol: p.symbol, photo: p.photo, size: 36) } else { Image(systemName: p.viewer ? "tv" : "iphone").foregroundColor(.sky).frame(width: 36) }
                    Text(p.name)
                    Spacer()
                    if role == .parent { Button { editing = p } label: { Image(systemName: "pencil") }.foregroundColor(.sky).padding(.horizontal, 6) }
                    Button { removing = p } label: { Image(systemName: "trash") }.foregroundColor(.inkSoft)
                }
            }
            if own.count < Limits.maxPairs {
                Button(L(role == .baby ? (own.isEmpty ? "pair_add_parent" : "pair_another") : "pair_add_baby")) {
                    if role == .baby { engine.createInvite() }
                    pairing = true
                }.buttonStyle(own.isEmpty ? AnyButtonStyle(BigButtonStyle()) : AnyButtonStyle(QuietButtonStyle()))
            }
            if !own.isEmpty { AddBrowserButton() }
        }
        .alert(L("remove_question", removing?.name ?? ""), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button(L("remove"), role: .destructive) { if let p = removing { engine.removePair(p.id) } }
            Button(L("cancel"), role: .cancel) {}
        } message: { Text(L("remove_text")) }
        .sheet(item: $editing) { p in ProfileScreen(pair: p) }
    }
}

/** Baby phone: lets a browser watch. */
struct AddBrowserButton: View {
    @EnvironmentObject var engine: Engine
    var body: some View {
        if engine.state.role == .baby && !engine.state.settings.server.isEmpty {
            Button(L("watch_add")) { engine.addingBrowser = true }.buttonStyle(QuietButtonStyle())
        }
    }
}

/** SwiftUI wants one type of style per button. */
struct AnyButtonStyle: ButtonStyle {
    private let make: (Configuration) -> AnyView
    init<S: ButtonStyle>(_ style: S) { make = { AnyView(style.makeBody(configuration: $0)) } }
    func makeBody(configuration: Configuration) -> some View { make(configuration) }
}

/**
 * Black, so that the bedroom stays dark while the screen stays on. It can also glow: as the night light of the baby phone,
 * or gently for the parents when the baby is heard. Both come and go slowly.
 */
struct NightScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var night: Bool
    @State private var before: CGFloat = 0.5
    @State private var hint = true
    /** From 0, black, to 1. */
    @State private var glow = 0.0
    @State private var heardAt = Date.distantPast
    private let step = 0.2
    private let slowly = Timer.publish(every: 0.2, on: .main, in: .common).autoconnect()

    var body: some View {
        let s = engine.state
        ZStack {
            background(s).ignoresSafeArea()
            if hint {
                VStack(spacing: 10) {
                    Image(systemName: "moon.stars.fill").font(.largeTitle)
                    Text(L(s.role == .baby ? "status_title_baby" : "status_title_parent"))
                    Text(L("night_leave")).font(.footnote)
                }.foregroundColor(glow > 0.03 ? .black : Color.white.opacity(0.22)).multilineTextAlignment(.center).padding(40)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture(count: 2) { night = false }
        .onTapGesture {
            hint = true
            fade()
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .onAppear {
            before = UIScreen.main.brightness
            UIScreen.main.brightness = 0
            fade()
        }
        .onReceive(slowly) { _ in change(s) }
        .onDisappear { UIScreen.main.brightness = before }
    }

    private func background(_ s: UiState) -> Color {
        let share = min(glow * 4, 1) * (0.4 + 0.6 * glow)
        let (r, g, b) = s.role == .baby ? (0xC0, 0x18, 0x00) : (0x7A, 0x55, 0x22)
        return Color(red: Double(r) / 255 * share, green: Double(g) / 255 * share, blue: Double(b) / 255 * share)
    }

    private func change(_ s: UiState) {
        let baby = s.role == .baby
        if !baby && s.settings.brighten && s.babies.contains(where: { $0.noisy && $0.pausedLatest == 0 }) { heardAt = Date() }
        let target = baby ? Double(s.light) / 100 : Date().timeIntervalSince(heardAt) < 20 ? 1 : 0
        if target == glow { return }
        let most = step / (baby ? 4 : 20)
        glow += min(max(target - glow, -most), most)
        if abs(target - glow) < 0.0001 { glow = target }
        UIScreen.main.brightness = CGFloat(glow * 0.3)
    }

    private func fade() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) { withAnimation { hint = false } }
    }
}
