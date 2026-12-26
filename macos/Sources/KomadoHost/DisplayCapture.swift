import AppKit
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
import KomadoCore
import ScreenCaptureKit
import LiveKitWebRTC

enum CaptureFrameRate: Int, CaseIterable {
    case reduced = 15, standard = 30

    var minimumInterval: CMTime { CMTime(value: 1, timescale: CMTimeScale(rawValue)) }
}

struct CaptureLimits: Equatable {
    static let highResolutionCodecs = ["AV1", "VP9", "VP8"]
    private(set) var maximumMacroblocks: Int
    let frameRate: CaptureFrameRate

    init(resolution: CaptureResolution = .standard, frameRate: CaptureFrameRate = .standard) {
        maximumMacroblocks = resolution.maximumMacroblocks
        self.frameRate = frameRate
    }

    var exceedsH264Level31: Bool { maximumMacroblocks > CaptureResolution.h264Level31Macroblocks }

    func negotiated(codec: String?) -> Self {
        if let codec, Self.highResolutionCodecs.contains(codec) { return self }
        var result = self
        result.maximumMacroblocks = min(maximumMacroblocks, CaptureResolution.h264Level31Macroblocks)
        return result
    }
}

enum CaptureResolution: String, CaseIterable, Identifiable {
    case standard, reduced
    static let h264Level31Macroblocks = 3600
    var id: String { rawValue }
    var label: String {
        switch self {
        case .standard: "標準 (最大約208万画素)"
        case .reduced: "低解像度 (最大約41万画素)"
        }
    }
    var maximumMacroblocks: Int {
        switch self {
        case .standard: 8160
        case .reduced: 1620
        }
    }
}

@MainActor
final class DisplayCapture {
    enum CaptureError: Error {
        case permissionRequired, invalidDimensions, targetUnavailable, startTimedOut, audioUpdateTimedOut, filterUpdateTimedOut
    }
    enum StopReason: Sendable {
        case sourceUnavailable, audioUnavailable, userStopped, permissionRequired, failed

        init(error: Error) {
            switch error {
            case CaptureError.targetUnavailable: self = .sourceUnavailable
            case CaptureError.permissionRequired, HostPermission.screenRecording: self = .permissionRequired
            default:
                switch (error as? SCStreamError)?.code {
                case .noCaptureSource, .noDisplayList, .noWindowList: self = .sourceUnavailable
                case .failedToStartAudioCapture, .failedToStopAudioCapture: self = .audioUnavailable
                case .userStopped: self = .userStopped
                case .userDeclined: self = .permissionRequired
                default: self = .failed
                }
            }
        }
    }

    private let stream: SCStream
    private let bridge: DisplayFrameBridge
    private let configuration: SCStreamConfiguration
    private let windowResolution: (scale: Double, maximumMacroblocks: Int)?
    private var stopped = false
    private var audioOutputAdded = false
    private var windowWatch: Task<Void, Never>?
    private var usingFullscreenDisplay = false
    private(set) var attachedPanel: FocusedWindow.Panel?
    var pointerLayout: PointerLayout? { bridge.pointerLayout }
    var pointerRevision: UInt64 { pointerLayout?.revision ?? 1 }
    var hasFrame: Bool { bridge.activeLayout != nil }
    var frameMapping: CaptureFrameMapping? {
        guard let layout = bridge.activeLayout, windowResolution == nil || !layout.changed else { return nil }
        return layout.current
    }
    var needsNewWindowMapping: Bool { windowResolution != nil && bridge.activeLayout?.changed == true }

    private init(stream: SCStream, bridge: DisplayFrameBridge, configuration: SCStreamConfiguration,
                 windowResolution: (scale: Double, maximumMacroblocks: Int)?) {
        self.stream = stream
        self.bridge = bridge
        self.configuration = configuration
        self.windowResolution = windowResolution
    }

    static func start(display: SCDisplay, source: LKRTCVideoSource, route: MediaSessionGate,
                      limits: CaptureLimits = CaptureLimits(), audio: AudioCapture? = nil,
                      onStopped: @escaping @Sendable (StopReason) -> Void) async throws -> DisplayCapture {
        let size = try dimensions(width: display.width, height: display.height, scale: displayScale(for: display.frame) ?? 1,
                                  maximumMacroblocks: limits.maximumMacroblocks)
        return try await start(filter: SCContentFilter(display: display, excludingWindows: []),
                               size: size, source: source, route: route, frameRate: limits.frameRate, audio: audio, onStopped: onStopped)
    }

    static func fillsDisplay(_ frame: CGRect, on display: CGRect, fullscreen: Bool) -> Bool {
        frame == display || (fullscreen && display.contains(frame) && frame.width == display.width && frame.maxY == display.maxY)
    }

    static func start(window: SCWindow, displays: [SCDisplay], element: AXUIElement? = nil, source: LKRTCVideoSource, route: MediaSessionGate,
                      limits: CaptureLimits = CaptureLimits(), audio: AudioCapture? = nil,
                      onLayoutChanged: (@Sendable () -> Void)? = nil, onTitleChanged: (@MainActor (String) async -> Void)? = nil,
                      onStopped: @escaping @Sendable (StopReason) -> Void) async throws -> DisplayCapture {
        // フルスクリーンではツールバーが別ウインドウになり、親の寸法に含まれないことがある。
        let fullscreen = element.map(WindowActions.isFullscreen) ?? false
        let display = displays.first { fillsDisplay(window.frame, on: $0.frame, fullscreen: fullscreen) }
        let target = window.owningApplication.map {
            ControlWindowSnapshot(id: window.windowID, processID: $0.processID, bounds: window.frame)
        }
        let panel = window.isOnScreen ? target.flatMap { snapshot in
            element.flatMap { FocusedWindow.attachedPanel(for: $0, target: snapshot) }
        } : nil
        let visible = window.isOnScreen ? display : nil
        let selection = await windowFilter(window, fullscreen: visible, checkPanel: panel != nil,
                                           element: element, target: target)
        let frame = display?.frame ?? selection.panel?.captureBounds ?? window.frame
        let scale = displayScale(for: frame) ?? 1
        let size = try windowDimensions(frame: frame, scale: scale, maximumMacroblocks: limits.maximumMacroblocks)
        let result = try await start(filter: selection.filter, size: size, source: source, route: route, frameRate: limits.frameRate, audio: audio,
                                     windowResolution: (scale, limits.maximumMacroblocks), target: target, crop: selection.crop,
                                     onLayoutChanged: onLayoutChanged, onStopped: onStopped)
        result.usingFullscreenDisplay = visible != nil
        result.attachedPanel = selection.panel
        result.watchWindow(window, display: display, element: element, onTitleChanged: onTitleChanged)
        return result
    }

    private static func windowFilter(_ window: SCWindow, fullscreen: SCDisplay?, checkPanel: Bool,
                                     element: AXUIElement?, target: ControlWindowSnapshot?) async
        -> (filter: SCContentFilter, crop: CGRect, panel: FocusedWindow.Panel?) {
        if checkPanel, let element, let target,
           let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: true),
           let panel = FocusedWindow.attachedPanel(for: element, target: target),
           let extra = content.windows.first(where: {
               $0.windowID == panel.window.id && $0.owningApplication?.processID == panel.window.processID && $0.frame == panel.window.bounds
           }),
           let display = fullscreen ?? content.displays.first(where: { $0.frame.contains(panel.captureBounds) }) {
            // 変換候補や確認ダイアログは子ウインドウに含まれないことがある。親と照合したものだけを追加する。
            let crop = fullscreen == nil ? panel.captureBounds.offsetBy(dx: -display.frame.minX, dy: -display.frame.minY) : .zero
            return (SCContentFilter(display: display, including: [window, extra]), crop, panel)
        }
        if let fullscreen { return (SCContentFilter(display: fullscreen, including: [window]), .zero, nil) }
        return (SCContentFilter(desktopIndependentWindow: window), .zero, nil)
    }

    private func watchWindow(_ window: SCWindow, display: SCDisplay?, element: AXUIElement?,
                             onTitleChanged: (@MainActor (String) async -> Void)?) {
        guard let pid = window.owningApplication?.processID else { return }
        var lastTitle: String?
        windowWatch = WindowChangeMonitor.watch(processID: pid) { [weak self] in
            guard let self, !self.stopped else { return true }
            if let state = ControlWindowSnapshot.windowState(withID: window.windowID), state.window.processID == pid {
                do { try await self.refreshWindow(window, display: display, element: element, state: state) }
                catch {
                    if !Task.isCancelled { self.bridge.captureFailed(.init(error: error)) }
                    return true
                }
                let title = WindowCatalog.displayTitle(state.title)
                if !Task.isCancelled, title != lastTitle {
                    lastTitle = title
                    await onTitleChanged?(title)
                }
                return false
            }
            // 閉じても収録終了の通知が届かず、収録一覧にだけウインドウが残る場合がある。
            guard let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false),
                  let windows = try? await WindowCatalog.shareableWindows(for: pid, among: content.windows),
                  !Task.isCancelled else { return false }
            guard !windows.contains(where: { $0.windowID == window.windowID }) else { return false }
            self.bridge.captureFailed(.sourceUnavailable)
            return true
        }
    }

    private func includeChildWindows(_ include: Bool) async throws {
        guard #available(macOS 14.2, *), configuration.includeChildWindows != include else { return }
        configuration.includeChildWindows = include
        try await updateConfiguration()
    }

    private func updateConfiguration() async throws {
        try await Self.captureCompletion(timeoutError: .filterUpdateTimedOut) {
            stream.updateConfiguration(configuration, completionHandler: $0)
        }
    }

    private func refreshWindow(_ window: SCWindow, display: SCDisplay?, element: AXUIElement?,
                               state: ControlWindowSnapshot.State) async throws {
        let bounds = state.window.bounds
        let visible = state.isOnScreen && display.map { Self.fillsDisplay(bounds, on: $0.frame, fullscreen: true) } == true
        // デスクトップの移動中は親とツールバーが別々に動き、一時的に画面より広く収録される。
        if let display, !visible {
            let sameSize = bounds.size == window.frame.size
            bridge.setExpectedSourceSize(sameSize ? display.frame.size : nil)
            try await includeChildWindows(!sameSize || window.frame != display.frame)
        } else if bounds.size != window.frame.size {
            bridge.setExpectedSourceSize(nil)
        }
        let panel = state.isOnScreen ? element.flatMap { FocusedWindow.attachedPanel(for: $0, target: state.window) } : nil
        guard !Task.isCancelled, visible != usingFullscreenDisplay || panel != attachedPanel else { return }
        // 移動中はAXとウインドウ一覧の位置が一時的にずれるため、収録対象の取得後にもう一度照合する。
        let checkPanel = state.isOnScreen && (panel != nil || attachedPanel != nil)
        let selection = await Self.windowFilter(window, fullscreen: visible ? display : nil, checkPanel: checkPanel,
                                                element: element, target: state.window)
        guard !Task.isCancelled, visible != usingFullscreenDisplay || selection.panel != attachedPanel else { return }
        // 範囲とフィルタは一度に更新できないため、途中の寸法を新しいタップ座標として扱わない。
        let changingCrop = selection.crop != configuration.sourceRect
        if changingCrop, let windowResolution {
            let frame = selection.panel?.captureBounds ?? bounds
            let size = try Self.windowDimensions(frame: frame, scale: windowResolution.scale,
                                                 maximumMacroblocks: windowResolution.maximumMacroblocks)
            bridge.beginCropUpdate(from: attachedPanel?.captureBounds ?? bounds, to: frame,
                                   frameSize: CGSize(width: size.width, height: size.height))
            Self.configureFrame(configuration, size: size, crop: selection.crop)
            try await updateConfiguration()
        }
        try await Self.captureCompletion(timeoutError: .filterUpdateTimedOut) {
            stream.updateContentFilter(selection.filter, completionHandler: $0)
        }
        usingFullscreenDisplay = visible
        attachedPanel = selection.panel
        if changingCrop { bridge.finishCropUpdate() }
        if visible {
            bridge.setExpectedSourceSize(nil)
            try await includeChildWindows(true)
        }
    }

    static func start(application: SCRunningApplication, display: SCDisplay, source: LKRTCVideoSource,
                      route: MediaSessionGate, limits: CaptureLimits = CaptureLimits(), audio: AudioCapture? = nil,
                      onStopped: @escaping @Sendable (StopReason) -> Void) async throws -> DisplayCapture {
        let size = try dimensions(width: display.width, height: display.height, scale: displayScale(for: display.frame) ?? 1,
                                  maximumMacroblocks: limits.maximumMacroblocks)
        let filter = SCContentFilter(display: display, including: [application], exceptingWindows: [])
        return try await start(filter: filter, size: size, source: source, route: route, frameRate: limits.frameRate, audio: audio, onStopped: onStopped)
    }

    private static func start(filter: SCContentFilter, size: (width: Int, height: Int), source: LKRTCVideoSource,
                              route: MediaSessionGate, frameRate: CaptureFrameRate, audio: AudioCapture?,
                              windowResolution: (scale: Double, maximumMacroblocks: Int)? = nil,
                              target: ControlWindowSnapshot? = nil, crop: CGRect = .zero, onLayoutChanged: (@Sendable () -> Void)? = nil,
                              onStopped: @escaping @Sendable (StopReason) -> Void) async throws -> DisplayCapture {
        // 静止したウインドウは次のフレームが届かないことがあるため、接続先が受信できる状態になってから送る。
        try await route.waitUntilConnected()
        guard CGPreflightScreenCaptureAccess() else { throw CaptureError.permissionRequired }
        let configuration = SCStreamConfiguration()
        configureFrame(configuration, size: size, crop: crop)
        // エンコーダーが扱うYUVで受け取り、色変換とメモリ転送を減らす。AndroidのWebRTCはBT.601の限定範囲で描画する。
        configuration.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        configuration.colorMatrix = CGDisplayStream.yCbCrMatrix_ITU_R_601_4
        configuration.minimumFrameInterval = frameRate.minimumInterval
        let mappedWindow: ControlWindowSnapshot?
        if #available(macOS 14, *), windowResolution != nil {
            if #available(macOS 14.2, *) { configuration.includeChildWindows = true }
            // 収録中にデスクトップが切り替わっても影を座標の基準に含めない。
            configuration.ignoreShadowsSingleWindow = true
            configuration.ignoreShadowsDisplay = true
            mappedWindow = target
        } else {
            mappedWindow = nil
        }
        configuration.sampleRate = 48_000
        configuration.channelCount = 2
        let bridge = DisplayFrameBridge(source: source, route: route, audio: audio, mappedWindow: mappedWindow,
                                        onLayoutChanged: onLayoutChanged, onStopped: onStopped)
        let stream = SCStream(filter: filter, configuration: configuration, delegate: bridge)
        try stream.addStreamOutput(bridge, type: .screen,
                                   sampleHandlerQueue: DispatchQueue(label: "me.mallows.komado.capture"))
        do {
            try await captureCompletion(timeoutError: .startTimedOut, lateSuccess: { [weak stream] in
                if let stream { try? await stopCapture(stream) }
            }) {
                stream.startCapture(completionHandler: $0)
            }
            try Task.checkCancellation()
            return DisplayCapture(stream: stream, bridge: bridge, configuration: configuration, windowResolution: windowResolution)
        } catch {
            bridge.deactivate()
            switch error {
            case is CancellationError, CaptureError.startTimedOut: try? await stopCapture(stream)
            default: break
            }
            throw error
        }
    }

    func stop() async throws {
        guard !stopped else { return }
        stopped = true
        windowWatch?.cancel()
        windowWatch = nil
        bridge.deactivate()
        do { try await Self.stopCapture(stream) }
        catch let error as SCStreamError where error.code == .attemptToStopStreamState { }
    }

    private static func stopCapture(_ stream: SCStream) async throws {
        try await captureCompletion { stream.stopCapture(completionHandler: $0) }
    }

    private static func captureCompletion(timeoutError: CaptureError? = nil,
                                          lateSuccess: (@MainActor @Sendable () async -> Void)? = nil,
                                          _ request: (@escaping @Sendable (Error?) -> Void) -> Void) async throws {
        // ScreenCaptureKitが完了通知を返さない場合も、収録の切り替えを続けられるようにする。
        let completion = AsyncThrowingStream<Void, Error>(bufferingPolicy: .bufferingOldest(1)) { reply in
            let deadline = Task {
                do { try await Task.sleep(for: .seconds(5)) } catch { return }
                reply.finish(throwing: timeoutError)
            }
            reply.onTermination = { _ in deadline.cancel() }
            request { error in
                if error == nil, case .terminated = reply.yield(()), let lateSuccess {
                    Task { await lateSuccess() }
                }
                reply.finish(throwing: error)
            }
        }
        var iterator = completion.makeAsyncIterator()
        _ = try await iterator.next()
    }

    func setAudioEnabled(_ value: Bool) async throws {
        guard !stopped, configuration.capturesAudio != value else { return }
        if value && !audioOutputAdded {
            // 音声の出力先を追加できない場合も、映像の収録は続ける。
            try stream.addStreamOutput(bridge, type: .audio,
                                       sampleHandlerQueue: DispatchQueue(label: "me.mallows.komado.audio"))
            audioOutputAdded = true
        }
        let previous = configuration.capturesAudio
        configuration.capturesAudio = value
        do {
            try await Self.captureCompletion(timeoutError: .audioUpdateTimedOut) {
                stream.updateConfiguration(configuration, completionHandler: $0)
            }
            try Task.checkCancellation()
        } catch {
            configuration.capturesAudio = previous
            throw error
        }
    }

    static func dimensions(width: Int, height: Int, scale: Double = 1,
                           maximumMacroblocks: Int = CaptureResolution.standard.maximumMacroblocks) throws -> (width: Int, height: Int) {
        guard width >= 2, height >= 2, scale.isFinite, scale > 0,
              Double(width) * scale <= Double(Int32.max), Double(height) * scale <= Double(Int32.max) else { throw CaptureError.invalidDimensions }
        let width = Int((Double(width) * scale).rounded(.up))
        let height = Int((Double(height) * scale).rounded(.up))
        // H.264の上限は縦横それぞれを切り上げた16×16画素のブロック数で決まる。
        let maxSide = Int(Double(max(maximumMacroblocks, CaptureResolution.h264Level31Macroblocks) * 8).squareRoot())
        func size(_ scale: Double) -> (width: Int, height: Int) {
            (max(2, Int(Double(width) * scale) / 2 * 2), max(2, Int(Double(height) * scale) / 2 * 2))
        }
        func fits(_ value: (width: Int, height: Int)) -> Bool {
            let x = (value.width + 15) / 16, y = (value.height + 15) / 16
            return x <= maxSide && y <= maxSide && x * y <= maximumMacroblocks
        }
        let scale = min(1, (Double(maximumMacroblocks * 256) / Double(width) / Double(height)).squareRoot(),
                        Double(maxSide * 16) / Double(max(width, height)))
        if fits(size(scale)) { return size(scale) }
        var low = 0.0, high = scale
        for _ in 0..<32 {
            let middle = (low + high) / 2
            if fits(size(middle)) { low = middle } else { high = middle }
        }
        return size(low)
    }

    func needsRefreshForWindowScale(at frame: CGRect) -> Bool {
        guard let windowResolution, let scale = Self.displayScale(for: frame), scale != windowResolution.scale,
              let size = try? Self.windowDimensions(frame: frame, scale: scale,
                                                    maximumMacroblocks: windowResolution.maximumMacroblocks) else { return false }
        return size.width != configuration.width || size.height != configuration.height
    }

    private static func configureFrame(_ configuration: SCStreamConfiguration, size: (width: Int, height: Int), crop: CGRect) {
        configuration.width = size.width
        configuration.height = size.height
        configuration.sourceRect = crop
        guard !crop.isEmpty else {
            configuration.destinationRect = .zero
            return
        }
        // 画面収録は余白を両端に分けるので、単独ウインドウの収録と同じ左上を原点にする。
        let scale = min(CGFloat(size.width) / crop.width, CGFloat(size.height) / crop.height)
        configuration.destinationRect = CGRect(x: 0, y: 0, width: crop.width * scale, height: crop.height * scale)
    }

    private static func windowDimensions(frame: CGRect, scale: Double, maximumMacroblocks: Int) throws -> (width: Int, height: Int) {
        let width = frame.width, height = frame.height
        guard width.isFinite, height.isFinite, width >= 2, height >= 2,
              width <= Double(Int32.max), height <= Double(Int32.max) else { throw CaptureError.invalidDimensions }
        return try dimensions(width: Int(width.rounded(.up)), height: Int(height.rounded(.up)),
                              scale: scale, maximumMacroblocks: maximumMacroblocks)
    }

    private static func displayScale(for frame: CGRect) -> Double? {
        let screens = NSScreen.screens.compactMap { screen -> (area: CGFloat, scale: Double)? in
            guard let id = (screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?.uint32Value else { return nil }
            let intersection = frame.intersection(CGDisplayBounds(id))
            guard !intersection.isNull, !intersection.isEmpty else { return nil }
            return (intersection.width * intersection.height, Double(screen.backingScaleFactor))
        }
        return screens.max(by: { $0.area < $1.area })?.scale
    }
}

struct CaptureLayout {
    private var initial: CaptureFrameMapping?
    private(set) var current: CaptureFrameMapping?
    private(set) var changed = false
    var expectedSourceSize: CGSize? { didSet { releaseOnMatch = false } }
    private var releaseOnMatch = false
    private var expectedFrameSize: CGSize?
    private var changingCoordinates = false
    private(set) var pointerLayout: PointerLayout?

    mutating func beginCropUpdate(from previous: CGRect, to next: CGRect, frameSize: CGSize) {
        expectedSourceSize = next.size
        expectedFrameSize = frameSize
        changingCoordinates = previous != next
        // 同じ範囲と解像度でフィルタだけを切り替えるときに座標を消すと、ドラッグが中断される。
        if changingCoordinates || current?.frameSize != frameSize || current?.sourceSize != next.size {
            current = nil
        }
    }

    mutating func finishCropUpdate() { releaseOnMatch = true }

    @discardableResult mutating func update(_ mapping: CaptureFrameMapping?, windowSizeUnchanged: Bool = false) -> Bool {
        if let expectedFrameSize, let mapping, mapping.frameSize != expectedFrameSize { return false }
        if let expectedSourceSize, let mapping, let size = mapping.sourceSize {
            guard mapping.sourceSizeMatches(expectedSourceSize) else { return false }
            // 小さなはみ出しでは出力の画素数が変わらず、変更前のフレームも丸め誤差の範囲に入る。
            if changingCoordinates, let initial, mapping.hasSameCoordinates(as: initial),
               size.width.rounded() != expectedSourceSize.width.rounded() ||
               size.height.rounded() != expectedSourceSize.height.rounded() { return false }
        }
        if releaseOnMatch, mapping != nil { expectedSourceSize = nil }
        if current == mapping { return true }
        current = mapping
        guard let mapping else { return true }
        let moved = initial.map { !mapping.hasSameCoordinates(as: $0, windowSizeUnchanged: windowSizeUnchanged) } ?? false
        // メニューやシートの開閉だけでも収録範囲は変わる。親が同じ大きさなら座標だけを更新する。
        if changingCoordinates || (moved && windowSizeUnchanged) {
            changingCoordinates = false
            pointerLayout = PointerLayout(revision: (pointerLayout?.revision ?? 1) + 1,
                                          width: Int(mapping.frameSize.width), height: Int(mapping.frameSize.height))
            initial = mapping
        } else if moved {
            changed = true
        } else if initial == nil {
            initial = mapping
        }
        return true
    }
}

private final class DisplayFrameBridge: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var active = true
    private var layout = CaptureLayout()
    private var lastFrame: (buffer: LKRTCCVPixelBuffer, time: CMTime)?
    private var firstFrameTime: CMTime?
    private let source: LKRTCVideoSource
    private let audio: AudioCapture?
    private let capturer: LKRTCVideoCapturer
    private let route: MediaSessionGate
    private let mappedWindow: ControlWindowSnapshot?
    private let onLayoutChanged: (@Sendable () -> Void)?
    private var inputIndicatorMapping: CaptureFrameMapping?
    private var contentScale: CGFloat?
    private let onStopped: @Sendable (DisplayCapture.StopReason) -> Void

    init(source: LKRTCVideoSource, route: MediaSessionGate, audio: AudioCapture?, mappedWindow: ControlWindowSnapshot?,
         onLayoutChanged: (@Sendable () -> Void)?, onStopped: @escaping @Sendable (DisplayCapture.StopReason) -> Void) {
        self.source = source
        self.audio = audio
        self.capturer = LKRTCVideoCapturer(delegate: source)
        self.route = route
        self.mappedWindow = mappedWindow
        self.onLayoutChanged = onLayoutChanged
        self.onStopped = onStopped
    }

    func deactivate() {
        lock.withLock {
            active = false
            lastFrame = nil
        }
    }
    var activeLayout: CaptureLayout? { lock.withLock { active && lastFrame != nil ? layout : nil } }

    var pointerLayout: PointerLayout? { lock.withLock { layout.pointerLayout } }

    func beginCropUpdate(from previous: CGRect, to next: CGRect, frameSize: CGSize) {
        lock.withLock {
            layout.beginCropUpdate(from: previous, to: next, frameSize: frameSize)
            if previous != next { firstFrameTime = nil }
        }
    }

    func setExpectedSourceSize(_ size: CGSize?) {
        lock.withLock { layout.expectedSourceSize = size }
    }

    func finishCropUpdate() {
        lock.withLock { layout.finishCropUpdate() }
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        captureFailed(.init(error: error))
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        if type == .audio {
            if activeLayout != nil, route.isAllowed { audio?.capture(sampleBuffer) }
            return
        }
        guard type == .screen else { return }
        guard sampleBuffer.isValid,
              let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
                as? [[SCStreamFrameInfo: Any]],
              let statusValue = attachments.first?[.status] as? Int, let status = SCFrameStatus(rawValue: statusValue) else {
            captureFailed()
            return
        }
        let timestamp = CMTimeConvertScale(sampleBuffer.presentationTimeStamp, timescale: 1_000_000_000, method: .default)
        switch CaptureFrameStatusPolicy.action(for: status) {
        case .reset:
            inputIndicatorMapping = nil
            lock.withLock {
                lastFrame = nil
                firstFrameTime = nil
                layout.update(nil)
            }
            return
        case .repeatIfIdle:
            // 静止中もキーフレームの要求に応え、共有開始や収録範囲の変更直後は初回描画を早める。
            lock.withLock {
                guard active, timestamp.isNumeric, let lastFrame, let firstFrameTime else { return }
                let starting = timestamp - firstFrameTime < CMTime(value: 2, timescale: 1)
                let interval = CMTime(value: 1, timescale: starting ? 5 : 1)
                guard timestamp - lastFrame.time >= interval else { return }
                deliver(lastFrame.buffer, at: timestamp)
            }
            return
        case .stop:
            captureFailed()
            return
        case .deliver: break
        }
        guard let image = sampleBuffer.imageBuffer, timestamp.isNumeric else { captureFailed(); return }
        let scale = attachments.first?[.contentScale] as? CGFloat
        let newMapping = Self.frameMapping(attachments: attachments.first!, image: image,
                                           contentScale: mappedWindow == nil ? nil : scale)
        var windowSizeUnchanged = false
        if let mappedWindow, let newMapping,
           lock.withLock({ layout.current != newMapping && !layout.changed }),
           let current = ControlWindowSnapshot.window(withID: mappedWindow.id),
           current.processID == mappedWindow.processID, current.bounds.size == mappedWindow.bounds.size {
            if !newMapping.sourceSizeMatches(current.bounds.size),
               current.extendsToInputIndicator(newMapping, previous: inputIndicatorMapping) {
                inputIndicatorMapping = newMapping
                return
            }
            windowSizeUnchanged = true
        }
        inputIndicatorMapping = nil
        let layoutChanged = lock.withLock {
            guard active else { return false }
            let changed = layout.current != newMapping || contentScale != scale
            guard layout.update(newMapping, windowSizeUnchanged: windowSizeUnchanged) else { return false }
            contentScale = scale
            deliver(LKRTCCVPixelBuffer(pixelBuffer: image), at: timestamp)
            return changed
        }
        if layoutChanged { onLayoutChanged?() }
    }

    // 新しいフレームと再送するフレームには同じロックを使い、送信順を保つ。
    private func deliver(_ buffer: LKRTCCVPixelBuffer, at time: CMTime) {
        route.whileConnected {
            if firstFrameTime == nil { firstFrameTime = time }
            lastFrame = (buffer, time)
            let frame = LKRTCVideoFrame(buffer: buffer, rotation: ._0, timeStampNs: time.value)
            source.capturer(capturer, didCapture: frame)
        }
    }

    func captureFailed(_ reason: DisplayCapture.StopReason = .failed) {
        let notify = lock.withLock {
            guard active else { return false }
            active = false
            lastFrame = nil
            route.endCapture()
            return true
        }
        if notify { onStopped(reason) }
    }

    private static func frameMapping(attachments: [SCStreamFrameInfo: Any], image: CVPixelBuffer,
                                     contentScale: CGFloat?) -> CaptureFrameMapping? {
        guard let dictionary = attachments[.contentRect] as? NSDictionary,
              let rect = CGRect(dictionaryRepresentation: dictionary as CFDictionary),
              let scale = attachments[.scaleFactor] as? CGFloat, scale.isFinite, scale > 0 else { return nil }
        let pixels = CGRect(x: rect.minX * scale, y: rect.minY * scale,
                            width: rect.width * scale, height: rect.height * scale)
        let size = CGSize(width: CVPixelBufferGetWidth(image), height: CVPixelBufferGetHeight(image))
        guard pixels.minX >= -1, pixels.minY >= -1,
              pixels.maxX <= size.width + 1, pixels.maxY <= size.height + 1 else { return nil }
        return CaptureFrameMapping(frameSize: size, contentRect: pixels.intersection(CGRect(origin: .zero, size: size)),
                                   pixelsPerSourcePoint: contentScale.map { $0 * scale })
    }
}

enum CaptureFrameStatusPolicy {
    enum Action { case deliver, repeatIfIdle, reset, stop }
    static func action(for status: SCFrameStatus) -> Action {
        switch status {
        case .complete: return .deliver
        case .idle: return .repeatIfIdle
        // 別のデスクトップのウインドウでは、一時停止後も同じストリームから映像が届く。
        case .started, .suspended: return .reset
        case .blank, .stopped: return .stop
        @unknown default: return .stop
        }
    }
}
