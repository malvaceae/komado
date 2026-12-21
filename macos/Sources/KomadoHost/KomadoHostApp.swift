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
        .windowToolbarStyle(.unified(showsTitle: false))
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
        if let device = model.connectedDevice {
            Toggle(model.audioSharingTitle, isOn: model.preferenceBinding(\.audio, for: device.id))
            Toggle("クリップボードを共有", isOn: model.preferenceBinding(\.clipboard, for: device.id))
            Toggle("クリップボードを自動同期", isOn: model.preferenceBinding(\.clipboardAutomatic, for: device.id))
                .disabled(!model.sharingPreferences(for: device.id).clipboard)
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

    func preferenceBinding(_ keyPath: WritableKeyPath<SharingPreferences, Bool>, for id: UUID) -> Binding<Bool> {
        Binding(get: { self.sharingPreferences(for: id)[keyPath: keyPath] }, set: { enabled in
            var preferences = self.sharingPreferences(for: id)
            preferences[keyPath: keyPath] = enabled
            self.setSharingPreferences(preferences, for: id)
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
    @State private var selectedDevice: UUID?
    @State private var deviceToRemove: PairedDevice?
    @State private var confirmRemoval = false
    @State private var confirmInvalidRemoval = false
    @State private var showingPairing = false
    @State private var deviceIDsBeforePairing: Set<UUID>?
    @State private var selectedEndpoint = ""

    var body: some View {
        // 端末の一覧と追加はサイドバーにしかないため、隠せないようにする。
        NavigationSplitView(columnVisibility: .constant(.all)) {
            sidebar
                .navigationSplitViewColumnWidth(min: 200, ideal: 230, max: 300)
                .removingSidebarToggle()
        } detail: {
            detail
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .safeAreaInset(edge: .top, spacing: 0) { notices }
        }
        .toolbar {
            ToolbarItem(placement: .navigation) { listeningControl }
        }
        .onAppear(perform: selectDefaultDevice)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            model.refreshPermissions()
        }
        .onChange(of: model.devices) { devices in
            if let deviceIDsBeforePairing,
               let added = devices.first(where: { !deviceIDsBeforePairing.contains($0.id) }) {
                showingPairing = false
                selectedDevice = added.id
            } else {
                selectDefaultDevice()
            }
        }
        .onChange(of: model.connectedDevice) { device in
            guard let device else { return }
            showingPairing = false
            selectedDevice = device.id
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

    private func selectDefaultDevice() {
        if let selectedDevice, model.devices.contains(where: { $0.id == selectedDevice }) { return }
        selectedDevice = model.connectedDevice?.id ?? model.devices.first?.id
    }

    private var statusColor: Color {
        if model.connectedDevice != nil || model.ready { return .green }
        if model.listenerState.needsUserAction || model.listenerState == .failed { return .orange }
        return .secondary
    }

    private var listeningControl: some View {
        HStack(spacing: 10) {
            Toggle("接続を受け付ける", isOn: model.listeningBinding)
                .toggleStyle(.switch)
                .labelsHidden()
                .disabled(model.busy)
                .help("接続を受け付ける")
            VStack(alignment: .leading, spacing: 0) {
                Text(Self.computerName).font(.headline)
                HStack(spacing: 4) {
                    Circle().fill(statusColor).frame(width: 7, height: 7)
                    Text(model.connectionStatus)
                }
                .font(.subheadline).foregroundStyle(.secondary)
            }
            .accessibilityElement(children: .combine)
        }
        .padding(.horizontal, 6)
    }

    private static var computerName: String {
        SCDynamicStoreCopyComputerName(nil, nil) as String? ?? "Mac"
    }

    private var missingPermissions: Bool { !model.screenPermission || !model.accessibilityPermission }

    private var sidebar: some View {
        List(selection: $selectedDevice) {
            Section("登録済みの端末") {
                ForEach(model.devices, id: \.id) { device in
                    deviceRow(device).tag(device.id)
                }
            }
        }
        .contextMenu(forSelectionType: UUID.self) { ids in
            if let device = device(ids.first) {
                if model.connectedDevice?.id == device.id {
                    Button("切断") { Task { await model.disconnectDevice() } }.disabled(model.busy)
                }
                Button("登録を解除…") { requestRemoval(of: device) }.disabled(model.busy)
            }
        }
        .onDeleteCommand {
            if let device = device(selectedDevice) { requestRemoval(of: device) }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            HStack {
                Button(action: addDevice) { Label("端末を追加…", systemImage: "plus") }
                    .buttonStyle(.borderless)
                    .disabled(!model.canIssueInvitation)
                    .help(model.addDeviceHelp)
                Spacer()
            }
            .padding(12)
        }
    }

    private func device(_ id: UUID?) -> PairedDevice? {
        model.devices.first { $0.id == id }
    }

    private func deviceRow(_ device: PairedDevice) -> some View {
        let connected = model.connectedDevice?.id == device.id
        return Label {
            VStack(alignment: .leading, spacing: 1) {
                Text(model.displayName(for: device))
                Text(lastConnectionText(device, connected: connected))
                    .font(.caption).foregroundStyle(.secondary)
            }
        } icon: {
            Image(systemName: "smartphone")
                .foregroundStyle(connected ? Color.green : Color.secondary)
        }
        .padding(.vertical, 2)
    }

    private func lastConnectionText(_ device: PairedDevice, connected: Bool) -> String {
        if connected { return "接続中" }
        guard let date = model.lastConnections[device.id] else { return "未接続" }
        return "最終接続：\(date.formatted(date: .abbreviated, time: .shortened))"
    }

    @ViewBuilder private var detail: some View {
        if let device = device(selectedDevice) {
            deviceDetail(device)
        } else if model.listenerState.needsUserAction {
            emptyState(symbol: "key", title: model.connectionStatus, message: model.connectionDetail) {
                pairingAccessButton.controlSize(.large)
            }
        } else if model.devices.isEmpty {
            emptyState(symbol: "smartphone", title: "端末を登録してください",
                       message: "AndroidのKomadoでQRコードを読み取ると、このMacの画面やアプリを端末から使えます。") {
                Button("端末を追加…", action: addDevice)
                    .controlSize(.large)
                    .disabled(!model.canIssueInvitation)
                if !model.canIssueInvitation {
                    Text(model.addDeviceHelp).font(.callout).foregroundStyle(.secondary)
                }
            }
        } else {
            emptyState(symbol: "smartphone", title: "端末を選択してください", message: "") { EmptyView() }
        }
    }

    private func emptyState<Actions: View>(symbol: String, title: String, message: String,
                                           @ViewBuilder actions: () -> Actions) -> some View {
        VStack(spacing: 12) {
            Image(systemName: symbol)
                .font(.system(size: 40))
                .foregroundStyle(.tertiary)
                .accessibilityHidden(true)
            Text(title).font(.title3.bold())
            if !message.isEmpty {
                Text(message)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 360)
            }
            actions()
        }
        .padding(24)
    }

    @ViewBuilder private var notices: some View {
        // 端末を表示できないときは、中央の表示で対処を示す。
        let listenerNeedsAction = model.canRetryListening
            || (model.listenerState.needsUserAction && device(selectedDevice) != nil)
        if listenerNeedsAction || model.error != nil || model.hasPendingRestores || model.hasInvalidDevices || missingPermissions {
            VStack(spacing: 8) {
                if listenerNeedsAction {
                    notice(symbol: "exclamationmark.triangle.fill", color: .orange,
                           title: model.connectionStatus, message: model.connectionDetail) {
                        if model.listenerState.needsUserAction {
                            pairingAccessButton
                        } else {
                            Button("再試行") { Task { await model.start() } }.disabled(model.busy)
                        }
                    }
                }
                if let error = model.error { errorNotice(error) }
                if model.hasPendingRestores {
                    notice(symbol: "arrow.uturn.backward.circle.fill", color: .accentColor,
                           title: "ウインドウを元のサイズに戻せませんでした",
                           message: "共有したウインドウを表示してから再試行してください。") {
                        Button("再試行") { model.retryWindowRestoration() }
                            .accessibilityLabel("ウインドウを元のサイズに戻す")
                    }
                }
                if model.hasInvalidDevices {
                    notice(symbol: "exclamationmark.triangle.fill", color: .orange,
                           title: "一部の端末の登録情報が壊れています",
                           message: "読み込めない登録を削除して、その端末をもう一度登録してください。") {
                        Button("削除…") { confirmInvalidRemoval = true }.disabled(model.busy)
                    }
                }
                if missingPermissions { permissionNotice }
            }
            .padding([.horizontal, .top], 20)
        }
    }

    private var permissionNotice: some View {
        let screen = !model.screenPermission
        let accessibility = !model.accessibilityPermission
        let names = [screen ? "画面収録" : nil, accessibility ? "アクセシビリティ" : nil].compactMap { $0 }
        let message = screen && accessibility ? "端末に画面を表示し、端末からMacを操作するために必要です。"
            : screen ? "端末に画面やウインドウを表示するために必要です。画面収録を許可しても変わらないときは、Komadoを終了して開き直してください。"
            : "端末からMacを操作するために必要です。"
        return notice(symbol: "lock.fill", color: .orange,
                      title: "\(names.joined(separator: "と"))の許可が必要です", message: message) {
            Button("システム設定を開く") {
                if screen { model.requestScreenPermission() } else { model.requestAccessibilityPermission() }
                PrivacySettings.open(screen ? .screenCapture : .accessibility)
            }
        }
    }

    private func notice<Actions: View>(symbol: String, color: Color, title: String, message: String,
                                       @ViewBuilder actions: () -> Actions) -> some View {
        HStack(alignment: .center, spacing: 10) {
            Image(systemName: symbol)
                .font(.title3)
                .foregroundStyle(color)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.headline)
                Text(message)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 8)
            actions()
        }
        .padding(12)
        .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 10))
    }

    private func errorNotice(_ error: HostError) -> some View {
        HStack(alignment: .center, spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.title3)
                .foregroundStyle(.yellow)
                .accessibilityHidden(true)
            Text(error.rawValue)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 8)
            switch error {
            case .screenPermission, .capture:
                if !model.screenPermission {
                    Button("画面収録の設定を開く") { PrivacySettings.open(.screenCapture) }
                }
            case .accessibilityPermission:
                Button("アクセシビリティの設定を開く") { PrivacySettings.open(.accessibility) }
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
        .padding(12)
        .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 10))
    }

    private var sharingDescription: String? {
        guard model.sharingScreen else { return nil }
        let kind = model.sharingApplication ? "アプリ" : model.sharingWindow ? "ウインドウ" : "画面"
        return "\(kind)を共有中：\(model.sharingDisplayName ?? "画面")"
    }

    private func deviceDetail(_ device: PairedDevice) -> some View {
        let connected = model.connectedDevice?.id == device.id
        return Form {
            Section {
                HStack(spacing: 12) {
                    Image(systemName: "smartphone")
                        .font(.system(size: 28))
                        .foregroundStyle(connected ? Color.green : Color.secondary)
                        .frame(width: 40)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.displayName(for: device)).font(.title3.bold())
                        Text(lastConnectionText(device, connected: connected)).foregroundStyle(.secondary)
                    }
                    Spacer()
                    if connected {
                        Button("切断") { Task { await model.disconnectDevice() } }
                            .disabled(model.busy)
                    }
                }
                .padding(.vertical, 4)
            }
            if connected {
                Section("接続中") {
                    LabeledContent("表示中") {
                        Text(sharingDescription ?? "表示対象の選択待ち")
                    }
                    if model.controllingScreen {
                        LabeledContent("操作") { Text("端末から操作中") }
                    }
                }
            }
            Section {
                Toggle(isOn: model.preferenceBinding(\.audio, for: device.id)) {
                    Text("音声を共有")
                    if connected && model.audioSharingFailed {
                        Text("音声を共有できませんでした。オフにしてからもう一度オンにすると再試行できます。").foregroundStyle(.red)
                    } else {
                        Text("画面全体ではMacの音声、アプリやウインドウではそのアプリの音声を送ります。")
                    }
                }
                Toggle(isOn: model.preferenceBinding(\.clipboard, for: device.id)) {
                    Text("クリップボードを共有")
                    if connected && model.sharingScreen && !model.controllingScreen {
                        Text("表示だけの共有中は使えません。")
                    } else {
                        Text("端末から「Macへコピー」「Macからコピー」を使えます。")
                    }
                }
                Toggle(isOn: model.preferenceBinding(\.clipboardAutomatic, for: device.id)) {
                    Text("クリップボードを自動同期")
                    Text("コピーした内容を自動で送ります。機密情報が転送される場合があります。")
                }
                .disabled(!model.sharingPreferences(for: device.id).clipboard)
            } header: {
                Text("共有の許可")
            } footer: {
                Text("この端末が接続したときに使います。接続中に変えると、すぐに反映します。")
                    .font(.caption).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            Section {
                LabeledContent {
                    Button("登録を解除…") { requestRemoval(of: device) }
                        .disabled(model.busy)
                } label: {
                    Text("登録を解除")
                    Text("この端末からは、もう一度登録するまで接続できません。")
                }
            }
        }
        .formStyle(.grouped)
        .toggleStyle(.switch)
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
        VStack(spacing: 20) {
            VStack(alignment: .leading, spacing: 6) {
                Text("端末を追加").font(.title2.bold())
                Text("接続する端末のKomadoでQRコードを読み取ってください。信頼できる端末だけで読み取ってください。")
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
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
            // 状態が変わってもシートの高さが変わらないよう、QRコードの枠と期限の行を常に同じ大きさで置く。
            VStack(spacing: 10) {
                pairingCode
                    .frame(width: 256, height: 256)
                pairingCodeCaption
                    .font(.callout).foregroundStyle(.secondary)
                    .monospacedDigit()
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
        .frame(width: 420)
    }

    private var pairingEndpoint: PairingEndpoint? {
        model.pairingEndpoints.first(where: { $0.id == selectedEndpoint }) ?? model.pairingEndpoints.first
    }

    @ViewBuilder
    private var pairingCode: some View {
        if model.pairingSession != nil {
            ProgressView("端末を登録しています…")
        } else if !model.ready {
            pairingCodeMessage(model.connectionDetail)
        } else if let invitation = model.invitation, let fingerprint = model.fingerprint, let endpoint = pairingEndpoint {
            PairingQRCodeImage(invitation: invitation, endpoint: endpoint, fingerprint: fingerprint)
        } else if model.busy {
            ProgressView("QRコードを作成しています…")
        } else if model.error == .invitation || model.invitation != nil {
            pairingCodeMessage("QRコードを作成できませんでした。")
        } else {
            pairingCodeMessage("QRコードは使用済みか、有効期限が切れています。「QRコードを再発行」を押してください。")
        }
    }

    private func pairingCodeMessage(_ text: String) -> some View {
        Text(text)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
    }

    @ViewBuilder
    private var pairingCodeCaption: some View {
        if model.pairingSession == nil, model.ready, model.invitation != nil, let expiresAt = model.invitationExpiresAt {
            TimelineView(.periodic(from: .now, by: 1)) { context in
                let remaining = max(0, Int(expiresAt.timeIntervalSince(context.date).rounded(.up)))
                Text("有効期限まで残り\(remaining / 60)分\(String(format: "%02d", remaining % 60))秒")
            }
        } else {
            // 期限を出さないときも1行分の高さを保つ。
            Text(" ")
        }
    }
}

private extension View {
    @ViewBuilder
    func removingSidebarToggle() -> some View {
        if #available(macOS 14.0, *) {
            toolbar(removing: .sidebarToggle)
        } else {
            self
        }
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

private enum PrivacySettings {
    enum Pane: String {
        case screenCapture = "Privacy_ScreenCapture"
        case accessibility = "Privacy_Accessibility"
    }

    static func open(_ pane: Pane) {
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?\(pane.rawValue)") else { return }
        NSWorkspace.shared.open(url)
    }
}

private struct PermissionRow: View {
    let title: String
    let symbol: String
    let description: String
    let allowed: Bool
    let pane: PrivacySettings.Pane
    let request: () -> Void

    var body: some View {
        LabeledContent {
            if allowed {
                Label("許可済み", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.secondary)
            } else {
                Button("システム設定を開く") {
                    request()
                    PrivacySettings.open(pane)
                }
                .accessibilityLabel("\(title)の設定を開く")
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
                PermissionRow(title: "画面収録", symbol: "rectangle.on.rectangle", description: "端末に画面やウインドウを表示",
                              allowed: model.screenPermission, pane: .screenCapture) { model.requestScreenPermission() }
                PermissionRow(title: "アクセシビリティ", symbol: "accessibility", description: "端末からMacを操作",
                              allowed: model.accessibilityPermission, pane: .accessibility) { model.requestAccessibilityPermission() }
            } header: {
                Text("権限")
            } footer: {
                if !model.screenPermission {
                    Text("画面収録を許可しても「未許可」のままなら、Komadoを終了して開き直してください。")
                        .font(.caption).foregroundStyle(.secondary)
                }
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
            model.refreshPermissions()
            // メニューバーのアプリは前面にならないため、設定ウインドウを開いたときに前面に出す。
            NSApp.activate(ignoringOtherApps: true)
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            loginItem.refresh()
            model.refreshPermissions()
        }
        .alert("登録をリセットしますか？", isPresented: $confirmPairingReset) {
            Button("キャンセル", role: .cancel) { }
            Button("リセット", role: .destructive) { Task { await model.resetPairing() } }
        } message: {
            Text("接続を終了し、すべての端末の登録とこのMacの証明書をリセットします。各端末で古いMacの登録を削除し、新しいQRコードを読み取ってください。")
        }
    }
}
