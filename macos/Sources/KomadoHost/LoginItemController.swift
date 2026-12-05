import Foundation
import Combine
import ServiceManagement

@MainActor
final class LoginItemController: ObservableObject {
    enum State: Equatable { case disabled, enabled, requiresApproval, unavailable }
    struct Service {
        let status: () -> State
        let register: () throws -> Void
        let unregister: () throws -> Void
        let openSettings: () -> Void

        @MainActor static let system = Service(status: {
            switch SMAppService.mainApp.status {
            // 初回登録前に .notFound が返っても登録できる。
            case .notRegistered, .notFound: .disabled
            case .enabled: .enabled
            case .requiresApproval: .requiresApproval
            @unknown default: .unavailable
            }
        }, register: { try SMAppService.mainApp.register() },
           unregister: { try SMAppService.mainApp.unregister() },
           openSettings: { SMAppService.openSystemSettingsLoginItems() })
    }

    @Published private(set) var state: State
    @Published private(set) var error = false
    private let service: Service

    init(service: Service = .system) {
        self.service = service
        state = service.status()
    }

    var registered: Bool { state == .enabled || state == .requiresApproval }

    func refresh() { state = service.status(); error = false }

    func setRegistered(_ value: Bool) {
        guard value != registered, state != .unavailable else { return }
        error = false
        do {
            if value { try service.register() } else { try service.unregister() }
        } catch { self.error = true }
        state = service.status()
    }

    func openSettings() { service.openSettings() }
}
