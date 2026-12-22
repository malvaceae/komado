// 端末名とMacの名前に共通の規則。Androidの `Host.validName` と `protocol/schemas/` の定義と同じにする。
enum DisplayName {
    static func isValid(_ name: String) -> Bool {
        name.utf8.count <= 256 &&
            name.unicodeScalars.contains { !$0.properties.isWhitespace && $0 != "\u{FEFF}" } &&
            !name.unicodeScalars.contains { $0.value <= 0x1F || (0x7F...0x9F).contains($0.value) }
    }
}
