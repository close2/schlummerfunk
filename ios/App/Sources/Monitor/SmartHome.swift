import Foundation

/** Tells a smart home what happens, if the user wants that. Nothing here may disturb the monitoring. Used on the main queue only. */
final class SmartHome {
    private let store: Store
    private let changed: () -> Void
    private var settings = Home()
    private var mqtt: Mqtt?
    private var known: [String: HomeState] = [:]
    private var last: Task<Void, Never>?
    private var waiting = 0

    private(set) var broker: Mqtt.State?
    /** Whether the latest message has arrived. */
    private(set) var webhook: Bool?

    private var phone: String { store.data.settings.deviceName }

    init(store: Store, changed: @escaping () -> Void) {
        self.store = store
        self.changed = changed
    }

    /** Nil: this phone is not monitoring any more. */
    func update(_ state: UiState?) {
        let wanted = store.data.settings.home.on ? store.data.settings.home : Home()
        if wanted != settings || state == nil {
            if state == nil || wanted.broker != settings.broker || wanted.user != settings.user || wanted.password != settings.password {
                mqtt?.close()
                mqtt = nil
                if broker != nil { broker = nil; changed() }
            }
            settings = wanted
            if !wanted.on { known = [:] }
        }
        guard let state = state else {
            for var s in known.values {
                s.listening = false
                post("stopped", s)
            }
            known = [:]
            return
        }
        if !settings.on { return }
        if store.data.homeId.isEmpty { store.update { $0.homeId = Crypto.randomId() } }
        let fresh = mqtt == nil
        if fresh, let address = Broker.parse(settings.broker) { connect(address) }
        var now: [String: HomeState] = [:]
        for new in states(state) {
            now[new.id] = new
            let old = known[new.id]
            if old == new && !fresh { continue }
            if old?.name != new.name || fresh { HomeAssistant.discovery(new, phone: store.data.homeId).forEach { mqtt?.publish($0.topic, $0.text) } }
            mqtt?.publish(HomeAssistant.stateTopic(new), new.json)
            HomeEvents.changes(old, new).forEach { post($0, new) }
        }
        known = now
    }

    private func connect(_ address: Broker) {
        let id = store.data.homeId
        // Says nothing before this function is over: it reports on the main queue later.
        weak var mine: Mqtt?
        let m = Mqtt(address, user: settings.user, password: settings.password, clientId: "schlummerfunk-" + id, aliveTopic: HomeAssistant.aliveTopic(id), queue: .main) { [weak self] state in
            guard let s = self, let m = s.mqtt, m === mine, s.broker != state else { return }
            s.broker = state
            Diag.log("mqtt \(state)")
            s.changed()
        }
        mine = m
        mqtt = m
    }

    private func states(_ state: UiState) -> [HomeState] {
        let now = wallClockMs()
        let id = store.data.homeId
        func moving(_ at: Int64) -> Bool { (0...30_000).contains(now - at) }
        if state.role == .baby {
            let problem: AlarmReason? = !state.micOk ? .microphone : state.hot ? .babyHot : nil
            return [HomeState(id: id, name: state.settings.babyName.isEmpty ? phone : state.settings.babyName, noise: state.noisy, motion: moving(state.movedAt),
                listening: state.micOk && state.micLevel != nil, battery: state.battery, charging: state.charging, problem: problem.map(HomeState.name))]
        }
        return state.babies.map { b in
            let reasons = Set(state.problems.filter { $0.source == b.id && $0.reason != .noise && $0.reason != .motion }.map { $0.reason })
            return HomeState(id: "\(id)-\(b.id.prefix(8))", name: b.name, noise: b.crying, motion: moving(b.movedAt), listening: b.health == .ok && b.micOk,
                battery: b.battery, charging: b.charging, problem: AlarmReason.allCases.first { reasons.contains($0) }.map(HomeState.name))
        }
    }

    func test() {
        webhook = nil
        changed()
        post("test", nil)
    }

    /** One after the other. If the smart home is gone, old news are not worth waiting for. */
    private func post(_ event: String, _ state: HomeState?) {
        let url = settings.webhook.isEmpty ? store.data.settings.home.webhook : settings.webhook
        if !Webhook.isUrl(url) || waiting >= 20 { return }
        let before = last
        let text = HomeEvents.message(event, state, phone: phone)
        waiting += 1
        last = Task { [weak self] in
            await before?.value
            var ok = false
            for attempt in 0..<2 where !ok {
                if attempt > 0 { try? await Task.sleep(nanoseconds: 2_000_000_000) }
                ok = (await Webhook.send(url, text)).map { (200...299).contains($0) } ?? false
            }
            let arrived = ok
            await MainActor.run { self?.posted(arrived) }
        }
    }

    private func posted(_ ok: Bool) {
        waiting -= 1
        if webhook != ok { webhook = ok; changed() }
    }
}
