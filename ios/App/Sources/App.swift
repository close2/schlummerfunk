import SwiftUI
import UIKit

@main
struct SchlummerfunkApp: App {
    @StateObject private var engine = Engine.shared

    var body: some Scene {
        WindowGroup {
            RootView().environmentObject(engine)
        }
    }
}
