import AVFoundation
import PhotosUI
import SwiftUI
import UIKit

struct PairScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var shown: Bool
    @State private var scanning = false
    @State private var copied = false
    @State private var noCamera = false

    var body: some View {
        let s = engine.state
        NavigationStack {
            Page(title: L(s.role == .baby ? "pair_add_parent" : "pair_add_baby")) {
                if let p = s.pairing { phase(p, s.role ?? .parent) } else if s.role == .parent { join } else { ProgressView().tint(.moon) }
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("back")) { shown = false } } }
        }
        .tint(.moon)
        .preferredColorScheme(.dark)
    }

    @ViewBuilder private var join: some View {
        Note(L("pair_join_text"), color: .ink)
        if scanning {
            CodeScanner { code in
                scanning = false
                engine.joinInvite(code)
            }.frame(height: 320).clipShape(RoundedRectangle(cornerRadius: 16))
        } else {
            Button(L("pair_scan")) {
                Permissions.askCamera { ok in
                    scanning = ok
                    noCamera = !ok
                }
            }.buttonStyle(BigButtonStyle())
        }
        if noCamera {
            Problem(L("bad_camera"))
            Button(L("fix")) { openSettings() }.buttonStyle(QuietButtonStyle())
        }
        Button(L("pair_paste")) { engine.joinInvite(UIPasteboard.general.string ?? "") }.buttonStyle(QuietButtonStyle())
    }

    @ViewBuilder private func phase(_ p: PairingState, _ role: Role) -> some View {
        switch p.phase {
        case .showCode:
            Text(L("pair_show")).font(.headline)
            QrCode(text: p.code).frame(maxWidth: 320).frame(maxWidth: .infinity)
            Note(L("pair_show_text"))
            Button(L(copied ? "copied" : "pair_copy")) {
                UIPasteboard.general.setItems([[UIPasteboard.typeAutomatic: p.code]], options: [.expirationDate: Date().addingTimeInterval(300), .localOnly: true])
                copied = true
            }.buttonStyle(QuietButtonStyle())
        case .confirm:
            Text(L("pair_confirm", p.peerName)).font(.headline)
            compare(p.compare)
            Button(L("allow")) { engine.answerPairing(true) }.buttonStyle(BigButtonStyle())
            Button(L("refuse")) { engine.answerPairing(false) }.buttonStyle(BigButtonStyle(color: .cardHigh, text: .bad))
        case .searching:
            HStack { ProgressView().tint(.moon); Text(L("pair_searching")) }
            Note(L("local_network_text"))
        case .waitConfirm:
            Text(L("pair_wait")).font(.headline)
            compare(p.compare)
        case .done:
            Label(L("pair_done", p.peerName), systemImage: "checkmark.circle.fill").font(.headline).foregroundColor(.good)
            Button(L("ok")) { shown = false }.buttonStyle(BigButtonStyle())
        case .refused: failed("pair_refused", role)
        case .expired: failed("pair_expired", role)
        case .invalid: failed("pair_invalid", role)
        case .outdated: failed("pair_outdated", role)
        case .full: failed("pair_full", role)
        }
    }

    private func compare(_ digits: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(digits.count == 6 ? String(digits.prefix(3)) + " " + String(digits.suffix(3)) : digits).font(.system(size: 44, weight: .semibold, design: .monospaced)).foregroundColor(.moon)
            Note(L("pair_compare"))
        }
    }

    @ViewBuilder private func failed(_ key: String, _ role: Role) -> some View {
        Problem(L(key))
        if key != "pair_full" {
            Button(L("try_again")) {
                engine.endPairing()
                if role == .baby { engine.createInvite() }
            }.buttonStyle(BigButtonStyle())
        }
    }
}

/** Baby phone: scans the code that a browser shows. */
struct WatchScreen: View {
    @EnvironmentObject var engine: Engine
    @Binding var shown: Bool
    @State private var scanning = false
    @State private var noCamera = false

    private var address: String {
        var server = engine.state.settings.server
        while server.hasSuffix("/") { server.removeLast() }
        return (server.hasPrefix("ws") ? "http" + server.dropFirst(2) : server) + "/watch"
    }

    var body: some View {
        NavigationStack {
            Page(title: L("watch_add")) {
                switch engine.state.pairing?.phase {
                case .searching: HStack { ProgressView().tint(.moon); Text(L("watch_searching")) }
                case .done:
                    Label(L("pair_done", engine.state.pairing?.peerName ?? ""), systemImage: "checkmark.circle.fill").font(.headline).foregroundColor(.good)
                    Button(L("ok")) { shown = false }.buttonStyle(BigButtonStyle())
                case .none: join
                case .expired: Problem(L("pair_expired")); join
                case .outdated: Problem(L("pair_outdated")); join
                case .full: Problem(L("watch_full"))
                default: Problem(L("pair_invalid")); join
                }
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("back")) { shown = false } } }
        }
        .tint(.moon)
        .preferredColorScheme(.dark)
    }

    @ViewBuilder private var join: some View {
        Text(L("watch_open"))
        Text(address).font(.title3.weight(.semibold)).foregroundColor(.sky).textSelection(.enabled)
        Text(L("watch_scan"))
        if scanning {
            CodeScanner(prefix: Invite.watch) { code in
                scanning = false
                engine.joinInvite(code)
            }.frame(height: 320).clipShape(RoundedRectangle(cornerRadius: 16))
        } else {
            Button(L("pair_scan")) {
                Permissions.askCamera { ok in
                    scanning = ok
                    noCamera = !ok
                }
            }.buttonStyle(BigButtonStyle())
        }
        if noCamera {
            Problem(L("bad_camera"))
            Button(L("fix")) { openSettings() }.buttonStyle(QuietButtonStyle())
        }
        Button(L("pair_paste")) { engine.joinInvite(UIPasteboard.general.string ?? "") }.buttonStyle(QuietButtonStyle())
        Note(L("watch_text"))
    }
}

/** Reads a QR code with the camera. [prefix]: how the wanted code begins. */
struct CodeScanner: UIViewControllerRepresentable {
    var prefix = Invite.prefix
    var onCode: (String) -> Void

    func makeUIViewController(context: Context) -> Controller {
        let c = Controller()
        c.onCode = onCode
        c.prefix = prefix
        return c
    }

    func updateUIViewController(_ controller: Controller, context: Context) {}

    final class Controller: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
        var onCode: (String) -> Void = { _ in }
        var prefix = Invite.prefix
        private let session = AVCaptureSession()
        private var preview: AVCaptureVideoPreviewLayer?
        private var done = false

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            guard let device = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else { return }
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else { return }
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            if output.availableMetadataObjectTypes.contains(.qr) { output.metadataObjectTypes = [.qr] }
            let layer = AVCaptureVideoPreviewLayer(session: session)
            layer.videoGravity = .resizeAspectFill
            view.layer.addSublayer(layer)
            preview = layer
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            preview?.frame = view.bounds
        }

        override func viewWillAppear(_ animated: Bool) {
            super.viewWillAppear(animated)
            let s = session
            DispatchQueue.global(qos: .userInitiated).async { if !s.isRunning { s.startRunning() } }
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            let s = session
            DispatchQueue.global(qos: .userInitiated).async { if s.isRunning { s.stopRunning() } }
        }

        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
            guard !done, let code = (metadataObjects.first as? AVMetadataMachineReadableCodeObject)?.stringValue, code.hasPrefix(prefix) else { return }
            done = true
            onCode(code)
        }
    }
}

/** Name and picture of a baby: of the own one on the baby phone, or of one that a parent phone listens to. */
struct ProfileScreen: View {
    @EnvironmentObject var engine: Engine
    @Environment(\.dismiss) private var dismiss
    /** Nil: the baby of this baby phone. */
    var pair: PairInfo?
    @State private var name = ""
    @State private var symbol = ""
    @State private var photo: Data?
    @State private var keep = true
    @State private var item: PhotosPickerItem?
    private static let symbols = ["", "🌙", "⭐️", "🐻", "🐰", "🦊", "🐥", "🐘", "🦁", "🐳", "🌻", "🍀", "🚀"]

    var body: some View {
        let old = pair?.photo ?? engine.state.settings.babyPhoto
        NavigationStack {
            Page(title: L("baby_profile")) {
                if pair == nil { Note(L("baby_profile_text")) }
                Card {
                    HStack(spacing: 14) {
                        if let d = photo, let image = UIImage(data: d) {
                            Image(uiImage: image).resizable().scaledToFill().frame(width: 72, height: 72).clipShape(Circle())
                        } else { Face(symbol: symbol, photo: keep ? old : "", size: 72) }
                        TextField(L("baby_name"), text: $name).textFieldStyle(.roundedBorder)
                    }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack {
                            ForEach(ProfileScreen.symbols, id: \.self) { s in
                                Button { symbol = s } label: {
                                    Text(s.isEmpty ? "–" : s).font(.title2).frame(width: 44, height: 44)
                                        .background(symbol == s ? Color.moon.opacity(0.35) : Color.cardHigh, in: Circle())
                                }
                            }
                        }
                    }
                    PhotosPicker(selection: $item, matching: .images) { Text(L("photo_pick")) }.buttonStyle(QuietButtonStyle())
                    if photo != nil || (keep && !old.isEmpty) {
                        Button(L("photo_remove")) {
                            photo = nil
                            keep = false
                        }.buttonStyle(QuietButtonStyle())
                    }
                }
                Button(L("save")) {
                    engine.setProfile(pair?.id, name: name, symbol: symbol, photo: photo, keepPhoto: keep)
                    dismiss()
                }.buttonStyle(BigButtonStyle())
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("cancel")) { dismiss() } } }
        }
        .tint(.moon)
        .preferredColorScheme(.dark)
        .onAppear {
            name = pair?.name ?? engine.state.settings.babyName
            symbol = pair?.symbol ?? engine.state.settings.babySymbol
        }
        .onChange(of: item) { new in
            guard let new = new else { return }
            Task {
                guard let data = try? await new.loadTransferable(type: Data.self), let image = UIImage(data: data) else { return }
                let small = ProfileScreen.shrink(image)
                await MainActor.run { photo = small }
            }
        }
    }

    /** A square of 400 points is plenty for a round picture, and travels to the parent phones in a moment. */
    static func shrink(_ image: UIImage) -> Data? {
        let side: CGFloat = 400
        let scale = side / min(image.size.width, image.size.height)
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let square = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { _ in
            image.draw(in: CGRect(x: (side - size.width) / 2, y: (side - size.height) / 2, width: size.width, height: size.height))
        }
        return square.jpegData(compressionQuality: 0.8)
    }
}
