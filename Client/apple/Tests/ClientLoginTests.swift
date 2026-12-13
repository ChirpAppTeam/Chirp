import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
import SwiftUI
#if os(macOS)
import AppKit
#else
import UIKit
#endif
@testable import Chirp
#endif

@Test func backupMustRoundTripFromDiskWithCorrectPassword() async throws {
    let core = try v6Core(), password = Data("independent recovery password".utf8)
    var draft = try await Enrollment.register(core, name: "Member", password: password)
    #expect(!draft.backupExported && !draft.checked)
    draft.didExportBackup(for: "another request")
    #expect(!draft.backupExported)
    #expect(throws: ClientFailure(.loginIncomplete)) { try draft.prepared() }
    let dir = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: false)
    defer { try? FileManager.default.removeItem(at: dir) }
    let url = dir.appending(path: "account.chirpkey"), backup = try #require(draft.backup)
    try backup.write(to: url, options: .atomic)
    draft.didExportBackup(for: try #require(draft.device.pendingRequest))
    #expect(draft.backupExported && !draft.checked)
    #expect(throws: ClientFailure(.loginIncomplete)) { try draft.prepared() }
    let file = try RecoveryFile.read(url)
    await #expect(throws: ClientFailure(.identityChanged)) { try await draft.readBack(core, file: Data(), password: password) }
    #expect(draft.backupExported && !draft.checked)
    await #expect(throws: MLSError.self) { try await draft.readBack(core, file: file, password: Data("incorrect password!".utf8)) }
    #expect(!draft.checked)
    try await draft.readBack(core, file: file, password: password)
    #expect(draft.checked)
    let account = draft.device.bundle.account
    #expect(throws: ClientFailure(.loginIncomplete)) { try draft.correctNickname("River") }
    #expect(draft.name == "Member" && draft.checked)
    #expect(draft.device.bundle.account == account && draft.backup == backup)
    try Data(repeating: 0, count: 4097).write(to: url)
    #expect(throws: MLSError.self) { try RecoveryFile.read(url) }
}

@Test func onlyExplicitRegistrationFormRejectionAllowsNicknameCorrection() async throws {
    let core = try v6Core(), password = Data("independent recovery password".utf8)
    var draft = try await Enrollment.register(core, name: "Admin", password: password)
    let backup = try #require(draft.backup)
    try await draft.readBack(core, file: backup, password: password)
    let frozen = try draft.prepared()
    for failure in [ClientFailure(.networkFailure), ClientFailure(.invalid, httpStatus: 500),
                    ClientFailure(.applicationNotReceived), ClientFailure(.registrationRejected)] {
        var retry = frozen
        retry.handleFormRejection(failure)
        #expect(retry.awaitingReceipt && !retry.needsNicknameCorrection)
        #expect(try retry.prepared().device.cbor == frozen.device.cbor)
    }
    for code in [ClientErrorCode.reservedNickname, .invalid] {
        var rejected = frozen
        rejected.handleFormRejection(ClientFailure(code, httpStatus: 400))
        #expect(rejected.needsNicknameCorrection && rejected.staged && rejected.checked)
        #expect(throws: ClientFailure(.loginIncomplete)) { try rejected.prepared() }
        for invalid in ["   ", " Admin ", "a\nb"] {
            #expect(throws: ClientFailure(.invalid)) { try rejected.correctNickname(invalid) }
        }
        try rejected.correctNickname("  River  ")
        #expect(!rejected.needsNicknameCorrection && rejected.name == "River")
        #expect(throws: ClientFailure(.loginIncomplete)) { try rejected.correctNickname("Other") }
        let updated = try rejected.prepared()
        #expect(updated.backup == backup && updated.device.bundle == frozen.device.bundle)
        #expect(updated.device.pendingRequest == frozen.device.pendingRequest)
    }
    var recovery = try await Enrollment.recover(core, file: backup, password: password).prepared()
    recovery.handleFormRejection(ClientFailure(.invalid, httpStatus: 400))
    #expect(!recovery.needsNicknameCorrection && recovery.name == nil)
}

@Test func offlineRecoveryBindsFreshDeviceToBackedUpAccount() async throws {
    let original = try v6Core(), password = Data("offline recovery password".utf8)
    let registration = try await Enrollment.register(original, name: "Member", password: password)
    let backup = try #require(registration.backup)
    let fresh = try MLSClient(sid: original.sid, origin: original.origin)
    let recovery = try await Enrollment.recover(fresh, file: backup, password: password)
    let old = registration.device, new = recovery.device
    #expect(recovery.checked)
    #expect(new.bundle.account == old.bundle.account)
    #expect(new.bundle.root == old.bundle.root)
    #expect(new.syncKey == old.syncKey)
    #expect(new.bundle.chain.count == 1)
    let first = try fresh.verify(old.bundle), replacement = try fresh.verify(new.bundle)
    // Even explicit replacement consent cannot sacrifice an activation key.
    #expect(try old.replacementRequired(by: old, approved: nil, core: fresh) == nil)
    for candidate in [new, nil] {
        #expect(throws: ClientFailure(.activationRequired)) {
            try old.replacementRequired(by: candidate, approved: first.fingerprint, core: fresh)
        }
    }
    var differentRequest = old
    differentRequest.application = .init(id: try MLSClient.randomID().hexString, name: "Member")
    #expect(throws: ClientFailure(.activationRequired)) {
        try old.replacementRequired(by: differentRequest, approved: nil, core: fresh)
    }
    let another = try await Enrollment.recover(fresh, file: backup, password: password)
    #expect(try new.replacementRequired(by: new, approved: nil, core: fresh) == nil)
    for candidate in [another.device, nil] {
        #expect(try new.replacementRequired(by: candidate, approved: first.fingerprint, core: fresh) == replacement.fingerprint)
        #expect(try new.replacementRequired(by: candidate, approved: replacement.fingerprint, core: fresh) == nil)
    }
    #expect(replacement.id != first.id)
    #expect(replacement.signing != first.signing)
    #expect(replacement.login != first.login)
    #expect(replacement.peer != first.peer)
    #expect(try fresh.publicKeys(new.keys) == [replacement.signing, replacement.login, replacement.peer])
}

@Test func recoveryFilenameUsesLocalCalendarAndSafeNickname() {
    #if os(iOS)
    let platform = "iOS"
    #else
    let platform = "macOS"
    #endif
    let date = Date(timeIntervalSince1970: 17 * 3600)
    let zone = TimeZone(secondsFromGMT: 8 * 3600)!
    let file = RecoveryFile.filename(nickname: " .小林/🍊:A ", now: date, timeZone: zone)
    #expect(file == "小林_🍊_A_\(platform)_1970-01-02.chirpkey")
    #expect(RecoveryFile.filename(nickname: "...").hasPrefix("Chirp_"))
    #expect(RecoveryFile.filename(nickname: String(repeating: "🍊", count: 80)).utf8.count <= 255)
}

@MainActor @Test func onlyTransportInterruptionsCanRetryLogin() {
    #expect(ApplicationSession.transportInterrupted(POSIXError(.ENOTCONN)))
    #expect(ApplicationSession.transportInterrupted(URLError(.networkConnectionLost)))
    #expect(ApplicationSession.transportInterrupted(URLError(.notConnectedToInternet)))
    #expect(!ApplicationSession.transportInterrupted(URLError(.serverCertificateUntrusted)))
    #expect(ApplicationSession.transportInterrupted(ClientFailure(.networkFailure)))
    #expect(!ApplicationSession.transportInterrupted(ClientFailure(.denied, httpStatus: 403)))
    #expect(!ApplicationSession.transportInterrupted(ClientFailure(.identityBlacklisted)))
    #expect(!ApplicationSession.transportInterrupted(ClientFailure(.authorizationStale)))
    #expect(!ApplicationSession.transportInterrupted(MLSError.rejected))
    #expect(!ApplicationSession.transportInterrupted(CancellationError()))
}

@MainActor @Test func onlyUntouchedSavedInvitationsResumeOncePerLaunch() {
    let saved = ApplicationSession(savedInvite: "saved")
    #expect(saved.resumingLaunch)
    #expect(saved.takeLaunchInvitation() == "saved")
    #expect(!saved.resumingLaunch)
    #expect(saved.takeLaunchInvitation() == nil)

    let external = ApplicationSession(savedInvite: "saved")
    external.invite = "opened from a link"
    #expect(!external.resumingLaunch)
    #expect(external.takeLaunchInvitation() == nil)
    external.invite = "saved"
    #expect(external.takeLaunchInvitation() == nil)

    let fresh = ApplicationSession(savedInvite: "")
    #expect(!fresh.resumingLaunch)
    fresh.invite = "scanned"
    #expect(fresh.takeLaunchInvitation() == nil)
}

@MainActor @Test func clearAccountsForgetsTheSiteAndDraftButKeepsAppPreferencesAndExports() async throws {
    let suite = UUID().uuidString
    let defaults = try #require(UserDefaults(suiteName: suite))
    let root = URL.temporaryDirectory.appending(path: suite)
    defer {
        defaults.removePersistentDomain(forName: suite)
        try? FileManager.default.removeItem(at: root)
    }
    let cache = AttachmentCache(directory: root.appending(path: "cache"))
    let lease = try cache.begin()
    try Data([1]).write(to: lease.directory.appending(path: "attachment"))
    let exported = root.appending(path: "saved.chirpkey")
    try Data([2]).write(to: exported)
    defaults.set("saved", forKey: "v6-selected-invitation")
    defaults.set("en", forKey: AppLanguage.preferenceKey)
    defaults.set(true, forKey: ClientLog.preference)
    let app = ApplicationSession(defaults: defaults)
    #expect(!app.canClearLocalAccounts)
    await #expect(throws: CancellationError.self) { try await app.clearLocalAccounts(cache: cache) {} }
    app.signInManually(ClientFailure(.localUnlockFailed))
    app.draft = try await Enrollment.register(v6Core(), name: "Test", password: Data("independent recovery password".utf8))
    await #expect(throws: ClientFailure(.localUnlockFailed)) {
        try await app.clearLocalAccounts(cache: cache) { throw ClientFailure(.localUnlockFailed) }
    }
    #expect(app.canClearLocalAccounts)
    try await app.clearLocalAccounts(cache: cache) {}
    #expect(app.invite.isEmpty && !app.needsManualSignIn && !app.resumingLaunch)
    #expect(app.draft == nil && app.failure == nil && app.api == nil)
    #expect(ApplicationSession(defaults: defaults).takeLaunchInvitation() == nil)
    #expect(cache.size() == 0)
    #expect(throws: CancellationError.self) { try lease.check() }
    #expect(try Data(contentsOf: exported) == Data([2]))
    #expect(AppLanguage.load(from: defaults) == .english && defaults.bool(forKey: ClientLog.preference))
}

@MainActor @Test func manualSignInCancelsAutomaticWorkAndKeepsTheInvitation() async {
    let app = ApplicationSession(savedInvite: "saved")
    app.resumeOnLaunch()
    #expect(app.resumingLaunch && app.busy)
    app.signInManually()
    app.becameInactive()
    app.checkOnWake()
    await Task.yield()
    #expect(app.needsManualSignIn && app.invite == "saved")
    #expect(!app.resumingLaunch && !app.reconnecting && !app.checkingOnWake)
    #expect(!app.busy && !app.signedIn && app.failure == nil && app.takeLaunchInvitation() == nil)
    app.invite = ""
    #expect(!app.needsManualSignIn)
}

#if DEBUG
@MainActor @Test(arguments: [false, true])
func enrollmentKeepsItsRequestAcrossALostReplyAndApproval(recovering: Bool) async throws {
    let core = try v6Core(), password = Data("account backup for enrollment test".utf8)
    var draft = try await Enrollment.register(core, name: "  Robin  ", password: password)
    let backup = try #require(draft.backup)
    if recovering {
        draft = try await Enrollment.recover(core, file: backup, password: password)
    } else {
        try await draft.readBack(core, file: backup, password: password)
    }
    draft = try draft.prepared()
    #expect(draft.staged && draft.awaitingReceipt)
    let local = draft.device
    // Reopen exactly the bytes staged before the request was sent.
    let staged = try LocalDevice(local.cbor.data, core: core, account: local.bundle.account)
    let id = try #require(staged.pendingRequest)
    #expect(id.utf8.count == 64 && id == local.pendingRequest)
    #expect(staged.activating == !recovering)
    let fingerprint = try core.verify(local.bundle).fingerprint.hexString
    let kind = recovering ? "recover" : "register"
    func receipt(_ request: String, _ state: String) -> CBOR {
        .map(["request": .text(request), "account": .bytes(local.bundle.account),
              "kind": .text(kind), "fingerprint": .text(fingerprint), "state": .text(state)])
    }
    var sends = 0
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, fields, _ in
        #expect(path == "/" + kind)
        #expect(try fields.field("request").string == id)
        #expect(try fields.field("cert").blob == local.bundle.chain.last)
        if !recovering { #expect(try fields.field("name").string == "Robin") }
        sends += 1
        if sends == 1 { throw URLError(.networkConnectionLost) }
        return (200, receipt(id, sends == 2 ? "pending" : "approved"))
    }
    defer { api.close() }
    await #expect(throws: URLError.self) { try await draft.submit(api) }
    #expect(throws: ClientFailure(.loginIncomplete)) { try draft.correctNickname("River") }
    #expect(draft.name == (recovering ? nil : "Robin"))
    let pending = try await draft.submit(api)
    #expect(pending.id == staged.pendingRequest && !pending.approved)
    let approved = try await draft.submit(api)
    #expect(approved.id == staged.pendingRequest && approved.approved)
    var restored = try Enrollment(resumingUnsent: staged)
    #expect(restored.checked && restored.staged && !restored.awaitingReceipt)
    #expect(restored.name == draft.name && restored.device.bundle == draft.device.bundle)
    #expect(throws: ClientFailure(.loginIncomplete)) { try restored.correctNickname("River") }
    #expect(restored.name == (recovering ? nil : "Robin"))
    #expect(try restored.prepared().device.pendingRequest == id)
    #expect(try !api.checkReceipt(receipt(id, "pending"), for: staged).approved)
    #expect(try api.checkReceipt(receipt(id, "approved"), for: staged).approved)
    #expect(throws: ClientFailure(.registrationRejected)) { try api.checkReceipt(receipt(id, "rejected"), for: staged) }
    #expect(throws: MLSError.self) { try api.checkReceipt(receipt("different", "approved"), for: staged) }
}

@MainActor @Test func applicationStatusRequiresAMatchingServerReceipt() async throws {
    let core = try v6Core()
    var device = try v6Device(core)
    let id = try MLSClient.randomID().hexString
    device.application = .init(id: id, name: "Robin")
    let fingerprint = try core.verify(device.bundle).fingerprint.hexString
    let clock = NetworkClock(query: { [NetworkTimeSample(utc: Date(), received: .now, roundTrip: .zero)] })
    @MainActor final class Lookup { var reply: (Int, CBOR)? }
    let lookup = Lookup()
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite()), clock: clock) { path, request, _ in
        if path == "/activate/challenge" { return (404, .text("NOT_FOUND")) }
        #expect(path == "/request")
        #expect(try request.field("request").string == id)
        guard let reply = lookup.reply else { throw URLError(.timedOut) }
        return reply
    }
    defer { api.close() }
    var receipt: Enrollment.Receipt?
    func check() async throws {
        receipt = nil
        _ = try await api.loginChallenge(device) { receipt = $0 }
    }
    await #expect(throws: URLError.self) { try await check() }
    #expect(receipt == nil)
    lookup.reply = (404, .text("NOT_FOUND"))
    await #expect(throws: ClientFailure(.applicationNotReceived)) { try await check() }
    #expect(receipt == nil)
    func response(_ state: String, request: String) -> (Int, CBOR) {
        (200, .map(["request": .text(request), "account": .bytes(device.bundle.account), "kind": .text("register"),
                    "fingerprint": .text(fingerprint), "state": .text(state)]))
    }
    lookup.reply = response("approved", request: "different")
    await #expect(throws: MLSError.self) { try await check() }
    #expect(receipt == nil)
    lookup.reply = response("rejected", request: id)
    await #expect(throws: ClientFailure(.registrationRejected)) { try await check() }
    #expect(receipt == nil)
    lookup.reply = response("pending", request: id)
    await #expect(throws: ClientFailure(.registrationPending)) { try await check() }
    #expect(receipt == .init(id: id, fingerprint: fingerprint, approved: false))
    lookup.reply = response("approved", request: id)
    await #expect(throws: ClientFailure(.notFound, httpStatus: 404)) { try await check() }
    #expect(receipt == .init(id: id, fingerprint: fingerprint, approved: true))
}
#endif

#if DEBUG && !SWIFT_PACKAGE
@MainActor @Test(arguments: [false, true])
func registrationShowsAnEditorOnlyAfterFormRejection(rejected: Bool) async throws {
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { _, _, _ in throw URLError(.badURL) }
    defer { api.close() }
    let app = ApplicationSession(savedInvite: "")
    let password = Data("test account password".utf8)
    var draft = try await Enrollment.register(api.native, name: "Admin", password: password)
    let backup = try #require(draft.backup)
    try await draft.readBack(api.native, file: backup, password: password)
    if rejected {
        draft = try draft.prepared()
        draft.handleFormRejection(ClientFailure(.reservedNickname, httpStatus: 400))
    }
    app.draft = draft
    let form = IdentitySetupView(app: app, api: api, mode: .register) {}
    #if os(macOS)
    let host = NSHostingView(rootView: form.frame(width: 410))
    let window = NSWindow(contentRect: NSRect(origin: CGPoint(x: -4000, y: -4000), size: host.fittingSize),
                          styleMask: [.borderless], backing: .buffered, defer: false)
    window.contentView = host
    window.orderFront(nil)
    defer { window.orderOut(nil) }
    host.layoutSubtreeIfNeeded()
    func hasEditor(_ view: NSView) -> Bool {
        if let field = view as? NSTextField, field.isEditable { return true }
        return view.subviews.contains { hasEditor($0) }
    }
    #expect(hasEditor(host) == rejected)
    #else
    let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
    let window = UIWindow(windowScene: scene)
    let host = UIHostingController(rootView: form)
    window.rootViewController = host
    window.isHidden = false
    defer { window.isHidden = true }
    host.view.layoutIfNeeded()
    func hasEditor(_ view: UIView) -> Bool {
        view is UITextField || view.subviews.contains { hasEditor($0) }
    }
    #expect(hasEditor(host.view) == rejected)
    #endif
}
#endif
