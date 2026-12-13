import ChirpMLS
import CryptoKit
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func qrImageRoundTripsScopeButContainsNoCandidateOrAccountSecret() throws {
    let s = try ServerConnection(invite: v6Invite()), n = try v6Core(), own = try v6Device(n)
    let keys = try n.newDevice(), id = try MLSClient.randomID(), tuple = try n.candidate(id: MLSClient.randomID(), keys: keys)
    let code = try PairingCode(id, candidate: tuple).string(s)
    let scanned = try DevicePairingImages.request(fromImage: DevicePairingImages.png(code))
    #expect(scanned == code)
    #expect(try PairingCode(scanned, site: s).session == id)
    #expect(URLComponents(string: code)?.queryItems?.count == 4)
    #expect(throws: MLSError.self) { try PairingCode(code + "&login=bad", site: s) }
    let friend = try FriendCode(own, core: n).string(s)
    #expect(try FriendCode(friend, site: s).device == n.verify(own.bundle).id)
    #expect(throws: MLSError.self) { try PairingCode(friend, site: s) }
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
        try DeviceIdentityStore.rememberAttempt(nil, site: reopened)
        try DeviceIdentityStore.reviewPairing(reopened, account: account, fingerprint: first, keep: false)
        #expect(try DeviceIdentityStore.pairingAttempt(site) == nil)
        #expect(try DeviceIdentityStore.issuedFingerprints(site, account: account) == [second])
        #expect(try DeviceIdentityStore.history(site, account).revoked.isEmpty)
        try DeviceIdentityStore.reviewPairing(site, account: account, fingerprint: second, keep: false)
        #expect(try DeviceIdentityStore.issuedFingerprints(site, account: account).isEmpty)
    }
}
#endif
