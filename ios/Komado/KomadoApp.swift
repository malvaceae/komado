import SwiftUI

@main
struct KomadoApp: App {
    @StateObject private var model = AppModel()

    var body: some Scene {
        WindowGroup {
            HostListView()
                .environmentObject(model)
        }
    }
}
