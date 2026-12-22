import Foundation

enum Hex {
    static func data(_ value: String) -> Data? {
        guard value.utf8.count.isMultiple(of: 2) else { return nil }
        var data = Data()
        data.reserveCapacity(value.utf8.count / 2)
        var index = value.startIndex
        while index < value.endIndex {
            let next = value.index(index, offsetBy: 2)
            guard let byte = UInt8(value[index..<next], radix: 16) else { return nil }
            data.append(byte)
            index = next
        }
        return data
    }

    static func string(_ data: Data) -> String {
        data.map { String(format: "%02X", $0) }.joined()
    }
}
