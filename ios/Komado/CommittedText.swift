import Foundation
import KomadoProtocol

enum CommittedText {
    static let maximumBytes = 1024 * 1024

    static func messages(_ text: String, captureRevision: UInt64, composition: UInt64?, focus: UInt64?,
                         nextSequence: () -> UInt64) -> [KeyboardText]? {
        let normalized = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        guard let parts = chunks(normalized), !parts.isEmpty else { return nil }
        return parts.enumerated().map { index, part in
            KeyboardText(sequence: nextSequence(), captureRevision: captureRevision, text: part,
                         isLastChunk: index == parts.count - 1, composition: composition, focus: focus)
        }
    }

    private static func chunks(_ text: String) -> [String]? {
        guard !text.isEmpty, text.utf8.count <= maximumBytes else { return nil }
        var parts: [String] = []
        var current = ""
        var size = 0
        for character in text {
            let piece = String(character)
            if piece.unicodeScalars.contains(where: {
                ($0.value < 32 && $0.value != 9 && $0.value != 10) || (0x7f...0x9f).contains($0.value)
            }) { return nil }
            let length = piece.utf8.count
            if length > 512 { return nil }
            if size + length > 512 {
                parts.append(current)
                current = ""
                size = 0
            }
            current += piece
            size += length
        }
        if !current.isEmpty { parts.append(current) }
        return parts
    }
}
