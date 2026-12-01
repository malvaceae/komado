import CoreGraphics
import Foundation

// コンソールのユーザーは画面をロックしても変わらない。
enum ConsoleSession {
    static func isOnConsole() -> Bool {
        isOnConsole(CGSessionCopyCurrentDictionary() as? [String: Any])
    }

    static func isOnConsole(_ properties: [String: Any]?) -> Bool {
        properties?[kCGSessionOnConsoleKey as String] as? Bool == true
    }
}
