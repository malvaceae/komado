import AppKit
import KomadoCore
import XCTest
@testable import KomadoHost

final class ClipboardTransferTests: XCTestCase {
    @MainActor func testIsolatedPasteboardRequiresPermissionAndPreparation() {
        let pasteboard = NSPasteboard(name: NSPasteboard.Name("me.mallows.komado.test.\(UUID().uuidString)"))
        defer { pasteboard.releaseGlobally() }
        let transfer = ClipboardTransfer(pasteboard: pasteboard)
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 1), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: false, busy: false, now: 2), .unavailable)
        XCTAssertEqual(transfer.execute(.set("blocked"), allowed: true, busy: false, now: 3), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: true, now: 4), .busy)
        XCTAssertEqual(transfer.execute(.set("blocked"), allowed: true, busy: false, now: 5), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 6), .ready)
        XCTAssertEqual(transfer.execute(.set("日本語😀\r\n"), allowed: true, busy: false, now: 6.1), .ok)
        XCTAssertEqual(transfer.execute(.set("blocked"), allowed: true, busy: false, now: 7), .unavailable)
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 8), .text("日本語😀\r\n"))
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 9), .ready)
        XCTAssertEqual(transfer.execute(.set("expired"), allowed: true, busy: false, now: 20), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 21), .ready)
        XCTAssertEqual(transfer.execute(.set("bad\0value"), allowed: true, busy: false, now: 21.1), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 22), .ready)
        XCTAssertEqual(transfer.execute(.set(String(repeating: "x", count: 16_385)), allowed: true, busy: false, now: 22.1), .unavailable)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 23), .ready)
        transfer.reset()
        XCTAssertEqual(transfer.execute(.set("revoked"), allowed: true, busy: false, now: 23.1), .unavailable)
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 24), .text("日本語😀\r\n"))
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 24.1), .ready)
        XCTAssertEqual(transfer.execute(.set("new"), allowed: true, busy: false, now: 24.15), .ok)
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 24.16), .text("new"))
        let first = NSPasteboardItem(), second = NSPasteboardItem()
        XCTAssertTrue(first.setString("first", forType: .string))
        XCTAssertTrue(second.setString("second", forType: .string))
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.writeObjects([first, second]))
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 25), .unavailable)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.writeObjects([NSURL(fileURLWithPath: "/tmp/komado-test-file")]))
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 26), .unavailable)
    }

    @MainActor func testCopyMadeDuringManualTransferIsPreserved() {
        let pasteboard = NSPasteboard(name: NSPasteboard.Name("me.mallows.komado.test.\(UUID().uuidString)"))
        defer { pasteboard.releaseGlobally() }
        let transfer = ClipboardTransfer(pasteboard: pasteboard)
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 1), .ready)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.setString("Mac copy", forType: .string))
        XCTAssertEqual(transfer.execute(.set("Android copy"), allowed: true, busy: false, now: 1.1), .changed)
        XCTAssertEqual(pasteboard.string(forType: .string), "Mac copy")
        XCTAssertEqual(transfer.execute(.prepare, allowed: true, busy: false, now: 2), .ready)
        XCTAssertEqual(transfer.execute(.set("Android copy"), allowed: true, busy: false, now: 2.1), .ok)
    }

    @MainActor func testAutomaticSyncRequiresConsentSkipsSensitiveAndAvoidsEcho() {
        let pasteboard = NSPasteboard(name: NSPasteboard.Name("me.mallows.komado.test.\(UUID().uuidString)"))
        defer { pasteboard.releaseGlobally() }
        let transfer = ClipboardTransfer(pasteboard: pasteboard)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.setString("existing", forType: .string))
        XCTAssertEqual(transfer.execute(.autoStart, allowed: true, busy: false, automaticAllowed: false, now: 1), .unavailable)
        XCTAssertEqual(transfer.execute(.autoStart, allowed: true, busy: false, automaticAllowed: true, now: 2), .started)
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 3), .unchanged)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.setString("new", forType: .string))
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 4), .text("new"))
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 5), .unchanged)
        XCTAssertEqual(transfer.execute(.autoSet("unsolicited"), allowed: true, busy: false, automaticAllowed: true, now: 6), .unavailable)
        XCTAssertEqual(transfer.execute(.autoPrepare, allowed: true, busy: false, automaticAllowed: true, now: 7), .ready)
        XCTAssertEqual(transfer.execute(.autoSet("remote"), allowed: true, busy: false, automaticAllowed: true, now: 7.1), .ok)
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 8), .unchanged)
        let hidden = NSPasteboardItem()
        XCTAssertTrue(hidden.setString("sensitive test", forType: .string))
        XCTAssertTrue(hidden.setData(Data(), forType: NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")))
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.writeObjects([hidden]))
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 9), .unchanged)
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 10), .concealed)
        let transient = NSPasteboardItem()
        XCTAssertTrue(transient.setString("transient test", forType: .string))
        XCTAssertTrue(transient.setData(Data(), forType: NSPasteboard.PasteboardType("org.nspasteboard.TransientType")))
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.writeObjects([transient]))
        XCTAssertEqual(transfer.execute(.get, allowed: true, busy: false, now: 10.1), .text("transient test"))
        transfer.stopAutomatic()
        XCTAssertEqual(transfer.execute(.autoPoll, allowed: true, busy: false, automaticAllowed: true, now: 11), .unavailable)
    }

    @MainActor func testAutomaticTransferPreservesConcurrentMacCopies() {
        let pasteboard = NSPasteboard(name: NSPasteboard.Name("me.mallows.komado.test.\(UUID().uuidString)"))
        defer { pasteboard.releaseGlobally() }
        let transfer = ClipboardTransfer(pasteboard: pasteboard)
        func execute(_ operation: ClipboardRequest.Operation, at now: TimeInterval) -> ClipboardResponse.Result {
            transfer.execute(operation, allowed: true, busy: false, automaticAllowed: true, now: now)
        }
        XCTAssertEqual(execute(.autoStart, at: 1), .started)
        XCTAssertEqual(execute(.autoPrepare, at: 2), .ready)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.setString("New Mac copy", forType: .string))
        XCTAssertEqual(execute(.autoSet("Android copy"), at: 2.1), .changed)
        XCTAssertEqual(pasteboard.string(forType: .string), "New Mac copy")
        XCTAssertEqual(execute(.autoPoll, at: 3), .unchanged)
        pasteboard.clearContents()
        XCTAssertTrue(pasteboard.setString("Another Mac copy", forType: .string))
        XCTAssertEqual(execute(.autoPrepare, at: 4), .changed)
        XCTAssertEqual(execute(.autoSet("Android copy"), at: 4.1), .unavailable)
        XCTAssertEqual(pasteboard.string(forType: .string), "Another Mac copy")
        XCTAssertEqual(execute(.autoPoll, at: 5), .unchanged)
        XCTAssertEqual(execute(.autoPrepare, at: 6), .ready)
        XCTAssertEqual(execute(.autoSet("New Android copy"), at: 6.1), .ok)
        XCTAssertEqual(pasteboard.string(forType: .string), "New Android copy")
        XCTAssertEqual(execute(.autoPrepare, at: 7), .ready)
        transfer.stopAutomatic()
        XCTAssertEqual(execute(.autoSet("Previous session"), at: 7.1), .unavailable)
        XCTAssertEqual(pasteboard.string(forType: .string), "New Android copy")
    }
}
