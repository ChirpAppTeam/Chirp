import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private func syncCandidate(_ base: FriendList, owner: LocalDevice) throws -> CBOR {
    try .map(["version": .uint(base.version + 1), "sealed": .bytes(base.seal(for: owner))])
}

@Test func verificationUsesExactInvitationDeviceAndRoomEntries() throws {
    func bytes(_ n: UInt8, _ count: Int = 32) -> Data { Data(repeating: n, count: count) }
    func target(_ n: UInt8, entry: UInt8) -> RoomVerification {
        let peer = TrustedDevice(account: bytes(n), root: bytes(n, 2592), id: bytes(n + 1), fingerprint: bytes(n, 48))
        return RoomVerification(session: bytes(9), revision: 2, localEntry: bytes(8), peerEntry: bytes(entry), peer: peer)
    }
    func invite(_ peer: TrustedDevice, _ id: UInt8) throws -> FriendInvitation {
        try FriendInvitation(.map(["id": .bytes(bytes(id)), "account": .bytes(peer.account),
                                  "device": .bytes(peer.id), "fingerprint": .bytes(peer.fingerprint)]))
    }
    let a = target(1, entry: 1), b = target(3, entry: 2), other = target(5, entry: 3)
    var changed = b.peer.fingerprint
    changed[changed.index(before: changed.endIndex)] ^= 1
    let stale = TrustedDevice(account: b.peer.account, root: b.peer.root, id: b.peer.id, fingerprint: changed)
    let moved = TrustedDevice(account: a.peer.account, root: a.peer.root, id: bytes(20), fingerprint: a.peer.fingerprint)
    let invites = try [invite(other.peer, 5), invite(b.peer, 6), invite(b.peer, 7), invite(stale, 8), invite(moved, 9)]
    let room = VerificationOptions(targets: [a, b], invitations: invites, roomOnly: true)
    #expect(room.deviceCount == 2 && room.incoming.map(\.invitationID) == [bytes(6), bytes(7)])
    #expect(room.outgoing == [.init(account: a.peer.account, room: a)])
    let friends = VerificationOptions(targets: [a, b], invitations: invites, roomOnly: false)
    #expect(friends.incoming.count == 5 && friends.incoming.compactMap(\.room) == [b, b])
    #expect(friends.outgoing == room.outgoing)
    let expired = VerificationOptions(targets: [a, b], invitations: [], roomOnly: true)
    #expect(expired.incoming.isEmpty && expired.outgoing.count == 2)
    let rejoined = VerificationOptions(targets: [target(3, entry: 4)], invitations: invites, roomOnly: true)
    #expect(!rejoined.requests.contains(room.incoming[0]))
    let scan = VerificationOptions.Request(account: b.peer.account, pin: FriendCode(b.peer))
    let ambiguous = VerificationOptions.Conflict(scan, invitations: invites)
    #expect(ambiguous.matches.count == 2 && ambiguous.continuation == nil)
    #expect(VerificationOptions.Conflict(scan, invitations: [invites[3]]).continuation == nil)
    let one = try #require(VerificationOptions.Conflict(scan, invitations: [invites[0], invites[1], invites[3]]).continuation)
    #expect(one.invitationID == bytes(6) && one.pin == scan.pin)
    #expect(one.accepting(invites[2]) == nil && one.accepting(invites[3]) == nil)
    #expect(one.matches(b.peer) && !one.matches(stale) && !one.matches(moved))
    let wrongRoot = TrustedDevice(account: b.peer.account, root: bytes(7, 2592), id: b.peer.id, fingerprint: b.peer.fingerprint)
    #expect(!room.incoming[0].matches(wrongRoot))

    #expect(room.requests.filter { $0.room?.peerEntry == b.peerEntry } == room.incoming)
    #expect(!expired.requests.contains(room.incoming[0]))
}

@MainActor @Test(arguments: [false, true])
func verificationRejectsAChangedCertificateBeforeExchangingCodes(accepting: Bool) async throws {
    let core = try v6Core(), own = try v6Device(core), account = try core.newAccount()
    let phone = try account.issueDevice().bundle, replacement = try account.issueDevice().bundle
    let expected = try TrustedDevice(phone, core.verify(phone))
    let actual = try TrustedDevice(replacement, core.verify(replacement))
    let id = try MLSClient.randomID()
    var lastByte = actual.fingerprint
    lastByte[lastByte.index(before: lastByte.endIndex)] ^= 1
    for pin in [FriendCode(expected), try FriendCode(account: actual.account, device: actual.id, fingerprint: lastByte)] {
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, fields, _ in
            switch path {
            case "/sas/open":
                try #require(!accepting && fields == .map(["target": .bytes(pin.account), "target_device": .bytes(pin.device)]))
                return (200, .bytes(id))
            case "/sas/join":
                try #require(accepting && fields == .map(["id": .bytes(id)]))
                return (200, .bytes(replacement.cbor.data))
            case "/sas/next":
                return (200, .map(["kind": .text("peer"), "wire": .bytes(replacement.cbor.data)]))
            case "/sas/cancel":
                try #require(fields == .map(["id": .bytes(id)]))
                return (200, .null)
            default:
                Issue.record("A mismatched certificate advanced verification")
                throw MLSError.rejected
            }
        }
        defer { api.close() }
        let request = VerificationOptions.Request(account: pin.account, pin: pin, invitationID: accepting ? id : nil)
        let exchange = try await DevicePairingSession.verifyFriend(api, own: own, request: request)
        await #expect(throws: ClientFailure(.identityChanged)) { try await exchange.exchange() }
        #expect(exchange.phase == .cancelled && exchange.friend == nil && exchange.code == nil)
    }
}

@Test func syncedTrustSelectsOnlyTheVerifiedFriendDevice() throws {
    let core = try v6Core(), owner = try v6Device(core), friend = try core.newAccount()
    let phone = try friend.issueDevice().bundle, desktop = try friend.issueDevice().bundle
    let own = try TrustedDevice(owner.bundle, core.verify(owner.bundle))
    let a = try TrustedDevice(phone, core.verify(phone)), b = try TrustedDevice(desktop, core.verify(desktop))
    let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: 60, own: own, allowed: [
        own.id: (own, owner.bundle), a.id: (a, phone), b.id: (b, desktop)
    ])
    let add = try syncCandidate(FriendList(version: 0, devices: [a.named("Phone")]), owner: owner)
    let first = try FriendList.checked(add, for: owner, previous: nil)
    #expect(status.verified(in: first.list).mapValues(\.bundle) == [a.id: phone])
    let remove = try syncCandidate(FriendList(version: first.list.version, devices: []), owner: owner)
    let second = try FriendList.checked(remove, for: owner, previous: first.record)
    #expect(status.verified(in: second.list).isEmpty)
}

@Test func friendSyncRetainsVersionAndAcceptedCandidate() throws {
    let core = try v6Core(), owner = try v6Device(core), peer = try v6Device(core)
    let row = try TrustedDevice(peer.bundle, core.verify(peer.bundle)).named("Phone")
    let empty = CBOR.map(["version": .uint(0), "sealed": .null])
    #expect(try FriendList.checked(empty, for: owner, previous: nil).list.devices.isEmpty)

    // Two ordinary edits based on the same version can both be sealed before CAS.
    let keep = try syncCandidate(FriendList(version: 4, devices: [row]), owner: owner)
    let remove = try syncCandidate(FriendList(version: 4, devices: []), owner: owner)
    let accepted = try FriendList.checked(remove, for: owner, previous: nil)
    let record = try #require(accepted.record)
    #expect(throws: ClientFailure(.authorizationStale)) { try FriendList.checked(empty, for: owner, previous: record) }
    #expect(throws: MLSError.self) { try FriendList.checked(remove, for: owner, previous: CBOR.uint(5).data) }
    #expect(accepted.list.devices.isEmpty)
    #expect(try FriendList.checked(remove, for: owner, previous: record).record == record)
    #expect(throws: ClientFailure(.authorizationStale)) { try FriendList.checked(keep, for: owner, previous: record) }

    let next = try syncCandidate(FriendList(version: 5, devices: [row]), owner: owner)
    let newer = try FriendList.checked(next, for: owner, previous: record)
    #expect(newer.list.devices == [row])
    #expect(throws: ClientFailure(.authorizationStale)) { try FriendList.checked(remove, for: owner, previous: newer.record) }
}

#if os(iOS)
extension NativeIdentityChecks {
    @Test func friendSyncKeychainRetainsAcceptedCandidate() throws {
        let site = try ServerConnection(invite: v6Invite()), core = try v6Core()
        let owner = try v6Device(core), peer = try v6Device(core)
        let row = try TrustedDevice(peer.bundle, core.verify(peer.bundle)).named("Phone")
        let first = try syncCandidate(FriendList(version: 0, devices: [row]), owner: owner)
        let second = try syncCandidate(FriendList(version: 1, devices: []), owner: owner)
        let other = try syncCandidate(FriendList(version: 1, devices: [row]), owner: owner)
        #expect(try DeviceIdentityStore.acceptFriends(first, site: site, local: owner).devices == [row])
        #expect(try DeviceIdentityStore.acceptFriends(second, site: site, local: owner).devices.isEmpty)
        #expect(throws: ClientFailure(.authorizationStale)) {
            try DeviceIdentityStore.acceptFriends(first, site: site, local: owner)
        }
        #expect(throws: ClientFailure(.authorizationStale)) {
            try DeviceIdentityStore.acceptFriends(other, site: site, local: owner)
        }
        #expect(try DeviceIdentityStore.acceptFriends(second, site: site, local: owner).devices.isEmpty)
    }
}
#endif

@Test func syncCiphertextBindsAccountAndVersionAndRejectsDuplicates() throws {
    let core = try v6Core(), owner = try v6Device(core), peer = try v6Device(core)
    let row = try TrustedDevice(peer.bundle, core.verify(peer.bundle)).named("Phone")
    let list = FriendList(version: 4, devices: [row])
    let response = try CBOR.map(["version": .uint(5), "sealed": .bytes(list.seal(for: owner))])
    #expect(try FriendList.open(response, for: owner, floor: 4).devices == [row])
    #expect(throws: (any Error).self) { try FriendList.open(response, for: owner, floor: 6) }
    let other = try LocalDevice(bundle: peer.bundle, keys: peer.keys, syncKey: owner.syncKey)
    #expect(throws: (any Error).self) { try FriendList.open(response, for: other, floor: 0) }
    #expect(throws: (any Error).self) { try FriendList.open(.map(["version": .uint(6), "sealed": response.field("sealed")]), for: owner, floor: 0) }
    let repeated = try FriendList(version: 0, devices: [row,row]).seal(for: owner)
    #expect(throws: MLSError.self) { try FriendList.open(.map(["version": .uint(1), "sealed": .bytes(repeated)]), for: owner, floor: 0) }
}

@Test func privateDeviceLabelsRoundTripAndPreserveTrust() throws {
    let core = try v6Core(), owner = try v6Device(core), phone = try v6Device(core)
    let own = try TrustedDevice(owner.bundle, core.verify(owner.bundle))
    let peer = try TrustedDevice(phone.bundle, core.verify(phone.bundle))
    let remote = try v6Core()
    let first = try core.startSAS(own: owner.bundle, peer: phone.bundle, keys: owner.keys)
    let reply = try remote.replySAS(own: phone.bundle, peer: owner.bundle, keys: phone.keys, first: first)
    let reveal = try core.receiveSAS(reply)
    let response = try remote.receiveSAS(reveal)
    try #require(core.receiveSAS(response).isEmpty)
    let code = try core.sasCode()
    try #require(remote.sasCode() == code)
    let left = try core.confirmSAS(code), right = try remote.confirmSAS(code)
    try #require(core.finishSAS(right) == peer.fingerprint)
    try #require(remote.finishSAS(left) == own.fingerprint)
    let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: 60, own: own, allowed: [peer.id: (peer, phone.bundle)])
    let fields: [CBOR] = [.bytes(peer.account), .bytes(peer.root), .bytes(peer.id), .bytes(peer.fingerprint)]
    #expect(throws: MLSError.self) { try FriendDevice(.array(fields)) }
    var list = FriendList(version: 0, devices: [])
    try list.apply(.verify(peer.named("  小林  ")))
    let named = try #require(list.devices.first)
    #expect(named.row == .array(fields + [.text("小林")]))
    // Five items, ending with a six-byte UTF-8 text string.
    #expect(named.row.data.first == 0x85)
    #expect(named.row.data.suffix(7).hexString == "66e5b08fe69e97")
    #expect(named.device.shortFingerprint == String(peer.fingerprint.hexString.prefix(12)))
    let saved = try FriendList.checked(syncCandidate(list, owner: owner), for: owner, previous: nil)
    #expect(saved.list.devices == [named])
    #expect(status.revoked(in: saved.list).isEmpty)
    let match = try #require(status.verified(in: saved.list)[peer.id])
    #expect(match.peer.label == "小林" && match.bundle == phone.bundle)
    try list.apply(.verify(peer.named("林的手机")))
    #expect(list.devices.count == 1 && list.devices.first?.label == "林的手机")
    try list.apply(.remove(named.device))
    #expect(throws: ClientFailure(.identityChanged)) { try list.apply(.rename(named, "林")) }
    #expect(list.devices.isEmpty)
    #expect(FriendDevice.normalizedLabel("   ") == nil)
    #expect(FriendDevice.normalizedLabel("林\n手机") == nil)
    #expect(FriendDevice.normalizedLabel(String(repeating: "🌲", count: 16)) != nil)
    #expect(FriendDevice.normalizedLabel(String(repeating: "🌲", count: 17)) == nil)
}

@Test func memberVolumeUsesFivePercentStepsAndRemembersTheLastAudibleLevel() {
    var value = MemberVolume()
    #expect(value.percent == 100 && value.gain == 1)
    for percent in stride(from: 0, through: 200, by: 5) {
        value.set(Double(percent))
        #expect(value.percent == percent && value.gain == Double(percent) / 100)
    }
    value.set(.greatestFiniteMagnitude)
    #expect(value.gain == 2)
    value.set(137)
    #expect(value.percent == 135)
    for invalid in [Double.nan, .infinity, -.infinity] { value.set(invalid) }
    #expect(value.percent == 135)
    value.set(value.muteTogglePercent)
    #expect(value.isMuted && value.gain == 0)
    value.set(-10)
    value.set(value.muteTogglePercent)
    #expect(value.percent == 135)
    value.set(0)
    value.set(100)
    #expect(value == MemberVolume())
}

@Test func memberPlaybackIsLocalToOneEntryAndRoomPauseTakesPriority() throws {
    func member(_ byte: UInt8, identity: RoomIdentity? = nil) throws -> CallMember {
        let id = Data(repeating: byte, count: 32)
        let row = try RoomMember(.map(["entry_id": .text(id.hexString), "account": .text(id.hexString),
                                       "device": .bytes(id), "admitted": .bool(true)]))
        return CallMember(row, identity: identity ?? .friend(label: "林", fingerprint: id, account: id), participants: [])
    }
    let first = try member(1), second = try member(2), own = try member(3, identity: .own)
    let pending = try member(1, identity: .pending(account: Data(count: 32), needsVerification: false))
    let members = [first, second, own]
    var mix = CallPlayback()
    mix.setVolume(0, for: own.id, in: members)
    mix.setVolume(200, for: pending.id, in: [pending])
    #expect(mix == CallPlayback())
    #expect(mix.volume(for: own) == nil && mix.volume(for: pending) == nil)
    #expect(mix.gain(for: nil) == 0)
    mix.setVolume(155, for: first.id, in: members)
    mix.setVolume(0, for: first.id, in: members)
    #expect(mix.gain(for: first.id) == 0 && mix.gain(for: second.id) == 1)
    mix.retainMembers([pending, second, own])
    mix.setVolume(200, for: first.id, in: [pending, second, own])
    #expect(mix.gain(for: first.id) == 0)
    mix.listening = false
    let restore = try #require(mix.volume(for: first)).muteTogglePercent
    mix.setVolume(restore, for: first.id, in: members)
    mix.setVolume(50, for: second.id, in: members)
    #expect(mix.gain(for: first.id) == 0 && mix.gain(for: second.id) == 0)
    mix.listening = true
    #expect(mix.gain(for: first.id) == 1.55 && mix.gain(for: second.id) == 0.5)
    mix.retainMembers([second, own])
    mix.setVolume(0, for: first.id, in: [second, own])
    #expect(mix.volume(for: first) == MemberVolume())
    #expect(mix.gain(for: second.id) == 0.5)
    mix.retainMembers([])
    #expect(mix == CallPlayback())
}

@Test func confirmedRoomDevicesKeepDistinctTextAndFileAuthors() throws {
    let core = try v6Core(), owner = try v6Device(core), account = try core.newAccount()
    let phone = try account.issueDevice().bundle, laptop = try account.issueDevice().bundle
    let own = try TrustedDevice(owner.bundle, core.verify(owner.bundle))
    let a = try TrustedDevice(phone, core.verify(phone)), b = try TrustedDevice(laptop, core.verify(laptop))
    let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: 60, own: own, allowed: [a.id: (a, phone), b.id: (b, laptop)])
    let local = try MLSClient.randomID()
    func member(_ device: TrustedDevice) throws -> RoomMember {
        try RoomMember(.map(["entry_id": .text(MLSClient.randomID().hexString), "account": .text(device.account.hexString),
                             "device": .bytes(device.id), "admitted": .bool(true), "alias": .text(MLSClient.randomID().hexString)]))
    }
    let first = try member(a), second = try member(b)
    var friends = FriendList(version: 0, devices: [try a.named("小林")])
    let initial = status.verified(in: friends)
    #expect(first.identity(localEntry: local, confirmed: false, trusted: initial) == .pending(account: a.account, needsVerification: false))
    #expect(second.identity(localEntry: local, confirmed: false, trusted: initial) == .pending(account: b.account, needsVerification: true))
    let author = first.identity(localEntry: local, confirmed: true, trusted: initial)
    #expect(author == .friend(label: "小林", fingerprint: a.fingerprint, account: a.account))
    try friends.apply(.verify(b.named("小林")))
    let other = second.identity(localEntry: local, confirmed: true, trusted: status.verified(in: friends))
    #expect(other == .friend(label: "小林", fingerprint: b.fingerprint, account: b.account))
    #expect(author != other && a.shortFingerprint != b.shortFingerprint)
    let audio = [CallMediaParticipant(identity: try #require(first.alias), microphoneEnabled: true, speaking: true)]
    let speaker = CallMember(first, identity: author, participants: audio)
    #expect(speaker.isSpeaking)
    #expect(speaker.audio == nil)
    let report = RoomAudioStatus(microphone: true, listening: true)
    let quiet = CallMember(first, identity: author, participants: [], audio: report)
    #expect(!quiet.isSpeaking && quiet.audio == report)
    let pending = CallMember(second, identity: .pending(account: b.account, needsVerification: true),
                             participants: audio, audio: report)
    #expect(!pending.isSpeaking && pending.audio == nil)
    #expect(!CallMember(second, identity: other, participants: audio).isSpeaking)

    var chat = RoomChat()
    chat.begin(RoomAdmission(roomID: "room", entry: local))
    let sender = first.entry.hexString
    let audience = try RoomAudience(sid: MLSClient.randomID(), session: MLSClient.randomID(), members: [first])
    let file = AttachmentInfo(audience: audience, id: String(repeating: "a", count: 32), roomID: "room", sender: sender,
                              name: "notes.txt", mimeType: "text/plain", size: 1, digest: String(repeating: "0", count: 96), hasThumbnail: false)
    try chat.receive(sender: sender, identity: author, text: "hello", attachment: nil)
    try chat.receive(sender: sender, identity: author, text: "", attachment: file)
    try friends.apply(.rename(a.named("小林"), "林的手机"))
    let renamed = first.identity(localEntry: local, confirmed: true, trusted: status.verified(in: friends))
    #expect(renamed == .friend(label: "林的手机", fingerprint: a.fingerprint, account: a.account))
    #expect(chat.messages.map(\.identity) == [speaker.identity, speaker.identity])
    #expect(chat.messages.last?.attachment == file)
    chat.end()
    #expect(chat.messages.isEmpty)
}
