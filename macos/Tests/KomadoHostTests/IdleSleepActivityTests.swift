import Foundation
import XCTest
@testable import KomadoHost

final class IdleSleepActivityTests: XCTestCase {
    func testActivityIsReleasedExplicitlyAndOnDeallocation() throws {
        let reason = "Komado test \(UUID().uuidString)"
        var activity: IdleSleepActivity? = IdleSleepActivity(reason: reason)
        XCTAssertTrue(try assertionExists(reason))
        activity?.end()
        activity?.end()
        XCTAssertFalse(try assertionExists(reason))
        activity = IdleSleepActivity(reason: reason)
        XCTAssertTrue(try assertionExists(reason))
        activity = nil
        XCTAssertFalse(try assertionExists(reason))
    }

    func testSharingActivityAlsoKeepsTheDisplayAwake() throws {
        let reason = "Komado test \(UUID().uuidString)"
        let waiting = IdleSleepActivity(reason: reason)
        XCTAssertFalse(try assertionTypes(reason).contains("PreventUserIdleDisplaySleep"))
        waiting.end()
        let sharing = IdleSleepActivity(reason: reason, keepsDisplayAwake: true)
        XCTAssertTrue(try assertionTypes(reason).contains("PreventUserIdleDisplaySleep"))
        sharing.end()
        XCTAssertTrue(try assertionTypes(reason).isEmpty)
    }

    private func assertionTypes(_ reason: String) throws -> [String] {
        try assertions().split(separator: "\n").filter { $0.contains(reason) }.compactMap { line in
            line.split(separator: " ").first { $0.hasPrefix("Prevent") || $0.hasPrefix("NoIdleSleep") || $0.hasPrefix("NoDisplaySleep") }
                .map(String.init)
        }
    }

    private func assertionExists(_ reason: String) throws -> Bool { try assertions().contains(reason) }

    private func assertions() throws -> String {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/pmset")
        process.arguments = ["-g", "assertions"]
        let pipe = Pipe()
        process.standardOutput = pipe
        try process.run()
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        guard process.terminationStatus == 0 else { throw NSError(domain: "IdleSleepActivityTests", code: Int(process.terminationStatus)) }
        return String(decoding: data, as: UTF8.self)
    }
}
