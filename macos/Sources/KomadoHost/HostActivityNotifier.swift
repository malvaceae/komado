import AppKit
import Combine
import UserNotifications

struct HostActivity: Equatable {
    enum Target: Equatable { case screen, application, window }

    var device: String?
    var sharing: Target?
    var controlling = false

    struct Notice: Equatable {
        let title: String
        let body: String
    }

    // 別の端末から操作できる状態になったことを、Macの前にいる人が気付けるように知らせる。
    // ウインドウのタイトルなど画面の内容は通知に含めない。
    static func notices(from old: HostActivity, to new: HostActivity) -> [Notice] {
        guard let device = new.device else { return [] }
        var notices: [Notice] = []
        if old.device != device {
            notices.append(Notice(title: "端末が接続しました", body: "\(device)がこのMacに接続しました。"))
        }
        let target = switch new.sharing {
        case .application: "アプリ"
        case .window: "ウインドウ"
        case .screen, nil: "画面"
        }
        let startedSharing = new.sharing != nil && (old.sharing == nil || old.device != device)
        let startedControl = new.controlling && (!old.controlling || old.device != device)
        if startedControl {
            notices.append(Notice(title: "端末からの操作を開始しました", body: "\(device)に\(target)を共有し、このMacを操作できるようにしました。"))
        } else if startedSharing {
            notices.append(Notice(title: "画面の共有を開始しました", body: "\(device)に\(target)を共有しています。"))
        }
        return notices
    }
}

@MainActor
final class HostActivityNotifier: NSObject, UNUserNotificationCenterDelegate {
    private var subscription: AnyCancellable?
    private var previous = HostActivity()
    private var authorization: Task<Bool, Never>?

    init(model: HostModel) {
        super.init()
        // アプリとして起動していないテストなどでは通知センターを使えない。
        guard Bundle.main.bundleURL.pathExtension == "app" else { return }
        UNUserNotificationCenter.current().delegate = self
        subscription = model.$connectedDevice.combineLatest(model.$sharingScreen, model.$controllingScreen)
            .combineLatest(model.$sharingApplication, model.$sharingWindow)
            .receive(on: DispatchQueue.main)
            .sink { [weak self, weak model] state, application, window in
                guard let self, let model else { return }
                let (device, sharing, controlling) = state
                let activity = HostActivity(device: device.map(model.displayName(for:)),
                                            sharing: sharing ? (application ? .application : window ? .window : .screen) : nil,
                                            controlling: controlling)
                self.update(activity)
            }
    }

    private func update(_ activity: HostActivity) {
        let notices = HostActivity.notices(from: previous, to: activity)
        previous = activity
        guard !notices.isEmpty else { return }
        let authorization = authorization ?? Task {
            (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) ?? false
        }
        self.authorization = authorization
        Task {
            guard await authorization.value else { return }
            for notice in notices {
                let content = UNMutableNotificationContent()
                content.title = notice.title
                content.body = notice.body
                content.threadIdentifier = "connection"
                let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
                try? await UNUserNotificationCenter.current().add(request)
            }
        }
    }

    // 設定ウインドウなどを開いていても、ほかの通知と同じく表示する。
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async
        -> UNNotificationPresentationOptions {
        [.banner, .sound, .list]
    }
}
