import ChirpMLS
import CryptoKit
import Foundation
import LocalAuthentication
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func qrImageRoundTripsScopeButContainsNoCandidateOrAccountSecret() throws {
    let s = try ServerConnection(invite: v6Invite()), n = try v6Core()
    let keys = try n.newDevice(), id = try MLSClient.randomID(), tuple = try n.candidate(id: MLSClient.randomID(), keys: keys)
    let code = try PairingCode(id, candidate: tuple).string(s)
    let scanned = try DevicePairingImages.request(fromImage: DevicePairingImages.png(code))
    #expect(scanned == code)
    #expect(try PairingCode(scanned, site: s).session == id)
    #expect(URLComponents(string: code)?.queryItems?.count == 4)
    #expect(throws: MLSError.self) { try PairingCode(code + "&login=bad", site: s) }
    #expect(throws: MLSError.self) { try PairingCode(code.replacingOccurrences(of: "://pair?", with: "://verify?"), site: s) }
}
@Test func candidateNeedsBothTagsAndExportsMatchingOneUseBoxKey() throws {
    let a = try v6Core(), b = try v6Core(), own = try v6Device(b), keys = try a.newDevice()
    let tuple = try a.candidate(id: MLSClient.randomID(), keys: keys), session = try MLSClient.randomID()
    let w1 = try a.startPairing(candidate: tuple, issuer: own.bundle, keys: keys, session: session)
    let w2 = try b.replyPairing(issuer: own.bundle, candidate: tuple, keys: own.keys, first: w1, session: session)
    #expect(try a.receiveSAS(b.receiveSAS(a.receiveSAS(w2))).isEmpty)
    let code = try a.sasCode()
    #expect(code.split(separator: "-").map(\.count) == [4,4,4])
    #expect(try b.sasCode() == code)
    let tagA = try a.confirmSAS(code), tagB = try b.confirmSAS(code)
    let proofA = try a.finishSAS(tagB), proofB = try b.finishSAS(tagA)
    #expect(proofA.count == 80 && proofA.suffix(32) == proofB.suffix(32))
    #expect(try proofA.prefix(48) == a.verify(own.bundle).fingerprint)
    #expect(throws: MLSError.self) { try b.finishSAS(tagA) }
}

@Test func pickupBindsSiteIssuerCandidateAndEncryptedSyncKey() throws {
    let site = try ServerConnection(invite: v6Invite()), core = try v6Core()
    let issuer = try v6Device(core), keys = try core.newDevice(), id = try MLSClient.randomID()
    let boxKey = try MLSClient.randomID(), claim = try MLSClient.randomID()
    let proof = try core.verify(issuer.bundle).fingerprint + boxKey
    let approved = try PairingSlots(active: LoginIdentity(issuer, core: core, pending: false))
    let ticket = try PairingPickup(site: site, core: core, issuer: issuer.bundle, id: id, keys: keys,
                                   claim: claim, proof: proof, replacing: approved)
    let attempt = PairingAttempt(account: issuer.bundle.account, device: id, awaitingPickup: true)
    #expect(ticket.attempt == attempt)
    let opened = try PairingPickup(ticket.data, site: site, attempt: attempt)
    #expect(opened.data == ticket.data && opened.replacing == approved)
    let other = try ServerConnection(invite: v6Invite().replacingOccurrences(of: "fixture.test", with: "new.test"))
    #expect(throws: ClientFailure(.identityChanged)) { try PairingPickup(ticket.data, site: other, attempt: attempt) }
    let changed = try PairingAttempt(account: issuer.bundle.account, device: MLSClient.randomID())
    #expect(throws: ClientFailure(.identityChanged)) { try PairingPickup(ticket.data, site: site, attempt: changed) }
    #expect(throws: MLSError.rejected) {
        try PairingPickup(site: site, core: core, issuer: issuer.bundle, id: id, keys: keys,
                          claim: claim, proof: Data(repeating: 0, count: 80), replacing: approved)
    }
    let child = try core.issueChild(parent: issuer.bundle, keys: issuer.keys, device: id, publicKeys: core.publicKeys(keys))
    let box = try #require(try AES.GCM.seal(issuer.syncKey, using: SymmetricKey(data: boxKey), authenticating: id).combined)
    func response(_ bundle: DeviceBundle, _ sealed: Data) -> CBOR {
        .map(["account": .bytes(bundle.account), "root": .bytes(bundle.root),
              "chain": .array(bundle.chain.map(CBOR.bytes)), "box": .bytes(sealed)])
    }
    let device = try opened.open(response(child, box), core: core)
    #expect(device.bundle == child && device.keys.raw == keys.raw && device.syncKey == issuer.syncKey)
    #expect(throws: ClientFailure(.identityChanged)) { try opened.open(response(issuer.bundle, box), core: core) }
    let unrelated = try v6Device(core)
    #expect(throws: ClientFailure(.identityChanged)) { try opened.open(response(unrelated.bundle, box), core: core) }
    let otherKeys = try core.issueChild(parent: issuer.bundle, keys: issuer.keys, device: id,
                                        publicKeys: core.publicKeys(core.newDevice()))
    #expect(throws: ClientFailure(.identityChanged)) { try opened.open(response(otherKeys, box), core: core) }
    #expect(throws: MLSError.invalid) { try opened.open(response(child, box.dropLast()), core: core) }
    var corrupt = box
    corrupt[corrupt.startIndex] ^= 1
    #expect(throws: (any Error).self) { try opened.open(response(child, corrupt), core: core) }
    let fields = try CBOR.decode(ticket.data).items
    for index in [4, 5, 6, 7] {
        var bad = fields
        bad[index] = .bytes(Data())
        #expect(throws: (any Error).self) { try PairingPickup(CBOR.array(bad).data, site: site, attempt: attempt) }
    }
}

@Test func pickupRequiresTheSameActiveAndPendingIdentities() throws {
    let core = try v6Core()
    var old = try v6Device(core)
    let active = try LoginIdentity(old, core: core, pending: false)
    old.application = .init(id: try MLSClient.randomID().hexString, name: nil)
    let pending = try LoginIdentity(old, core: core, pending: true)
    let approved = PairingSlots(active: active, pending: pending)
    try approved.requireCurrent(approved)
    #expect(throws: ClientFailure(.identityChanged)) { try approved.requireCurrent(PairingSlots(active: active)) }
    #expect(throws: ClientFailure(.identityChanged)) { try approved.requireCurrent(PairingSlots(pending: pending)) }
    old.application = .init(id: try MLSClient.randomID().hexString, name: nil)
    let later = try LoginIdentity(old, core: core, pending: true)
    #expect(throws: ClientFailure(.identityChanged)) {
        try approved.requireCurrent(PairingSlots(active: active, pending: later))
    }
    let newActive = try LoginIdentity(v6Device(core), core: core, pending: false)
    #expect(throws: ClientFailure(.identityChanged)) {
        try approved.requireCurrent(PairingSlots(active: newActive, pending: pending))
    }
}

#if os(iOS)
extension NativeIdentityChecks {
    @Test func pairingRemindersAreLocalAndIndependentOfEnrollment() throws {
        let sid = try MLSClient.randomID()
        let invite = "chirp://connect?v=6&origin=https://pair.test&sid=" + sid.base64URL
            + "&root=" + Data(repeating: 9, count: 48).base64URL
        let site = try ServerConnection(invite: invite)
        let account = try MLSClient.randomID()
        let attempt = try PairingAttempt(account: account, device: MLSClient.randomID())
        let first = Data(SHA384.hash(data: attempt.device))
        let second = try Data(SHA384.hash(data: MLSClient.randomID()))
        try DeviceIdentityStore.rememberAttempt(attempt, site: site)
        for fp in [first, second] {
            try DeviceIdentityStore.reviewPairing(site, account: account, fingerprint: fp, keep: true)
        }
        let reopened = try ServerConnection(invite: invite)
        #expect(try DeviceIdentityStore.pairingAttempt(reopened) == attempt)
        #expect(try DeviceIdentityStore.selected(site) == nil)
        #expect(try DeviceIdentityStore.issuedFingerprints(reopened, account: account) == [first, second])
        #expect(try DeviceIdentityStore.issuedFingerprints(reopened, account: MLSClient.randomID()).isEmpty)
        #expect(throws: ClientFailure(.pickupPending)) { try DeviceIdentityStore.rememberAttempt(attempt, site: reopened) }
        try DeviceIdentityStore.finishPickup(attempt, site: reopened, context: LAContext(), keepReminder: false)
        try DeviceIdentityStore.reviewPairing(reopened, account: account, fingerprint: first, keep: false)
        #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
        #expect(try DeviceIdentityStore.issuedFingerprints(site, account: account) == [second])
        #expect(try DeviceIdentityStore.history(site, account).revoked.isEmpty)
        try DeviceIdentityStore.reviewPairing(site, account: account, fingerprint: second, keep: false)
        #expect(try DeviceIdentityStore.issuedFingerprints(site, account: account).isEmpty)
    }
}
#endif
