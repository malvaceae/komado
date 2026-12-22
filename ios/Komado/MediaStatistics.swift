import Foundation
@preconcurrency import LiveKitWebRTC

struct MediaStatistics: Sendable {
    let width: Int?
    let height: Int?
    let framesPerSecond: Double?
    let roundTripSeconds: Double?
    let jitterSeconds: Double?
    let codec: String?
    let decoder: String?
    let framesDropped: Double?
    let iceState: String?
    private let sample: Sample?

    private struct Sample: Sendable {
        let stream: String
        let timestampUs: Double
        let bytes: Double?
        let packetsReceived: Double?
        let packetsLost: Double?
        let totalDecodeSeconds: Double?
        let framesDecoded: Double?
    }

    init(report: LKRTCStatisticsReport) {
        let stats = report.statistics
        let inbound = stats.values.first {
            $0.type == "inbound-rtp" && (($0.values["kind"] as? String) == "video" || ($0.values["mediaType"] as? String) == "video")
        }
        let members = inbound?.values ?? [:]
        width = Self.dimension(members["frameWidth"])
        height = Self.dimension(members["frameHeight"])
        framesPerSecond = Self.number(members["framesPerSecond"]).flatMap { (0...1000).contains($0) ? $0 : nil }
        let transport = (members["transportId"] as? String).flatMap { stats[$0] }.flatMap { $0.type == "transport" ? $0 : nil }
        let pair = (transport?.values["selectedCandidatePairId"] as? String).flatMap { stats[$0] }
            .flatMap { $0.type == "candidate-pair" ? $0 : nil }
        roundTripSeconds = Self.number(pair?.values["currentRoundTripTime"]).flatMap { (0...3600).contains($0) ? $0 : nil }
        jitterSeconds = Self.seconds(members["jitter"])
        codec = (members["codecId"] as? String).flatMap { stats[$0] }.flatMap { $0.type == "codec" ? $0 : nil }
            .flatMap { $0.values["mimeType"] as? String }
            .flatMap { $0.lowercased().hasPrefix("video/") ? String($0.dropFirst(6)) : nil }
        decoder = (members["decoderImplementation"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        framesDropped = Self.count(members["framesDropped"])
        iceState = transport?.values["iceState"] as? String
        if let inbound {
            sample = Sample(stream: inbound.id, timestampUs: inbound.timestamp_us,
                            bytes: Self.count(members["bytesReceived"]),
                            packetsReceived: Self.count(members["packetsReceived"]),
                            packetsLost: Self.count(members["packetsLost"], allowNegative: true),
                            totalDecodeSeconds: Self.seconds(members["totalDecodeTime"]),
                            framesDecoded: Self.count(members["framesDecoded"]))
        } else {
            sample = nil
        }
    }

    func message(previous: MediaStatistics?) -> String {
        let unknown = "取得できません"
        let size = width.flatMap { width in height.map { "\(width) × \($0) px" } } ?? unknown
        let fps = framesPerSecond.map { String(format: "%.1f fps", $0) } ?? unknown
        let rtt = roundTripSeconds.map { String(format: "%.0f ms", $0 * 1000) } ?? unknown
        let jitter = jitterSeconds.map { String(format: "%.1f ms", $0 * 1000) } ?? unknown
        let dropped = framesDropped.map { String(format: "%.0f", $0) } ?? unknown
        let interval = previous.flatMap { since($0) }
        let measuring = previous == nil ? "計測中" : unknown
        let loss = interval?.loss.map { String(format: "%.1f%%", $0) } ?? measuring
        let bitrate = interval?.bitsPerSecond.map { String(format: "%.2f Mbps", $0 / 1_000_000) } ?? measuring
        let decode = interval?.decodeSeconds.map { String(format: "%.1f ms", $0 * 1000) } ?? measuring
        let connection: String
        switch iceState {
        case "new": connection = "準備中"
        case "checking": connection = "接続を確認中"
        case "connected", "completed": connection = "接続済み"
        case "disconnected": connection = "切断"
        case "failed": connection = "接続失敗"
        case "closed": connection = "終了"
        default: connection = unknown
        }
        return """
        受信映像サイズ：\(size)
        デコード後のフレームレート：\(fps)
        通信の往復時間：\(rtt)
        パケット到着間隔のばらつき：\(jitter)
        映像の接続状態：\(connection)
        映像コーデック：\(codec ?? unknown)
        映像デコーダー：\(decoder ?? unknown)
        1フレームの平均デコード時間：\(decode)
        直近のパケット損失率：\(loss)
        表示されなかったフレーム数 (累計)：\(dropped)
        映像受信ビットレート：\(bitrate)

        往復時間は操作が画面に反映されるまでの時間とは異なります。
        """
    }

    private func since(_ previous: MediaStatistics) -> (bitsPerSecond: Double?, loss: Double?, decodeSeconds: Double?)? {
        guard let current = sample, let old = previous.sample else { return nil }
        let elapsed = current.timestampUs - old.timestampUs
        guard current.stream == old.stream, elapsed.isFinite, elapsed > 0 else { return nil }
        func delta(_ now: Double?, _ before: Double?) -> Double? {
            guard let now, let before else { return nil }
            let value = now - before
            return value.isFinite && value >= 0 ? value : nil
        }
        let bits = delta(current.bytes, old.bytes).map { $0 * 8_000_000 / elapsed }.flatMap { $0.isFinite ? $0 : nil }
        let received = delta(current.packetsReceived, old.packetsReceived)
        let loss: Double?
        if let received, let lostNow = current.packetsLost, let lostBefore = old.packetsLost {
            let lost = lostNow - lostBefore
            let expected = received + lost
            loss = expected.isFinite && expected > 0 ? max(lost, 0) / expected * 100 : nil
        } else {
            loss = nil
        }
        let frames = delta(current.framesDecoded, old.framesDecoded)
        let decode = delta(current.totalDecodeSeconds, old.totalDecodeSeconds)
        let average = frames.flatMap { frames in frames > 0 ? decode.map { $0 / frames } : nil }
        return (bits, loss, average)
    }

    private static func dimension(_ value: NSObject?) -> Int? {
        guard let number = number(value), number >= 1, number <= 32768, number.rounded() == number else { return nil }
        return Int(number)
    }

    private static func count(_ value: NSObject?, allowNegative: Bool = false) -> Double? {
        guard let number = number(value), allowNegative || number >= 0, number.rounded() == number else { return nil }
        return number
    }

    private static func seconds(_ value: NSObject?) -> Double? {
        guard let number = number(value), number >= 0, (number * 1000).isFinite else { return nil }
        return number
    }

    private static func number(_ value: NSObject?) -> Double? {
        guard let number = (value as? NSNumber)?.doubleValue, number.isFinite else { return nil }
        return number
    }
}
