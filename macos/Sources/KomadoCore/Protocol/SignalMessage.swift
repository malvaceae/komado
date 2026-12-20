import Foundation

public struct DisplayInfo: Equatable, Sendable {
    public let id: UInt32
    public let width: UInt32
    public let height: UInt32
    public let name: String
    public init(id: UInt32, width: UInt32, height: UInt32, name: String) {
        self.id = id
        self.width = width
        self.height = height
        self.name = name
    }
}

public struct ApplicationInfo: Equatable, Sendable {
    public let id: UInt32
    public let name: String
    public init(id: UInt32, name: String) { self.id = id; self.name = name }
}

public struct WindowInfo: Equatable, Sendable {
    public let id: UInt32
    public let width: UInt32
    public let height: UInt32
    public let application: String
    public let title: String
    public let onScreen: Bool
    public let applicationID: UInt32
    public init(id: UInt32, width: UInt32, height: UInt32, application: String, title: String, onScreen: Bool, applicationID: UInt32) {
        self.id = id
        self.width = width
        self.height = height
        self.application = application
        self.title = title
        self.onScreen = onScreen
        self.applicationID = applicationID
    }
}

public struct WindowSize: Equatable, Sendable {
    public let width: UInt16
    public let height: UInt16
    public init(width: UInt16, height: UInt16) { self.width = width; self.height = height }
}

public enum HostPermission: String, Error, Sendable {
    case screenRecording, accessibility
}

public enum HostSessionEndReason: String, Sendable {
    case hostStopped, captureFailed, displaySleep
}

public enum WindowAction: String, Sendable {
    case minimize, restore, close
}

public enum SignalMessage: Equatable, Sendable {
    case pair(name: String, invitation: Data, publicKeyDER: Data)
    case authenticate(deviceID: UUID, sharingID: UUID)
    case pairingChallenge(deviceID: UUID, Data)
    case challenge(Data)
    case proof(Data)
    case accepted(deviceID: UUID)
    case rejected
    case startMedia
    case startControl
    case startDisplay(UInt32)
    case startDisplayControl(UInt32)
    case listDisplays
    case displays([DisplayInfo])
    case listWindows(UInt16)
    case windows(next: UInt16, values: [WindowInfo])
    case watchWindows, windowsWatching, windowPing, windowPong, windowsChanged, stopWatchingWindows, windowsWatchStopped
    case listApplications(UInt16)
    case applications(next: UInt16, values: [ApplicationInfo])
    case applicationIcon(UInt32)
    case applicationIconResult(UInt32, Data)
    case listLaunchableApplications(UInt16)
    case launchableApplications(next: UInt16, values: [ApplicationInfo])
    case launchableApplicationIcon(UInt32)
    case launchableApplicationIconResult(UInt32, Data)
    case launchApplication(UInt32)
    case launchApplicationResult(UInt32, Bool)
    case startApplication(UInt32)
    case startApplicationControl(UInt32)
    case startWindow(UInt32)
    case startWindowControl(UInt32, size: WindowSize? = nil)
    case windowAction(UInt32, WindowAction)
    case windowActionResult(UInt32, Bool)
    case windowTitle(UInt32, String)
    case stopMedia
    case refreshWindow
    case mediaStopped
    case targetUnavailable
    case catalogUnavailable
    case captureChanged
    case captureFailed
    case permissionRequired(HostPermission)
    case sessionInactive
    case sessionEnded(HostSessionEndReason)
    case resumeCheck
    case resumeAllowed
    case resumeDenied
    case offer(String)
    case answer(String)
    case protocolUnsupported(UInt16)

    public static let protocolVersion: UInt16 = 1

    public enum MessageError: Error, Equatable { case invalid, unsupported }

    public static func decode(_ payload: Data) throws -> SignalMessage {
        guard (1...SignalFrame.maximumPayload).contains(payload.count),
              !hasTrailingComma(payload),
              let values = (try? JSONSerialization.jsonObject(with: payload)) as? [Any],
              let version = values.first as? String else { throw MessageError.invalid }
        // 版の異なる相手には、両端の版を問わず同じ形式の応答で更新が必要なことを伝える。
        if version != "1", parseVersion(version) != nil { throw MessageError.unsupported }
        guard let fields = values as? [String], fields.count >= 2, version == "1" else { throw MessageError.invalid }
        switch fields[1] {
        case "pair":
            guard fields.count == 5, validName(fields[2]),
                  let token = decodeBase64(fields[3], range: 32...32),
                  let publicKey = decodeBase64(fields[4], range: 1...128) else { throw MessageError.invalid }
            return .pair(name: fields[2], invitation: token, publicKeyDER: publicKey)
        case "auth":
            guard fields.count == 4, let id = parseUUID(fields[2]), let sharingID = parseUUID(fields[3]) else {
                throw MessageError.invalid
            }
            return .authenticate(deviceID: id, sharingID: sharingID)
        case "pair.challenge":
            guard fields.count == 4, let id = parseUUID(fields[2]),
                  let data = decodeBase64(fields[3], range: 32...32) else { throw MessageError.invalid }
            return .pairingChallenge(deviceID: id, data)
        case "challenge":
            guard fields.count == 3, let data = decodeBase64(fields[2], range: 32...32) else { throw MessageError.invalid }
            return .challenge(data)
        case "proof":
            guard fields.count == 3, let data = decodeBase64(fields[2], range: 1...72) else { throw MessageError.invalid }
            return .proof(data)
        case "accepted":
            guard fields.count == 3, let id = parseUUID(fields[2]) else { throw MessageError.invalid }
            return .accepted(deviceID: id)
        case "rejected":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .rejected
        case "start":
            if fields.count == 2 { return .startMedia }
            guard fields.count == 3, let id = Self.positiveInteger(fields[2], max: UInt64(UInt32.max)) else { throw MessageError.invalid }
            return .startDisplay(UInt32(id))
        case "display.control":
            guard fields.count == 3, let id = positiveInteger(fields[2], max: UInt64(UInt32.max)) else { throw MessageError.invalid }
            return .startDisplayControl(UInt32(id))
        case "control.start":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .startControl
        case "display.list":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .listDisplays
        case "display.listed":
            guard fields.count <= 258, (fields.count - 2).isMultiple(of: 4) else { throw MessageError.invalid }
            var displays: [DisplayInfo] = []
            var ids = Set<UInt32>()
            for i in stride(from: 2, to: fields.count, by: 4) {
                guard let id = positiveInteger(fields[i], max: UInt64(UInt32.max)),
                      let width = positiveInteger(fields[i + 1], max: 65_535),
                      let height = positiveInteger(fields[i + 2], max: 65_535),
                      validCatalogLabel(fields[i + 3]), ids.insert(UInt32(id)).inserted else { throw MessageError.invalid }
                displays.append(DisplayInfo(id: UInt32(id), width: UInt32(width), height: UInt32(height), name: fields[i + 3]))
            }
            return .displays(displays)
        case "window.list":
            guard fields.count == 3, let offset = nonnegativeInteger(fields[2], max: 65_535) else { throw MessageError.invalid }
            return .listWindows(UInt16(offset))
        case "window.watch", "window.watching", "window.ping", "window.pong", "window.changed", "window.watch.stop", "window.watch.stopped":
            guard fields.count == 2 else { throw MessageError.invalid }
            switch fields[1] {
            case "window.watch": return .watchWindows
            case "window.watching": return .windowsWatching
            case "window.ping": return .windowPing
            case "window.pong": return .windowPong
            case "window.changed": return .windowsChanged
            case "window.watch.stop": return .stopWatchingWindows
            default: return .windowsWatchStopped
            }
        case "window.title":
            guard fields.count == 4, let id = positiveInteger(fields[2], max: UInt64(UInt32.max)),
                  validCatalogLabel(fields[3]) else { throw MessageError.invalid }
            return .windowTitle(UInt32(id), fields[3])
        case "window.listed":
            guard fields.count >= 3, fields.count <= 227, (fields.count - 3).isMultiple(of: 7),
                  let next = nonnegativeInteger(fields[2], max: 65_535) else { throw MessageError.invalid }
            var windows: [WindowInfo] = []
            var ids = Set<UInt32>()
            for i in stride(from: 3, to: fields.count, by: 7) {
                guard let id = positiveInteger(fields[i], max: UInt64(UInt32.max)),
                      let width = positiveInteger(fields[i + 1], max: 65_535),
                      let height = positiveInteger(fields[i + 2], max: 65_535),
                      validCatalogLabel(fields[i + 3]), validCatalogLabel(fields[i + 4]),
                      fields[i + 5] == "0" || fields[i + 5] == "1",
                      let applicationID = positiveInteger(fields[i + 6], max: UInt64(Int32.max)),
                      ids.insert(UInt32(id)).inserted else { throw MessageError.invalid }
                windows.append(WindowInfo(id: UInt32(id), width: UInt32(width), height: UInt32(height),
                                          application: fields[i + 3], title: fields[i + 4], onScreen: fields[i + 5] == "1",
                                          applicationID: UInt32(applicationID)))
            }
            guard !windows.isEmpty || next == 0 else { throw MessageError.invalid }
            return .windows(next: UInt16(next), values: windows)
        case "application.list", "launch.list":
            guard fields.count == 3, let offset = nonnegativeInteger(fields[2], max: 65_535) else { throw MessageError.invalid }
            return fields[1] == "application.list" ? .listApplications(UInt16(offset)) : .listLaunchableApplications(UInt16(offset))
        case "application.listed", "launch.listed":
            guard fields.count >= 3, fields.count <= 67, (fields.count - 3).isMultiple(of: 2),
                  let next = nonnegativeInteger(fields[2], max: 65_535) else { throw MessageError.invalid }
            var applications: [ApplicationInfo] = []
            var ids = Set<UInt32>()
            for i in stride(from: 3, to: fields.count, by: 2) {
                guard let id = positiveInteger(fields[i], max: UInt64(Int32.max)), validCatalogLabel(fields[i + 1]),
                      ids.insert(UInt32(id)).inserted else { throw MessageError.invalid }
                applications.append(ApplicationInfo(id: UInt32(id), name: fields[i + 1]))
            }
            guard !applications.isEmpty || next == 0 else { throw MessageError.invalid }
            return fields[1] == "application.listed" ? .applications(next: UInt16(next), values: applications) : .launchableApplications(next: UInt16(next), values: applications)
        case "application.icon", "launch.icon":
            guard fields.count == 3, let id = positiveInteger(fields[2], max: UInt64(Int32.max)) else { throw MessageError.invalid }
            return fields[1] == "application.icon" ? .applicationIcon(UInt32(id)) : .launchableApplicationIcon(UInt32(id))
        case "application.iconed", "launch.iconed":
            guard fields.count == 4, let id = positiveInteger(fields[2], max: UInt64(Int32.max)),
                  let data = decodeBase64(fields[3], range: 0...8192) else { throw MessageError.invalid }
            return fields[1] == "application.iconed" ? .applicationIconResult(UInt32(id), data) : .launchableApplicationIconResult(UInt32(id), data)
        case "launch.start":
            guard fields.count == 3, let id = positiveInteger(fields[2], max: UInt64(Int32.max)) else { throw MessageError.invalid }
            return .launchApplication(UInt32(id))
        case "launch.result":
            guard fields.count == 4, let id = positiveInteger(fields[2], max: UInt64(Int32.max)),
                  fields[3] == "0" || fields[3] == "1" else { throw MessageError.invalid }
            return .launchApplicationResult(UInt32(id), fields[3] == "1")
        case "application.start", "application.control":
            guard fields.count == 3, let id = positiveInteger(fields[2], max: UInt64(Int32.max)) else { throw MessageError.invalid }
            return fields[1] == "application.start" ? .startApplication(UInt32(id)) : .startApplicationControl(UInt32(id))
        case "window.control":
            guard (fields.count == 3 || fields.count == 5), let id = positiveInteger(fields[2], max: UInt64(UInt32.max)) else { throw MessageError.invalid }
            if fields.count == 3 { return .startWindowControl(UInt32(id)) }
            guard let width = positiveInteger(fields[3], max: 65_535),
                  let height = positiveInteger(fields[4], max: 65_535) else { throw MessageError.invalid }
            return .startWindowControl(UInt32(id), size: WindowSize(width: UInt16(width), height: UInt16(height)))
        case "window.start":
            guard fields.count == 3, let id = positiveInteger(fields[2], max: UInt64(UInt32.max)) else { throw MessageError.invalid }
            return .startWindow(UInt32(id))
        case "window.action":
            guard fields.count == 4, let id = positiveInteger(fields[2], max: UInt64(UInt32.max)),
                  let action = WindowAction(rawValue: fields[3]) else { throw MessageError.invalid }
            return .windowAction(UInt32(id), action)
        case "window.action.result":
            guard fields.count == 4, let id = positiveInteger(fields[2], max: UInt64(UInt32.max)),
                  fields[3] == "0" || fields[3] == "1" else { throw MessageError.invalid }
            return .windowActionResult(UInt32(id), fields[3] == "1")
        case "window.refresh":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .refreshWindow
        case "media.stop":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .stopMedia
        case "permission.required":
            guard fields.count == 3, let permission = HostPermission(rawValue: fields[2]) else { throw MessageError.invalid }
            return .permissionRequired(permission)
        case "session.inactive":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .sessionInactive
        case "session.ended":
            guard fields.count == 3 else { throw MessageError.invalid }
            guard let reason = HostSessionEndReason(rawValue: fields[2]) else { throw MessageError.unsupported }
            return .sessionEnded(reason)
        case "protocol.unsupported":
            guard fields.count == 3, let version = parseVersion(fields[2]) else { throw MessageError.invalid }
            return .protocolUnsupported(version)
        case "target.unavailable":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .targetUnavailable
        case "catalog.unavailable":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .catalogUnavailable
        case "media.stopped":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .mediaStopped
        case "capture.changed":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .captureChanged
        case "capture.failed":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .captureFailed
        case "resume.check":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .resumeCheck
        case "resume.allowed":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .resumeAllowed
        case "resume.denied":
            guard fields.count == 2 else { throw MessageError.invalid }
            return .resumeDenied
        case "offer":
            guard fields.count == 3, validSDP(fields[2]) else { throw MessageError.invalid }
            return .offer(fields[2])
        case "answer":
            guard fields.count == 3, validSDP(fields[2]) else { throw MessageError.invalid }
            return .answer(fields[2])
        default:
            throw MessageError.unsupported
        }
    }

    public func encode() throws -> Data {
        let fields: [String]
        switch self {
        case let .pair(name, invitation, publicKey):
            guard Self.validName(name), invitation.count == 32, (1...128).contains(publicKey.count) else { throw MessageError.invalid }
            fields = ["1", "pair", name, invitation.base64EncodedString(), publicKey.base64EncodedString()]
        case let .authenticate(id, sharingID): fields = ["1", "auth", id.uuidString.lowercased(), sharingID.uuidString.lowercased()]
        case let .pairingChallenge(id, data):
            guard data.count == 32 else { throw MessageError.invalid }
            fields = ["1", "pair.challenge", id.uuidString.lowercased(), data.base64EncodedString()]
        case let .challenge(data):
            guard data.count == 32 else { throw MessageError.invalid }
            fields = ["1", "challenge", data.base64EncodedString()]
        case let .proof(data):
            guard (1...72).contains(data.count) else { throw MessageError.invalid }
            fields = ["1", "proof", data.base64EncodedString()]
        case let .accepted(id): fields = ["1", "accepted", id.uuidString.lowercased()]
        case .rejected: fields = ["1", "rejected"]
        case .startMedia: fields = ["1", "start"]
        case .startControl: fields = ["1", "control.start"]
        case let .startDisplayControl(id):
            guard id > 0 else { throw MessageError.invalid }
            fields = ["1", "display.control", String(id)]
        case let .startDisplay(id):
            guard id > 0 else { throw MessageError.invalid }
            fields = ["1", "start", String(id)]
        case .listDisplays: fields = ["1", "display.list"]
        case let .displays(displays):
            guard displays.count <= 64 else { throw MessageError.invalid }
            fields = ["1", "display.listed"] + displays.flatMap { [String($0.id), String($0.width), String($0.height), $0.name] }
        case let .listWindows(offset):
            fields = ["1", "window.list", String(offset)]
        case .watchWindows: fields = ["1", "window.watch"]
        case .windowsWatching: fields = ["1", "window.watching"]
        case .windowPing: fields = ["1", "window.ping"]
        case .windowPong: fields = ["1", "window.pong"]
        case .windowsChanged: fields = ["1", "window.changed"]
        case .stopWatchingWindows: fields = ["1", "window.watch.stop"]
        case .windowsWatchStopped: fields = ["1", "window.watch.stopped"]
        case let .windows(next, values):
            guard values.count <= 32 else { throw MessageError.invalid }
            fields = ["1", "window.listed", String(next)] + values.flatMap {
                [String($0.id), String($0.width), String($0.height), $0.application, $0.title, $0.onScreen ? "1" : "0", String($0.applicationID)]
            }
        case let .listApplications(offset):
            fields = ["1", "application.list", String(offset)]
        case let .applications(next, values):
            guard values.count <= 32 else { throw MessageError.invalid }
            fields = ["1", "application.listed", String(next)] + values.flatMap { [String($0.id), $0.name] }
        case let .applicationIcon(id): fields = ["1", "application.icon", String(id)]
        case let .applicationIconResult(id, data): fields = ["1", "application.iconed", String(id), data.base64EncodedString()]
        case let .listLaunchableApplications(offset): fields = ["1", "launch.list", String(offset)]
        case let .launchableApplications(next, values):
            guard values.count <= 32 else { throw MessageError.invalid }
            fields = ["1", "launch.listed", String(next)] + values.flatMap { [String($0.id), $0.name] }
        case let .launchableApplicationIcon(id): fields = ["1", "launch.icon", String(id)]
        case let .launchableApplicationIconResult(id, data): fields = ["1", "launch.iconed", String(id), data.base64EncodedString()]
        case let .launchApplication(id): fields = ["1", "launch.start", String(id)]
        case let .launchApplicationResult(id, success): fields = ["1", "launch.result", String(id), success ? "1" : "0"]
        case let .startApplication(id): fields = ["1", "application.start", String(id)]
        case let .startApplicationControl(id): fields = ["1", "application.control", String(id)]
        case let .startWindowControl(id, size):
            guard id > 0 else { throw MessageError.invalid }
            fields = ["1", "window.control", String(id)]
                + (size.map { [String($0.width), String($0.height)] } ?? [])
        case let .startWindow(id):
            guard id > 0 else { throw MessageError.invalid }
            fields = ["1", "window.start", String(id)]
        case let .windowAction(id, action):
            fields = ["1", "window.action", String(id), action.rawValue]
        case let .windowActionResult(id, success):
            fields = ["1", "window.action.result", String(id), success ? "1" : "0"]
        case .stopMedia: fields = ["1", "media.stop"]
        case .refreshWindow: fields = ["1", "window.refresh"]
        case let .permissionRequired(permission): fields = ["1", "permission.required", permission.rawValue]
        case .sessionInactive: fields = ["1", "session.inactive"]
        case let .sessionEnded(reason): fields = ["1", "session.ended", reason.rawValue]
        case .targetUnavailable: fields = ["1", "target.unavailable"]
        case .catalogUnavailable: fields = ["1", "catalog.unavailable"]
        case .mediaStopped: fields = ["1", "media.stopped"]
        case let .windowTitle(id, title): fields = ["1", "window.title", String(id), title]
        case .captureChanged: fields = ["1", "capture.changed"]
        case .captureFailed: fields = ["1", "capture.failed"]
        case .resumeCheck: fields = ["1", "resume.check"]
        case .resumeAllowed: fields = ["1", "resume.allowed"]
        case .resumeDenied: fields = ["1", "resume.denied"]
        case let .offer(sdp):
            guard Self.validSDP(sdp) else { throw MessageError.invalid }
            fields = ["1", "offer", sdp]
        case let .answer(sdp):
            guard Self.validSDP(sdp) else { throw MessageError.invalid }
            fields = ["1", "answer", sdp]
        case let .protocolUnsupported(version):
            guard version > 0, version < 1_000 else { throw MessageError.invalid }
            fields = ["1", "protocol.unsupported", String(version)]
        }
        let data = try JSONSerialization.data(withJSONObject: fields, options: [.withoutEscapingSlashes])
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }

    private static func validName(_ name: String) -> Bool {
        name.utf8.count <= 256 && !name.trimmingCharacters(in: CharacterSet(charactersIn: " ")).isEmpty &&
            !name.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
    }

    private static func positiveInteger(_ value: String, max: UInt64) -> UInt64? {
        guard !value.isEmpty, value.utf8.count <= 10, !value.hasPrefix("0"),
              value.utf8.allSatisfy({ (48...57).contains($0) }), let number = UInt64(value),
              (1...max).contains(number) else { return nil }
        return number
    }

    private static func nonnegativeInteger(_ value: String, max: UInt64) -> UInt64? {
        if value == "0" { return 0 }
        return positiveInteger(value, max: max)
    }

    private static func validCatalogLabel(_ value: String) -> Bool {
        (1...96).contains(value.utf8.count) && !value.unicodeScalars.contains {
            $0.value < 32 || (0x7f...0x9f).contains($0.value)
        }
    }

    private static func validSDP(_ sdp: String) -> Bool {
        sdp.utf8.count <= SessionDescriptionLimit.maximumBytes && sdp.hasPrefix("v=0\r\n") &&
            !sdp.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) && ![9, 10, 13].contains($0.value) }
    }

    // FoundationはJSONで認められていない配列末尾のカンマも受理する。
    static func hasTrailingComma(_ data: Data) -> Bool {
        var inString = false, escaped = false
        var previous: UInt8?
        for byte in data {
            if inString {
                if escaped { escaped = false }
                else if byte == 0x5c { escaped = true }
                else if byte == 0x22 { inString = false; previous = byte }
            } else if byte == 0x22 {
                inString = true
            } else if byte != 0x20 && byte != 0x09 && byte != 0x0a && byte != 0x0d {
                if byte == 0x5d && previous == 0x2c { return true }
                previous = byte
            }
        }
        return false
    }

    private static func parseVersion(_ string: String) -> UInt16? {
        guard (1...3).contains(string.utf8.count), string.first != "0", string.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        return UInt16(string)
    }

    private static func parseUUID(_ string: String) -> UUID? {
        guard let uuid = UUID(uuidString: string), uuid.uuidString.lowercased() == string else { return nil }
        return uuid
    }

    private static func decodeBase64(_ string: String, range: ClosedRange<Int>) -> Data? {
        guard string.utf8.count <= ((range.upperBound + 2) / 3) * 4,
              let data = Data(base64Encoded: string), range.contains(data.count),
              data.base64EncodedString() == string else { return nil }
        return data
    }
}
