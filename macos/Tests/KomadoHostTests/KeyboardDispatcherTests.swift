import ApplicationServices
import Carbon.HIToolbox
import CoreGraphics
@testable import KomadoCore
import XCTest
@testable import KomadoHost

final class KeyboardDispatcherTests: XCTestCase {
    func testFocusConfirmationIsBoundToTheOperationWindowAndField() {
        let window = AXUIElementCreateApplication(1)
        let element = AXUIElementCreateApplication(2)
        let other = AXUIElementCreateApplication(3)
        let focus = ConfirmedKeyboardFocus(sequence: 6, field: .init(window: window, element: element, kind: .password))
        XCTAssertTrue(focus.matches(6, window: window, element: element))
        XCTAssertFalse(focus.matches(5, window: window, element: element))
        XCTAssertFalse(focus.matches(6, window: other, element: element))
        XCTAssertFalse(focus.matches(6, window: window, element: other))
        XCTAssertFalse(focus.matches(6, window: window, element: nil))
    }

    @MainActor func testKeysAndTextShareSequenceAndCloseTogether() {
        var events: [CGEventType] = []
        let dispatcher = KeyboardDispatcher(trusted: { true }, post: { events.append($0.type) })
        let key = KeyboardKey(sequence: 2, captureRevision: 1, key: .enter, modifiers: 0)
        let text = KeyboardText(sequence: 3, captureRevision: 1, text: "文")
        XCTAssertTrue(dispatcher.send(key, captureRevision: 1))
        XCTAssertFalse(dispatcher.send(KeyboardText(sequence: 1, captureRevision: 1, text: "旧"), captureRevision: 1))
        XCTAssertTrue(dispatcher.send(text, captureRevision: 1))
        XCTAssertFalse(dispatcher.send(key, captureRevision: 1))
        dispatcher.close()
        XCTAssertFalse(dispatcher.send(KeyboardText(sequence: 4, captureRevision: 1, text: "新"), captureRevision: 1))
        XCTAssertEqual(events, [.keyDown, .keyUp, .keyDown, .keyUp])
    }

    @MainActor
    func testNavigationAndPunctuationKeysUseExpectedVirtualCodes() {
        var events: [CGEvent] = []
        let dispatcher = KeyboardDispatcher(trusted: { true }, post: { events.append($0) })
        let cases: [(KeyboardKey.Key, Int)] = [(.enter, kVK_Return), (.keypadenter, kVK_ANSI_KeypadEnter),
                                                (.home, kVK_Home), (.end, kVK_End), (.pageup, kVK_PageUp), (.pagedown, kVK_PageDown),
                                                (.comma, kVK_ANSI_Comma), (.period, kVK_ANSI_Period), (.slash, kVK_ANSI_Slash),
                                                (.space, kVK_Space), (.minus, kVK_ANSI_Minus), (.equal, kVK_ANSI_Equal),
                                                (.leftbracket, kVK_ANSI_LeftBracket), (.rightbracket, kVK_ANSI_RightBracket),
                                                (.backslash, kVK_ANSI_Backslash), (.semicolon, kVK_ANSI_Semicolon),
                                                (.apostrophe, kVK_ANSI_Quote), (.grave, kVK_ANSI_Grave)]
        for (index, (key, expected)) in cases.enumerated() {
            XCTAssertTrue(dispatcher.send(KeyboardKey(sequence: UInt64(index + 1), captureRevision: 1, key: key, modifiers: 0),
                                          captureRevision: 1))
            XCTAssertEqual(events.suffix(2).map { $0.getIntegerValueField(.keyboardEventKeycode) }, [Int64(expected), Int64(expected)])
        }
    }

    @MainActor
    func testBuildsCompleteChordAndRejectsUnsafeState() {
        var trusted = false
        var events: [CGEvent] = []
        let dispatcher = KeyboardDispatcher(trusted: { trusted }, post: { events.append($0) })
        let input = KeyboardKey(sequence: 1, captureRevision: 2, key: .c, modifiers: 9)
        XCTAssertFalse(dispatcher.send(input, captureRevision: 2))
        trusted = true
        XCTAssertFalse(dispatcher.send(input, captureRevision: 1))
        XCTAssertTrue(events.isEmpty)
        XCTAssertTrue(dispatcher.send(input, captureRevision: 2))
        XCTAssertEqual(events.map(\.type), [.keyDown, .keyUp])
        XCTAssertEqual(events.map { $0.getIntegerValueField(.keyboardEventKeycode) }, [Int64(kVK_ANSI_C), Int64(kVK_ANSI_C)])
        XCTAssertEqual(events.map(\.flags), [[.maskCommand, .maskShift], []])
        XCTAssertFalse(dispatcher.send(input, captureRevision: 2))
        dispatcher.close()
        XCTAssertFalse(dispatcher.send(KeyboardKey(sequence: 2, captureRevision: 2, key: .tab, modifiers: 0),
                                       captureRevision: 2))
        XCTAssertEqual(events.count, 2)
    }

    @MainActor
    func testAllKeysAndModifierCombinationsGeneratePairs() {
        var events: [CGEvent] = []
        let dispatcher = KeyboardDispatcher(trusted: { true }, post: { events.append($0) })
        var sequence: UInt64 = 0
        for key in KeyboardKey.Key.allCases {
            for modifiers in UInt8(0)...15 {
                sequence += 1
                let input = KeyboardKey(sequence: sequence, captureRevision: 1, key: key, modifiers: modifiers)
                XCTAssertTrue(dispatcher.send(input, captureRevision: 1))
                let pair = events.suffix(2)
                XCTAssertEqual(pair.map(\.type), [.keyDown, .keyUp])
                XCTAssertEqual(pair.first?.getIntegerValueField(.keyboardEventKeycode), pair.last?.getIntegerValueField(.keyboardEventKeycode))
                var expected: CGEventFlags = switch key {
                case .left, .right, .up, .down: [.maskNumericPad, .maskSecondaryFn]
                case .keypadenter: [.maskNumericPad]
                default: []
                }
                XCTAssertEqual(pair.last?.flags, expected)
                if modifiers & 1 != 0 { expected.insert(.maskCommand) }
                if modifiers & 2 != 0 { expected.insert(.maskAlternate) }
                if modifiers & 4 != 0 { expected.insert(.maskControl) }
                if modifiers & 8 != 0 { expected.insert(.maskShift) }
                XCTAssertEqual(pair.first?.flags, expected)
            }
        }
    }

    func testLongInputKeepsItsOriginalWindowAndFieldUntilTheLastChunk() {
        let window = AXUIElementCreateApplication(1)
        let otherWindow = AXUIElementCreateApplication(2)
        let first = AXUIElementCreateApplication(3)
        let second = AXUIElementCreateApplication(4)
        let more = KeyboardText(sequence: 1, captureRevision: 1, text: "あ", isLastChunk: false)
        let last = KeyboardText(sequence: 2, captureRevision: 1, text: "い")
        var batch = KeyboardTextBatch.idle

        XCTAssertTrue(batch.accepts(more, window: window, field: first))
        XCTAssertTrue(batch.accepts(last, window: window, field: first))
        XCTAssertTrue(batch.accepts(more, window: window, field: first))
        XCTAssertFalse(batch.accepts(more, window: window, field: second))
        XCTAssertFalse(batch.accepts(last, window: window, field: first))
        XCTAssertTrue(batch.accepts(more, window: window, field: second))
        XCTAssertFalse(batch.accepts(last, window: otherWindow, field: second))
        XCTAssertTrue(batch.accepts(more, window: window, field: second))
        XCTAssertFalse(batch.accepts(last, window: window, field: nil))
        XCTAssertFalse(batch.accepts(more, window: window, field: nil))
        XCTAssertFalse(batch.accepts(last, window: window, field: second))
        XCTAssertTrue(batch.accepts(last, window: window, field: nil))
    }

    @MainActor
    func testCompositionKeepsItsFirstTargetUntilTheLastChunk() {
        let window = AXUIElementCreateApplication(1)
        let other = AXUIElementCreateApplication(2)
        let first = AXUIElementCreateApplication(3)
        let second = AXUIElementCreateApplication(4)
        let start = KeyboardPreview(sequence: 1, captureRevision: 1, composition: 1)
        let edit = KeyboardPreview(sequence: 2, captureRevision: 1, composition: 1)
        let more = KeyboardText(sequence: 3, captureRevision: 1, text: "日", isLastChunk: false, composition: 1)
        let last = KeyboardText(sequence: 4, captureRevision: 1, text: "本", composition: 1)
        var batch = KeyboardTextBatch.idle

        XCTAssertFalse(batch.accepts(last, window: window, field: first))
        XCTAssertTrue(batch.track(start, window: window, field: first))
        XCTAssertTrue(batch.track(edit, window: window, field: first))
        XCTAssertTrue(batch.accepts(more, window: window, field: first))
        XCTAssertTrue(batch.accepts(last, window: window, field: first))
        XCTAssertFalse(batch.accepts(last, window: window, field: first))
        XCTAssertTrue(batch.track(start, window: window, field: first))
        XCTAssertFalse(batch.accepts(more, window: window, field: second))
        XCTAssertFalse(batch.track(edit, window: window, field: first))
        XCTAssertFalse(batch.accepts(last, window: window, field: first))
        XCTAssertTrue(batch.track(start, window: window, field: first))
        XCTAssertFalse(batch.accepts(last, window: other, field: first))
        XCTAssertTrue(batch.track(start, window: window, field: first))
        XCTAssertFalse(batch.accepts(last, window: window, field: nil))
        XCTAssertTrue(batch.track(start, window: window, field: first))
        XCTAssertFalse(batch.track(edit, window: window, field: second))
        XCTAssertFalse(batch.accepts(last, window: window, field: first))
    }

    @MainActor
    func testNewCompositionOrDirectInputAfterCancelling() {
        let window = AXUIElementCreateApplication(1)
        let first = AXUIElementCreateApplication(2)
        let second = AXUIElementCreateApplication(3)
        let old = KeyboardPreview(sequence: 1, captureRevision: 1, composition: 1)
        let next = KeyboardPreview(sequence: 2, captureRevision: 1, composition: 2)
        let direct = KeyboardText(sequence: 3, captureRevision: 1, text: "次")
        var batch = KeyboardTextBatch.idle
        XCTAssertTrue(batch.track(old, window: window, field: first))
        XCTAssertTrue(batch.track(next, window: window, field: second))
        let late = KeyboardText(sequence: 3, captureRevision: 1, text: "前", composition: 1)
        XCTAssertFalse(batch.track(KeyboardPreview(sequence: 3, captureRevision: 1, composition: 1), window: window, field: second))
        XCTAssertFalse(batch.accepts(late, window: window, field: second))
        batch.reject(late)
        XCTAssertTrue(batch.accepts(KeyboardText(sequence: 3, captureRevision: 1, text: "次", composition: 2),
                                    window: window, field: second))
        XCTAssertTrue(batch.track(old, window: window, field: first))
        XCTAssertTrue(batch.accepts(direct, window: window, field: second))
    }

    @MainActor
    func testUnicodeEventsAndSafetyChecks() {
        var trusted = false
        var events: [CGEvent] = []
        let dispatcher = KeyboardDispatcher(trusted: { trusted }, post: { events.append($0) })
        let input = KeyboardText(sequence: 1, captureRevision: 2, text: "日本語😀👩‍💻")
        XCTAssertFalse(dispatcher.send(input, captureRevision: 2))
        trusted = true
        XCTAssertFalse(dispatcher.send(input, captureRevision: 1))
        XCTAssertTrue(events.isEmpty)
        XCTAssertTrue(dispatcher.send(input, captureRevision: 2))
        XCTAssertEqual(events.map(\.type), [.keyDown, .keyUp])
        for event in events {
            var count = 0
            var units = [UniChar](repeating: 0, count: 128)
            event.keyboardGetUnicodeString(maxStringLength: units.count, actualStringLength: &count, unicodeString: &units)
            XCTAssertEqual(String(decoding: units.prefix(count), as: UTF16.self), input.text)
            XCTAssertTrue(event.flags.isEmpty)
        }
        XCTAssertFalse(dispatcher.send(input, captureRevision: 2))
        dispatcher.close()
        XCTAssertFalse(dispatcher.send(KeyboardText(sequence: 2, captureRevision: 2, text: "a"), captureRevision: 2))
        XCTAssertEqual(events.count, 2)
    }

    @MainActor
    func testEventRetainsMaximumSizeText() {
        var events: [CGEvent] = []
        let dispatcher = KeyboardDispatcher(trusted: { true }, post: { events.append($0) })
        let text = String(repeating: "あ", count: 170)
        XCTAssertTrue(dispatcher.send(KeyboardText(sequence: 1, captureRevision: 1, text: text), captureRevision: 1))
        var count = 0
        var units = [UniChar](repeating: 0, count: 512)
        events[0].keyboardGetUnicodeString(maxStringLength: units.count, actualStringLength: &count, unicodeString: &units)
        XCTAssertEqual(String(decoding: units.prefix(count), as: UTF16.self), text)
    }
}
