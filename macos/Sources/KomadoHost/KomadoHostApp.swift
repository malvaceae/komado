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
                .frame(minWidth: 640, minHeight: 420)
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
    private enum Page: Hashable { case overview, permissions, device(UUID) }

    @ObservedObject var model: HostModel
    @State private var page: Page? = .overview
    @State private var deviceToRemove: PairedDevice?
    @State private var confirmRemoval = false
    @State private var confirmInvalidRemoval = false
    @State private var showingPairing = false
    @State private var deviceIDsBeforePairing: Set<UUID>?
    @State private var selectedEndpoint = ""

    var body: some View {
        NavigationSplitView {
            sidebar
                .navigationSplitViewColumnWidth(min: 180, ideal: 210, max: 280)
        } detail: {
            detail
                .safeAreaInset(edge: .top, spacing: 0) { banners }
        }
        .navigationTitle("Komado")
        .navigationSubtitle(model.connectionStatus)
        .toolbar {
            ToolbarItem {
                Button(action: addDevice) { Label("端末を追加", systemImage: "plus") }
                    .disabled(!model.canIssueInvitation)
                    .help(model.addDeviceHelp)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            model.refreshPermissions()
        }
        .onChange(of: model.devices) { devices in
            if case let .device(id) = page, !devices.contains(where: { $0.id == id }) { page = .overview }
            guard let deviceIDsBeforePairing,
                  let added = devices.first(where: { !deviceIDsBeforePairing.contains($0.id) }) else { return }
            showingPairing = false
            page = .device(added.id)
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

    private var missingPermissions: Int {
        (model.screenPermission ? 0 : 1) + (model.accessibilityPermission ? 0 : 1)
    }

    private var sidebar: some View {
        List(selection: $page) {
            Label("このMac", systemImage: "desktopcomputer")
                .tag(Page.overview)
            Label("権限", systemImage: "lock.shield")
                .badge(missingPermissions)
                .tag(Page.permissions)
            Section("端末") {
                ForEach(model.devices, id: \.id) { device in
                    Label(model.displayName(for: device), systemImage: "smartphone")
                        .badge(model.connectedDevice?.id == device.id ? Text("接続中") : nil)
                        .tag(Page.device(device.id))
                }
                if model.listenerState.needsUserAction {
                    Text("登録情報を読み込めません").foregroundStyle(.secondary)
                } else if model.devices.isEmpty {
                    Text("登録された端末はありません").foregroundStyle(.secondary)
                }
            }
        }
        .contextMenu(forSelectionType: Page.self) { pages in
            if let device = device(for: pages.first) {
                if model.connectedDevice?.id == device.id {
                    Button("切断") { Task { await model.disconnectDevice() } }.disabled(model.busy)
                }
                Button("登録を解除…") { requestRemoval(of: device) }.disabled(model.busy)
            }
        }
        .onDeleteCommand {
            if let device = device(for: page) { requestRemoval(of: device) }
        }
    }

    private func device(for page: Page?) -> PairedDevice? {
        guard case let .device(id) = page else { return nil }
        return model.devices.first { $0.id == id }
    }

    @ViewBuilder private var detail: some View {
        switch page {
        case .permissions:
            permissions
        case let .device(id):
            if let device = model.devices.first(where: { $0.id == id }) {
                deviceDetail(device)
            } else {
                overview
            }
        case .overview, nil:
            overview
        }
    }

    @ViewBuilder private var banners: some View {
        if model.hasPendingRestores || model.error != nil {
            VStack(spacing: 8) {
                if let error = model.error { errorBanner(error) }
                if model.hasPendingRestores {
                    banner(symbol: "arrow.uturn.backward.circle.fill", color: .accentColor,
                           text: "共有したウインドウを元のサイズに戻せませんでした。ウインドウを表示してから再試行してください。") {
                        Button("再試行") { model.retryWindowRestoration() }
                            .accessibilityLabel("ウインドウを元のサイズに戻す")
                    }
                }
            }
            .padding([.horizontal, .top], 20)
        }
    }

    private var statusColor: Color {
        if model.connectedDevice != nil || model.ready { return .green }
        if model.listenerState.needsUserAction || model.listenerState == .failed { return .orange }
        return .secondary
    }

    private var sharingDescription: String? {
        guard model.sharingScreen else { return nil }
        let kind = model.sharingApplication ? "アプリ" : model.sharingWindow ? "ウインドウ" : "画面"
        return "\(kind)を共有中：\(model.sharingDisplayName ?? "画面")"
    }

    private var overview: some View {
        Form {
            Section {
                HStack(alignment: .top, spacing: 12) {
                    Circle().fill(statusColor)
                        .frame(width: 10, height: 10)
                        .padding(.top, 5)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(model.connectionStatus).font(.headline)
                        Text(model.connectionDetail)
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer()
                    if model.listenerState.needsUserAction {
                        pairingAccessButton
                    } else if model.canRetryListening {
                        Button("再試行") { Task { await model.start() } }.disabled(model.busy)
                    }
                }
                Toggle("接続を受け付ける", isOn: model.listeningBinding)
                    .disabled(model.busy)
                if let sharingDescription {
                    Label {
                        Text(sharingDescription)
                    } icon: {
                        Image(nsImage: KomadoIcon.sharing)
                    }
                }
                if model.controllingScreen {
                    Label("端末から操作中", systemImage: "cursorarrow.rays")
                }
            }
            if let device = model.connectedDevice {
                Section {
                    LabeledContent {
                        Button("切断") { Task { await model.disconnectDevice() } }
                            .disabled(model.busy)
                    } label: {
                        Label(model.displayName(for: device), systemImage: "smartphone")
                    }
                    Toggle(isOn: $model.allowAudioSharing) {
                        Text(model.audioSharingTitle)
                        if model.audioSharingFailed {
                            Text("音声を共有できませんでした。オンにすると再試行できます。").foregroundStyle(.red)
                        } else if model.sharingWindow {
                            Text("同じアプリのほかのウインドウの音声も含みます。")
                        }
                    }
                    Toggle("クリップボードを共有", isOn: $model.allowClipboardSharing)
                    Toggle(isOn: $model.allowClipboardAutomatic) {
                        Text("クリップボードを自動同期")
                        Text("機密情報が転送される場合があります。")
                    }
                    .disabled(!model.allowClipboardSharing)
                } header: {
                    Text("接続中の端末")
                }
            } else if model.devices.isEmpty && !model.listenerState.needsUserAction {
                Section {
                    LabeledContent {
                        Button("端末を追加…", action: addDevice)
                            .disabled(!model.canIssueInvitation)
                            .help(model.addDeviceHelp)
                    } label: {
                        Text("端末を登録")
                        Text("AndroidのKomadoでQRコードを読み取ると、このMacの画面やアプリを端末から使えます。")
                    }
                }
            }
            if model.hasInvalidDevices {
                Section {
                    LabeledContent {
                        Button("読み込めない登録を削除…") { confirmInvalidRemoval = true }.disabled(model.busy)
                    } label: {
                        Label("一部の端末の登録情報が壊れています", systemImage: "exclamationmark.triangle.fill")
                            .symbolRenderingMode(.multicolor)
                    }
                }
            }
            if missingPermissions > 0 {
                Section {
                    LabeledContent {
                        Button("権限を確認") { page = .permissions }
                    } label: {
                        Label("許可されていない権限があります", systemImage: "exclamationmark.triangle.fill")
                            .symbolRenderingMode(.multicolor)
                    }
                }
            }
        }
        .formStyle(.grouped)
        .toggleStyle(.switch)
    }

    private var permissions: some View {
        Form {
            Section {
                permissionRow("画面収録", symbol: "rectangle.on.rectangle", description: "端末に画面やウインドウを表示", allowed: model.screenPermission) {
                    model.requestScreenPermission()
                } openSettings: {
                    Self.openPrivacySettings("Privacy_ScreenCapture")
                }
                permissionRow("アクセシビリティ", symbol: "accessibility", description: "端末からMacを操作", allowed: model.accessibilityPermission) {
                    model.requestAccessibilityPermission()
                } openSettings: {
                    Self.openPrivacySettings("Privacy_Accessibility")
                }
            } footer: {
                if missingPermissions > 0 {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("システム設定の「プライバシーとセキュリティ」でKomadoを許可できます。")
                        if !model.screenPermission {
                            Text("画面収録を許可しても「未許可」のままなら、Komadoを終了して開き直してください。")
                        }
                    }
                    .font(.caption).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
        .formStyle(.grouped)
    }

    private func deviceDetail(_ device: PairedDevice) -> some View {
        let connected = model.connectedDevice?.id == device.id
        return Form {
            Section {
                HStack(spacing: 12) {
                    Image(systemName: "smartphone")
                        .font(.largeTitle)
                        .foregroundStyle(connected ? Color.green : Color.secondary)
                        .frame(width: 44)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.displayName(for: device)).font(.title3.bold())
                        Text(connected ? "接続中" : "未接続").foregroundStyle(.secondary)
                    }
                    Spacer()
                    if connected {
                        Button("切断") { Task { await model.disconnectDevice() } }
                            .disabled(model.busy)
                    }
                }
                .padding(.vertical, 4)
                LabeledContent("最終接続") {
                    if connected {
                        Text("現在")
                    } else if let date = model.lastConnections[device.id] {
                        Text(date.formatted(date: .abbreviated, time: .shortened))
                    } else {
                        Text("なし")
                    }
                }
                if connected {
                    LabeledContent("音声とクリップボードの共有") {
                        Button("このMacを表示") { page = .overview }
                    }
                }
            }
            Section {
                LabeledContent {
                    Button("登録を解除…", role: .destructive) { requestRemoval(of: device) }
                        .disabled(model.busy)
                } label: {
                    Text("登録を解除")
                    Text("この端末からは、もう一度登録するまで接続できません。")
                }
            }
        }
        .formStyle(.grouped)
    }

    private func banner<Actions: View>(symbol: String, color: Color, text: String,
                                       @ViewBuilder actions: () -> Actions) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Image(systemName: symbol)
                .foregroundStyle(color)
                .accessibilityHidden(true)
            Text(text)
                .fixedSize(horizontal: false, vertical: true)
            Spacer()
            actions()
        }
        .padding(10)
        .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
    }

    private func errorBanner(_ error: HostError) -> some View {
        banner(symbol: "exclamationmark.triangle.fill", color: .yellow, text: error.rawValue) {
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
    }

    private static func openPrivacySettings(_ anchor: String) {
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?\(anchor)") else { return }
        NSWorkspace.shared.open(url)
    }

    private func permissionRow(_ title: String, symbol: String, description: String, allowed: Bool,
                               request: @escaping () -> Void, openSettings: @escaping () -> Void) -> some View {
        LabeledContent {
            if allowed {
                Label("許可済み", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.secondary)
            } else {
                HStack {
                    Button("システム設定を開く", action: openSettings)
                        .accessibilityLabel("\(title)の設定を開く")
                    Button("許可を求める…", action: request)
                        .accessibilityLabel("\(title)の許可を求める")
                }
            }
        } label: {
            Label {
                Text(title)
                Text(description)
            } icon: {
                Image(systemName: symbol)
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

    private func requestRemoval(of device: PairedDevice) {
        guard !model.busy else { return }
        deviceToRemove = device
        confirmRemoval = true
    }

    private func addDevice() {
        deviceIDsBeforePairing = Set(model.devices.map(\.id))
        showingPairing = true
        Task { await model.issueInvitation() }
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
