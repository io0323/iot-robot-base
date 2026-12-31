import XCTest

/// シミュレーターの本体を相手に、画面から操作する。`make ios-e2e` で動かす。
final class RobotAppTests: XCTestCase {
    private let app = XCUIApplication()

    override func setUpWithError() throws {
        continueAfterFailure = false
        try VirtualRoom.reset(scenario: "default")
        app.launch()
        // 部屋の記録のどこを見るかを、simulator/ios_e2e.py に知らせる
        let started = Date()
        addTeardownBlock { [self] in
            let test = name.split(separator: " ").last?.dropLast() ?? "?"
            let failed = (testRun?.totalFailureCount ?? 0) > 0
            // ほかの原因の不合格を、開発機の遅れのせいにしないため、不合格の時に画面に出ていたかも知らせる
            let fault = failed && text("センサーか車輪に異常があります").exists
            let times = [started, Date()].map { $0.formatted(Date.ISO8601FormatStyle(includingFractionalSeconds: true)) }
            let result = failed ? (fault ? "不合格 SENSOR_FAULT" : "不合格") : "合格"
            print("CASE \(test) \(times.joined(separator: " ")) \(result)")
        }
    }

    /// 登録、操縦、映像、緊急停止、解除、背面からの復帰、切断までを通す。
    func testDrivesAndStops() throws {
        pairIfNeeded()
        openRobot()
        startDriving()

        XCTAssertGreaterThan(hold("走行のスティック", for: 2), 0.1, "スティックを倒しても、車輪が回らない")
        try waitUntilWheelsStop("指を離しても、車輪が止まらない")
        XCTAssertFalse(text("映像がありません").exists)
        XCTAssertFalse(text("映像が止まっています").exists)

        element("緊急停止").tap()
        wait(for: "緊急停止しました")
        XCTAssertLessThan(hold("走行のスティック", for: 1), 0.01, "緊急停止の後に、車輪が回った")
        tap("解除する")
        waitUntilGone("緊急停止しました")

        // 背面から戻っても、操縦を自動で始めない
        startDriving()
        XCUIDevice.shared.press(.home)
        app.activate()
        wait(for: "操縦を始める")
        XCTAssertLessThan(hold("走行のスティック", for: 1), 0.01, "戻っただけで、車輪が回った")

        tap("切断")
        wait(for: "ロボットに接続")
    }

    /// 通知の画面を引き出しただけでも操縦を終え、戻っても自動で始めない。
    func testEndsDrivingUnderNotifications() throws {
        pairIfNeeded()
        openRobot()
        startDriving()
        let top = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0))
        let bottom = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.9))
        // 操縦中は、1回目では開かない
        top.press(forDuration: 0.05, thenDragTo: bottom)
        XCTAssertTrue(text("操縦を終える").exists, "1回引いただけで、操縦が終わった")
        top.press(forDuration: 0.05, thenDragTo: bottom)
        let screen = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        screen.lifetime = .keepAlways
        add(screen)

        XCUIDevice.shared.press(.home)
        app.activate()
        wait(for: "操縦を始める")
        XCTAssertLessThan(hold("走行のスティック", for: 1), 0.01, "戻っただけで、車輪が回った")
    }

    /// 接続が切れると止まり、つなぎ直しても、操縦を自動で始めない。
    func testReconnects() throws {
        pairIfNeeded()
        openRobot()
        startDriving()
        try VirtualRoom.fault("net.drop")
        wait(for: "操縦を始める")
        waitUntilGone("つなぎ直しています")
        XCTAssertLessThan(hold("走行のスティック", for: 1), 0.01, "つなぎ直しただけで、車輪が回った")
        startDriving()
        XCTAssertGreaterThan(hold("走行のスティック", for: 1), 0.1, "つなぎ直した後に、操縦できない")
    }

    /// ルートの保存、巡回の中止と完走、履歴と写真の表示までを通す。
    func testPatrolsAndShowsPhotos() throws {
        try VirtualRoom.reset(scenario: "patrol")
        pairIfNeeded()
        openRobot()
        clearStops()
        tap("巡回")
        wait(for: "ルートを読み直す")
        if element("出発点を登録する").waitForExistence(timeout: 3) {
            tap("出発点を登録する")
            tap("地点を足す")
            // この部屋で、出発点と互いに正面から見えるのは番号4だけ
            for _ in 0..<3 {
                tap("マーカー番号を増やす", part: true)
            }
            wait(for: "マーカー番号")
            tap("本体に保存")
            waitUntilGone("保存していない変更があります")
        }

        tap("巡回を始める")
        wait(for: "へ移動中")
        tap("中止")
        wait(for: "巡回を中止しました")
        tap("閉じる")

        try finishPatrol()

        tap("履歴")
        tap("の巡回を詳しく見る", part: true)
        wait(for: "着きました")
        scroll(to: text("の写真"))
        XCTAssertTrue(text("の写真").waitForExistence(timeout: 20), "写真が出ない")
    }

    /// 標準のアクションの再生と停止、複製の編集と保存、削除までを通す。
    func testPlaysAndEditsActions() throws {
        pairIfNeeded()
        openRobot()
        clearStops()
        tap("アクション")
        tap("うなずくを再生", part: true)
        wait(for: "最後まで再生しました")

        tap("うなずくを複製", part: true)
        wait(for: "本体に保存")
        replace("名前", with: "ながいうなずき")
        // 押す前に終わらない長さにする
        replace("長さ（秒）", with: "20")
        tap("本体に保存")
        tap("閉じる")

        tap("ながいうなずきを再生", part: true)
        tap("止める")
        wait(for: "途中で止めました")
        tap("ながいうなずきを削除", part: true)
        tap("削除する")
        wait(for: "まだありません")
    }

    /// 途中で止まったら不合格にする。やり直すかは、simulator/ios_e2e.py が記録を見て決める（OQ-27）。
    private func finishPatrol() throws {
        let finished = "巡回を終えて、出発点に戻りました"
        try VirtualRoom.reset(scenario: "patrol")
        clearStops()
        tap("巡回を始める")
        let ended = NSPredicate(format: "label CONTAINS %@ OR label CONTAINS %@", finished, "途中で止まりました")
        let result = app.descendants(matching: .any).matching(ended).firstMatch
        XCTAssertTrue(result.waitForExistence(timeout: 120), "巡回が終わらない")
        XCTAssertTrue(text(finished).exists, "巡回が途中で止まった")
    }

    private func element(_ label: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", label)).firstMatch
    }

    /// 停止の理由と案内は、続けて読み上げるために、1つの文にまとまっている。
    private func text(_ part: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", part)).firstMatch
    }

    private func wait(for label: String, timeout: TimeInterval = 20) {
        XCTAssertTrue(text(label).waitForExistence(timeout: timeout), "「\(label)」が出ない")
    }

    private func waitUntilGone(_ label: String) {
        XCTAssertTrue(text(label).waitForNonExistence(timeout: 20), "「\(label)」が消えない")
    }

    private func tap(_ label: String, part: Bool = false) {
        wait(for: label)
        let target = part ? text(label) : element(label)
        scroll(to: target)
        // 本体の応答を待つ間は、押せないボタンがある
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: target)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: 10), .completed, "「\(label)」を押せない")
        target.tap()
    }

    private func replace(_ label: String, with value: String) {
        let field = app.textViews.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 10), "「\(label)」の欄がない")
        // 右端を押して、文字の終わりから消す
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 20) + value)
    }

    /// 画面の外にあるものは、指で送って出す。
    private func scroll(to target: XCUIElement) {
        for _ in 0..<8 {
            // 送った直後は、画面の部品の一覧が作り直されていて、見つからないことがある
            if target.waitForExistence(timeout: 2), target.isHittable {
                return
            }
            app.swipeUp(velocity: .slow)
        }
    }

    private func waitUntilWheelsStop(_ message: String) throws {
        let limit = Date(timeIntervalSinceNow: 5)
        while try VirtualRoom.wheelSpeed() > 0.001 {
            XCTAssertLessThan(Date(), limit, message)
            Thread.sleep(forTimeInterval: 0.1)
        }
    }

    /// 中央から前へ倒して押し続け、その間のいちばん速い車輪の速さを返す。
    private func hold(_ label: String, for seconds: TimeInterval) -> Double {
        let recorder = WheelRecorder()
        let stick = element(label)
        let center = stick.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        let forward = stick.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.1))
        center.press(forDuration: 0.1, thenDragTo: forward, withVelocity: .fast, thenHoldForDuration: seconds)
        return recorder.stop()
    }

    private func pairIfNeeded() {
        wait(for: "ロボットに接続", timeout: 60)
        if element("次へ").exists {
            tap("次へ")
        }
        wait(for: "新しいロボットを登録する")
        if element("接続する").exists {
            return
        }
        tap("新しいロボットを登録する")
        // 前の画面にも入力欄がある。画面が変わるのを待つ
        wait(for: "この文字列で登録する")
        let field = app.textViews.firstMatch
        field.tap()
        field.typeText(ProcessInfo.processInfo.environment["ROBOT_BASE_PAIRING"] ?? "")
        tap("この文字列で登録する")
    }

    private func openRobot() {
        if element("接続する").waitForExistence(timeout: 5) {
            element("接続する").tap()
        }
        // 止まった理由が多いと、「操縦を始める」は画面の外へ押し出される
        wait(for: "切断")
    }

    /// 前の試験の緊急停止や、部屋の作り直しで止まった理由が、本体に残っている。
    private func clearStops() {
        for label in ["解除する", "確認しました"] {
            while element(label).waitForExistence(timeout: 1) {
                element(label).tap()
            }
        }
    }

    private func startDriving() {
        wait(for: "操縦を始める")
        // 確認した直後に、開発機の負荷でまた止まることがある
        for _ in 0..<3 where !element("操縦を始める").isEnabled {
            clearStops()
            _ = element("操縦を始める").wait(for: \.isEnabled, toEqual: true, timeout: 5)
        }
        tap("操縦を始める")
        wait(for: "操縦を終える")
    }
}
