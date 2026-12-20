import AppKit
import ApplicationServices
import KomadoCore
import SwiftUI
import SystemConfiguration

@main
struct KomadoHostApp: App {
    @NSApplicationDelegateAdaptor(HostAppDelegate.self) private var delegate

    init() {
        // 子要素やメニューの問い合わせにも、このプロセスの既定の応答期限を適用する。
        AXUIElementSetMessagingTimeout(AXUIElementCreateSystemWide(), windowAccessibilityTimeout)
    }

    var body: some Scene {
        MenuBarExtra {
            HostMenu(model: delegate.model)
        } label: {
            HostMenuLabel(model: delegate.model)
        }
        Window("Komado", id: "host") {
            HostView(model: delegate.model)
                .frame(minWidth: 520, minHeight: 480)
                .onAppear { delegate.model.refreshPermissions() }
        }
        Settings {
            HostSettingsView(model: delegate.model)
        }
    }
}

@MainActor
final class HostAppDelegate: NSObject, NSApplicationDelegate {
    static let terminationDeadline: Duration = .seconds(5)
    let model = HostModel()
    private lazy var notifier = HostActivityNotifier(model: model)

    func applicationDidFinishLaunching(_ notification: Notification) {
        _ = notifier
        // LSUIElementのアプリはDockと⌘Tabに出ないため、ウインドウを表示している間だけ通常のアプリとして扱い、ほかのウインドウに隠れても戻れるようにする。
        // SwiftUIのWindowは閉じてもビューが残り onDisappear が呼ばれないため、ウインドウの通知で判定する。
        let center = NotificationCenter.default
        center.addObserver(forName: NSWindow.didBecomeKeyNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated { Self.updateActivationPolicy(closing: nil) }
        }
        center.addObserver(forName: NSWindow.willCloseNotification, object: nil, queue: .main) { notification in
            let window = notification.object as? NSWindow
            MainActor.assumeIsolated { Self.updateActivationPolicy(closing: window) }
        }
    }

    private static func updateActivationPolicy(closing: NSWindow?) {
        let shown = NSApp.windows.contains { $0 !== closing && $0.isVisible && $0.styleMask.contains(.titled) }
        let policy: NSApplication.ActivationPolicy = shown ? .regular : .accessory
        if NSApp.activationPolicy() != policy { NSApp.setActivationPolicy(policy) }
    }

    // メニューの「終了」だけでなく、ログアウトや再起動で終了するときも接続を閉じてウインドウのサイズを戻す。
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        let model = model
        Self.finish(within: Self.terminationDeadline, work: { await model.shutdown() }) {
            sender.reply(toApplicationShouldTerminate: true)
        }
        return .terminateLater
    }

    // 応答しない端末やウインドウがあっても、ログアウトや再起動を止め続けないよう期限で打ち切る。
    static func finish(within deadline: Duration, work: @escaping @MainActor () async -> Void,
                       then reply: @escaping @MainActor () -> Void) {
        var replied = false
        func replyOnce() {
            guard !replied else { return }
            replied = true
            reply()
        }
        Task { @MainActor in
            await work()
            replyOnce()
        }
        Task { @MainActor in
            try? await Task.sleep(for: deadline)
            replyOnce()
        }
    }
}

private struct HostMenu: View {
    @ObservedObject var model: HostModel
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        Text(model.connectionStatus)
        if model.sharingScreen { Text("\(model.sharingApplication ? "アプリ" : model.sharingWindow ? "ウインドウ" : "画面")を共有中：\(model.sharingDisplayName ?? "画面")") }
        if model.controllingScreen { Text("端末から操作中") }
        if let device = model.connectedDevice { Text(model.displayName(for: device)) }
        Divider()
        Button("Komadoを開く") {
            openWindow(id: "host")
            NSApp.activate(ignoringOtherApps: true)
        }
        if model.hasPendingRestores {
            Button("ウインドウを元のサイズに戻す") { model.retryWindowRestoration() }
        }
        if model.canRetryListening {
            Button("再試行") { Task { await model.start() } }.disabled(model.busy)
        }
        Divider()
        Toggle("接続を受け付ける", isOn: model.listeningBinding)
            .disabled(model.busy)
        if model.connectedDevice != nil {
            Toggle(model.audioSharingTitle, isOn: $model.allowAudioSharing)
            Toggle("クリップボードを共有", isOn: $model.allowClipboardSharing)
            Toggle("クリップボードを自動同期", isOn: $model.allowClipboardAutomatic)
                .disabled(!model.allowClipboardSharing)
            Button("端末を切断") { Task { await model.disconnectDevice() } }
        }
        Divider()
        OpenSettingsButton()
        Button("Komadoを終了") { NSApp.terminate(nil) }
            .keyboardShortcut("q")
    }
}

private struct HostMenuLabel: View {
    @ObservedObject var model: HostModel
    @Environment(\.openWindow) private var openWindow
    private static let launchedKey = "hasLaunched"

    var body: some View {
        Label {
            Text(model.sharingScreen ? "\(model.sharingApplication ? "アプリ" : model.sharingWindow ? "ウインドウ" : "画面")を共有中" : "Komado")
        } icon: {
            Image(nsImage: model.sharingScreen ? KomadoIcon.sharing : KomadoIcon.standby)
        }
        // メニューバーのメニューが最初のシーンのため、起動時にはウインドウが開かない。初回だけ開いて使い方を示す。
        .task {
            guard !UserDefaults.standard.bool(forKey: Self.launchedKey) else { return }
            UserDefaults.standard.set(true, forKey: Self.launchedKey)
            openWindow(id: "host")
            NSApp.activate(ignoringOtherApps: true)
        }
    }
}


private extension HostModel {
    var listeningBinding: Binding<Bool> {
        Binding(get: { self.running || self.restoreListening }, set: { enabled in
            Task {
                if enabled { await self.start() }
                else { await self.stop() }
            }
        })
    }

    var audioSharingTitle: String {
        guard sharingScreen else { return "音声を共有" }
        return sharingApplication || sharingWindow ? "アプリの音声を共有" : "システム音声を共有"
    }

    var connectionStatus: String {
        if connectedDevice != nil { return "端末と接続中" }
        switch listenerState {
        case .stopped: return restoreListening ? "接続の再開待ち" : "停止中"
        case .starting: return "準備中"
        case .waitingForNetwork: return "ネットワーク接続待ち"
        case .failed: return "接続の受付に失敗"
        case .accessRequired: return "キーチェーンの許可が必要です"
        case .keychainUnavailable: return "キーチェーンにアクセスできません"
        case .identityInvalid: return "このMacの確認情報を読み込めません"
        case .ready: return "接続待機中"
        }
    }

    var connectionDetail: String {
        if let device = connectedDevice { return "\(displayName(for: device))が接続中です。受付をオフにすると接続も切断されます。" }
        switch listenerState {
        case .stopped: return restoreListening ? "接続の準備をしています。" : "接続を受け付けていません。"
        case .starting: return "接続の準備をしています。"
        case .waitingForNetwork: return "ネットワークにつながると接続を受け付けます。"
        case .failed: return "ネットワークとポートを確認してから、もう一度お試しください。"
        case .accessRequired: return "接続には登録情報へのアクセスが必要です。"
        case .keychainUnavailable: return "ログインキーチェーンのロックを解除してから、もう一度お試しください。"
        case .identityInvalid: return "確認情報が失われた場合は、設定から登録をリセットできます。"
        case .ready: return "登録済みの端末からの接続を待っています。"
        }
    }

    var addDeviceHelp: String {
        if connectedDevice != nil { return "接続中の端末を切断すると、新しい端末を追加できます。" }
        if canIssueInvitation { return "接続する端末でQRコードを読み取ります。" }
        if busy { return "処理が終わるまでお待ちください。" }
        if !restoreListening { return "接続の受付をオンにしてください。" }
        return connectionDetail
    }
}

private struct HostView: View {
    @ObservedObject var model: HostModel
    @State private var deviceToRemove: PairedDevice?
    @State private var selectedDevice: UUID?
    @State private var confirmRemoval = false
    @State private var confirmInvalidRemoval = false
    @State private var showingPairing = false
    @State private var deviceIDsBeforePairing: Set<UUID>?
    @State private var selectedEndpoint = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            if model.hasPendingRestores {
                HStack {
                    Text("共有したウインドウを元のサイズに戻せませんでした。ウインドウを表示してから再試行してください。")
                    Button("再試行") { model.retryWindowRestoration() }
                        .accessibilityLabel("ウインドウを元のサイズに戻す")
                }
            }
            if let error = model.error {
                errorBanner(error)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 28) {
                    overview
                    devices
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(24)
        .frame(maxWidth: 700, alignment: .leading)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            model.refreshPermissions()
        }
        .onChange(of: model.devices) { devices in
            guard let deviceIDsBeforePairing,
                  devices.contains(where: { !deviceIDsBeforePairing.contains($0.id) }) else { return }
            showingPairing = false
        }
        .onChange(of: model.connectedDevice) { device in
            if device != nil { showingPairing = false }
        }
        .sheet(isPresented: $showingPairing, onDismiss: {
            deviceIDsBeforePairing = nil
            Task { await model.cancelInvitation() }
        }) { pairingSheet }
        .confirmationDialog("端末の登録を解除しますか？", isPresented: $confirmRemoval, presenting: deviceToRemove) { device in
            Button("登録を解除", role: .destructive) { Task { await model.remove(device) } }
            Button("キャンセル", role: .cancel) { }
        } message: { device in
            Text("\(model.displayName(for: device))の登録を解除し、接続中の場合は切断します。")
        }
        .confirmationDialog("読み込めない登録を削除しますか？", isPresented: $confirmInvalidRemoval) {
            Button("削除", role: .destructive) { model.removeInvalidDevices() }
            Button("キャンセル", role: .cancel) { }
        } message: {
            Text("正常な端末の登録は残ります。削除した端末はもう一度登録してください。")
        }
    }

    private var overview: some View {
        VStack(alignment: .leading, spacing: 20) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("このMacへの接続").font(.title2.bold())
                    Text("接続した端末からMacの画面やアプリを使えます。")
                        .foregroundStyle(.secondary)
                }
                Spacer()
                addDeviceButton
            }
            GroupBox {
                HStack(alignment: .top, spacing: 12) {
                    Image(systemName: "desktopcomputer")
                        .font(.title2)
                        .foregroundStyle(model.ready ? Color.green : Color.secondary)
                        .frame(width: 40, height: 40)
                        .background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
                    VStack(alignment: .leading, spacing: 4) {
                        Text(model.connectionStatus).font(.headline)
                        Text(model.connectionDetail).foregroundStyle(.secondary)
                        if model.sharingScreen {
                            Label {
                                Text("\(model.sharingApplication ? "アプリ" : model.sharingWindow ? "ウインドウ" : "画面")を共有中：\(model.sharingDisplayName ?? "画面")")
                            } icon: {
                                Image(nsImage: KomadoIcon.sharing)
                            }
                        }
                    }
                    Spacer()
                    Toggle("接続を受け付ける", isOn: model.listeningBinding)
                    .toggleStyle(.switch)
                    .disabled(model.busy)
                }
                .padding(8)
            }
            if model.listenerState.needsUserAction {
                pairingAccessButton
            } else if model.canRetryListening {
                Button("再試行") { Task { await model.start() } }.disabled(model.busy)
            }
            if model.connectedDevice != nil {
                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text("接続中の操作と共有").font(.headline)
                        Spacer()
                        Button("接続を切断") { Task { await model.disconnectDevice() } }
                            .disabled(model.busy)
                    }
                    GroupBox {
                        VStack(alignment: .leading, spacing: 12) {
                            switchRow(model.audioSharingTitle, isOn: $model.allowAudioSharing)
                            if model.sharingWindow {
                                Text("同じアプリのほかのウインドウの音声も含みます。")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            if model.audioSharingFailed {
                                Text("音声を共有できませんでした。オンにすると再試行できます。")
                                    .font(.caption).foregroundStyle(.red)
                            }
                            switchRow("クリップボードを共有", isOn: $model.allowClipboardSharing)
                            switchRow("クリップボードを自動同期", isOn: $model.allowClipboardAutomatic)
                                .disabled(!model.allowClipboardSharing)
                        }
                        .toggleStyle(.switch)
                        .padding(8)
                    }
                    Text("クリップボードの自動同期では機密情報が転送される場合があります。")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            VStack(alignment: .leading, spacing: 8) {
                Text("権限").font(.headline)
                GroupBox {
                    VStack(alignment: .leading, spacing: 12) {
                        permissionRow("画面収録", symbol: "rectangle.on.rectangle", description: "端末に画面やウインドウを表示", allowed: model.screenPermission) {
                            model.requestScreenPermission()
                        }
                        Divider()
                        permissionRow("アクセシビリティ", symbol: "accessibility", description: "端末からMacを操作", allowed: model.accessibilityPermission) {
                            model.requestAccessibilityPermission()
                        }
                    }
                    .padding(8)
                }
                if !model.screenPermission || !model.accessibilityPermission {
                    Text("システム設定の「プライバシーとセキュリティ」でKomadoを許可できます。")
                        .font(.caption).foregroundStyle(.secondary)
                    if !model.screenPermission {
                        Text("画面収録を許可しても「未許可」のままなら、Komadoを終了して開き直してください。")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    HStack {
                        if !model.screenPermission {
                            Button("画面収録の設定を開く") { Self.openPrivacySettings("Privacy_ScreenCapture") }
                        }
                        if !model.accessibilityPermission {
                            Button("アクセシビリティの設定を開く") { Self.openPrivacySettings("Privacy_Accessibility") }
                        }
                    }
                }
            }
        }
    }

    private func errorBanner(_ error: HostError) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(.yellow)
                .accessibilityHidden(true)
            Text(error.rawValue)
                .fixedSize(horizontal: false, vertical: true)
            Spacer()
            switch error {
            case .screenPermission, .capture:
                if !model.screenPermission {
                    Button("画面収録の設定を開く") { Self.openPrivacySettings("Privacy_ScreenCapture") }
                }
            case .accessibilityPermission:
                Button("アクセシビリティの設定を開く") { Self.openPrivacySettings("Privacy_Accessibility") }
            default:
                EmptyView()
            }
            Button { model.dismissError() } label: {
                Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
            }
            .buttonStyle(.borderless)
            .help("閉じる")
            .accessibilityLabel("エラーを閉じる")
        }
        .padding(10)
        .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
    }

    private static func openPrivacySettings(_ anchor: String) {
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?\(anchor)") else { return }
        NSWorkspace.shared.open(url)
    }

    private func permissionRow(_ title: String, symbol: String, description: String, allowed: Bool, action: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            Image(systemName: symbol)
                .foregroundStyle(.secondary)
                .frame(width: 30, height: 30)
                .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text(title)
                Text(description).font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            Text(allowed ? "許可済み" : "未許可").foregroundStyle(.secondary)
            if !allowed {
                Button("許可を求める…", action: action)
                    .accessibilityLabel("\(title)の許可を求める")
            }
        }
    }

    @ViewBuilder private var pairingAccessButton: some View {
        if model.listenerState == .identityInvalid {
            OpenSettingsButton()
        } else {
            Button(model.listenerState == .accessRequired ? "キーチェーンへのアクセスを許可…" : "再試行") {
                Task { await model.retryPairingAccess() }
            }
            .disabled(model.busy)
        }
    }

    private var devices: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("登録済み端末").font(.title2.bold())
            if model.listenerState.needsUserAction {
                Text(model.connectionDetail)
                pairingAccessButton
            } else if model.hasInvalidDevices {
                Text("一部の端末の登録情報が壊れています。").foregroundStyle(.red)
                Button("読み込めない登録を削除…") { confirmInvalidRemoval = true }.disabled(model.busy)
            } else if model.devices.isEmpty {
                Text("登録された端末はありません。").foregroundStyle(.secondary)
            }
            if !model.devices.isEmpty {
                List(model.devices, id: \.id, selection: $selectedDevice) { device in
                    deviceRow(device)
                }
                .listStyle(.bordered(alternatesRowBackgrounds: true))
                .frame(height: CGFloat(min(model.devices.count, 6)) * 44 + 4)
                .contextMenu(forSelectionType: UUID.self) { ids in
                    if let id = ids.first, let device = model.devices.first(where: { $0.id == id }) {
                        Button("登録を解除…") { requestRemoval(of: device) }.disabled(model.busy)
                    }
                }
                .onDeleteCommand {
                    if let device = model.devices.first(where: { $0.id == selectedDevice }) { requestRemoval(of: device) }
                }
                HStack {
                    Text("端末を選んで、Deleteキーや右クリックのメニューからも登録を解除できます。")
                        .font(.caption).foregroundStyle(.secondary)
                    Spacer()
                    Button("登録を解除…") {
                        if let device = model.devices.first(where: { $0.id == selectedDevice }) { requestRemoval(of: device) }
                    }
                    .disabled(model.busy || !model.devices.contains(where: { $0.id == selectedDevice }))
                }
            }
        }
    }

    private func deviceRow(_ device: PairedDevice) -> some View {
        let name = model.displayName(for: device)
        let connected = model.connectedDevice?.id == device.id
        return HStack(spacing: 10) {
            Image(systemName: "smartphone")
                .font(.title3)
                .foregroundStyle(connected ? Color.green : Color.secondary)
                .frame(width: 24)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(name)
                Group {
                    if connected {
                        Text("接続中")
                    } else if let date = model.lastConnections[device.id] {
                        Text("最終接続：\(date.formatted(date: .abbreviated, time: .shortened))")
                    } else {
                        Text("未接続")
                    }
                }
                .font(.caption).foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
    }

    private func requestRemoval(of device: PairedDevice) {
        guard !model.busy else { return }
        deviceToRemove = device
        confirmRemoval = true
    }

    private func switchRow(_ title: String, isOn: Binding<Bool>) -> some View {
        HStack {
            Text(title)
            Spacer()
            Toggle(title, isOn: isOn).labelsHidden().toggleStyle(.switch)
        }
    }

    private var addDeviceButton: some View {
        Button("端末を追加") {
            deviceIDsBeforePairing = Set(model.devices.map(\.id))
            showingPairing = true
            Task { await model.issueInvitation() }
        }
        .buttonStyle(.borderedProminent)
        .disabled(!model.canIssueInvitation)
        .help(model.addDeviceHelp)
    }

    private var pairingSheet: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("端末を追加").font(.title2.bold())
            if model.pairingSession != nil {
                ProgressView("端末を登録しています…")
            } else if !model.ready {
                Text(model.connectionDetail)
                    .foregroundStyle(.secondary)
            } else if let invitation = model.invitation, let fingerprint = model.fingerprint,
                      let endpoint = model.pairingEndpoints.first(where: { $0.id == selectedEndpoint }) ?? model.pairingEndpoints.first {
                Text("接続する端末のKomadoでQRコードを読み取ってください。")
                if model.pairingEndpoints.count > 1 {
                    VStack(alignment: .leading, spacing: 4) {
                        Picker("接続先", selection: Binding(
                            get: { model.pairingEndpoints.first(where: { $0.id == selectedEndpoint })?.id ?? model.pairingEndpoints.first?.id ?? "" },
                            set: { selectedEndpoint = $0 }
                        )) {
                            ForEach(model.pairingEndpoints) { endpoint in Text(endpoint.displayName).tag(endpoint.id) }
                        }
                        Text("このMacには接続先が複数あります。端末が接続しているネットワークのアドレスを選んでください。端末から接続できない場合は、ほかのアドレスを試してください。")
                            .font(.caption).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                PairingQRCodeImage(invitation: invitation, endpoint: endpoint, fingerprint: fingerprint)
                    .frame(width: 256, height: 256)
                if let expiresAt = model.invitationExpiresAt {
                    TimelineView(.periodic(from: .now, by: 1)) { context in
                        let remaining = max(0, Int(expiresAt.timeIntervalSince(context.date).rounded(.up)))
                        Text("有効期限まで残り\(remaining / 60)分\(String(format: "%02d", remaining % 60))秒")
                            .monospacedDigit()
                    }
                }
                Text("信頼できる端末で読み取ってください。期限が切れたら「QRコードを再発行」を押してください。")
                    .font(.caption).foregroundStyle(.secondary)
            } else if model.busy {
                ProgressView("QRコードを作成しています…")
            } else if model.error == .invitation || model.invitation != nil {
                Text("QRコードを作成できませんでした。")
            } else {
                Text("QRコードは使用済みか、有効期限が切れています。「QRコードを再発行」を押してください。")
            }
            HStack {
                Spacer()
                Button("QRコードを再発行") { Task { await model.issueInvitation() } }
                    .disabled(!model.canIssueInvitation)
                Button("キャンセル", role: .cancel) {
                    Task {
                        await model.cancelInvitation()
                        showingPairing = false
                    }
                }
                .keyboardShortcut(.cancelAction)
            }
        }
        .padding(24)
        .frame(minWidth: 340)
    }

}

private struct PairingQRCodeImage: View {
    let invitation: String
    let endpoint: PairingEndpoint
    let fingerprint: String
    @State private var image: (key: String, value: CGImage?)?

    private var key: String { "\(invitation)|\(endpoint.id)|\(fingerprint)" }

    var body: some View {
        Group {
            if let image, image.key == key, let value = image.value {
                Image(decorative: value, scale: 1)
                    .resizable().interpolation(.none).aspectRatio(contentMode: .fit)
            } else if image?.key == key {
                Text("QRコードを作成できませんでした。")
            } else {
                ProgressView()
            }
        }
        // 画面の更新のたびに作り直さず、招待と接続先が変わったときだけ作る。
        .task(id: key) { image = (key, Self.render(invitation: invitation, endpoint: endpoint, fingerprint: fingerprint)) }
    }

    private static func render(invitation: String, endpoint: PairingEndpoint, fingerprint: String) -> CGImage? {
        let computerName = SCDynamicStoreCopyComputerName(nil, nil) as String? ?? ""
        func encode(_ name: String) -> Data? {
            try? PairingInvitation(name: name, host: endpoint.address, port: endpoint.port,
                                   fingerprint: fingerprint.replacingOccurrences(of: ":", with: ""), token: invitation).encode()
        }
        guard let data = encode(computerName) ?? encode("Mac") else { return nil }
        return PairingQRCode.image(for: data)
    }
}

private struct OpenSettingsButton: View {
    var body: some View {
        if #available(macOS 14, *) {
            SettingsLink { Text("設定…") }
                .keyboardShortcut(",")
        } else {
            Button("設定…") {
                NSApp.sendAction(Selector(("showSettingsWindow:")), to: nil, from: nil)
                NSApp.activate(ignoringOtherApps: true)
            }
            .keyboardShortcut(",")
        }
    }
}

private struct HostSettingsView: View {
    @ObservedObject var model: HostModel
    @StateObject private var loginItem = LoginItemController()
    @State private var confirmPairingReset = false

    var body: some View {
        Form {
            Section {
                Toggle("ログイン時にKomadoを起動", isOn: Binding(
                    get: { loginItem.registered }, set: { loginItem.setRegistered($0) }))
                    .disabled(loginItem.state == .unavailable)
                if loginItem.state == .requiresApproval {
                    Text("ログイン項目をシステム設定で許可してください。").foregroundStyle(.secondary)
                    Button("ログイン項目の設定を開く") { loginItem.openSettings() }
                } else if loginItem.state == .unavailable {
                    Text("ログイン項目を利用できません。アプリの配置を確認してください。").foregroundStyle(.secondary)
                }
                if loginItem.error { Text("ログイン項目を変更できませんでした。").foregroundStyle(.red) }
                Toggle("接続を受け付けている間は自動スリープしない", isOn: $model.keepAwakeWhileListening)
            }
            Section {
                Picker("映像の最大解像度", selection: $model.captureResolution) {
                    ForEach(CaptureResolution.allCases) { resolution in Text(resolution.label).tag(resolution) }
                }
                Picker("最大フレームレート", selection: $model.captureFrameRate) {
                    ForEach(CaptureFrameRate.allCases, id: \.self) { rate in
                        Text(verbatim: "\(rate.rawValue) fps").tag(rate)
                    }
                }
            } footer: {
                Text("映像の設定は次の画面共有から適用します。")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Section {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("端末の登録")
                        Text("すべての端末の登録とこのMacの証明書をリセットします。")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("登録をリセット…") { confirmPairingReset = true }
                        .disabled(model.busy)
                }
            }
        }
        .formStyle(.grouped)
        .toggleStyle(.switch)
        .frame(width: 480)
        .fixedSize(horizontal: false, vertical: true)
        .onAppear {
            loginItem.refresh()
            // メニューバーのアプリは前面にならないため、設定ウインドウを開いたときに前面に出す。
            NSApp.activate(ignoringOtherApps: true)
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            loginItem.refresh()
        }
        .alert("登録をリセットしますか？", isPresented: $confirmPairingReset) {
            Button("キャンセル", role: .cancel) { }
            Button("リセット", role: .destructive) { Task { await model.resetPairing() } }
        } message: {
            Text("接続を終了し、すべての端末の登録とこのMacの証明書をリセットします。各端末で古いMacの登録を削除し、新しいQRコードを読み取ってください。")
        }
    }
}
