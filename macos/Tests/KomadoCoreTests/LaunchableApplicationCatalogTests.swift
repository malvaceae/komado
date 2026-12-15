import Foundation
import XCTest
@testable import KomadoCore

final class LaunchableApplicationCatalogTests: XCTestCase {
    func testGivesIdenticalNamesDistinctPathsAndStableIDs() throws {
        let first = URL(fileURLWithPath: "/A/Example.app")
        let second = URL(fileURLWithPath: "/B/Example.app")
        let other = URL(fileURLWithPath: "/C/Another.app")
        let applications = try LaunchableApplicationCatalog.applications(at: [second, other, first])
        XCTAssertEqual(applications.map(\.url), [other, first, second])
        XCTAssertEqual(applications.map(\.info.id), [1, 2, 3])
        XCTAssertFalse(applications[0].info.name.contains("/"))
        XCTAssertTrue(applications[1].info.name.hasSuffix(first.path))
        XCTAssertTrue(applications[2].info.name.hasSuffix(second.path))
    }

    @MainActor
    func testFindsAnIndexedSystemApplication() async throws {
        let directory = try XCTUnwrap(FileManager.default.urls(for: .applicationDirectory, in: .systemDomainMask).first)
        let search = Process()
        search.executableURL = URL(fileURLWithPath: "/usr/bin/mdfind")
        search.arguments = ["-onlyin", directory.path, "kMDItemContentType == 'com.apple.application-bundle'"]
        let output = Pipe()
        search.standardOutput = output
        try search.run()
        let data = output.fileHandleForReading.readDataToEndOfFile()
        search.waitUntilExit()
        XCTAssertEqual(search.terminationStatus, 0)
        guard let indexed = String(decoding: data, as: UTF8.self).split(separator: "\n").first else {
            throw XCTSkip("Spotlight has no indexed system applications")
        }
        let applications = try await LaunchableApplicationCatalog.all()
        XCTAssertTrue(applications.contains { $0.url.path == indexed })
    }
}
