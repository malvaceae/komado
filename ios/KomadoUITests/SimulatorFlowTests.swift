import ObjectiveC
import UIKit
import XCTest

@MainActor
final class SimulatorFlowTests: XCTestCase {
    override func setUp() async throws {
        continueAfterFailure = false
        // 前のテストが横向きのまま終わっても、各テストを縦向きから始める。
        XCUIDevice.shared.orientation = .portrait
        #if compiler(>=6.4.4) && targetEnvironment(simulator)
        // Duoは縦に持っていても、開くとウインドウが横長になる。
        if let hinge = XCUIDevice.shared.hinge {
            let original = hinge.angle
            addTeardownBlock { await MainActor.run { XCUIDevice.shared.hinge?.angle = original } }
            hinge.angle = 0
        }
        #endif
    }

    func testCameraUnavailableOffersPhotoPairing() {
        let app = XCUIApplication()
        app.launch()
        openPhotoPairing(in: app)
        XCTAssertTrue(app.staticTexts["カメラを使用できません。"].waitForExistence(timeout: 5)
                      || app.buttons["写真から読み取る"].exists)
        app.buttons["写真から読み取る"].firstMatch.tap()
        waitForPhotoGrid(in: app)
        XCTAssertTrue(app.images.matching(identifier: "PXGGridLayout-Info").firstMatch.exists, app.debugDescription)
    }

    func testPhotoPairingConnectsToMac() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        selectTestMac(in: app)
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25)
                      || app.staticTexts["アプリ"].waitForExistence(timeout: 5), app.debugDescription)
        attach(app, name: "catalog")
        openFirstTarget(in: app)
        waitForSession(app)
        attach(app, name: "session")
        app.buttons.matching(identifier: "その他").firstMatch.tap()
        revealInMoreSheet(app, "接続情報")
        XCTAssertTrue(app.buttons["接続情報"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["接続情報"].tap()
        XCTAssertTrue(app.navigationBars["接続情報"].waitForExistence(timeout: 8), app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        attach(app, name: "statistics")
        XCTAssertFalse(app.staticTexts.matching(NSPredicate(format: "label CONTAINS '接続失敗'")).firstMatch.exists, app.debugDescription)
        app.buttons["閉じる"].firstMatch.tap()
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20)
                      || app.staticTexts["アプリ"].waitForExistence(timeout: 5), app.debugDescription)
    }

    func testLaunchWindowShareAndSessionControls() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openLaunchPicker(in: app)
        XCTAssertTrue(app.buttons["キャンセル"].waitForExistence(timeout: 5), app.debugDescription)
        typeInLaunchSearch(app, "計算機")
        let calculator = app.buttons["計算機"]
        XCTAssertTrue(calculator.waitForExistence(timeout: 10), app.debugDescription)
        calculator.tap()
        // 検索中は見出しが隠れるため、シートが閉じたことはキャンセルボタンが消えたかで確かめる。
        XCTAssertTrue(app.buttons["キャンセル"].waitForNonExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(app.buttons["アプリを起動"].waitForExistence(timeout: 5), app.debugDescription)
        if app.alerts.firstMatch.waitForExistence(timeout: 2) {
            XCTFail(app.alerts.firstMatch.label + "\n" + app.debugDescription)
        }
        let launched = app.buttons.matching(NSPredicate(format: "label BEGINSWITH '計算機' AND NOT label ENDSWITH 'を操作'")).firstMatch
        XCTAssertTrue(waitUntil(timeout: 20) { launched.exists && launched.isEnabled && launched.isHittable }, app.debugDescription)
        attach(app, name: "launched")
        launched.tap()
        XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(4))
        attach(app, name: "calculator-session")
        XCTAssertFalse(app.alerts.firstMatch.exists, app.debugDescription)
        app.coordinate(withNormalizedOffset: calculatorTapOffset()).tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "calculator-after-tap")
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testDisplayRemainsConnected() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openFirstTarget(in: app)
        // 画面全体では別のアプリやシステムのダイアログに入力が届くため、操作は検証用の書類で行う。
        waitForSession(app)
        RunLoop.current.run(until: Date().addingTimeInterval(15))
        XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.isEnabled, app.debugDescription)
        attach(app, name: "display-hold")
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testTextEditRightClickAndScroll() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openScrollDocument(in: app)
        waitForSession(app)
        let escape = app.buttons["Esc"]
        XCTAssertTrue(waitUntil(timeout: 30) { escape.exists && escape.isEnabled }, app.debugDescription)
        let video = videoArea(in: app)
        let textPoint = CGVector(dx: 0.30, dy: 0.48)
        attach(app, name: "textedit-before-right-click")
        try checkVideoChange("長押し", on: video) {
            video.coordinate(withNormalizedOffset: textPoint).press(forDuration: 0.8)
        }
        attach(app, name: "textedit-after-long-press")
        try checkVideoChange("長押しで開いたメニューを閉じる操作", on: video) { escape.tap() }
        RunLoop.current.run(until: Date().addingTimeInterval(0.6))
        app.switches["トラックパッド"].tap()
        try checkVideoChange("2本指のタップ", on: video) {
            twoFingerTap(in: video, at: textPoint)
        }
        attach(app, name: "textedit-after-two-finger-tap")
        try checkVideoChange("2本指のタップで開いたメニューを閉じる操作", on: video) { escape.tap() }
        app.switches["トラックパッド"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(0.6))
        attach(app, name: "textedit-before-scroll")
        try checkVideoChange("2本指のスクロール", on: video) {
            twoFingerPan(in: video, from: CGVector(dx: 0.40, dy: 0.55), to: CGVector(dx: 0.40, dy: 0.40))
        }
        attach(app, name: "textedit-after-scroll")
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testHardwareKeyboardAndGestures() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        let calculator = windowRow(in: app, application: "計算機")
        calculator.tap()
        XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(4))
        attach(app, name: "before-hardware")
        app.typeKey("c", modifierFlags: [])
        RunLoop.current.run(until: Date().addingTimeInterval(0.6))
        app.typeKey("9", modifierFlags: [])
        RunLoop.current.run(until: Date().addingTimeInterval(0.6))
        attach(app, name: "after-hardware")
        let video = app.coordinate(withNormalizedOffset: calculatorTapOffset())
        video.doubleTap()
        RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        video.press(forDuration: 0.7)
        RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        app.pinch(withScale: 1.4, velocity: 1.0)
        RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        attach(app, name: "after-gestures")
        if app.switches["トラックパッド"].waitForExistence(timeout: 3) {
            app.switches["トラックパッド"].tap()
            let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.48))
            start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.62, dy: 0.52)))
            attach(app, name: "trackpad-move")
            app.switches["トラックパッド"].tap()
        }
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testMouseRightClickAndWheel() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        // iPhoneシミュレータはXCTestのポインタ操作を拒否する。
        try XCTSkipUnless(UIDevice.current.userInterfaceIdiom == .pad)
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openScrollDocument(in: app)
        let escape = app.buttons["Esc"]
        XCTAssertTrue(waitUntil(timeout: 30) { escape.exists && escape.isEnabled }, app.debugDescription)
        attach(app, name: "before-mouse-right-click")
        let video = videoArea(in: app)
        let text = video.coordinate(withNormalizedOffset: CGVector(dx: 0.62, dy: 0.45))
        try checkVideoChange("右クリック", on: video) { text.rightClick() }
        attach(app, name: "after-mouse-right-click")
        escape.tap()
        RunLoop.current.run(until: Date().addingTimeInterval(0.6))
        attach(app, name: "before-mouse-wheel")
        try checkVideoChange("ホイールの回転", on: video) { text.scroll(byDeltaX: 0, deltaY: 120) }
        attach(app, name: "after-mouse-wheel")
        let start = video.coordinate(withNormalizedOffset: CGVector(dx: 0.18, dy: 0.41))
        try checkVideoChange("ドラッグ", on: video) {
            start.click(forDuration: 0.15, thenDragTo: video.coordinate(withNormalizedOffset: CGVector(dx: 0.28, dy: 0.52)))
        }
        attach(app, name: "after-mouse-drag")
        XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.exists, app.debugDescription)
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testSessionLayoutAcrossOrientations() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCUIDevice.shared.orientation = .portrait
        addTeardownBlock { await MainActor.run { XCUIDevice.shared.orientation = .portrait } }
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openFirstTarget(in: app)
        let more = app.buttons.matching(identifier: "その他").firstMatch
        XCTAssertTrue(more.waitForExistence(timeout: 30), app.debugDescription)
        // 「その他」は最初の映像が届いてから使えるようになる。
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: more)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: 20), .completed, app.debugDescription)
        XCTAssertTrue(app.buttons["戻る"].exists, app.debugDescription)
        XCTAssertTrue(app.staticTexts["直接タッチモード"].exists, app.debugDescription)
        XCTAssertEqual(app.buttons.matching(identifier: "その他").count, 1, app.debugDescription)
        attach(app, name: "portrait")

        more.tap()
        XCTAssertTrue(app.buttons["拡大・縮小"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["拡大・縮小"].tap()
        XCTAssertTrue(app.buttons["拡大"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["拡大"].tap()
        attach(app, name: "zoomed")
        app.buttons["拡大・縮小を閉じる"].tap()

        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertTrue(app.buttons["戻る"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.navigationBars.buttons["戻る"].exists, app.debugDescription)
        XCTAssertTrue(app.switches["トラックパッド"].exists, app.debugDescription)
        let video = videoArea(in: app)
        let initialHeight = video.frame.height
        attach(app, name: "landscape")
        // 映像が表示されても、共有開始の通知を受け取るまでは入力できない。
        let keyboard = app.switches["キーボード"]
        XCTAssertTrue(waitUntil(timeout: 10) { keyboard.exists && keyboard.isEnabled }, app.debugDescription)
        keyboard.tap()
        XCTAssertTrue(waitUntil(timeout: 5) { keyboard.exists && keyboard.value as? String == "1" }, app.debugDescription)
        XCTAssertTrue(app.buttons["Esc"].isEnabled, app.debugDescription)
        attach(app, name: "landscape-keyboard")
        keyboard.tap()
        XCTAssertTrue(waitUntil(timeout: 5) { keyboard.exists && keyboard.value as? String == "0" }, app.debugDescription)
        XCTAssertTrue(waitUntil(timeout: 5) { video.exists && video.frame.height >= initialHeight }, app.debugDescription)

        let sidebar = app.navigationBars["Macを選択"]
        let sidebarWasVisible = sidebar.exists && sidebar.isHittable
        app.buttons.matching(identifier: "その他").firstMatch.tap()
        XCTAssertTrue(app.buttons["全画面表示"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["全画面表示"].tap()
        XCTAssertTrue(app.buttons["全画面を終了"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(waitUntil(timeout: 5) { !sidebar.exists || !sidebar.isHittable }, app.debugDescription)
        attach(app, name: "fullscreen")
        app.buttons["全画面を終了"].tap()
        if sidebarWasVisible {
            XCTAssertTrue(waitUntil(timeout: 5) { sidebar.exists && sidebar.isHittable }, app.debugDescription)
        }
        XCUIDevice.shared.orientation = .portrait
        XCTAssertTrue(app.buttons["戻る"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    #if compiler(>=6.4.4) && targetEnvironment(simulator)
    func testPairingSheetSurvivesFolding() throws {
        guard let hinge = XCUIDevice.shared.hinge else { throw XCTSkip("iPhone Duoで確認します。") }
        let app = XCUIApplication()
        app.launch()
        openPhotoPairing(in: app)
        let photo = app.buttons["写真から読み取る"].firstMatch
        let closedWidth = app.windows.firstMatch.frame.width
        hinge.angle = .pi
        XCTAssertTrue(waitUntil(timeout: 10) { app.windows.firstMatch.frame.width > closedWidth && photo.isHittable }, app.debugDescription)
        hinge.angle = 0
        XCTAssertTrue(waitUntil(timeout: 10) { app.windows.firstMatch.frame.width == closedWidth && photo.isHittable }, app.debugDescription)
        app.buttons["キャンセル"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Macを追加"].firstMatch.waitForExistence(timeout: 5), app.debugDescription)
    }

    func testFullscreenAcrossFolds() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        guard let hinge = XCUIDevice.shared.hinge else { throw XCTSkip("iPhone Duoで確認します。") }
        addTeardownBlock { await MainActor.run { XCUIDevice.shared.orientation = .portrait } }
        let app = XCUIApplication()
        app.launch()
        selectTestMac(in: app)
        let mac = app.staticTexts["nakai"].firstMatch
        openFirstTarget(in: app)
        waitForSession(app)
        app.buttons["その他"].firstMatch.tap()
        let full = app.buttons["全画面表示"]
        XCTAssertTrue(full.waitForExistence(timeout: 5), app.debugDescription)
        full.tap()
        let exit = app.buttons["全画面を終了"]
        XCTAssertTrue(exit.waitForExistence(timeout: 5), app.debugDescription)
        let video = videoArea(in: app)
        let pad = app.otherElements["トラックパッド"].firstMatch
        let outer = app.windows.firstMatch.frame.width
        hinge.angle = .pi
        XCTAssertTrue(waitUntil(timeout: 10) {
            video.exists && video.frame.width > outer && (!mac.exists || !mac.isHittable) && exit.isHittable
        }, app.debugDescription)
        attach(app, name: "内側の全画面")
        XCTAssertEqual(video.frame.width, app.windows.firstMatch.frame.width, accuracy: 1)

        hinge.angle = .pi / 2
        XCTAssertTrue(waitUntil(timeout: 10) { pad.exists && pad.isHittable && exit.isHittable }, app.debugDescription)
        XCTAssertFalse(video.frame.intersects(pad.frame))
        XCTAssertFalse(exit.frame.intersects(pad.frame))
        let vertical = video.frame.maxY <= pad.frame.minY
        attach(app, name: "折り曲げた全画面")
        app.buttons["折り目をまたいで表示"].tap()
        let separate = app.buttons["映像と操作面を分ける"]
        XCTAssertTrue(separate.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(waitUntil(timeout: 5) { !pad.exists && exit.isHittable }, app.debugDescription)
        XCTAssertEqual(video.frame.width, app.windows.firstMatch.frame.width, accuracy: 1)
        XCTAssertEqual(video.frame.height, app.windows.firstMatch.frame.height, accuracy: 1)
        attach(app, name: "折り目をまたいだ全画面")
        separate.tap()
        XCTAssertTrue(waitUntil(timeout: 5) { pad.exists && pad.isHittable }, app.debugDescription)
        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertTrue(waitUntil(timeout: 10) {
            guard pad.exists, video.exists, exit.isHittable else { return false }
            return vertical ? video.frame.maxX <= pad.frame.minX : video.frame.maxY <= pad.frame.minY
        }, app.debugDescription)
        attach(app, name: "折り曲げた全画面の回転後")
        let keyboard = app.switches["キーボード"]
        XCTAssertTrue(keyboard.isHittable)
        keyboard.tap()
        XCTAssertTrue(app.buttons["Esc"].waitForExistence(timeout: 8), app.debugDescription)
        XCTAssertTrue(exit.isHittable)
        attach(app, name: "折り曲げた全画面のキーボード")
        keyboard.tap()
        XCUIDevice.shared.orientation = .portrait
        hinge.angle = 0
        XCTAssertTrue(waitUntil(timeout: 10) {
            app.windows.firstMatch.frame.width == outer && video.exists && !pad.exists && exit.isHittable
        }, app.debugDescription)
        attach(app, name: "外側の全画面")
        XCTAssertEqual(video.frame.width, app.windows.firstMatch.frame.width, accuracy: 1)
        exit.tap()
        let back = app.buttons["戻る"]
        XCTAssertTrue(back.waitForExistence(timeout: 5), app.debugDescription)
        back.tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }
    #endif

    // Androidと見比べるため、主な画面を順に開いて撮る。最後はMacで切断されるのを待つ。
    func testScreenGallery() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_GALLERY"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        attach(app, name: "home")
        app.buttons["nakaiの操作"].tap()
        XCTAssertTrue(app.buttons["詳細"].waitForExistence(timeout: 5), app.debugDescription)
        attach(app, name: "home-menu")
        app.buttons["詳細"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "home-detail")
        app.buttons["閉じる"].firstMatch.tap()
        app.buttons["nakaiの操作"].tap()
        XCTAssertTrue(app.buttons["登録を解除"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["登録を解除"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "home-unregister")
        dismissDialog(in: app)

        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        attach(app, name: "catalog")
        _ = windowRow(in: app, application: "テキストエディット")
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH %@", "テキストエディットの", "を操作")).firstMatch.tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "window-menu")
        if app.buttons["閉じる"].waitForExistence(timeout: 3) {
            app.buttons["閉じる"].firstMatch.tap()
            RunLoop.current.run(until: Date().addingTimeInterval(1))
            attach(app, name: "close-confirm")
            dismissDialog(in: app)
        }
        app.swipeDown()
        openLaunchPicker(in: app)
        RunLoop.current.run(until: Date().addingTimeInterval(4))
        attach(app, name: "launch")
        app.buttons["キャンセル"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        XCUIDevice.shared.orientation = .landscapeLeft
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        attach(app, name: "catalog-land")
        XCUIDevice.shared.orientation = .portrait
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        let search = app.searchFields.firstMatch
        if !search.exists { app.swipeDown() }
        if search.waitForExistence(timeout: 3) {
            search.tap()
            search.typeText("zzz")
            RunLoop.current.run(until: Date().addingTimeInterval(1))
            attach(app, name: "catalog-search")
            search.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 3) + "\n")
        }

        openFirstTarget(in: app)
        let more = app.buttons.matching(identifier: "その他").firstMatch
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: more)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: 30), .completed, app.debugDescription)
        more.tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "more")
        app.swipeUp()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "more2")
        revealInMoreSheet(app, "接続情報")
        app.buttons["接続情報"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(3))
        attach(app, name: "stats")
        app.buttons["閉じる"].firstMatch.tap()
        more.tap()
        revealInMoreSheet(app, "操作方法")
        app.buttons["操作方法"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "help")
        app.buttons["閉じる"].firstMatch.tap()
        app.switches["トラックパッド"].tap()
        more.tap()
        revealInMoreSheet(app, "トラックパッドの感度")
        app.buttons["トラックパッドの感度"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "trackpad")
        app.buttons["キャンセル"].firstMatch.tap()
        FileManager.default.createFile(atPath: "/tmp/komado-gallery-ready", contents: nil)
        XCTAssertTrue(app.staticTexts["Macで共有が停止されました。"].waitForExistence(timeout: 120), app.debugDescription)
        attach(app, name: "ended")
    }

    func testShareAllApplicationWindows() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        windowRow(in: app, application: "テキストエディット").press(forDuration: 1)
        let showAll = app.buttons["すべてのウインドウを表示"]
        XCTAssertTrue(showAll.waitForExistence(timeout: 5), app.debugDescription)
        showAll.tap()
        waitForSession(app)
        attach(app, name: "application-session")
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testWindowMinimizeAndRestore() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        let textEdit = windowRow(in: app, application: "テキストエディット")
        // 最小化すると一覧の並びが変わるため、タイトルで同じ行を探し直す。
        let label = textEdit.label
        textEdit.press(forDuration: 1.0)
        XCTAssertTrue(app.buttons["最小化"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["最小化"].tap()
        XCTAssertTrue(app.staticTexts["Macに操作を要求しました。"].waitForExistence(timeout: 8), app.debugDescription)
        attach(app, name: "minimized")
        let minimized = app.buttons.matching(NSPredicate(format: "label == %@", label)).firstMatch
        XCTAssertTrue(minimized.waitForExistence(timeout: 10), app.debugDescription)
        minimized.press(forDuration: 1.0)
        XCTAssertTrue(app.buttons["復元"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["復元"].tap()
        XCTAssertTrue(app.staticTexts["Macに操作を要求しました。"].waitForExistence(timeout: 8), app.debugDescription)
        attach(app, name: "restored")
    }

    func testReturnDuringShareStartup() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openFirstTarget(in: app)
        XCTAssertTrue(app.buttons["その他"].waitForExistence(timeout: 10), app.debugDescription)
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
        openFirstTarget(in: app)
        waitForSession(app)
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testReconnectAfterHostRestart() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_RECONNECT"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        openFirstTarget(in: app)
        XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(4))
        attach(app, name: "before-restart")
        let deadline = Date().addingTimeInterval(50)
        var sawReconnect = false
        while Date() < deadline {
            if app.staticTexts["接続が切れました。再接続しています…"].exists
                || app.staticTexts["Macに再接続できませんでした。ネットワーク接続を確認してください。自動で再試行します。"].exists
                || app.staticTexts["画面"].exists {
                sawReconnect = true
                attach(app, name: "reconnecting")
                break
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        }
        XCTAssertTrue(sawReconnect, app.debugDescription)
        if app.alerts.firstMatch.waitForExistence(timeout: 2) {
            app.alerts.buttons["閉じる"].tap()
        }
        let recovered = Date().addingTimeInterval(40)
        var catalogReady = false
        var sessionReady = false
        while Date() < recovered {
            if app.alerts.firstMatch.exists {
                app.alerts.buttons["閉じる"].tap()
            }
            if app.staticTexts["画面"].exists {
                catalogReady = true
                break
            }
            if app.buttons.matching(identifier: "その他").firstMatch.exists
                && !app.staticTexts["接続が切れました。再接続しています…"].exists
                && !app.staticTexts["Macに再接続できませんでした。ネットワーク接続を確認してください。自動で再試行します。"].exists
                && !app.staticTexts["画面を接続中…"].exists {
                sessionReady = true
                break
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        }
        if catalogReady {
            attach(app, name: "after-reconnect-catalog")
            if app.alerts.firstMatch.exists {
                app.alerts.buttons["閉じる"].tap()
            }
            XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS 'Retina'")).firstMatch.waitForExistence(timeout: 15), app.debugDescription)
            openFirstTarget(in: app)
            XCTAssertTrue(app.buttons.matching(identifier: "その他").firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        } else {
            XCTAssertTrue(sessionReady, app.debugDescription)
        }
        RunLoop.current.run(until: Date().addingTimeInterval(6))
        attach(app, name: "after-reconnect")
        XCTAssertFalse(app.staticTexts["接続が切れました。再接続しています…"].exists, app.debugDescription)
        XCTAssertFalse(app.alerts.firstMatch.exists, app.debugDescription)
    }

    // 利用者の書類を書き換えないよう、テキストエディットで新しい書類を作って操作し、保存せずに閉じる。
    func testTapTrackpadAndKeyboardInNewDocument() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_SIM_E2E"] == "1")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["nakai"].waitForExistence(timeout: 8), app.debugDescription)
        app.staticTexts["nakai"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 25), app.debugDescription)
        let existing = windowRow(in: app, application: "テキストエディット")
        let before = textEditWindows(in: app)
        existing.tap()
        waitForSession(app)
        sendShortcut(in: app, "n")
        app.buttons["戻る"].tap()
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
        var created: String?
        let deadline = Date().addingTimeInterval(15)
        while created == nil && Date() < deadline {
            created = textEditWindows(in: app).subtracting(before).first
            if created == nil { RunLoop.current.run(until: Date().addingTimeInterval(0.5)) }
        }
        let title = try XCTUnwrap(created, app.debugDescription)
        app.buttons[title].tap()
        waitForSession(app)
        attach(app, name: "new-document")
        let page = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
        page.tap()
        RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        XCTAssertTrue(app.switches["トラックパッド"].waitForExistence(timeout: 3), app.debugDescription)
        app.switches["トラックパッド"].tap()
        page.press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.47)))
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.47)).tap()
        app.switches["トラックパッド"].tap()
        XCTAssertTrue(app.switches["キーボード"].waitForExistence(timeout: 3), app.debugDescription)
        app.switches["キーボード"].tap()
        app.typeText("12")
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        attach(app, name: "typed")
        app.switches["キーボード"].tap()
        sendShortcut(in: app, "w")
        RunLoop.current.run(until: Date().addingTimeInterval(1.5))
        attach(app, name: "save-sheet")
        // 新しい書類を残すかの確認では、⌘⌫が「削除」になる。
        sendShortcut(in: app, XCUIKeyboardKey.delete.rawValue)
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        attach(app, name: "after-close")
        if !app.staticTexts["画面"].exists, app.buttons["戻る"].exists { app.buttons["戻る"].tap() }
        for label in ["アプリ一覧に戻る", "Macの一覧に戻る"] where !app.staticTexts["画面"].exists && app.buttons[label].exists {
            app.buttons[label].tap()
        }
        if app.staticTexts["nakai"].exists && !app.staticTexts["画面"].exists { app.staticTexts["nakai"].tap() }
        XCTAssertTrue(app.staticTexts["画面"].waitForExistence(timeout: 20), app.debugDescription)
        let closed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: app.buttons[title])
        XCTAssertEqual(XCTWaiter().wait(for: [closed], timeout: 15), .completed, app.debugDescription)
    }

    private func selectTestMac(in app: XCUIApplication) {
        let mac = app.staticTexts["nakai"].firstMatch
        if !mac.waitForExistence(timeout: 2) {
            openPhotoPairing(in: app)
            app.buttons["写真から読み取る"].firstMatch.tap()
            waitForPhotoGrid(in: app)
            let photo = app.images.matching(identifier: "PXGGridLayout-Info").firstMatch
            XCTAssertTrue(photo.waitForExistence(timeout: 8), app.debugDescription)
            photo.tap()
            let result = app.alerts.firstMatch
            XCTAssertTrue(result.waitForExistence(timeout: 40), "登録結果が表示されませんでした。")
            XCTAssertEqual(result.label, "登録しました。")
            result.buttons["OK"].tap()
            XCTAssertTrue(mac.waitForExistence(timeout: 8), app.debugDescription)
        }
        mac.tap()
    }

    private func openPhotoPairing(in app: XCUIApplication) {
        let add = app.buttons.matching(identifier: "Macを追加").firstMatch
        if add.waitForExistence(timeout: 8) {
            add.tap()
        }
        XCTAssertTrue(app.buttons["写真から読み取る"].waitForExistence(timeout: 8), app.debugDescription)
    }

    private func waitForPhotoGrid(in app: XCUIApplication) {
        let loading = app.staticTexts["読み込み中…"]
        _ = loading.waitForExistence(timeout: 5)
        let deadline = Date().addingTimeInterval(30)
        while loading.exists && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        }
        XCTAssertTrue(app.images.matching(identifier: "PXGGridLayout-Info").firstMatch.waitForExistence(timeout: 10),
                      app.debugDescription)
    }

    private func textEditWindows(in app: XCUIApplication) -> Set<String> {
        let rows = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'テキストエディット' AND NOT (label ENDSWITH 'を操作')"))
        return Set(rows.allElementsBoundByIndex.map { $0.label })
    }

    private func waitForSession(_ app: XCUIApplication) {
        let more = app.buttons.matching(identifier: "その他").firstMatch
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: more)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: 30), .completed, app.debugDescription)
        RunLoop.current.run(until: Date().addingTimeInterval(1))
    }

    // 外部キーボードの⌘付きの入力はシミュレーターからアプリに届かないため、キー列の⌘を使う。
    private func sendShortcut(in app: XCUIApplication, _ key: String) {
        let command = app.switches["Command"]
        XCTAssertTrue(command.waitForExistence(timeout: 5), app.debugDescription)
        command.tap()
        app.typeText(key)
        // 書類を閉じると共有が終わるため、画面が落ち着いてから⌘を戻す。
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        if command.exists && command.isHittable { command.tap() }
        let keyboard = app.switches["キーボード"]
        if keyboard.exists, keyboard.value as? String == "1" { keyboard.tap() }
        RunLoop.current.run(until: Date().addingTimeInterval(1))
    }

    private func waitUntil(timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.5))
        }
        return condition()
    }

    private func openLaunchPicker(in app: XCUIApplication) {
        let launch = app.buttons["アプリを起動"]
        XCTAssertTrue(waitUntil(timeout: 25) { launch.exists && launch.isEnabled }, app.debugDescription)
        launch.tap()
        XCTAssertTrue(app.navigationBars["起動するアプリを選択"].waitForExistence(timeout: 15), app.debugDescription)
    }

    private func openScrollDocument(in app: XCUIApplication) {
        let predicate = NSPredicate(format: "label BEGINSWITH 'テキストエディット' AND label CONTAINS 'komado-scroll' AND NOT label ENDSWITH 'を操作'")
        let document = app.buttons.matching(predicate).firstMatch
        XCTAssertTrue(waitUntil(timeout: 25) { document.exists && document.isEnabled }, app.debugDescription)
        document.tap()
    }

    // 一覧は表示中の行だけを持つため、画面外の行も探してから必要なら起動する。
    private func windowRow(in app: XCUIApplication, application: String) -> XCUIElement {
        let row = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@ AND NOT label ENDSWITH 'を操作'", application)).firstMatch
        if !row.waitForExistence(timeout: 5) {
            for _ in 0..<6 where !row.exists {
                app.swipeUp()
            }
        }
        if !row.exists {
            openLaunchPicker(in: app)
            typeInLaunchSearch(app, application)
            let launchable = app.buttons[application]
            XCTAssertTrue(launchable.waitForExistence(timeout: 10), app.debugDescription)
            launchable.tap()
            XCTAssertTrue(app.buttons["キャンセル"].waitForNonExistence(timeout: 20), app.debugDescription)
        }
        XCTAssertTrue(waitUntil(timeout: 20) { row.exists && row.isEnabled && row.isHittable }, app.debugDescription)
        return row
    }

    private func typeInLaunchSearch(_ app: XCUIApplication, _ text: String) {
        let search = launchSearchField(in: app)
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        search.tap()
        UIPasteboard.general.string = text
        search.press(forDuration: 1.2)
        let paste = app.menuItems["ペースト"].firstMatch
        if paste.waitForExistence(timeout: 3) {
            paste.tap()
        } else {
            app.typeText(text)
        }
    }

    private func launchSearchField(in app: XCUIApplication) -> XCUIElement {
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            let count = app.searchFields.count
            for index in stride(from: count - 1, through: 0, by: -1) {
                let field = app.searchFields.element(boundBy: index)
                if field.exists && field.isHittable { return field }
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return app.searchFields.firstMatch
    }

    private func calculatorTapOffset() -> CGVector {
        UIDevice.current.userInterfaceIdiom == .pad ? CGVector(dx: 0.62, dy: 0.62) : CGVector(dx: 0.28, dy: 0.62)
    }

    private func openFirstTarget(in app: XCUIApplication) {
        let display = app.buttons.matching(NSPredicate(format: "label CONTAINS '×' OR label CONTAINS '画面'")).firstMatch
        if display.waitForExistence(timeout: 5) {
            // 一覧の取得中は押せないため、押せるようになってからタップする。
            XCTAssertTrue(waitUntil(timeout: 25) { display.exists && display.isEnabled }, app.debugDescription)
            display.tap()
            return
        }
        let window = app.cells.firstMatch
        XCTAssertTrue(window.waitForExistence(timeout: 8), app.debugDescription)
        XCTAssertTrue(waitUntil(timeout: 20) { window.isEnabled }, app.debugDescription)
        window.tap()
    }

    // iOS 26の確認シートは「キャンセル」を出さず、外側のタップで閉じる。
    private func dismissDialog(in app: XCUIApplication) {
        if app.buttons["キャンセル"].exists {
            app.buttons["キャンセル"].firstMatch.tap()
        } else {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.1)).tap()
        }
        RunLoop.current.run(until: Date().addingTimeInterval(1))
    }

    private func dismissAlert(in app: XCUIApplication) {
        if app.alerts.firstMatch.waitForExistence(timeout: 1) {
            app.alerts.buttons["閉じる"].tap()
        }
    }

    private func revealInMoreSheet(_ app: XCUIApplication, _ title: String) {
        let item = app.buttons[title]
        let sheet = app.collectionViews.firstMatch
        for _ in 0..<6 where !item.exists || !item.isHittable {
            if sheet.exists { sheet.swipeUp() } else { app.swipeUp() }
        }
    }

    private func attach(_ app: XCUIApplication, name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    // iPadでは左にMacの一覧が並ぶため、映像の領域を基準にする。
    private func videoArea(in app: XCUIApplication) -> XCUIElement {
        let predicate = NSPredicate(format: "label BEGINSWITH 'Macの画面。' OR label BEGINSWITH 'トラックパッド。'")
        let video = app.otherElements.matching(predicate).firstMatch
        XCTAssertTrue(video.exists, app.debugDescription)
        return video
    }

    private func checkVideoChange(_ name: String, on video: XCUIElement, _ action: () -> Void) throws {
        func luminance() -> [UInt8]? {
            guard let image = video.screenshot().image.cgImage else { return nil }
            let size = 128
            var pixels = [UInt8](repeating: 0, count: size * size)
            let rendered = pixels.withUnsafeMutableBytes { buffer -> Bool in
                guard let context = CGContext(data: buffer.baseAddress, width: size, height: size,
                                              bitsPerComponent: 8, bytesPerRow: size, space: CGColorSpaceCreateDeviceGray(),
                                              bitmapInfo: CGImageAlphaInfo.none.rawValue) else { return false }
                context.interpolationQuality = .high
                context.draw(image, in: CGRect(x: 0, y: 0, width: size, height: size))
                return true
            }
            return rendered ? pixels : nil
        }
        let before = try XCTUnwrap(luminance())
        action()
        // 映像の圧縮による濃淡の揺れやカーソルの点滅だけでは成功としない。
        XCTAssertTrue(waitUntil(timeout: 5) {
            guard let after = luminance() else { return false }
            let changed = zip(before, after).filter { abs(Int($0) - Int($1)) >= 16 }
            return changed.count > before.count / 400
        }, "\(name)の後もMacの映像が変わりませんでした。")
    }

    private func twoFingerTap(in video: XCUIElement, at offset: CGVector) {
        let point = video.coordinate(withNormalizedOffset: offset).screenPoint
        let spread: CGFloat = 24
        let first = touchTap(at: CGPoint(x: point.x - spread, y: point.y))
        let second = touchTap(at: CGPoint(x: point.x + spread, y: point.y))
        synthesize(name: "two-finger-tap", paths: [first, second])
    }

    private func twoFingerPan(in video: XCUIElement, from: CGVector, to: CGVector) {
        let start = video.coordinate(withNormalizedOffset: from).screenPoint
        let end = video.coordinate(withNormalizedOffset: to).screenPoint
        let spread: CGFloat = 36
        let first = touchPath(from: CGPoint(x: start.x - spread, y: start.y), to: CGPoint(x: end.x - spread, y: end.y))
        let second = touchPath(from: CGPoint(x: start.x + spread, y: start.y), to: CGPoint(x: end.x + spread, y: end.y))
        synthesize(name: "two-finger-pan", paths: [first, second])
    }

    private func synthesize(name: String, paths: [NSObject]) {
        let recordClass = NSClassFromString("XCSynthesizedEventRecord") as! NSObject.Type
        let record = recordClass.perform(NSSelectorFromString("alloc")).takeUnretainedValue() as! NSObject
        typealias RecordInit = @convention(c) (NSObject, Selector, NSString, Int) -> Unmanaged<NSObject>
        let initialized = unsafeBitCast(msgSend, to: RecordInit.self)(
            record, NSSelectorFromString("initWithName:interfaceOrientation:"), name as NSString, 1
        ).takeRetainedValue()
        for path in paths {
            initialized.perform(NSSelectorFromString("addPointerEventPath:"), with: path)
        }
        var error: NSError?
        typealias Synthesize = @convention(c) (NSObject, Selector, UnsafeMutablePointer<NSError?>) -> Bool
        let ok = unsafeBitCast(msgSend, to: Synthesize.self)(
            initialized, NSSelectorFromString("synthesizeWithError:"), &error
        )
        XCTAssertTrue(ok, error?.localizedDescription ?? "操作を送れませんでした")
    }

    private func touchTap(at point: CGPoint) -> NSObject {
        let pathClass = NSClassFromString("XCPointerEventPath") as! NSObject.Type
        let allocated = pathClass.perform(NSSelectorFromString("alloc")).takeUnretainedValue() as! NSObject
        typealias PathInit = @convention(c) (NSObject, Selector, CGPoint, Double) -> Unmanaged<NSObject>
        let path = unsafeBitCast(msgSend, to: PathInit.self)(
            allocated, NSSelectorFromString("initForTouchAtPoint:offset:"), point, 0
        ).takeRetainedValue()
        typealias Lift = @convention(c) (NSObject, Selector, Double) -> Void
        unsafeBitCast(msgSend, to: Lift.self)(path, NSSelectorFromString("liftUpAtOffset:"), 0.05)
        return path
    }

    private func touchPath(from start: CGPoint, to end: CGPoint) -> NSObject {
        let pathClass = NSClassFromString("XCPointerEventPath") as! NSObject.Type
        let allocated = pathClass.perform(NSSelectorFromString("alloc")).takeUnretainedValue() as! NSObject
        typealias PathInit = @convention(c) (NSObject, Selector, CGPoint, Double) -> Unmanaged<NSObject>
        let path = unsafeBitCast(msgSend, to: PathInit.self)(
            allocated, NSSelectorFromString("initForTouchAtPoint:offset:"), start, 0
        ).takeRetainedValue()
        typealias Move = @convention(c) (NSObject, Selector, CGPoint, Double) -> Void
        unsafeBitCast(msgSend, to: Move.self)(path, NSSelectorFromString("moveToPoint:atOffset:"), end, 0.25)
        typealias Lift = @convention(c) (NSObject, Selector, Double) -> Void
        unsafeBitCast(msgSend, to: Lift.self)(path, NSSelectorFromString("liftUpAtOffset:"), 0.3)
        return path
    }
}

private var msgSend: UnsafeMutableRawPointer { dlsym(dlopen(nil, RTLD_NOW), "objc_msgSend")! }
