import ChirpMLS
import CryptoKit
import Foundation
import Observation

@MainActor @Observable final class DevicePairingSession {
    enum Purpose {
        case friend(LocalDevice, VerificationOptions.Request)
        case candidate(DeviceKeys, id: Data, tuple: Data)
        case issuer(LocalDevice, candidate: Data)
    }
    enum Outcome { case trusted(TrustedDevice), pickup(PairingPickup), issued }
    enum Phase { case waiting, comparing, confirming, finalizing, finished, cancelled }
    private(set) var phase = Phase.waiting
    var roomLabelDraft: String?
    var initialLabel: String?
    var initialRecord: TrustBook.Record?
    var peerBundle: DeviceBundle?
    private(set) var code: String?
    let qr: String?
    let id: Data
    let api: APIClient
    var request: VerificationOptions.Request? {
        guard case .friend(_, let request) = purpose else { return nil }
        return request
    }
    var isDevicePairing: Bool {
        if case .friend = purpose { return false }
        return true
    }
    var candidateID: Data? {
        if case let .candidate(_, device, _) = purpose { return device }
        return nil
    }
    private let purpose: Purpose
    private let native: MLSClient
    let deadline: ContinuousClock.Instant
    private let initial: Data?
    private var certified: DeviceBundle?
    private(set) var friend: TrustedDevice?

    private init(_ api: APIClient, _ id: Data, _ purpose: Purpose, _ initial: Data?, qr: String? = nil) throws {
        guard id.count == 32 else { throw MLSError.invalid }
        self.api = api; self.id = id; self.purpose = purpose; self.initial = initial; self.qr = qr
        self.native = try MLSClient(sid: api.site.sid, origin: api.site.origin)
        switch purpose {
        case .friend: deadline = .now + .seconds(600)
        default: deadline = .now + .seconds(300)
        }
    }
    static func verifyFriend(_ api: APIClient, own: LocalDevice, request: VerificationOptions.Request) async throws -> DevicePairingSession {
        let target = request.room
        guard target.login == api.loginID, target.own == (try TrustedDevice(own.bundle, api.native.verify(own.bundle))),
              request.account != own.bundle.account, target.peer.id != target.own.id else { throw MLSError.rejected }
        if let id = request.invitationID {
            let wire = try await api.post("/sas/join", ["id": .bytes(id), "room_context": target.incoming.wire]).blob
            return try Self(api, id, .friend(own, request), wire)
        }
        let id = try await api.post("/sas/open", ["target": .bytes(request.account), "target_device": .bytes(target.peer.id),
                                                   "room_context": target.outgoing.wire]).blob
        return try Self(api, id, .friend(own, request), nil)
    }
    static func requestDevice(_ api: APIClient) async throws -> DevicePairingSession {
        try await api.networkClock.verify()
        let keys = try api.native.newDevice(), device = try MLSClient.randomID()
        let tuple = try api.native.candidate(id: device, keys: keys)
        let id = try await api.post("/sas/open", ["candidate": .bytes(tuple)]).blob
        return try Self(api, id, .candidate(keys, id: device, tuple: tuple), nil, qr: PairingCode(id, candidate: tuple).string(api.site))
    }
    static func scanDevice(_ api: APIClient, own: LocalDevice, code: String) async throws -> DevicePairingSession {
        try await api.networkClock.verify()
        let qr = try PairingCode(code, site: api.site)
        let tuple = try await api.post("/sas/join", ["id": .bytes(qr.session), "hash": .bytes(qr.fingerprint)]).blob
        guard Data(SHA384.hash(data: tuple)) == qr.fingerprint else { throw MLSError.rejected }
        return try Self(api, qr.session, .issuer(own, candidate: tuple), nil)
    }
    private func live() throws {
        try Task.checkCancellation()
        guard phase != .cancelled, .now < deadline else { throw ClientFailure(.identityExpired) }
    }

    func pairingPNG(at now: ContinuousClock.Instant = .now) throws -> Data {
        guard phase == .waiting, now < deadline, let qr else { throw ClientFailure(.verificationEnded) }
        return try DevicePairingImages.png(qr)
    }
    private func poll(watch: Bool) async throws -> CBOR {
        try live()
        var fields: [String: CBOR] = ["id": .bytes(id)]
        if watch { fields["watch"] = .bool(true) }
        do {
            let msg = try await api.post("/sas/next", fields)
            try live()
            return msg
        } catch let error as ClientFailure where error == ClientFailure(.denied, httpStatus: 403) {
            throw ClientFailure(.verificationEnded)
        }
    }
    // Keep the peer's confirmation tag queued until the user checks the code.
    func watchFriendCancellation() async throws {
        while friend != nil && phase == .comparing {
            do {
                let msg = try await poll(watch: true)
                guard try msg.field("kind").string == "wait" else { throw MLSError.rejected }
            } catch {
                // A late watch can see the relay close after both tags were read.
                guard phase == .comparing else { return }
                throw error
            }
        }
    }
    private func next(_ kind: String) async throws -> Data {
        while true {
            let msg = try await poll(watch: false)
            let k = try msg.field("kind").string
            if k == "wait" { continue }
            guard k == kind else { throw MLSError.rejected }
            return try msg.field("wire").blob
        }
    }
    private func send(_ wire: Data, kind: String = "flight") async throws {
        try live()
        try await api.post("/sas/send", ["id": .bytes(id), "kind": .text(kind), "wire": .bytes(wire)])
    }
    func exchange() async throws {
        guard phase == .waiting else { throw MLSError.rejected }
        let initiator: Bool
        do {
            switch purpose {
            case let .friend(own, request):
                let start = request.invitationID == nil
                let wire: Data
                if start { wire = try await next("peer") }
                else if let initial { wire = initial } else { throw MLSError.invalid }
                let peer = try DeviceBundle(CBOR.decode(wire))
                let cert = try native.verify(peer)
                guard peer.account != own.bundle.account, request.room.peer == TrustedDevice(peer, cert), peer == peerBundle else {
                    throw ClientFailure(.identityChanged)
                }
                let current = try await api.requireCurrent(account: peer.account, device: cert.id, root: peer.root, fingerprint: cert.fingerprint)
                guard current.bundle == peer else { throw ClientFailure(.identityChanged) }
                try live(); friend = TrustedDevice(peer, cert)
                if start { try await send(native.startSAS(own: own.bundle, peer: peer, keys: own.keys)) }
                else { let first = try await next("flight"); try await send(native.replySAS(own: own.bundle, peer: peer, keys: own.keys, first: first)) }
                initiator = start
            case let .candidate(keys, _, tuple):
                let issuer = try await DeviceBundle(CBOR.decode(next("peer")))
                _ = try native.verify(issuer)
                certified = issuer
                try await send(native.startPairing(candidate: tuple, issuer: issuer, keys: keys, session: id))
                initiator = true
            case let .issuer(own, candidate):
                let first = try await next("flight")
                try await send(native.replyPairing(issuer: own.bundle, candidate: candidate, keys: own.keys, first: first, session: id))
                initiator = false
            }
            let input = try await next("flight")
            try await send(native.receiveSAS(input))
            if initiator {
                let last = try await next("flight")
                guard try native.receiveSAS(last).isEmpty else { throw MLSError.rejected }
            }
            try live()
            code = try native.sasCode(); phase = .comparing
        } catch { cancel(); throw error }
    }
    // Check the live issuer before releasing consent for a new certificate.
    // Already enrolled children are checked by their own device ID.
    func checkedCandidate() throws -> PairingAttempt? {
        guard case let .candidate(_, id, _) = purpose else { return nil }
        guard let issuer = certified else { throw MLSError.rejected }
        try DeviceIdentityStore.history(api.site, issuer.account).requireAllowed(native.verify(issuer).id)
        return PairingAttempt(account: issuer.account, device: id)
    }
    func confirm(replacing: PairingSlots = .init()) async throws -> Outcome {
        try live()
        guard phase == .comparing, let code else { throw MLSError.rejected }
        if isDevicePairing { try api.networkClock.requireReady() }
        phase = .confirming
        do {
            try await send(native.confirmSAS(code), kind: "tag")
            let tag = try await next("tag")
            let proof = try native.finishSAS(tag)
            let outcome: Outcome
            switch purpose {
            case .friend:
                guard let friend, proof == friend.fingerprint else { throw MLSError.rejected }
                // Both confirmations are in. The other device can already be saving its result.
                phase = .finalizing
                let current = try await api.requireCurrent(account: friend.account, device: friend.id, root: friend.root, fingerprint: proof)
                guard current.bundle == peerBundle else { throw ClientFailure(.identityChanged) }
                outcome = .trusted(friend)
            case let .candidate(keys, device, _):
                guard let issuer = certified else { throw MLSError.rejected }
                let claim = try await next("claim")
                outcome = .pickup(try PairingPickup(site: api.site, core: native, issuer: issuer, id: device,
                                                     keys: keys, claim: claim, proof: proof, replacing: replacing))
            case let .issuer(old, candidate):
                try await issueVerifiedChild(candidate, proof: proof, expected: old)
                outcome = .issued
            }
            try live(); phase = .finished; self.code = nil; return outcome
        } catch { cancel(); throw error }
    }
    private func issueVerifiedChild(_ candidate: Data, proof: Data, expected old: LocalDevice) async throws {
        // FINISH returns the verified candidate hash and a one-use box key.
        guard proof.count == 80, proof.prefix(48) == Data(SHA384.hash(data: candidate)) else { throw MLSError.rejected }
        let v = try CBOR.decode(candidate).items
        guard v.count == 8, try v[0].number == 6, try v[1].string == "pair-candidate",
              try v[2].blob == api.site.sid, try v[3].string == api.site.origin else { throw MLSError.invalid }
        let id = try v[4].blob
        try api.networkClock.requireReady()
        let auth = try await DeviceIdentityStore.authorize()
        defer { auth.invalidate() }
        let issuer = try DeviceIdentityStore.load(api.site, account: old.bundle.account, context: auth)
        guard issuer.bundle == old.bundle else { throw MLSError.rejected }
        let issuerCert = try native.verify(issuer.bundle)
        try await api.requireCurrent(account: issuer.bundle.account, device: issuerCert.id, root: issuer.bundle.root, fingerprint: issuerCert.fingerprint)
        try live()
        try api.networkClock.requireReady()
        let bundle = try native.issueChild(parent: issuer.bundle, keys: issuer.keys, device: id, publicKeys: v.suffix(3).map { try $0.blob })
        guard let cert = bundle.chain.last, let box = try AES.GCM.seal(issuer.syncKey, using: SymmetricKey(data: proof.suffix(32)), authenticating: id).combined,
              box.count == 60 else { throw MLSError.invalid }
        // The transaction may commit even if either reply is lost or the app
        // closes. Keep the exact public fingerprint until the owner checks it.
        try DeviceIdentityStore.reviewPairing(api.site, account: issuer.bundle.account,
                                              fingerprint: Data(SHA384.hash(data: cert)), keep: true)
        try live()
        let claim = try await api.post("/pair", ["cert": .bytes(cert), "box": .bytes(box)]).blob
        guard claim.count == 32 else { throw MLSError.invalid }
        try await send(claim, kind: "claim")
    }
    func cancel() {
        guard phase != .finished, phase != .cancelled else { return }
        phase = .cancelled; code = nil; native.cancelSAS()
        Task { [api, id] in _ = try? await api.post("/sas/cancel", ["id": .bytes(id)]) }
    }
}
