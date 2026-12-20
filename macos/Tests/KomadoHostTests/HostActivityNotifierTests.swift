import XCTest
@testable import KomadoHost

final class HostActivityNotifierTests: XCTestCase {
    func testAnnouncesConnectionSharingAndControlOnlyWhenTheyStart() {
        let idle = HostActivity()
        let connected = HostActivity(device: "Pixel")
        let sharing = HostActivity(device: "Pixel", sharing: .window)
        let controlling = HostActivity(device: "Pixel", sharing: .window, controlling: true)
        XCTAssertEqual(HostActivity.notices(from: idle, to: connected).map(\.title), ["端末が接続しました"])
        XCTAssertEqual(HostActivity.notices(from: connected, to: sharing),
                       [HostActivity.Notice(title: "画面の共有を開始しました", body: "Pixelにウインドウを共有しています。")])
        XCTAssertEqual(HostActivity.notices(from: sharing, to: controlling).map(\.title), ["端末からの操作を開始しました"])
        XCTAssertEqual(HostActivity.notices(from: controlling, to: controlling), [])
        XCTAssertEqual(HostActivity.notices(from: controlling, to: connected), [])
        XCTAssertEqual(HostActivity.notices(from: controlling, to: idle), [])
    }

    func testControlStartingWithTheShareIsOneNotice() {
        let notices = HostActivity.notices(from: HostActivity(device: "Pixel"),
                                           to: HostActivity(device: "Pixel", sharing: .application, controlling: true))
        XCTAssertEqual(notices, [HostActivity.Notice(title: "端末からの操作を開始しました",
                                                     body: "Pixelにアプリを共有し、このMacを操作できるようにしました。")])
    }

    func testAnotherDeviceIsAnnouncedAgain() {
        let first = HostActivity(device: "Pixel", sharing: .screen, controlling: true)
        let second = HostActivity(device: "Galaxy", sharing: .screen, controlling: true)
        XCTAssertEqual(HostActivity.notices(from: first, to: second).map(\.title), ["端末が接続しました", "端末からの操作を開始しました"])
    }
}
