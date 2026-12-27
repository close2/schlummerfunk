import AVFoundation
import UserNotifications

/** Messages of the system: alarms, and the one that appears if the app stops working. */
final class Notices: NSObject, UNUserNotificationCenterDelegate {
    private static let alarm = "alarm"
    private static let deadMan = "interrupted"
    private static let silence = "silence"
    private let center = UNUserNotificationCenter.current()
    private var shown: Set<AlarmReason> = []
    private var shownTexts: Set<String> = []
    var onSilence: (() -> Void)?
    private(set) var allowed = false

    override init() {
        super.init()
        center.delegate = self
        center.setNotificationCategories([UNNotificationCategory(identifier: Notices.alarm,
            actions: [UNNotificationAction(identifier: Notices.silence, title: L("silence"), options: [])], intentIdentifiers: [], options: [])])
        writeChime()
        refresh()
    }

    func refresh() {
        center.getNotificationSettings { s in
            DispatchQueue.main.async { self.allowed = s.authorizationStatus == .authorized || s.authorizationStatus == .provisional }
        }
    }

    func ask(_ done: @escaping () -> Void = {}) {
        center.requestAuthorization(options: [.alert, .sound]) { ok, _ in
            DispatchQueue.main.async {
                self.allowed = ok
                done()
            }
        }
    }

    /** The system only plays sounds that lie in this folder. */
    private func writeChime() {
        guard let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first else { return }
        let dir = library.appendingPathComponent("Sounds", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("chime.wav")
        if !FileManager.default.fileExists(atPath: file.path) { try? AlarmPlayer.chimeFile().write(to: file) }
    }

    private func content(_ title: String, _ body: String, loud: Bool) -> UNMutableNotificationContent {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = body
        if loud { c.sound = UNNotificationSound(named: UNNotificationSoundName("chime.wav")) }
        c.interruptionLevel = loud ? .timeSensitive : .passive
        return c
    }

    /** [audible]: the app itself rings. If not, the message of the system has to. */
    func showAlarm(_ reasons: Set<AlarmReason>, texts: Set<String>, audible: Bool) {
        if reasons == shown && texts == shownTexts { return }
        let new = !reasons.isSubset(of: shown)
        shown = reasons
        shownTexts = texts
        if reasons.isEmpty {
            center.removeDeliveredNotifications(withIdentifiers: [Notices.alarm])
            center.removePendingNotificationRequests(withIdentifiers: [Notices.alarm])
            return
        }
        // Small things do not light up a dark bedroom.
        let important = reasons.contains { $0.urgent || $0 == .noise || $0 == .motion }
        let c = content(L("alarm_title"), texts.sorted().joined(separator: ", "), loud: new && important && !audible)
        if important { c.interruptionLevel = .timeSensitive }
        c.categoryIdentifier = Notices.alarm
        center.add(UNNotificationRequest(identifier: Notices.alarm, content: c, trigger: nil))
    }

    /**
     * Called again and again while everything works, and each call moves the message further into the future.
     * If the system ends or freezes the app, nobody moves it any more and it appears.
     * The parent phone rings. The baby phone stays silent and dark: the parent phone tells the parents.
     */
    func feed(_ role: Role) {
        let c = content(L("resume_title"), L("resume_text"), loud: role == .parent)
        center.add(UNNotificationRequest(identifier: Notices.deadMan, content: c, trigger: UNTimeIntervalNotificationTrigger(timeInterval: 75, repeats: false)))
    }

    func starve() {
        center.removePendingNotificationRequests(withIdentifiers: [Notices.deadMan])
        center.removeDeliveredNotifications(withIdentifiers: [Notices.deadMan])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        // On the screen the app shows everything itself.
        completionHandler(notification.request.identifier == Notices.deadMan ? [] : [.sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse, withCompletionHandler completionHandler: @escaping () -> Void) {
        if response.actionIdentifier == Notices.silence { DispatchQueue.main.async { self.onSilence?() } }
        completionHandler()
    }
}
