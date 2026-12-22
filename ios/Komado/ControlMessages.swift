import Foundation
import KomadoProtocol

enum ControlResponse: Equatable {
    case captureReady(CaptureReady)
    case pointerLayout(PointerLayout)
    case dragAck(UInt64)
    case inputBlocked(InputBlocked)
    case keyboardField(KeyboardField)
    case keyboardFocus(sequence: UInt64, field: KeyboardField?)
    case keyboardPreview(KeyboardPreview)
    case textResult(KeyboardTextResult)
    case clipboard(ClipboardResponse)

    static func decode(_ data: Data) -> ControlResponse? {
        if data == InputBlocked.pointerClick.message { return .inputBlocked(.pointerClick) }
        if data == InputBlocked.keyboardKey.message { return .inputBlocked(.keyboardKey) }
        if data == KeyboardField.text.message { return .keyboardField(.text) }
        if data == KeyboardField.password.message { return .keyboardField(.password) }
        if let ready = try? CaptureReady.decode(data) { return .captureReady(ready) }
        if let layout = try? PointerLayout.decode(data) { return .pointerLayout(layout) }
        if let result = try? KeyboardTextResult.decode(data) { return .textResult(result) }
        if let clipboard = try? ClipboardResponse.decode(data) { return .clipboard(clipboard) }
        guard let fields = (try? JSONSerialization.jsonObject(with: data)) as? [String], fields.first == "1", fields.count >= 3 else {
            return nil
        }
        if fields[1] == "pointer.drag.ack", fields.count == 3, let sequence = UInt64(fields[2]), sequence > 0 {
            return .dragAck(sequence)
        }
        if fields[1] == "keyboard.focus", fields.count == 4, let sequence = UInt64(fields[2]), sequence > 0 {
            switch fields[3] {
            case "text": return .keyboardFocus(sequence: sequence, field: .text)
            case "password": return .keyboardFocus(sequence: sequence, field: .password)
            case "rejected": return .keyboardFocus(sequence: sequence, field: nil)
            default: return nil
            }
        }
        if fields[1] == "keyboard.preview", fields.count == 6,
           let sequence = UInt64(fields[2]), let revision = UInt64(fields[3]),
           let composition = UInt64(fields[4]), let focus = UInt64(fields[5]) {
            return .keyboardPreview(KeyboardPreview(sequence: sequence, captureRevision: revision, composition: composition,
                                                    focus: focus == 0 ? nil : focus))
        }
        return nil
    }
}
