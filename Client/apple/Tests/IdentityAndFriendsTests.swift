import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func verificationUsesExactInvitationDeviceAndRoomEntries() throws {
    func bytes(_ n: UInt8, _ count: Int = 32) -> Data { Data(repeating: n, count: count) }
    func device(_ n: UInt8) -> TrustedDevice {
        TrustedDevice(account: bytes(n), root: bytes(n, 2592), id: bytes(n + 1), fingerprint: bytes(n, 48))
    }
    let login = UUID()
    func target(_ n: UInt8, entry: UInt8) -> RoomVerification {
        RoomVerification(login: login, roomID: "friends", session: bytes(9), localEntry: bytes(8),
                         peerEntry: bytes(entry), own: device(10), peer: device(n))
    }
    func invite(_ target: RoomVerification, _ id: UInt8) throws -> FriendInvitation {
        let peer = target.peer
        return try FriendInvitation(.map(["id": .bytes(bytes(id)), "account": .bytes(peer.account),
                                  "device": .bytes(peer.id), "fingerprint": .bytes(peer.fingerprint),
                                  "room_context": target.incoming.wire]))
    }
    let a = target(1, entry: 1), b = target(3, entry: 2), other = target(5, entry: 3)
    let moved = target(3, entry: 4)
    let invites = try [invite(other, 5), invite(b, 6), invite(b, 7), invite(moved, 8)]
    let room = VerificationOptions(targets: [a, b], invitations: invites)
    #expect(room.deviceCount == 2 && room.incoming.map(\.invitationID) == [bytes(6), bytes(7)])
    #expect(room.outgoing == [.init(room: a)])
    let expired = VerificationOptions(targets: [a, b], invitations: [])
    #expect(expired.incoming.isEmpty && expired.outgoing.count == 2)
    let rejoined = VerificationOptions(targets: [moved], invitations: invites)
    #expect(!rejoined.requests.contains(room.incoming[0]) && rejoined.requests.count == 1)
    #expect(room.singleInvitation == nil && expired.singleInvitation == nil)
    #expect(rejoined.singleInvitation?.invitationID == bytes(8))
    let request = VerificationOptions.Request(room: b)
    let ambiguous = VerificationOptions.Conflict(request, invitations: invites)
    #expect(ambiguous.matches.count == 2 && ambiguous.continuation == nil)
    let one = try #require(VerificationOptions.Conflict(request, invitations: [invites[0], invites[1], invites[3]]).continuation)
    #expect(one.invitationID == bytes(6) && one.pin == request.pin)
    #expect(one.accepting(invites[2]) == nil && one.accepting(invites[3]) == nil)
    #expect(room.requests.filter { $0.room.peerEntry == b.peerEntry } == room.incoming)
    #expect(!expired.requests.contains(room.incoming[0]))
    #expect(throws: MLSError.self) {
        try FriendInvitation(.map(["id": .bytes(bytes(1)), "account": .bytes(b.peer.account),
                                   "device": .bytes(b.peer.id), "fingerprint": .bytes(bytes(2, 48)),
                                   "room_context": b.incoming.wire]))
    }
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
    for pin in [PeerPin(expected), try PeerPin(account: actual.account, device: actual.id, fingerprint: lastByte)] {
        let me = try TrustedDevice(own.bundle, core.verify(own.bundle))
        let peer = TrustedDevice(account: pin.account, root: actual.root, id: pin.device, fingerprint: pin.fingerprint)
        let session = try MLSClient.randomID(), from = try MLSClient.randomID(), to = try MLSClient.randomID()
        let context = SASRoomContext(room: "friends", session: session, from: accepting ? to : from, to: accepting ? from : to,
                                     fromHash: accepting ? peer.fingerprint : me.fingerprint,
                                     toHash: accepting ? me.fingerprint : peer.fingerprint)
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, fields, _ in
            switch path {
            case "/sas/open":
                try #require(!accepting && fields == .map(["target": .bytes(pin.account), "target_device": .bytes(pin.device), "room_context": context.wire]))
                return (200, .bytes(id))
            case "/sas/join":
                try #require(accepting && fields == .map(["id": .bytes(id), "room_context": context.wire]))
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
        let target = RoomVerification(login: api.loginID, roomID: "friends", session: session,
                                      localEntry: from, peerEntry: to, own: me, peer: peer)
        let request = VerificationOptions.Request(room: target, invitationID: accepting ? id : nil)
        let exchange = try await DevicePairingSession.verifyFriend(api, own: own, request: request)
        exchange.peerBundle = phone
        await #expect(throws: ClientFailure(.identityChanged)) { try await exchange.exchange() }
        #expect(exchange.phase == .cancelled && exchange.friend == nil && exchange.code == nil)
    }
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
    let pending = try member(1, identity: .pending(account: Data(count: 32)))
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
    mix.playbackPercent = 200
    #expect(mix.gain(for: first.id) == 3.1 && mix.gain(for: second.id) == 1)
    mix.playbackPercent = 0
    #expect(mix.listening && mix.gain(for: first.id) == 0 && mix.volume(for: first)?.percent == 155)
    mix.playbackPercent = 100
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
    let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: .max, own: own,
                                      allowed: [a.id: (a, phone), b.id: (b, laptop)])
    let local = try MLSClient.randomID()
    func member(_ device: TrustedDevice) throws -> RoomMember {
        try RoomMember(.map(["entry_id": .text(MLSClient.randomID().hexString), "account": .text(device.account.hexString),
                             "device": .bytes(device.id), "admitted": .bool(true), "alias": .text(MLSClient.randomID().hexString)]))
    }
    let first = try member(a), second = try member(b)
    var book = TrustBook()
    func trust(removed: [Data: Data] = [:]) -> RoomTrust {
        let friends = book.friends(identities: status.identities, removed: removed)
        return RoomTrust(status, friends: friends, pins: book, expires: .now + .seconds(60))
    }
    // An unrelated device in the directory does not make this a new device.
    try book.pin([b])
    let stranger = trust().identity(for: second, localEntry: local, pinned: laptop, name: "Public")
    #expect(stranger == .guest(name: "Public", fingerprint: b.fingerprint, account: b.account, newDevice: false))
    try book.pin([a])
    let additional = trust().identity(for: second, localEntry: local, pinned: laptop, name: "Public")
    #expect(additional == .guest(name: "Public", fingerprint: b.fingerprint, account: b.account, newDevice: true))
    try book.verify(a.named("小林"), previousLabel: nil)
    let initial = trust()
    #expect(initial.identity(for: first, localEntry: local, pinned: nil, name: nil) == .pending(account: a.account))
    #expect(initial.identity(for: second, localEntry: local, pinned: phone, name: nil) == .pending(account: b.account))
    #expect(initial.identity(for: second, localEntry: local, pinned: laptop, name: "Public") == additional)
    let author = initial.identity(for: first, localEntry: local, pinned: phone, name: nil)
    #expect(author == .friend(label: "小林", fingerprint: a.fingerprint, account: a.account))
    try book.verify(b.named("小林"), previousLabel: "小林")
    let other = trust().identity(for: second, localEntry: local, pinned: laptop, name: "Public")
    let removed = trust(removed: [b.id: b.fingerprint])
    #expect(removed.identity(for: second, localEntry: local, pinned: laptop, name: "Public") == additional)
    #expect(other == .friend(label: "小林", fingerprint: b.fingerprint, account: b.account))
    #expect(author != other && a.shortFingerprint != b.shortFingerprint)
    let audio = [CallMediaParticipant(identity: try #require(first.alias), microphoneEnabled: true, speaking: true)]
    let speaker = CallMember(first, identity: author, participants: audio)
    #expect(speaker.isSpeaking)
    #expect(speaker.audio == nil)
    let report = RoomAudioStatus(microphone: true, listening: true)
    let expiry = ContinuousClock.now + .seconds(1)
    let quiet = CallMember(first, identity: author, participants: [], audio: report, expires: expiry)
    #expect(!quiet.isSpeaking && quiet.audio(at: expiry - .nanoseconds(1)) == report)
    #expect(quiet.audio(at: expiry) == nil)
    #expect(CallMember(first, identity: author, participants: audio, audio: report).audio == nil)
    #expect(CallMember(first, identity: .own, participants: [], audio: report).audio == report)
    let pending = CallMember(second, identity: .pending(account: b.account),
                             participants: audio, audio: report, expires: expiry)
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
    try book.rename(a.named("小林"), to: "林的手机")
    let renamed = trust().identity(for: first, localEntry: local, pinned: phone, name: nil)
    #expect(renamed == .friend(label: "林的手机", fingerprint: a.fingerprint, account: a.account))
    #expect(chat.messages.map(\.identity) == [speaker.identity, speaker.identity])
    #expect(chat.messages.last?.attachment == file)
    try chat.receive(sender: second.entry.hexString, identity: additional, text: "hi", attachment: nil)
    #expect(chat.messages.last?.identity.isNewDevice == true && chat.messages.last?.identity.label == "Public")
    chat.end()
    #expect(chat.messages.isEmpty)
}
