import Foundation

enum ControlFields {
    static func decode(_ data: Data, type: String? = nil, count: ClosedRange<Int>, limit: Int) -> [String]? {
        guard (1...limit).contains(data.count), !data.contains(0), String(data: data, encoding: .utf8) != nil,
              !SignalMessage.hasTrailingComma(data),
              let fields = (try? JSONSerialization.jsonObject(with: data)) as? [String],
              count.contains(fields.count), fields[0] == "1", type == nil || fields[1] == type else { return nil }
        return fields
    }

    static func sequence(_ value: String) -> UInt64? {
        guard let number = integer(value, max: ControlInput.maximumSequence), number > 0 else { return nil }
        return number
    }

    static func integer(_ value: String, max: UInt64) -> UInt64? {
        guard value.utf8.count <= 16, let number = UInt64(value), number <= max, String(number) == value else { return nil }
        return number
    }
}
