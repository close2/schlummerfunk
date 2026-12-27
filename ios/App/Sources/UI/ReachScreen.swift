import SwiftUI
import UIKit

/** Whom the phone writes to when nobody reacts, and how. */
struct ReachScreen: View {
    @EnvironmentObject var engine: Engine
    @State private var r = Reach()
    @State private var loaded = false
    @State private var open: Channel?

    var body: some View {
        let s = engine.state
        Page(title: L("reach")) {
            Card {
                Note(L(s.role == .baby ? "reach_baby" : "reach_parent"), color: .ink)
                Note(L("reach_ios_text"))
                Switch(L("reach_on"), on: $r.on)
                Stepper(L(s.role == .baby ? "reach_delay_baby" : "reach_delay_parent", r.delayMinutes), value: $r.delayMinutes, in: 1...30)
                Stepper(L("reach_repeat", r.repeatMinutes), value: $r.repeatMinutes, in: 2...60)
            }
            Text(L("messengers")).font(.headline)
            Note(L("messengers_text"))
            messenger(.telegram, "Telegram", r.telegram) { TelegramSection(r: $r) }
            messenger(.ntfy, "ntfy", !r.ntfyUrl.isEmpty) { NtfySection(r: $r) }
            messenger(.matrix, "Matrix", !r.matrixRoom.isEmpty) { MatrixSection(r: $r) }
            messenger(.whatsapp, "WhatsApp", r.whatsapp) { WhatsAppSection(r: $r) }
            messenger(.signal, "Signal", r.signal) { SignalSection(r: $r) }
            Note(L("reach_privacy"))
        }
        .onAppear {
            if !loaded {
                r = s.settings.reach
                loaded = true
            }
        }
        .onChange(of: r) { new in
            var settings = engine.state.settings
            if loaded && settings.reach != new {
                settings.reach = new
                engine.save(settings)
            }
        }
    }

    private func messenger<Content: View>(_ channel: Channel, _ name: String, _ ready: Bool, @ViewBuilder content: () -> Content) -> some View {
        Card {
            Button { open = open == channel ? nil : channel } label: {
                HStack {
                    Text(name).font(.headline).foregroundColor(.ink)
                    Spacer()
                    Text(L(ready ? "messenger_on" : "messenger_off")).font(.footnote).foregroundColor(ready ? .good : .inkSoft)
                    Image(systemName: open == channel ? "chevron.up" : "chevron.down").font(.footnote).foregroundColor(.inkSoft)
                }
            }
            if open == channel {
                content()
                if ready {
                    HStack {
                        Button(L("reach_test")) { engine.testReach(channel) }.buttonStyle(QuietButtonStyle())
                        if let ok = engine.state.reached[channel] { Text(L(ok ? "reach_sent" : "reach_failed")).font(.footnote).foregroundColor(ok ? .good : .bad) }
                    }
                }
            }
        }
    }
}

private struct Field: View {
    var title: String
    @Binding var text: String
    var secret = false
    init(_ title: String, _ text: Binding<String>, secret: Bool = false) { self.title = title; _text = text; self.secret = secret }
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.footnote).foregroundColor(.inkSoft)
            Group { if secret { SecureField("", text: $text) } else { TextField("", text: $text) } }
                .textFieldStyle(.roundedBorder).textInputAutocapitalization(.never).autocorrectionDisabled()
        }
    }
}

private func linkButton(_ title: String, _ url: String) -> some View {
    Button(title) { if let u = URL(string: url) { UIApplication.shared.open(u) } }.buttonStyle(QuietButtonStyle())
}

private struct TelegramSection: View {
    @Binding var r: Reach
    @State private var token = ""
    @State private var bot: String?
    @State private var bad = false
    @State private var offline = false
    @State private var chats: [Telegram.Chat] = []

    var body: some View {
        Note(L("telegram_text"))
        if r.telegram {
            Text(L("telegram_to", r.telegramName.isEmpty ? r.telegramChat : r.telegramName))
            Button(L("disconnect")) {
                r.telegramToken = ""
                r.telegramChat = ""
                r.telegramName = ""
                token = ""
                bot = nil
            }.buttonStyle(QuietButtonStyle())
        } else {
            Note(L("telegram_make"), color: .ink)
            linkButton(L("telegram_open_father"), "https://t.me/BotFather")
            Field(L("telegram_paste"), $token, secret: true)
            if bad { Problem(L("telegram_bad")) }
            if offline { Note(L("telegram_offline"), color: .warn) }
            if let b = bot {
                Note(L("telegram_start"), color: .ink)
                linkButton(L("telegram_open_bot"), Telegram.link(b))
                Note(L("telegram_qr"))
                QrCode(text: Telegram.link(b)).frame(maxWidth: 200)
                HStack { ProgressView().tint(.moon); Note(L("telegram_waiting")) }
                if !chats.isEmpty {
                    Note(L("telegram_choose"))
                    ForEach(chats) { c in Button(c.name.isEmpty ? c.id : c.name) { choose(c) }.buttonStyle(QuietButtonStyle()) }
                }
            }
        }
        // Asks Telegram again and again until somebody has pressed "Start".
        Color.clear.frame(height: 0).task(id: token + (r.telegram ? "+" : "")) {
            let t = token.trimmingCharacters(in: .whitespacesAndNewlines)
            bad = false
            bot = nil
            chats = []
            if r.telegram || !Telegram.isToken(t) { return }
            var name: String?
            while name == nil && !Task.isCancelled {
                name = await Telegram.bot(t)
                offline = name == nil
                if name == nil { try? await Task.sleep(nanoseconds: 3_000_000_000) }
            }
            guard let found = name, !found.isEmpty else {
                bad = name != nil
                return
            }
            bot = found
            while !Task.isCancelled && !r.telegram {
                let found = await Telegram.chats(t)
                offline = found == nil
                chats = found ?? chats
                if let mine = chats.first(where: { $0.mine }) { choose(mine) }
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    private func choose(_ c: Telegram.Chat) {
        r.telegramToken = token.trimmingCharacters(in: .whitespacesAndNewlines)
        r.telegramChat = c.id
        r.telegramName = c.name
    }
}

private struct NtfySection: View {
    @Binding var r: Reach
    var body: some View {
        Note(L("ntfy_text"))
        Field(L("ntfy_url"), $r.ntfyUrl)
        if !r.ntfyUrl.isEmpty && !isWebLink(r.ntfyUrl) { Problem(L("invalid")) }
        if r.ntfyUrl.isEmpty {
            Button(L("ntfy_make")) { r.ntfyUrl = "https://ntfy.sh/schlummerfunk-" + Crypto.randomBytes(10).hex }.buttonStyle(QuietButtonStyle())
        } else if isWebLink(r.ntfyUrl) {
            Note(L("ntfy_qr"))
            QrCode(text: r.ntfyUrl).frame(maxWidth: 200)
            linkButton(L("ntfy_open"), r.ntfyUrl)
        }
    }
}

private struct MatrixSection: View {
    @Binding var r: Reach
    @State private var bot = ""
    @State private var secret = ""
    @State private var to = ""
    @State private var busy = false
    @State private var problem: String?
    @State private var joined: Bool?

    var body: some View {
        Note(L("matrix_text"))
        if !r.matrixRoom.isEmpty {
            if joined == false {
                Note(L("matrix_waiting"), color: .warn)
                Note(L("matrix_qr"))
                QrCode(text: Matrix.roomLink(r.matrixRoom)).frame(maxWidth: 200)
            }
            linkButton(L("matrix_open"), Matrix.roomLink(r.matrixRoom))
            Button(L("disconnect")) {
                let old = r
                if old.matrixLogin { Task { await Matrix.logout(url: old.matrixUrl, token: old.matrixToken) } }
                r.matrixUrl = ""; r.matrixToken = ""; r.matrixRoom = ""; r.matrixTo = ""; r.matrixLogin = false
            }.buttonStyle(QuietButtonStyle())
            Color.clear.frame(height: 0).task(id: r.matrixRoom) {
                while !Task.isCancelled && joined != true {
                    joined = await Matrix.joined(url: r.matrixUrl, token: r.matrixToken, room: r.matrixRoom, to: r.matrixTo) ?? joined
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                }
            }
        } else {
            linkButton(L("matrix_make"), "https://app.element.io/#/register")
            Field(L("matrix_bot"), $bot)
            Field(L("matrix_secret"), $secret, secret: true)
            Field(L("matrix_to"), $to)
            if let p = problem { Problem(p) }
            if busy { ProgressView().tint(.moon) } else { Button(L("matrix_connect")) { connect() }.buttonStyle(QuietButtonStyle()) }
        }
    }

    private func connect() {
        let b = bot.trimmingCharacters(in: .whitespaces), t = to.trimmingCharacters(in: .whitespaces)
        if !Matrix.isId(b) || !Matrix.isId(t) { problem = L("matrix_id_bad"); return }
        if b == t { problem = L("matrix_same"); return }
        problem = nil
        busy = true
        joined = nil
        Task {
            let result = await Matrix.connect(bot: b, secret: secret, to: t)
            await MainActor.run {
                busy = false
                switch result {
                case .success(let a):
                    r.matrixUrl = a.url; r.matrixToken = a.token; r.matrixRoom = a.room; r.matrixTo = t; r.matrixLogin = a.ownLogin
                    secret = ""
                case .failure(let p):
                    switch p {
                    case .server: problem = L("matrix_server")
                    case .login: problem = L("matrix_login")
                    case .busy: problem = L("matrix_busy")
                    case .invite: problem = L("matrix_invite")
                    }
                }
            }
        }
    }
}

private struct WhatsAppSection: View {
    @Binding var r: Reach
    var body: some View {
        Note(L("whatsapp_text"))
        Picker("", selection: $r.whatsappMeta) {
            Text("CallMeBot").tag(false)
            Text("Meta").tag(true)
        }.pickerStyle(.segmented)
        Note(L(r.whatsappMeta ? "whatsapp_meta" : "whatsapp_callmebot"), color: .ink)
        linkButton(L("whatsapp_guide"), r.whatsappMeta ? WhatsApp.metaPage : WhatsApp.callMeBotPage)
        Field(L("whatsapp_to"), $r.whatsappTo)
        if !r.whatsappTo.isEmpty && !WhatsApp.isNumber(r.whatsappTo) { Problem(L("whatsapp_bad_number")) }
        if r.whatsappMeta {
            Field(L("whatsapp_from"), $r.whatsappFrom)
            if !r.whatsappFrom.isEmpty && !WhatsApp.isId(r.whatsappFrom) { Problem(L("invalid")) }
            Field(L("whatsapp_token"), $r.whatsappToken, secret: true)
            Field(L("whatsapp_template"), $r.whatsappTemplate)
            if !r.whatsappTemplate.isEmpty && !WhatsApp.isTemplate(r.whatsappTemplate) { Problem(L("invalid")) }
        } else {
            Field(L("whatsapp_key"), $r.whatsappKey, secret: true)
        }
    }
}

private struct SignalSection: View {
    @Binding var r: Reach
    @State private var numbers = ""
    var body: some View {
        Note(L("signal_text"))
        Field(L("signal_url"), $r.signalUrl)
        if !r.signalUrl.isEmpty && !isWebLink(r.signalUrl) { Problem(L("invalid")) }
        Field(L("signal_from"), $r.signalFrom)
        Field(L("signal_to"), $numbers)
        if !r.signalTo.isEmpty && !r.signalTo.allSatisfy(isPhoneNumber) { Problem(L("reach_bad_number")) }
        Color.clear.frame(height: 0)
            .onAppear { numbers = r.signalTo.joined(separator: ", ") }
            .onChange(of: numbers) { new in r.signalTo = new.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty } }
    }
}
