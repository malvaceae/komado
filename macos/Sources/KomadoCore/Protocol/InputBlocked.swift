import Foundation

public enum InputBlocked: String, CaseIterable {
    case pointerClick = "pointer.click.blocked"
    case keyboardKey = "keyboard.key.blocked"

    public var message: Data { Data(#"["1","\#(rawValue)"]"#.utf8) }
}
