import KomadoProtocol
@preconcurrency import ScreenCaptureKit

@MainActor
public enum ShareableContentQuery {
    public enum Failure: Error { case unavailable }

    public static func content(excludingDesktopWindows: Bool, onScreenWindowsOnly: Bool) async throws -> SCShareableContent {
        try await request { completion in
            SCShareableContent.getExcludingDesktopWindows(excludingDesktopWindows,
                                                          onScreenWindowsOnly: onScreenWindowsOnly,
                                                          completionHandler: completion)
        }
    }

    static func request(start: (@escaping @Sendable (SCShareableContent?, (any Error)?) -> Void) -> Void) async throws -> SCShareableContent {
        try Task.checkCancellation()
        let (values, reply) = AsyncThrowingStream<SCShareableContent, Error>.makeStream(bufferingPolicy: .bufferingOldest(1))
        let deadline = Task {
            do { try await Task.sleep(for: .seconds(5)) } catch { return }
            reply.finish(throwing: Failure.unavailable)
        }
        defer { deadline.cancel() }
        // ScreenCaptureKitが完了通知を返さない場合も、一覧取得を終えられるようにする。
        start { content, error in
            if (error as? SCStreamError)?.code == .userDeclined {
                reply.finish(throwing: HostPermission.screenRecording)
            } else if error == nil, let content {
                reply.yield(content)
                reply.finish()
            } else { reply.finish(throwing: Failure.unavailable) }
        }
        var iterator = values.makeAsyncIterator()
        guard let content = try await iterator.next() else { throw CancellationError() }
        return content
    }
}
