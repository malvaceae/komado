import Foundation

public enum SessionDescriptionLimit {
    public static let maximumBytes = 12_288

    // 複数の回線やアドレスを持つ機器では候補が多く、上限を超えると接続そのものが失敗する。
    // 優先度の低い候補から外して、上限内で最も有望な経路を残す。
    public static func fit(_ sdp: String) -> String? {
        guard sdp.utf8.count > maximumBytes else { return sdp }
        var lines = sdp.components(separatedBy: "\r\n")
        let candidates = Set(lines.filter { $0.hasPrefix("a=candidate:") })
            .sorted { (priority($0) ?? 0, $0) < (priority($1) ?? 0, $1) }
        for candidate in candidates.dropLast() {
            lines.removeAll { $0 == candidate }
            let fitted = lines.joined(separator: "\r\n")
            if fitted.utf8.count <= maximumBytes { return fitted }
        }
        return nil
    }

    private static func priority(_ line: String) -> UInt32? {
        let fields = line.split(separator: " ")
        return fields.count > 3 ? UInt32(fields[3]) : nil
    }
}
