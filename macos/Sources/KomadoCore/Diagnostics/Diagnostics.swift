import Foundation
import os

// 画面、入力、クリップボードの内容と端末名は記録せず、状態の変化と失敗の種類だけを残す。
public enum Diagnostics {
    public static let subsystem = "me.mallows.komado"
    public static let signaling = Logger(subsystem: subsystem, category: "signaling")
    public static let host = Logger(subsystem: subsystem, category: "host")
    public static let media = Logger(subsystem: subsystem, category: "media")

    public static func describe(_ error: Error) -> String {
        let error = error as NSError
        return "\(error.domain)#\(error.code)"
    }
}
