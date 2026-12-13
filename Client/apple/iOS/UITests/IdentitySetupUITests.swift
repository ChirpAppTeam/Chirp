import XCTest

/// Uses the real app, the system file pickers and the isolated Stage 4 gateway.
@MainActor final class IdentitySetupUITests: XCTestCase {
    override func setUpWithError() throws { continueAfterFailure = false }

    private func connect() throws -> XCUIApplication {
        let invite = try XCTUnwrap(ProcessInfo.processInfo.environment["CHIRP_TEST_INVITE"])
        let app = XCUIApplication()
        app.launchArguments = ["-appLanguage", "en", "-v6-selected-invitation", ""]
        app.launch()
        let connect = app.buttons["connect-server"]
        if app.buttons["manual-invite"].waitForExistence(timeout: 5) {
            app.open(try XCTUnwrap(URL(string: invite)))
            XCTAssertTrue(app.staticTexts["connection-destination"].waitForExistence(timeout: 5))
            XCTAssertTrue(connect.wait(for: \.isEnabled, toEqual: true, timeout: 5))
            connect.tap()
        }
        let alternative = app.buttons["Other sign-in options"]
        let pair = app.buttons["pair-this-device"]
        let ready = NSPredicate { _, _ in alternative.exists || pair.exists }
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: ready, object: nil)], timeout: 15), .completed)
        if alternative.exists && !pair.exists { reveal(alternative, in: app); alternative.tap() }
        XCTAssertTrue(pair.waitForExistence(timeout: 3), app.debugDescription)
        return app
    }
    private func reveal(_ element: XCUIElement, in app: XCUIApplication) {
        let scroll = app.scrollViews.firstMatch
        for _ in 0..<5 {
            if element.isHittable { return }
            scroll.swipeUp()
        }
        XCTAssertTrue(element.isHittable, app.debugDescription)
    }

    func testAnonymousPairingShowsRealSessionAndCancels() throws {
        let app = try connect()
        let pair = app.buttons["pair-this-device"]
        XCTAssertTrue(pair.wait(for: \.isEnabled, toEqual: true, timeout: 8), app.debugDescription)
        reveal(pair, in: app); pair.tap()
        let cancel = app.buttons["cancel-verification"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 8), app.debugDescription)
        XCTAssertTrue(app.staticTexts["Scan this code with a signed-in device."].exists)
        let export = app.buttons["export-device-pairing-png"]
        reveal(export, in: app)
        // A cold Files process may take longer than the controls inside it.
        // Its language follows the system independently of this app.
        let picker = app.otherElements["Browse View (Picker)"]
        let save = app.buttons["DOCPicker.actionButton"]
        func openExporter() {
            export.tap()
            XCTAssertTrue(picker.waitForExistence(timeout: 20), app.debugDescription)
            XCTAssertTrue(save.waitForExistence(timeout: 8), app.debugDescription)
        }
        openExporter()
        let dismissExporter = app.buttons.matching(NSPredicate(format: "label IN %@", ["Cancel", "取消"])).firstMatch
        XCTAssertTrue(dismissExporter.exists, app.debugDescription)
        dismissExporter.tap()
        XCTAssertTrue(save.waitForNonExistence(timeout: 5))
        XCTAssertTrue(cancel.exists && export.exists)
        openExporter()
        let filename = app.textFields["DOCPicker.filenameTextField"]
        XCTAssertTrue(filename.waitForExistence(timeout: 8))
        filename.tap()
        filename.typeText("-test\n")
        if save.exists {
            XCTAssertTrue(save.wait(for: \.isEnabled, toEqual: true, timeout: 8), app.debugDescription)
            save.tap()
        }
        XCTAssertTrue(app.descendants(matching: .any)["pairing-image-saved"].waitForExistence(timeout: 8), app.debugDescription)
        XCTAssertFalse(app.buttons["confirm-verification"].exists)
        XCTAssertFalse(app.buttons["reject-verification"].exists)
        cancel.tap()
        XCTAssertTrue(pair.waitForExistence(timeout: 3))
    }

    func testRegistrationRequiresSavedFileReadBack() throws {
        let app = try connect()
        let register = app.buttons["start-registration"]
        reveal(register, in: app)
        register.tap()
        let generate = app.buttons["generate-backup"]
        XCTAssertTrue(generate.waitForExistence(timeout: 3))
        XCTAssertFalse(generate.isEnabled)
        let verify = app.buttons["read-recovery-file"]
        XCTAssertFalse(verify.exists || app.buttons["import-recovery-file"].exists)
        let name = app.textFields["register-name"]
        let nickname = "Native" + String(UUID().uuidString.prefix(6))
        name.tap(); name.typeText(nickname)
        // An external invitation must not discard a form on an already connected site.
        let invite = try XCTUnwrap(ProcessInfo.processInfo.environment["CHIRP_TEST_INVITE"])
        // XCUIApplication.open launches a fresh process. Use the system to deliver to this one.
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: invite)))
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        XCTAssertEqual(name.value as? String, nickname)
        let password = app.secureTextFields["recovery-password"]
        let passphrase = "river718654maple92"
        password.tap(); password.typeText(passphrase)
        let filled = NSPredicate { _, _ in (password.value as? String)?.count == passphrase.count }
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: filled, object: nil)], timeout: 5), .completed)
        let again = app.secureTextFields["recovery-confirm-password"]
        again.tap(); again.typeText(passphrase)
        XCTAssertTrue(generate.wait(for: \.isEnabled, toEqual: true, timeout: 5))
        // Submit the field so the software keyboard cannot cover the button.
        again.typeText("\n")
        reveal(generate, in: app); generate.tap()
        let export = app.buttons["export-recovery-file"]
        XCTAssertTrue(export.waitForExistence(timeout: 10))
        XCTAssertFalse(verify.exists || app.buttons["import-recovery-file"].exists)
        XCTAssertFalse(app.buttons["submit-application"].exists)

        // Backing out of the discard alert must keep the generated identity.
        let leave = app.buttons["cancel-account-setup"]
        reveal(leave, in: app)
        leave.tap()
        let cancel = app.alerts.buttons["Cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 3))
        cancel.tap()
        XCTAssertTrue(export.waitForExistence(timeout: 3))
        XCTAssertFalse(app.buttons["submit-application"].exists)

        // Dismissing Files without saving must not unlock the read-back step.
        reveal(export, in: app)
        let save = app.buttons["DOCPicker.actionButton"]
        export.tap()
        XCTAssertTrue(save.waitForExistence(timeout: 30), app.debugDescription)
        // The form underneath Files has its own Cancel button.
        let dismiss = app.buttons.matching(NSPredicate(format: "label IN %@ AND identifier != %@",
                                                      ["Cancel", "取消"], "cancel-account-setup")).firstMatch
        XCTAssertTrue(dismiss.waitForExistence(timeout: 5), app.debugDescription)
        dismiss.tap()
        XCTAssertTrue(save.waitForNonExistence(timeout: 8), app.debugDescription)
        XCTAssertTrue(export.exists && !verify.exists)

        export.tap()
        XCTAssertTrue(save.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(save.wait(for: \.isEnabled, toEqual: true, timeout: 8))
        save.tap()
        XCTAssertTrue(verify.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(app.buttons["submit-application"].exists)
        reveal(verify, in: app)
        verify.tap()
        let file = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", nickname + "_iOS_")).firstMatch
        XCTAssertTrue(file.waitForExistence(timeout: 12), app.debugDescription)
        file.tap()
        XCTAssertTrue(app.buttons["submit-application"].waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(verify.exists || app.buttons["import-recovery-file"].exists)
    }

    func testRecoveryUsesOnlyTheExistingPasswordAndReturnsToSignIn() throws {
        let app = try connect()
        let recover = app.buttons["start-recovery"]
        reveal(recover, in: app)
        recover.tap()
        let choose = app.buttons["import-recovery-file"]
        XCTAssertTrue(choose.waitForExistence(timeout: 3))
        XCTAssertFalse(choose.isEnabled)
        XCTAssertFalse(app.buttons["read-recovery-file"].exists || app.buttons["generate-backup"].exists)
        XCTAssertFalse(app.textFields["register-name"].exists)
        XCTAssertFalse(app.secureTextFields["recovery-confirm-password"].exists)
        app.buttons["cancel-account-setup"].tap()
        XCTAssertTrue(recover.waitForExistence(timeout: 3))
    }
}
