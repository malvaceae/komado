import SwiftUI
import KomadoProtocol

struct CatalogView: View {
    let host: HostRecord
    @EnvironmentObject private var model: AppModel
    @StateObject private var session: SessionModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var query = ""
    @State private var launchPresented = false
    @State private var closeWindow: WindowInfo?

    init(host: HostRecord) {
        self.host = host
        _session = StateObject(wrappedValue: SessionModel(host: host))
    }

    var body: some View {
        Group {
            if let ended = session.ended {
                endedView(ended)
            } else if let target = session.activeTarget {
                SessionView(session: session, target: target)
            } else {
                catalog
            }
        }
        .navigationTitle(host.name)
        .navigationBarTitleDisplayMode(.inline)
        .task { await session.connectAndLoad() }
        .onChange(of: scenePhase) { _, phase in
            Task { await session.handleScene(phase) }
        }
        .onDisappear { session.close() }
        .overlay(alignment: .bottom) {
            if let toast = session.toast, session.activeTarget == nil {
                ToastView(text: toast) { session.toast = nil }
            }
        }
    }

    private func endedView(_ ended: SessionEnd) -> some View {
        ContentUnavailableView {
            if ended.failed {
                Label(ended.message, systemImage: "exclamationmark.triangle")
            } else {
                Text(ended.message)
            }
        } description: {
            if ended.textUnconfirmed, ended.message != SessionModel.textUnconfirmedMessage {
                Text(SessionModel.textUnconfirmedMessage)
            }
        } actions: {
            Button(ended.action.label) { recover(ended.action) }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            if let alternative = ended.action.alternative {
                Button(alternative.label) { recover(alternative) }
            }
        }
    }

    private func recover(_ action: Recovery) {
        switch action {
        case .returnToMacs: model.selected = nil
        case .reregister: model.reregister(host)
        default: session.perform(action)
        }
    }

    private var catalog: some View {
        List {
            if session.loading {
                Section {
                    ProgressView(session.status)
                    if session.reconnectWaiting {
                        Button("接続し直す") { session.reconnectNow() }
                    }
                }
            }
            if session.notice != nil || session.catalogUnavailable {
                Section {
                    if let notice = session.notice { Text(notice) }
                    if let window = session.failedWindow, !window.onScreen {
                        Button("映像だけを開く") { session.retryViewOnly() }
                            .disabled(session.loading)
                    }
                    if session.catalogUnavailable {
                        Text("Macから一覧を取得できませんでした。")
                        Button("再読み込み") { Task { await session.reloadCatalog() } }
                            .disabled(session.loading)
                    }
                }
            }
            if query.isEmpty {
                Section("画面") {
                    if session.displays.isEmpty {
                        Button("画面全体") { session.open(.desktop) }
                            .tint(.primary)
                            .disabled(session.loading)
                    } else {
                        ForEach(session.displays, id: \.id) { display in
                            Button {
                                session.open(.display(display))
                            } label: {
                                Label {
                                    VStack(alignment: .leading) {
                                        Text(display.name)
                                        Text("\(display.width) × \(display.height)").font(.caption).foregroundStyle(.secondary)
                                    }
                                } icon: {
                                    Image(systemName: "desktopcomputer").foregroundStyle(Color.accentColor)
                                }
                            }
                            .tint(.primary)
                            .disabled(session.loading)
                        }
                    }
                }
            }
            if !session.catalogUnavailable {
            Section("アプリ") {
                if filteredWindows.isEmpty && !session.loading {
                    Text("一致するアプリがありません。")
                        .foregroundStyle(.secondary)
                }
                ForEach(filteredWindows, id: \.id) { window in
                    HStack {
                        Button {
                            session.open(.window(window))
                        } label: {
                            HStack {
                                icon(for: window)
                                VStack(alignment: .leading) {
                                    Text(window.application)
                                    Text(windowLabel(window)).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                                }
                                Spacer(minLength: 0)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .tint(.primary)
                        Menu {
                            windowActions(window)
                        } label: {
                            Image(systemName: "ellipsis.circle")
                                .imageScale(.large)
                                .frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("\(window.application)の「\(windowLabel(window))」を操作")
                    }
                    .disabled(session.loading)
                    .contextMenu { windowActions(window) }
                }
            }
            }
        }
        .searchable(text: $query, prompt: "アプリを検索")
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack(spacing: 0) {
                    Text(host.name).font(.headline).lineLimit(1)
                    if !session.loading && !session.reconnecting {
                        HStack(spacing: 4) {
                            Circle().fill(Color.accentColor).frame(width: 6, height: 6)
                            Text("接続中")
                        }
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    }
                }
                .accessibilityElement(children: .combine)
            }
            if session.controlMode {
                ToolbarItem(placement: .primaryAction) {
                    Button("アプリを起動") { launchPresented = true }
                        .disabled(session.loading)
                }
            }
        }
        .sheet(isPresented: $launchPresented, onDismiss: { session.closeLaunchPicker() }) {
            LaunchView(session: session) { query = "" }
        }
        .confirmationDialog(closeWindow.map { "「\(windowLabel($0))」を閉じますか？" } ?? "", isPresented: Binding(
            get: { closeWindow != nil }, set: { if !$0 { closeWindow = nil } }
        ), titleVisibility: .visible) {
            Button("閉じる", role: .destructive) {
                if let closeWindow { Task { await session.windowAction(closeWindow, .close) } }
                closeWindow = nil
            }
            Button("キャンセル", role: .cancel) { closeWindow = nil }
        } message: {
            Text("Macで\(closeWindow?.application ?? "")のウインドウを閉じます。ブラウザーなどでは、ウインドウ内のタブもすべて閉じることがあります。")
        }
    }

    @ViewBuilder
    private func windowActions(_ window: WindowInfo) -> some View {
        Button("すべてのウインドウを表示") {
            session.open(.application(ApplicationInfo(id: window.applicationID, name: window.application)))
        }
        if session.controlMode {
            // 一覧に出ていないウインドウは最小化されているか別のデスクトップにあるため、戻す操作だけを出す。
            if window.onScreen {
                Button("最小化") { Task { await session.windowAction(window, .minimize) } }
            } else {
                Button("復元") { Task { await session.windowAction(window, .restore) } }
            }
            Button("閉じる", role: .destructive) { closeWindow = window }
        }
    }

    private func duplicateWindowNumbers(_ windows: [WindowInfo]) -> [UInt32: Int] {
        var numbers: [UInt32: Int] = [:]
        Dictionary(grouping: windows, by: { "\($0.application)\u{0}\($0.title)" }).values.forEach { group in
            if group.count > 1 {
                for (index, window) in group.sorted(by: { $0.id < $1.id }).enumerated() {
                    numbers[window.id] = index + 1
                }
            }
        }
        return numbers
    }

    private var filteredWindows: [WindowInfo] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let windows = trimmed.isEmpty ? session.windows : session.windows.filter {
            $0.title.localizedCaseInsensitiveContains(trimmed) || $0.application.localizedCaseInsensitiveContains(trimmed)
        }
        var order: [UInt32] = []
        var groups: [UInt32: [WindowInfo]] = [:]
        for window in windows {
            if groups[window.applicationID] == nil { order.append(window.applicationID) }
            groups[window.applicationID, default: []].append(window)
        }
        return order.flatMap { groups[$0] ?? [] }
    }

    private func windowLabel(_ window: WindowInfo) -> String {
        guard let number = duplicateWindowNumbers(session.windows)[window.id] else { return window.title }
        return "\(window.title) (\(number)番・\(window.width) × \(window.height))"
    }

    @ViewBuilder
    private func icon(for window: WindowInfo) -> some View {
        icon(for: window.applicationID)
    }

    @ViewBuilder
    fileprivate func icon(for applicationID: UInt32) -> some View {
        if let image = session.icons[applicationID] {
            Image(uiImage: image).resizable().frame(width: 32, height: 32)
        } else {
            Image(systemName: "app").frame(width: 32, height: 32)
        }
    }
}

private struct LaunchView: View {
    @ObservedObject var session: SessionModel
    var onLaunched: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    var body: some View {
        NavigationStack {
            List(filtered, id: \.id) { application in
                Button {
                    Task {
                        if await session.launch(application) {
                            onLaunched()
                            dismiss()
                        }
                    }
                } label: {
                    HStack {
                        icon(for: application)
                        Text(application.name)
                    }
                }
                .tint(.primary)
                .disabled(session.launching)
            }
            .overlay {
                switch session.launchState {
                case .loading:
                    ProgressView("起動できるアプリを検索中…")
                case .failed:
                    ContentUnavailableView {
                        Label("Macから一覧を取得できませんでした。", systemImage: "exclamationmark.triangle")
                    } actions: {
                        Button("再読み込み") { Task { await session.loadLaunchable() } }
                    }
                case .loaded:
                    if filtered.isEmpty {
                        Text("一致するアプリがありません。").foregroundStyle(.secondary)
                    }
                }
            }
            .overlay(alignment: .bottom) {
                if let toast = session.toast {
                    ToastView(text: toast) { session.toast = nil }
                }
            }
            .searchable(text: $query, prompt: "アプリを検索")
            .navigationTitle("起動するアプリを選択")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { dismiss() } }
                ToolbarItem(placement: .primaryAction) {
                    Button("更新") { Task { await session.loadLaunchable() } }
                        .disabled(session.launchState == .loading)
                }
            }
            .task { await session.loadLaunchable() }
        }
    }

    private var filtered: [ApplicationInfo] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return session.launchable }
        return session.launchable.filter { $0.name.localizedCaseInsensitiveContains(trimmed) }
    }

    @ViewBuilder
    private func icon(for application: ApplicationInfo) -> some View {
        if let image = session.launchIcons[application.id] {
            Image(uiImage: image).resizable().frame(width: 32, height: 32)
        } else {
            Image(systemName: "app").frame(width: 32, height: 32)
        }
    }
}

struct ToastView: View {
    let text: String
    var onTap: () -> Void

    var body: some View {
        Text(text)
            .font(.callout)
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
            .padding()
            .onTapGesture(perform: onTap)
            .accessibilityAddTraits(.isStaticText)
            .transition(.opacity)
    }
}
