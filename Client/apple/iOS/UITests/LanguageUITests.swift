import Network
import XCTest

@MainActor
final class LanguageUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
        #if !targetEnvironment(simulator)
        throw XCTSkip("Language UI checks run on a simulator")
        #endif
    }

    // Reserved host. These tests stop at the preview without starting a connection.
    private let root = String(repeating: "A", count: 64)
    private var link: String {
        let sid = String(repeating: "A", count: 43)
        return "chirp://connect?v=6&origin=https://fixture.test:443&sid=\(sid)&root=\(root)"
    }

    func testSlowLaunchOffersManualSignInWithoutLosingTheServer() throws {
        // Hold discovery on loopback so the real welcome screen stays visible.
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        let listener = try NWListener(using: parameters)
        defer { listener.cancel() }
        let ready = expectation(description: "Loopback listener ready")
        listener.stateUpdateHandler = { if case .ready = $0 { ready.fulfill() } }
        listener.newConnectionHandler = { connection in
            connection.start(queue: .global())
            connection.receive(minimumIncompleteLength: 65536, maximumLength: 65536) { _, _, _, _ in connection.cancel() }
        }
        listener.start(queue: .global())
        wait(for: [ready], timeout: 5)
        let authority = "127.0.0.1:" + String(try XCTUnwrap(listener.port).rawValue)
        let app = XCUIApplication()
        app.launchArguments = ["-appLanguage", "zh-Hans", "-v6-selected-invitation",
                               link.replacingOccurrences(of: "fixture.test:443", with: authority)]
        app.launch()
        XCTAssertTrue(app.staticTexts["phone-welcome"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.buttons["connect-server"].exists)
        let manual = app.buttons["manual-sign-in"]
        XCTAssertTrue(manual.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(manual.label, "手动登录")
        XCTAssertGreaterThanOrEqual(manual.frame.height, 44)
        let screenshot = XCTAttachment(screenshot: app.screenshot())
        screenshot.lifetime = .keepAlways
        add(screenshot)
        manual.tap()
        XCTAssertTrue(app.buttons["connect-server"].waitForExistence(timeout: 5))
        XCTAssertEqual(app.staticTexts["connection-destination"].label, authority)
        XCTAssertFalse(manual.exists)
    }

    func testManualEntryCanBeClearedAndCancelled() {
        let app = XCUIApplication()
        app.launchArguments = ["-v6-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        let manual = app.buttons["manual-invite"]
        let image = app.buttons["import-code"]
        let field = app.textFields["server-invite"]
        let paste = app.buttons["paste-invite"]
        XCTAssertTrue(manual.waitForExistence(timeout: 5))
        XCTAssertFalse(field.exists)
        XCTAssertFalse(paste.exists)
        XCTAssertFalse(app.buttons["Paste"].exists)
        XCTAssertFalse(app.buttons["粘贴"].exists)
        for control in [app.buttons["scan-code"], image, manual] {
            XCTAssertGreaterThanOrEqual(control.frame.height, 44, control.debugDescription)
        }
        // Accessibility converts the two frames to screen coordinates separately.
        XCTAssertEqual(manual.frame.width, image.frame.width, accuracy: 0.000001)
        XCTAssertEqual(manual.frame.height, image.frame.height, accuracy: 0.000001)
        manual.tap()
        XCTAssertTrue(field.waitForExistence(timeout: 3))
        XCTAssertTrue(paste.exists)
        XCTAssertGreaterThanOrEqual(paste.frame.width, 44)
        XCTAssertGreaterThanOrEqual(paste.frame.height, 44)
        XCTAssertFalse(app.buttons["submit-invite"].isEnabled)
        // XCTest reports only the native line of text. Tap inside the surrounding
        // 48 pt field, well above the baseline, and check that typing really works.
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .withOffset(CGVector(dx: 0, dy: -20)).tap()
        field.typeText("wrong")
        XCTAssertTrue(app.staticTexts["invalid-invite"].waitForExistence(timeout: 3))
        XCTAssertFalse(paste.exists)
        XCTAssertFalse(app.buttons["submit-invite"].isEnabled)
        XCTAssertFalse(app.buttons["connect-server"].exists)

        app.buttons["clear-invite"].tap()
        XCTAssertFalse(app.staticTexts["invalid-invite"].exists)
        XCTAssertTrue(paste.exists)
        field.typeText("discard")
        app.buttons["cancel-invite"].tap()
        XCTAssertTrue(field.waitForNonExistence(timeout: 3))
        XCTAssertFalse(app.staticTexts["invalid-invite"].exists)
        manual.tap()
        XCTAssertTrue(field.waitForExistence(timeout: 3))
        XCTAssertFalse(app.buttons["clear-invite"].exists)
    }

    func testConnectionLinkNeedsAnExplicitChoiceAndCanBeReplaced() {
        let app = XCUIApplication()
        app.launchArguments = ["-v6-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        let manual = app.buttons["manual-invite"]
        let field = app.textFields["server-invite"]
        XCTAssertTrue(manual.waitForExistence(timeout: 5))
        manual.tap()
        XCTAssertTrue(field.waitForExistence(timeout: 3))
        field.typeText(link)
        let submit = app.buttons["submit-invite"]
        XCTAssertTrue(submit.wait(for: \.isEnabled, toEqual: true, timeout: 3))
        submit.tap()
        let destination = app.staticTexts["connection-destination"]
        XCTAssertTrue(destination.waitForExistence(timeout: 5))
        XCTAssertEqual(destination.label, "fixture.test:443")
        XCTAssertTrue(app.buttons["connect-server"].isEnabled)
        XCTAssertGreaterThanOrEqual(app.buttons["connect-server"].frame.height, 48)
        XCTAssertFalse(app.staticTexts["connection-fingerprint"].exists)
        app.buttons["Check the server root fingerprint"].tap()
        let fingerprint = app.staticTexts["connection-fingerprint"]
        XCTAssertTrue(fingerprint.waitForExistence(timeout: 3))
        XCTAssertEqual(fingerprint.label, root)
        app.buttons["Check the server root fingerprint"].tap()
        app.buttons["change-invite"].tap()
        XCTAssertTrue(manual.waitForExistence(timeout: 3))
        XCTAssertFalse(field.exists)
        XCTAssertFalse(app.buttons["connect-server"].exists)
        XCTAssertFalse(destination.exists)
    }

    func testExternalLinkOpensServerPreviewDuringManualEntry() throws {
        let app = XCUIApplication()
        app.launchArguments = ["-v6-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        app.buttons["manual-invite"].tap()
        let field = app.textFields["server-invite"]
        XCTAssertTrue(field.waitForExistence(timeout: 3))
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: link)))
        XCTAssertTrue(app.staticTexts["connection-destination"].waitForExistence(timeout: 5))
        XCTAssertTrue(field.waitForNonExistence(timeout: 3))
        XCTAssertTrue(app.buttons["connect-server"].isEnabled)
    }

    func testLanguageSwitchKeepsTheInvitationForm() {
        let app = XCUIApplication()
        app.launchArguments = ["-v6-selected-invitation", ""]
        app.launch()
        let manual = app.buttons["manual-invite"]
        XCTAssertTrue(manual.waitForExistence(timeout: 5))
        let scan = app.buttons["scan-code"]
        let settings = app.buttons["login-settings"]
        let done = app.buttons["close-login-settings"]
        let language = app.buttons["app-language-picker"]
        if scan.label != "扫描二维码" {
            settings.tap()
            language.tap()
            app.buttons["简体中文"].tap()
            done.tap()
        }
        XCTAssertEqual(scan.label, "扫描二维码")
        XCTAssertEqual(manual.label, "手动输入服务器连接码")
        settings.tap()
        XCTAssertTrue(language.waitForExistence(timeout: 5))
        let repository = app.links["project-repository-link"]
        XCTAssertTrue(repository.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(repository.label, "在 GitHub 上查看 Chirp")
        XCTAssertGreaterThanOrEqual(repository.frame.height, 44)
        language.tap()
        XCTAssertTrue(app.buttons["跟随系统"].waitForExistence(timeout: 5))
        app.buttons["English"].tap()
        XCTAssertTrue(repository.wait(for: \.label, toEqual: "View Chirp on GitHub", timeout: 5))
        done.tap()
        XCTAssertTrue(scan.wait(for: \.label, toEqual: "Scan QR Code", timeout: 5), app.debugDescription)
        XCTAssertEqual(manual.label, "Enter Link Manually")
    }

    func testLoginSettingsRecordBeforeConnectingAndCancelKeepsTheSite() throws {
        let app = XCUIApplication()
        app.launchArguments = ["-v6-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: link)))
        let destination = app.staticTexts["connection-destination"]
        XCTAssertTrue(destination.waitForExistence(timeout: 5))
        let settings = app.buttons["login-settings"]
        XCTAssertGreaterThanOrEqual(settings.frame.height, 44)
        settings.tap()
        let recording = app.switches["log-recording"].firstMatch
        XCTAssertTrue(recording.waitForExistence(timeout: 3))
        let wasEnabled = recording.value as? String == "1"
        // SwiftUI exposes the whole row as a switch. Tap its trailing control.
        func toggleRecording() {
            recording.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.5)).tap()
        }
        if wasEnabled { toggleRecording() }
        XCTAssertEqual(recording.value as? String, "0")
        toggleRecording()
        XCTAssertEqual(recording.value as? String, "1")
        XCTAssertTrue(app.buttons["export-client-log"].exists)
        XCTAssertTrue(app.buttons["clear-client-log"].exists)
        let clear = app.buttons["clear-local-data-before-login"]
        if !clear.isHittable { app.swipeUp() }
        clear.tap()
        XCTAssertTrue(app.alerts.buttons["confirm-clear-local-data"].waitForExistence(timeout: 3))
        app.alerts.buttons["Cancel"].tap()
        let done = app.buttons["close-login-settings"]
        done.tap()
        XCTAssertTrue(destination.waitForExistence(timeout: 3))
        XCTAssertEqual(destination.label, "fixture.test:443")
        settings.tap()
        XCTAssertTrue(recording.waitForExistence(timeout: 3))
        XCTAssertEqual(recording.value as? String, "1")
        if !wasEnabled { toggleRecording() }
        done.tap()
    }
}
