import ChirpMLS
import Foundation

extension APIClient {
    func verifiedStatus(account: Data, device: Data, root: Data, minimum: UInt64) async throws -> DeviceStatus {
        let nonce = try MLSClient.randomID()
        let wire = try await post("/status", ["account": .bytes(account), "device": .bytes(device), "nonce": .bytes(nonce)]).blob
        return try native.status(wire, account: account, device: device, root: root, nonce: nonce, floor: minimum)
    }

    func checkedStatus(account: Data, device: Data, root: Data) async throws -> DeviceStatus {
        let floor = try DeviceIdentityStore.history(site, account).revision
        let s = try await verifiedStatus(account: account, device: device, root: root, minimum: floor)
        try recordAuthorization(account: account, device: device, revision: s.revision, banned: s.banned, revoked: s.revoked)
        return s
    }

    // A successful local ban/revoke has no revision in its reply. Keep the
    // existing floor and apply the explicit decision before any further I/O.
    func recordAuthorization(account: Data, device: Data?, revision: UInt64?, banned: Bool, revoked: Bool) throws {
        do {
            if try DeviceIdentityStore.recordStatus(site, account: account, device: device, generation: generation,
                                                    revision: revision, banned: banned, revoked: revoked) {
                onMemberRemoval? { $0.account == account && (banned || (revoked && $0.device == device)) }
                onAuthorizationChange?(.success(()))
            }
        } catch {
            onAuthorizationChange?(.failure(error))
            throw error
        }
    }

    @discardableResult func requireCurrent(account: Data, device: Data, root: Data, fingerprint: Data?) async throws -> DeviceStatus {
        let s = try await checkedStatus(account: account, device: device, root: root)
        guard !s.banned, !s.revoked else { throw ClientFailure(.identityBlacklisted) }
        if let fingerprint, try native.verify(s.bundle).fingerprint != fingerprint { throw ClientFailure(.identityChanged) }
        return s
    }
}

typealias VerifiedFriend = (peer: FriendDevice, bundle: DeviceBundle)

/// Only the gateway's public enrollment directory selects requests. An omitted
/// device, or one whose signed certificate no longer matches, grants no trust.
struct AuthorizationRefresh {
    let sid: Data
    let origin: String
    let expires: UInt64
    let own: TrustedDevice
    private(set) var allowed: [Data: (peer: TrustedDevice, bundle: DeviceBundle)]

    // Another request may have learned a denial while this directory was
    // being read. Also prune the live cache immediately on such a decision.
    @MainActor mutating func enforceHistory(_ site: ServerConnection) throws {
        allowed = try allowed.filter { id, entry in try !DeviceIdentityStore.history(site, entry.peer.account).denies(id) }
        guard allowed[own.id]?.peer == own else { throw ClientFailure(.identityBlacklisted) }
    }

    private func matchingBundle(_ peer: TrustedDevice) -> DeviceBundle? {
        guard let current = allowed[peer.id], current.peer == peer else { return nil }
        return current.bundle
    }

    func verified(in friends: FriendList) -> [Data: VerifiedFriend] {
        var result = [Data: VerifiedFriend]()
        for peer in friends.devices {
            if let bundle = matchingBundle(peer.device) { result[peer.id] = (peer, bundle) }
        }
        return result
    }

    func revoked(in friends: FriendList) -> Set<Data> {
        Set(friends.devices.filter { matchingBundle($0.device) == nil }.map(\.id))
    }

    @MainActor static func read(own: TrustedDevice, core: MLSClient,
                                targets: () async throws -> CBOR,
                                status: (Data, Data, Data) async throws -> DeviceStatus) async throws -> Self {
        var allowed = [Data: (peer: TrustedDevice, bundle: DeviceBundle)]()
        var seen = Set<Data>()
        var expires = UInt64.max
        for row in try await targets().items {
            let account = try row.field("account").blob, root = try row.field("root").blob
            for item in try row.field("devices").items {
                let id = try item.blob
                guard seen.insert(id).inserted else { throw MLSError.invalid }
                let s = try await status(account, id, root)
                expires = min(expires, s.expires)
                if !s.banned && !s.revoked {
                    let cert = try core.verify(s.bundle)
                    guard cert.id == id, s.bundle.account == account, s.bundle.root == root else { throw MLSError.rejected }
                    allowed[id] = (TrustedDevice(s.bundle, cert), s.bundle)
                }
            }
        }
        guard allowed[own.id]?.peer == own else { throw ClientFailure(.identityBlacklisted) }
        return Self(sid: core.sid, origin: core.origin, expires: expires, own: own, allowed: allowed)
    }
}

/// Use the same signed directory for every visible pair. A missing directory
/// entry cannot tell us whether a new friendship verification is needed.
struct RoomTrust {
    private let authorization: AuthorizationRefresh
    let verified: [Data: VerifiedFriend]
    let expires: ContinuousClock.Instant

    init(_ authorization: AuthorizationRefresh, friends: FriendList, expires: ContinuousClock.Instant) {
        self.authorization = authorization
        verified = authorization.verified(in: friends)
        // Preserve the caller's request-start deadline. The signed wall
        // expiry may shorten it, including on a later friend-list edit.
        let remaining = Double(authorization.expires) - Date().timeIntervalSince1970
        self.expires = min(expires, .now + .seconds(max(0, min(60, remaining))))
    }

    func validate(site: ServerConnection, own: TrustedDevice) throws {
        guard authorization.sid == site.sid, authorization.origin == site.origin,
              authorization.own == own, authorization.allowed[own.id]?.peer == own
        else { throw ClientFailure(.identityChanged) }
        guard expires > .now else { throw ClientFailure(.authorizationStale) }
    }

    func authorized(_ member: RoomMember) -> TrustedDevice? {
        guard expires > .now, let device = authorization.allowed[member.device]?.peer,
              device.id == member.device, device.account == member.account else { return nil }
        return device
    }

    func result(for member: RoomMember) -> TrustResult {
        guard let device = authorized(member) else { return .unavailable }
        return verified[member.device]?.peer.device == device ? .trusted : .missing
    }
}
