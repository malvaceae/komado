import Combine
import Foundation
import KomadoProtocol
import SwiftUI
import UIKit
import UniformTypeIdentifiers

enum Recovery: Equatable {
    case returnToMacs, reregister, selectApp, resume, reconnect, retryControl, viewOnly, networkSettings

    var label: String {
        switch self {
        case .returnToMacs: "Macの一覧に戻る"
        case .reregister: "登録し直す"
        case .selectApp: "アプリを選び直す"
        case .resume: "共有を再開"
        case .reconnect: "接続し直す"
        case .retryControl: "操作するために再接続"
        case .viewOnly: "表示だけで接続"
        case .networkSettings: "設定を開く"
        }
    }

    var alternative: Recovery? {
        switch self {
        case .viewOnly: .retryControl
        case .networkSettings: .reconnect
        default: nil
        }
    }
}

struct SessionEnd: Equatable {
    var message: String
    var action: Recovery
    var textUnconfirmed: Bool
    var failed: Bool
}

enum LaunchListState { case loading, failed, loaded }

private struct Resumable: Equatable {
    var target: ShareTarget
    var viewOnly: Bool
}

@MainActor
final class SessionModel: ObservableObject {
    static let textUnconfirmedMessage = "送った文字がすべて反映されたか確認できませんでした。再入力する前に入力先を確認してください。"
    private static let textRejectedMessage = "文字を送れませんでした。Macの入力欄を確認してください。"
    private static let clipboardUnavailableMessage = ManualClipboard.unavailableMessage
    private static let previewMask = "••••"

    @Published var displays: [DisplayInfo] = []
    @Published var windows: [WindowInfo] = []
    @Published var launchable: [ApplicationInfo] = []
    @Published var launchState = LaunchListState.loading
    @Published var launching = false
    @Published var icons: [UInt32: UIImage] = [:]
    @Published var launchIcons: [UInt32: UIImage] = [:]
    @Published var loading = false
    @Published var status = "Macを認証中…"
    @Published var toast: String?
    @Published var notice: String?
    @Published var failedWindow: WindowInfo?
    @Published var ended: SessionEnd?
    @Published var activeTarget: ShareTarget?
    @Published var viewOnly = false
    @Published var controlMode = true
    @Published var trackpad = false
    @Published var automaticClipboard = false
    @Published var statistics: String?
    @Published var reconnecting = false
    @Published var reconnectWaiting = false
    @Published var firstFrame = false
    @Published var keyboardField: KeyboardField = .text
    @Published var previewText: String?
    @Published private(set) var returning = false
    @Published var resizeWindow = false
    @Published var cursorSpeed = UserDefaults.standard.object(forKey: "trackpadCursor") as? Int ?? 100
    @Published var scrollSpeed = UserDefaults.standard.object(forKey: "trackpadScroll") as? Int ?? 100
    @Published var windowTitle: String?

    var control: Bool { controlMode && !viewOnly }
    var finishCompositionHandler: (() -> Void)?
    var discardCompositionHandler: (() -> Void)?

    let host: HostRecord
    let media = MediaSession()
    private let connector = HostConnector()
    private var connection: HostConnection?
    private var sharingID = UUID()
    private var generation = 0
    private var sequence: UInt64 = 0
    private var mediaObservation: AnyCancellable?
    nonisolated(unsafe) private var lockObservation: NSObjectProtocol?
    private var connectTask: Task<Void, Never>?
    private var retryTask: Task<Void, Never>?
    private var transportTask: Task<Void, Never>?
    private var watchTask: Task<Void, Never>?
    private var sharingTask: Task<Void, Never>?
    private var openTask: Task<Void, Never>?
    private var iconTask: Task<Void, Never>?
    private var clipboardTask: Task<Void, Never>?
    private var firstFrameTask: Task<Void, Never>?
    private var resizeTask: Task<Void, Never>?
    private var toastTask: Task<Void, Never>?
    private var mediaRequested = false
    private var mediaEverRequested = false
    private var started = false
    private var answerGeneration = 0
    private var textLost = false
    private var recoveryTarget: Resumable?
    private var reconnectTarget: Resumable?
    private var resumeInForeground = false
    private var backgroundTarget: Resumable?
    private var lockedInBackground = false
    private var openedSettings = false
    private var pendingNotice: String?
    private var pendingNoticeKeepsOnUnavailable = false
    @Published private(set) var catalogUnavailable = false
    private var failedCandidate: WindowInfo?
    private var clipboardStarted = false
    private var pasteboardCount = UIPasteboard.general.changeCount
    private var clipboardChangeCount: Int?
    private var pendingClipboard: ClipboardAction?
    private var previousStatistics: MediaStatistics?
    private var inputFocus: UInt64?
    private var waitingFocus: UInt64?
    private var pendingInput: [PendingInput] = []
    private var focusWait: Task<Void, Never>?
    private var composition: UInt64?
    private var pendingPreview: UInt64?
    private var previewRaw: String?
    private var previewHidden = false
    private var previewChangedWhileWaiting = false
    private var lastClickSent = false
    private var lastRemoteClipboard: String?
    private var viewSize = CGSize.zero
    private var displayedVideo = CGSize.zero
    private var refreshing = false

    private enum PendingInput {
        case text(String)
        case key(KeyboardKey.Key, UInt8)
        case preview
    }

    private enum ClipboardAction { case send(String), receive, autoPrepare(Int), autoPoll(Int) }

    init(host: HostRecord) {
        self.host = host
        mediaObservation = media.objectWillChange.sink { [weak self] _ in
            self?.objectWillChange.send()
        }
        media.onAnswer = { [weak self] sdp in
            guard let self else { return }
            let generation = self.answerGeneration
            Task { await self.sendAnswer(sdp, generation: generation) }
        }
        media.onFailure = { [weak self] transport in
            self?.handleMediaFailure(transport: transport)
        }
        media.onClipboard = { [weak self] response in
            self?.handleClipboard(response)
        }
        media.onTextRejected = { [weak self] partial in
            self?.showToast(partial ? "Macで共有先のフォーカスが外れたため、文字の一部だけ送信しました。" : Self.textRejectedMessage, long: true)
        }
        media.onTextUnconfirmed = { [weak self] in
            self?.textLost = true
            self?.showToast(Self.textUnconfirmedMessage)
        }
        media.onInputBlocked = { [weak self] blocked in
            guard let self, self.firstFrame, !self.returning else { return }
            self.showToast(blocked == .pointerClick
                ? "Macで共有中の画面に別のウインドウが重なっています。"
                : "共有先にキー入力を送れませんでした。Macで共有中の画面を選んでから、もう一度キーを押してください。")
        }
        media.onKeyboardField = { [weak self] field in
            self?.setKeyboardField(field)
        }
        media.onKeyboardFocus = { [weak self] sequence, field in
            self?.confirmFocus(sequence, field: field)
        }
        media.onPreviewConfirmed = { [weak self] sequence in
            self?.confirmPreview(sequence)
        }
        media.onCaptureReady = { [weak self] in
            self?.setKeyboardField(.text)
            self?.startFirstFrameDeadline()
        }
        media.onCaptureStartTimeout = { [weak self] in
            guard let self, self.mediaRequested else { return }
            Diagnostics.failure("共有の開始を確認できない")
            self.returnToCatalog(notice: "共有の開始を確認できませんでした。アプリを選び直してください。", force: true)
        }
        media.onSetupFailed = { [weak self] in
            guard let self else { return }
            self.recoveryTarget = self.currentResumable
            self.stopSession(failed: true, action: self.retryAction(self.recoveryTarget),
                             message: "この端末で映像を表示する準備ができませんでした。もう一度お試しください。")
        }
        lockObservation = NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                if self?.resumeInForeground == true { self?.lockedInBackground = true }
            }
        }
    }

    deinit {
        if let lockObservation { NotificationCenter.default.removeObserver(lockObservation) }
    }

    // MARK: - 接続

    func connectAndLoad() async {
        guard !started else { return }
        started = true
        connect(resume: nil, reconnecting: false)
    }

    func close() {
        teardown()
        started = false
        resumeInForeground = false
    }

    func perform(_ action: Recovery) {
        guard let ended, action == ended.action || action == ended.action.alternative else { return }
        switch action {
        case .returnToMacs, .reregister:
            return
        case .networkSettings:
            openedSettings = true
            if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
        case .viewOnly:
            controlMode = false
            reopen()
        case .retryControl:
            controlMode = true
            reopen()
        case .selectApp:
            recoveryTarget = nil
            reopen()
        case .resume, .reconnect:
            reopen()
        }
    }

    func reconnectNow() {
        guard reconnectWaiting else { return }
        connect(resume: reconnectTarget, reconnecting: true)
    }

    func retryControl() {
        guard let target = activeTarget else { return }
        recoveryTarget = Resumable(target: target, viewOnly: false)
        controlMode = true
        teardown()
        reopen()
    }

    func handleScene(_ phase: ScenePhase) async {
        switch phase {
        case .background:
            guard started, ended == nil, connection != nil || connectTask != nil || retryTask != nil else { return }
            if hasUnconfirmedText || manualClipboardPending {
                recoveryTarget = currentResumable
                stopSession(failed: false, action: retryAction(recoveryTarget))
                return
            }
            // 認証途中でも接続を閉じ、戻ったときにMacが再開を許可した共有先だけを開く。
            let target = currentResumable ?? reconnectTarget.flatMap { reconnecting ? $0 : nil }
            teardown()
            backgroundTarget = target
            resumeInForeground = true
            lockedInBackground = false
            if let target {
                activeTarget = target.target
                viewOnly = target.viewOnly
            }
        case .active:
            if resumeInForeground {
                resumeInForeground = false
                if lockedInBackground {
                    recoveryTarget = backgroundTarget
                    stopSession(failed: false, action: retryAction(recoveryTarget))
                } else {
                    connect(resume: backgroundTarget, reconnecting: true)
                }
            } else if openedSettings, ended?.action == .networkSettings {
                openedSettings = false
                reopen()
            } else if activeTarget != nil {
                startClipboardLoop()
            }
        case .inactive:
            // 他の画面が前面に出たら、変換中の文字を伏せ、入力先の確認を待つキーを取り消し、自動同期を止める。
            hidePreviewUntilFinished()
            cancelPendingInput()
            stopClipboardLoop()
        default:
            break
        }
    }

    private var currentResumable: Resumable? {
        guard !returning else { return nil }
        return activeTarget.map { Resumable(target: $0, viewOnly: viewOnly) }
    }

    private var hasUnconfirmedText: Bool { media.hasUnconfirmedText || textLost }

    var textDeliveryUnconfirmed: Bool { hasUnconfirmedText }

    private var manualClipboardPending: Bool {
        switch pendingClipboard {
        case .send, .receive: true
        default: false
        }
    }

    private func retryAction(_ target: Resumable?) -> Recovery {
        target == nil ? .selectApp : .resume
    }

    // 利用者が選んだ復旧は新しい共有として始め、Macの再開確認を使わない。
    private func reopen() {
        sharingID = UUID()
        mediaEverRequested = false
        trackpad = false
        automaticClipboard = false
        resizeWindow = false
        connect(resume: recoveryTarget, reconnecting: false)
    }

    private func connect(resume target: Resumable?, reconnecting: Bool) {
        teardown()
        let current = generation
        ended = nil
        reconnectTarget = target
        self.reconnecting = reconnecting
        status = reconnecting ? "接続が切れました。再接続しています…" : "Macを認証中…"
        if let target {
            activeTarget = target.target
            viewOnly = target.viewOnly
            media.status = status
        }
        loading = target == nil
        connectTask = Task { [weak self] in
            guard let self else { return }
            do {
                let next = try await self.connector.connect(self.host, sharingID: self.sharingID)
                guard current == self.generation, !Task.isCancelled else {
                    await next.close()
                    return
                }
                self.connection = next
                if self.mediaEverRequested, try await !next.canResume() {
                    guard current == self.generation else { return }
                    self.stopSession(failed: false, action: .returnToMacs, message: "Mac側で共有が停止されたため、再接続を終了しました。")
                    return
                }
                guard current == self.generation else { return }
                self.connectTask = nil
                self.reconnecting = false
                self.loading = false
                if let target {
                    self.open(target.target, viewOnly: target.viewOnly)
                    // 再接続では、最初の映像が届くまで再接続中であることを示す。
                    if reconnecting { self.media.status = "接続が切れました。再接続しています…" }
                } else {
                    await self.loadCatalog()
                }
            } catch is CancellationError {
            } catch {
                guard current == self.generation else { return }
                self.connectTask = nil
                self.loading = false
                self.connectionAttemptFailed(error, reconnecting: reconnecting, target: target)
            }
        }
    }

    private func connectionAttemptFailed(_ error: Error, reconnecting: Bool, target: Resumable?) {
        Diagnostics.failure("Macに接続できない", error)
        switch error {
        case HostConnectionError.sessionEnded, HostConnectionError.permissionRequired, HostConnectionError.sessionInactive,
             HostConnectionError.protocolMismatch:
            stopAfterFailure(error, target: target)
            return
        default:
            break
        }
        if let message = Self.registrationMessage(error) {
            stopSession(failed: true, action: .reregister, message: message)
            return
        }
        if case HostConnectionError.registrationUnavailable = error {
            stopSession(failed: true, action: .returnToMacs, message: "このMacの登録が見つかりません。Macの一覧で登録を確認してください。")
            return
        }
        recoveryTarget = target
        if !HostConnectionError.isConnectionFailure(error) {
            stopSession(failed: true, action: .reconnect,
                        message: "Macとの認証を完了できませんでした。両方のKomadoのバージョンを確認してから接続し直してください。")
        } else if case HostConnectionError.localNetworkDenied = error {
            stopSession(failed: true, action: .networkSettings,
                        message: "Macに接続できませんでした。同じネットワーク上のMacに接続するには、設定を開き、Komadoの「ローカルネットワーク」をオンにしてください。")
        } else if reconnecting {
            scheduleReconnect(target, afterFailure: true)
        } else {
            stopSession(failed: true, action: .reconnect,
                        message: "Macに接続できませんでした。ネットワーク接続と、MacのKomadoで「接続を受け付ける」がオンになっていることを確認してください。")
        }
    }

    private func scheduleReconnect(_ target: Resumable?, afterFailure: Bool) {
        reconnectTarget = target
        reconnecting = true
        reconnectWaiting = afterFailure
        status = afterFailure
            ? "Macに再接続できませんでした。ネットワーク接続を確認してください。自動で再試行します。"
            : "接続が切れました。再接続しています…"
        media.status = status
        if let target {
            activeTarget = target.target
            viewOnly = target.viewOnly
        } else {
            activeTarget = nil
            loading = true
        }
        retryTask?.cancel()
        retryTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(afterFailure ? 8 : 1))
            guard !Task.isCancelled, let self else { return }
            self.connect(resume: target, reconnecting: true)
        }
    }

    // 接続や共有の状態をすべて閉じる。表示中の対象は呼び出し側で決める。
    private func teardown() {
        generation += 1
        returning = false
        connectTask?.cancel()
        connectTask = nil
        retryTask?.cancel()
        retryTask = nil
        transportTask?.cancel()
        transportTask = nil
        stopClipboardLoop()
        watchTask?.cancel()
        watchTask = nil
        openTask?.cancel()
        openTask = nil
        sharingTask?.cancel()
        sharingTask = nil
        iconTask?.cancel()
        iconTask = nil
        firstFrameTask?.cancel()
        firstFrameTask = nil
        resizeTask?.cancel()
        resizeTask = nil
        media.close()
        media.reset()
        let old = connection
        connection = nil
        if let old { Task { await old.close() } }
        activeTarget = nil
        mediaRequested = false
        firstFrame = false
        reconnecting = false
        reconnectWaiting = false
        loading = false
        refreshing = false
        clearFocusWait()
        clearPreview()
        statistics = nil
        previousStatistics = nil
        displayedVideo = .zero
        pendingClipboard = nil
        clipboardChangeCount = nil
        clipboardStarted = false
        textLost = false
    }

    private func stopSession(failed: Bool, action: Recovery, message: String? = nil) {
        let wasSharing = firstFrame
        let textUnconfirmed = hasUnconfirmedText
        teardown()
        let fallback = textUnconfirmed ? Self.textUnconfirmedMessage
            : !failed ? "接続を終了しました。"
            : wasSharing ? "画面への接続が終了しました。"
            : "画面共有を開始できませんでした。接続を確認してから、もう一度お試しください。"
        ended = SessionEnd(message: message ?? fallback, action: action, textUnconfirmed: textUnconfirmed, failed: failed)
    }

    private func stopAfterFailure(_ error: Error, target: Resumable? = nil, fallback: String? = nil) {
        let target = target ?? currentResumable
        var reason: HostSessionEndReason?
        var mismatch = false
        var permission: HostPermission?
        var inactive = false
        switch error {
        case let HostConnectionError.sessionEnded(value): reason = value
        case HostConnectionError.protocolMismatch: mismatch = true
        case let HostConnectionError.permissionRequired(value): permission = value
        case HostConnectionError.sessionInactive: inactive = true
        default: break
        }
        let stoppedByHost = reason == .hostStopped || mismatch
        if permission != nil || inactive || reason == .captureFailed || reason == .displaySleep {
            recoveryTarget = target
        } else {
            recoveryTarget = nil
        }
        let action: Recovery = if stoppedByHost {
            .returnToMacs
        } else if controlMode, permission == .accessibility {
            .viewOnly
        } else {
            retryAction(recoveryTarget)
        }
        let message = Self.failureStatus(error) ?? (hasUnconfirmedText ? nil : fallback)
        stopSession(failed: !stoppedByHost, action: action, message: message)
    }

    private func stopAfterMediaFailure() {
        recoveryTarget = currentResumable
        stopSession(failed: true, action: retryAction(recoveryTarget))
    }

    private func signalingFailed(_ error: Error, from failed: HostConnection?, fallback: String? = nil) {
        guard !(error is CancellationError), failed == nil || failed === connection, ended == nil else { return }
        if case HostConnectionError.watchStopped = error { return }
        if case HostConnectionError.offerCancelled = error { return }
        Diagnostics.failure("共有中の通信が失敗", error)
        if HostConnectionError.isConnectionFailure(error) {
            connectionLost()
        } else {
            stopAfterFailure(error, fallback: fallback)
        }
    }

    private func connectionLost() {
        let target = currentResumable
        if target != nil, hasUnconfirmedText {
            stopAfterMediaFailure()
            return
        }
        let afterFailure = reconnecting
        teardown()
        scheduleReconnect(target, afterFailure: afterFailure)
    }

    private func handleMediaFailure(transport: Bool) {
        guard mediaRequested, activeTarget != nil, connection != nil, ended == nil else { return }
        if transport {
            // WebRTCが先に切断を検知しても、TLSで送られた終了理由を受け取れるようにする。
            let generation = answerGeneration
            transportTask?.cancel()
            transportTask = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(500))
                guard !Task.isCancelled, let self, generation == self.answerGeneration, self.mediaRequested,
                      self.ended == nil else { return }
                Diagnostics.failure("映像の通信が失敗")
                self.connectionLost()
            }
        } else {
            Diagnostics.failure("映像の共有が失敗")
            stopAfterMediaFailure()
        }
    }

    // MARK: - 一覧

    func loadCatalog() async {
        guard let connection else { return }
        loading = true
        status = "アプリ一覧を取得中…"
        defer { loading = false }
        await stopWatch()
        do {
            windows = try await connection.listWindows()
        } catch HostConnectionError.catalogUnavailable {
            windows = []
            displays = []
            failedWindow = nil
            notice = pendingNoticeKeepsOnUnavailable ? pendingNotice : nil
            pendingNotice = nil
            pendingNoticeKeepsOnUnavailable = false
            failedCandidate = nil
            catalogUnavailable = true
            return
        } catch {
            signalingFailed(error, from: connection,
                            fallback: "ウインドウ一覧を取得できませんでした。Macの画面収録の許可とアプリのバージョンを確認してください。")
            return
        }
        catalogUnavailable = false
        // ウインドウの監視中は接続を占有するため、画面の一覧は監視を始める前に取得する。
        do {
            displays = try await connection.listDisplays()
        } catch HostConnectionError.catalogUnavailable {
            displays = []
        } catch {
            signalingFailed(error, from: connection)
            return
        }
        resolveNotice()
        startWatch()
    }

    func reloadCatalog() async {
        notice = nil
        failedWindow = nil
        await loadCatalog()
    }

    private func resolveNotice() {
        let failed = failedCandidate.flatMap { candidate in windows.first { Self.isSameWindow($0, candidate) } }
        if let failed {
            failedWindow = failed.onScreen ? nil : failed
            notice = failed.onScreen
                ? "選んだウインドウを開けませんでした。もう一度選ぶか、別の項目を開いてください。"
                : "ウインドウを前面に出せないため、操作できません。"
        } else {
            failedWindow = nil
            if let pendingNotice { notice = pendingNotice }
        }
        pendingNotice = nil
        pendingNoticeKeepsOnUnavailable = false
        failedCandidate = nil
    }

    private static func isSameWindow(_ lhs: WindowInfo, _ rhs: WindowInfo) -> Bool {
        lhs.id == rhs.id && lhs.applicationID == rhs.applicationID && lhs.application == rhs.application
    }

    func loadLaunchable() async {
        guard let connection else { return }
        iconTask?.cancel()
        iconTask = nil
        launchState = .loading
        await stopWatch()
        do {
            launchable = try await connection.listLaunchableApplications()
            launchState = .loaded
            guard !Task.isCancelled else { return }
            let applications = launchable
            iconTask = Task { [weak self] in
                for application in applications {
                    guard !Task.isCancelled, let self, self.launchIcons[application.id] == nil else { continue }
                    let data: Data
                    do {
                        data = try await connection.launchableApplicationIcon(application.id)
                    } catch {
                        if !Task.isCancelled { self.signalingFailed(error, from: connection, fallback: "アプリ一覧を取得できませんでした。") }
                        return
                    }
                    if let image = Self.icon(data) { self.launchIcons[application.id] = image }
                }
            }
        } catch HostConnectionError.catalogUnavailable {
            launchState = .failed
        } catch {
            signalingFailed(error, from: connection, fallback: "アプリ一覧を取得できませんでした。")
        }
    }

    func closeLaunchPicker() {
        iconTask?.cancel()
        iconTask = nil
        guard activeTarget == nil, connection != nil, ended == nil else { return }
        Task { await loadCatalog() }
    }

    func launch(_ application: ApplicationInfo) async -> Bool {
        guard let connection, !launching else { return false }
        launching = true
        defer { launching = false }
        iconTask?.cancel()
        iconTask = nil
        let failure = "アプリを起動できませんでした。Macの状態を確認してください。"
        do {
            if try await connection.launchApplication(application.id) {
                showToast("アプリを起動しました。", long: true)
                return true
            }
        } catch {
            signalingFailed(error, from: connection, fallback: failure)
            return false
        }
        showToast(failure, long: true)
        Task { await loadLaunchable() }
        return false
    }

    func windowAction(_ window: WindowInfo, _ action: WindowAction) async {
        guard let connection, controlMode else { return }
        await stopWatch()
        do {
            if try await connection.windowAction(window.id, action) {
                showToast("Macに操作を要求しました。")
            } else {
                showToast("ウインドウを操作できませんでした。")
            }
        } catch HostConnectionError.catalogUnavailable {
        } catch {
            signalingFailed(error, from: connection,
                            fallback: "ウインドウ一覧を取得できませんでした。Macの画面収録の許可とアプリのバージョンを確認してください。")
            return
        }
        await loadCatalog()
    }

    private func startWatch() {
        watchTask?.cancel()
        watchTask = Task { await runWatch() }
    }

    private func stopWatch() async {
        let task = watchTask
        watchTask = nil
        task?.cancel()
        try? await connection?.stopWatchingWindows()
        await task?.value
    }

    private func runWatch() async {
        guard let connection, !Task.isCancelled else { return }
        do {
            try await connection.watchWindows()
            if Task.isCancelled {
                try? await connection.stopWatchingWindows()
                return
            }
            while !Task.isCancelled {
                switch try await connection.nextWatchEvent() {
                case .windowsChanged:
                    windows = try await connection.listWindows()
                    let visible = Set(windows.map(\.applicationID))
                    icons = icons.filter { visible.contains($0.key) }
                case let .applicationIconResult(id, data):
                    if let image = Self.icon(data) { icons[id] = image } else { icons.removeValue(forKey: id) }
                default:
                    break
                }
            }
        } catch HostConnectionError.watchStopped {
        } catch is CancellationError {
        } catch HostConnectionError.catalogUnavailable {
            if activeTarget == nil { notice = "Macから一覧を取得できませんでした。" }
        } catch {
            if Task.isCancelled { return }
            signalingFailed(error, from: connection,
                            fallback: "ウインドウ一覧を取得できませんでした。Macの画面収録の許可とアプリのバージョンを確認してください。")
        }
    }

    // MARK: - 共有

    func open(_ target: ShareTarget, viewOnly: Bool = false) {
        // 一覧の取得中に共有を始めると、取得の続きが共有中の接続に要求を送ってしまう。
        guard connection != nil, ended == nil, !loading else { return }
        activeTarget = target
        self.viewOnly = viewOnly
        returning = false
        mediaRequested = true
        firstFrame = false
        textLost = false
        keyboardField = .text
        windowTitle = {
            if case let .window(window) = target { return window.title }
            return nil
        }()
        notice = nil
        failedWindow = nil
        media.status = "画面を接続中…"
        openTask?.cancel()
        openTask = Task {
            await stopWatch()
            guard !Task.isCancelled else { return }
            await startMedia(target)
        }
    }

    func retryViewOnly() {
        guard let window = failedWindow else { return }
        open(.window(window), viewOnly: true)
    }

    func returnToCatalog(notice: String? = nil, force: Bool = false) {
        if !force, media.hasUnconfirmedText {
            showToast("入力または共有の完了後に切り替えてください。")
            return
        }
        guard let connection, activeTarget != nil, !returning else { return }
        stopClipboardLoop()
        returning = true
        // 戻る途中の映像に操作を送らないよう、すぐに映像と入力を止める。
        firstFrame = false
        mediaRequested = false
        firstFrameTask?.cancel()
        resizeTask?.cancel()
        transportTask?.cancel()
        media.status = "アプリ一覧に戻っています…"
        let target = activeTarget
        let pending = openTask
        Task {
            do {
                try await connection.cancelPendingOffer()
                await pending?.value
                try await stopSharing()
            } catch HostConnectionError.offerCancelled {
            } catch {
                guard connection === self.connection else { return }
                returning = false
                activeTarget = nil
                signalingFailed(error, from: connection)
                return
            }
            guard connection === self.connection, activeTarget == target else { return }
            returning = false
            openTask = nil
            sharingTask = nil
            media.close()
            media.reset()
            activeTarget = nil
            firstFrame = false
            statistics = nil
            previousStatistics = nil
            displayedVideo = .zero
            clearFocusWait()
            clearPreview()
            pendingNotice = notice
            pendingNoticeKeepsOnUnavailable = false
            await loadCatalog()
        }
    }

    private struct TargetMissing: Error {}

    private func prepareTarget(_ target: ShareTarget, connection: HostConnection) async throws -> ShareTarget {
        switch target {
        case .desktop:
            return target
        case let .display(info):
            let displays = try await connection.listDisplays()
            guard let display = displays.first(where: { $0.id == info.id }) else { throw TargetMissing() }
            return .display(display)
        case let .application(info):
            let applications = try await connection.listApplications()
            guard applications.contains(info) else { throw TargetMissing() }
            return target
        case let .window(info):
            if !reconnecting { media.status = "ウインドウ一覧を取得中…" }
            let windows = try await connection.listWindows()
            guard let window = windows.first(where: { Self.isSameWindow($0, info) }) else { throw TargetMissing() }
            return .window(window)
        }
    }

    private func startMedia(_ target: ShareTarget, refreshing: Bool = false) async {
        guard mediaRequested, let connection else { return }
        clipboardStarted = false
        answerGeneration += 1
        var requested = target
        do {
            if refreshing && !reconnecting && !returning { media.status = "画面を接続中…" }
            if !refreshing {
                let fresh = try await prepareTarget(target, connection: connection)
                guard mediaRequested, connection === self.connection, activeTarget == target else { return }
                requested = fresh
                activeTarget = fresh
                if case let .window(window) = fresh { windowTitle = window.title }
                if !reconnecting && !returning { media.status = "画面を接続中…" }
                try await connection.requestMedia(fresh, control: control, windowSize: desiredWindowSize(for: fresh))
                mediaEverRequested = true
            }
            if !mediaRequested { try? await connection.cancelPendingOffer() }
            let offer = try await connection.receiveOffer()
            guard mediaRequested, connection === self.connection else { return }
            media.acceptOffer(offer)
            startClipboardLoop()
        } catch HostConnectionError.offerCancelled {
        } catch is CancellationError {
        } catch {
            guard connection === self.connection, activeTarget == requested else { return }
            handleOpenFailure(error, target: requested, connection: connection)
        }
    }

    private func handleOpenFailure(_ error: Error, target: ShareTarget, connection: HostConnection) {
        if error is TargetMissing {
            let window: WindowInfo? = if control, case let .window(window) = target { window } else { nil }
            leaveToCatalog(notice: "選んだ対象を表示できません。別の項目を選んでください。", failed: window)
            return
        }
        if case HostConnectionError.catalogUnavailable = error {
            if case .display = target {
                leaveToCatalog(notice: "Macからディスプレイ一覧を取得できませんでした。", failed: nil)
            } else if case let .window(window) = target, control {
                leaveToCatalog(notice: "選んだ対象を表示できません。別の項目を選んでください。", failed: window)
            } else {
                leaveToCatalog(notice: "選んだ対象を表示できません。別の項目を選んでください。", failed: nil)
            }
            return
        }
        let fallback: String? = switch target {
        case .display: "画面一覧を取得できませんでした。Macの状態とアプリのバージョンを確認してください。"
        case .window: "ウインドウ一覧を取得できませんでした。Macの画面収録の許可とアプリのバージョンを確認してください。"
        default: nil
        }
        signalingFailed(error, from: connection, fallback: fallback)
    }

    private func leaveToCatalog(notice: String, failed: WindowInfo?, stoppingMedia: Bool = false) {
        stopClipboardLoop()
        sharingTask?.cancel()
        sharingTask = nil
        firstFrameTask?.cancel()
        resizeTask?.cancel()
        mediaRequested = false
        media.close()
        media.reset()
        activeTarget = nil
        firstFrame = false
        clearFocusWait()
        clearPreview()
        pendingNotice = notice
        pendingNoticeKeepsOnUnavailable = false
        failedCandidate = failed
        let connection = connection
        Task {
            // Macは収録の停止を知らせた後も共有中のままなので、共有の停止を済ませてから一覧を取得する。
            if stoppingMedia {
                do { try await connection?.stopMedia() } catch {
                    signalingFailed(error, from: connection)
                    return
                }
            }
            await loadCatalog()
        }
    }

    private func sendAnswer(_ sdp: String, generation: Int) async {
        guard mediaRequested, generation == answerGeneration, let connection else { return }
        do {
            try await connection.sendAnswer(sdp)
            // 送信中に一覧へ戻った場合は、停止処理が応答を読み取る。
            guard mediaRequested, generation == answerGeneration, connection === self.connection else { return }
            startSharingWatch()
        } catch {
            signalingFailed(error, from: connection, fallback: "画面共有を開始できませんでした。接続を確認してから、もう一度お試しください。")
        }
    }

    private func startSharingWatch() {
        sharingTask?.cancel()
        guard let connection else { return }
        sharingTask = Task { [weak self] in
            do {
                while !Task.isCancelled {
                    guard let self else { return }
                    switch try await connection.nextSharingEvent() {
                    case let .windowTitle(id, title):
                        if case let .window(window) = self.activeTarget, window.id == id { self.windowTitle = title }
                    case .captureChanged:
                        self.sharingTask = nil
                        Task { await self.refreshCapture() }
                        return
                    case .targetUnavailable:
                        self.leaveSharing(unavailable: true)
                        return
                    case .captureFailed:
                        self.leaveSharing(unavailable: false)
                        return
                    case .mediaStopped:
                        return
                    default:
                        break
                    }
                }
            } catch is CancellationError {
            } catch {
                guard !Task.isCancelled, let self else { return }
                self.signalingFailed(error, from: connection)
            }
        }
    }

    private func refreshCapture() async {
        guard mediaRequested, let target = activeTarget, !refreshing else { return }
        if media.hasUnconfirmedText {
            try? await Task.sleep(for: .milliseconds(500))
            await refreshCapture()
            return
        }
        refreshing = true
        defer { refreshing = false }
        firstFrame = false
        media.reset()
        media.status = "表示対象を切り替えています…"
        let connection = connection
        do {
            let windowControl = control && { if case .window = target { return true } else { return false } }()
            try await stopSharing(refresh: windowControl)
            await startMedia(target, refreshing: windowControl)
        } catch {
            signalingFailed(error, from: connection)
        }
    }

    private func leaveSharing(unavailable: Bool) {
        let unconfirmed = media.endCapture() || textLost
        let window: WindowInfo? = if unavailable, control, case let .window(window) = activeTarget { window } else { nil }
        let notice = if unconfirmed {
            unavailable
                ? "表示対象がなくなりました。送信した文字が反映されたか確認できません。"
                : "Macで画面の収録が停止しました。送信した文字が反映されたか確認できません。"
        } else {
            unavailable
                ? "選んだ対象を表示できません。別の項目を選んでください。"
                : "Macで画面を収録できませんでした。もう一度選ぶか、別の項目を開いてください。"
        }
        sharingTask = nil
        leaveToCatalog(notice: notice, failed: unconfirmed ? nil : window, stoppingMedia: true)
        pendingNoticeKeepsOnUnavailable = unconfirmed
    }

    private func stopSharing(refresh: Bool = false) async throws {
        if sharingTask != nil {
            try await connection?.requestMediaStop(refresh: refresh)
            await sharingTask?.value
            sharingTask = nil
        } else {
            try await connection?.stopMedia(refresh: refresh)
        }
    }

    private func startFirstFrameDeadline() {
        firstFrameTask?.cancel()
        firstFrameTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(20))
            guard !Task.isCancelled, let self, !self.firstFrame else { return }
            Diagnostics.failure("最初の映像が届かない")
            self.returnToCatalog(notice: "Macで画面共有を開始しましたが、映像を表示できませんでした。", force: true)
        }
    }

    func noteViewSize(_ size: CGSize) {
        guard size != viewSize else { return }
        viewSize = size
        scheduleWindowResize()
    }

    func noteFirstFrame() {
        firstFrame = true
        firstFrameTask?.cancel()
        firstFrameTask = nil
        media.status = "画面を表示中"
    }

    func noteVideoSize(_ size: CGSize) {
        displayedVideo = size
    }

    func setResizeWindow(_ enabled: Bool) {
        if hasUnconfirmedText || manualClipboardPending {
            showToast("入力または共有の完了後に切り替えてください。")
            return
        }
        resizeWindow = enabled
        guard let target = activeTarget, case .window = target, control, firstFrame else { return }
        resizeTask?.cancel()
        resizeTask = Task { await refreshWindowSize(target) }
    }

    func setTrackpadSensitivity(cursor: Int, scroll: Int) {
        cursorSpeed = min(max(cursor, 50), 200)
        scrollSpeed = min(max(scroll, 50), 200)
        UserDefaults.standard.set(cursorSpeed, forKey: "trackpadCursor")
        UserDefaults.standard.set(scrollSpeed, forKey: "trackpadScroll")
    }

    private func desiredWindowSize(for target: ShareTarget) -> WindowSize? {
        guard control, resizeWindow, case .window = target else { return nil }
        let width = Int(viewSize.width.rounded())
        let height = Int(viewSize.height.rounded())
        guard (1...65_535).contains(width), (1...65_535).contains(height) else { return nil }
        return WindowSize(width: UInt16(width), height: UInt16(height))
    }

    private func scheduleWindowResize() {
        resizeTask?.cancel()
        guard control, resizeWindow, case .window = activeTarget, firstFrame else { return }
        resizeTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(500))
            guard !Task.isCancelled, let self, let target = self.activeTarget else { return }
            await self.refreshWindowSize(target)
        }
    }

    private func refreshWindowSize(_ target: ShareTarget) async {
        guard mediaRequested, !media.hasUnconfirmedText else {
            scheduleWindowResize()
            return
        }
        firstFrame = false
        media.reset()
        media.status = "表示対象を切り替えています…"
        let connection = connection
        do {
            try await stopSharing()
            await startMedia(target)
        } catch {
            signalingFailed(error, from: connection)
        }
    }

    // MARK: - 入力

    var inputReady: Bool {
        control && firstFrame && !media.interrupted && media.captureRevision != nil
    }

    var pointerVideoSize: CGSize {
        if let layout = media.pointerLayout {
            return CGSize(width: layout.width, height: layout.height)
        }
        return .zero
    }

    private var pointerLayoutReady: Bool {
        guard let layout = media.pointerLayout else { return true }
        return Int(displayedVideo.width.rounded()) == layout.width && Int(displayedVideo.height.rounded()) == layout.height
    }

    func click(at normalized: CGPoint, button: PointerInput.Button = .left, count: UInt8 = 1, modifiers: UInt8 = 0) {
        finishComposition()
        let sent = sendPointer(normalized, action: .click(button, count: count), modifiers: modifiers)
        lastClickSent = sent && button == .left
        if sent, button == .left { expectFocus(sequence) }
    }

    // 2回目のタップは、1回目のクリックが届いたときだけダブルクリックとして送る。
    func doubleClick(at normalized: CGPoint, modifiers: UInt8 = 0) {
        click(at: normalized, count: lastClickSent ? 2 : 1, modifiers: modifiers)
    }

    func move(at normalized: CGPoint) {
        sendPointer(normalized, action: .move)
    }

    func drag(_ phase: PointerInput.Phase, at normalized: CGPoint, modifiers: UInt8 = 0) {
        if phase == .begin { finishComposition() }
        let clamped = CGPoint(x: min(max(normalized.x, 0), 0.999_999), y: min(max(normalized.y, 0), 0.999_999))
        sendPointer(clamped, action: .drag(phase), modifiers: modifiers)
    }

    func scroll(horizontal: Int32, vertical: Int32, at normalized: CGPoint) {
        sendPointer(normalized, action: .scroll(horizontal: horizontal, vertical: vertical))
    }

    func sendText(_ text: String) {
        guard inputReady, let revision = media.captureRevision else {
            showToast("文字を送れませんでした。画面の接続を確認してください。")
            return
        }
        if waitingFocus != nil {
            pendingInput.append(.text(text))
            return
        }
        // 入力先を確認できなかった変換は、復帰後の別の欄へ持ち越さない。
        if previewRaw != nil, composition == nil {
            clearPreview()
            showToast(Self.textRejectedMessage, long: true)
            return
        }
        guard let batch = CommittedText.messages(text, captureRevision: revision, composition: composition,
                                                 focus: inputFocus, nextSequence: { self.nextSequence() }) else {
            showToast(text.utf8.count > CommittedText.maximumBytes
                ? "文字列が長すぎます。分けて入力してください。"
                : "送れない文字が含まれています。入力内容を確認してください。")
            return
        }
        switch media.sendText(batch) {
        case .accepted:
            clearPreview()
        case .invalid:
            showToast("送れない文字が含まれています。入力内容を確認してください。")
        case .busy:
            showToast("文字入力の送信が混み合っています。少し待ってから入力してください。")
        case .unavailable:
            showToast("文字を送れませんでした。画面の接続を確認してください。")
        }
    }

    // 変換中の文字はMacで入力欄を確認できるまで伏せて表示する。
    func previewComposition(_ text: String?) {
        guard let text, !text.isEmpty else {
            clearPreview()
            return
        }
        previewRaw = text
        previewText = Self.previewMask
        guard inputReady, !previewHidden else { return }
        if waitingFocus != nil {
            pendingInput.removeAll { if case .preview = $0 { return true } else { return false } }
            pendingInput.append(.preview)
            return
        }
        if pendingPreview != nil {
            previewChangedWhileWaiting = true
            return
        }
        sendPreview()
    }

    func finishComposition() {
        guard previewText != nil else { return }
        if let finishCompositionHandler {
            finishCompositionHandler()
        } else {
            clearPreview()
        }
    }

    func sendKey(_ key: KeyboardKey.Key, modifiers: UInt8) {
        finishComposition()
        guard inputReady, let revision = media.captureRevision else { return }
        let tab = key == .tab && (modifiers == 0 || modifiers == 8)
        if waitingFocus != nil, !pendingInput.isEmpty || tab || modifiers == 0 && key == .space {
            pendingInput.append(.key(key, modifiers))
            return
        }
        sequence = nextSequence()
        guard media.send(.key(KeyboardKey(sequence: sequence, captureRevision: revision, key: key, modifiers: modifiers))) else {
            if !media.isTransportClosing { stopAfterMediaFailure() }
            return
        }
        if tab { expectFocus(sequence) }
    }

    private func sendPreview() {
        guard let revision = media.captureRevision else { return }
        let sequence = nextSequence()
        let start = composition ?? sequence
        if media.send(.preview(KeyboardPreview(sequence: sequence, captureRevision: revision, composition: start, focus: inputFocus))) {
            composition = start
            pendingPreview = sequence
        }
    }

    private func confirmPreview(_ sequence: UInt64) {
        guard pendingPreview == sequence else { return }
        pendingPreview = nil
        if previewChangedWhileWaiting {
            previewChangedWhileWaiting = false
            sendPreview()
        } else if keyboardField == .text, previewText != nil, !previewHidden {
            previewText = previewRaw ?? Self.previewMask
        }
    }

    // 入力を続けられない間は変換中の文字を伏せ、変換が終わるまで新しく表示しない。
    func hidePreviewUntilFinished() {
        guard previewText != nil else { return }
        previewHidden = true
        previewText = Self.previewMask
    }

    // 修飾キーを切り替えたら、入力先の確認を待っているキーを取り消す。
    func cancelPendingInput() {
        guard !pendingInput.isEmpty else { return }
        pendingInput.removeAll()
        showToast(Self.textRejectedMessage, long: true)
    }

    // Macの入力欄が変わったら、確認済みの入力先を取り消す。
    private func setKeyboardField(_ field: KeyboardField) {
        guard keyboardField != field || inputFocus != nil else { return }
        inputFocus = nil
        if waitingFocus == nil { pendingInput.removeAll() }
        keyboardField = field
        // すでにMacの入力先が変わったので、前の欄の未確定文字を新しい欄に送らない。
        if previewText != nil {
            discardCompositionHandler?()
            clearPreview()
            showToast(Self.textRejectedMessage, long: true)
        }
    }

    private func clearPreview() {
        previewHidden = false
        previewText = nil
        previewRaw = nil
        pendingPreview = nil
        previewChangedWhileWaiting = false
        composition = nil
    }

    private func nextSequence() -> UInt64 {
        sequence += 1
        return sequence
    }

    private func expectFocus(_ sequence: UInt64) {
        if !pendingInput.isEmpty {
            pendingInput.removeAll()
            showToast(Self.textRejectedMessage)
        }
        waitingFocus = sequence
        inputFocus = nil
        focusWait?.cancel()
        focusWait = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self, self.waitingFocus == sequence else { return }
            let dropped = !self.pendingInput.isEmpty
            self.clearFocusWait()
            if dropped { self.showToast(Self.textRejectedMessage) }
        }
    }

    private func confirmFocus(_ sequence: UInt64, field: KeyboardField?) {
        guard waitingFocus == sequence else { return }
        focusWait?.cancel()
        focusWait = nil
        waitingFocus = nil
        guard let field else {
            if !pendingInput.isEmpty { showToast(Self.textRejectedMessage) }
            pendingInput.removeAll()
            return
        }
        keyboardField = field
        inputFocus = sequence
        let queued = pendingInput
        pendingInput.removeAll()
        for item in queued {
            switch item {
            case let .text(text): sendText(text)
            case let .key(key, modifiers): sendKey(key, modifiers: modifiers)
            case .preview: if previewRaw != nil, pendingPreview == nil { sendPreview() }
            }
        }
    }

    private func clearFocusWait() {
        focusWait?.cancel()
        focusWait = nil
        waitingFocus = nil
        inputFocus = nil
        pendingInput.removeAll()
    }

    @discardableResult
    private func sendPointer(_ normalized: CGPoint, action: PointerInput.Action, modifiers: UInt8 = 0) -> Bool {
        guard inputReady, pointerLayoutReady, let revision = media.pointerLayout?.revision ?? media.captureRevision,
              (0..<1).contains(normalized.x), (0..<1).contains(normalized.y) else { return false }
        let x = UInt32((normalized.x * 1_000_000).rounded())
        let y = UInt32((normalized.y * 1_000_000).rounded())
        sequence = nextSequence()
        let sent = media.send(.pointer(PointerInput(sequence: sequence, captureRevision: revision, x: min(x, 999_999), y: min(y, 999_999),
                                                    action: action, modifiers: modifiers)))
        // チャネルが閉じる途中なら、切断処理に任せてMacからの終了理由を受け取る。
        if !sent, !media.isTransportClosing { stopAfterMediaFailure() }
        return sent
    }

    // MARK: - クリップボード

    func copyToMac() {
        guard inputReady, pendingClipboard == nil, let revision = media.captureRevision else { return }
        clipboardChangeCount = UIPasteboard.general.changeCount
        guard let text = ClipboardContent.text() else {
            showToast(Self.clipboardUnavailableMessage)
            clipboardChangeCount = nil
            return
        }
        sequence = nextSequence()
        guard media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .prepare)) else {
            showToast(Self.clipboardUnavailableMessage)
            clipboardChangeCount = nil
            return
        }
        pendingClipboard = .send(text)
    }

    func copyFromMac() {
        guard inputReady, pendingClipboard == nil, let revision = media.captureRevision else { return }
        clipboardChangeCount = UIPasteboard.general.changeCount
        sequence = nextSequence()
        guard media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .get)) else {
            showToast(Self.clipboardUnavailableMessage)
            clipboardChangeCount = nil
            return
        }
        pendingClipboard = .receive
    }

    var clipboardReady: Bool { inputReady && pendingClipboard == nil }

    func setAutomaticClipboard(_ enabled: Bool) {
        automaticClipboard = enabled
        if enabled {
            startClipboardLoop()
        } else {
            stopClipboardLoop()
        }
    }

    func resetStatistics() {
        statistics = nil
        previousStatistics = nil
    }

    @discardableResult
    func refreshStatistics() async -> Bool {
        if statistics == nil { statistics = "接続情報を取得しています…" }
        guard let current = await media.statistics() else {
            statistics = "接続情報を取得できませんでした。"
            return false
        }
        statistics = current.message(previous: previousStatistics)
        previousStatistics = current
        return true
    }

    // 他のアプリでコピーした内容は送らず、前面にある間の変更だけを同期する。
    private func startClipboardLoop() {
        guard automaticClipboard, control, activeTarget != nil else { return }
        clipboardStarted = false
        pasteboardCount = UIPasteboard.general.changeCount
        clipboardTask?.cancel()
        clipboardTask = Task { await runClipboardLoop() }
    }

    private func stopClipboardLoop() {
        clipboardTask?.cancel()
        clipboardTask = nil
    }

    private func runClipboardLoop() async {
        while !Task.isCancelled {
            automaticClipboardStep()
            try? await Task.sleep(for: .seconds(1))
        }
    }

    private func automaticClipboardStep() {
        guard automaticClipboard, inputReady, pendingClipboard == nil, let revision = media.captureRevision else { return }
        let count = UIPasteboard.general.changeCount
        sequence = nextSequence()
        if !clipboardStarted {
            if media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .autoStart)) {
                pendingClipboard = .autoPoll(count)
            } else {
                stopAutomaticClipboard()
            }
        } else if count != pasteboardCount {
            if ClipboardContent.text() == lastRemoteClipboard {
                pasteboardCount = count
                return
            }
            lastRemoteClipboard = nil
            guard ClipboardContent.automaticAllowed() else {
                pasteboardCount = count
                return
            }
            if media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .autoPrepare)) {
                pendingClipboard = .autoPrepare(count)
            } else {
                stopAutomaticClipboard()
            }
        } else if media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .autoPoll)) {
            pendingClipboard = .autoPoll(count)
        } else {
            stopAutomaticClipboard()
        }
    }

    private func stopAutomaticClipboard() {
        setAutomaticClipboard(false)
        showToast("自動同期を停止しました。Macの共有設定と接続を確認してください。")
    }

    private func clipboardUnchanged() -> Bool {
        guard let clipboardChangeCount else { return false }
        return UIPasteboard.general.changeCount == clipboardChangeCount
    }

    private func failManualClipboard(_ message: String) {
        showToast(message)
        pendingClipboard = nil
        clipboardChangeCount = nil
    }

    // Macから受け取った内容は、ほかのAppleデバイスへ転送しない。
    private func writePasteboard(_ text: String) {
        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: text]], options: [.localOnly: true])
        pasteboardCount = UIPasteboard.general.changeCount
        lastRemoteClipboard = text
    }

    private func handleManualClipboard(_ action: ManualClipboard.Action, _ result: ClipboardResponse.Result) {
        guard let step = ManualClipboard.step(after: action, result: result, localUnchanged: clipboardUnchanged()) else { return }
        switch step {
        case .sendText:
            guard let text = ClipboardContent.text(), let revision = media.captureRevision else {
                failManualClipboard(Self.clipboardUnavailableMessage)
                return
            }
            sequence = nextSequence()
            if !media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .set(text))) {
                failManualClipboard(Self.clipboardUnavailableMessage)
            }
        case let .write(text):
            writePasteboard(text)
            pendingClipboard = nil
            clipboardChangeCount = nil
            showToast("この端末にコピーしました")
        case let .finish(message):
            pendingClipboard = nil
            clipboardChangeCount = nil
            showToast(message)
        case let .fail(message):
            failManualClipboard(message)
        }
    }

    private func handleClipboard(_ response: ClipboardResponse) {
        switch pendingClipboard {
        case .autoPoll, .autoPrepare:
            // 自動同期を止めた後や画面が前面にない間の応答は、同期の状態に反映しない。
            guard automaticClipboard, clipboardTask != nil else {
                pendingClipboard = nil
                return
            }
        default:
            break
        }
        switch pendingClipboard {
        case .send:
            handleManualClipboard(.send, response.result)
            return
        case .receive:
            handleManualClipboard(.receive, response.result)
            return
        default:
            break
        }
        switch (pendingClipboard, response.result) {
        case (.autoPoll, .started):
            clipboardStarted = true
            pendingClipboard = nil
        case let (.autoPrepare(count), .ready):
            pendingClipboard = nil
            guard count == UIPasteboard.general.changeCount, ClipboardContent.automaticAllowed(),
                  let text = ClipboardContent.text(), let revision = media.captureRevision else { return }
            sequence = nextSequence()
            if media.sendClipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: .autoSet(text))) {
                pendingClipboard = .autoPrepare(count)
            } else {
                stopAutomaticClipboard()
            }
        case let (.autoPrepare(count), .ok):
            pasteboardCount = count
            pendingClipboard = nil
        case (.autoPrepare, .changed):
            // 両端でコピーしたときはどちらも上書きせず、この端末の変更は送らない。
            pasteboardCount = UIPasteboard.general.changeCount
            pendingClipboard = nil
        case let (.autoPoll(count), .text(text)):
            pendingClipboard = nil
            let current = UIPasteboard.general.changeCount
            guard current == count, count == pasteboardCount else {
                pasteboardCount = current
                return
            }
            writePasteboard(text)
        case (.autoPoll, .unavailable), (.autoPrepare, .unavailable):
            pendingClipboard = nil
            setAutomaticClipboard(false)
            showToast("自動同期を停止しました。Macの共有設定と接続を確認してください。")
        case (.autoPoll, _), (.autoPrepare, _):
            pendingClipboard = nil
        default:
            break
        }
    }

    // MARK: - 表示

    func showToast(_ message: String, long: Bool = false) {
        toast = message
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(long ? 10 : 4))
            guard !Task.isCancelled else { return }
            self?.toast = nil
        }
    }

    private static func icon(_ data: Data) -> UIImage? {
        guard !data.isEmpty, let image = UIImage(data: data),
              (1...96).contains(image.size.width), (1...96).contains(image.size.height) else { return nil }
        return image
    }

    private static func registrationMessage(_ error: Error) -> String? {
        switch error {
        case HostConnectionError.authenticationRejected:
            "Macがこの端末の登録を確認できませんでした。このMacのKomadoで発行したQRコードで登録し直してください。"
        case HostConnectionError.certificateRejected:
            "登録したMacの証明書を確認できませんでした。Macで登録をリセットした場合は、このMacのKomadoで発行した新しいQRコードを読み取ってください。"
        case DeviceSigningKey.KeyError.unavailable:
            "端末の登録に使う鍵を利用できません。このMacのKomadoで発行したQRコードで登録し直してください。"
        default:
            nil
        }
    }

    private static func failureStatus(_ error: Error) -> String? {
        switch error {
        case HostConnectionError.permissionRequired(.screenRecording):
            "Macのシステム設定で、Komadoに画面収録を許可してください。"
        case HostConnectionError.permissionRequired(.accessibility):
            "操作するには、MacのKomadoで「概要」を開き、「アクセシビリティ」の「許可を求める…」を押してください。"
        case HostConnectionError.sessionInactive:
            "MacでKomadoを起動したユーザーに戻り、必要ならロックを解除してから接続し直してください。"
        case let HostConnectionError.protocolMismatch(macNeedsUpdate):
            macNeedsUpdate
                ? "MacのKomadoが古いため接続できません。MacのKomadoを最新版に更新してください。"
                : "この端末のKomadoが古いためMacに接続できません。Komadoを最新版に更新してください。"
        case let HostConnectionError.sessionEnded(reason):
            switch reason {
            case .hostStopped: "Macで共有が停止されました。"
            case .captureFailed: "Macで画面共有に失敗しました。MacのKomadoを確認してください。"
            case .displaySleep: "Macのディスプレイがスリープしたため、共有を終了しました。Macのスリープを解除してから、もう一度開いてください。"
            }
        default:
            nil
        }
    }
}
