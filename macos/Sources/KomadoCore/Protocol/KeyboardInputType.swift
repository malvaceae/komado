import Foundation

public enum KeyboardInputType: String, CaseIterable, Sendable {
    case unknown, text, secure

    public var message: Data { Data(#"["1","keyboard.inputType","\#(rawValue)"]"#.utf8) }
}
