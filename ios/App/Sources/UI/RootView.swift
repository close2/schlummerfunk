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
        .onOpenURL { url in
            // The camera of the phone has read the code of a baby phone.
            guard url.absoluteString.hasPrefix(Invite.prefix), s.role != .baby else { return }
            if s.role == nil { engine.setRole(.parent) }
            engine.joinInvite(url.absoluteString)
            pairing = true
        }
        .onReceive(clockTick) { _ in
            // The screen stays on, but black: only an app on the screen may use the camera, and nothing puts it to sleep.
            let keep = s.running && s.settings.nightScreen
            touched = max(touched, TouchSeen.watch())
            if UIApplication.shared.isIdleTimerDisabled != keep { UIApplication.shared.isIdleTimerDisabled = keep }
            if keep && !night && !pairing && !s.ringing && phase == .active && Date().timeIntervalSince(touched) > 45 && readPower().charging { night = true }
        }
        .onChange(of: s.ringing) { ringing in if ringing { night = false; touched = Date() } }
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
        let own = s.pairs.filter { $0.role == role }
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
        let own = s.pairs.filter { $0.role == role }
        Card {
            if !own.isEmpty { Text(L("pairs")).font(.headline) }
            ForEach(own) { p in
                HStack(spacing: 12) {
                    if role == .parent { Face(symbol: p.symbol, photo: p.photo, size: 36) } else { Image(systemName: "iphone").foregroundColor(.sky).frame(width: 36) }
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
        }
        .alert(L("remove_question", removing?.name ?? ""), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button(L("remove"), role: .destructive) { if let p = removing { engine.removePair(p.id) } }
            Button(L("cancel"), role: .cancel) {}
        } message: { Text(L("remove_text")) }
        .sheet(item: $editing) { p in ProfileScreen(pair: p) }
    }
}

/** SwiftUI wants one type of style per button. */
struct AnyButtonStyle: ButtonStyle {
    private let make: (Configuration) -> AnyView
    init<S: ButtonStyle>(_ style: S) { make = { AnyView(style.makeBody(configuration: $0)) } }
    func makeBody(configuration: Configuration) -> some View { make(configuration) }
}

/** Black, so that the bedroom stays dark while the screen stays on. */
struct NightScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var night: Bool
    @State private var before: CGFloat = 0.5
    @State private var hint = true

    var body: some View {
        let s = engine.state
        ZStack {
            Color.black.ignoresSafeArea()
            if hint {
                VStack(spacing: 10) {
                    Image(systemName: "moon.stars.fill").font(.largeTitle)
                    Text(L(s.role == .baby ? "status_title_baby" : "status_title_parent"))
                    Text(L("night_leave")).font(.footnote)
                }.foregroundColor(Color.white.opacity(0.22)).multilineTextAlignment(.center).padding(40)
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
        .onDisappear { UIScreen.main.brightness = before }
    }

    private func fade() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) { withAnimation { hint = false } }
    }
}
