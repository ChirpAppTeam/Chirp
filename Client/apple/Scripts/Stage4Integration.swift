import ChirpMLS
import CryptoKit
import Foundation
import LocalAuthentication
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
    func decide(_ api: APIClient, _ local: LocalDevice, _ approve: Bool) async throws {
        let body: [String: CBOR] = ["request": .text(try #require(local.pendingRequest)),
                                   "fingerprint": .text(try api.native.verify(local.bundle).fingerprint.hexString)]
        let i = try await api.prepareAdmin(approve ? "/admin/approve" : "/admin/reject", body)
        try await api.confirmAdmin(i)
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
    #expect(try DeviceIdentityStore.accountIndex(site).choices == [.init(id: old.bundle.account, hasPendingIdentity: true)])
    try await applicant.login()
    try #require(applicant.signedIn && applicant.isAdmin && applicant.device?.bundle == old.bundle)
    #expect(applicant.device?.application == nil)
    #expect(try DeviceIdentityStore.accountIndex(site).choices == [.init(id: old.bundle.account, hasPendingIdentity: false)])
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
    print("Swift ⇄ Go: member approval and KEM login")
    let (pal, backup) = try await register(member, "Member")
    #if os(iOS)
    try await checkFirstActivation(pal, member: member, backup: backup, password: password, freshApp: freshApp) {
        try await decide(admin, pal, true)
    }
    #else
    try await decide(admin, pal, true)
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
        try await decide(admin, $0, false)
    }
    #else
    let (refused, _) = try await register(newcomer, "Declined")
    try await decide(admin, refused, false)
    await #expect(throws: ClientFailure(.registrationRejected)) { try await newcomer.authenticate(refused) }
    #endif
    #expect(try await admin.post("/profiles").items.map(MemberChoice.init).count == 2)

    try await checkProfile(member, account: pal.bundle.account, reader: admin, readerAccount: old.bundle.account)
    try await checkLobby(admin, member: member)

    func send(_ a: APIClient, _ session: Data, _ v: Data, _ kind: String = "flight") async throws {
        try await a.post("/sas/send", ["id": .bytes(session), "kind": .text(kind), "wire": .bytes(v)])
    }
    func next(_ a: APIClient, _ session: Data, _ kind: String = "flight") async throws -> Data {
        let m = try await a.post("/sas/next", ["id": .bytes(session)])
        try #require(try m.field("kind").string == kind)
        return try m.field("wire").blob
    }
    print("Swift ⇄ Go: certified friend verification")
    let oldCert = try admin.native.verify(old.bundle), palCert = try member.native.verify(pal.bundle)
    #if os(iOS)
    let pin = try FriendCode(pal, core: member.native)
    let left = try await DevicePairingSession.verifyFriend(admin, own: old, request: .init(account: pin.account, pin: pin))
    let incoming = try await LobbySnapshot(member.post("/state")).invitations
    let offer = try #require(incoming.first)
    let right = try await DevicePairingSession.verifyFriend(member, own: pal, request: .init(account: offer.account, pin: offer.sender, invitationID: offer.id))
    async let le: Void = left.exchange(), re: Void = right.exchange()
    _ = try await (le, re)
    try requireMatchingCodes(left.code, right.code)
    async let lc = left.confirm(), rc = right.confirm()
    guard case .trusted(let trustedPal) = try await lc, case .trusted(let trustedAdmin) = try await rc else { throw MLSError.invalid }
    #expect(trustedPal.fingerprint == palCert.fingerprint && trustedAdmin.fingerprint == oldCert.fingerprint)
    let good = try await admin.requireCurrent(account: pal.bundle.account, device: palCert.id, root: pal.bundle.root, fingerprint: palCert.fingerprint)
    #else
    let a = try MLSClient(sid: site.sid, origin: site.origin), b = try MLSClient(sid: site.sid, origin: site.origin)
    let id = try await admin.post("/sas/open", ["target": .bytes(pal.bundle.account)]).blob
    await #expect(throws: ClientFailure(.verificationPeerBusy, httpStatus: 409)) {
        try await DevicePairingSession.verifyFriend(member, own: pal, request: .init(account: old.bundle.account))
    }
    let incoming = try await LobbySnapshot(member.post("/state")).invitations
    try #require(incoming.first?.account == old.bundle.account && incoming.first?.id == id)
    let presented = try await DeviceBundle(CBOR.decode(member.post("/sas/join", ["id": .bytes(id)]).blob))
    let peer = try await DeviceBundle(CBOR.decode(next(admin, id, "peer")))
    #expect(presented == old.bundle && peer == pal.bundle)
    let good = try await admin.verifiedStatus(account: peer.account, device: palCert.id, root: peer.root, minimum: 0)
    #expect(!good.banned && !good.revoked && good.bundle == peer)
    let other = try await member.verifiedStatus(account: presented.account, device: oldCert.id, root: presented.root, minimum: 0)
    #expect(!other.banned && !other.revoked && other.bundle == presented)
    try await send(admin, id, a.startSAS(own: old.bundle, peer: peer, keys: old.keys))
    try await send(member, id, b.replySAS(own: pal.bundle, peer: presented, keys: pal.keys, first: next(member, id)))
    try await send(admin, id, a.receiveSAS(next(admin, id)))
    try await send(member, id, b.receiveSAS(next(member, id)))
    try #require(try await a.receiveSAS(next(admin, id)).isEmpty)
    let code = try a.sasCode()
    try requireMatchingCodes(b.sasCode(), code)
    try await send(admin, id, a.confirmSAS(code), "tag")
    try await send(member, id, b.confirmSAS(code), "tag")
    #expect(try await a.finishSAS(next(admin, id, "tag")) == palCert.fingerprint)
    #expect(try await b.finishSAS(next(member, id, "tag")) == oldCert.fingerprint)

    #endif
    try await checkRoomAudio(admin, old, member, pal, directory: dir)
    print("Swift ⇄ Go: encrypted friend sync")
    let trusted = try TrustedDevice(pal.bundle, palCert).named("Friend phone")
    #if os(iOS)
    let base = try DeviceIdentityStore.acceptFriends(await admin.post("/sync/get"), site: site, local: old)
    let reply = try await admin.putFriend(.verify(trusted), local: old, base: base)
    let updated = try DeviceIdentityStore.acceptFriends(reply, site: site, local: old)
    #expect(updated.version == 1 && updated.devices == [trusted])
    #else
    let initial = try await FriendList.open(admin.post("/sync/get"), for: old, floor: 0)
    #expect(initial.version == 0 && initial.devices.isEmpty)
    let enc = try FriendList(version: initial.version, devices: [trusted]).seal(for: old)
    let put: [String: CBOR] = ["version": .uint(0), "sealed": .bytes(enc)]
    let ack = try await admin.post("/sync/put", put)
    #expect(try FriendList.open(ack, for: old, floor: 0).devices == [trusted])
    #expect(try await admin.request("/sync/put", .map(put)).0 == 409)

    #endif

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
    try await checkLiveFriendVerification(candidateApp, sender: member, peer: pal, label: trusted.label)
    #else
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
    guard case .child(let device) = try await finish.value else { throw MLSError.rejected }
    #expect(try await newcomer.authenticate(device).admin)
    let childAPI = newcomer
    #endif
    #expect(device.syncKey == old.syncKey && device.bundle.chain.count == old.bundle.chain.count + 1)
    #expect(try await admin.request("/me").0 == 403)
    #expect(try await FriendList.open(childAPI.post("/sync/get"), for: device, floor: 1).devices == [trusted])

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
    try await checkWaitingVerification(candidateApp, visitor, label: trusted.label, dir: dir)
    await visitor.logout()
    let submitting = try await freshApp()
    submitting.draft = restored
    submitting.api?.close() // Force delivery failure after submit has staged the keys.
    await #expect(throws: ClientFailure(.networkFailure)) { try await submitting.submit() }
    submitting.disconnect()
    func coldLogin(_ expected: LocalDevice) async throws {
        let fresh = try await freshApp()
        defer { fresh.disconnect() }
        try await fresh.login()
        let api = try #require(fresh.api)
        #expect(fresh.signedIn && fresh.device?.bundle == expected.bundle)
        #expect(try await api.post("/me").field("device").blob == api.native.verify(expected.bundle).id)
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
    try await decide(childAPI, recovered, true)
    #if os(iOS)
    try await coldLogin(recovered)
    let readAuth = try await DeviceIdentityStore.authorize()
    #expect(try DeviceIdentityStore.load(replacement.site, account: recovered.bundle.account, context: readAuth).bundle == recovered.bundle)
    #expect(try DeviceIdentityStore.pending(replacement.site, account: recovered.bundle.account, context: readAuth) == nil)
    readAuth.invalidate()
    print("Approved recovery after interrupted submission: fresh login promoted candidate")
    #endif
    #expect(try await replacement.authenticate(recovered).name == "Member")
    let statement = try replacement.native.revoke(signer: recovered.bundle, keys: recovered.keys, target: pal.bundle)
    try await replacement.post("/revoke", ["device": .bytes(palCert.id), "statement": .bytes(statement)])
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
        let sealed = try FriendList(version: 0, devices: peers).seal(for: device)
        let list = try FriendList.open(.map(["version": .uint(1), "sealed": .bytes(sealed)]), for: device, floor: 1)
        var queries = [Data]()
        let own = try TrustedDevice(device.bundle, childAPI.native.verify(device.bundle))
        let result = try await AuthorizationRefresh.read(own: own, core: childAPI.native) {
            queries.append(Data("/status/targets".utf8))
            return try await childAPI.post("/status/targets")
        } status: { account, id, root in
            queries.append(account + id)
            return try await childAPI.verifiedStatus(account: account, device: id, root: root, minimum: 0)
        }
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
    await #expect(throws: ClientFailure(.identityBlacklisted)) { try await denied.login() }
    #expect(!denied.signedIn && denied.device == nil)
    denied.disconnect()
    try await decide(childAPI, withReceipt, true)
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

    // Leave a pre-submission Keychain record for the next real app launch.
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

private func checkRoomAudio(_ a: APIClient, _ local: LocalDevice, _ b: APIClient, _ peer: LocalDevice, directory: URL) async throws {
    func trust(_ api: APIClient, _ own: LocalDevice, _ friend: LocalDevice?) async throws -> RoomTrust {
        let start = ContinuousClock.now
        let me = try TrustedDevice(own.bundle, api.native.verify(own.bundle))
        let status = try await AuthorizationRefresh.read(own: me, core: api.native, targets: {
            try await api.post("/status/targets")
        }, status: { account, device, root in
            try await api.verifiedStatus(account: account, device: device, root: root, minimum: 0)
        })
        let saved = try friend.map { try TrustedDevice($0.bundle, api.native.verify($0.bundle)).named("Verified friend") }
        return RoomTrust(status, friends: FriendList(version: 0, devices: saved.map { [$0] } ?? []),
                         expires: start + .seconds(60))
    }
    func join(_ api: APIClient, _ own: LocalDevice, _ friend: LocalDevice?) async throws -> GroupSession {
        let current = try await trust(api, own, friend)
        let entry = try await api.reserve(room: "friends", password: "")
        return try GroupSession(api: api, admission: entry, local: own, trust: current)
    }
    let active = RoomAudioStatus(microphone: true, listening: true)
    let paused = RoomAudioStatus(microphone: false, listening: false)
    let left = try await join(a, local, peer)
    defer { left.stop() }
    left.localAudio = { active }
    left.start()
    try await until { left.permitted && left.activeMembers.count == 1 }

    let right = try await join(b, peer, nil)
    defer { right.stop() }
    right.localAudio = { paused }
    // A can report before D subscribes. D's first view must include A's answer.
    try await until { left.requests.first?.pairs.first?.memberResult == .trusted }
    var sawFirst = false
    right.changed = {
        if !sawFirst {
            try #require(right.requests.first?.pairs.first?.memberResult == .trusted)
            sawFirst = true
        }
    }
    defer { right.changed = {} }
    right.start()
    try await until { right.awaitingVerification && left.verificationPeers.count == 1 }
    try #require(sawFirst && left.permitted && !left.awaitingVerification && right.verificationPeers.count == 1)
    try #require(left.requests.first?.id == right.admission.entry && left.requests.first?.pairs.first?.waitingResult == .missing)
    try #require(!right.permitted && right.active == nil && right.media == nil && right.audience == nil)
    try #require(right.members.allSatisfy { $0.alias == nil })
    #expect(throws: MLSError.self) { try right.core.sealText("not admitted") }
    let round = try #require(left.active)
    let session = try #require(left.audience?.session)
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        try await b.permit(right.admission, session: session, round: round, boxes: .array([]))
    }
    // Run this even when normal addition is available. The same reservation
    // must survive both scheduled switches and independent trust refreshes.
    for number in 2...3 {
        let old = try #require(left.active)
        var lostBeforeRotation = false
        var grants = 0
        var previous = left.lease
        left.changed = {
            guard left.active == old else { return }
            if !left.permitted { lostBeforeRotation = true }
            if left.lease != previous { grants += 1; previous = left.lease }
        }
        defer { left.changed = {} }
        let deadline = ContinuousClock.now + .seconds(80)
        while left.active == old && ContinuousClock.now < deadline {
            left.updateTrust(try await trust(a, local, peer))
            right.updateTrust(try await trust(b, peer, nil))
            let refresh = min(deadline, ContinuousClock.now + .seconds(20))
            while left.active == old && ContinuousClock.now < refresh {
                try #require(left.permitted && !right.permitted && right.awaitingVerification)
                try await Task.sleep(for: .milliseconds(200))
            }
        }
        try await until { left.permitted && left.active != old }
        guard case let .current(info, _) = left.rotationStatus else { throw MLSError.rejected }
        try #require(info.reason == .scheduled && info.number == number && info.members == 1)
        try #require(!lostBeforeRotation && grants > 0 && left.verificationPeers.count == 1)
        try #require(left.requests.map(\.id) == [right.admission.entry] && right.awaitingVerification)
        try #require(right.active == nil && right.media == nil && right.audience == nil)
        print("Waiting across scheduled rotation", number, "observed lease changes", grants)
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
    left.updateTrust(try await trust(a, local, peer))
    right.updateTrust(try await trust(b, peer, nil))
    right.updateTrust(try await trust(b, peer, local))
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
    try #require(try await right.withdraw().value == .admission)
    try await until { left.permitted && left.entries == [left.admission.entry] }
    let rotated = try #require(left.active)

    // Withdraw trust on the first selection, before this member can accept.
    let missing = try await trust(a, local, nil)
    let selected = try await join(b, peer, local)
    defer { selected.stop() }
    var interrupted = false
    left.changed = {
        if !interrupted && left.requests.first?.status == .preparing {
            interrupted = true
            left.updateTrust(missing)
        }
    }
    selected.start()
    try await until { interrupted && selected.awaitingVerification && left.verificationPeers.count == 1 }
    left.changed = {}
    try #require(left.permitted && left.active == rotated && selected.active == nil)
    try #require(try await selected.withdraw().value == .reservation)
    try await until { left.requests.isEmpty }
    try #require(try await b.leaveRoom(selected.admission) == .absent)
    for kick in [false, true] {
        let visitor = try await join(b, peer, nil)
        defer { visitor.stop() }
        visitor.start()
        try await until { visitor.awaitingVerification && left.requests.first?.id == visitor.admission.entry }
        try #require(try await b.leaveRoom(selected.admission) == .absent)
        if kick {
            try await a.confirmAdmin(a.prepareAdmin("/admin/room/kick", visitor.admission.fields))
            try await until { visitor.stopped }
        } else {
            visitor.stop()
        }
        try await until { left.requests.isEmpty }
        try #require(left.permitted && left.active == rotated)
    }
    let again = try await join(b, peer, nil)
    defer { again.stop() }
    again.start()
    try await until { left.requests.first?.id == again.admission.entry && again.awaitingVerification }
    let old = try await GroupSnapshot(b.group(again.admission, "state"))
    try #require(try await left.withdraw().value == .admission)
    try await until { again.permitted && again.activeMembers.count == 1 }
    let fresh = try await GroupSnapshot(b.group(again.admission, "state"))
    #expect(old.session != fresh.session && fresh.active == again.active && fresh.active != rotated)
    try #require(try await again.withdraw().value == .admission)
    print("Swift ⇄ Go selection, loss of trust, withdrawal, stream loss, removal and fresh session passed")
    print("Swift ⇄ Go encrypted room indicators, withdrawal and recovery passed")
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

private func checkLobby(_ admin: APIClient, member: APIClient) async throws {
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
    try await action(admin, "/admin/maintenance", ["revision": .uint(revision + 1), "minutes": .uint(0)])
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
    pending.disconnect()
    try await approve()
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
    #expect(try DeviceIdentityStore.selected(newcomer.site) == nil)
    #expect(try !DeviceIdentityStore.accountIndex(newcomer.site).choices.contains { $0.id == refused.bundle.account })
    retryRegistration.disconnect()
}

private func checkLiveFriendVerification(_ app: ApplicationSession, sender: APIClient, peer: LocalDevice,
                                         label: String) async throws {
    let own = try #require(app.device)
    func invite() async throws -> DevicePairingSession {
        let start = ContinuousClock.now
        let request = try await DevicePairingSession.verifyFriend(sender, own: peer, request: .init(account: own.bundle.account))
        try await until(timeout: .seconds(2)) { app.invitations.first?.id == request.id }
        print("Friend invitation visible after", start.duration(to: .now))
        return request
    }
    let withdrawn = try await invite()
    let pin = try FriendCode(peer, core: sender.native)
    var wrong = pin.fingerprint
    wrong[wrong.index(before: wrong.endIndex)] ^= 1
    let different = try FriendCode(account: pin.account, device: pin.device, fingerprint: wrong)
    try await app.verifyFriend(.init(account: pin.account, pin: different))
    try #require(app.busyInvitation?.matches.isEmpty == true && app.pairing == nil)
    try await app.verifyFriend(.init(account: pin.account, pin: pin))
    let conflict = try #require(app.busyInvitation)
    let stale = try #require(conflict.continuation)
    #expect(app.pairing == nil && stale.pin == pin && stale.invitationID == withdrawn.id)
    let withdrawal = ContinuousClock.now
    withdrawn.cancel()
    try await until(timeout: .seconds(2)) { app.invitations.isEmpty }
    print("Friend invitation removed after", withdrawal.duration(to: .now))

    let replacement = try await invite()
    await #expect(throws: ClientFailure(.verificationEnded)) { try await app.verifyFriend(stale) }
    try #require(app.pairing == nil && app.invitations.first?.id == replacement.id)
    replacement.cancel()
    try await until { app.invitations.isEmpty }
    try await app.verifyFriend(conflict.original)
    let retried = try #require(app.pairing)
    #expect(app.busyInvitation == nil && retried.id != withdrawn.id)
    try await sender.post("/sas/join", ["id": .bytes(retried.id)])
    try await sender.post("/sas/cancel", ["id": .bytes(retried.id)])
    try await until { app.pairing == nil }
    app.failure = nil

    func compare() async throws -> DevicePairingSession {
        let request = try await invite()
        try await app.verifyFriend(.init(account: pin.account, pin: pin))
        let existing = try #require(app.busyInvitation?.continuation)
        try #require(existing.invitationID == request.id && existing.pin == pin && app.pairing == nil)
        try await app.verifyFriend(existing)
        try await request.exchange()
        try await until { app.pairing?.phase == .comparing && app.invitations.isEmpty }
        try requireMatchingCodes(app.pairing?.code, request.code)
        return request
    }
    let cancelled = try await compare()
    let cancellation = ContinuousClock.now
    cancelled.cancel()
    try await until(timeout: .seconds(2)) { app.pairing == nil }
    print("Friend comparison closed after", cancellation.duration(to: .now))
    #expect(app.failure == ClientFailure(.verificationEnded))
    app.failure = nil

    // The cancellation watch must leave the first confirmation for the normal reader.
    let approved = try await compare()
    let confirmation = Task { try await approved.confirm() }
    defer { confirmation.cancel() }
    try await until { approved.phase == .confirming }
    try await app.confirmPairing(friendLabel: label)
    guard case .trusted = try await confirmation.value else { throw MLSError.rejected }
    #expect(app.pairing == nil && app.failure == nil)
}

// Exercise the production app, Keychain, signed directory, friend CAS and
// room reports together. No LiveKit connection or audio devices are needed.
@MainActor private final class VerificationMedia: CallMedia {
    var isConnected = false
    let isMicrophoneEnabled = false
    var isAudioReady: Bool { isConnected }
    func connect(api: APIClient, admission: RoomAdmission) async throws { isConnected = true }
    var familiar = false
    func update(_ group: GroupSession) throws {
        if familiar { try #require(!group.awaitingVerification) }
        if group.active == nil && group.entries.isEmpty && !isConnected {
            try #require(!group.permitted && group.audience == nil)
        }
    }
    func invalidate() { isConnected = false }
    func stop() async {}
    func suspendAudio() {}
    func resumeAudio() async throws {}
    func revokeMicrophone() {}
    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws {}
    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws {}
    func setVoiceActivation(_ control: VoiceActivationControl) {}
    func retryAudio(for entries: Set<String>) {}
    func setPlayback(_ playback: CallPlayback) {}
}

@MainActor private final class VerificationCue: RoomSoundPlaying {
    var starts = 0
    var isPlaying = false
    let hold: Bool
    init(hold: Bool) { self.hold = hold }
    func playFromStart() -> Bool { starts += 1; isPlaying = hold; return true }
    func stop() { isPlaying = false }
    func setOutputDeviceID(_ id: String?) {}
}

private func checkWaitingVerification(_ b: ApplicationSession, _ d: ApplicationSession, label: String, dir: URL) async throws {
    let cue = VerificationCue(hold: true)
    func join(_ app: ApplicationSession, _ folder: String, expectNegotiation: Bool = false) async throws -> CallController {
        let room = try #require(app.rooms.first { $0.id == "friends" })
        let member = app === b
        let sounds = RoomPresenceSounds(makePlayer: { sound in
            guard sound == .verification else { return VerificationCue(hold: false) }
            try #require(member)
            return cue
        })
        let media = VerificationMedia()
        media.familiar = expectNegotiation
        let call = CallController(media: media, cache: AttachmentCache(directory: dir.appending(path: folder)),
                                  sounds: sounds)
        try #require(call.entry.screen == .negotiating)
        try await app.join(room, password: "") { call }
        return call
    }
    func options(_ app: ApplicationSession) throws -> VerificationOptions {
        let call = try #require(app.call)
        return call.verificationOptions(in: app)
    }
    let member = try await join(b, "member-cache")
    defer { member.leave() }
    try await until { member.isConnected }
    try #require(member.entry.screen == .call && member.isMuted && member.canToggleMicrophone)
    let previous = try await join(d, "previous-cache")
    defer { previous.leave() }
    try await until { member.needsVerification && previous.needsVerification }
    try #require(previous.entry.screen == .verifying && !previous.canToggleMicrophone && !previous.chat.isReady)
    let firstEntry = try #require(previous.ownRequest?.id)
    try await until { cue.isPlaying }
    member.muteReminder(firstEntry)
    try #require(!cue.isPlaying && cue.starts == 1)
    try #require(member.mutedReminders == [firstEntry] && member.entry.screen == .call && member.canToggleMicrophone)
    try await b.verifyFriend(#require(try options(b).outgoing.first))
    try await until { !d.invitations.isEmpty }
    try #require(previous.verificationStatus(in: d) == .invitation)
    let stale = try #require(try options(d).incoming.first)
    try await d.verifyFriend(stale)
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    try requireMatchingCodes(b.pairing?.code, d.pairing?.code)
    let before = b.trust.version
    let interrupted = Task { try await b.confirmPairing(friendLabel: label) }
    defer { interrupted.cancel() }
    try await until {
        b.pairing?.phase == .confirming && previous.requests.first?.pairs.first?.memberResult == .missing
    }
    try #require(d.pairing?.phase == .comparing && b.trust.version == before && d.trust.devices.isEmpty)
    previous.leave()
    await previous.cleanup?.value
    await #expect(throws: (any Error).self) { try await interrupted.value }
    try await until { member.requests.isEmpty && b.pairing == nil && d.invitations.isEmpty }
    try #require(member.mutedReminders.isEmpty && member.entry.screen == .call)
    try #require(d.pairing == nil && b.trust.version == before && d.trust.devices.isEmpty)
    b.failure = nil
    d.failure = nil
    let waiting = try await join(d, "waiting-cache")
    defer { waiting.leave() }
    try await until {
        member.requests.first?.pairs.first?.memberResult == .trusted &&
        waiting.requests.first?.pairs.first?.waitingResult == .missing &&
        member.needsVerification && waiting.needsVerification
    }
    await #expect(throws: ClientFailure(.groupStateChanged)) { try await d.verifyFriend(stale) }
    let original = member.chatAudience
    let currentEntry = try #require(waiting.ownRequest?.id)
    try #require(currentEntry != firstEntry && waiting.entry.screen == .verifying)
    try await until { cue.isPlaying && cue.starts == 2 }
    cue.isPlaying = false
    try await until(timeout: .seconds(8)) { cue.isPlaying && cue.starts == 3 }
    let fromB = try #require(try options(b).outgoing.first)
    let fromD = try #require(try options(d).outgoing.first)
    try #require(member.verificationStatus(in: b) == .devices(1) && waiting.verificationStatus(in: d) == .devices(1))
    try await b.verifyFriend(fromB)
    let unanswered = try #require(b.pairing)
    b.pairingCollapsed = true
    try #require(!b.showingPairing && b.pairing === unanswered && member.canToggleMicrophone && member.chat.isReady)
    b.pairingCollapsed = false
    try #require(b.showingPairing && unanswered.phase == .waiting)
    await #expect(throws: CancellationError.self) { try await b.verifyFriend(fromB) }
    try #require(b.pairing === unanswered)
    try await until { d.invitations.first?.id == unanswered.id }
    try await d.verifyFriend(#require(try options(d).incoming.first), decline: true)
    try await until { b.pairing == nil && d.invitations.isEmpty }
    try #require(waiting.needsVerification && member.isConnected)
    b.failure = nil

    try await d.verifyFriend(fromD)
    try await until { !b.invitations.isEmpty }
    try await b.verifyFriend(#require(try options(b).incoming.first))
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    b.stopPairing() // The same action as reporting a mismatch.
    try await until { d.pairing == nil && b.invitations.isEmpty }
    try #require(waiting.needsVerification && d.trust.devices.isEmpty)
    d.failure = nil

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
    try #require(comparison.id == existing.invitationID && d.pairing?.id == comparison.id)

    // Interrupt the already-trusting side exactly between tag exchange and
    // its friend write. The other end really saves. The old yes must not count.
    try await member.requireSave(#require(fromB.room), exchange: comparison.id)
    let confirm = Task { try await d.confirmPairing(friendLabel: "Other device") }
    defer { confirm.cancel() }
    try await until { d.pairing?.phase == .confirming }
    try #require(d.trust.devices.isEmpty && comparison.phase == .comparing)
    guard case .trusted = try await comparison.confirm() else { throw MLSError.rejected }
    b.stopPairing()
    try await confirm.value
    try await until { waiting.requests.first?.pairs.first?.waitingResult == .trusted }
    try #require(b.trust.version == before && d.trust.devices.count == 1)
    try #require(waiting.requests.first?.pairs.first?.memberResult == .missing && waiting.needsVerification)
    try #require(cue.isPlaying)
    try #require(waiting.entry.screen == .verifying && waiting.ownRequest?.pairs.first?.complete == false)
    try #require(member.isConnected && member.chatAudience == original && !waiting.isConnected)
    b.failure = nil

    try await b.verifyFriend(fromB)
    try await until { !d.invitations.isEmpty }
    try await d.verifyFriend(#require(try options(d).incoming.first))
    try await until { b.pairing?.phase == .comparing && d.pairing?.phase == .comparing }
    try #require(b.pairing?.id != comparison.id)
    try requireMatchingCodes(b.pairing?.code, d.pairing?.code)
    async let left: Void = b.confirmPairing(friendLabel: label)
    async let right: Void = d.confirmPairing(friendLabel: "Other device")
    _ = try await (left, right)
    // A request may wait for rotation or go straight to the decision.
    try await until(timeout: .seconds(75)) { member.isConnected && waiting.isConnected }
    try #require(!cue.isPlaying && cue.starts == 3)
    try #require(b.trust.version == before + 1 && d.trust.devices.count == 1)
    try #require(!member.needsVerification && !waiting.needsVerification && member.requests.isEmpty && waiting.requests.isEmpty)
    try #require(member.entry.screen == .call && waiting.entry.screen == .call && waiting.isMuted)
    try #require(waiting.chat.admission?.entry == currentEntry && member.members.contains { $0.id == currentEntry.hexString })
    try #require(member.chatAudience != original && member.chatAudience == waiting.chatAudience && b.pairing == nil && d.pairing == nil)
    waiting.setChatDraft("joined", entryID: currentEntry.hexString)
    try #require(waiting.sendChat(to: waiting.chatAudience))
    try await until { member.chat.messages.last?.text == "joined" }
    waiting.leave()
    await waiting.cleanup?.value
    try await until { member.isConnected && member.chatAudience == original }
    let familiar = try await join(d, "familiar-cache", expectNegotiation: true)
    defer { familiar.leave() }
    try await until(timeout: .seconds(75)) { familiar.isConnected && member.isConnected }
    try #require(familiar.chat.admission?.entry != currentEntry && familiar.entry.screen == .call && familiar.isMuted)
    try #require(familiar.verificationStatus(in: d) == nil && member.chatAudience != original && member.chatAudience == familiar.chatAudience)
    try #require(familiar.chat.messages.isEmpty)
    familiar.leave()
    await familiar.cleanup?.value
    try await until { member.isConnected && member.chatAudience == original }
    try #require(!cue.isPlaying && cue.starts == 3)
    try await checkRoomSwitch(b, from: member, dir: dir)
    print("Swift ⇄ Go: member reminder, mute, repeat, promotion, chat and silent familiar rejoin passed")
    print("Swift ⇄ Go: crossed invitations, decline, cancellation, one-sided save and retry passed")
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
                              sounds: RoomPresenceSounds(makePlayer: { _ in VerificationCue(hold: false) }))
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
    try await until { next.isConnected }
    try #require(next.chat.admission?.roomID == target.id && next.chat.draft.isEmpty && next.isMuted)
    next.leave()
    await next.cleanup?.value
    try await api.confirmAdmin(api.prepareAdmin("/admin/room/delete", ["room": .text(target.id)]))
    print("Swift ⇄ Go: changed destination preserved the old call, confirmed switch entered muted")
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
    try await app.forget(trusted.device)
    let editedAPI = try #require(app.api)
    let savedFriends = try await FriendList.open(editedAPI.post("/sync/get"), for: device, floor: app.trust.version)
    #expect(savedFriends.devices.isEmpty && app.trust.devices.isEmpty)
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

    let (approvedChild, issuer) = try await comparePair()
    // Both codes are visible but the new device has no open HTTP/2 stream.
    // Cross the former one-minute idle limit on the original pairing tunnel.
    try await Task.sleep(for: .seconds(65))
    async let onOld = issuer.confirm()
    try await candidateApp.confirmPairing()
    guard case .issued = try await onOld else { throw MLSError.rejected }
    let attempt = try #require(try DeviceIdentityStore.pairingAttempt(site))
    #expect(attempt.device == approvedChild.candidateID && candidateApp.pairingSaved == true)
    let stagedAuth = try await DeviceIdentityStore.authorize()
    let staged = try #require(try DeviceIdentityStore.pending(candidateAPI.site, account: attempt.account, context: stagedAuth))
    #expect(try DeviceIdentityStore.load(candidateAPI.site, account: attempt.account, context: stagedAuth).bundle == old.bundle)
    stagedAuth.invalidate()
    let fingerprintToCheck = try candidateAPI.native.verify(staged.bundle).fingerprint
    #expect(try DeviceIdentityStore.issuedFingerprints(site, account: attempt.account).contains(fingerprintToCheck))
    try await candidateApp.login()
    #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
    let device = try #require(candidateApp.device)
    #expect(candidateApp.isAdmin && candidateApp.signedIn)
    #expect(try candidateAPI.native.verify(device.bundle).id == approvedChild.candidateID)
    #expect(try await candidateAPI.post("/devices").items.count == before.items.count + 1)
    // Use this signed-in tunnel for the remainder of the integration.
    return (device, candidateAPI)
}
#endif
}
