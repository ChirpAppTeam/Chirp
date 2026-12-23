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

    func testSavedSiteAloneNeverAuthorizesAutomaticLogin() {
        let app = XCUIApplication()
        app.launchArguments = ["-appLanguage", "zh-Hans", "-room-security-v1-selected-invitation", link]
        app.launch()
        let connect = app.buttons["connect-server"]
        XCTAssertTrue(connect.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(app.staticTexts["connection-destination"].label, "fixture.test:443")
        XCTAssertTrue(connect.isEnabled)
        XCTAssertFalse(app.buttons["continue-saved-login"].exists)
        XCTAssertFalse(app.buttons["manual-sign-in"].exists)
    }

    func testManualEntryCanBeClearedAndCancelled() {
        let app = XCUIApplication()
        app.launchArguments = ["-room-security-v1-selected-invitation", "", "-appLanguage", "en"]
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
        app.launchArguments = ["-room-security-v1-selected-invitation", "", "-appLanguage", "en"]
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
        app.launchArguments = ["-room-security-v1-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        app.buttons["manual-invite"].tap()
        let field = app.textFields["server-invite"]
        XCTAssertTrue(field.waitForExistence(timeout: 3))
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: link)))
        XCTAssertTrue(app.staticTexts["connection-destination"].waitForExistence(timeout: 5))
        XCTAssertTrue(field.waitForNonExistence(timeout: 3))
        XCTAssertTrue(app.buttons["connect-server"].isEnabled)
    }

    func testAppearanceSwitchPersistsWithoutClearingTheInvitation() {
        let app = XCUIApplication()
        app.launchArguments = ["-room-security-v1-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        let settings = app.buttons["login-settings"]
        let done = app.buttons["close-login-settings"]
        let appearance = app.buttons["app-appearance-picker"]
        let manual = app.buttons["manual-invite"]
        XCTAssertTrue(manual.waitForExistence(timeout: 8))
        manual.tap()
        let editor = app.textFields["server-invite"]
        XCTAssertTrue(editor.waitForExistence(timeout: 5))
        editor.typeText(link)
        app.buttons["submit-invite"].tap()
        let destination = app.staticTexts["connection-destination"]
        XCTAssertTrue(destination.waitForExistence(timeout: 5))
        func checkAppearance(_ name: String) {
            // UIKit exposes the menu selection as part of the button label.
            XCTAssertTrue(appearance.wait(for: \.label, toEqual: "Appearance, \(name)", timeout: 5))
        }
        settings.tap()
        XCTAssertTrue(appearance.waitForExistence(timeout: 5))
        appearance.tap()
        app.buttons["Dark"].tap()
        checkAppearance("Dark")
        done.tap()
        XCTAssertEqual(destination.label, "fixture.test:443")
        app.terminate()
        app.launch()
        XCTAssertTrue(settings.waitForExistence(timeout: 8))
        settings.tap()
        checkAppearance("Dark")
        appearance.tap()
        app.buttons["Light"].tap()
        checkAppearance("Light")
        appearance.tap()
        app.buttons["Follow system"].tap()
        done.tap()
    }

    func testLanguageSwitchKeepsTheInvitationForm() {
        let app = XCUIApplication()
        app.launchArguments = ["-room-security-v1-selected-invitation", ""]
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
        let privacy = app.links["privacy-policy-link"]
        XCTAssertTrue(privacy.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(privacy.label, "隐私政策与联系方式")
        XCTAssertGreaterThanOrEqual(privacy.frame.height, 44)
        language.tap()
        XCTAssertTrue(app.buttons["跟随系统"].waitForExistence(timeout: 5))
        app.buttons["English"].tap()
        XCTAssertTrue(repository.wait(for: \.label, toEqual: "View Chirp on GitHub", timeout: 5))
        XCTAssertTrue(privacy.wait(for: \.label, toEqual: "Privacy Policy & Contact", timeout: 5))
        done.tap()
        XCTAssertTrue(scan.wait(for: \.label, toEqual: "Scan QR Code", timeout: 5), app.debugDescription)
        XCTAssertEqual(manual.label, "Enter Link Manually")
    }

    func testLicenseReaderWorksOfflineBeforeLogin() {
        let app = XCUIApplication()
        app.launchArguments = ["-appLanguage", "en", "-room-security-v1-selected-invitation", ""]
        app.launch()
        let settings = app.buttons["login-settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 5))
        settings.tap()
        XCTAssertTrue(app.buttons["close-login-settings"].waitForExistence(timeout: 5))
        let notices = app.buttons["about-licenses"]
        if !notices.isHittable { app.swipeUp() }
        XCTAssertTrue(notices.waitForExistence(timeout: 5), app.debugDescription)
        notices.tap()
        let text = app.staticTexts["license-text"]
        XCTAssertTrue(text.waitForExistence(timeout: 5))
        XCTAssertTrue(text.label.contains("ChirpMLS"))
        let next = app.buttons["license-next"], previous = app.buttons["license-previous"]
        XCTAssertFalse(previous.isEnabled)
        next.tap()
        XCTAssertTrue(previous.wait(for: \.isEnabled, toEqual: true, timeout: 5))
        previous.tap()
        XCTAssertTrue(previous.wait(for: \.isEnabled, toEqual: false, timeout: 5))
        let search = app.textFields["license-search"]
        search.tap()
        search.typeText("not-in-document-54321")
        XCTAssertTrue(text.waitForNonExistence(timeout: 5))
        app.buttons["close-licenses"].tap()
        XCTAssertTrue(app.buttons["close-login-settings"].waitForExistence(timeout: 5))
    }

    func testLoginSettingsRecordBeforeConnectingAndCancelKeepsTheSite() throws {
        let app = XCUIApplication()
        app.launchArguments = ["-room-security-v1-selected-invitation", "", "-appLanguage", "en"]
        app.launch()
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: link)))
        let destination = app.staticTexts["connection-destination"]
        XCTAssertTrue(destination.waitForExistence(timeout: 5))
        let settings = app.buttons["login-settings"]
        XCTAssertGreaterThanOrEqual(settings.frame.height, 44)
        settings.tap()
        let logs = app.buttons["login-logs"]
        XCTAssertTrue(logs.waitForExistence(timeout: 5))
        logs.tap()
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
        app.navigationBars.buttons.firstMatch.tap()
        let clear = app.buttons["clear-local-data-before-login"]
        XCTAssertTrue(clear.waitForExistence(timeout: 3))
        if !clear.isHittable { app.swipeUp() }
        clear.tap()
        XCTAssertTrue(app.alerts.buttons["confirm-clear-local-data"].waitForExistence(timeout: 3))
        app.alerts.buttons["Cancel"].tap()
        let done = app.buttons["close-login-settings"]
        done.tap()
        XCTAssertTrue(destination.waitForExistence(timeout: 3))
        XCTAssertEqual(destination.label, "fixture.test:443")
        settings.tap()
        logs.tap()
        XCTAssertTrue(recording.waitForExistence(timeout: 3))
        XCTAssertEqual(recording.value as? String, "1")
        if !wasEnabled { toggleRecording() }
        app.navigationBars.buttons.firstMatch.tap()
        done.tap()
    }
}
