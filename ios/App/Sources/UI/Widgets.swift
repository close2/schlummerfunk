import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit

extension Color {
    init(hex: UInt32) { self.init(red: Double((hex >> 16) & 0xff) / 255, green: Double((hex >> 8) & 0xff) / 255, blue: Double(hex & 0xff) / 255) }
    static let good = Color(hex: 0x8FD9A8)
    static let warn = Color(hex: 0xFFD58A)
    static let bad = Color(hex: 0xFF8A80)
    static let moon = Color(hex: 0xFFD58A)
    static let onMoon = Color(hex: 0x3A2A00)
    static let sky = Color(hex: 0x9DB4FF)
    static let night = Color(hex: 0x101428)
    static let card = Color(hex: 0x1B2140)
    static let cardHigh = Color(hex: 0x252B4A)
    static let ink = Color(hex: 0xE4E6F2)
    static let inkSoft = Color(hex: 0xBFC4DC)
    static let line = Color(hex: 0x4A527C)
}

/** Background of all screens: always dark, because this app is used in dark rooms. */
struct NightSky: View {
    private static let stars: [(Double, Double, Double)] = {
        var g = SystemRandomNumberGenerator()
        return (0..<46).map { _ in (Double.random(in: 0...1, using: &g), Double.random(in: 0...1, using: &g) * Double.random(in: 0...1, using: &g), Double.random(in: 0...1, using: &g)) }
    }()

    var body: some View {
        Canvas { context, size in
            context.fill(Path(CGRect(origin: .zero, size: size)), with: .linearGradient(Gradient(colors: [Color(hex: 0x1C2350), .night, Color(hex: 0x0B0E1D)]),
                startPoint: .zero, endPoint: CGPoint(x: 0, y: size.height)))
            for (x, y, s) in NightSky.stars {
                let r = 0.6 + s
                context.fill(Path(ellipseIn: CGRect(x: x * size.width - r, y: y * size.height * 0.7 - r, width: 2 * r, height: 2 * r)), with: .color(.white.opacity(0.08 + 0.22 * s)))
            }
        }.ignoresSafeArea()
    }
}

struct Card<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 10) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16)
            .background(Color.card.opacity(0.92), in: RoundedRectangle(cornerRadius: 18))
    }
}

/** A screen that scrolls, on the night sky. */
struct Page<Content: View>: View {
    var title: String
    @ViewBuilder var content: Content
    var body: some View {
        ScrollView { VStack(alignment: .leading, spacing: 14) { content }.padding(16) }
            .background(NightSky())
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .foregroundColor(.ink)
    }
}

struct BigButtonStyle: ButtonStyle {
    var color = Color.moon
    var text = Color.onMoon
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.headline).foregroundColor(text).frame(maxWidth: .infinity).padding(.vertical, 14)
            .background(color.opacity(configuration.isPressed ? 0.7 : 1), in: RoundedRectangle(cornerRadius: 14))
    }
}

struct QuietButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.subheadline.weight(.semibold)).foregroundColor(.sky).padding(.vertical, 10).padding(.horizontal, 14)
            .background(Color.cardHigh.opacity(configuration.isPressed ? 0.6 : 1), in: RoundedRectangle(cornerRadius: 12))
    }
}

struct Note: View {
    var text: String
    var color = Color.inkSoft
    init(_ text: String, color: Color = .inkSoft) { self.text = text; self.color = color }
    var body: some View { Text(text).font(.footnote).foregroundColor(color).fixedSize(horizontal: false, vertical: true) }
}

struct Problem: View {
    var text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Label(text, systemImage: "exclamationmark.triangle.fill").font(.subheadline).foregroundColor(.bad).fixedSize(horizontal: false, vertical: true)
    }
}

/** The level of a microphone between silence and as loud as it gets. */
struct LevelBar: View {
    var db: Float
    /** From here on it counts as noise. */
    var threshold: Float?
    var color = Color.sky

    private func share(_ db: Float) -> CGFloat { CGFloat(min(max((db + 80) / 80, 0), 1)) }

    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(Color.cardHigh)
                Capsule().fill(color).frame(width: max(6, g.size.width * share(db))).animation(.linear(duration: 0.25), value: db)
                if let t = threshold { Rectangle().fill(Color.ink.opacity(0.7)).frame(width: 2).offset(x: g.size.width * share(t)) }
            }
        }.frame(height: 10)
    }
}

/** The picture of the baby: a photo, a symbol, or the moon. */
struct Face: View {
    var symbol: String
    var photo: String
    var size: CGFloat = 52

    var body: some View {
        Group {
            if !photo.isEmpty, let image = UIImage(contentsOfFile: Engine.shared.blobs.file(photo).path) {
                Image(uiImage: image).resizable().scaledToFill()
            } else if !symbol.isEmpty {
                Text(symbol).font(.system(size: size * 0.55))
            } else {
                Image(systemName: "moon.stars.fill").font(.system(size: size * 0.45)).foregroundColor(.moon)
            }
        }.frame(width: size, height: size).background(Color.cardHigh).clipShape(Circle())
    }
}

struct QrCode: View {
    var text: String
    var body: some View {
        if let image = QrCode.make(text) {
            Image(uiImage: image).interpolation(.none).resizable().scaledToFit().padding(12).background(Color.white, in: RoundedRectangle(cornerRadius: 12))
        }
    }

    static func make(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage, let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

/** A switch with an explanation below. */
struct Switch: View {
    var title: String
    var text: String?
    @Binding var on: Bool
    init(_ title: String, _ text: String? = nil, on: Binding<Bool>) { self.title = title; self.text = text; _on = on }
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Toggle(title, isOn: $on).tint(.moon)
            if let t = text { Note(t) }
        }
    }
}

func routeText(_ route: Route) -> String {
    switch route {
    case .none: return L("route_none")
    case .local: return L("route_local")
    case .direct: return L("route_direct")
    case .relay: return L("route_relay")
    case .backup: return L("route_backup")
    }
}

func healthText(_ health: LinkHealth) -> String {
    switch health {
    case .ok: return L("health_ok")
    case .waiting: return L("health_waiting")
    case .warning: return L("health_warning")
    case .lost: return L("health_lost")
    }
}

func timeText(_ ms: Int64) -> String {
    let f = DateFormatter()
    f.timeStyle = .short
    return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
}

func openSettings() {
    if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
}

struct ShareSheet: UIViewControllerRepresentable {
    var items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController { UIActivityViewController(activityItems: items, applicationActivities: nil) }
    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
