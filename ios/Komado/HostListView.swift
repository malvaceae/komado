import SwiftUI

struct HostListView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.scenePhase) private var scenePhase
    @State private var columns: NavigationSplitViewVisibility = .all
    @State private var sessionFullscreen: Bool?
    @State private var folded = false
    @State private var details: HostRecord?
    @State private var removing: HostRecord?
    @State private var discarding: HostRecord?
    @State private var removingInvalid: Bool?

    var body: some View {
        registrationDialogs(hostDialogs(navigation))
    }

    private var compactColumn: Binding<NavigationSplitViewColumn> {
        Binding {
            model.selected == nil ? .sidebar : .detail
        } set: { column in
            if column == .sidebar, sizeClass == .compact, model.session?.activeTarget == nil {
                model.selected = nil
            }
        }
    }

    private var navigation: some View {
        let hideSidebar = sessionFullscreen == true || (folded && sessionFullscreen != nil)
        return NavigationSplitView(columnVisibility: hideSidebar ? .constant(.detailOnly) : $columns,
                                   preferredCompactColumn: compactColumn) {
            sidebar
        } detail: {
            if let session = model.session {
                NavigationStack { CatalogView(session: session) }
                    .id(session.host.id)
            } else {
                ContentUnavailableView("Macを選択", systemImage: "desktopcomputer")
            }
        }
        .statusBarHidden(sessionFullscreen == true)
        .persistentSystemOverlays(sessionFullscreen == true ? .hidden : .automatic)
        .onPreferenceChange(SessionFullscreenKey.self) { sessionFullscreen = $0 }
        .onGeometryChange(for: Bool.self) { $0.foldFrame != nil } action: { folded = $0 }
        .sheet(isPresented: Binding(get: { model.scanning }, set: { if !$0 { model.cancelScan() } })) {
            PairingScannerView { invitation in model.handleScan(invitation) }
        }
        .sheet(item: $details) { host in
            HostDetailsView(host: host)
        }
        .onChange(of: model.selected) { _, selected in
            if selected == nil { refreshList() } else { model.session?.connectAndLoad() }
        }
        .onChange(of: scenePhase) { _, phase in
            model.session?.handleScene(phase)
            guard phase == .active else { return }
            refreshList()
            model.continueAfterSettings()
        }
    }

    private func registrationDialogs(_ content: some View) -> some View {
        content
        .confirmationDialog("Macの登録を置き換えますか？", isPresented: Binding(
            get: { model.state == .confirmReplacement },
            set: { if !$0, model.state == .confirmReplacement { model.acknowledge() } }
        ), titleVisibility: .visible) {
            Button("置き換える", role: .destructive) { model.confirmReplacement() }
            Button("キャンセル", role: .cancel) { model.acknowledge() }
        } message: {
            if let original = model.replacingHost, let scanned = model.scannedInvitation {
                Text("登録済みのMacと確認情報が異なります。別のMacのQRコードを読み取った可能性があります。\n\n登録済み\n\(original.name)\n\(original.displayAddress)\n\n読み取ったMac\n\(scanned.name)\n\(HostEndpoint(address: scanned.host, port: scanned.port).displayAddress)\n\n置き換えると、元の登録では接続できなくなります。")
            }
        }
        .alert(failureTitle, isPresented: Binding(
            get: { failure != nil },
            set: { if !$0, failure != nil { model.acknowledge() } }
        ), presenting: failure) { failure in
            switch failure {
            case .networkPermissionRequired:
                Button("設定を開く") { openSettings() }
                Button("キャンセル", role: .cancel) { model.acknowledge() }
            case .connectionUnavailable, .verificationFailed:
                Button("接続し直す") { model.retry() }
                Button("キャンセル", role: .cancel) { model.acknowledge() }
            case .macUpdateRequired, .deviceUpdateRequired:
                Button("閉じる", role: .cancel) { model.acknowledge() }
            default:
                Button("QRコード読み取り") { model.rescan() }
                Button("キャンセル", role: .cancel) { model.acknowledge() }
            }
        } message: { failure in
            Text(failureMessage(failure))
        }
        .alert(resultTitle ?? "", isPresented: Binding(
            get: { resultTitle != nil },
            set: { if !$0, resultTitle != nil { model.acknowledge() } }
        )) {
            Button("OK", role: .cancel) { model.acknowledge() }
        }
    }

    private func hostDialogs(_ content: some View) -> some View {
        content
        .alert("登録解除の確認", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
               presenting: removing) { host in
            Button("登録を解除", role: .destructive) { model.remove(host) }
            Button("キャンセル", role: .cancel) {}
        } message: { host in
            Text("この端末から\(registrationLabel(host))の登録情報を削除します。Macの端末一覧からも外すには、Macでこの端末の登録を解除してください。")
        }
        .confirmationDialog("未確認の登録を取り消しますか？", isPresented: Binding(
            get: { discarding != nil },
            set: { if !$0 { discarding = nil } }
        ), titleVisibility: .visible, presenting: discarding) { pending in
            Button("登録を取り消す", role: .destructive) { model.discardPending(pending) }
            Button("キャンセル", role: .cancel) {}
        } message: { pending in
            Text("この端末に保存した未確認の登録を削除します。\(pending.name)の端末一覧にこの端末 (ID \(pending.registrationCode)) が残っている場合は、Macでも登録を解除してください。")
        }
        .confirmationDialog("読み込めない登録を削除", isPresented: Binding(
            get: { removingInvalid != nil },
            set: { if !$0 { removingInvalid = nil } }
        ), titleVisibility: .visible, presenting: removingInvalid) { damaged in
            Button("登録を解除", role: .destructive) { model.removeInvalid(damaged: damaged) }
            Button("キャンセル", role: .cancel) {}
        } message: { damaged in
            Text(damaged
                 ? "この端末のMacの登録情報をすべて削除します。接続するにはMacをもう一度登録してください。"
                 : "正常なMacの登録は残ります。削除したMacはもう一度登録してください。")
        }
    }

    private var failure: AppModel.RegistrationState? {
        switch model.state {
        case .networkPermissionRequired, .connectionUnavailable, .verificationFailed, .failed,
             .macUpdateRequired, .deviceUpdateRequired: model.state
        default: nil
        }
    }

    private var failureTitle: String {
        model.verifying ? "登録を確認できません" : "Macを登録できません"
    }

    private func failureMessage(_ state: AppModel.RegistrationState) -> String {
        switch state {
        case .networkPermissionRequired: "設定でKomadoの「ローカルネットワーク」をオンにしてKomadoに戻ると、登録を続けます。"
        case .connectionUnavailable: "Macで「接続を受け付ける」がオンになっているか、Macに接続できるネットワークにいるか確認してください。"
        case .verificationFailed: "確認できない場合は未確認の登録を取り消し、MacでQRコードを再発行してください。"
        case .macUpdateRequired: "MacのKomadoが古いため接続できません。MacのKomadoを最新版に更新してください。"
        case .deviceUpdateRequired: "この端末のKomadoが古いためMacに接続できません。Komadoを最新版に更新してください。"
        default: "MacでQRコードを再発行してから読み取ってください。"
        }
    }

    private var resultTitle: String? {
        switch model.state {
        case .registered: "登録しました。"
        case .alreadyRegistered: "このMacは登録済みです。"
        case .removeFailed: "登録を解除できませんでした。"
        default: nil
        }
    }

    private func refreshList() {
        model.refresh()
        model.retryKeyCleanup()
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) {
            UIApplication.shared.open(url)
        }
    }

    private var sidebar: some View {
        Group {
            if model.records.unreadable {
                ContentUnavailableView {
                    Label("登録情報を読み込めませんでした。時間をおいてもう一度お試しください。", systemImage: "exclamationmark.triangle")
                } actions: {
                    Button("再読み込み") { refreshList() }
                }
            } else if model.records.damaged {
                damaged
            } else if model.records.hosts.isEmpty && model.records.pending == nil && !model.records.hasInvalidEntries && !model.busy {
                empty
            } else {
                list
            }
        }
        .navigationTitle("Macを選択")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button("Macを追加") { model.startScan() }
                    .disabled(model.busy || model.records.pending != nil || model.records.damaged || model.records.unreadable)
            }
        }
    }

    private var empty: some View {
        ContentUnavailableView {
            Label("Macが登録されていません。", systemImage: "desktopcomputer")
        } description: {
            VStack(alignment: .leading, spacing: 8) {
                Text("1. MacでKomadoを起動し、メニューバーのKomadoから「Komadoを開く」を選びます。")
                Text("2. 「端末を追加」を選ぶと、QRコードが表示されます。")
                Text("3. この端末で「Macを追加」を選び、QRコードを読み取ります。")
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        } actions: {
            Button("Macを追加") { model.startScan() }
                .buttonStyle(.borderedProminent)
        }
    }

    private var damaged: some View {
        ContentUnavailableView {
            Label("登録情報が壊れているため、Macの一覧を読み込めません。", systemImage: "exclamationmark.triangle")
        } actions: {
            Button("読み込めない登録を削除", role: .destructive) { removingInvalid = true }
                .disabled(model.busy)
        }
    }

    private var list: some View {
        List {
            if model.busy {
                Section {
                    if model.state == .removing {
                        ProgressView()
                    } else {
                        ProgressView(model.verifying ? "Macの登録を確認しています…" : "Macを登録しています…")
                    }
                }
            }
            if model.records.hasInvalidEntries {
                Section {
                    Text("一部のMacの登録情報が壊れています。")
                    Button("読み込めない登録を削除", role: .destructive) { removingInvalid = false }
                        .disabled(model.busy)
                }
            }
            if model.keyCleanupFailed, !model.records.hasInvalidEntries {
                Section {
                    Text("不要になった登録用の鍵を削除できませんでした。")
                    Button("鍵の削除を再試行") { model.retryKeyCleanup() }
                }
            }
            if let pending = model.records.pending, !model.busy {
                Section {
                    Text("\(pending.name) (\(pending.displayAddress)) の登録結果を確認できません。Macに接続して登録を確認してください。")
                    Button("登録を確認") { model.verify(pending) }
                    Button("登録を取り消す", role: .destructive) { discarding = pending }
                }
            }
            Section {
                ForEach(model.records.hosts) { host in
                    HStack {
                        Button {
                            model.selected = host
                        } label: {
                            HStack(spacing: 12) {
                                Image(systemName: "desktopcomputer")
                                    .font(.title3)
                                    .foregroundStyle(Color.accentColor)
                                    .frame(width: 44, height: 44)
                                    .background(Color.accentColor.opacity(0.15), in: RoundedRectangle(cornerRadius: 10))
                                VStack(alignment: .leading) {
                                    Text(host.name)
                                    Text(subtitle(host)).font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer(minLength: 0)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .tint(.primary)
                        Menu {
                            Button("詳細") { details = host }
                            Button("登録を解除", role: .destructive) { removing = host }
                                .disabled(model.records.pending?.id == host.id)
                        } label: {
                            Image(systemName: "ellipsis.circle")
                                .imageScale(.large)
                                .frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("\(host.name)の操作")
                    }
                    .disabled(model.busy)
                    .swipeActions {
                        if !model.busy {
                            if model.records.pending?.id != host.id {
                                Button("登録を解除", role: .destructive) { removing = host }
                            }
                            Button("詳細") { details = host }
                        }
                    }
                    .contextMenu {
                        if !model.busy {
                            Button("詳細") { details = host }
                            Button("登録を解除", role: .destructive) { removing = host }
                                .disabled(model.records.pending?.id == host.id)
                        }
                    }
                }
            } header: {
                HStack {
                    Text("登録済み")
                    Spacer()
                    Text("\(model.records.hosts.count)台")
                }
            }
        }
    }

    private func isDuplicate(_ host: HostRecord) -> Bool {
        model.records.hosts.contains { $0.id != host.id && $0.name == host.name }
    }

    private func registrationLabel(_ host: HostRecord) -> String {
        isDuplicate(host) ? "\(host.name) (\(host.displayAddress)・\(host.registrationCode))" : host.name
    }

    private func subtitle(_ host: HostRecord) -> String {
        if isDuplicate(host) {
            return "\(host.displayAddress)・\(host.registrationCode)"
        }
        if let date = host.lastConnectedAt {
            return "最終接続：\(date.formatted(date: .abbreviated, time: .shortened))"
        }
        return "登録済み"
    }
}

struct HostDetailsView: View {
    let host: HostRecord
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                LabeledContent("接続先", value: host.endpoint.displayAddress)
                if let endpoint = host.lastConnectedEndpoint {
                    LabeledContent("最終接続先", value: endpoint.displayAddress)
                }
                if let date = host.lastConnectedAt {
                    LabeledContent("最終接続", value: date.formatted(date: .abbreviated, time: .shortened))
                }
                LabeledContent("端末ID", value: host.registrationCode)
            }
            .navigationTitle(host.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる") { dismiss() } } }
        }
    }
}
