import Foundation

public struct ClipboardRequest: Equatable, Sendable {
    public enum Operation: Equatable, Sendable { case get, prepare, set(String), autoStart, autoPoll, autoPrepare, autoSet(String) }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let operation: Operation

    public init(sequence: UInt64, captureRevision: UInt64, operation: Operation) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.operation = operation
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence),
              (1...ControlInput.maximumSequence).contains(captureRevision) else { throw ControlInput.MessageError.invalid }
        var fields = ["1", "", String(sequence), String(captureRevision)]
        switch operation {
        case .get: fields[1] = "clipboard.get"
        case .prepare: fields[1] = "clipboard.prepare"
        case .autoStart: fields[1] = "clipboard.auto.start"
        case .autoPoll: fields[1] = "clipboard.auto.poll"
        case .autoPrepare: fields[1] = "clipboard.auto.prepare"
        case let .set(text):
            guard ClipboardCodec.validText(text) else { throw ControlInput.MessageError.invalid }
            fields[1] = "clipboard.set"
            fields.append(text)
        case let .autoSet(text):
            guard ClipboardCodec.validText(text) else { throw ControlInput.MessageError.invalid }
            fields[1] = "clipboard.auto.set"
            fields.append(text)
        }
        let data = try ClipboardCodec.encode(fields)
        guard ControlInput.decode(data) == .clipboard(self) else { throw ControlInput.MessageError.invalid }
        return data
    }

    static func operation(_ fields: [String]) -> Operation? {
        switch (fields[1], fields.count) {
        case ("clipboard.get", 4): .get
        case ("clipboard.prepare", 4): .prepare
        case ("clipboard.auto.start", 4): .autoStart
        case ("clipboard.auto.poll", 4): .autoPoll
        case ("clipboard.auto.prepare", 4): .autoPrepare
        case ("clipboard.auto.set", 5) where ClipboardCodec.validText(fields[4]): .autoSet(fields[4])
        case ("clipboard.set", 5) where ClipboardCodec.validText(fields[4]): .set(fields[4])
        default: nil
        }
    }
}

public struct ClipboardResponse: Equatable, Sendable {
    public enum Result: Equatable, Sendable { case ok, ready, started, unchanged, text(String), unavailable, busy, changed, concealed }
    public let sequence: UInt64
    public let result: Result
    public init(sequence: UInt64, result: Result) { self.sequence = sequence; self.result = result }

    public static func decode(_ data: Data) throws -> ClipboardResponse {
        let fields = try ClipboardCodec.fields(data)
        guard fields[1] == "clipboard.result", let sequence = ControlFields.sequence(fields[2]) else { throw ClipboardCodec.MessageError.invalid }
        let result: Result
        switch fields[3] {
        case "ok" where fields.count == 4: result = .ok
        case "ready" where fields.count == 4: result = .ready
        case "started" where fields.count == 4: result = .started
        case "unchanged" where fields.count == 4: result = .unchanged
        case "unavailable" where fields.count == 4: result = .unavailable
        case "busy" where fields.count == 4: result = .busy
        case "changed" where fields.count == 4: result = .changed
        case "concealed" where fields.count == 4: result = .concealed
        case "text" where fields.count == 5 && ClipboardCodec.validText(fields[4]): result = .text(fields[4])
        default: throw ClipboardCodec.MessageError.invalid
        }
        return ClipboardResponse(sequence: sequence, result: result)
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence) else { throw ClipboardCodec.MessageError.invalid }
        if case let .text(text) = result, !ClipboardCodec.validText(text) { throw ClipboardCodec.MessageError.invalid }
        var fields = ["1", "clipboard.result", String(sequence), ""]
        switch result {
        case .ok: fields[3] = "ok"
        case .ready: fields[3] = "ready"
        case .started: fields[3] = "started"
        case .unchanged: fields[3] = "unchanged"
        case .unavailable: fields[3] = "unavailable"
        case .busy: fields[3] = "busy"
        case .changed: fields[3] = "changed"
        case .concealed: fields[3] = "concealed"
        case let .text(text): fields[3] = "text"; fields.append(text)
        }
        let data = try ClipboardCodec.encode(fields)
        guard try Self.decode(data) == self else { throw ClipboardCodec.MessageError.invalid }
        return data
    }
}

public enum ClipboardCodec {
    public enum MessageError: Error { case invalid }
    public static let maximumTextBytes = 16_384
    public static let maximumMessageBytes = 65_536

    public static func validText(_ value: String) -> Bool {
        (1...maximumTextBytes).contains(value.utf8.count) && !value.unicodeScalars.contains {
            ($0.value < 32 && ![9, 10, 13].contains($0.value)) || (0x7f...0x9f).contains($0.value)
        }
    }

    fileprivate static func fields(_ data: Data) throws -> [String] {
        guard let fields = ControlFields.decode(data, count: 4...5, limit: maximumMessageBytes) else { throw MessageError.invalid }
        return fields
    }

    fileprivate static func encode(_ fields: [String]) throws -> Data {
        let data = try JSONSerialization.data(withJSONObject: fields, options: [.withoutEscapingSlashes])
        guard data.count <= maximumMessageBytes else { throw MessageError.invalid }
        return data
    }
}
