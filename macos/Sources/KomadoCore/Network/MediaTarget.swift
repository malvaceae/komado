import Foundation
import KomadoProtocol

public enum MediaTarget: Equatable, Sendable {
    case mainDisplay
    case mainDisplayControl
    case display(UInt32)
    case displayControl(UInt32)
    case application(info: ApplicationInfo, bundleIdentifier: String)
    case applicationControl(info: ApplicationInfo, bundleIdentifier: String)
    case window(WindowSelection)
    case windowControl(WindowSelection, size: WindowSize? = nil)

    public var selectedWindow: WindowSelection? {
        switch self {
        case let .window(selection), let .windowControl(selection, _): selection
        default: nil
        }
    }

    public var isControl: Bool {
        switch self {
        case .mainDisplayControl, .displayControl, .applicationControl, .windowControl: true
        default: false
        }
    }
}
