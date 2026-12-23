import XCTest

/// Uses the real app, the system file pickers and the isolated Stage 4 gateway.
@MainActor final class IdentitySetupUITests: XCTestCase {
    override func setUpWithError() throws { continueAfterFailure = false }

    private func connect() throws -> XCUIApplication {
        let invite = try XCTUnwrap(ProcessInfo.processInfo.environment["CHIRP_TEST_INVITE"])
        let app = XCUIApplication()
        app.launchArguments = ["-appLanguage", "en", "-room-security-v1-selected-invitation", ""]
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
        let folder = app.buttons["choose-backup-folder"]
        XCTAssertTrue(folder.waitForExistence(timeout: 3))
        let step = app.descendants(matching: .any)["registration-step"]
        XCTAssertTrue(step.wait(for: \.label, toEqual: "Step 1 of 3", timeout: 3))
        XCTAssertFalse(folder.isEnabled)
        XCTAssertFalse(app.secureTextFields["recovery-password"].exists)
        XCTAssertFalse(app.buttons["submit-application"].exists)
        let name = app.textFields["register-name"]
        let nickname = "Native" + String(UUID().uuidString.prefix(6))
        name.tap(); name.typeText(nickname)
        // An external invitation must not discard a form on an already connected site.
        let invite = try XCTUnwrap(ProcessInfo.processInfo.environment["CHIRP_TEST_INVITE"])
        // XCUIApplication.open launches a fresh process. Use the system to deliver to this one.
        XCUIDevice.shared.system.open(try XCTUnwrap(URL(string: invite)))
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        XCTAssertEqual(name.value as? String, nickname)
        name.typeText("\n")
        XCTAssertTrue(folder.wait(for: \.isEnabled, toEqual: true, timeout: 5))
        reveal(folder, in: app)
        folder.tap()
        let select = app.buttons["DOCPicker.actionButton"]
        XCTAssertTrue(select.waitForExistence(timeout: 30), app.debugDescription)
        let cancelPicker = app.buttons.matching(NSPredicate(format: "label IN %@ AND identifier != %@",
                                                            ["Cancel", "取消"], "cancel-account-setup")).firstMatch
        XCTAssertTrue(cancelPicker.waitForExistence(timeout: 5))
        cancelPicker.tap()
        XCTAssertTrue(select.waitForNonExistence(timeout: 5))
        XCTAssertFalse(app.buttons["submit-application"].exists)
        folder.tap()
        XCTAssertTrue(select.waitForExistence(timeout: 10), app.debugDescription)
        // With no previous export a new simulator starts in Recents. It
        // isn't a directory and cannot be selected as a backup location.
        if !select.isEnabled {
            let browse = app.tabBars["DOC.browsingModeTabBar"].buttons
                .matching(NSPredicate(format: "label IN %@", ["Browse", "浏览"])).firstMatch
            if browse.waitForExistence(timeout: 3) { browse.tap() }
            let device = app.descendants(matching: .any)
                .matching(NSPredicate(format: "label IN %@", ["On My iPhone", "我的 iPhone", "On My iPad", "我的 iPad"])).firstMatch
            if device.waitForExistence(timeout: 4) && !select.isEnabled { device.tap() }
        }
        XCTAssertTrue(select.wait(for: \.isEnabled, toEqual: true, timeout: 8), app.debugDescription)
        select.tap()
        let second = app.buttons["choose-password-folder"]
        XCTAssertTrue(second.waitForExistence(timeout: 8), app.debugDescription)
        XCTAssertTrue(step.wait(for: \.label, toEqual: "Step 2 of 3", timeout: 3))
        XCTAssertFalse(app.buttons["submit-application"].exists)
        let generate = app.buttons["generate-backup"]
        reveal(generate, in: app)
        generate.tap()
        let ok = app.buttons["Keep Together for Now"]
        XCTAssertTrue(ok.waitForExistence(timeout: 5), app.debugDescription)
        ok.tap()
        let submit = app.buttons["submit-application"]
        XCTAssertTrue(submit.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(submit.isEnabled)
        XCTAssertTrue(step.wait(for: \.label, toEqual: "Step 3 of 3", timeout: 3))
        for ext in [".chirpkey", ".txt"] {
            let file = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@ AND label ENDSWITH %@", nickname, ext))
            XCTAssertTrue(file.firstMatch.exists, app.debugDescription)
        }
        XCTAssertTrue(submit.wait(for: \.isEnabled, toEqual: true, timeout: 8))
        let leave = app.buttons["cancel-account-setup"]
        reveal(leave, in: app)
        leave.tap()
        let cancel = app.alerts.buttons["Cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 3), app.debugDescription)
        cancel.tap()
        XCTAssertTrue(submit.waitForExistence(timeout: 3))
        XCTAssertFalse(app.secureTextFields["recovery-password"].exists)

        // Only the disposable Stage 4 site accepts a real first-admin
        // application. Never submit during a standalone picker test.
        guard ProcessInfo.processInfo.environment["CHIRP_TEST_APPROVE_SIGNUP"] == "1" else { return }
        reveal(submit, in: app)
        submit.tap()
        let check = app.buttons["check-application"]
        XCTAssertTrue(check.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertFalse(app.buttons["login-pending"].exists)
        let details = app.buttons["application-details"]
        reveal(details, in: app)
        details.tap()
        func receiptField(_ identifier: String, length: Int) -> String {
            let field = app.staticTexts[identifier]
            XCTAssertTrue(field.waitForExistence(timeout: 5), app.debugDescription)
            XCTAssertEqual(field.label.count, length)
            XCTAssertTrue(field.label.allSatisfy { "0123456789abcdef".contains($0) })
            return field.label
        }
        let fields = [receiptField("application-request-id", length: 64),
                      receiptField("application-fingerprint", length: 96)]
        app.buttons["close-identity-details"].tap()
        let fixture = URL.cachesDirectory.appending(path: "ChirpIdentityChecks")
        try FileManager.default.createDirectory(at: fixture, withIntermediateDirectories: true)
        try Data(fields.joined(separator: "\n").utf8).write(to: fixture.appending(path: "bootstrap"), options: .atomic)
        let approved = NSPredicate { _, _ in FileManager.default.fileExists(atPath: fixture.appending(path: "approved").path) }
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: approved, object: nil)], timeout: 15), .completed)
        reveal(check, in: app)
        check.tap()
        // An approved lookup opens the review sheet, never an automatic login.
        let later = app.buttons["defer-login"]
        XCTAssertTrue(later.waitForExistence(timeout: 15), app.debugDescription)
        later.tap()
        let activate = app.buttons["login-pending"]
        XCTAssertTrue(activate.waitForExistence(timeout: 15), app.debugDescription)
        reveal(activate, in: app)
        activate.tap()
        let automatic = app.switches["auto-sign-in"].firstMatch
        XCTAssertTrue(automatic.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(automatic.value as? String, "1")
        automatic.tap()
        XCTAssertEqual(automatic.value as? String, "0")
        let login = app.buttons["confirm-device-login"]
        XCTAssertTrue(login.wait(for: \.isEnabled, toEqual: true, timeout: 10))
        login.tap()
        let account = app.tabBars.buttons["Me"]
        XCTAssertTrue(account.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(app.tabBars.buttons["Rooms"].isSelected)
        XCTAssertTrue(app.tabBars.buttons["Friends"].exists)
        XCTAssertTrue(app.tabBars.buttons["Admin"].waitForExistence(timeout: 5))
        checkDirectories(in: app)
        checkSpaceManagement(in: app)

        // Cold launch with the actual saved site, without the empty test override.
        app.terminate()
        app.launchArguments = ["-appLanguage", "en"]
        app.launch()
        let resume = app.buttons["continue-saved-login"]
        XCTAssertTrue(resume.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.staticTexts[nickname].exists)
        XCTAssertFalse(account.exists)
        let change = app.buttons["choose-server"]
        let recent = app.buttons["recent-server"]
        let back = app.buttons["back-to-saved-login"]
        reveal(change, in: app)
        change.tap()
        XCTAssertTrue(recent.waitForExistence(timeout: 5), app.debugDescription)
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(resume.waitForExistence(timeout: 5))
        XCTAssertFalse(account.exists)
        XCTAssertTrue(resume.wait(for: \.isEnabled, toEqual: true, timeout: 10))
        resume.tap()
        XCTAssertTrue(account.waitForExistence(timeout: 20), app.debugDescription)
        account.tap()
        let setting = app.switches["setting-auto-login"].firstMatch
        XCTAssertTrue(setting.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(setting.value as? String, "0")
        checkAccountSettings(in: app, nickname: nickname)
        let signOut = app.buttons["sign-out"]
        for _ in 0..<6 where !signOut.isHittable { app.swipeUp() }
        XCTAssertTrue(signOut.isHittable, app.debugDescription)
        signOut.tap()
        app.alerts.buttons["Sign out"].tap()
        XCTAssertTrue(resume.waitForExistence(timeout: 12), app.debugDescription)
        XCTAssertFalse(account.exists)
        reveal(change, in: app)
        change.tap()
        XCTAssertTrue(recent.waitForExistence(timeout: 5))
        recent.tap()
        XCTAssertTrue(app.buttons["login-existing"].waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(account.exists)
    }

    private func checkDirectories(in app: XCUIApplication) {
        let room = app.buttons["voice-room-friends"]
        XCTAssertTrue(room.waitForExistence(timeout: 10))
        room.tap()
        // Opening a room must still stop at its preview, before joining.
        XCTAssertTrue(app.buttons["room-join"].waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(room.waitForExistence(timeout: 5))

        app.tabBars.buttons["Friends"].tap()
        let verified = app.buttons["friends-verified"]
        let blocked = app.buttons["friends-blocked"]
        let browse = app.buttons["friends-browse-rooms"]
        let manage = app.buttons["manage-unverified-devices"]
        XCTAssertTrue(browse.waitForExistence(timeout: 5))
        XCTAssertTrue(manage.isHittable)
        XCTAssertGreaterThanOrEqual(verified.frame.height, 44)
        XCTAssertEqual(verified.frame.width, blocked.frame.width, accuracy: 1)
        XCTAssertFalse(verified.frame.intersects(blocked.frame))
        blocked.tap()
        XCTAssertTrue(browse.waitForNonExistence(timeout: 5))
        XCTAssertFalse(manage.exists)
        XCTAssertTrue(app.staticTexts["friends-empty-title"].exists)
        verified.tap()
        XCTAssertTrue(browse.waitForExistence(timeout: 5))
        browse.tap()
        XCTAssertTrue(room.waitForExistence(timeout: 5))
        XCTAssertTrue(app.tabBars.buttons["Rooms"].isSelected)
    }

    private func checkSpaceManagement(in app: XCUIApplication) {
        app.tabBars.buttons["Admin"].tap()
        let registration = app.buttons["admin-registration"]
        XCTAssertTrue(registration.waitForExistence(timeout: 10), app.debugDescription)
        let title = registration.label
        let tabs = ["admin-requests", "admin-rooms", "admin-members", "admin-maintenance"].map { app.buttons[$0] }
        for tab in tabs {
            XCTAssertGreaterThanOrEqual(tab.frame.height, 44)
            XCTAssertEqual(tab.frame.width, tabs[0].frame.width, accuracy: 1)
        }

        // Open a real review on the disposable site. Cancel without changing registration.
        registration.tap()
        XCTAssertTrue(app.buttons["confirm-admin-action"].waitForExistence(timeout: 10), app.debugDescription)
        app.buttons["cancel-admin-action"].tap()
        XCTAssertTrue(app.buttons["confirm-admin-action"].waitForNonExistence(timeout: 5))
        XCTAssertEqual(registration.label, title)

        tabs[1].tap()
        XCTAssertTrue(app.textFields["admin-new-room-name"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.buttons["admin-create-room"].isEnabled)
        app.buttons["admin-room-friends"].tap()
        XCTAssertTrue(app.navigationBars["Edit Room"].waitForExistence(timeout: 5))
        let password = app.buttons["admin-room-password-controls"]
        XCTAssertTrue(password.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.secureTextFields.firstMatch.exists)
        password.tap()
        XCTAssertTrue(app.secureTextFields.firstMatch.waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()

        XCTAssertTrue(tabs[2].waitForExistence(timeout: 5))
        tabs[2].tap()
        let device = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "This device")).firstMatch
        XCTAssertTrue(device.waitForExistence(timeout: 5), app.debugDescription)
        tabs[3].tap()
        XCTAssertTrue(app.textFields["admin-maintenance-duration"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["admin-maintenance-schedule"].isEnabled)
        XCTAssertFalse(app.buttons["admin-maintenance-end"].exists)
        tabs[0].tap()
        XCTAssertTrue(registration.waitForExistence(timeout: 5))
    }

    private func checkAccountSettings(in app: XCUIApplication, nickname: String) {
        let edit = app.buttons["edit-profile"]
        let authorize = app.buttons["authorize-new-device"]
        XCTAssertTrue(edit.isHittable && authorize.isHittable)
        XCTAssertFalse(edit.frame.intersects(authorize.frame))
        edit.tap()
        let name = app.textFields["nickname-input"]
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        XCTAssertEqual(name.value as? String, nickname)
        XCTAssertFalse(app.buttons["save-profile"].isEnabled)
        app.buttons["cancel-profile-edits"].tap()
        XCTAssertTrue(name.waitForNonExistence(timeout: 5))

        // Each tile in the same form row must have an independent tap target.
        let cache = app.buttons["account-cache"]
        let logs = app.buttons["account-logs"]
        let notices = app.buttons["about-licenses"]
        for _ in 0..<3 where !cache.isHittable { app.swipeUp() }
        for item in [cache, logs, notices] {
            XCTAssertTrue(item.isHittable, item.debugDescription)
            XCTAssertGreaterThanOrEqual(item.frame.height, 44)
        }
        XCTAssertFalse(cache.frame.intersects(logs.frame))
        XCTAssertFalse(logs.frame.intersects(notices.frame))
        cache.tap()
        XCTAssertTrue(app.buttons["clear-attachment-cache"].waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(logs.waitForExistence(timeout: 5))
        logs.tap()
        XCTAssertTrue(app.switches["log-recording"].firstMatch.waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(notices.waitForExistence(timeout: 5))
        notices.tap()
        XCTAssertTrue(app.staticTexts["license-text"].waitForExistence(timeout: 5))
        app.buttons["close-licenses"].tap()
        XCTAssertTrue(app.staticTexts["license-text"].waitForNonExistence(timeout: 5))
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
