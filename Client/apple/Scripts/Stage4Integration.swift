import ChirpMLS
import CryptoKit
import Foundation
import LocalAuthentication
import Observation
import Security
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

extension NativeIdentityChecks {
@Test(.timeLimit(.minutes(6))) func swiftIdentityAgainstGoGateway() async throws {
    #if os(iOS)
    let dir = URL.cachesDirectory.appending(path: "ChirpIdentityChecks")
    let site = try ServerConnection(invite: String(contentsOf: dir.appending(path: "invite"), encoding: .utf8))
    #else
    let env = ProcessInfo.processInfo.environment
    let site = try ServerConnection(invite: #require(env["CHIRP_TEST_INVITE"]))
    let dir = try URL(filePath: #require(env["CHIRP_TEST_DIR"]))
    #endif
    let trust = try FixtureTrust(Data(contentsOf: dir.appending(path: "anchor.der")))
    let time = FixtureTime()
    func connect(_ floor: UInt64 = 0) async throws -> APIClient {
        let session = URLSession(configuration: .ephemeral, delegate: trust, delegateQueue: nil)
        return try await APIClient.connect(site, floor: floor, clock: time.makeClock(), session: session)
    }
    await #expect(throws: MLSError.self) { try await connect(2) }
    let admin = try await connect(), member = try await connect(), newcomer = try await connect()
    defer { admin.close(); member.close(); newcomer.close() }
    #expect(try admin.native.binding().count == 48)
    #expect(try admin.native.binding() != member.native.binding())
    let password = Data("read the saved backup again".utf8)
    func register(_ api: APIClient, _ name: String, using app: ApplicationSession? = nil) async throws -> (LocalDevice, URL) {
        var draft = try await Enrollment.register(api.native, name: name, password: password)
        await #expect(throws: ClientFailure.self) { try await draft.prepared().submit(api) }
        let file = dir.appending(path: name + ".chirpkey")
        try #require(draft.backup).write(to: file)
        try await draft.readBack(api.native, file: RecoveryFile.read(file), password: password)
        if let app {
            app.draft = draft
            try await app.submit()
            #expect(app.receipt?.id == draft.device.pendingRequest && app.draft == nil)
        } else {
            _ = try await draft.prepared().submit(api)
        }
        return (draft.device, file)
    }
    func decide(_ api: APIClient, _ issuer: LocalDevice, _ local: LocalDevice, _ approve: Bool) async throws {
        let body: [String: CBOR] = ["request": .text(try #require(local.pendingRequest)),
                                   "fingerprint": .text(try api.native.verify(local.bundle).fingerprint.hexString)]
        let own = try TrustedDevice(issuer.bundle, api.native.verify(issuer.bundle))
        let pending = try await api.adminList("/admin/requests", parse: AdminApplication.init)
        let row = try #require(pending.first { $0.id == local.pendingRequest })
        #expect(row.account == local.bundle.account)
        let i = try await api.prepareAdmin(approve ? "/admin/approve" : "/admin/reject", body)
        #expect(i.requiresPresence == approve)
        try await api.recheckAdmin(.application(row), own: own)
        try await api.confirmAdmin(i)
        await #expect(throws: ClientFailure(.adminExpired)) { try await api.confirmAdmin(i) }
        await #expect(throws: ClientFailure(.adminTargetChanged)) {
            try await api.recheckAdmin(.application(row), own: own)
        }
    }
    #if os(iOS)
    func freshApp() async throws -> ApplicationSession {
        let app = ApplicationSession(networkClock: time.makeClock())
        app.invite = try String(contentsOf: dir.appending(path: "invite"), encoding: .utf8)
        try await app.connect()
        return app
    }
    #endif
    print("Swift ⇄ Go: registration and bootstrap")
    #if os(iOS)
    let applicant = try await freshApp()
    let known = try #require(try DeviceIdentityStore.recentServers().entries.first)
    #expect(known.site == site)
    let other = try RecentServers.Entry(v6Invite())
    let chooser = ApplicationSession(savedInvite: "", networkClock: time.makeClock())
    await #expect(throws: ClientFailure(.serverConfigurationChanged)) { try await chooser.connect(to: other) }
    #expect(chooser.api == nil && chooser.invite.isEmpty)
    try await chooser.connect(to: known)
    #expect(chooser.api?.site == site && !chooser.signedIn && chooser.takeLaunchInvitation() == nil)
    chooser.disconnect()
    #else
    let applicant: ApplicationSession? = nil
    #endif
    let (old, _) = try await register(admin, "Robin", using: applicant)
    await #expect(throws: ClientFailure(.registrationPending)) { try await admin.authenticate(old) }
    #if os(iOS)
    applicant.enteredBackground()
    let fingerprint = try admin.native.verify(old.bundle).fingerprint.hexString
    try (try #require(old.pendingRequest) + "\n" + fingerprint).write(to: dir.appending(path: "bootstrap"), atomically: true, encoding: .utf8)
    let end = ContinuousClock.now + .seconds(30)
    while !FileManager.default.fileExists(atPath: dir.appending(path: "approved").path) {
        guard .now < end else { throw URLError(.timedOut) }; try await Task.sleep(for: .milliseconds(100))
    }
    applicant.checkOnWake()
    #expect(try DeviceIdentityStore.selected(site) == old.bundle.account)
    #expect(try DeviceIdentityStore.accountIndex(site).account(old.bundle.account)?.pending?.request == old.pendingRequest)
    try await applicant.login()
    try #require(applicant.signedIn && applicant.isAdmin && applicant.device?.bundle == old.bundle)
    #expect(applicant.device?.application == nil)
    #expect(try DeviceIdentityStore.accountIndex(site).account(old.bundle.account)?.saved?.name == applicant.name)
    await applicant.logout()
    let returningAdmin = try await freshApp()
    try await returningAdmin.login()
    try #require(returningAdmin.signedIn && returningAdmin.isAdmin && returningAdmin.device?.bundle == old.bundle)
    await returningAdmin.logout()
    print("First admin activated the staged identity on wake and signed in again")
    #else
    let bootstrap = Process(), input = Pipe()
    bootstrap.executableURL = try URL(filePath: #require(env["CHIRP_TEST_EXEC"]))
    bootstrap.arguments = try ["admin", "bootstrap", "--request", #require(old.pendingRequest)]
    bootstrap.standardInput = input; bootstrap.standardOutput = FileHandle.nullDevice
    try bootstrap.run()
    try input.fileHandleForWriting.write(contentsOf: Data((admin.native.verify(old.bundle).fingerprint.hexString + "\n").utf8))
    try input.fileHandleForWriting.close()
    bootstrap.waitUntilExit()
    try #require(bootstrap.terminationStatus == 0)
    #endif
    try #require(await admin.authenticate(old).admin)
    let bootstrapDevice = try TrustedDevice(old.bundle, admin.native.verify(old.bundle))
    #expect(try await admin.listedDevices(own: bootstrapDevice, all: true).count == 1)
    #expect(try await admin.listedDevices(own: bootstrapDevice, all: false).count == 1)
    #expect(try await admin.listedRooms().contains { $0.isDefault })
    print("Swift ⇄ Go: member approval and KEM login")
    let (pal, backup) = try await register(member, "Member")
    #if os(iOS)
    try await checkFirstActivation(pal, member: member, backup: backup, password: password, freshApp: freshApp) {
        try await decide(admin, old, pal, true)
    }
    #else
    try await decide(admin, old, pal, true)
    #endif
    time.offset = -10
    await #expect(throws: ClientFailure(.networkTimeRequired)) { try await member.loginChallenge(pal) }
    await #expect(throws: ClientFailure(.networkTimeRequired)) { try await DevicePairingSession.requestDevice(newcomer) }
    time.offset = 0
    let pendingLogin = try await member.loginChallenge(pal)
    time.offset = 10
    await #expect(throws: ClientFailure(.networkTimeRequired)) { try await member.finishLogin(pal, challenge: pendingLogin) }
    time.offset = 0
    let login = try await member.finishLogin(pal, challenge: pendingLogin)
    #expect(!login.admin && login.name == "Member")
    #expect(try await member.request("/admin/settings").0 == 403)
    let palID = try member.native.verify(pal.bundle).id
    let challenge = try await newcomer.post("/login/challenge", ["account": .bytes(pal.bundle.account), "device": .bytes(palID)]).blob
    let wrongTunnel = try member.native.loginMAC(bundle: pal.bundle, keys: pal.keys, challenge: challenge)
    #expect(try await newcomer.request("/login", .map(["mac": .bytes(wrongTunnel)])).0 == 403)
    #expect(try await member.request("/me").0 == 200)
    #if os(iOS)
    try await checkRegistrationRetry(newcomer, password: password, freshApp: freshApp) {
        try await decide(admin, old, $0, false)
    }
    #else
    let (refused, _) = try await register(newcomer, "Declined")
    try await decide(admin, old, refused, false)
    await #expect(throws: ClientFailure(.registrationRejected)) { try await newcomer.authenticate(refused) }
    #endif
    #expect(try await admin.post("/profiles").items.map(MemberChoice.init).count == 2)

    try await checkProfile(member, account: pal.bundle.account, reader: admin, readerAccount: old.bundle.account)
    try await checkLobby(admin, member: member, current: bootstrapDevice)

    func send(_ a: APIClient, _ session: Data, _ v: Data, _ kind: String = "flight") async throws {
        try await a.post("/sas/send", ["id": .bytes(session), "kind": .text(kind), "wire": .bytes(v)])
    }
    func next(_ a: APIClient, _ session: Data, _ kind: String = "flight") async throws -> Data {
        let m = try await a.post("/sas/next", ["id": .bytes(session)])
        try #require(try m.field("kind").string == kind)
        return try m.field("wire").blob
    }
    print("Swift ⇄ Go: device directory, room-bound verification and encrypted sync")
    let palCert = try member.native.verify(pal.bundle)
    let good = try await admin.verifiedStatus(account: pal.bundle.account, device: palCert.id, root: pal.bundle.root, minimum: 0)
    #expect(!good.banned && !good.revoked && good.bundle == pal.bundle)
    let trusted = try await checkRoomAudio(admin, old, member, pal, directory: dir)

    // The new phone uses the production pairing state machine. This non-UI
    // issuer exercises Rust FINISH, certificate issuance and box transfer against Go.
    // The app additionally demands system user presence before this operation.
    print("Swift ⇄ Go: unsigned candidate pairing")
    #if os(iOS)
    let candidateApp = try await freshApp()
    defer { candidateApp.disconnect() }
    let previousPhoto = try await admin.changeAvatar(AvatarFixture.solid(0.2), account: old.bundle.account)
    let (device, childAPI) = try await pairDevice(candidateApp, admin: admin, old: old, dir: dir, site: site)
    #expect(candidateApp.ownProfile?.avatarRevision == previousPhoto.avatarRevision)
    try await until { candidateApp.avatars.image(for: device.bundle.account) != nil }
    try await candidateApp.updateNickname("Member")
    #expect(candidateApp.name.count == 8 && candidateApp.name.contains(where: \.isNumber))
    #expect(try await childAPI.post("/me").field("name").string == candidateApp.name)
    try await candidateApp.updateNickname("Robin")
    try await candidateApp.updateAvatar(AvatarImage.prepare(AvatarFixture.solid()).data)
    #expect(candidateApp.ownProfile?.avatarRevision != previousPhoto.avatarRevision)
    try await until { candidateApp.avatars.image(for: device.bundle.account) != nil }
    try await candidateApp.updateAvatar(nil)
    #expect(candidateApp.ownProfile?.avatarRevision == nil)
    #expect(candidateApp.avatars.image(for: device.bundle.account) == nil)
    #else
    let a = try MLSClient(sid: site.sid, origin: site.origin)
    let child = try await DevicePairingSession.requestDevice(newcomer)
    let pairingFile = dir.appending(path: "pairing.png")
    try child.pairingPNG().write(to: pairingFile, options: .atomic)
    let qr = try PairingCode(DevicePairingImages.request(fromImage: pairingFile), site: site)
    #expect(throws: ClientFailure(.verificationEnded)) { try child.pairingPNG(at: child.deadline) }
    let exchange = Task { try await child.exchange() }
    defer { exchange.cancel(); child.cancel() }
    let tuple = try await admin.post("/sas/join", ["id": .bytes(qr.session), "hash": .bytes(qr.fingerprint)]).blob
    try #require(Data(SHA384.hash(data: tuple)) == qr.fingerprint)
    try await send(admin, qr.session, a.replyPairing(issuer: old.bundle, candidate: tuple, keys: old.keys,
                    first: next(admin, qr.session), session: qr.session))
    try await send(admin, qr.session, a.receiveSAS(next(admin, qr.session)))
    try await exchange.value
    let digits = try #require(child.code)
    try requireMatchingCodes(a.sasCode(), digits)
    try #require(child.phase == .comparing)
    #expect(throws: ClientFailure(.verificationEnded)) { try child.pairingPNG() }
    let finish = Task { try await child.confirm() }
    defer { finish.cancel() }
    try await send(admin, qr.session, a.confirmSAS(digits), "tag")
    let proof = try await a.finishSAS(next(admin, qr.session, "tag"))
    try #require(proof.count == 80 && proof.prefix(48) == qr.fingerprint)
    let v = try CBOR.decode(tuple).items, childID = try v[4].blob
    let issued = try admin.native.issueChild(parent: old.bundle, keys: old.keys, device: childID, publicKeys: v.suffix(3).map { try $0.blob })
    let box = try #require(try AES.GCM.seal(old.syncKey, using: SymmetricKey(data: proof.suffix(32)), authenticating: childID).combined)
    let claim = try await admin.post("/pair", ["cert": .bytes(try #require(issued.chain.last)), "box": .bytes(box)]).blob
    try await send(admin, qr.session, claim, "claim")
    guard case .pickup(let pickup) = try await finish.value else { throw MLSError.rejected }
    let resumed = try PairingPickup(pickup.data, site: site, attempt: pickup.attempt)
    let device = try await resumed.collect(newcomer)
    #expect(try await newcomer.authenticate(device).admin)
    let childAPI = newcomer
    #endif
    #expect(device.syncKey == old.syncKey && device.bundle.chain.count == old.bundle.chain.count + 1)
    #expect(try await admin.request("/me").0 == 403)
    let childOwn = try TrustedDevice(device.bundle, childAPI.native.verify(device.bundle))
    let synced = try await TrustBook.open(childAPI.post("/sync/get"), site: site, own: childOwn, key: device.syncKey, previous: nil)
    #expect(synced.version >= 2 && synced.friends(identities: [trusted.id: trusted.device], removed: [:]).devices == [trusted])

    print("Swift ⇄ Go: account recovery and signed revocation")
    let replacement = try await connect()
    defer { replacement.close() }
    let restored = try await Enrollment.recover(replacement.native, file: RecoveryFile.read(backup), password: password)
    #expect(restored.device.bundle.account == pal.bundle.account)
    #expect(restored.device.bundle.root == pal.bundle.root && restored.device.syncKey == pal.syncKey)
    #if os(iOS)
    let storeAuth = try await DeviceIdentityStore.authorize()
    var original = pal
    original.application = nil
    try DeviceIdentityStore.save(original, site: site, context: storeAuth)
    storeAuth.invalidate()
    let visitor = try await freshApp()
    let loginSite = try #require(visitor.api)
    try visitor.selectLocalAccount(old.bundle.account, on: loginSite)
    try visitor.selectLocalAccount(original.bundle.account, on: loginSite)
    try await visitor.login()
    #expect(visitor.device?.bundle == original.bundle)
    try await checkRoomVerification(candidateApp, visitor, label: trusted.label, dir: dir)
    await visitor.logout()
    let submitting = try await freshApp()
    submitting.draft = restored
    submitting.api?.close() // Force delivery failure after submit has staged the keys.
    await #expect(throws: ClientFailure(.networkFailure)) { try await submitting.submit() }
    submitting.disconnect()
    func coldLogin(_ expected: LocalDevice, revokeOriginal: Bool = false) async throws {
        let fresh = try await freshApp()
        defer { fresh.disconnect() }
        let choices = try DeviceIdentityStore.accountIndex(site)
        let row = try #require(choices.account(expected.bundle.account))
        try #require(row.saved != nil && row.pending != nil)
        await #expect(throws: ClientFailure(.deviceIdentityRequired)) { try await fresh.login() }
        let target = try #require(row.target(site: site, pending: expected.application != nil))
        try await fresh.login(target)
        let api = try #require(fresh.api)
        #expect(fresh.signedIn && fresh.device?.bundle == expected.bundle)
        #expect(try await api.post("/me").field("device").blob == api.native.verify(expected.bundle).id)
        if revokeOriginal {
            let owner = try TrustedDevice(expected.bundle, api.native.verify(expected.bundle))
            let rows = try await api.listedDevices(own: owner, all: false)
            let current = try #require(rows.first { $0.id == owner.id })
            let target = try #require(rows.first { $0.id == palCert.id })
            await #expect(throws: ClientFailure(.identityChanged)) {
                try await fresh.revokeDevice(current, from: expected.bundle, on: api)
            }
            let mismatched = try AdminDevice(.map([
                "account": .bytes(target.account), "device": .bytes(target.id), "name": .text(target.name),
                "fingerprint": .bytes(current.fingerprint), "banned": .bool(false), "revoked": .bool(false)
            ]))
            await #expect(throws: ClientFailure(.identityChanged)) {
                try await fresh.revokeDevice(mismatched, from: expected.bundle, on: api)
            }
            try await fresh.revokeDevice(target, from: expected.bundle, on: api)
            #expect(try DeviceIdentityStore.history(site, owner.account).revoked.contains(target.id))
            let updated = try await api.listedDevices(own: owner, all: false)
            #expect(updated.first { $0.id == target.id }?.revoked == true)
            print("Recovered device: self and changed fingerprint rejected, reviewed device revoked")
        }
        await fresh.logout()
    }
    try await coldLogin(original)
    print("Interrupted recovery: fresh session logged in with original Keychain device")
    #endif
    // The staged request ID survives a lost response and a cold launch.
    _ = try await restored.prepared().submit(replacement)
    let recovered = restored.device
    #if os(iOS)
    try await coldLogin(original)
    #endif
    try await decide(childAPI, device, recovered, true)
    #if os(iOS)
    try await coldLogin(recovered, revokeOriginal: true)
    let readAuth = try await DeviceIdentityStore.authorize()
    #expect(try DeviceIdentityStore.load(replacement.site, account: recovered.bundle.account, context: readAuth).bundle == recovered.bundle)
    #expect(try DeviceIdentityStore.pending(replacement.site, account: recovered.bundle.account, context: readAuth) == nil)
    readAuth.invalidate()
    print("Approved recovery after interrupted submission: fresh login promoted candidate")
    #endif
    #expect(try await replacement.authenticate(recovered).name == "Member")
    #if !os(iOS)
    let statement = try replacement.native.revoke(signer: recovered.bundle, keys: recovered.keys, target: pal.bundle)
    try await replacement.post("/revoke", ["device": .bytes(palCert.id), "statement": .bytes(statement)])
    #endif
    let nonce = try MLSClient.randomID()
    let snapshot = try await childAPI.post("/status", ["account": .bytes(pal.bundle.account), "device": .bytes(palCert.id), "nonce": .bytes(nonce)]).blob
    func check(_ bytes: Data, _ n: Data, _ floor: UInt64) throws -> DeviceStatus {
        try childAPI.native.status(bytes, account: pal.bundle.account, device: palCert.id, root: pal.bundle.root, nonce: n, floor: floor)
    }
    let denial = try check(snapshot, nonce, good.revision)
    #expect(denial.revoked && denial.revision > good.revision)
    #expect(throws: MLSError.self) { try check(snapshot, MLSClient.randomID(), 0) }
    #expect(throws: MLSError.self) { try check(snapshot, nonce, denial.revision + 1) }
    #expect(throws: MLSError.self) { try check(Data(snapshot.dropLast()), nonce, 0) }
    #expect(try await member.request("/me").0 == 403)
    // Open two different encrypted lists locally, without changing the gateway
    // or the authenticated requester. Record every actual status target in order.
    func inspect(_ peers: [FriendDevice]) async throws -> ([Data], Set<Data>) {
        let own = try TrustedDevice(device.bundle, childAPI.native.verify(device.bundle))
        var pins = TrustBook()
        for friend in peers {
            try pins.pin([friend.device])
            try pins.verify(friend, previousLabel: pins.label(friend.device.account))
        }
        let packet = try pins.seal(site: site, own: own, key: device.syncKey)
        pins = try TrustBook.open(.map(["version": .uint(1), "sealed": packet.field("sealed")]),
                                  site: site, own: own, key: device.syncKey, previous: nil)
        var queries = [Data]()
        let result = try await AuthorizationRefresh.read(own: own, core: childAPI.native, pins: pins) {
            queries.append(Data("/status/targets".utf8))
            return try await childAPI.statusTargets(own: own)
        } status: { account, id, root in
            queries.append(account + id)
            return try await childAPI.verifiedStatus(account: account, device: id, root: root, minimum: 0)
        }
        let list = pins.friends(identities: result.identities, removed: [:])
        return (queries, result.revoked(in: list))
    }
    let current = try TrustedDevice(recovered.bundle, replacement.native.verify(recovered.bundle))
    let withoutRevoked = try await inspect([]), withRevoked = try await inspect([current.named("Recovered device"), trusted])
    #expect(withoutRevoked.0 == withRevoked.0 && withoutRevoked.0.count == 5)
    #expect(withoutRevoked.1.isEmpty && withRevoked.1 == [trusted.id])
    print("Regular refresh: both decrypted lists queried one directory and the same four devices, revoked friend matched locally")
    #if os(iOS)
    // A known pending receipt must not revive a revoked original. Once
    // approved, that same candidate can prove its own KEM and be promoted.
    let ordinary = try await freshApp()
    let ordinaryAPI = try #require(ordinary.api)
    let setupAuth = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.save(original, site: site, context: setupAuth)
    setupAuth.invalidate()
    let nextDraft = try await Enrollment.recover(ordinaryAPI.native, file: RecoveryFile.read(backup), password: password)
    ordinary.draft = nextDraft
    ordinaryAPI.close(URLError(.networkConnectionLost))
    ordinary.invite = "" // Reconnect to the pinned site that owns the draft.
    try await ordinary.submit()
    #expect(ordinary.api !== ordinaryAPI && ordinary.api?.site == site)
    let withReceipt = nextDraft.device
    #expect(withReceipt.pendingRequest == ordinary.receipt?.id)
    ordinary.disconnect()
    let denied = try await freshApp()
    // A background directory refresh can persist the signed revocation before
    // login. Check both layers explicitly instead of racing that refresh.
    let deniedAPI = try #require(denied.api)
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) { try await deniedAPI.loginChallenge(original) }
    let revoked = try await childAPI.checkedStatus(account: original.bundle.account, device: palCert.id, root: original.bundle.root)
    #expect(revoked.revoked)
    let row = try #require(try DeviceIdentityStore.accountIndex(site).account(original.bundle.account))
    let revokedTarget = try #require(row.target(site: site, pending: false))
    let applying = try #require(row.target(site: site, pending: true))
    await #expect(throws: ClientFailure(.registrationPending)) { try await denied.login(applying) }
    #expect(denied.receipt?.id == applying.identity.request && !denied.signedIn)
    await #expect(throws: ClientFailure(.identityBlacklisted)) { try await denied.login(revokedTarget) }
    #expect(!denied.signedIn && denied.device == nil)
    denied.disconnect()
    try await decide(childAPI, device, withReceipt, true)
    try await coldLogin(withReceipt)
    print("Pending recovery plus revoked original: no login; normal approval enabled new credentials")
    try await checkSilentRecovery(site: site, dir: dir, device: device, trusted: trusted, revokedID: palCert.id)
    try await checkBiometricRecovery(site: site, dir: dir, device: device, parent: old, freshApp: freshApp)

    let sleeping = try await freshApp()
    try await sleeping.login()
    sleeping.becameInactive()
    sleeping.api?.close(URLError(.networkConnectionLost))
    try await until { sleeping.reconnecting }
    let newer = try await connect()
    _ = try await newer.authenticate(device)
    sleeping.checkOnWake()
    try await until { !sleeping.reconnecting }
    #expect(!sleeping.signedIn && sleeping.needsManualSignIn && sleeping.failure?.httpStatus == 403)
    #expect(try await newer.request("/me").0 == 200)
    try await newer.post("/logout")
    newer.close()

    // A pending recovery disables automatic sign-in until the owner
    // explicitly selects a usable account and resolves the pending entry.
    // Only public IDs cross the process boundary via the fixture directory.
    let interrupted = try await freshApp()
    let transport = try #require(interrupted.api)
    let unsent = try await Enrollment.recover(transport.native, file: RecoveryFile.read(backup), password: password)
    let originalID = try transport.native.verify(withReceipt.bundle).id
    let unsentID = try transport.native.verify(unsent.device.bundle).id
    interrupted.draft = unsent
    transport.close()
    await #expect(throws: ClientFailure(.networkFailure)) { try await interrupted.submit() }
    interrupted.disconnect()
    #expect(try DeviceIdentityStore.lastSignIn(for: site) == nil)
    let pendingLaunch = ApplicationSession(networkClock: time.makeClock())
    pendingLaunch.resumeOnLaunch()
    try await until { !pendingLaunch.resumingLaunch }
    #expect(!pendingLaunch.signedIn && pendingLaunch.api == nil)
    let relaunch = try await freshApp()
    await #expect(throws: ClientFailure(.applicationNotReceived)) { try await relaunch.checkApplication() }
    #expect(relaunch.draft?.device.pendingRequest == unsent.device.pendingRequest)
    let slots = try #require(try DeviceIdentityStore.accountIndex(site).account(unsent.device.bundle.account))
    let staged = try #require(slots.target(site: site, pending: true))
    let recoveryReview = try await relaunch.reviewRemoval(staged)
    try await relaunch.discardPending(#require(recoveryReview))
    #expect(relaunch.draft == nil && !relaunch.signedIn)
    try await relaunch.login(automatic: true)
    let relaunchAPI = try #require(relaunch.api)
    try #require(relaunch.device?.bundle == withReceipt.bundle)
    let saved = try #require(try DeviceIdentityStore.lastSignIn(for: site))
    let check = try await DeviceIdentityStore.authorize()
    let matched = try DeviceIdentityStore.loginMarker(saved, site: site, context: check) == relaunchAPI.loginContinuity
    let markerQuery: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: DeviceIdentityStore.identityService,
        kSecAttrAccount as String: "launch-session", kSecUseAuthenticationContext as String: check,
        kSecUseDataProtectionKeychain as String: true, kSecReturnAttributes as String: true
    ]
    var attributes: CFTypeRef?
    try #require(SecItemCopyMatching(markerQuery as CFDictionary, &attributes) == errSecSuccess)
    let protection = try #require(attributes as? [String: Any])
    try #require(protection[kSecAttrAccessible as String] as? String == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    try #require(protection[kSecAttrAccessControl as String] != nil && protection[kSecAttrSynchronizable as String] as? Bool != true)
    check.invalidate()
    try #require(matched && saved.enabled)
    // A killed process only loses the tunnel. The next process must prove
    // continuity with the same device. A logout would erase the server marker.
    relaunch.disconnect()
    print("iOS protected launch choice saved and interrupted without signing out")
    try [String(getpid()), withReceipt.bundle.account.hexString, originalID.hexString, unsentID.hexString]
        .joined(separator: "\n").write(to: dir.appending(path: "recovery-relaunch"), atomically: true, encoding: .utf8)
    #endif
}

// Keep the digits out of assertion diagnostics even on a mismatch.
private func requireMatchingCodes(_ first: String?, _ second: String?) throws {
    let matches = first == second && first?.split(separator: "-", omittingEmptySubsequences: false).map(\.count) == [4, 4, 4]
    try #require(matches)
}

private func until(timeout: Duration = .seconds(5), source: SourceLocation = #_sourceLocation, _ test: () -> Bool) async throws {
    let end = ContinuousClock.now + timeout
    while !test() {
        try #require(ContinuousClock.now < end, "Timed out waiting for a state change", sourceLocation: source)
        try await Task.sleep(for: .milliseconds(15))
    }
}

private func checkRoomAudio(_ a: APIClient, _ local: LocalDevice, _ b: APIClient, _ peer: LocalDevice, directory: URL) async throws -> FriendDevice {
    func trust(_ api: APIClient, _ own: LocalDevice, _ friend: LocalDevice?) async throws -> RoomTrust {
        let start = ContinuousClock.now
        let me = try TrustedDevice(own.bundle, api.native.verify(own.bundle))
        let status = try await AuthorizationRefresh.read(own: me, core: api.native, targets: {
            try await api.statusTargets(own: me)
        }, status: { account, device, root in
            try await api.verifiedStatus(account: account, device: device, root: root, minimum: 0)
        })
        let saved = try friend.map { try TrustedDevice($0.bundle, api.native.verify($0.bundle)).named("Verified friend") }
        return RoomTrust(status, friends: FriendList(version: 0, devices: saved.map { [$0] } ?? []),
                         pins: .init(), expires: start + .seconds(60))
    }
    let aPins = try FixturePins(a, local), bPins = try FixturePins(b, peer)
    func join(_ api: APIClient, _ own: LocalDevice, _ friend: LocalDevice?) async throws -> GroupSession {
        let current = try await trust(api, own, friend)
        let entry = try await api.reserve(room: "friends", password: "")
        let group = try GroupSession(api: api, admission: entry, local: own, trust: current)
        (api === a ? aPins : bPins).install(group)
        group.failed = { error in Issue.record("Room failure: \(error)") }
        return group
    }
    let active = RoomAudioStatus(microphone: true, listening: true)
    let paused = RoomAudioStatus(microphone: false, listening: false)
    let left = try await join(a, local, nil)
    defer { left.stop() }
    left.localAudio = { active }
    left.start()
    try await until { left.permitted && left.activeMembers.count == 1 }

    // A reservation grants neither media nor a verification invitation.
    let right = try await join(b, peer, nil)
    defer { right.stop() }
    right.localAudio = { paused }
    try await until { left.requests.first?.id == right.admission.entry }
    try #require(left.verificationTargets.isEmpty && right.verificationTargets.isEmpty && right.audience == nil)
    #expect(throws: MLSError.self) { try right.core.sealText("not admitted") }
    let round = try #require(left.active)
    let session = try #require(left.audience?.session)
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        try await b.permit(right.admission, session: session, round: round, boxes: .array([]), trustBoxes: .array([]))
    }
    #if os(macOS) && SWIFT_PACKAGE && DEBUG
    let hold = directory.appending(path: "hold-permit-replies")
    let native = try #require(left.media)
    try #require(native.restrict(microphone: true, listening: true))
    let tx = try native.bind(entry: left.admission.entry, transmit: true)
    try #require(tx.permitted)
    var holding = false, attempts = [ContinuousClock.Instant]()
    left.measureStage = { stage in
        if stage == "activated" {
            holding = FileManager.default.createFile(atPath: hold.path, contents: nil)
        } else if holding && stage == "request" {
            attempts.append(.now)
        }
    }
    defer { left.measureStage = nil; try? FileManager.default.removeItem(at: hold) }
    #endif
    right.start()
    #if os(macOS) && SWIFT_PACKAGE && DEBUG
    try await until(timeout: .seconds(8)) { attempts.count >= 2 || left.stopped }
    try #require(attempts.count == 2)
    try #require(left.entries.count == 2)
    try #require(left.lease == nil && !tx.permitted)
    let retryDelay = attempts[0].duration(to: attempts[1])
    try #require(retryDelay >= .milliseconds(2900))
    left.measureStage = nil
    try FileManager.default.removeItem(at: hold)
    print("First permit retried on the same tunnel after", retryDelay)
    #endif
    try await until(timeout: .seconds(15)) {
        left.memberAudio?[right.admission.entryID] == paused && right.memberAudio?[left.admission.entryID] == active
    }
    #if os(macOS) && SWIFT_PACKAGE && DEBUG
    try #require(tx.permitted)
    #endif
    #expect(left.requests.isEmpty && right.requests.isEmpty)
    let muted = RoomAudioStatus(microphone: false, listening: true)
    left.localAudio = { muted }
    try await until { right.memberAudio?[left.admission.entryID] == muted }
    left.localAudio = { nil }
    try await until { right.memberAudio?[left.admission.entryID] == nil && left.permitted && right.permitted }
    left.localAudio = { active }
    try await until { right.memberAudio?[left.admission.entryID] == active }
    try #require(left.active == right.active && left.entries == right.entries && left.entries.count == 2)
    try await until { left.security.level == .limited && right.security.level == .limited }
    let firstScope = try #require(left.audience)
    let fromA = try #require(left.verificationTargets.first), fromB = try #require(right.verificationTargets.first)
    try #require(fromA.outgoing == fromB.incoming && fromB.outgoing == fromA.incoming)
    try #require(aPins.book.records[fromA.peer.id]?.verified == false && bPins.book.records[fromB.peer.id]?.verified == false)
    try #require(left.identity(for: #require(left.members.first { $0.entry == fromA.peerEntry })).isPeer)
    var messages = [Data]()
    right.received = { member, file, body in
        try #require(!file && member.entry == fromA.localEntry)
        messages.append(body)
    }
    defer { right.received = { _, _, _ in } }
    func chat(_ text: String) async throws {
        let idx = messages.count
        let round = try #require(left.active)
        _ = try await a.group(left.admission, "chat", round: round, fields: ["data": .bytes(try left.core.sealText(text))])
        try await until { messages.count == idx + 1 }
        #expect(messages.last == Data(text.utf8))
    }
    try await chat("before verification")
    let first = try await DevicePairingSession.verifyFriend(a, own: local, request: .init(room: fromA))
    first.peerBundle = peer.bundle
    await #expect(throws: ClientFailure(.verificationPeerBusy, httpStatus: 409)) {
        try await DevicePairingSession.verifyFriend(b, own: peer, request: .init(room: fromB))
    }
    let incoming = try await LobbySnapshot(b.post("/state")).invitations
    let selection = try #require(VerificationOptions(targets: [fromB], invitations: incoming).incoming.first)
    try #require(selection.invitationID == first.id)
    #if os(iOS)
    let second = try await DevicePairingSession.verifyFriend(b, own: peer, request: selection)
    second.peerBundle = local.bundle
    async let le: Void = first.exchange(), re: Void = second.exchange()
    _ = try await (le, re)
    try requireMatchingCodes(first.code, second.code)
    async let lc = first.confirm(), rc = second.confirm()
    guard case .trusted(let trustedPal) = try await lc, case .trusted(let trustedAdmin) = try await rc else { throw MLSError.invalid }
    #expect(trustedPal == fromA.peer && trustedAdmin == fromB.peer)
    #else
    // The package runs without app Keychain entitlements. Check the room
    // context on the real gateway, then the exchange on two native clients.
    let id = first.id
    func send(_ api: APIClient, _ value: Data, _ kind: String = "flight") async throws {
        try await api.post("/sas/send", ["id": .bytes(id), "kind": .text(kind), "wire": .bytes(value)])
    }
    func next(_ api: APIClient, _ kind: String = "flight") async throws -> Data {
        let row = try await api.post("/sas/next", ["id": .bytes(id)])
        try #require(try row.field("kind").string == kind)
        return try row.field("wire").blob
    }
    let presented = try await DeviceBundle(CBOR.decode(b.post("/sas/join", [
        "id": .bytes(id), "room_context": fromB.incoming.wire
    ]).blob))
    let remote = try await DeviceBundle(CBOR.decode(next(a, "peer")))
    try #require(presented == local.bundle && remote == peer.bundle)
    let one = try MLSClient(sid: a.site.sid, origin: a.site.origin)
    let two = try MLSClient(sid: b.site.sid, origin: b.site.origin)
    try await send(a, one.startSAS(own: local.bundle, peer: remote, keys: local.keys))
    try await send(b, two.replySAS(own: peer.bundle, peer: presented, keys: peer.keys, first: next(b)))
    try await send(a, one.receiveSAS(next(a)))
    try await send(b, two.receiveSAS(next(b)))
    try #require(try await one.receiveSAS(next(a)).isEmpty)
    let code = try one.sasCode()
    try requireMatchingCodes(two.sasCode(), code)
    try await send(a, one.confirmSAS(code), "tag")
    try await send(b, two.confirmSAS(code), "tag")
    #expect(try await one.finishSAS(next(a, "tag")) == fromA.peer.fingerprint)
    #expect(try await two.finishSAS(next(b, "tag")) == fromB.peer.fingerprint)
    #endif
    let platform = try #require(left.members.first { $0.entry == fromA.peerEntry }?.platform)
    let trusted = try FriendDevice(fromA.peer, label: "Friend phone", platform: platform)
    try await aPins.save(trusted)
    left.updateTrust(try await trust(a, local, peer))
    try await until { left.security.mine.first?.status == .waiting && right.security.mine.first?.status == .checkDevice }
    right.updateTrust(try await trust(b, peer, local))
    try await until { left.security.level == .verified && right.security.level == .verified }
    try #require(left.audience == firstScope && right.audience == firstScope)
    try await chat("verified")
    print("Swift ⇄ Go: unverified admission, pinning, room SAS, reports, encrypted trust and chat passed")
    #if os(macOS) && SWIFT_PACKAGE && DEBUG
    let nativeReceiver = try #require(right.media)
    try #require(nativeReceiver.restrict(microphone: false, listening: true))
    let rx = try nativeReceiver.bind(entry: left.admission.entry, transmit: false)
    let sample = Data([0xf8, 0xff, 0xfe])
    for _ in 0..<2 {
        let base = try #require(left.active)
        let oldID = try Data(hex: base, count: 32)
        let end = ContinuousClock.now + .seconds(80)
        var refresh = ContinuousClock.now, count = 0
        while left.active == base && ContinuousClock.now < end {
            if refresh <= .now {
                left.updateTrust(try await trust(a, local, peer))
                right.updateTrust(try await trust(b, peer, local))
                refresh = .now + .seconds(15)
            }
            if left.active == base && right.active == base {
                guard case let .frame(packet, valid) = tx.process(sample, capturedRound: oldID), valid(),
                      case let .frame(decoded, playable) = rx.process(packet), decoded == sample, playable() else {
                    throw MLSError.rejected
                }
                count += 1
            }
            try await Task.sleep(for: .milliseconds(20))
        }
        try await until { left.active != base && right.active == left.active && left.permitted && right.permitted }
        try #require(left.continuousFrom == base && right.continuousFrom == base && count > 0)
        try #require(left.verificationTargets == [fromA] && right.verificationTargets == [fromB])
        try #require(left.audience == firstScope && right.audience == firstScope && tx.permitted && rx.permitted)
        if case .frame = tx.process(sample, capturedRound: oldID) { Issue.record("Stale capture accepted after switch") }
        try await until { left.security.level == .verified && right.security.level == .verified }
        try await chat("after scheduled rotation")
        print("Swift ⇄ Go: scheduled rotation kept both bindings and the exact audience after", count, "voice frames")
    }
    #endif
    try #require(try await right.withdraw().value == .admission)
    try await until { left.permitted && left.entries == [left.admission.entry] }
    try #require(left.verificationTargets.isEmpty && left.security.level == .solo)
    // Withdraw an unstarted reservation, and reject stale leave against a fresh one.
    let cancelled = try await join(b, peer, nil)
    try await until { left.requests.first?.id == cancelled.admission.entry }
    try #require(try await b.leaveRoom(cancelled.admission) == .reservation)
    cancelled.stop()
    try await until { left.requests.isEmpty }
    for kick in [false, true] {
        let visitor = try await join(b, peer, nil)
        defer { visitor.stop() }
        visitor.start()
        try await until { visitor.permitted && left.permitted && left.entries.count == 2 }
        try #require(try await b.leaveRoom(cancelled.admission) == .absent)
        try #require(!left.verificationTargets.contains(fromA) && left.audience != firstScope)
        if kick {
            // A deliberate kick closes the room stream, or a pending
            // heartbeat/permit observes the denial before EOF arrives.
            var ended = false
            visitor.failed = { _ in ended = true }
            try await a.confirmAdmin(a.prepareAdmin("/admin/room/kick", visitor.admission.fields))
            try await until { visitor.stopped && ended }
            try #require(!visitor.permitted && visitor.media == nil)
        } else { visitor.stop() }
        try await until(timeout: .seconds(20)) { left.entries == [left.admission.entry] && left.permitted }
    }
    try #require(try await left.withdraw().value == .admission)
    let again = try await join(b, peer, nil)
    defer { again.stop() }
    again.start()
    try await until { again.permitted && again.activeMembers.count == 1 }
    try #require(firstScope.session != again.audience?.session)
    try #require(try await again.withdraw().value == .admission)
    print("Swift ⇄ Go: withdrawal, stream loss, kick, readmission and fresh session passed")
    return trusted
}

private func checkProfile(_ member: APIClient, account: Data, reader admin: APIClient, readerAccount: Data) async throws {
    // Read profile updates back over a different account's tunnel. A QR image
    // gives us a recognizable payload even after the server resizes the PNG.
    try await member.post("/profile/name", ["name": .text("Updated member")])
    let profiles = try await admin.post("/profiles").items.map(MemberChoice.init)
    #expect(profiles.first { $0.id == account }?.name == "Updated member")
    let denied = try await member.request("/profile/name", .map(["name": .text("admin")]))
    #expect(denied.0 == 400 && member.failure(denied.0, denied.1).code == ClientErrorCode.reservedNickname.rawValue)
    let assigned = try await MemberChoice(member.post("/profile/name", ["name": .text("Robin")]))
    #expect(assigned.name.count == 8 && assigned.name.contains(where: \.isNumber) && assigned.name.contains(where: \.isLetter))
    var reset: MemberChoice?
    admin.onProfileChange = { reset = $0 }
    defer { admin.onProfileChange = nil }
    try await admin.confirmAdmin(admin.prepareAdmin("/admin/reset-name", ["account": .bytes(account)]))
    let updated = try #require(reset)
    #expect(updated.id == account && updated.name.count == 8 && updated.name != assigned.name)
    #expect(try await member.post("/me").field("name").string == updated.name)
    try await member.post("/profile/name", ["name": .text("Member")])
    let image = try AvatarImage.prepare(DevicePairingImages.png("Profile image"))
    let avatar = try await member.changeAvatar(image.data, account: account)
    let revision = try #require(avatar.avatarRevision)
    let lookup: [String: CBOR] = ["account": .bytes(account), "revision": .text(revision.hexString)]
    let wrongSize = try AvatarFixture.solid(width: 512, height: 512)
    #expect(try await member.request("/profile/avatar/set", .map(["image": .bytes(wrongSize)])).0 == 400)
    let downloaded = try await admin.avatar(.init(account: account, revision: revision))
    #expect(try DevicePairingImages.request(fromImage: downloaded) == "Profile image")
    let photo = try AvatarImage.prepare(AvatarFixture.photo())
    let replacement = try await member.changeAvatar(photo.data, account: account)
    #expect(replacement.revision > avatar.revision && replacement.avatarRevision != revision)
    #expect(try await admin.request("/profile/avatar", .map(lookup)).0 == 404)
    let directory = try await admin.post("/profiles").items.map(MemberChoice.init)
    #expect(directory.first { $0.id == account } == replacement)
    let cache = MemberAvatars()
    defer { cache.reset() }
    cache.sync(directory, own: readerAccount, fetch: admin.avatar)
    try await until { cache.image(for: account) != nil }
    let removed = try await member.changeAvatar(nil, account: account)
    #expect(removed.revision > replacement.revision && removed.avatarRevision == nil)
    let refreshed = try await admin.post("/profiles").items.map(MemberChoice.init)
    cache.sync(refreshed, own: readerAccount, fetch: admin.avatar)
    #expect(cache.image(for: account) == nil)
    let last = try #require(replacement.avatarRevision)
    #expect(try await admin.request("/profile/avatar", .map(["account": .bytes(account), "revision": .text(last.hexString)])).0 == 404)
    print("Swift ⇄ Go: uploaded, replaced, verified and removed a profile photo across accounts")
}

private func checkLobby(_ admin: APIClient, member: APIClient, current: TrustedDevice) async throws {
    func action(_ api: APIClient, _ path: String, _ body: [String: CBOR]) async throws {
        print("Admin operation", path)
        try await api.confirmAdmin(api.prepareAdmin(path, body))
    }
    // An active CBOR-seq stream and ordinary requests share one negotiated TLS connection.
    print("Swift ⇄ Go: multiplexed lobby events and admin mutations")
    var snapshots = [[LobbyRoom]]()
    let events = Task { try await admin.request("/events", onEvent: { snapshots.append(try LobbySnapshot($0).rooms) }) }
    defer { events.cancel() }
    try await until { !snapshots.isEmpty }
    try await action(admin, "/admin/room/create", ["name": .text("Library")])
    try await until { snapshots.last?.contains { $0.name == "Library" } == true }
    let room = try #require(try await LobbyRoom.rooms(admin.post("/state")).first { $0.name == "Library" })
    try await action(admin, "/admin/room/rename", ["room": .text(room.id), "name": .text("Reading")])
    try await action(admin, "/admin/room/description", ["room": .text(room.id), "description": .text("读书会")])
    let directory = try await member.post("/state").field("rooms").items
    let edited = try #require(try directory.first { try $0.field("room_id").string == room.id })
    #expect(try edited.field("display_name").string == "Reading")
    #expect(try edited.field("description").string == "读书会")
    try await action(admin, "/admin/room/description", ["room": .text(room.id), "description": .text("")])
    #expect(try await admin.listedRooms().first { $0.id == room.id }?.description == AdminRoomInput.defaultDescription)
    try await action(admin, "/admin/room/password", ["room": .text(room.id), "password": .text("test room password")])
    #expect(try await LobbyRoom.rooms(admin.post("/state")).first { $0.id == room.id }?.passwordRequired == true)
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        try await member.reserve(room: room.id, password: "incorrect")
    }
    #expect(try await LobbyRoom.rooms(member.post("/state")).first { $0.id == room.id }?.occupiedCount == 0)
    let entry = try await member.reserve(room: room.id, password: "test room password")
    let retry = try await member.reserve(room: room.id, password: "test room password")
    #expect(entry == retry)
    let own = try await LobbySnapshot(member.post("/state")).rooms
    let waiting = try #require(own.first { $0.id == room.id })
    #expect(waiting.hasPlace && waiting.waitingCount == 1 && waiting.members.isEmpty)
    try await until {
        snapshots.last?.contains { $0.id == room.id && !$0.hasPlace && $0.waitingCount == 1 && $0.members.isEmpty } == true
    }
    try await member.post("/room/leave", entry.fields)
    try await until { snapshots.last?.contains { $0.id == room.id && $0.occupiedCount == 0 } == true }

    // With no heartbeat or explicit leave, expiry must also refresh the
    // observer's stream and clear the reserving login's personal flag.
    let expiring = try await member.reserve(room: room.id, password: "test room password")
    #expect(expiring != entry)
    try await until { snapshots.last?.contains { $0.id == room.id && $0.waitingCount == 1 } == true }
    try await until(timeout: .seconds(18)) {
        snapshots.last?.contains { $0.id == room.id && $0.occupiedCount == 0 } == true
    }
    let released = try await LobbySnapshot(member.post("/state")).rooms
    #expect(released.contains { $0.id == room.id && !$0.hasPlace && $0.occupiedCount == 0 })
    try await action(admin, "/admin/room/clear-password", ["room": .text(room.id)])
    try await action(admin, "/admin/room/delete", ["room": .text(room.id)])
    let reg = try await admin.prepareAdmin("/admin/registration", ["open": .bool(false)])
    #expect(try await admin.request(reg.path, .map(["open": .bool(true)]), intent: reg.challenge).0 == 403)
    try await action(admin, "/admin/registration", ["open": .bool(false)])
    #expect(try await !admin.post("/admin/settings").field("registration").flag)
    try await action(admin, "/admin/registration", ["open": .bool(true)])
    let revision = try await admin.post("/admin/settings").field("maintenance").field("revision").number
    try await action(admin, "/admin/maintenance", ["revision": .uint(revision), "minutes": .uint(5)])
    let original = try await LobbyMaintenance(admin.post("/admin/settings").field("maintenance"))
    try #require(original.active && original.revision == revision + 1)
    let reviewed = AdminTarget.maintenance(revision: original.revision, active: true)
    try await admin.recheckAdmin(reviewed, own: current)
    try await action(admin, "/admin/maintenance", ["revision": .uint(original.revision), "minutes": .uint(10)])
    let updated = try await LobbyMaintenance(admin.post("/admin/settings").field("maintenance"))
    try #require(updated.active && updated.started == original.started && updated.revision == revision + 2)
    let originalEnd = try #require(original.deadline), updatedEnd = try #require(updated.deadline)
    #expect(updatedEnd.timeIntervalSince(originalEnd) >= 300)
    await #expect(throws: ClientFailure(.adminTargetChanged)) { try await admin.recheckAdmin(reviewed, own: current) }
    try await action(admin, "/admin/maintenance", ["revision": .uint(updated.revision), "minutes": .uint(0)])
    print("Maintenance started, extended and ended. Superseded review rejected.")
    events.cancel()
    await #expect(throws: CancellationError.self) { try await events.value }
    #expect(try await admin.request("/me").0 == 200)
}

#if os(iOS)
private func checkFirstActivation(_ pal: LocalDevice, member: APIClient, backup: URL, password: Data,
                                  freshApp: () async throws -> ApplicationSession,
                                  approve: () async throws -> Void) async throws {
    // Model a lost submission reply. Only the original keys and the local
    // application survive. A recovery from the same backup must not replace it.
    let staging = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.stage(pal, site: member.site, context: staging)
    staging.invalidate()
    let pending = try await freshApp()
    let sameAccount = try await Enrollment.recover(member.native, file: RecoveryFile.read(backup), password: password)
    pending.draft = sameAccount
    await #expect(throws: ClientFailure(.activationRequired)) { try await pending.submit() }
    #expect(pending.receipt == nil && pending.replacingFingerprint == nil)
    pending.draft = nil
    await #expect(throws: ClientFailure(.registrationPending)) { try await pending.login() }
    pending.failure = ClientFailure(.registrationPending)
    #expect(pending.bannerFailure == nil)
    #expect(pending.receipt?.id == pal.pendingRequest)
    #expect(pending.receipt?.approved == false)
    let registration = try #require(try DeviceIdentityStore.accountIndex(member.site).account(pal.bundle.account))
    let registrationTarget = try #require(registration.target(site: member.site, pending: true))
    let connection = try #require(pending.api)
    let accounts = try DeviceIdentityStore.accountIndex(member.site)
    let alternate = try #require(accounts.choices.first { $0.id != pal.bundle.account })
    try pending.selectLocalAccount(alternate.id, on: connection)
    #expect(pending.receipt == nil)
    try pending.selectLocalAccount(pal.bundle.account, on: connection)
    #expect(pending.receipt?.state == .pending && pending.receipt?.id == pal.pendingRequest)
    let review = try await pending.reviewRemoval(registrationTarget)
    #expect(review?.registration == .pending)
    try await approve()
    try await pending.discardPending(#require(review))
    #expect(pending.receipt?.approved == true && !pending.signedIn)
    #expect(try DeviceIdentityStore.accountIndex(member.site).account(pal.bundle.account) == registration)
    pending.disconnect()
    let approved = try await freshApp()
    approved.draft = sameAccount
    await #expect(throws: ClientFailure(.activationRequired)) { try await approved.submit() }
    // Activation can also commit before the application sees its response.
    _ = try await member.loginChallenge(pal)
    await #expect(throws: ClientFailure(.activationRequired)) { try await approved.submit() }
    approved.draft = nil
    try await approved.login()
    #expect(approved.signedIn)
    #expect(approved.device?.bundle == pal.bundle)
    #expect(approved.device?.application == nil)
    await approved.logout()
}

private func checkRegistrationRetry(_ newcomer: APIClient, password: Data,
                                    freshApp: () async throws -> ApplicationSession,
                                    reject: (LocalDevice) async throws -> Void) async throws {
    let interruptedRegistration = try await freshApp()
    var unsentRegistration = try await Enrollment.register(newcomer.native, name: "Admin", password: password)
    let refusedBackup = try #require(unsentRegistration.backup)
    try await unsentRegistration.readBack(newcomer.native, file: refusedBackup, password: password)
    interruptedRegistration.draft = unsentRegistration
    await #expect(throws: ClientFailure(.reservedNickname, httpStatus: 400)) { try await interruptedRegistration.submit() }
    try #require(interruptedRegistration.draft?.needsNicknameCorrection == true)
    try interruptedRegistration.draft?.correctNickname("Draft")
    let refused = try #require(interruptedRegistration.draft?.device)
    #expect(refused.pendingRequest == unsentRegistration.device.pendingRequest)
    #expect(interruptedRegistration.draft?.backup == refusedBackup)
    interruptedRegistration.api?.close()
    await #expect(throws: ClientFailure(.networkFailure)) { try await interruptedRegistration.submit() }
    #expect(throws: ClientFailure(.loginIncomplete)) { try interruptedRegistration.draft?.correctNickname("Changed") }
    #expect(interruptedRegistration.draft?.name == "Draft" && interruptedRegistration.receipt == nil)
    interruptedRegistration.disconnect()
    let retryRegistration = try await freshApp()
    await #expect(throws: ClientFailure(.applicationNotReceived)) { try await retryRegistration.login() }
    #expect(retryRegistration.receipt == nil && retryRegistration.draft?.device.bundle == refused.bundle)
    #expect(retryRegistration.draft?.name == "Draft" && retryRegistration.draft?.needsNicknameCorrection == false)
    try await retryRegistration.submit()
    #expect(retryRegistration.receipt?.id == refused.pendingRequest && retryRegistration.draft == nil)
    try await reject(refused)
    await #expect(throws: ClientFailure(.registrationRejected)) { try await newcomer.authenticate(refused) }
    await #expect(throws: ClientFailure(.registrationRejected)) { try await retryRegistration.login() }
    #expect(retryRegistration.receipt?.rejected == true)
    let rejected = try #require(try DeviceIdentityStore.accountIndex(newcomer.site).account(refused.bundle.account))
    let target = try #require(rejected.target(site: newcomer.site, pending: true))
    let review = try await retryRegistration.reviewRemoval(target)
    #expect(review?.registration == .rejected)
    try await retryRegistration.discardPending(#require(review))
    #expect(try DeviceIdentityStore.selected(newcomer.site) == nil)
    #expect(try !DeviceIdentityStore.accountIndex(newcomer.site).choices.contains { $0.id == refused.bundle.account })
    retryRegistration.disconnect()
}

// Exercise the production app, Keychain, signed directory, friend CAS and
// room reports together. No LiveKit connection or audio devices are needed.
@MainActor private final class VerificationMedia: CallMedia {
    var isConnected = false
    var isMicrophoneEnabled = false
    var isAudioReady: Bool { isConnected }
    func connect(api: APIClient, admission: RoomAdmission) async throws { isConnected = true }
    func update(_ group: GroupSession) throws {
        if group.active == nil && group.entries.isEmpty && !isConnected {
            try #require(!group.permitted && group.audience == nil)
        }
    }
    func invalidate() { isConnected = false }
    func stop() async {}
    func suspendAudio() {}
    func resumeAudio() async throws {}
    func revokeMicrophone() { isMicrophoneEnabled = false }
    func suppressMicrophone(until deadline: ContinuousClock.Instant?) {}
    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws {
        isMicrophoneEnabled = enabled && authorized()
    }
    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws {}
    func setVoiceActivation(_ control: VoiceActivationControl) {}
    func retryAudio(for entries: Set<String>) {}
    func setPlayback(_ playback: CallPlayback) {}
}

@MainActor private final class VerificationCue: RoomSoundPlaying {
    var starts = 0
    var isPlaying = false
    var volume: Float = 1
    var hasAudibleSamples: Bool { true }
    let hold: Bool
    init(hold: Bool) { self.hold = hold }
    func playFromStart() -> Bool { starts += 1; isPlaying = hold; return true }
    func stop() { isPlaying = false }
    func setOutputDeviceID(_ id: String?) {}
}

private func checkRoomVerification(_ b: ApplicationSession, _ d: ApplicationSession, label: String, dir: URL) async throws {
    let restored = VerificationCue(hold: false)
    let warning = VerificationCue(hold: false)
    func join(_ app: ApplicationSession, _ folder: String) async throws -> CallController {
        let room = try #require(app.rooms.first { $0.id == "friends" })
        let sounds = RoomPresenceSounds(makePlayer: { sound in
            if app === b && sound == .restored { return restored }
            if app === b && sound == .limited { return warning }
            return VerificationCue(hold: false)
        })
        let call = CallController(media: VerificationMedia(), cache: AttachmentCache(directory: dir.appending(path: folder)),
                                  sounds: sounds, requestMicrophoneAccess: { true })
        try #require(call.entry.screen == .negotiating)
        try await app.join(room, password: "") { call }
        try await until(timeout: .seconds(20)) { call.isConnected && call.isMicrophoneEnabled }
        return call
    }
    func options(_ app: ApplicationSession) throws -> VerificationOptions {
        let call = try #require(app.call)
        return call.verificationOptions(in: app)
    }
    // A roster change delivers the security rows before each endpoint
    // independently obtains its first permit. Wait for both before SAS.
    func admitted(_ first: CallController, _ second: CallController, level: RoomSecurity.Level) async throws {
        try await until {
            first.security.level == level && second.security.level == level &&
                first.isConnected && second.isConnected
        }
        try #require(first.entry.screen == .call && second.entry.screen == .call)
        try #require(first.chat.isReady && second.chat.isReady && first.canVerify && second.canVerify)
    }
    let member = try await join(b, "member-cache")
    defer { member.leave() }
    let solo = try #require(member.chatAudience)
    try #require(member.entry.screen == .call && !member.isMuted && member.canToggleMicrophone)
    let previous = try await join(d, "previous-cache")
    defer { previous.leave() }
    try await admitted(member, previous, level: .limited)
    try #require(b.trust.devices.count == 1 && d.trust.devices.isEmpty)
    // The earlier room pinned the issuing device. Its paired child has
    // a separate pin in this room, so only the absent issuer is removable.
    let current = try #require(try options(d).outgoing.first?.room.peer)
    let absent = try #require(d.cleanupCandidates.first)
    try #require(d.cleanupCandidates.count == 1 && absent.id != current.id && absent.account == current.account)
    try #require(d.previewCleanup([absent, current]) == nil)
    let preview = try #require(d.previewCleanup([absent]))
    try #require(preview.lostRoots.isEmpty && preview.released > 0)
    try await d.forgetSeen(preview)
    try #require(d.cleanupCandidates.isEmpty && d.trust.devices.isEmpty)
    let firstEntry = try #require(previous.localEntry)
    try await b.verifyFriend(#require(try options(b).outgoing.first))
    try await until { !d.activeInvitations.isEmpty }
    let stale = try #require(try options(d).incoming.first)
    try await d.verifyFriend(stale)
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    try requireMatchingCodes(b.pairing?.code, d.pairing?.code)
    let before = b.trust.version
    let interrupted = Task { try await b.confirmPairing(friendLabel: label) }
    defer { interrupted.cancel() }
    try await until { b.pairing?.phase == .confirming }
    try #require(d.pairing?.phase == .comparing && b.trust.version == before && d.trust.devices.isEmpty)
    previous.leave()
    await previous.cleanup?.value
    await #expect(throws: (any Error).self) { try await interrupted.value }
    try await until { member.isConnected && member.security.level == .solo && b.pairing == nil && d.activeInvitations.isEmpty }
    try #require(d.pairing == nil && b.trust.version == before && d.trust.devices.isEmpty)
    b.failure = nil
    d.failure = nil
    let guest = try await join(d, "guest-cache")
    defer { guest.leave() }
    try await admitted(member, guest, level: .limited)
    await #expect(throws: ClientFailure(.groupStateChanged)) { try await d.verifyFriend(stale) }
    let original = try #require(member.chatAudience)
    let currentEntry = try #require(guest.localEntry)
    try #require(currentEntry != firstEntry && original != solo && guest.chatAudience == original)
    let fromB = try #require(try options(b).outgoing.first)
    let fromD = try #require(try options(d).outgoing.first)
    try await b.verifyFriend(fromB)
    let unanswered = try #require(b.pairing)
    b.pairingCollapsed = true
    try #require(!b.showingPairing && b.pairing === unanswered && member.canToggleMicrophone && member.chat.isReady)
    b.pairingCollapsed = false
    try #require(b.showingPairing && unanswered.phase == .waiting)
    await #expect(throws: CancellationError.self) { try await b.verifyFriend(fromB) }
    try await until { d.activeInvitations.first?.invitationID == unanswered.id }
    try await d.verifyFriend(#require(try options(d).incoming.first), decline: true)
    try await until { b.pairing == nil && d.activeInvitations.isEmpty }
    try #require(guest.security.level == .limited && member.isConnected)
    b.failure = nil

    try await d.verifyFriend(fromD)
    try await until { !b.activeInvitations.isEmpty }
    let withdrawn = try #require(b.activeInvitations.first)
    d.stopPairing()
    try await until { b.activeInvitations.isEmpty }
    try await d.verifyFriend(fromD)
    try await until { !b.activeInvitations.isEmpty }
    await #expect(throws: ClientFailure(.verificationEnded)) { try await b.verifyFriend(withdrawn) }
    try await b.verifyFriend(#require(try options(b).incoming.first))
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    b.stopPairing()
    try await until { d.pairing == nil && b.activeInvitations.isEmpty }
    try #require(guest.security.level == .limited && d.trust.devices.isEmpty)
    d.failure = nil

    // Revoking trust is local. A one-sided successful save must not restore
    // this device, even when the old private label is still in the synced book.
    try await b.forget(fromB.room.peer)
    try #require(b.trust.devices.isEmpty && b.trust.version == before && b.cleanupCandidates.isEmpty)
    async let first: Void = b.verifyFriend(fromB)
    async let second: Void = d.verifyFriend(fromD)
    _ = try await (first, second)
    let owner = b.pairing == nil ? d : b
    let recipient = owner === b ? d : b
    let existing = try #require(recipient.busyInvitation?.continuation)
    try #require(owner.pairing?.id == existing.invitationID && recipient.pairing == nil)
    try await recipient.verifyFriend(existing)
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    let comparison = try #require(b.pairing)
    try requireMatchingCodes(comparison.code, d.pairing?.code)
    let confirm = Task { try await d.confirmPairing(friendLabel: "Other device") }
    defer { confirm.cancel() }
    try await until { d.pairing?.phase == .confirming }
    guard case .trusted = try await comparison.confirm() else { throw MLSError.rejected }
    b.stopPairing()
    try await confirm.value
    try await until { guest.security.mine.first?.status == .waiting && member.security.mine.first?.status == .checkDevice }
    try #require(b.trust.version == before && b.trust.devices.isEmpty && d.trust.devices.count == 1)
    try #require(member.isConnected && member.chatAudience == original && guest.isConnected)
    b.failure = nil

    func verifyBoth() async throws {
        try await b.verifyFriend(fromB)
        try await until { !d.activeInvitations.isEmpty }
        try await d.verifyFriend(#require(try options(d).incoming.first))
        try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
        try #require(b.pairing?.id != comparison.id)
        try requireMatchingCodes(b.pairing?.code, d.pairing?.code)
        async let left: Void = b.confirmPairing(friendLabel: label)
        async let right: Void = d.confirmPairing(friendLabel: "Other device")
        _ = try await (left, right)
        try await until { member.security.level == .verified && guest.security.level == .verified }
    }
    guest.setChatDraft("joined", entryID: currentEntry.hexString)
    try #require(guest.sendChat(to: guest.chatAudience))
    try await until { member.chat.messages.last?.text == "joined" }
    let message = try #require(member.chat.messages.last)
    guard case .guest = message.identity else { throw MLSError.rejected }
    try await verifyBoth()
    try await until { restored.starts == 1 }
    try #require(b.trust.devices.first?.device == fromB.room.peer && d.trust.devices.count == 1)
    try #require(member.currentAuthor(of: message) != nil && member.chat.messages.last == message)
    try #require(member.chatAudience == original && member.chatAudience == guest.chatAudience)
    try await b.forget(fromB.room.peer)
    try await until { member.security.level == .limited && guest.security.level == .limited && warning.starts == 1 }
    try await verifyBoth()
    guest.leave()
    await guest.cleanup?.value
    try await until { member.isConnected && member.chatAudience == solo }
    let familiar = try await join(d, "familiar-cache")
    defer { familiar.leave() }
    try await admitted(member, familiar, level: .verified)
    try #require(familiar.chat.admission?.entry != currentEntry && familiar.chat.messages.isEmpty)
    try #require(member.currentAuthor(of: message) == nil && member.chat.messages.last == message)
    try #require(member.chatAudience != original && member.chatAudience == familiar.chatAudience)
    familiar.leave()
    await familiar.cleanup?.value
    try await until { member.isConnected && member.chatAudience == solo }
    try await checkRoomSwitch(b, from: member, dir: dir)
    print("Swift ⇄ Go: in-room verification, crossed invitations, decline, cancellation, local removal and re-verification passed")
    print("Swift ⇄ Go: security cues, default mic, immutable chat byline and familiar readmission passed")
}

private func checkRoomSwitch(_ app: ApplicationSession, from old: CallController, dir: URL) async throws {
    let api = try #require(app.api)
    let source = try #require(old.chat.admission)
    let name = "Switch destination"
    try await api.confirmAdmin(api.prepareAdmin("/admin/room/create", ["name": .text(name)]))
    try await until { app.rooms.contains { $0.name == name } }
    let preview = try #require(app.rooms.first { $0.name == name })
    old.setChatDraft("keep until confirmed", entryID: source.entryID)
    try await app.preflightSwitch(.init(source: source, target: preview, password: ""))

    // A change between the preview and confirmation must leave the old call intact.
    let password = "switch test"
    try await api.confirmAdmin(api.prepareAdmin("/admin/room/password", ["room": .text(preview.id), "password": .text(password)]))
    try await until { app.rooms.contains { $0.id == preview.id && $0.passwordRequired } }
    func makeCall() -> CallController {
        #expect(app.call == nil && !old.hasSession)
        return CallController(media: VerificationMedia(), cache: AttachmentCache(directory: dir.appending(path: "switch-cache")),
                              sounds: RoomPresenceSounds(makePlayer: { _ in VerificationCue(hold: false) }), requestMicrophoneAccess: { true })
    }
    await #expect(throws: ClientFailure(.groupStateChanged)) {
        try await app.join(preview, password: "", replacing: source, makeController: makeCall)
    }
    try #require(app.call === old && old.isConnected && old.chat.draft == "keep until confirmed")

    let target = try #require(app.rooms.first { $0.id == preview.id })
    try await app.preflightSwitch(.init(source: source, target: target, password: password))
    try await app.join(target, password: password, replacing: source, makeController: makeCall)
    let next = try #require(app.call)
    defer { next.leave() }
    try await until { next.isConnected && next.isMicrophoneEnabled }
    try #require(next.chat.admission?.roomID == target.id && next.chat.draft.isEmpty && !next.isMuted)
    next.leave()
    await next.cleanup?.value
    try await api.confirmAdmin(api.prepareAdmin("/admin/room/delete", ["room": .text(target.id)]))
    print("Swift ⇄ Go: changed destination preserved the old call, confirmed switch started the microphone after admission")
}

private func pauseSensor(_ dir: URL) async throws {
    let acknowledged = dir.appending(path: "sensor-paused")
    try? FileManager.default.removeItem(at: acknowledged)
    try Data().write(to: dir.appending(path: "pause-sensor"))
    try await until { FileManager.default.fileExists(atPath: acknowledged.path) }
}

private func resumeSensor(_ dir: URL) throws {
    try FileManager.default.removeItem(at: dir.appending(path: "pause-sensor"))
}

private func checkSilentRecovery(site: ServerConnection, dir: URL, device: LocalDevice,
                                 trusted: FriendDevice, revokedID: Data) async throws {
    let auth = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.save(device, site: site, context: auth)
    auth.invalidate()
    let time = FixtureTime()
    let app = ApplicationSession(networkClock: time.makeClock())
    app.invite = try String(contentsOf: dir.appending(path: "invite"), encoding: .utf8)
    try await app.connect()
    let beforeLogin = try #require(app.api)
    beforeLogin.close(URLError(.networkConnectionLost))
    time.offset = -10
    await #expect(throws: ClientFailure(.networkTimeRequired)) { try await app.login() }
    #expect(!app.signedIn && app.api === beforeLogin)
    time.offset = 0
    try await app.login()
    #expect(app.api !== beforeLogin && app.api?.site == site)
    try #require(app.signedIn && app.isAdmin && app.trust.devices == [trusted])
    let active = try #require(app.api)
    app.enteredBackground()
    #expect(app.checkingOnWake)
    app.checkOnWake()
    try await until { !app.checkingOnWake }
    try #require(app.api === active && app.signedIn)
    // A suspended WebSocket can fail with POSIX ENOTCONN. Recovery must
    // use a fresh challenge without unlocking the Keychain a second time.
    try await pauseSensor(dir)
    app.becameInactive()
    active.close(POSIXError(.ENOTCONN))
    try await until { app.reconnecting }
    #expect(app.device == nil && !app.isAdmin && app.rooms.isEmpty)
    app.checkOnWake()
    app.becameInactive()
    #expect(app.reconnecting && !app.signedIn)
    app.checkOnWake()
    try await until { app.signedIn && !app.reconnecting }
    try #require(app.api !== active && app.failure == nil && app.isAdmin && app.trust.devices == [trusted])
    try resumeSensor(dir)
    print("iOS resumed a dropped background tunnel without another local unlock")
    try await until { app.revoked.contains(revokedID) }
    try await app.rename(trusted, to: "Former phone")
    #expect(app.trust.devices.first?.label == "Former phone" && app.revoked.contains(revokedID))
    await #expect(throws: ClientFailure(.trustChanged)) { try await app.rename(trusted, to: "Stale label") }
    try await app.forget(trusted.device)
    let editedAPI = try #require(app.api)
    let own = try TrustedDevice(device.bundle, editedAPI.native.verify(device.bundle))
    let saved = try await TrustBook.open(editedAPI.post("/sync/get"), site: site, own: own, key: device.syncKey,
                                         previous: app.book.record)
    #expect(saved.records[trusted.id]?.label == "Former phone" && app.trust.devices.isEmpty)
    #expect(try DeviceIdentityStore.removals(site, own: own)[trusted.id] == trusted.device.fingerprint)
    await app.logout()
    #expect(!app.signedIn && app.device == nil && app.api == nil)
}

private func checkBiometricRecovery(site: ServerConnection, dir: URL, device: LocalDevice, parent: LocalDevice,
                                    freshApp: @MainActor () async throws -> ApplicationSession) async throws {
    // Removing the server's in-memory login record exercises the same branch
    // as a gateway restart, without interrupting other fixture connections.
    func expireBackgroundLogin(_ session: ApplicationSession) async throws {
        session.enteredBackground()
        session.api?.close(URLError(.networkConnectionLost))
        try await until { session.reconnecting }
        let retiring = try await freshApp()
        let api = try #require(retiring.api)
        defer { retiring.disconnect() }
        _ = try await api.authenticate(device)
        try await api.post("/logout")
    }
    let renewing = try await freshApp()
    try await renewing.login()
    let originalMarker = try #require(renewing.api?.loginContinuity)
    try await expireBackgroundLogin(renewing)
    try await pauseSensor(dir)
    renewing.checkOnWake()
    try await until { renewing.unlockingForRecovery }
    renewing.becameInactive() // The system prompt itself temporarily takes focus.
    renewing.checkOnWake()
    #expect(renewing.reconnecting && !renewing.signedIn && renewing.device == nil && !renewing.isAdmin)
    try resumeSensor(dir)
    try await until(timeout: .seconds(15)) { !renewing.reconnecting }
    try #require(renewing.signedIn && renewing.isAdmin && renewing.device?.bundle == device.bundle)
    #expect(renewing.failure == nil && !renewing.needsManualSignIn && renewing.call == nil)
    let renewedMarker = try #require(renewing.api?.loginContinuity)
    #expect(renewedMarker != originalMarker)

    try await expireBackgroundLogin(renewing)
    try await pauseSensor(dir)
    renewing.checkOnWake()
    try await until { renewing.unlockingForRecovery }
    renewing.enteredBackground() // A real background transition cancels the pending prompt.
    renewing.checkOnWake()
    try resumeSensor(dir)
    #expect(renewing.needsManualSignIn && !renewing.reconnecting && !renewing.signedIn)
    #expect(renewing.device == nil && renewing.api == nil && renewing.failure == ClientFailure(.localUnlockFailed))
    print("iOS required a new biometric unlock for a forgotten login and cancelled it on backgrounding")

    // Even another valid device for the same account requires a manual choice.
    let changed = try await freshApp()
    try await changed.login()
    try await expireBackgroundLogin(changed)
    var other = parent
    other.application = nil
    let replaceAuth = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.save(other, site: site, context: replaceAuth)
    replaceAuth.invalidate()
    changed.checkOnWake()
    try await until(timeout: .seconds(15)) { !changed.reconnecting }
    #expect(!changed.signedIn && changed.device == nil && changed.needsManualSignIn)
    #expect(changed.failure == ClientFailure(.identityChanged))
    let manual = try #require(changed.api)
    #expect(try await manual.request("/me").0 == 403)
    let restoreAuth = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.save(device, site: site, context: restoreAuth)
    restoreAuth.invalidate()
    try await changed.login()
    #expect(changed.signedIn && !changed.needsManualSignIn)
    await changed.logout()
    let choice = try #require(try DeviceIdentityStore.lastSignIn(for: site))
    let auth = try await DeviceIdentityStore.authorize()
    let removed = try DeviceIdentityStore.loginMarker(choice, site: site, context: auth) == nil
    auth.invalidate()
    try #require(removed && !choice.enabled)
    print("iOS rejected a different local device, then cleared the protected marker on explicit logout")
}

private func pairDevice(_ candidateApp: ApplicationSession, admin: APIClient, old: LocalDevice,
                        dir: URL, site: ServerConnection) async throws -> (LocalDevice, APIClient) {
    // Exercise the same path as an idle tunnel closing on the login screen.
    let idle = try #require(candidateApp.api)
    idle.close(URLError(.networkConnectionLost))
    func comparePair() async throws -> (DevicePairingSession, DevicePairingSession) {
        try await candidateApp.requestDevicePairing()
        let child = try #require(candidateApp.pairing)
        let qr = try DevicePairingImages.request(fromImage: child.pairingPNG())
        let issuer = try await DevicePairingSession.scanDevice(admin, own: old, code: qr)
        try await issuer.exchange()
        try await until { child.phase == .comparing }
        try requireMatchingCodes(child.code, issuer.code)
        return (child, issuer)
    }

    let before = try await admin.post("/devices")
    let (cancelled, waitingIssuer) = try await comparePair()
    let candidateAPI = try #require(candidateApp.api)
    #expect(candidateAPI !== idle && candidateAPI.site == site)
    let deniedID = try #require(cancelled.candidateID)
    let waiting = Task { try await waitingIssuer.confirm() }
    let pause = dir.appending(path: "pause-sensor")
    try Data().write(to: pause)
    defer { try? FileManager.default.removeItem(at: pause) }
    try await until { FileManager.default.fileExists(atPath: dir.appending(path: "sensor-paused").path) }
    let context = LAContext()
    let confirming = Task { try await candidateApp.confirmPairing(candidateContext: context) }
    // Cancel Security.framework's outstanding user-presence evaluation while
    // the simulated sensor is paused. The candidate never gets a success match.
    try await Task.sleep(for: .milliseconds(300))
    context.invalidate()
    await #expect(throws: ClientFailure(.localUnlockFailed)) { try await confirming.value }
    try FileManager.default.removeItem(at: pause)
    await #expect(throws: (any Error).self) { try await waiting.value }
    #expect(cancelled.phase == .cancelled && waitingIssuer.phase == .cancelled)
    #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
    #expect(try await admin.post("/devices") == before)
    #expect(try await candidateAPI.request("/login/challenge", .map(["account": .bytes(old.bundle.account), "device": .bytes(deniedID)])).0 == 403)
    print("New-device unlock cancelled: enrollment unchanged, candidate KEM challenge denied")

    // A valid protected ticket with an unknown claim exercises the same
    // NOT_FOUND path as expiry. Discarding it must preserve the active device.
    let unknown = try PairingAttempt(account: old.bundle.account, device: MLSClient.randomID())
    let ticketAuth = try await DeviceIdentityStore.authorize()
    let dated = try PairingPickup(site: site, core: admin.native, issuer: old.bundle, id: unknown.device,
                                  keys: admin.native.newDevice(), claim: MLSClient.randomID(),
                                  proof: admin.native.verify(old.bundle).fingerprint + MLSClient.randomID(),
                                  replacing: DeviceIdentityStore.pairingSlots(unknown, site: site, context: ticketAuth))
    try DeviceIdentityStore.rememberAttempt(unknown, site: site)
    try DeviceIdentityStore.hold(dated, site: site, context: ticketAuth)
    ticketAuth.invalidate()
    candidateApp.disconnect()
    try await candidateApp.connect()
    #expect(candidateApp.pairingAttempt == dated.attempt)
    await #expect(throws: ClientFailure(.pickupExpired, httpStatus: 404)) {
        try await candidateApp.reviewPairing(dated.attempt, action: .collect)
    }
    await #expect(throws: ClientFailure(.identityChanged)) {
        try await candidateApp.reviewPairing(unknown, action: .discard)
    }
    try await candidateApp.reviewPairing(dated.attempt, action: .discard)
    #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
    #expect(try await admin.post("/devices") == before)

    let (approvedChild, issuer) = try await comparePair()
    // Both codes are visible but the new device has no open HTTP/2 stream.
    // Cross the former one-minute idle limit on the original pairing tunnel.
    try await Task.sleep(for: .seconds(65))
    let toInterrupt = try #require(candidateApp.api)
    // Pairing is dismissed only after the claim is in the protected item.
    // Drop the tunnel at that boundary without substituting an API response.
    withObservationTracking {
        _ = candidateApp.pairing
    } onChange: {
        MainActor.assumeIsolated { toInterrupt.close(URLError(.networkConnectionLost)) }
    }
    async let onOld = issuer.confirm()
    await #expect(throws: ClientFailure(.networkFailure)) { try await candidateApp.confirmPairing() }
    guard case .issued = try await onOld else { throw MLSError.rejected }
    let waitingTicket = try #require(try DeviceIdentityStore.pairingAttempt(site))
    try #require(waitingTicket.awaitingPickup && waitingTicket.device == approvedChild.candidateID)
    candidateApp.disconnect()
    try await candidateApp.connect()
    let resumedAPI = try #require(candidateApp.api)
    #expect(try DeviceIdentityStore.lastSignIn(for: site) == nil)
    #expect(candidateApp.pairingAttempt == waitingTicket && !candidateApp.signedIn)
    await #expect(throws: ClientFailure(.pickupPending)) { try await candidateApp.requestDevicePairing() }

    let intervening = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.stage(old, site: site, context: intervening)
    intervening.invalidate()
    await #expect(throws: ClientFailure(.identityChanged)) {
        try await candidateApp.reviewPairing(waitingTicket, action: .collect)
    }
    let restore = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.finishPending(site, device: old, context: restore)
    restore.invalidate()
    try await candidateApp.reviewPairing(waitingTicket, action: .collect)
    let attempt = try #require(try DeviceIdentityStore.pairingAttempt(site))
    #expect(attempt == waitingTicket.reminder)
    await #expect(throws: ClientFailure(.identityChanged)) {
        try await candidateApp.reviewPairing(waitingTicket, action: .discard)
    }
    print("iOS certificate pickup: 404/discard, tunnel loss, changed pending identity and resumed collection passed")
    #expect(attempt.device == approvedChild.candidateID && candidateApp.pairingSaved == true)
    let stagedAuth = try await DeviceIdentityStore.authorize()
    let staged = try #require(try DeviceIdentityStore.pending(resumedAPI.site, account: attempt.account, context: stagedAuth))
    #expect(try DeviceIdentityStore.load(resumedAPI.site, account: attempt.account, context: stagedAuth).bundle == old.bundle)
    stagedAuth.invalidate()
    let fingerprintToCheck = try resumedAPI.native.verify(staged.bundle).fingerprint
    #expect(try DeviceIdentityStore.issuedFingerprints(site, account: attempt.account).contains(fingerprintToCheck))
    let row = try #require(try DeviceIdentityStore.accountIndex(site).account(attempt.account))
    let selected = try #require(row.target(site: site, pending: true))
    try #require(selected.replacing != nil && selected.identity.pin.fingerprint == fingerprintToCheck)
    await #expect(throws: ClientFailure(.deviceIdentityRequired)) { try await candidateApp.login() }
    try await candidateApp.login(selected, paired: attempt)
    #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
    let device = try #require(candidateApp.device)
    #expect(candidateApp.isAdmin && candidateApp.signedIn)
    #expect(try resumedAPI.native.verify(device.bundle).id == approvedChild.candidateID)
    #expect(try await resumedAPI.post("/devices").items.count == before.items.count + 1)
    // Use this signed-in tunnel for the remainder of the integration.
    return (device, resumedAPI)
}
#endif
}
