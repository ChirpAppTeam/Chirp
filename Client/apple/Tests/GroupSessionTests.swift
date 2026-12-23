@testable import ChirpMLS
import Combine
import Foundation
import Observation
import Synchronization
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
import AVFoundation
import ChirpVoiceAdapter
import LiveKit
#endif

private func startPairRound(_ a: MLSClient, _ alice: LocalDevice, _ x: Data,
                         _ b: MLSClient, _ bob: LocalDevice, _ y: Data, _ id: Data, handshake: Bool = true, base: Data? = nil) throws {
    let members = try [(x, a.verify(alice.bundle)), (y, b.verify(bob.bundle))]
    for c in [a,b] {
        try c.authorize(until: .now + .seconds(120))
        try c.startRound(id, members: members, kind: base == nil ? "add" : "rotate", base: base, revision: 3)
    }
    guard handshake else { return }
    let first = try a.verify(alice.bundle).id.lexicographicallyPrecedes(b.verify(bob.bundle).id)
    let (i, r, own, peer, local, remote) = first ? (a, b, alice, bob, x, y) : (b, a, bob, alice, y, x)
    let one = try i.startPair(remote, round: id, peer: peer.bundle, keys: own.keys)
    let two = try r.replyPair(local, round: id, peer: own.bundle, keys: peer.keys, first: one)
    let three = try i.finishPair(remote, round: id, flight: two)
    #expect(try r.finishPair(local, round: id, flight: three).isEmpty)
}

private func buildPairRound(_ a: MLSClient, _ b: MLSClient, creator x: Data, id: Data) throws -> (hash: Data, toA: Data, toB: Data, boxesA: CBOR, boxesB: CBOR) {
    let left = try a.prepare(round: id, creator: x), right = try b.prepare(round: id, creator: x)
    let offers = try CBOR.array([.decode(left.offer), .decode(right.offer)])
    let ca = try a.consent(round: id, offers: offers), cb = try b.consent(round: id, offers: offers)
    let created = try a.build(round: id, consents: cb, input: CBOR.array([.bytes(right.package)]).data)
    let joined = try b.build(round: id, consents: ca, input: created.welcome)
    #expect(created.hash == joined.hash)
    try a.setTrust(round: id, mask: 2)
    try b.setTrust(round: id, mask: 1)
    return try (created.hash, joined.ready, created.ready, b.trustReady(round: id), a.trustReady(round: id))
}

@Test func audioReportsShareOnlyMicrophoneAndListeningSwitches() {
    let states: [UInt8: RoomAudioStatus] = [
        1: .init(microphone: false, listening: false),
        2: .init(microphone: true, listening: false),
        3: .init(microphone: false, listening: true),
        4: .init(microphone: true, listening: true),
    ]
    for (code, status) in states {
        #expect(status.code == code)
        #expect(RoomAudioStatus(code: code) == status)
    }
    #expect(RoomAudioStatus(code: 0) == nil)
    #expect(RoomAudioStatus(code: 11) == nil)
}

@Test func rejectsOldRouteCodes() {
    for code in UInt8(5)...255 { #expect(RoomAudioStatus(code: code) == nil) }
}

@Test func quickOutputOnlySwitchesBetweenAvailableBuiltInRoutes() {
    var devices = CallAudioSnapshot()
    devices.route = .speaker
    #expect(devices.alternateBuiltInOutput == nil)
    devices.supportsReceiver = true
    #expect(devices.alternateBuiltInOutput == .receiver)
    devices.route = .receiver
    #expect(devices.alternateBuiltInOutput == .speaker)
    devices.route = .bluetooth
    #expect(devices.alternateBuiltInOutput == nil)
}

@Test func roomJoinRotationAndDeparture() throws {
    let a = try v6Core(), b = try v6Core()
    let alice = try v6Device(a), bob = try v6Device(b)
    let x = Data(repeating: 1, count: 32), y = Data(repeating: 2, count: 32)
    let roomID = "Study_2-East", session = try MLSClient.randomID()
    func soloRound(rebuild: Bool = false) throws -> (id: Data, hash: Data) {
        let id = try MLSClient.randomID()
        try a.authorize(until: .now + .seconds(120))
        try a.startRound(id, members: [(x, a.verify(alice.bundle))], kind: rebuild ? "rebuild" : "first",
                         base: nil, revision: rebuild ? 4 : 2)
        let offer = try a.prepare(round: id, creator: x)
        let consent = try a.consent(round: id, offers: .array([.decode(offer.offer)]))
        let built = try a.build(round: id, consents: consent, input: CBOR.array([]).data)
        try a.setTrust(round: id, mask: 0)
        #expect(try a.trustReady(round: id) == .array([]))
        try a.verifyReady(round: id, hash: built.hash, tags: built.ready, trustBoxes: .array([]))
        try a.checkTrust(round: id)
        try a.activate(round: id, hash: built.hash, tags: built.ready)
        return (id, built.hash)
    }

    try a.enterRoom(roomID: roomID, session: session, entry: x, own: alice.bundle)
    let solo = try soloRound()
    let voice = try a.mediaSession()
    voice.restrict(microphone: true, listening: true)
    let tx = try voice.bind(entry: x, transmit: true)
    var rx: NativeVoiceTrack?
    var previous = solo.hash
    var previousID = solo.id
    try b.enterRoom(roomID: roomID, session: session, entry: y, own: bob.bundle)
    for index in 0..<2 {
        let id = try MLSClient.randomID()
        try startPairRound(a, alice, x, b, bob, y, id, handshake: index == 0, base: index == 0 ? nil : previousID)
        let round = try buildPairRound(a, b, creator: x, id: id)
        let challenges = try index == 1 ? [a.rotationChallenge(round: id), b.rotationChallenge(round: id)] : []
        try a.verifyReady(round: id, hash: round.hash, tags: round.toA, trustBoxes: round.boxesA)
        try b.verifyReady(round: id, hash: round.hash, tags: round.toB, trustBoxes: round.boxesB)
        for core in [a,b] { try core.checkTrust(round: id) }
        let boxes = try challenges.isEmpty ? [] : [a,b].map { try $0.rotationReport(round: id, challenges: challenges, state: 0) }
        func activate(_ i: Int, grace: ContinuousClock.Instant = .now) throws {
            let core = i == 0 ? a : b, tags = i == 0 ? round.toA : round.toB
            if challenges.isEmpty {
                try core.activate(round: id, hash: round.hash, tags: tags, graceUntil: grace)
            } else {
                let decision = try core.activateRotation(round: id, hash: round.hash, tags: tags, graceUntil: grace) { _ in
                    .array([.bytes(i == 0 ? x : y), .bytes(challenges[i]), boxes[1-i],
                            .null, .uint(1), .uint(1), .uint(0), .uint(3000), .uint(1)])
                }
                #expect(try decision.items[0] == .uint(0))
            }
        }
        if index == 0 {
            let permit = try a.beginPermit(round: solo.id, state: 0)
            #expect(permit.boxes == .array([]))
            _ = try a.finishPermit(round: solo.id, ticket: permit.ticket, ttl: 3000, refresh: 1000, boxes: .array([]), trustBoxes: .array([]))
            let old = try a.sealText("solo")
            #expect(throws: MLSError.self) { try b.openChat(old, from: x) }
            #expect(throws: MLSError.self) { try b.sealText("early") }
            for core in [a, b] {
                #expect(throws: MLSError.self) { try core.beginPermit(round: id, state: 0) }
            }
        }
        let sample = Data([248, UInt8(index)])
        guard case let .frame(oldFrame, oldValid) = tx.process(sample, capturedRound: previousID), oldValid() else { throw MLSError.rejected }
        let outstanding = try a.beginPermit(round: previousID, state: 0)
        let deadline = ContinuousClock.now + .seconds(1)
        try activate(0, grace: deadline)
        #expect(!oldValid() && !tx.permitted)
        if case .frame = tx.process(sample, capturedRound: id) { Issue.record("Sent before the new permit") }
        try activate(1, grace: index == 0 ? .now : deadline)
        if index == 0 {
            let listener = try b.mediaSession()
            listener.restrict(microphone: false, listening: true)
            rx = try listener.bind(entry: x, transmit: false)
        }
        let track = try #require(rx)
        #expect(track.permitted == (index == 1))
        for core in [a, b] {
            let p = try core.beginPermit(round: id, state: 0)
            #expect(p.boxes == .array([.null]))
            if core === a {
                #expect(throws: MLSError.self) {
                    try a.finishPermit(round: previousID, ticket: outstanding.ticket, ttl: 3000, refresh: 1000, boxes: outstanding.boxes, trustBoxes: outstanding.trustBoxes)
                }
                #expect(throws: MLSError.self) {
                    try a.finishPermit(round: id, ticket: outstanding.ticket, ttl: 3000, refresh: 1000, boxes: p.boxes, trustBoxes: p.trustBoxes)
                }
            }
            _ = try core.finishPermit(round: id, ticket: p.ticket, ttl: 3000, refresh: 1000, boxes: .array([.null]), trustBoxes: .array([.null]))
        }
        if case let .frame(data, valid) = track.process(oldFrame) {
            #expect(index == 1 && data == sample && valid())
        } else {
            #expect(index == 0)
        }
        guard case let .frame(fresh, send) = tx.process(sample, capturedRound: id), send(),
              case let .frame(data, play) = track.process(fresh), play() else { throw MLSError.rejected }
        #expect(data == sample && !oldValid())
        #expect(round.hash != previous)
        previous = round.hash
        previousID = id
        let message = try b.sealText("hello")
        let opened = try a.openChat(message, from: y)
        #expect(!opened.file && opened.body == Data("hello".utf8))
    }
    b.leaveRoom()
    try a.removePeer(y)
    #expect(!tx.permitted && rx?.permitted == false)
    #expect(throws: MLSError.self) { try a.sealText("after removal") }
    #expect(try soloRound(rebuild: true).hash != previous)
    a.leaveRoom()
}

// Exercise the Apple descriptor on both sides of the Rust chat boundary.
// Read the encrypted file locally in place of the HTTP transfer.
@Test func roomChatDeliversKeysForEmptyAndMultiRecordFiles() throws {
    let a = try v6Core(), b = try v6Core()
    let alice = try v6Device(a), bob = try v6Device(b)
    let x = Data(repeating: 1, count: 32), y = Data(repeating: 2, count: 32)
    let room = "Study_2-East", session = try MLSClient.randomID()
    try a.enterRoom(roomID: room, session: session, entry: x, own: alice.bundle)
    try b.enterRoom(roomID: room, session: session, entry: y, own: bob.bundle)
    let id = try MLSClient.randomID()
    try startPairRound(a, alice, x, b, bob, y, id)
    let round = try buildPairRound(a, b, creator: x, id: id)
    try a.verifyReady(round: id, hash: round.hash, tags: round.toA, trustBoxes: round.boxesA)
    try b.verifyReady(round: id, hash: round.hash, tags: round.toB, trustBoxes: round.boxesB)
    for core in [a,b] { try core.checkTrust(round: id) }
    try a.activate(round: id, hash: round.hash, tags: round.toA)
    try b.activate(round: id, hash: round.hash, tags: round.toB)

    let members = try [(x, alice), (y, bob)].map { entry, device in
        try RoomMember(.map(["entry_id": .text(entry.hexString), "account": .text(device.bundle.account.hexString),
                             "device": .bytes(a.verify(device.bundle).id), "admitted": .bool(true)]))
    }
    let audience = RoomAudience(sid: b.sid, session: session, members: members)
    let recipientView = RoomAudience(sid: a.sid, session: session, members: members)
    let admission = RoomAdmission(roomID: room, entry: y)
    var chat = RoomChat()
    chat.begin(admission)
    chat.isReady = true

    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache"))
    let sender = try cache.begin(), receiver = try cache.begin()
    defer { cache.end(sender); cache.end(receiver) }
    let source = root.appendingPathComponent("资料.bin")
    for plain in [Data(), Data(repeating: 0x5a, count: 256 * 1024) + Data([0x01])] {
        try plain.write(to: source)
        let file = try RoomAttachmentController.prepareFile(source: source, lease: sender, admission: admission, context: audience)
        let (id, packet) = try chat.prepare(core: b, file: file)
        var opened = try a.openChat(packet, from: y)
        defer { opened.body.resetBytes(in: opened.body.indices) }
        try #require(opened.file)
        var received = try AttachmentDescriptor(packet: opened.body, audience: recipientView, room: room, sender: y.hexString)
        defer { received.clearKey() }
        #expect(received.info == file.info)
        let failure = try AttachmentLease.receive(received, in: receiver, existing: [:])
        try #require(failure == nil)
        let ciphertext = try sender.url(received.info.id)
        let size = try ciphertext.resourceValues(forKeys: [.fileSizeKey]).fileSize
        #expect(size == plain.count + (plain.isEmpty ? 16 : 32))
        var recovered = Data()
        try AttachmentCrypto.decrypt(info: received.info, lease: receiver, source: ciphertext) {
            recovered.append($0)
        }
        #expect(recovered == plain)
        chat.finish(id, succeeded: true)
    }

    // A local cache that cannot open must not cost the next message from this sender.
    // Use a regular temporary file where the cache needs a directory.
    let unavailable = AttachmentCache(directory: source)
    let missingLease: AttachmentLease?
    do { missingLease = try unavailable.begin() }
    catch let failure as ClientFailure where failure == ClientFailure(.attachmentCacheFailed) { missingLease = nil }
    try #require(missingLease == nil)
    try Data("file".utf8).write(to: source)
    let file = try RoomAttachmentController.prepareFile(source: source, lease: sender, admission: admission, context: audience)
    let (missedID, packet) = try chat.prepare(core: b, file: file)
    do {
        var opened = try a.openChat(packet, from: y)
        defer { opened.body.resetBytes(in: opened.body.indices) }
        try #require(opened.file)
        var descriptor = try AttachmentDescriptor(packet: opened.body, audience: recipientView, room: room, sender: y.hexString)
        defer { descriptor.clearKey() }
        let failure = try AttachmentLease.receive(descriptor, in: missingLease, existing: [:])
        #expect(failure == .attachmentMissedCache)
    }
    chat.finish(missedID, succeeded: true)

    chat.setDraft("still here", entryID: admission.entryID)
    let (textID, textPacket) = try chat.prepare(core: b)
    let next = try a.openChat(textPacket, from: y)
    #expect(!next.file && next.body == Data("still here".utf8))
    chat.finish(textID, succeeded: true)
    #expect(chat.unreadCount == 0)
}

@Test func twoDevicesRequirePairwiseConsentAndReadyBeforeChatAndVoice() throws {
    let a = try v6Core(), b = try v6Core()
    let alice = try v6Device(a), bob = try v6Device(b)
    let x = Data(repeating: 1, count: 32), y = Data(repeating: 2, count: 32), session = try MLSClient.randomID()
    try a.enterRoom(roomID: "friends", session: session, entry: x, own: alice.bundle)
    try b.enterRoom(roomID: "friends", session: session, entry: y, own: bob.bundle)
    let rejected = try MLSClient.randomID()
    try startPairRound(a, alice, x, b, bob, y, rejected)
    let bad = try buildPairRound(a, b, creator: x, id: rejected)
    #expect(throws: MLSError.self) { try a.verifyReady(round: rejected, hash: bad.hash, tags: Data(count: 32), trustBoxes: bad.boxesA) }
    #expect(throws: MLSError.self) { try a.verifyReady(round: rejected, hash: bad.hash, tags: bad.toA, trustBoxes: bad.boxesA) }
    try b.verifyReady(round: rejected, hash: bad.hash, tags: bad.toB, trustBoxes: bad.boxesB)
    try b.checkTrust(round: rejected)
    #expect(throws: MLSError.self) { try b.activate(round: rejected, hash: bad.hash, tags: Data(count: 31)) }
    #expect(throws: MLSError.self) { try b.activate(round: rejected, hash: bad.hash, tags: bad.toB) }
    var previous: Data?, priorRound: Data?
    for _ in 0..<2 {
        let id = try MLSClient.randomID()
        try startPairRound(a, alice, x, b, bob, y, id, handshake: false, base: priorRound)
        let round = try buildPairRound(a, b, creator: x, id: id)
        #expect(round.hash.count == 48 && round.hash != previous)
        #expect(throws: MLSError.self) { try a.beginPermit(round: id, state: 0) }
        let challenges = try priorRound != nil ? [a.rotationChallenge(round: id), b.rotationChallenge(round: id)] : []
        try a.verifyReady(round: id, hash: round.hash, tags: round.toA, trustBoxes: round.boxesA)
        try b.verifyReady(round: id, hash: round.hash, tags: round.toB, trustBoxes: round.boxesB)
        for core in [a,b] { try core.checkTrust(round: id) }
        let boxes = try challenges.isEmpty ? [] : [a,b].map { try $0.rotationReport(round: id, challenges: challenges, state: 0) }
        func activate(_ i: Int, grace: ContinuousClock.Instant = .now) throws {
            let core = i == 0 ? a : b, tags = i == 0 ? round.toA : round.toB
            if challenges.isEmpty {
                try core.activate(round: id, hash: round.hash, tags: tags, graceUntil: grace)
            } else {
                let decision = try core.activateRotation(round: id, hash: round.hash, tags: tags, graceUntil: grace) { _ in
                    .array([.bytes(i == 0 ? x : y), .bytes(challenges[i]), boxes[1-i],
                            .null, .uint(1), .uint(1), .uint(0), .uint(3000), .uint(1)])
                }
                #expect(try decision.items[0] == .uint(0))
            }
        }
        try activate(0)
        try activate(1)
        previous = round.hash
        priorRound = id
        for core in [a,b] {
            let request = try core.beginPermit(round: id, state: 0)
            #expect(request.boxes == .array([.null]))
            _ = try core.finishPermit(round: id, ticket: request.ticket, ttl: 3000, refresh: 1000, boxes: .array([.null]), trustBoxes: .array([.null]))
        }
        let probe = try b.beginPermit(round: id, state: 0)
        let first = try a.beginPermit(round: id, state: 0)
        let initial = try a.finishPermit(round: id, ticket: first.ticket, ttl: 3000, refresh: 1000, boxes: probe.boxes, trustBoxes: probe.trustBoxes)
        #expect(initial[0] == nil)
        for code in UInt8(5)...10 {
            #expect(throws: MLSError.invalid) { try a.beginPermit(round: id, state: code) }
        }
        let status = try a.beginPermit(round: id, state: 4)
        var damagedBox = try status.boxes.items[0].blob
        #expect(damagedBox.count == 37)
        damagedBox[damagedBox.startIndex + 8] ^= 1
        let bad = try b.finishPermit(round: id, ticket: probe.ticket, ttl: 3000, refresh: 1000, boxes: .array([.bytes(damagedBox)]), trustBoxes: .array([.null]))
        #expect(bad[0] == nil)
        let retry = try b.beginPermit(round: id, state: 0)
        let opened = try #require(b.finishPermit(round: id, ticket: retry.ticket, ttl: 3000, refresh: 1000, boxes: status.boxes, trustBoxes: status.trustBoxes)[0])
        #expect(opened.state == 4 && opened.expires > .now && opened.expires <= .now + .seconds(5))
        #expect(throws: MLSError.self) { try b.finishPermit(round: id, ticket: retry.ticket, ttl: 3000, refresh: 1000, boxes: status.boxes, trustBoxes: status.trustBoxes) }
        let sender = try a.mediaSession(), receiver = try b.mediaSession()
        sender.restrict(microphone: true, listening: true)
        receiver.restrict(microphone: false, listening: true)
        let tx = try sender.bind(entry: x, transmit: true), rx = try receiver.bind(entry: x, transmit: false)
        guard case let .frame(wire, send) = tx.process(Data([248]), capturedRound: id), send(),
              case let .frame(audio, play) = rx.process(wire), play() else { throw MLSError.rejected }
        #expect(wire.count == 31 && audio == Data([248]))
        if case .frame = rx.process(wire) { Issue.record("replay delivered") }
        let message = try a.sealText("端到端 🌲")
        var damaged = message
        damaged[damaged.count - 1] ^= 1
        #expect(throws: MLSError.self) { try b.openChat(damaged, from: x) }
        #expect(throws: MLSError.self) { try b.openChat(message, from: y) }
        let plain = try b.openChat(message, from: x)
        #expect(!plain.file && plain.body == Data("端到端 🌲".utf8))
        #expect(throws: MLSError.self) { try b.openChat(message, from: x) }
    }
    try a.removePeer(y)
    #expect(throws: MLSError.self) { try a.mediaSession().bind(entry: y, transmit: false) }
    b.leaveRoom()
    #expect(throws: MLSError.self) { try b.sealText("closed") }
}

@Test func roomSnapshotsSeparateFormalWaitingAndTargetIdentities() throws {
    let x = Data(repeating: 1, count: 32), y = Data(repeating: 2, count: 32)
    let z = Data(repeating: 3, count: 32)
    func member(_ entry: Data, _ device: Data, admitted: Bool = true, alias: String? = nil,
                platform: String? = nil) -> CBOR {
        var row: [String: CBOR] = ["entry_id": .text(entry.hexString), "account": .text(entry.hexString),
                                   "device": .bytes(device), "admitted": .bool(admitted)]
        row["alias"] = alias.map(CBOR.text)
        row["platform"] = platform.map(CBOR.text)
        return .map(row)
    }
    let a = member(x, x), b = member(y, y)
    func request(_ peers: [Data]) throws -> CBOR {
        guard case .map(var row) = member(z, z, admitted: false) else { throw MLSError.invalid }
        row["status"] = .text("checking")
        row["pairs"] = .array(peers.map { .map(["peer": .text($0.hexString)]) })
        row["expires_in_ms"] = .uint(1000)
        row["expiring"] = .bool(true)
        return .map(row)
    }
    let d = try request([x, y])
    var fields: [String: CBOR] = ["voice_profile": .text("chirp-voice-tree-v2"), "session": .bytes(x),
                                  "roster_revision": .uint(1), "members": .array([a, b]), "waiting": .array([d])]
    func snapshot(_ key: String, _ replacement: CBOR?) throws -> GroupSnapshot {
        var changed = fields
        changed[key] = replacement
        return try GroupSnapshot(.map(changed))
    }
    let waiting = try GroupSnapshot(.map(fields))
    #expect(try !waiting.recipient(z).admitted)
    #expect(waiting.active.isEmpty && waiting.target.isEmpty)
    #expect(throws: MLSError.self) { try snapshot("voice_profile", nil) }
    #expect(throws: MLSError.self) { try snapshot("voice_profile", .text("unknown")) }
    #expect(throws: MLSError.self) { try snapshot("roster_revision", .uint(0)) }
    #expect(throws: MLSError.self) { try snapshot("waiting", nil) }
    #expect(throws: MLSError.self) { try snapshot("waiting", .array([a])) }
    #expect(throws: MLSError.self) { try snapshot("members", .array([b, a])) }
    #expect(throws: MLSError.self) { try snapshot("members", .array([a, member(y, x)])) }
    #expect(throws: MLSError.self) { try snapshot("members", .array([member(x, z)])) }
    #expect(throws: MLSError.self) { try snapshot("members", .array([member(x, x, alias: y.hexString), b])).recipient(z) }
    for platform in ["windows", "android", "macos", "ios", "unknown", ""] {
        let visible = try snapshot("members", .array([member(x, x, platform: platform), b]))
        #expect(visible.members.first?.platform == TrustBook.platform(platform))
        #expect(throws: MLSError.rejected) { try visible.recipient(z) }
        #expect(throws: MLSError.invalid) { try RoomMember(member(z, z, admitted: false, platform: platform)) }
    }
    #expect(throws: MLSError.self) { try snapshot("creator", .text(x.hexString)) }
    #expect(throws: MLSError.self) { try snapshot("old_receive_ms", .uint(1)) }

    #expect(throws: MLSError.self) { try waiting.recipient(x) }
    #expect(throws: MLSError.self) { try snapshot("waiting", .array([request([y, x])])).recipient(z) }
    #expect(throws: MLSError.self) { try snapshot("waiting", .array([request([x, x])])).recipient(z) }
    #expect(throws: MLSError.self) { try snapshot("waiting", .array([request([x])])).recipient(z) }
    fields["waiting"] = .array([try request([x])])
    fields["active"] = .text(x.hexString)
    fields["hash"] = .bytes(Data(count: 48))
    fields["candidate"] = .text(y.hexString)
    fields["candidate_kind"] = .text("rotate")
    fields["base"] = fields["active"]
    fields["creator"] = .text(x.hexString)
    fields["target"] = .array([.text(x.hexString), .text(y.hexString)])
    let rotating = try GroupSnapshot(.map(fields))
    #expect(try rotating.recipient(x).admitted)
    #expect(rotating.target == rotating.members && rotating.reservations.count == 1)
    #expect(throws: MLSError.self) { try rotating.recipient(z) }
    #expect(throws: MLSError.self) { try snapshot("old_receive_ms", .uint(1001)) }
    #expect(throws: MLSError.self) { try snapshot("base", nil) }
    #expect(throws: MLSError.self) { try snapshot("base", .text(z.hexString)) }
    #expect(throws: MLSError.self) { try snapshot("target", .array([.text(x.hexString), .text(z.hexString)])) }
    #expect(throws: MLSError.self) { try snapshot("target", .array([.text(y.hexString), .text(x.hexString)])) }
    #expect(throws: MLSError.self) { try snapshot("hash", nil) }
}

@MainActor @Test func signalRequiresHeadersAndPreservesFramingAcrossReads() async throws {
    var ended = 0
    let signal = RoomSignal(id: 1) { ended += 1 }
    #expect(throws: MLSError.self) { try signal.receive(Data([0])) }
    signal.ready = true
    try signal.receive(Data([0, 0]))
    try signal.receive(Data([0, 2, 1]))
    try signal.receive(Data([2, 0, 0, 0, 1, 3]))
    var records = signal.messages.makeAsyncIterator()
    let first = try await records.next(), second = try await records.next()
    #expect(first == Data([1, 2]) && second == Data([3]))
    signal.finish(CancellationError())
    signal.finish(CancellationError())
    #expect(ended == 1 && !signal.ready)
    #expect(throws: MLSError.self) { try signal.receive(Data([0])) }
    do {
        _ = try await records.next()
        Issue.record("The signal stream must propagate cancellation")
    } catch is CancellationError {}
}

@MainActor @Test func signalRejectsInvalidLengthsAndQueueOverflow() throws {
    for length in [Data(count: 4), Data([0, 4, 0, 1]), Data(repeating: 255, count: 4)] {
        let s = RoomSignal(id: 3) {}
        s.ready = true
        #expect(throws: MLSError.self) { try s.receive(length) }
    }
    let s = RoomSignal(id: 5) {}
    s.ready = true
    for _ in 0..<32 { try s.receive(Data([0, 0, 0, 1, 1])) }
    #expect(throws: MLSError.self) { try s.receive(Data([0, 0, 0, 1, 2])) }
}

#if DEBUG
// Relay only public protocol messages. Each GroupSession has its own real Rust
// context, checks all consent and ready rows, and waits for the ordered switch.
@MainActor private final class RoomRelay {
    let session = Data(repeating: 81, count: 32)
    private var devices = [String: TrustedDevice]()
    private var trusted = [Data: VerifiedFriend]()
    var known = TrustBook()
    var unverified = Set<Data>()
    private var streams = [String: (deliver: (CBOR) throws -> Void, end: AsyncStream<Void>.Continuation)]()
    private var waiting = Set<String>()
    private var selected: String?
    private var roster: [String] { (Array(admitted) + [selected].compactMap { $0 }).sorted() }
    private var kind: String { admitted.isEmpty ? "first" : selected != nil ? "add" : active.isEmpty ? "rebuild" : "rotate" }
    var intercept: ((String, CBOR, String) async throws -> (Int, CBOR)?)?
    private(set) var permits = [String: [String]]()
    private(set) var aborted = [String]()
    private(set) var decisions = [String: CBOR]()
    private var pendingHash = Data()
    var missing = Set<String>()
    var answers = [String: (member: TrustResult, applicant: TrustResult)]()
    var expiresIn: UInt64 = 300_000
    var report: ((CBOR) async throws -> (Int, CBOR))?
    private(set) var reports = [CBOR]()
    private(set) var chatRounds = [String]()
    var chatReply: (() async -> (Int, CBOR))?
    var files: ((String, CBOR) throws -> (Int, CBOR))?
    private(set) var heartbeats = [String: Int]()
    var leave: ((CBOR) async throws -> (Int, CBOR))?
    private var admitted = Set<String>()
    private var revision: UInt64 = 1
    private var active = "", candidate = ""
    private var hash = Data()
    private var offers = [String: CBOR](), consents = [String: Data](), ready = [String: Data]()
    private var trustReady = [String: [CBOR]]()
    private var trustReports = [String: [String: CBOR]]()
    private var challenges = [String: CBOR]()
    private var rotations = [String: [CBOR]]()
    var firstGrant = true
    private var welcome: Data?
    private(set) var accepted = Set<String>()
    private var verifying: Bool { !hold && !candidate.isEmpty && ready.count == roster.count }
    var hold = false
    var delayDecision = false
    private(set) var decisionPending = false
    private var base = ""
    var mismatchQueryHash = false
    var offerFailure: ClientFailure?
    var readyFailure: ClientFailure?
    var delayOffer = false
    private(set) var delayed: CheckedContinuation<(Int, CBOR), Never>?
    var ttl: UInt64 = 3000
    private var audio = [String: (boxes: [String: CBOR], expires: ContinuousClock.Instant)]()
    private(set) var attempts = [String: Int]()
    private(set) var pairs = [[String]: [UInt64]]()
    var holdFlight: UInt64?
    private var lastPair: (peer: String, event: CBOR)?
    private(set) var groups = [GroupSession]()

    func trust(_ id: String, missing: Set<Data> = [], unavailable: Set<Data> = [],
               expires: ContinuousClock.Instant = .now + .seconds(120)) throws -> RoomTrust {
        let own = try #require(devices[id]), core = try v6Core()
        let allowed = trusted.filter { !unavailable.contains($0.key) }.mapValues { ($0.peer.device, $0.bundle) }
        let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: UInt64.max, own: own, allowed: allowed)
        let saved = trusted.values.filter {
            $0.peer.id != own.id && !missing.contains($0.peer.id) && !unverified.contains($0.peer.id)
        }.map(\.peer)
        return RoomTrust(status, friends: FriendList(version: 0, devices: saved), pins: known, expires: expires)
    }

    func join(call: CallController? = nil, waiting reserve: Bool = false, waitForPermit: Bool = true,
              number: UInt8? = nil, openMicrophone: Bool = false, identity: LocalDevice? = nil) async throws -> GroupSession {
        let entry = Data(repeating: number ?? UInt8(groups.count + 1), count: 32), id = entry.hexString
        let core = try v6Core(), local = try identity ?? v6Device(core)
        let device = try TrustedDevice(local.bundle, core.verify(local.bundle))
        devices[id] = device
        trusted[device.id] = (try device.named("Peer"), local.bundle)
        waiting.insert(id)
        for group in groups where !group.stopped && devices[group.admission.entryID] != nil {
            group.updateTrust(try trust(group.admission.entryID))
        }
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { [weak self] path, body, deliver in
            guard let self else { throw CancellationError() }
            if path == "/room/events", let deliver {
                let (events, end) = AsyncStream<Void>.makeStream()
                streams[id] = (deliver, end)
                for await _ in events {}
                return (200, .null)
            }
            if path == "/room/heartbeat" { heartbeats[id, default: 0] += 1; return (200, .map([:])) }
            if path == "/room/leave" {
                if let leave { return try await leave(body) }
                let kind = admitted.contains(id) ? "admission" : "reservation"
                return (200, .map(["entry_id": .text(id), "released": .text(kind)]))
            }
            if path == "/room/group/report" {
                reports.append(body)
                if let report { return try await report(body) }
                return (200, .map([:]))
            }
            if path == "/files/events" {
                try await Task.sleep(for: .seconds(120))
                throw CancellationError()
            }
            if path.hasPrefix("/files/") {
                guard let files else { throw CancellationError() }
                return try files(path, body)
            }
            guard path.hasPrefix("/room/group/"), try body.field("entry_id").string == id else { throw MLSError.invalid }
            if path == "/room/group/chat" {
                let round = try body.field("round").string
                chatRounds.append(round)
                guard admitted.contains(id), round == active else { return (403, .text("DENIED")) }
                for peer in admitted where peer != id {
                    try deliverChat(from: id, to: peer, round: round, packet: body.field("data").blob)
                }
                if let chatReply {
                    let response = await chatReply()
                    try Task.checkCancellation()
                    return response
                }
                return (200, .null)
            }
            if path == "/room/group/offer", delayOffer {
                delayOffer = false
                return await withCheckedContinuation { delayed = $0 }
            }
            let op = String(path.dropFirst("/room/group/".count))
            if op == "permit" { permits[id, default: []].append(try body.field("round").string) }
            if let reply = try await intercept?(op, body, id) { return reply }
            return try respond(op, body, id)
        }
        let group = try GroupSession(api: api, admission: RoomAdmission(roomID: "Fixture", entry: entry),
                                     local: local, trust: trust(id))
        group.pinBuilt = { _, check in try check() }
        groups.append(group)
        if let call { call.start(group, openMicrophone: openMicrophone) } else { group.start() }
        try await wait { self.streams[id] != nil }
        if reserve {
            try broadcast()
            return group
        }
        let round = try select(group)
        if !waitForPermit { return group }
        try await wait { self.groups.filter { self.roster.contains($0.admission.entryID) }.allSatisfy { $0.active == round && $0.permitted } }
        return group
    }

    @discardableResult func select(_ group: GroupSession) throws -> String {
        selected = group.admission.entryID
        return try start()
    }

    func close() {
        intercept = nil
        finishDelayedOffer()
        for group in groups { group.stop(); group.api.close() }
        for stream in streams.values { stream.end.finish() }
        streams.removeAll()
    }

    func finishDelayedOffer() {
        delayed?.resume(returning: (503, .text("MAINTENANCE")))
        delayed = nil
    }

    func disconnect(_ group: GroupSession) { streams[group.admission.entryID]?.end.finish() }

    func replayPair(wrongSession: Bool) throws {
        let (peer, event) = try #require(lastPair)
        guard case .map(var fields) = event else { throw MLSError.invalid }
        if wrongSession { fields["session"] = .bytes(Data(count: 32)) }
        try streams[peer]?.deliver(.map(fields))
    }

    func remove(_ group: GroupSession) throws {
        let id = group.admission.entryID
        streams.removeValue(forKey: id)?.end.finish()
        devices[id] = nil
        if waiting.remove(id) != nil {
            if selected == id { selected = nil; candidate = "" }
            try broadcast()
            return
        }
        admitted.remove(id)
        selected = nil
        decisionPending = false
        revision += 1
        active = ""
        _ = try start()
    }

    @discardableResult func start() throws -> String {
        candidate = try MLSClient.randomID().hexString
        offers.removeAll()
        consents.removeAll()
        ready.removeAll()
        trustReady.removeAll()
        rotations.removeAll()
        challenges.removeAll()
        accepted.removeAll()
        welcome = nil
        try broadcast()
        return candidate
    }

    func deliverChat(from: String, to: String, round: String, packet: Data) throws {
        try streams[to]?.deliver(.map(["kind": .text("chat"), "from": .text(from),
                                       "round": .text(round), "data": .bytes(packet)]))
    }

    func deliverDecision() throws {
        decisionPending = false
        for id in roster { try deliver(try #require(decisions[id]), to: id) }
        try broadcast()
    }

    func deliver(_ event: CBOR, to id: String) throws {
        try streams[id]?.deliver(event)
    }

    func broadcast() throws {
        let views = try views()
        for id in devices.keys.sorted() {
            let view = try #require(views[id])
            try streams[id]?.deliver(.map(["kind": .text("state"), "state": view]))
        }
    }

    func views() throws -> [String: CBOR] {
        var result = [String: CBOR]()
        let members = try admitted.sorted().map { id -> CBOR in
            let d = try #require(devices[id])
            return .map(["entry_id": .text(id), "account": .text(d.account.hexString),
                         "device": .bytes(d.id), "admitted": .bool(admitted.contains(id))])
        }
        var fields: [String: CBOR] = [
            "voice_profile": .text("chirp-voice-tree-v2"), "session": .bytes(session), "roster_revision": .uint(revision),
            "members": .array(admitted.isEmpty ? [] : members)
        ]
        if !active.isEmpty {
            fields["active"] = .text(active)
            fields["hash"] = .bytes(hash)
        }
        if !candidate.isEmpty {
            fields["candidate"] = .text(candidate)
            fields["candidate_kind"] = .text(kind)
            fields["target"] = .array(roster.map(CBOR.text))
            fields["creator"] = .text(roster[0])
            if !active.isEmpty { fields["base"] = .text(active) }
            if verifying {
                fields["verify_ready"] = .bool(true)
                if kind == "rotate", challenges.count == roster.count {
                    fields["rotate_challenges"] = .array(roster.compactMap { challenges[$0] })
                }
            }
        }
        for id in devices.keys.sorted() {
            var view = fields
            let formal = admitted.contains(id)
            if !formal && id == selected {
                for key in ["active", "hash", "base"] { view[key] = nil }
            } else if !formal {
                view = fields.filter { ["voice_profile", "session", "roster_revision", "members"].contains($0.key) }
            }
            let visible = formal ? waiting.sorted() : [id]
            view["waiting"] = .array(try visible.map { applicant in
                let device = try #require(devices[applicant])
                let peers = formal ? [id] : admitted.sorted()
                let pairs = peers.map { peer -> CBOR in
                    var pair: [String: CBOR] = ["peer": .text(peer)]
                    if applicant == selected {
                        pair["member_result"] = .text("eligible")
                        pair["waiting_result"] = .text("eligible")
                    } else if let answer = answers[peer] {
                        pair["member_result"] = .text(answer.member.rawValue)
                        pair["waiting_result"] = .text(answer.applicant.rawValue)
                    }
                    if applicant != selected && missing.contains(peer) { pair["member_result"] = .text("unavailable") }
                    return .map(pair)
                }
                let complete = admitted.allSatisfy { answers[$0]?.member == .eligible && answers[$0]?.applicant == .eligible }
                let status = applicant == selected ? "preparing" : complete && missing.isDisjoint(with: admitted) ? "queued" : "checking"
                return .map(["entry_id": .text(applicant), "account": .text(device.account.hexString),
                             "device": .bytes(device.id), "admitted": .bool(false), "status": .text(status),
                             "pairs": .array(pairs), "expires_in_ms": .uint(expiresIn), "expiring": .bool(expiresIn < 1000)])
            })
            result[id] = .map(view)
        }
        return result
    }

    func respond(_ op: String, _ q: CBOR, _ id: String) throws -> (Int, CBOR) {
        guard case .map(let fields) = q else { throw MLSError.invalid }
        let conflict = (409, CBOR.text("CONFLICT"))
        let payload = try fields["data"]?.blob ?? Data()
        let others = roster.filter { $0 != id }
        func inbox(_ rows: [String: Data]) throws -> CBOR {
            var tags = Data()
            for sender in others {
                let recipients = roster.filter { $0 != sender }
                let slot = try #require(recipients.firstIndex(of: id))
                let row = try #require(rows[sender])
                try #require(row.count == recipients.count * 32)
                tags.append(row.dropFirst(slot * 32).prefix(32))
            }
            return .bytes(tags)
        }
        func incoming(_ rows: [String: [CBOR]], for recipient: String) throws -> CBOR {
            try .array(roster.filter { $0 != recipient }.map { sender in
                let index = try #require(roster.filter { $0 != sender }.firstIndex(of: recipient))
                return try #require(rows[sender]?[index])
            })
        }
        switch op {
        case "state":
            guard case .map(var view) = try views()[id] else { throw MLSError.invalid }
            if mismatchQueryHash { view["hash"] = .bytes(Data(count: 48)) }
            return (200, .map(view))
        case "abort":
            guard kind == "add", fields["round"] == .text(candidate) else { return conflict }
            aborted.append(candidate)
            candidate = ""
            selected = nil
            try broadcast()
            return (200, .map([:]))
        case "pair":
            try #require(fields["session"] == .bytes(session) && fields["round"] == .text(candidate))
            let peer = try q.field("peer").string, flight = try q.field("flight").number
            pairs[[id, peer].sorted(), default: []].append(flight)
            let event = CBOR.map(["kind": .text("pair"), "session": .bytes(session), "round": .text(candidate), "from": .text(id),
                                  "flight": .uint(flight), "data": .bytes(payload)])
            lastPair = (peer, event)
            if holdFlight == flight { return (200, .map([:])) }
            try streams[peer]?.deliver(event)
            try streams[peer]?.deliver(event)
        case "permit":
            // Removal can overtake an in-flight renewal before stream closure.
            guard admitted.contains(id), !active.isEmpty else { return (403, .text("DENIED")) }
            try #require(fields["session"] == .bytes(session))
            if decisionPending && fields["round"] == .text(base) {
                return (409, .map(["code": .text("ROUND_REPLACED"), "session": .bytes(session), "entry_id": .text(id),
                                   "round": .text(base), "replacement": .text(active), "hash": .bytes(hash)]))
            }
            try #require(fields["round"] == .text(active))
            let others = admitted.filter { $0 != id }.sorted()
            let trust = try q.field("trust_boxes")
            try #require(trust.validBoxes(count: others.count, size: 42))
            trustReports[id] = try Dictionary(uniqueKeysWithValues: zip(others, trust.items))
            let boxes = try q.field("audio_boxes").items
            try #require(boxes.count == others.count)
            if !boxes.allSatisfy({ $0 == .null }) {
                try #require(boxes.allSatisfy { (try? $0.blob.count) == 37 })
                audio[id] = (Dictionary(uniqueKeysWithValues: zip(others, boxes)), .now + .milliseconds(ttl))
            }
            let incoming = others.map { peer -> CBOR in
                guard let row = audio[peer], row.expires > .now else { return .null }
                return row.boxes[id] ?? .null
            }
            var rotation: [String: CBOR] = [
                "number": .uint(1), "reason": .text("initial_connection"), "members": .uint(UInt64(admitted.count)),
                "established_at_ms": .uint(1), "switched_at_ms": .uint(1), "server_time_ms": .uint(1),
                "interval_ms": .uint(60_000), "next_in_ms": .uint(60_000)
            ]
            if kind == "add" {
                rotation["candidate"] = .text(candidate)
                rotation["candidate_kind"] = .text("add")
                rotation["base"] = .text(active)
                rotation["target_count"] = .uint(UInt64(roster.count))
                rotation["verify_ready"] = .bool(verifying)
                rotation["ready"] = .uint(UInt64(ready.count))
                rotation["accepted"] = .uint(UInt64(accepted.count))
            }
            return (200, .map(["session": .bytes(session), "entry_id": .text(id), "round": .text(active), "ttl_ms": .uint(ttl), "refresh_ms": .uint(1000),
                               "rotation": .map(rotation), "audio_boxes": .array(incoming),
                               "trust_boxes": .array(others.map { trustReports[$0]?[id] ?? .null })]))
        case "offer":
            try #require(fields["round"] == .text(candidate))
            attempts[candidate, default: 0] += 1
            if let offerFailure {
                if let status = offerFailure.httpStatus { return (status, .text(offerFailure.code)) }
                throw offerFailure
            }
            offers[id] = q
            if offers.count == roster.count { try broadcast() }
        case "offers":
            guard offers.count == roster.count else { return conflict }
            return try (200, .array(roster.map { try .decode(offers[$0]!.field("data").blob) }))
        case "consent":
            consents[id] = payload
            if consents.count == roster.count { try broadcast() }
        case "consents":
            guard consents.count == roster.count else { return conflict }
            return try (200, inbox(consents))
        case "packages": return try (200, offers[q.field("peer").string]!.field("package"))
        case "publish": welcome = payload; try broadcast()
        case "welcome":
            guard let welcome else { return conflict }
            return (200, .bytes(welcome))
        case "ready":
            if let readyFailure { throw readyFailure }
            let boxes = try q.field("trust_boxes")
            try #require(boxes.validBoxes(count: others.count, size: 26))
            trustReady[id] = try boxes.items
            ready[id] = payload
            if ready.count == roster.count { try broadcast() }
        case "readies":
            if kind == "rotate" {
                let challenge = try q.field("challenge")
                try #require(challenge.blob.count == 32)
                if let previous = challenges[id] { try #require(previous == challenge) }
                challenges[id] = challenge
                if challenges.count == roster.count { try broadcast() }
            } else { try #require(fields["challenge"] == nil) }
            return try (200, .map(["data": inbox(ready), "trust_boxes": incoming(trustReady, for: id)]))
        case "accept":
            if decisionPending { return conflict }
            try #require(verifying)
            let confirmation = try q.field("hash").blob
            if !accepted.isEmpty { try #require(pendingHash == confirmation) }
            pendingHash = confirmation
            if kind == "rotate" {
                let boxes = try q.field("rotate_boxes")
                try #require(boxes.validBoxes(count: others.count, size: 35))
                rotations[id] = try boxes.items
            } else { try #require(fields["rotate_boxes"] == nil) }
            accepted.insert(id)
            if accepted.count == roster.count {
                let kind = self.kind, joining = selected
                if let joining {
                    revision += 1
                    waiting.remove(joining)
                    admitted.insert(joining)
                    selected = nil
                }
                hash = confirmation
                base = active
                active = candidate
                audio.removeAll()
                trustReports.removeAll()
                candidate = ""
                var fields: [String: CBOR] = [
                    "kind": .text("switch"), "session": .bytes(session), "roster_revision": .uint(revision),
                    "round": .text(active), "candidate_kind": .text(kind), "hash": .bytes(hash),
                    "target": .array(roster.map(CBOR.text)), "members": try #require(views()[id]).field("members")
                ]
                if !base.isEmpty {
                    fields["base"] = .text(base)
                    fields["old_receive_ms"] = .uint(1000)
                }
                decisions = [:]
                for recipient in roster {
                    if kind == "rotate" {
                        let schedule: CBOR = .map([
                            "number": .uint(2), "reason": .text("scheduled_rotation"), "members": .uint(UInt64(roster.count)),
                            "established_at_ms": .uint(1), "switched_at_ms": .uint(60_001), "server_time_ms": .uint(60_001),
                            "interval_ms": .uint(60_000), "next_in_ms": .uint(60_000)
                        ])
                        let grant: CBOR = firstGrant ? .map(["ttl_ms": .uint(ttl), "refresh_ms": .uint(1000),
                                                               "rotation": schedule]) : .null
                        fields["rotate_init"] = try .map(["entry_id": .text(recipient), "challenge": #require(challenges[recipient]),
                                                           "rotate_boxes": incoming(rotations, for: recipient), "grant": grant])
                    }
                    decisions[recipient] = .map(fields)
                }
                if let joining {
                    fields["base"] = nil
                    fields["old_receive_ms"] = nil
                    decisions[joining] = .map(fields)
                }
                if delayDecision {
                    decisionPending = true
                    throw URLError(.timedOut)
                }
                try deliverDecision() // Ordered switch can precede the last HTTP reply.
            }
        default: throw MLSError.invalid
        }
        return (200, .map([:]))
    }
}

@MainActor func wait(timeout: Duration = .seconds(4), source: SourceLocation = #_sourceLocation,
                     until done: () -> Bool) async throws {
    let limit = ContinuousClock.now + timeout
    while !done() && ContinuousClock.now < limit { try await Task.sleep(for: .milliseconds(5)) }
    try #require(done(), sourceLocation: source)
}

@MainActor private func transmitter(_ group: GroupSession) throws -> NativeVoiceTrack {
    let native = try #require(group.media)
    try #require(native.restrict(microphone: true, listening: true))
    return try native.bind(entry: group.admission.entry, transmit: true)
}

private func sealSample(_ tx: NativeVoiceTrack, round: String?) throws -> Data {
    guard let round else { throw MLSError.rejected }
    guard case let .frame(packet, valid) = tx.process(Data([0xf8, 0xff, 0xfe]), capturedRound: try Data(hex: round, count: 32)), valid() else { throw MLSError.rejected }
    return packet
}

#if !SWIFT_PACKAGE
// Hold real PCM at the capture-to-encoder boundary. The capture stamp is
// sampled exactly once and travels with these samples, even if encoded later.
private struct CapturedTone {
    let uptimeMS: UInt64
    var timing: AudioCaptureTime { .init(historyMS: uptimeMS, sourceMS: uptimeMS) }
    let pcm: AVAudioPCMBuffer

    init(_ hz: Double, processor: CaptureAudioProcessor) throws {
        uptimeMS = DispatchTime.now().uptimeNanoseconds / 1_000_000
        let format = try #require(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1))
        pcm = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 960))
        pcm.frameLength = 960
        let samples = try #require(pcm.floatChannelData?[0])
        for i in 0..<960 { samples[i] = 8192 * Float(sin(Double(i) * 2 * .pi * hz / 48_000)) }
        for offset in [0, 480] { processor.process(frames: 480, channels: 1) { _ in samples + offset } }
        for i in 0..<960 { samples[i] /= 32768 }
    }

    func encode() throws -> Data {
        var description = AudioStreamBasicDescription(mSampleRate: 48_000, mFormatID: kAudioFormatOpus, mFormatFlags: 0,
            mBytesPerPacket: 0, mFramesPerPacket: 960, mBytesPerFrame: 0, mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0)
        let format = try #require(AVAudioFormat(streamDescription: &description))
        let codec = try #require(AVAudioConverter(from: pcm.format, to: format))
        let packet = AVAudioCompressedBuffer(format: format, packetCapacity: 1, maximumPacketSize: max(1275, codec.maximumOutputPacketSize))
        var error: NSError?
        nonisolated(unsafe) let input = pcm
        let status = codec.convert(to: packet, error: &error) { _, status in status.pointee = .haveData; return input }
        try #require(status == .haveData && error == nil && packet.packetCount == 1 && packet.byteLength > 0)
        return Data(bytes: packet.data, count: Int(packet.byteLength))
    }
}

@MainActor @Test func microphoneKeepsItsPacketClockAndDisablesRedundantAudio() {
    let options = LiveKitCallMedia.publishOptions
    #expect(!options.dtx && !options.red)
}

@MainActor @Test func delayedMicrophoneCaptureAcrossAddition() async throws {
    let relay = RoomRelay(), firstPermit = ReplyGate(), gate = MediaContentGate()
    defer { firstPermit.release(); relay.close() }
    let a = try await relay.join(), b = try await relay.join(), _ = try await relay.join()
    let d = try await relay.join(waiting: true)
    let old = try #require(a.active)
    let sender = VoiceAdapter(authorized: { gate.permitsReceiving() },
                              captureRound: { gate.captureRound(at: $0.sourceMS, historyFrom: $0.historyMS) })
    let processor = CaptureAudioProcessor.configure(for: .appleOnly, voiceActivation: VoiceActivationControl(),
                                                   reusing: nil, authorization: gate) { Issue.record($0) }
    processor.audioProcessingInitialize(sampleRate: 48_000, channels: 1)
    defer { CaptureAudioProcessor.remove(processor); sender.retire() }
    try sender.session.update(native: #require(a.media), entries: ["A": a.admission.entry])
    let send = try #require(sender.attachSender("A"))
    sender.session.restrict(microphone: true, listening: false)
    func installGrant() throws {
        gate.install(round: try Data(hex: #require(a.active), count: 32), keyDeadline: try #require(a.hardDeadline))
        try #require(gate.authorize(until: a.lease))
        gate.microphone(true)
    }
    func nextCaptureTick() async throws {
        let start = DispatchTime.now().uptimeNanoseconds / 1_000_000
        try await wait { DispatchTime.now().uptimeNanoseconds / 1_000_000 > start }
    }
    try installGrant()
    try await nextCaptureTick()
    let before = try CapturedTone(440, processor: processor)
    let heldPCM = try CapturedTone(528, processor: processor)
    let rx = try #require(b.media).bind(entry: a.admission.entry, transmit: false)
    try #require(b.media?.restrict(microphone: false, listening: true) == true)
    let oldOpus = try before.encode()
    guard case let .audio(wire, sent) = send(oldOpus, before.timing), sent(),
          case let .frame(original, played) = rx.process(wire), original == oldOpus, played(),
          case let .audio(late, _) = send(oldOpus, before.timing) else { throw MLSError.rejected }
    relay.intercept = { op, body, _ in
        if op == "permit", try body.field("round").string != old { await firstPermit.wait() }
        return nil
    }
    let next = try relay.select(d)
    try await wait { a.active == next && b.active == next && d.active == next && firstPermit.count > 0 }
    try #require(!sent() && !played() && !a.permitted)
    guard case let .frame(_, grace) = rx.process(late), grace() else { throw MLSError.rejected }
    gate.microphone(false)
    let gap = try CapturedTone(660, processor: processor)
    try #require(UnsafeBufferPointer(start: gap.pcm.floatChannelData![0], count: 960).allSatisfy { $0 == 0 })
    firstPermit.release()
    try await wait { a.permitted && d.permitted }
    try installGrant()
    let visitor = try #require(d.media)
    try #require(visitor.restrict(microphone: false, listening: true))
    let visitorRx = try visitor.bind(entry: a.admission.entry, transmit: false)
    if case .frame = visitorRx.process(late) { Issue.record("D opened an old packet") }
    // The old and unlicensed PCM blocks enter the encoder for the first time here.
    for queued in [heldPCM, gap] {
        if case .audio = send(try queued.encode(), queued.timing) { Issue.record("A queued capture crossed the switch") }
    }
    try await nextCaptureTick()
    let after = try CapturedTone(880, processor: processor), fresh = try after.encode()
    try #require(fresh != oldOpus)
    for history in [heldPCM, gap] {
        if case .audio = send(fresh, .init(historyMS: history.uptimeMS, sourceMS: after.uptimeMS)) {
            Issue.record("Encoder history crossed an audience change or missing grant")
        }
    }
    guard case let .audio(newWire, validSend) = send(fresh, after.timing), validSend(),
          case let .frame(opened, validPlay) = visitorRx.process(newWire), opened == fresh, validPlay()
    else { throw MLSError.rejected }
    let replacement = try #require(sender.attachSender("A"))
    #expect(!validSend())
    if case .audio = replacement(fresh, after.timing) { Issue.record("Rebound sender claimed older capture") }
    visitor.revoke()
    #expect(!validPlay())
    try await nextCaptureTick()
    let current = try CapturedTone(880, processor: processor)
    if case .audio = replacement(fresh, .init(historyMS: after.uptimeMS, sourceMS: current.uptimeMS)) {
        Issue.record("Rebound sender claimed older encoder history")
    }
    guard case let .audio(_, deliver) = replacement(try current.encode(), current.timing), deliver() else { throw MLSError.rejected }
    gate.revoke()
    #expect(!deliver())
}
#endif

private final class RoomTestBundle: NSObject {}

private func roomSamples(_ file: String) throws -> [String: String] {
    #if SWIFT_PACKAGE
    let bundle = Bundle.module
    #else
    let bundle = Bundle(for: RoomTestBundle.self)
    #endif
    let url = try #require(bundle.url(forResource: file, withExtension: "json"))
    return try JSONDecoder().decode([String: String].self, from: Data(contentsOf: url))
}

// The real native core produces a different digest on every run. Keep the Go
// sample's recipient fields, counts, timings and payload shape. Substitute only
// values tied to this test admission, its generated identities and fresh rounds.
private func decisionSample(_ name: String, live: CBOR) throws -> CBOR {
    let samples = try roomSamples("switch")
    let hex = try #require(samples[name])
    guard case .map(var sample) = try CBOR.decode(Data(hex: hex, count: hex.utf8.count / 2)),
          case .map(let fresh) = live else { throw MLSError.invalid }
    for key in ["session", "roster_revision", "round", "members", "base", "hash", "replacement"] where sample[key] != nil {
        sample[key] = fresh[key]
    }
    if case .map(var rotation) = sample["rotation"], case .map(let progress) = fresh["rotation"] {
        for key in ["candidate", "base"] where rotation[key] != nil { rotation[key] = progress[key] }
        sample["rotation"] = .map(rotation)
    }
    if let boxes = sample["audio_boxes"] {
        let local = try live.field("audio_boxes")
        let sampleCount = try boxes.items.count
        try #require(local.items.count == sampleCount)
        sample["audio_boxes"] = local
        sample["trust_boxes"] = try live.field("trust_boxes")
    }
    for key in ["entry_id", "target", "candidate_kind"] { try #require(sample[key] == fresh[key]) }
    return .map(sample)
}

@MainActor private final class ReplyGate {
    private var pending = [CheckedContinuation<Void, Never>]()
    private var released = false
    var count: Int { pending.count }
    private(set) var returned = false
    func wait() async {
        if !released { await withCheckedContinuation { pending.append($0) } }
        returned = true
    }
    func release() {
        released = true
        pending.forEach { $0.resume() }
        pending.removeAll()
    }
}

@MainActor @Test func additionWaitsForOrderedDecisionThenImmediatelyRenewsOnce() async throws {
    let relay = RoomRelay(), accept = ReplyGate(), memberAck = ReplyGate(), oldReply = ReplyGate(), fresh = ReplyGate()
    defer { accept.release(); memberAck.release(); oldReply.release(); fresh.release(); relay.close() }
    let a = try await relay.join(number: 2), b = try await relay.join(number: 3), c = try await relay.join(number: 4)
    let d = try await relay.join(waiting: true, number: 1) // D must create the group.
    let original = [a, b, c], all = [d] + original, old = try #require(a.active)
    let tx = try transmitter(a), fromB = try transmitter(b)
    let rx = try #require(a.media).bind(entry: b.admission.entry, transmit: false)
    let beforeReport = try sealSample(fromB, round: old), oldForD = try sealSample(tx, round: a.active)
    let queued = try b.core.sealText("before")
    var received = [Data]()
    a.received = { _, _, bytes in received.append(bytes) }
    var accepts = [CBOR](), sawReplacement = false
    var activated = 0, grants = 0
    for group in all {
        group.measureStage = { if $0 == "activated" { activated += 1 }; if $0 == "grant" && group.active != old { grants += 1 } }
    }
    defer { for group in all { group.measureStage = nil } }
    relay.intercept = { op, q, id in
        if op == "accept" && id == a.admission.entryID {
            let result = try relay.respond(op, q, id)
            await memberAck.wait()
            return result
        }
        if op == "accept" && id == d.admission.entryID {
            accepts.append(q)
            await accept.wait() // The decision and first grant can both precede this reply.
            return (200, .null)
        }
        guard op == "permit" else { return nil }
        // Deliver B's authenticated send progress to A in its last successful old permit.
        if id == a.admission.entryID, relay.accepted.count == 3, !relay.decisionPending,
           try q.field("round").string == old {
            try await wait { oldReply.count == 1 }
        }
        let result = try relay.respond(op, q, id)
        if try q.field("round").string == old {
            if id == a.admission.entryID && result.0 == 409 {
                sawReplacement = true
                return (409, try decisionSample("replaced", live: result.1))
            }
            if relay.accepted.count == 3 && result.0 == 200 {
                if id == b.admission.entryID { await oldReply.wait() }
                if id == a.admission.entryID {
                    return (200, try decisionSample("permit_before", live: result.1))
                }
            }
            return result
        }
        await fresh.wait()
        if id == a.admission.entryID { return (200, try decisionSample("member_permit", live: result.1)) }
        if id == d.admission.entryID { return (200, try decisionSample("selected_permit", live: result.1)) }
        return result
    }
    let next = try relay.select(d)
    try await wait {
        guard case .current(let info, _) = a.rotationStatus else { return false }
        return accepts.count == 1 && relay.accepted.count == 3 && oldReply.count == 1 && info.accepted == 3
    }
    try #require(all.allSatisfy { $0.stagedRound == next })
    try #require(original.allSatisfy { $0.permitted && $0.active == old && $0.entries.count == 3 })
    guard case .current(let progress, let remaining) = a.rotationStatus else {
        Issue.record("The three-member permit did not show the four-member target")
        return
    }
    #expect(progress.members == 3 && progress.targetCount == 4 && progress.ready == 4 && progress.accepted == 3 && remaining > 0)
    #expect(d.active == nil && !d.permitted && d.audience == nil && relay.permits[d.admission.entryID] == nil)
    #expect(throws: MLSError.self) { try d.core.sealText("early") }
    for group in all {
        #expect(throws: MLSError.self) { try group.core.beginPermit(round: Data(hex: next, count: 32), state: 0) }
    }
    #expect(try sealSample(tx, round: a.active).count == 33)
    #expect(try a.core.sealText("still three").count > 0)
    let late = try sealSample(fromB, round: old) // Still on the base round, after the reported send progress.
    relay.delayDecision = true
    #expect(throws: URLError.self) { try relay.respond("accept", accepts[0], d.admission.entryID) }
    try await wait { sawReplacement && a.awaitingSwitch }
    memberAck.release()
    try await wait { memberAck.returned }
    try #require(!a.permitted && !tx.permitted && a.active == old && a.stagedRound == next && activated == 0)
    try #require(a.media?.restrict(microphone: true, listening: true) == true)
    #expect(!tx.permitted && rx.permitted)
    #expect(throws: MLSError.self) { try a.core.sealText("obsolete") }
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID, round: old, packet: queued)
    #expect(received == [Data("before".utf8)])
    let start = ContinuousClock.now
    for group in all {
        let id = group.admission.entryID
        let live = try #require(relay.decisions[id])
        let event = group === d ? try decisionSample("selected_switch", live: live)
            : group === a ? try decisionSample("member_switch", live: live) : live
        try relay.deliver(event, to: id)
        let end = group.graceUntil
        try relay.deliver(event, to: id)
        #expect(group.graceUntil == end)
    }
    try relay.broadcast()
    try await wait { fresh.count == 4 }
    #expect(ContinuousClock.now - start < .seconds(1))
    #expect(activated == 4 && grants == 0 && accept.count == 1)
    #expect(all.allSatisfy { $0.active == next && !$0.permitted && $0.entries == all.map(\.admission.entry) })
    #expect(a.graceUntil > .now && d.graceUntil <= .now && !tx.permitted)
    if case .frame = rx.process(beforeReport) { Issue.record("Grace revived an expired skipped key") }
    guard case let .frame(_, valid) = rx.process(late) else {
        Issue.record("Old frame was unavailable in the receive grace period")
        return
    }
    #expect(valid())
    let newPeer = try #require(d.media)
    try #require(newPeer.restrict(microphone: true, listening: true))
    let dRx = try newPeer.bind(entry: a.admission.entry, transmit: false)
    let dTx = try newPeer.bind(entry: d.admission.entry, transmit: true)
    #expect(!dRx.permitted && !dTx.permitted)
    fresh.release()
    try await wait { all.allSatisfy(\.permitted) }
    let newLease = b.lease
    oldReply.release()
    accept.release()
    try await wait { oldReply.returned && accept.returned }
    #expect(activated == 4 && grants == 4 && b.lease == newLease)
    for group in all { #expect(relay.permits[group.admission.entryID]?.filter { $0 == next }.count == 1) }
    if case .frame = dRx.process(oldForD) { Issue.record("Applicant received an old frame") }
    guard case let .frame(_, validNew) = dRx.process(try sealSample(tx, round: a.active)) else {
        Issue.record("Applicant could not receive a frame after its permit")
        return
    }
    #expect(validNew() && dTx.permitted)
}

@MainActor @Test func permitProgressCanLeadOrTrailTheOrderedState() async throws {
    let relay = RoomRelay(), before = ReplyGate()
    defer { before.release(); relay.close() }
    let a = try await relay.join(), tx = try transmitter(a), d = try await relay.join(waiting: true)
    var replies = 0, grants = 0
    a.measureStage = { if $0 == "grant" { grants += 1 } }
    relay.intercept = { op, q, id in
        guard op == "permit", id == a.admission.entryID else { return nil }
        let reply = try relay.respond(op, q, id)
        replies += 1
        if replies == 1 { await before.wait(); return reply }
        guard case .map(var fields) = reply.1, case .map(var progress) = fields["rotation"] else { throw MLSError.invalid }
        // The relay has opened confirmation, but the corresponding state is still in flight.
        try #require(progress["ready"] == .uint(2))
        progress["verify_ready"] = .bool(true)
        fields["rotation"] = .map(progress)
        return (200, .map(fields))
    }
    try await wait { before.count == 1 }
    relay.hold = true
    let next = try relay.select(d)
    try await wait { a.stagedRound == next && d.stagedRound == next }
    before.release()
    try await wait { grants == 1 }
    #expect(a.rotationStatus == .unavailable && a.permitted && tx.permitted)
    try await wait { grants == 2 }
    #expect(a.rotationStatus == .unavailable && a.permitted && tx.permitted && !d.permitted)
    let lease = a.lease
    relay.hold = false
    try relay.broadcast()
    guard case .current(let info, let seconds) = a.rotationStatus else { throw MLSError.rejected }
    #expect(info.members == 1 && info.ready == 2 && info.targetCount == 2 && seconds > 0)
    #expect(a.lease == lease && a.active != next && tx.permitted)
}

@MainActor @Test(.serialized, arguments: [200, 403, 409, nil], [false, true])
func latePermitReplyCannotChangeTheNewRound(status: Int?, afterGrant: Bool) async throws {
    let relay = RoomRelay(), oldReply = ReplyGate(), first = ReplyGate(), renewal = ReplyGate()
    defer { oldReply.release(); first.release(); renewal.release(); relay.close() }
    let a = try await relay.join(), tx = try transmitter(a), old = try #require(a.active)
    let d = try await relay.join(waiting: true)
    relay.delayDecision = true
    var newRequests = 0
    relay.intercept = { op, q, id in
        guard op == "permit", id == a.admission.entryID else { return nil }
        let reply = try relay.respond(op, q, id)
        if try q.field("round").string == old {
            guard reply.0 == (status == 200 ? 200 : 409) else { return reply }
            await oldReply.wait()
            if status == 403 { return (403, .text("DENIED")) }
            if status == nil { throw URLError(.timedOut) }
            return reply
        }
        newRequests += 1
        if newRequests == 1 { await first.wait() } else { await renewal.wait() }
        return reply
    }
    if status == 200 { try await wait { oldReply.count == 1 } }
    let next = try relay.select(d)
    try await wait { oldReply.count == 1 && relay.decisionPending }
    try relay.deliverDecision()
    try await wait { first.count == 1 }
    #expect(a.active == next && a.lease == nil && !tx.permitted)
    if afterGrant {
        first.release()
        try await wait { a.permitted }
    }
    let lease = a.lease
    oldReply.release()
    try await wait { oldReply.returned }
    #expect(a.lease == lease && a.permitted == afterGrant && tx.permitted == afterGrant)
    first.release()
    try await wait { a.permitted }
    let installed = a.lease
    try await wait { renewal.count == 1 }
    #expect(a.active == next && a.lease == installed && !a.awaitingSwitch && tx.permitted)
    guard case .current(let info, _) = a.rotationStatus else { throw MLSError.rejected }
    #expect(info.members == 2)
}

@MainActor @Test func admissionTrustRowsDoNotSubstituteForTheLocalPermit() async throws {
    let relay = RoomRelay(), first = ReplyGate()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir)
    defer { first.release(); call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call), old = try #require(a.active), tx = try transmitter(a)
    try await wait { call.isConnected && call.entry.screen == .call }
    let core = try v6Core(), visitor = try v6Device(core)
    let peer = try TrustedDevice(visitor.bundle, core.verify(visitor.bundle))
    relay.unverified.insert(peer.id)
    relay.intercept = { op, q, id in
        if op == "permit", id == a.admission.entryID, try q.field("round").string != old {
            await first.wait()
        }
        return nil
    }
    let b = try await relay.join(waitForPermit: false, identity: visitor)
    try await wait { first.count == 1 && b.permitted && call.security.level == .limited }
    #expect(a.active == b.active && a.lease == nil && !tx.permitted)
    #expect(!call.isConnected && !call.canVerify && !call.chat.isReady && !call.canSendAttachment)
    call.setChatDraft("keep me", entryID: a.admission.entryID)
    #expect(!call.sendChat(to: call.chatAudience) && call.chat.draft == "keep me")
    first.release()
    try await wait { call.isConnected && call.chat.isReady && call.canVerify }
    #expect(tx.permitted && call.canSendAttachment && call.security.level == .limited)
    #expect(call.chat.draft == "keep me" && call.chat.messages.isEmpty)
}

@MainActor @Test func delayedFirstPermitShowsRecoveryAndOnlyNewAudioReports() async throws {
    let relay = RoomRelay(), delayed = ReplyGate(), retry = ReplyGate()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir), visitor = chatCall(dir.appendingPathComponent("visitor"))
    defer { delayed.release(); retry.release(); call.leave(); visitor.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call), b = try await relay.join(), tx = try transmitter(a)
    let status = RoomAudioStatus(microphone: true, listening: false), old = try #require(a.active)
    b.localAudio = { status }
    func remote() -> RoomAudioStatus? { call.members.first { $0.id == b.admission.entryID }?.audio }
    // Both endpoints must send a report, receive it, and return a fresh echo on a later renewal.
    try await wait(timeout: .seconds(8)) { remote() == status }
    let d = try await relay.join(call: visitor, waiting: true)
    var requests = 0
    relay.intercept = { op, q, id in
        guard op == "permit", try q.field("round").string != old else { return nil }
        if id == d.admission.entryID { await delayed.wait(); return nil }
        guard id == a.admission.entryID else { return nil }
        requests += 1
        if requests <= 4 { try #require(q.field("audio_boxes") == .array([.null, .null])) }
        if requests == 1 {
            guard case .map(var fields) = try relay.respond(op, q, id).1 else { throw MLSError.invalid }
            fields["ttl_ms"] = .uint(150)
            await delayed.wait()
            return (200, .map(fields))
        }
        if requests == 2 { return (429, .text("BUSY")) }
        if requests == 3 { throw URLError(.timedOut) }
        if requests == 4 { await retry.wait() }
        return nil
    }
    let next = try relay.select(d)
    try await wait { delayed.count == 2 }
    #expect(call.entry.screen == .call && call.status == "安全连接更新中")
    #expect(call.showsConnectionWarning && call.rotationStatus == .unavailable)
    #expect(a.active == next && !tx.permitted && remote() == nil)
    try await wait { call.status == "正在恢复语音" }
    #expect(visitor.entry.screen == .connecting && visitor.status != "正在恢复语音")
    #expect(call.isMuted && call.listening && !a.permitted && a.graceUntil <= .now)
    delayed.release()
    try await wait { retry.count == 1 }
    #expect(a.lease == nil && !tx.permitted && remote() == nil && call.status == "正在恢复语音")
    b.localAudio = { RoomAudioStatus(microphone: false, listening: true) }
    retry.release()
    try await wait { a.permitted && call.isConnected }
    #expect(call.status == "端到端加密已就绪" && remote() == nil && tx.permitted)
    try await wait(timeout: .seconds(8)) { remote() == RoomAudioStatus(microphone: false, listening: true) }
    #expect(call.isMuted && visitor.isMuted)
}

@MainActor @Test func additionRejectsInvalidOrMissingDecisionsAndRevocation() async throws {
    for fault in ["base", "session", "target", "hash", "revision", "round", "snapshot", "lost", "revoked", "untrusted", "expired"] {
        let relay = RoomRelay()
        defer { relay.close() }
        let a = try await relay.join(), tx = try transmitter(a)
        let d = try await relay.join(waiting: true)
        relay.delayDecision = true
        let next = try relay.select(d)
        try await wait { relay.decisionPending }
        let id = a.admission.entryID
        guard case .map(var event) = relay.decisions[id] else { throw MLSError.invalid }
        switch fault {
        case "base": event["base"] = .text(Data(count: 32).hexString)
        case "session": event["session"] = .bytes(Data(count: 32))
        case "target": event["target"] = .array([.text(d.admission.entryID), .text(id)])
        case "hash": event["hash"] = .bytes(Data(count: 48))
        case "revision": event["roster_revision"] = .uint(1)
        case "round": event["round"] = .text(Data(count: 32).hexString)
        case "snapshot":
            #expect(throws: MLSError.self) { try relay.broadcast() }
        case "lost": relay.disconnect(a)
        case "revoked": a.api.onMemberRemoval? { $0.entry == a.admission.entry }
        case "untrusted":
            let device = try #require(a.requests.first?.applicant.device)
            a.updateTrust(try relay.trust(id, unavailable: [device]))
        default: a.updateTrust(try relay.trust(id, expires: .now))
        }
        if !["snapshot", "lost", "revoked", "untrusted", "expired"].contains(fault) {
            #expect(throws: MLSError.self) { try relay.deliver(.map(event), to: id) }
        }
        try await wait { a.stopped }
        #expect(a.active == nil && !tx.permitted && relay.permits[id]?.contains(next) != true)
    }
}

@MainActor @Test func additionRejectsSwitchBeforeLocalTagVerification() async throws {
    let relay = RoomRelay(), tags = ReplyGate()
    defer { tags.release(); relay.close() }
    let a = try await relay.join(), d = try await relay.join(waiting: true)
    var confirmation: CBOR?
    relay.intercept = { op, q, id in
        if op == "accept" { confirmation = q }
        if op == "readies" && id == d.admission.entryID {
            await tags.wait()
            throw URLError(.cancelled)
        }
        return nil
    }
    let next = try relay.select(d)
    try await wait { tags.count == 1 && relay.accepted == [a.admission.entryID] }
    // Force a matching decision with the correct digest while D still lacks
    // its own tags. A valid wire shape and the other member's accept cannot suffice.
    relay.delayDecision = true
    let request = try #require(confirmation)
    #expect(throws: URLError.self) { try relay.respond("accept", request, d.admission.entryID) }
    let event = try #require(relay.decisions[d.admission.entryID])
    #expect(throws: MLSError.self) { try relay.deliver(event, to: d.admission.entryID) }
    #expect(d.stopped && d.active == nil && relay.permits[d.admission.entryID]?.contains(next) != true)
}

@MainActor @Test func additionWaitsOnlyThroughTheOriginalLeaseAndStopsOnDenial() async throws {
    for denied in [false, true] {
        let relay = RoomRelay(), query = ReplyGate()
        defer { query.release(); relay.close() }
        let a = try await relay.join(), b = try await relay.join(), tx = try transmitter(a)
        let rx = try #require(a.media).bind(entry: b.admission.entry, transmit: false)
        let d = try await relay.join(waiting: true)
        relay.delayDecision = true
        relay.intercept = { op, _, id in
            guard denied, id == a.admission.entryID, relay.decisionPending else { return nil }
            if op == "permit" { return (403, .text("DENIED")) }
            if op == "state" { await query.wait() }
            return nil
        }
        let next = try relay.select(d)
        try await wait { a.awaitingSwitch }
        #expect(!tx.permitted && rx.permitted == !denied)
        if denied {
            try #require(query.count == 1)
            let event = try #require(relay.decisions[a.admission.entryID])
            #expect(throws: MLSError.self) { try relay.deliver(event, to: a.admission.entryID) }
        }
        try await wait { a.stopped }
        #expect(!rx.permitted && relay.permits[a.admission.entryID]?.contains(next) != true)
    }
}

@MainActor @Test(.serialized, arguments: ["hash", "replacement", "conflict", "deniedWith429"])
func unprovenPermitReplacementRetiresBothDirections(fault: String) async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), b = try await relay.join(), tx = try transmitter(a)
    let rx = try #require(a.media).bind(entry: b.admission.entry, transmit: false)
    let d = try await relay.join(waiting: true)
    relay.delayDecision = true
    var refused = 0
    relay.intercept = { op, q, id in
        guard id == a.admission.entryID, op == "permit", relay.decisionPending else { return nil }
        let (status, wire) = try relay.respond(op, q, id)
        guard status == 409, case .map(var fields) = wire else { throw MLSError.invalid }
        refused += 1
        switch fault {
        case "hash": fields["hash"] = .bytes(Data(count: 48))
        case "replacement": fields["replacement"] = .text(Data(count: 32).hexString)
        case "conflict": return (409, .text("CONFLICT"))
        default: return (429, .text("DENIED"))
        }
        return (409, .map(fields))
    }
    let next = try relay.select(d)
    try await wait { a.stopped }
    #expect(refused == 1 && a.lease == nil && a.graceUntil <= .now && !tx.permitted && !rx.permitted)
    #expect(relay.permits[a.admission.entryID]?.contains(next) != true)
}

@MainActor @Test(.serialized, arguments: ["lease", "authorization", "sleep"])
func outstandingPermitCannotReopenAfterExpiryOrSleep(limit: String) async throws {
    let relay = RoomRelay(), reply = ReplyGate()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir)
    defer { reply.release(); call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    relay.ttl = 1_600
    let a = try await relay.join(call: call), tx = try transmitter(a)
    let round = try Data(hex: #require(a.active), count: 32)
    guard case .frame(_, let valid) = tx.process(Data([0xf8, 0xff, 0xfe]), capturedRound: round) else { throw MLSError.rejected }
    let original = try #require(a.lease)
    relay.intercept = { op, q, id in
        guard op == "permit" else { return nil }
        let result = try relay.respond(op, q, id)
        await reply.wait()
        return result
    }
    try await wait { reply.count == 1 }
    #expect(a.lease == original && a.permitted && valid())
    if limit == "authorization" {
        let expires = ContinuousClock.now + .milliseconds(80)
        a.updateTrust(try relay.trust(a.admission.entryID, expires: expires))
        #expect(a.lease == expires)
    } else if limit == "sleep" {
        call.event(.audioSystem(.systemSleep))
        #expect(a.stopped && !valid())
    }
    try await wait { a.stopped }
    reply.release()
    try await wait { reply.returned }
    #expect(a.active == nil && a.lease == nil && !tx.permitted && !valid() && !call.hasSession)
}

@MainActor @Test func additionAfterRejectedChatPreservesOtherWaitingEntryAndIgnoresLateDuplicate() async throws {
    let relay = RoomRelay(), output = TestCueOutput(), call = output.call()
    defer { call.leave(); relay.close() }
    let a = try await relay.join(call: call), old = try #require(a.active)
    relay.missing = [a.admission.entryID]
    let d = try await relay.join(waiting: true), e = try await relay.join(waiting: true)
    relay.delayDecision = true
    let next = try relay.select(d)
    try await wait { relay.decisionPending }
    let event = try #require(relay.decisions[a.admission.entryID])
    await a.sendFailed(in: old)
    #expect(a.awaitingSwitch && !a.permitted && a.active == old && a.stagedRound == next)
    relay.delayDecision = false
    try relay.deliverDecision()
    try await wait { a.active == next && a.permitted && d.permitted }
    #expect(call.requests.map(\.id) == [e.admission.entry])
    #expect(!output.playing && !e.permitted)
    let rotated = try relay.start()
    try await wait { a.active == rotated && a.permitted }
    try relay.deliver(event, to: a.admission.entryID)
    #expect(a.active == rotated && a.permitted)
}

@MainActor @Test func additionReusesOnlyExistingPairsThroughTenMembers() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), tx = try transmitter(a)
    for count in 2...10 {
        _ = try await relay.join()
        #expect(relay.pairs.count == count * (count - 1) / 2)
        #expect(relay.pairs.values.allSatisfy { $0 == [1, 2, 3] })
        #expect(relay.groups.allSatisfy { $0.permitted && $0.active == a.active && $0.entries.count == count })
        #expect(try sealSample(tx, round: a.active).count == 33)
    }
}

@MainActor @Test func additionRetriesBusyStepsWithIdenticalBytesOnlyOnTheCurrentRound() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), tx = try transmitter(a)
    let d = try await relay.join(waiting: true)
    var busy = [String: CBOR](), retried = Set<String>()
    relay.intercept = { op, q, id in
        guard (op == "pair" && (try? q.field("flight").number) == 1) ||
              (id == d.admission.entryID && ["offer", "accept"].contains(op)) else { return nil }
        if let original = busy[op] {
            guard original == q, retried.insert(op).inserted else { throw MLSError.invalid }
            return nil
        }
        busy[op] = q
        return (429, .text("BUSY"))
    }
    let next = try relay.select(d)
    try await wait { busy["accept"] != nil }
    #expect(a.permitted && tx.permitted && d.active == nil)
    try await wait { a.active == next && a.permitted && d.permitted }
    #expect(retried == ["pair", "offer", "accept"] && relay.aborted.isEmpty)
    #expect(relay.pairs.values.first == [1, 2, 3])

    // Withdraw the next candidate during backoff. Its old first flight must
    // never be submitted after cancellation, even with the same active roster.
    let e = try await relay.join(waiting: true)
    var attempts = 0
    relay.intercept = { op, _, _ in
        guard op == "pair" else { return nil }
        attempts += 1
        return (429, .text("BUSY"))
    }
    try relay.select(e)
    try await wait { attempts > 0 }
    let beforeRemoval = attempts
    try relay.remove(e)
    try await Task.sleep(for: .milliseconds(350))
    #expect(attempts == beforeRemoval && a.active == next && a.permitted && d.permitted)
}

@MainActor @Test func additionRetriesTemporaryFailureWithTheSameReservation() async throws {
    let relay = RoomRelay(), output = TestCueOutput(), call = output.call()
    defer { call.leave(); relay.close() }
    let a = try await relay.join(), old = a.active, tx = try transmitter(a)
    relay.answers[a.admission.entryID] = (.eligible, .eligible)
    let d = try await relay.join(call: call, waiting: true)
    var offers = 0, aborts = 0
    relay.intercept = { op, _, id in
        if op == "offer" && id == d.admission.entryID {
            offers += 1
            return (429, .text("BUSY"))
        }
        if op == "abort" {
            aborts += 1
            if aborts == 1 { return (429, .text("BUSY")) }
        }
        return nil
    }
    let first = try relay.select(d)
    try await wait { relay.aborted == [first] }
    #expect(offers == 2 && aborts == 2)
    #expect(a.permitted && a.active == old && tx.permitted && d.active == nil)
    #expect(call.ownRequest?.id == d.admission.entry && call.joinDelayReason == "上次密钥协商未完成，房间会自动重试。")
    relay.intercept = nil
    let retry = try relay.select(d)
    try await wait { a.active == retry && a.permitted && call.isConnected }
    #expect(retry != first && d.active == retry && call.joinDelayReason == nil && call.isMuted)
    #expect(relay.pairs.values.first == [1, 2, 3, 1, 2, 3])
}

@MainActor @Test func additionBadTagsAndTrustLossDiscardOnlyTheCandidate() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), b = try await relay.join(), tx = try transmitter(a)
    let old = a.active, prior = relay.pairs
    let d = try await relay.join(waiting: true)
    relay.intercept = { op, _, id in
        if op == "readies" && id == d.admission.entryID { return (200, .bytes(Data(count: 64))) }
        return nil
    }
    let bad = try relay.select(d)
    try await wait { relay.aborted == [bad] }
    #expect(!relay.accepted.contains(d.admission.entryID) && [a,b,d].allSatisfy { $0.stagedRound == nil })
    #expect(a.permitted && b.permitted && a.active == old && tx.permitted && !d.permitted)
    relay.intercept = nil
    relay.hold = true
    let second = try relay.select(d)
    try await wait { [a,b,d].allSatisfy { $0.stagedRound == second } }
    let device = try #require(a.requests.first?.applicant.device)
    a.updateTrust(try relay.trust(a.admission.entryID, unavailable: [device]))
    try await wait { relay.aborted == [bad, second] }
    #expect(a.permitted && b.permitted && tx.permitted && !d.permitted)
    a.updateTrust(try relay.trust(a.admission.entryID))
    relay.hold = false
    // Go permits two attempts on a base. Rotate before selecting again.
    let rotated = try relay.start()
    try await wait { a.active == rotated && a.permitted && b.permitted }
    let retry = try relay.select(d)
    try await wait { [a,b,d].allSatisfy { $0.active == retry && $0.permitted } }
    for (pair, flights) in relay.pairs {
        #expect(flights == (prior[pair] ?? [1,2,3,1,2,3,1,2,3]))
    }
}

@MainActor @Test func additionWithdrawalUsesTransactionOrderAfterAccept() async throws {
    for committed in [false, true] {
        let relay = RoomRelay(), last = ReplyGate()
        defer { last.release(); relay.close() }
        let a = try await relay.join(), old = a.active, tx = try transmitter(a)
        let d = try await relay.join(waiting: true)
        relay.delayDecision = committed
        relay.intercept = { op, _, id in
            if !committed && op == "accept" && id == a.admission.entryID {
                await last.wait()
                return (409, .text("CONFLICT"))
            }
            return nil
        }
        let next = try relay.select(d)
        try await wait { committed ? relay.decisionPending : relay.accepted.contains(d.admission.entryID) && last.count == 1 }
        try #require(d.active == nil && d.stagedRound == next)
        let receipt = try await d.withdraw().value
        #expect(receipt == (committed ? .admission : .reservation))
        relay.delayDecision = false
        if committed {
            // Removal follows the committed addition on the ordered stream.
            try relay.deliver(try #require(relay.decisions[a.admission.entryID]), to: a.admission.entryID)
        }
        try relay.remove(d)
        last.release()
        #expect(d.stopped && !d.permitted && d.active == nil)
        if committed {
            #expect(!tx.permitted)
            try await wait { a.permitted && a.entries == [a.admission.entry] }
            #expect(a.active != old && a.active != next && a.graceUntil <= .now)
        } else {
            #expect(a.permitted && a.active == old && tx.permitted && a.stagedRound == nil)
        }
    }
}

@MainActor @Test func sameRosterFailureDiscardsOnlyTheCandidate() async throws {
    for error in [ClientFailure(.conflict, httpStatus: 409), ClientFailure(.tunnelBusy, httpStatus: 429),
                  ClientFailure(.maintenance, httpStatus: 503), ClientFailure(.tunnelBusy)] {
        let relay = RoomRelay()
        defer { relay.close() }
        let group = try await relay.join(), tx = try transmitter(group)
        let old = group.active, lease = group.lease, hard = group.hardDeadline
        var discarded = false
        group.measureStage = { if $0 == "discarded" { discarded = true } }
        relay.offerFailure = error
        let rejected = try relay.start()
        try await wait { discarded && relay.attempts[rejected] == 1 }
        #expect(!group.stopped && group.permitted && group.active == old)
        #expect(group.lease == lease && group.hardDeadline == hard)
        #expect(try sealSample(tx, round: group.active).count == 33)
        // Discard reached Rust, and repeating the snapshot cannot retry it.
        #expect(throws: MLSError.rejected) { try group.core.discardCandidate(Data(hex: rejected, count: 32)) }
        relay.offerFailure = nil
        try relay.broadcast()
        let next = try relay.start()
        try await wait { group.active == next && group.permitted }
        #expect(relay.attempts[rejected] == 1)
        #expect(try sealSample(tx, round: group.active).count == 33)
    }
}

@MainActor @Test func lateFailureCannotDiscardReplacementAndStagedFailureCannotStopMedia() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let group = try await relay.join(), tx = try transmitter(group)
    let old = group.active
    relay.delayOffer = true
    try relay.start()
    try await wait { relay.delayed != nil }
    relay.hold = true
    let replacement = try relay.start()
    try await wait { group.stagedRound == replacement }
    relay.finishDelayedOffer()
    relay.hold = false
    try relay.broadcast()
    try await wait { group.active == replacement && group.permitted }
    #expect(group.active != old && tx.permitted)

    relay.readyFailure = ClientFailure(.tunnelBusy)
    var discarded = false
    group.measureStage = { if $0 == "discarded" { discarded = true } }
    let rejected = try relay.start()
    try await wait { discarded && relay.attempts[rejected] == 1 && group.stagedRound == nil }
    #expect(group.active == replacement && group.permitted && tx.permitted)
    #expect(throws: MLSError.rejected) { try group.core.discardCandidate(Data(hex: rejected, count: 32)) }
}

@MainActor @Test func denialStreamLossAndExpiryStillRetireTheActiveRound() async throws {
    for reason in ["denied", "loginExpired", "removed", "stream", "authorization", "expiry", "internal"] {
        let relay = RoomRelay()
        defer { relay.close() }
        if reason == "expiry" { relay.ttl = 250 }
        let group = try await relay.join(), tx = try transmitter(group)
        let beforeDenial = group.active
        relay.hold = true
        let staged = try relay.start()
        try await wait { group.stagedRound == staged }
        switch reason {
        case "denied":
            relay.offerFailure = ClientFailure(.denied, httpStatus: 403)
            try relay.start()
        case "loginExpired":
            relay.offerFailure = ClientFailure(.loginExpired, httpStatus: 409)
            try relay.start()
        case "removed": group.api.onMemberRemoval? { _ in true }
        case "stream": relay.disconnect(group)
        case "authorization": group.updateTrust(try relay.trust(group.admission.entryID, expires: .now))
        case "expiry":
            relay.offerFailure = ClientFailure(.tunnelBusy)
            try relay.start()
        default:
            guard case .internalFailure = tx.failure(6) else { Issue.record("Internal was suppressed"); return }
            #expect(!tx.permitted && !group.permitted)
        }
        try await wait { group.stopped }
        #expect(group.active == nil && group.stagedRound == nil && group.lease == nil)
        #expect(!tx.permitted)
        #expect(throws: MLSError.self) { try sealSample(tx, round: beforeDenial) }
    }
}

@MainActor @Test func roomPairsSurviveRotationAndOnlyNewEntriesHandshake() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), solo = try transmitter(a)
    _ = try await relay.join()
    #expect(solo.permitted)
    #expect(relay.pairs.count == 1 && relay.pairs.values.allSatisfy { $0 == [1, 2, 3] })
    let first = relay.pairs
    relay.hold = true
    let cancelled = try relay.start()
    try await wait { a.stagedRound == cancelled }
    relay.hold = false
    let rotated = try relay.start()
    try await wait { a.active == rotated && a.permitted }
    try relay.replayPair(wrongSession: false)
    #expect(relay.pairs == first)
    let third = try await relay.join()
    #expect(relay.pairs.count == 3 && relay.pairs.values.allSatisfy { $0 == [1, 2, 3] })
    let tx = try transmitter(a), count = relay.pairs
    try relay.remove(third)
    #expect(!tx.permitted && a.active == nil && a.graceUntil <= .now)
    try await wait { a.permitted && a.entries.count == 2 }
    #expect(relay.pairs == count)
    #expect(throws: MLSError.self) { try a.media?.bind(entry: third.admission.entry, transmit: false) }
    a.updateTrust(try relay.trust(a.admission.entryID, unavailable: Set(a.members.filter { $0.entry != a.admission.entry }.map(\.device))))
    #expect(a.stopped && !a.permitted)
}

@MainActor @Test func pairFromAnotherSessionCannotReuseAnEstablishedChannel() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), b = try await relay.join()
    #expect(throws: MLSError.rejected) { try relay.replayPair(wrongSession: true) }
    #expect(a.stopped || b.stopped)
}

@MainActor @Test func earlyOfferContinuesOnTheFinalPairNotification() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    _ = try await relay.join()
    _ = try await relay.join()
    let previous = Set(relay.attempts.keys)
    // Model the conflict seen by a third party while another pair is
    // finishing. Only the state notification reaches that waiting endpoint.
    relay.offerFailure = ClientFailure(.conflict, httpStatus: 409)
    _ = try await relay.join(waitForPermit: false)
    try await wait { relay.attempts.count > previous.count }
    let round = try #require(relay.attempts.keys.first { !previous.contains($0) })
    relay.offerFailure = nil
    try relay.broadcast()
    try await wait { relay.groups.allSatisfy { $0.active == round && $0.permitted } }
    #expect(relay.pairs.count == 3 && relay.pairs.values.allSatisfy { $0 == [1, 2, 3] })
}

@MainActor @Test func cancelledPairRestartsBothEndsAndIgnoresOldFlight() async throws {
    for flight in UInt64(1)...3 {
        let relay = RoomRelay()
        defer { relay.close() }
        let a = try await relay.join()
        relay.holdFlight = flight
        let b = try await relay.join(waitForPermit: false)
        try await wait { relay.pairs.values.first?.last == flight }
        relay.holdFlight = nil
        let retry = try relay.start()
        try relay.replayPair(wrongSession: false)
        try await wait { a.active == retry && b.active == retry && a.permitted && b.permitted }
        #expect(relay.pairs.values.first == Array(UInt64(1)...flight) + [1, 2, 3])
    }
}

@MainActor private final class InterruptionMedia: CallMedia {
    var isConnected = true
    var isAudioReady = true
    private var native: NativeVoice?
    private(set) var suspended = false
    private(set) var invalidated = false
    private(set) var connections = 0
    var onConnect: (() async throws -> Void)?
    var onResume: (() async throws -> Void)?
    var beforeUnmute: (() async -> Void)?
    private(set) var microphoneCalls = [Bool]()
    private(set) var microphoneRunning = false
    var isMicrophoneEnabled: Bool { microphoneRunning }
    func connect(api: APIClient, admission: RoomAdmission) async throws {
        connections += 1
        try await onConnect?()
    }
    func update(_ group: GroupSession) throws { native = group.media }
    func invalidate() { invalidated = true; isConnected = false }
    func stop() async { microphoneRunning = false }
    func suspendAudio() {
        suspended = true
        native?.restrict(microphone: false, listening: false)
    }
    func resumeAudio() async throws {
        try await onResume?()
        suspended = false
        native?.restrict(microphone: false, listening: true)
    }
    private(set) var fences = [ContinuousClock.Instant?]()
    func suppressMicrophone(until deadline: ContinuousClock.Instant?) { fences.append(deadline) }
    func revokeMicrophone() {}
    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws {
        microphoneCalls.append(enabled)
        if enabled {
            await beforeUnmute?()
            guard authorized() else { throw CancellationError() }
        }
        microphoneRunning = enabled
    }
    var onApplyPreset: ((AudioPreset, Bool) async throws -> Void)?
    private(set) var runtimePreset = AudioPreset.apple
    private(set) var presetAttempts = [AudioPreset]()
    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws {
        presetAttempts.append(next)
        runtimePreset = next
        try await onApplyPreset?(next, microphoneEnabled)
    }
    func setVoiceActivation(_ control: VoiceActivationControl) {}
    private(set) var audioRetries = [Set<String>]()
    func retryAudio(for entries: Set<String>) { audioRetries.append(entries) }
    private(set) var mix = CallPlayback()
    func setPlayback(_ playback: CallPlayback) { mix = playback }
    #if os(macOS)
    func setOutputDeviceID(_ id: String?) throws {}
    #endif
}

#if os(macOS)
@MainActor @Test func desktopCallUsesSavedVolumeWithoutChangingEitherSwitch() throws {
    let domain = "call-volume-" + UUID().uuidString
    let defaults = try #require(UserDefaults(suiteName: domain))
    defer { defaults.removePersistentDomain(forName: domain) }
    let settings = CallAudioController(hardware: nil, defaults: defaults)
    settings.setPlaybackVolume(50)
    let audio = CallAudioController(hardware: nil, defaults: defaults)
    let media = InterruptionMedia()
    let call = CallController(media: media, audio: audio)
    let initial = call.isMuted
    #expect(media.mix.gain(for: "remote") == 0.5 && audio.volumeNotice == nil)
    audio.setInputVolume(0)
    audio.setPlaybackVolume(0)
    #expect(media.mix.gain(for: "remote") == 0 && audio.volumeNotice != nil)
    #expect(call.listening && call.isMuted == initial && media.microphoneCalls.isEmpty)
    audio.setInputVolume(100)
    audio.setPlaybackVolume(100)
    #expect(media.mix.gain(for: "remote") == 1 && audio.volumeNotice == nil)
    #expect(call.listening && call.isMuted == initial && media.microphoneCalls.isEmpty)
}
#endif

@MainActor @Test func switchAndPermitsMatchGoBytes() async throws {
    let samples = try roomSamples("switch")
    func sample(_ name: String) throws -> CBOR {
        let hex = try #require(samples[name])
        return try CBOR.decode(Data(hex: hex, count: hex.utf8.count / 2))
    }
    let a = Data(repeating: 2, count: 32), d = Data(repeating: 1, count: 32)
    let member = try GroupSnapshot(sample("member_state")), selected = try GroupSnapshot(sample("selected_state"))
    let original = try GroupSnapshot(switchEvent: sample("member_switch"), after: member)
    let joined = try GroupSnapshot(switchEvent: sample("selected_switch"), after: selected)
    #expect(original.switchGrace == .milliseconds(720) && joined.switchGrace == Duration.zero)
    #expect(original.active == member.candidate && joined.active == original.active && joined.hash == original.hash)
    #expect(original.members == joined.members && original.members.count == 4)
    #expect(try GroupSnapshot(sample("member_after")).switchGrace == nil)
    #expect(try GroupSnapshot(sample("other_after")).active.isEmpty)
    #expect(throws: MLSError.self) { try GroupSnapshot(switchEvent: sample("member_switch"), after: selected) }
    #expect(throws: MLSError.self) { try GroupSnapshot(switchEvent: sample("selected_switch"), after: member) }

    func permit(_ entry: Data, _ round: String, _ count: Int, _ status: Int, _ response: CBOR) async throws -> MediaPermit {
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
            try #require(path == "/room/group/permit")
            if round == member.active { try #require(body.data.hexString == samples["permit_request"]) }
            return (status, response)
        }
        defer { api.close() }
        return try await api.permit(RoomAdmission(roomID: "friends", entry: entry), session: member.session,
                                    round: round, boxes: .array(Array(repeating: .null, count: count)),
                                    trustBoxes: round == member.active ? sample("permit_request").field("trust_boxes") :
                                      .array(Array(repeating: .bytes(Data(repeating: 1, count: 42)), count: count)))
    }
    let old = try await permit(a, member.active, 2, 200, sample("permit_before"))
    #expect(old.rotation.members == 3 && old.rotation.targetCount == 4)
    #expect(old.rotation.ready == 4 && old.rotation.accepted == 3)
    #expect(try old.boxes.items.count == 2)
    for (entry, name) in [(a, "member_permit"), (d, "selected_permit")] {
        let fresh = try await permit(entry, joined.active, 3, 200, sample(name))
        #expect(try fresh.boxes.items == [.null, .null, .null])
        #expect(fresh.rotation.members == 4 && !fresh.rotation.rotating)
    }
    do {
        _ = try await permit(a, member.active, 2, 409, sample("replaced"))
        Issue.record("Replacement granted a permit")
    } catch let next as RoundReplacement {
        #expect(next.round == joined.active && next.hash == joined.hash)
    }
    await #expect(throws: ClientFailure.self) {
        try await permit(d, joined.active, 3, 200, sample("member_permit"))
    }
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        try await permit(a, member.active, 2, 403, .text("DENIED"))
    }
    for (status, name) in [(200, "permit_before"), (409, "replaced")] {
        guard case .map(let reply) = try sample(name) else { throw MLSError.invalid }
        for (key, wrong) in [("session", CBOR.bytes(Data(count: 32))), ("entry_id", .text(d.hexString)),
                             ("round", .text(joined.active))] {
            var fields = reply
            fields[key] = wrong
            await #expect(throws: ClientFailure(.invalidMediaLease)) {
                try await permit(a, member.active, 2, status, .map(fields))
            }
        }
    }
}

@MainActor @Test func additionMatchesGoTargetAndPairBytes() async throws {
    let samples = try roomSamples("adding")
    func sample(_ name: String) throws -> CBOR {
        let hex = try #require(samples[name])
        return try CBOR.decode(Data(hex: hex, count: hex.utf8.count / 2))
    }
    let d = Data(repeating: 1, count: 32), a = Data(repeating: 2, count: 32), e = Data(repeating: 3, count: 32)
    let member = try GroupSnapshot(sample("member_state"))
    let selected = try GroupSnapshot(sample("selected_state"))
    let other = try GroupSnapshot(sample("other_state"))
    #expect(try member.recipient(a).admitted)
    #expect(try !selected.recipient(d).admitted)
    #expect(try !other.recipient(e).admitted)
    #expect(member.kind == .add && member.candidate == selected.candidate && !member.active.isEmpty)
    #expect(member.target.map(\.entry) == [d, a] && selected.target.map(\.entry) == [d, a])
    #expect(selected.active.isEmpty && selected.requests.map(\.id) == [d] && selected.requests[0].status == .preparing)
    #expect(other.target.isEmpty && other.requests.map(\.id) == [e])
    guard case .map(var formal) = try sample("member_state"),
          case .map(var guest) = try sample("selected_state") else { throw MLSError.invalid }
    formal["base"] = nil
    #expect(throws: MLSError.self) { try GroupSnapshot(.map(formal)) }
    guest["base"] = .text(member.active)
    #expect(throws: MLSError.self) { try GroupSnapshot(.map(guest)) }
    guest["base"] = nil
    guest["target"] = .array([.text(a.hexString), .text(d.hexString)])
    #expect(throws: MLSError.self) { try GroupSnapshot(.map(guest)) }

    let event = try sample("pair_event")
    #expect(try event.field("kind").string == "pair")
    #expect(try event.field("from").string == d.hexString)
    #expect(try event.field("session").blob == selected.session)
    #expect(try event.field("round").string == selected.candidate)
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
        try #require(path == "/room/group/pair")
        try #require(body.data.hexString == samples["pair_request"])
        return (200, .map([:]))
    }
    defer { api.close() }
    try await api.sendPair(RoomAdmission(roomID: "friends", entry: d), session: selected.session,
                           round: selected.candidate, peer: a, flight: Int(event.field("flight").number),
                           data: event.field("data").blob)
}

@MainActor @Test func waitingMatchesGoSnapshotsAndReportBytes() async throws {
    let samples = try roomSamples("waiting")
    func sample(_ name: String) throws -> CBOR {
        let hex = try #require(samples[name])
        return try CBOR.decode(Data(hex: hex, count: hex.utf8.count / 2))
    }
    let now = ContinuousClock.now
    let a = try GroupSnapshot(sample("member_state"), now: now)
    let d = try GroupSnapshot(sample("waiting_state"), now: now)
    let member = try a.recipient(Data(repeating: 1, count: 32))
    let applicant = try d.recipient(Data(repeating: 4, count: 32))
    let request = try #require(d.requests.first)
    #expect(a.requests == d.requests && request.applicant == applicant)
    #expect(a.revision == 2 && a.session == d.session && a.members == d.members)
    #expect(!a.active.isEmpty && a.hash?.count == 48 && d.active.isEmpty && d.hash == nil && d.target.isEmpty)
    #expect(request.status == .checking && request.expires == now + .seconds(300) && !request.expiring)
    let pair = try #require(request.pairs.first)
    #expect(pair.member == member && pair.memberResult == .unavailable && pair.waitingResult == nil && !pair.complete)
    #expect(throws: MLSError.self) { try a.recipient(applicant.entry) }

    // Supply the synthetic device identity from Go to the report encoder.
    var sent: CBOR?
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
        try #require(path == "/room/group/report")
        sent = body
        return (200, .map([:]))
    }
    defer { api.close() }
    let bundle = try v6Device(api.native).bundle
    let own = try TrustedDevice(bundle, api.native.verify(bundle))
    let directory = AuthorizationRefresh(sid: api.site.sid, origin: api.site.origin, expires: UInt64.max,
                                         own: own, allowed: [own.id: (own, bundle)])
    let trust = RoomTrust(directory, friends: FriendList(version: 0, devices: []), pins: .init(), expires: now + .seconds(60))
    let sender = WaitingReports(a)
    defer { sender.cancel() }
    try sender.update(request, api: api, admission: RoomAdmission(roomID: "friends", entry: member.entry),
                      trust: trust, retryPending: false) { _ in Issue.record("Unexpected report failure") }
    try await wait { sent != nil }
    #expect(try sent?.data == sample("report").data)
    #expect(sent?.data.hexString == samples["report"])

    guard case .map(var fields) = try sample("waiting_state"),
          case .map(let row) = try fields["waiting"]?.items.first else { throw MLSError.invalid }
    func altered(_ key: String, _ value: CBOR?) throws -> RoomMember {
        var changed = row
        changed[key] = value
        fields["waiting"] = .array([.map(changed)])
        return try GroupSnapshot(.map(fields)).recipient(applicant.entry)
    }
    for key in ["status", "pairs", "expiring", "expires_in_ms"] {
        #expect(throws: MLSError.self) { try altered(key, nil) }
    }
    for status in ["unknown", "verification", "queued", "preparing"] {
        #expect(throws: MLSError.self) { try altered("status", .text(status)) }
    }
    #expect(throws: MLSError.self) { try altered("expires_in_ms", .uint(.max)) }
    #expect(throws: MLSError.self) { try altered("expiring", .uint(1)) }
    #expect(throws: MLSError.self) { try altered("alias", .text(member.entry.hexString)) }
    for result in [CBOR.null, .text("unknown"), .bool(true)] {
        let malformed = CBOR.map(["peer": .text(member.entry.hexString), "member_result": .text("unavailable"), "waiting_result": result])
        #expect(throws: MLSError.self) { try altered("pairs", .array([malformed])) }
    }
}

@MainActor @Test func waitingChecksSiteAuthorizationAndCompleteFriendIdentity() throws {
    let core = try v6Core(), site = try ServerConnection(invite: v6Invite())
    let ownBundle = try v6Device(core).bundle, own = try TrustedDevice(ownBundle, core.verify(ownBundle))
    let account = try core.newAccount()
    let phone = try account.issueDevice().bundle, other = try account.issueDevice().bundle
    let peer = try TrustedDevice(phone, core.verify(phone)), replacement = try TrustedDevice(other, core.verify(other))
    let status = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: UInt64.max, own: own,
                                      allowed: [own.id: (own, ownBundle), peer.id: (peer, phone), replacement.id: (replacement, other)])
    func row(_ device: TrustedDevice, account: Data? = nil) throws -> RoomMember {
        try RoomMember(.map(["entry_id": .text(MLSClient.randomID().hexString), "device": .bytes(device.id),
                             "account": .text((account ?? device.account).hexString), "admitted": .bool(false)]))
    }
    func trust(_ saved: TrustedDevice, expires: ContinuousClock.Instant = .now + .seconds(60)) throws -> RoomTrust {
        try RoomTrust(status, friends: FriendList(version: 1, devices: [saved.named("Private")]), pins: .init(), expires: expires)
    }
    let current = try trust(peer), member = try row(peer)
    try current.validate(site: site, own: own)
    #expect(current.result(for: member) == .eligible)
    #expect(try current.result(for: row(replacement)) == .eligible)
    #expect(try current.result(for: row(peer, account: own.account)) == .blocked)
    #expect(try trust(peer, expires: .now).result(for: member) == .unavailable)
    var fingerprint = peer.fingerprint
    fingerprint[fingerprint.index(before: fingerprint.endIndex)] ^= 1
    let changed = TrustedDevice(account: peer.account, root: peer.root, id: peer.id, fingerprint: fingerprint)
    #expect(changed.shortFingerprint == peer.shortFingerprint)
    #expect(try trust(changed).result(for: member) == .eligible)
    let root = TrustedDevice(account: peer.account, root: own.root, id: peer.id, fingerprint: peer.fingerprint)
    #expect(try trust(root).result(for: member) == .eligible)
    #expect(throws: ClientFailure.self) { try current.validate(site: site, own: peer) }
    let otherSite = try ServerConnection(invite: v6Invite().replacingOccurrences(of: "fixture.test", with: "other.test"))
    #expect(throws: ClientFailure.self) { try current.validate(site: otherSite, own: own) }
}

@MainActor private func chatCall(_ directory: URL) -> CallController {
    CallController(media: InterruptionMedia(), audio: CallAudioController(hardware: TestAudioHardware()),
                   cache: AttachmentCache(directory: directory),
                   sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
}

// Hold the first permit of the new round so the editor can receive input
// between the ordered switch and the point where sending is allowed again.
typealias RotateChatKeys = @MainActor (_ beforeRenewal: @MainActor () async throws -> Void) async throws -> Void

@MainActor func withRotatingChatRoom(continuous: Bool = false,
                                     _ check: @MainActor (CallController, RotateChatKeys) async throws -> Void) async throws {
    let relay = RoomRelay(), directory = URL.temporaryDirectory.appending(path: UUID().uuidString)
    let call = chatCall(directory)
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: directory) }
    let local = try await relay.join(call: call)
    _ = try await relay.join()
    try await wait { call.isConnected }
    relay.firstGrant = continuous
    try await check(call) { beforeRenewal in
        let old = try #require(local.active), grant = ReplyGate()
        defer { grant.release(); relay.intercept = nil }
        relay.intercept = { op, body, id in
            if op == "permit", id == local.admission.entryID, try body.field("round").string != old {
                await grant.wait()
            }
            return nil
        }
        let next = try relay.start()
        try await wait { local.active == next && grant.count == 1 }
        try #require(call.entry.screen == .call && call.chat.isReady == continuous && call.isConnected == continuous)
        try await beforeRenewal()
        grant.release()
        try await wait { call.isConnected && call.chat.isReady }
    }
}

@MainActor @Test func chatDraftStaysLocalUntilManuallySentAfterRotation() async throws {
    try await withRotatingChatRoom { call, rotate in
        let entry = try #require(call.chat.admission?.entryID)
        let audience = try #require(call.chatAudience)
        call.setChatDraft("等", entryID: entry)
        for edit in ["等你", "等你来", "等你来🌲"] {
            try await rotate {
                #expect(call.isSwitchingKeys && !call.showsConnectionWarning)
                guard case .updating(_, seconds: nil) = call.rotationStatus else {
                    Issue.record("The timeline should keep its history without an old countdown")
                    return
                }
                call.setChatDraft(edit, entryID: entry)
                #expect(!call.canSendChat && !call.sendChat(to: audience))
                #expect(call.chat.draft == edit && call.chat.pendingID == nil)
            }
            #expect(!call.isSwitchingKeys && !call.showsConnectionWarning)
            #expect(call.chat.draft == edit && call.chat.messages.isEmpty && call.canSendChat)
        }
        try #require(call.sendChat(to: audience))
        try await wait { call.chat.messages.last?.delivery == .sent }
        #expect(call.chat.messages.map(\.text) == ["等你来🌲"] && call.chat.draft.isEmpty)
    }
}

@MainActor @Test func rotationKeepsTheScheduleOnlyDuringABriefSameRosterSwitch() async throws {
    try await withRotatingChatRoom { call, rotate in
        try await rotate {
            #expect(call.isSwitchingKeys && !call.canSendAttachment)
            try await wait { call.status == "正在恢复语音" }
            #expect(call.showsConnectionWarning && call.rotationStatus == .unavailable)
            #expect(!call.canSendChat && !call.canSendAttachment)
        }
        guard case .current = call.rotationStatus else { throw MLSError.rejected }
        call.leave()
        #expect(!call.isSwitchingKeys && call.rotationStatus == .unavailable)
    }
}

@MainActor @Test func chatSealsForDisplayedDevicesWhileAnotherEntryWaits() async throws {
    let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir)
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call)
    try await wait { call.isConnected }
    let solo = try #require(call.chatAudience)
    #expect(call.recipients.isEmpty)
    let b = try await relay.join(), c = try await relay.join()
    let abc = try #require(call.chatAudience)
    let selection = AttachmentSelection(revision: call.attachments.selectionRevision, audience: abc)
    relay.hold = true
    let next = try relay.start()
    try await wait { [a, b, c].allSatisfy { $0.stagedRound == next } }
    // The ordered candidate arrived ahead of the permit sample. Only its
    // progress is unknown; the current schedule and editor are still valid.
    try #require(a.rotationStatus == .unavailable && call.isConnected)
    guard case .updating(_, seconds: .some) = call.rotationStatus else { throw MLSError.rejected }
    let d = try await relay.join(waiting: true)
    #expect(call.chatAudience == abc && call.recipients.map(\.id) == [b.admission.entryID, c.admission.entryID])
    #expect(d.audience == nil && call.canSendAttachment)
    var received = [String]()
    for peer in [b, c] {
        peer.received = { [id = peer.admission.entryID] sender, file, body in
            try #require(sender.entry == a.admission.entry && !file && body == Data("original".utf8))
            received.append(id)
        }
    }
    d.received = { _, _, _ in Issue.record("Waiting entry received content") }
    call.setChatDraft("original", entryID: a.admission.entryID)
    #expect(!call.sendChat(to: solo))
    #expect(call.chat.error == ClientFailure(.recipientsChanged) && call.chat.draft == "original")
    #expect(call.chat.messages.isEmpty && relay.chatRounds.isEmpty)
    let old = try #require(a.active)
    try #require(call.sendChat(to: abc))
    call.setChatDraft("next edit", entryID: a.admission.entryID)
    try await wait { call.chat.messages.first?.delivery == .sent }
    #expect(call.chat.draft == "next edit" && call.chat.messages.first?.text == "original")
    #expect(received.sorted() == [b.admission.entryID, c.admission.entryID] && relay.chatRounds == [old])
    relay.hold = false
    try relay.broadcast()
    try await wait { a.active == next && a.permitted }
    #expect(selection.isCurrent(revision: call.attachments.selectionRevision, audience: call.chatAudience))
    try relay.remove(c)
    try await wait { a.permitted && a.entries.count == 2 }
    #expect(!selection.isCurrent(revision: call.attachments.selectionRevision, audience: call.chatAudience))
    #expect(!call.sendChat(to: abc) && call.chat.draft == "next edit")
    #expect(call.recipients.map(\.id) == [b.admission.entryID] && relay.chatRounds == [old])
    let scope = try #require(call.chat.messages.first?.scope)
    #expect(scope.author.entry == a.admission.entry && scope.author.identity == .own)
    #expect(scope.audience == abc && scope.recipients.map(\.entry) == [b.admission.entry, c.admission.entry])
    let current = try #require(call.chatAudience)
    #expect(!call.sendChat(to: current) && call.chat.draftAudience == abc)
    let stale = DraftReview(text: call.chat.draft, audience: current)
    call.setChatDraft("edited", entryID: a.admission.entryID)
    #expect(!call.sendChat(to: current, review: stale) && call.chat.draftAudience == abc)
    b.received = { _, _, data in try #require(data == Data("edited".utf8)) }
    let confirmed = DraftReview(text: "edited", audience: current)
    try #require(call.sendChat(to: current, review: confirmed))
    try await wait { call.chat.messages.last?.delivery == .sent }
    #expect(call.chat.draftAudience == nil && call.chat.messages.last?.scope?.recipients.count == 1)
}

// Use the real reserve/catalog/state parsers and stop before external chunk I/O.
@MainActor private final class ChatFileRelay {
    let admission: RoomAdmission
    let round: String
    var loseFirstCancel = false
    private var row = [String: CBOR]()
    private(set) var read = false
    private(set) var cancellations = 0
    private(set) var cancelled = false
    init(_ admission: RoomAdmission, round: String) {
        self.admission = admission
        self.round = round
    }

    func respond(_ path: String, _ request: CBOR) throws -> (Int, CBOR) {
        switch path {
        case "/files/catalog":
            let revision: UInt64 = row.isEmpty ? 1 : (cancelled ? 3 : 2)
            return (200, .map(["revision": .uint(revision), "files": .array(row.isEmpty ? [] : [.map(row)])]))
        case "/files/reserve":
            try #require(request.field("round").string == round && row.isEmpty)
            let transfer = CBOR.text(String(repeating: "1", count: 64))
            row = try ["room_id": .text(admission.roomID), "id": request.field("id"), "transfer_id": transfer,
                       "ciphertext_size": request.field("size"), "ciphertext_sha384": request.field("sha384"),
                       "state": .text("reserved"), "revision": .uint(1), "uploaded_chunks": .uint(0),
                       "updated_at": .uint(1), "completed_at": .uint(0),
                       "expires_at": .uint(UInt64(Date().timeIntervalSince1970) + 900)]
            return (200, .map(["transfer_id": transfer]))
        case "/files/state":
            if read { throw URLError(.timedOut) }
            read = true
            return (200, .map(["file": .map(row), "chunk_sha384": .array([])]))
        case "/files/cancel":
            cancellations += 1
            if loseFirstCancel && cancellations == 1 { throw URLError(.timedOut) }
            cancelled = true
            row["state"] = .text("cancelled")
            row["revision"] = .uint(2)
            return (200, .map(row))
        default: throw CancellationError()
        }
    }
}

@MainActor @Test(.serialized, arguments: ["cancelBeforeSeal", "clearBeforeSeal", "lostCancelBeforeSeal",
                             "cancelSealed", "clearSealed", "cancelAfterAck", "noCancellation",
                             "leaveSealed", "failureSealed"])
func cancellingAnAttachmentPreservesTheChatChain(_ action: String) async throws {
    let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    let cache = AttachmentCache(directory: dir.appending(path: "cache"))
    let call = CallController(media: InterruptionMedia(), audio: CallAudioController(hardware: TestAudioHardware()),
                              cache: cache, sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    var pending: CheckedContinuation<(Int, CBOR), Never>?
    defer {
        pending?.resume(returning: (200, .null))
        call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir)
    }
    let a = try await relay.join(call: call), b = try await relay.join()
    try await wait { call.isConnected }
    let audience = try #require(a.audience)
    let file = try ChatFileRelay(a.admission, round: #require(a.active))
    file.loseFirstCancel = action == "lostCancelBeforeSeal"
    relay.files = file.respond
    var descriptors = 0, texts = [String]()
    b.received = { _, descriptor, body in
        if descriptor { descriptors += 1 }
        else { texts.append(String(decoding: body, as: UTF8.self)) }
    }
    let beforeSeal = action.hasSuffix("BeforeSeal")
    relay.chatReply = { await withCheckedContinuation { pending = $0 } }
    if beforeSeal {
        call.setChatDraft("waiting", entryID: a.admission.entryID)
        try #require(call.sendChat(to: audience))
    }
    let source = dir.appending(path: "fixture.bin")
    try Data([1, 2, 3]).write(to: source)
    let attachments = call.attachments
    let choice = AttachmentSelection(revision: attachments.selectionRevision, audience: audience)
    try #require(attachments.send(source: source, selection: choice))
    try await wait { pending != nil && file.read && call.chat.pendingID != nil }
    #expect(attachments.unpublished.count == (beforeSeal ? 1 : 0))
    #expect(descriptors == (beforeSeal ? 0 : 1))
    call.setChatDraft("a new draft", entryID: a.admission.entryID)
    if action == "leaveSealed" || action == "failureSealed" {
        var ended: ClientFailure?
        call.onEnd = { ended = $0 }
        if action == "leaveSealed" {
            call.leave()
            #expect(a.stopped && !call.isConnected && attachments.states.isEmpty)
            pending?.resume(returning: (200, .null))
        } else {
            // A genuinely failed, already sealed step must still retire the
            // chain. Cancelling file work is the only nonfatal case here.
            pending?.resume(returning: (503, .text("UNAVAILABLE")))
        }
        pending = nil
        try await wait { a.stopped }
        await call.cleanup?.value
        #expect(ended == (action == "leaveSealed" ? nil : ClientFailure(.chatSendFailed)))
        #expect(!call.canSendChat && descriptors == 1 && relay.chatRounds.count == 1)
        return
    }
    if action.hasPrefix("clear") {
        try cache.clearAll()
        attachments.cacheWasCleared()
        #expect(attachments.states.isEmpty && cache.size() == 0)
    } else if action != "cancelAfterAck" && action != "noCancellation" {
        attachments.cancelPreparation()
        if beforeSeal {
            try await wait { file.cancellations == 1 }
            #expect(call.chat.pendingID != nil && descriptors == 0)
        }
    }
    relay.chatReply = nil
    pending?.resume(returning: (200, .null))
    pending = nil
    try await wait { !attachments.isSending && call.chat.pendingID == nil }
    try #require(call.isConnected && a.permitted)
    if action == "cancelAfterAck" {
        attachments.cancelUpload(try #require(call.chat.messages.last?.attachment))
    } else if file.loseFirstCancel {
        let info = try #require(attachments.unpublished.first)
        try await wait { file.cancellations == 1 && attachments.canCancel(info) }
        #expect(attachments.states[info.id]?.phase == .cancelling && !attachments.canRetry(info))
        attachments.cancelUpload(info)
    }
    if action != "noCancellation" {
        try await wait { file.cancelled && attachments.unpublished.isEmpty }
        #expect(file.cancellations == (file.loseFirstCancel ? 2 : 1))
        if beforeSeal { #expect(attachments.states.isEmpty) }
    }
    #expect(call.chat.messages.count == 1 && call.chat.messages.first?.delivery == .sent)
    #expect(call.chat.draft == "a new draft")
    try #require(call.sendChat(to: audience))
    try await wait { call.chat.messages.last?.delivery == .sent }
    #expect(texts == (beforeSeal ? ["waiting", "a new draft"] : ["a new draft"]))
    #expect(descriptors == (beforeSeal ? 0 : 1))
    #expect(relay.chatRounds.count == 2)
}

@MainActor @Test func attachmentAndTextShareTheChainAcrossAChange() async throws {
    for expanding in [false, true] {
        let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let call = chatCall(dir)
        var pending: CheckedContinuation<(Int, CBOR), Never>?
        defer {
            pending?.resume(returning: (200, .null))
            call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir)
        }
        let a = try await relay.join(call: call), b = try await relay.join()
        try await wait { call.isConnected }
        let d = try await relay.join(waiting: true)
        let original = try #require(a.audience), old = try #require(a.active)
        var textCount = 0, fileCount = 0
        b.received = { sender, file, body in
            if file {
                var descriptor = try AttachmentDescriptor(packet: body, audience: original, room: a.admission.roomID,
                                                          sender: sender.entry.hexString)
                defer { descriptor.clearKey() }
                fileCount += 1
            } else { textCount += 1 }
        }
        d.received = { _, _, _ in Issue.record("Waiting entry received a message") }
        // Use production file preparation, reserve/state parsing and chat.
        // Stop before external chunk I/O, covered by TestContentAcrossAdmission.
        let file = ChatFileRelay(a.admission, round: old)
        relay.files = file.respond
        let source = dir.appendingPathComponent("fixture.bin")
        try Data([1, 2, 3]).write(to: source)
        let selection = AttachmentSelection(revision: call.attachments.selectionRevision, audience: original)
        try #require(call.attachments.send(source: source, selection: selection))
        relay.chatReply = { await withCheckedContinuation { pending = $0 } }
        call.setChatDraft("first", entryID: a.admission.entryID)
        try #require(call.sendChat(to: original))
        try await wait { pending != nil && file.read && call.attachments.unpublished.count == 1 }
        #expect(textCount == 1 && fileCount == 0 && relay.chatRounds == [old])
        if expanding {
            _ = try await relay.join()
        } else {
            let rotated = try relay.start()
            try await wait { a.active == rotated && a.permitted }
        }
        let current = try #require(a.active)
        relay.chatReply = nil
        pending?.resume(returning: (200, .null))
        pending = nil
        if expanding {
            try await wait { file.cancelled }
            #expect(fileCount == 0 && relay.chatRounds == [old])
            #expect(call.attachments.error == ClientFailure(.recipientsChanged))
        } else {
            try await wait { !call.attachments.isSending }
            #expect(!file.cancelled && fileCount == 1 && relay.chatRounds == [old, current])
            #expect(call.chat.messages.last?.attachment?.audience == original)
            #expect(call.chat.messages.last?.delivery == .sent)
        }
        #expect(a.permitted && call.chat.messages.first?.delivery == .sent && d.audience == nil)
    }
}

@MainActor @Test func rejectedChatPreservesOrderedDeliveryAndRequiresManualResend() async throws {
    let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir)
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call), b = try await relay.join()
    try await wait { call.isConnected }
    let old = try #require(a.active), displayed = try #require(call.chatAudience)
    let queued = try b.core.sealText("accepted before switch")
    let late = try b.core.sealText("too late")
    var delivered = 0
    b.received = { _, file, body in
        try #require(!file && body == Data("manual".utf8))
        delivered += 1
    }
    // The relay has committed. The old send is denied and /state returns
    // the replacement before the ordered old chat and switch reach A.
    relay.delayDecision = true
    let next = try relay.start()
    try await wait { relay.decisionPending }
    call.setChatDraft("manual", entryID: a.admission.entryID)
    try #require(call.sendChat(to: displayed))
    try await wait { a.awaitingSwitch && call.chat.messages.first?.delivery == .failed }
    let failed = try #require(call.chat.messages.first?.messageID)
    #expect(call.chat.error == ClientFailure(.chatSendFailed) && call.chat.draft.isEmpty)
    #expect(!a.permitted && a.active == old && a.stagedRound == next)
    call.restoreFailedChat(failed, entryID: a.admission.entryID)
    #expect(!call.sendChat(to: displayed))
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID, round: old, packet: queued)
    try relay.deliverDecision()
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID, round: old, packet: late)
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID, round: next,
                          packet: b.core.sealText("new chain"))
    try await wait { a.permitted && a.active == next }
    #expect(call.chat.messages.map(\.text) == ["manual", "accepted before switch", "new chain"])
    let firstPeer = try #require(call.chat.messages[1].scope?.author)
    #expect(firstPeer.entry == b.admission.entry && firstPeer.fingerprint == call.chat.messages[1].identity.fingerprint)
    #expect(call.currentAuthor(of: call.chat.messages[1])?.id == b.admission.entryID)
    #expect(call.chat.draftAudience == displayed && call.chatAudience == displayed)
    #expect(call.chat.draft == "manual" && delivered == 0 && relay.chatRounds == [old])
    try #require(call.sendChat(to: call.chatAudience))
    try await wait { call.chat.messages.last?.delivery == .sent }
    #expect(delivered == 1 && relay.chatRounds == [old, next] && call.chat.messages.first?.delivery == .failed)
}

@MainActor @Test func oldChatReplyCannotRetargetOrStopAnExpandedRoster() async throws {
    for success in [false, true] {
        let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let call = chatCall(dir)
        var pending: CheckedContinuation<(Int, CBOR), Never>?
        defer {
            pending?.resume(returning: (403, .text("DENIED")))
            call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir)
        }
        let a = try await relay.join(call: call)
        try await wait { call.isConnected }
        let solo = try #require(call.chatAudience), old = try #require(a.active)
        relay.chatReply = { await withCheckedContinuation { pending = $0 } }
        call.setChatDraft("solo", entryID: a.admission.entryID)
        try #require(call.sendChat(to: solo))
        try await wait { pending != nil }
        let b = try await relay.join()
        let fresh = a.active
        var received = 0
        b.received = { _, _, body in
            try #require(body == Data("fresh".utf8))
            received += 1
        }
        relay.chatReply = nil
        pending?.resume(returning: success ? (200, .null) : (403, .text("DENIED")))
        pending = nil
        try await wait { call.chat.pendingID == nil }
        #expect(call.chat.messages.first?.delivery == (success ? .sent : .failed))
        #expect(call.chat.draft.isEmpty && a.permitted && a.active == fresh && received == 0)
        call.setChatDraft("fresh", entryID: a.admission.entryID)
        #expect(!call.sendChat(to: solo) && relay.chatRounds == [old])
        try #require(call.sendChat(to: call.chatAudience))
        try await wait { call.chat.messages.last?.delivery == .sent }
        #expect(received == 1 && relay.chatRounds.count == 2)
    }
}

@MainActor @Test(.serialized, arguments: [false, true])
func failedChatWithoutVerifiedReplacementEndsTheSpentChain(wrongHash: Bool) async throws {
    let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = chatCall(dir)
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call)
    try await wait { call.isConnected }
    var ended: ClientFailure?
    call.onEnd = { ended = $0 }
    if wrongHash {
        relay.delayDecision = true
        relay.mismatchQueryHash = true
        try relay.start()
        try await wait { relay.decisionPending }
    } else {
        relay.chatReply = { (429, .text("BUSY")) }
    }
    call.setChatDraft("once", entryID: a.admission.entryID)
    try #require(call.sendChat(to: call.chatAudience))
    try await wait { a.stopped }
    #expect(ended == ClientFailure(.chatSendFailed) && !call.canSendChat && relay.chatRounds.count == 1)
    #expect(throws: MLSError.self) { try a.core.sealText("blocked") }
}

@MainActor @Test func receptionDiagnosticsFollowThePermittedMemberAndRound() async throws {
    let relay = RoomRelay(), call = TestCueOutput().call(InterruptionMedia())
    defer { call.leave(); relay.close() }
    let own = try await relay.join(call: call), peer = try await relay.join()
    let id = peer.admission.entryID
    let round = try #require(own.active)
    let now = ContinuousClock.now
    let track = CallTrackDiagnostic(id: "mic", entryID: id, muted: false, subscribed: true, playable: true, quality: .good,
                                    jitterMS: CallTrackDiagnostic.milliseconds(0.015), packetsReceived: 17,
                                    packetsLost: 2, lastAuthenticatedNS: 1_000_000)
    let sample = CallReceptionSample(round: round, tracks: [track], sampledAt: now)
    call.event(.trackDiagnostics(sample))
    let visible = try #require(call.receivedTracks(for: id, at: now).first)
    #expect(visible.id == "mic" && visible.jitterMS == 15 && visible.packetsReceived == 17 && visible.packetsLost == 2)
    #expect(visible.voiceAge(nowNS: 3_001_000_000) == .seconds(3))
    #expect(visible.voiceAge(nowNS: 0) == nil)
    #expect(CallTrackDiagnostic.milliseconds(-1) == nil && CallTrackDiagnostic.milliseconds(.infinity) == nil)
    #expect(call.receivedTracks(for: id, at: now + .seconds(3)).isEmpty)
    #expect(call.receivedTracks(for: own.admission.entryID, at: now).isEmpty)
    #expect(call.receivedTracks(for: "other", at: now).isEmpty)
    call.toggleListening()
    call.toggleListening()
    #expect(call.receivedTracks(for: id).isEmpty)
    call.event(.trackDiagnostics(sample))
    call.event(.audioSystem(.interrupted))
    #expect(call.receivedTracks(for: id).isEmpty)
    call.resumeAudio()
    try await wait { call.audioInterruption == nil }
    #expect(call.receivedTracks(for: id).isEmpty)
    _ = try await relay.join()
    #expect(own.active != round)
    call.event(.trackDiagnostics(sample))
    #expect(call.receivedTracks(for: id, at: now).isEmpty)
    call.leave()
    #expect(call.receivedTracks(for: id).isEmpty)
}

@MainActor @Test func quietFiveMemberDiagnosticsOnlyRefreshDetails() async throws {
    let relay = RoomRelay(), call = TestCueOutput().call()
    defer { call.leave(); relay.close() }
    let own = try await relay.join(call: call)
    for _ in 0..<4 { _ = try await relay.join() }
    try await wait { call.isConnected && call.members.count == 5 }
    let id = try #require(call.recipients.first?.id)
    let sample = CallReceptionSample(round: own.active, tracks: [])
    call.event(.trackDiagnostics(sample))
    var notifications = 0
    let observer = call.objectWillChange.sink { notifications += 1 }
    defer { observer.cancel() }
    // SwiftUI subscribes to different observable properties for the member
    // tiles and the expanded panel. Neither should depend on a full-call tick.
    let tiles = Mutex(0), details = Mutex(0)
    withObservationTracking {
        _ = call.delayedAudioMembers
    } onChange: { tiles.withLock { $0 += 1 } }
    withObservationTracking {
        _ = call.receivedTracks(for: id)
    } onChange: { details.withLock { $0 += 1 } }
    for _ in 0..<10 { call.event(.trackDiagnostics(sample)) }
    #expect(notifications == 0 && details.withLock { $0 } == 0)
    var track = CallTrackDiagnostic(id: "voice", entryID: id, muted: false, subscribed: true,
                                    playable: true, quality: .good, packetsReceived: 11)
    call.event(.trackDiagnostics(.init(round: own.active, tracks: [track])))
    #expect(call.receivedTracks(for: id).first?.packetsReceived == 11)
    track.packetsReceived = 12
    track.quality = .poor
    call.event(.trackDiagnostics(.init(round: own.active, tracks: [track])))
    #expect(call.receivedTracks(for: id).first?.packetsReceived == 12)
    #expect(call.attachments.networkPolicy == .constrained)
    #expect(notifications == 0 && details.withLock { $0 } == 1 && tiles.withLock { $0 } == 0)
}

@MainActor @Test(.serialized, arguments: [true, false])
func delayedVoiceRetriesOnlyTheMissingMember(duringEntry: Bool) async throws {
    let relay = RoomRelay(), media = InterruptionMedia()
    media.isAudioReady = !duringEntry
    let call = CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                              sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }),
                              audioReadyTimeout: .milliseconds(20))
    defer { call.leave(); relay.close() }
    let first = try await relay.join(), second = try await relay.join(), own = try await relay.join(call: call)
    if duringEntry {
        try await wait { call.audioStartDelayed }
        #expect(call.entry.screen == .connecting && !call.chat.isReady && !call.canToggleMicrophone)
        call.event(.trackDiagnostics(.init(round: "previous", tracks: []), subscriptionFailed: true))
        #expect(!own.stopped && call.entry.screen == .connecting)
    } else {
        try await wait { call.isConnected }
    }
    let missing = first.admission.entryID, healthy = second.admission.entryID
    let track = CallTrackDiagnostic(id: "a", entryID: missing, muted: false, subscribed: duringEntry,
                                    playable: false, quality: .good)
    let other = CallTrackDiagnostic(id: "b", entryID: healthy, muted: false, subscribed: true,
                                    playable: true, quality: .good)
    let changes = Mutex(0)
    withObservationTracking {
        _ = call.delayedAudioMembers
    } onChange: { changes.withLock { $0 += 1 } }
    let now = ContinuousClock.now
    for offset in 0...3 {
        let sample = CallReceptionSample(round: own.active, tracks: [track, other], sampledAt: now - .seconds(3 - offset))
        call.event(.trackDiagnostics(sample, subscriptionFailed: !duringEntry && offset == 0))
        if offset < 3 { #expect(call.delayedAudioMembers.isEmpty && changes.withLock { $0 } == 0) }
    }
    #expect(changes.withLock { $0 } == 1)
    #expect(call.delayedAudioMembers.map(\.id) == [missing])
    #expect(call.isConnected == !duringEntry && call.error == nil)
    call.retryAudio(for: healthy)
    #expect(media.audioRetries.isEmpty)
    call.retryAudio(for: duringEntry ? nil : missing)
    call.retryAudio()
    #expect(media.audioRetries == [[missing]] && call.delayedAudioMembers.isEmpty)
    var recovered = track
    recovered.subscribed = true
    recovered.playable = true
    media.isAudioReady = true
    call.event(.trackDiagnostics(.init(round: own.active, tracks: [recovered, other])))
    #expect(call.isConnected && call.chat.isReady && !call.audioStartDelayed)
    #expect(call.delayedAudioMembers.isEmpty && media.connections == 1)
    #expect(call.receivedTracks(for: missing).first?.playable == true)
}

@MainActor @Test func delayedVoiceClearsOnMuteRecoveryOrRosterChange() async throws {
    let reception = CallReception()
    var track = CallTrackDiagnostic(id: "a", entryID: "one", muted: false, subscribed: false,
                                    playable: false, quality: .good)
    var time = ContinuousClock.now
    func tick(_ tracks: [CallTrackDiagnostic], round: String = "original") {
        reception.record(.init(round: round, tracks: tracks, sampledAt: time))
        time += .seconds(1)
    }
    func delayed() {
        for _ in 0..<4 { tick([track]) }
        #expect(reception.delayed == ["one"])
    }
    delayed()
    var muted = track
    muted.muted = true
    tick([muted])
    #expect(reception.delayed.isEmpty)
    delayed()
    tick([])
    #expect(reception.delayed.isEmpty)
    delayed()
    tick([track], round: "new")
    #expect(reception.delayed.isEmpty)
    delayed()
    time += .seconds(5)
    tick([track])
    #expect(reception.delayed.isEmpty)
    delayed()
    track.subscribed = true
    track.playable = true
    tick([track])
    #expect(reception.delayed.isEmpty)

    // A stalled monitor must also clear the hint without another tick.
    reception.reset()
    track.playable = false
    time = .now - .seconds(6)
    delayed()
    try await wait { reception.delayed.isEmpty }
    #expect(reception.sample == nil)
}

@MainActor @Test func waitingKeepsActiveCallAndStagedRotationIndependent() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), visitorMedia = InterruptionMedia()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    func controller(_ media: InterruptionMedia) -> CallController {
        CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                       cache: AttachmentCache(directory: dir),
                       sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    }
    let call = controller(media), visitor = controller(visitorMedia)
    defer { call.leave(); visitor.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call), b = try await relay.join(), c = try await relay.join()
    let tx = try transmitter(a), original = a.active, deadline = a.hardDeadline, audience = a.audience
    let oldLease = a.lease
    call.setChatDraft("still here", entryID: a.admission.entryID)
    call.setMemberVolume(155, for: b.admission.entryID)
    call.toggleListening()
    let settings = call.playback
    relay.hold = true
    let rotation = try relay.start()
    try await wait { a.stagedRound == rotation && b.stagedRound == rotation && c.stagedRound == rotation }
    relay.missing = [a.admission.entryID, b.admission.entryID]
    let d = try await relay.join(call: visitor, waiting: true)
    try #require(visitor.phase == .securing && visitor.verificationTargets.isEmpty && visitor.requests.count == 1)
    #expect(d.verificationTargets.isEmpty)
    #expect(!d.permitted && d.active == nil && d.media == nil && d.stagedRound == nil && d.audience == nil)
    #expect(visitorMedia.connections == 0 && !visitor.canToggleMicrophone && !visitor.canSendAttachment && !visitor.sendChat(to: visitor.chatAudience))
    #expect(throws: MLSError.self) { try d.core.sealText("waiting") }
    #expect(throws: MLSError.self) { try d.core.beginPermit(round: Data(hex: #require(original), count: 32), state: 0) }
    #expect(c.requests.first?.status == .checking && c.verificationTargets.count == 2)
    let e = try await relay.join(waiting: true)
    #expect(d.requests.map(\.id) == [d.admission.entry] && e.requests.map(\.id) == [e.admission.entry])
    #expect(call.requests.map(\.id) == [d.admission.entry, e.admission.entry] && call.verificationTargets.count == 2)
    #expect(call.members.count == 3 && call.phase == .active && call.canToggleMicrophone && call.canSendChat && call.canSendAttachment)
    let applicant = try #require(a.requests.first?.applicant)
    a.updateTrust(try relay.trust(a.admission.entryID, missing: [applicant.device]))
    a.api.onMemberRemoval? { $0.entry == d.admission.entry }
    try relay.broadcast() // Already queued before the removal callback.
    #expect(call.requests.map(\.id) == [e.admission.entry] && a.stagedRound == rotation)
    try relay.remove(d)
    try await wait { d.stopped && visitor.phase == .idle }
    try await wait { a.lease != oldLease }
    #expect(a.permitted && a.active == original && a.audience == audience && a.hardDeadline == deadline)
    #expect(try sealSample(tx, round: a.active).count == 33)
    #expect(call.playback == settings && call.canSendChat && media.connections == 1 && !media.invalidated)
    relay.hold = false
    try relay.broadcast()
    try await wait { [a, b, c].allSatisfy { $0.active == rotation && $0.permitted } }
    #expect(a.requests.map(\.id) == [e.admission.entry] && a.audience == audience && call.playback == settings)
    a.api.onMemberRemoval? { $0.entry == c.admission.entry }
    #expect(!tx.permitted && a.active == nil && a.lease == nil && a.graceUntil <= .now && a.requests.isEmpty)
    try relay.remove(c)
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        try await c.api.permit(c.admission, session: relay.session, round: rotation, boxes: .array([.null, .null]),
                               trustBoxes: .array(Array(repeating: .bytes(Data(repeating: 1, count: 42)), count: 2)))
    }
    try await wait { c.stopped && a.permitted && b.permitted && a.entries.count == 2 && e.requests.first?.pairs.count == 2 }
    #expect(a.requests.map(\.id) == [e.admission.entry] && !e.permitted)
    try relay.remove(e)
    #expect(call.requests.isEmpty && call.isConnected)
    await visitor.cleanup?.value
    call.leave()
    await call.cleanup?.value
}

@MainActor @Test func waitingPreservesBindingsAndControlsUntilFormalTrustIsLost() async throws {
    let relay = RoomRelay(), output = TestCueOutput(), media = InterruptionMedia()
    let call = output.call(media)
    defer { call.leave(); relay.close() }
    let a = try await relay.join(), b = try await relay.join(call: call), c = try await relay.join()
    let tx = try transmitter(a)
    let listener = try #require(b.media)
    try #require(listener.restrict(microphone: false, listening: true))
    let rx = try listener.bind(entry: a.admission.entry, transmit: false)
    let muted = try listener.bind(entry: b.admission.entry, transmit: true)
    call.setMemberVolume(155, for: a.admission.entryID)
    var switches = [Bool](), gains = [Double]()
    let mic = call.$isMuted.removeDuplicates().sink { switches.append($0) }
    let mix = call.$playback.removeDuplicates().sink { gains.append($0.gain(for: a.admission.entryID)) }
    defer { mic.cancel(); mix.cancel() }

    func exchange() throws {
        try #require(!muted.permitted && call.isMuted && call.isConnected && call.canSendAttachment)
        guard case let .frame(data, valid) = rx.process(try sealSample(tx, round: a.active)), valid(),
              data == Data([0xf8, 0xff, 0xfe]) else { throw MLSError.rejected }
    }
    try exchange()
    relay.missing = [b.admission.entryID]
    let d = try await relay.join(waiting: true)
    #expect(!output.playing)
    for turn in 0..<2 {
        relay.hold = true
        let next = try relay.start()
        try await wait { [a, b, c].allSatisfy { $0.stagedRound == next } }
        for _ in 0..<40 { try relay.broadcast() }
        try exchange()
        if turn == 0 {
            call.toggleListening()
            #expect(!output.playing)
            call.toggleListening()
            #expect(!output.playing)
        }
        relay.hold = false
        try relay.broadcast()
        try await wait { [a, b, c].allSatisfy { $0.active == next && $0.permitted } }
        try exchange()
        #expect(call.requests.map(\.id) == [d.admission.entry] && !output.playing)
        #expect(d.media == nil && d.audience == nil && !d.permitted)
    }
    #expect(switches == [true] && gains == [1.55, 0, 1.55])
    #expect(media.connections == 1 && !media.suspended && !media.invalidated)

    let late = try sealSample(tx, round: a.active)
    let formal = try #require(b.members.first { $0.entry == c.admission.entry })
    b.updateTrust(try relay.trust(b.admission.entryID, unavailable: [formal.device]))
    #expect(b.stopped && !b.permitted && !rx.permitted && !output.playing && media.invalidated)
    if case .frame = rx.process(late) { Issue.record("Lost formal trust still allowed delivery") }
    try relay.remove(b)
    try await wait { a.permitted && c.permitted && a.entries.count == 2 && d.requests.first?.pairs.count == 2 }
    #expect(!tx.permitted && a.graceUntil <= .now && !d.permitted)
    await call.cleanup?.value
}

@MainActor @Test func verificationStaysWithBothEntriesWhileOthersComeAndGo() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), b = try await relay.join()
    let target = try #require(a.verificationTargets.first)
    let reverse = try #require(b.verificationTargets.first)
    #expect(target.outgoing == reverse.incoming)
    let d = try await relay.join(waiting: true)
    #expect(a.verificationTargets == [target] && d.verificationTargets.isEmpty)
    try relay.select(d)
    try await wait { a.permitted && a.entries.count == 3 && b.permitted && d.permitted }
    #expect(a.verificationTargets.contains(target) && b.verificationTargets.contains(reverse))
    let round = try relay.start()
    try await wait { a.active == round && a.permitted && b.permitted }
    #expect(a.verificationTargets.contains(target))
    try relay.remove(d)
    try await wait { a.entries.count == 2 && a.permitted && b.permitted }
    #expect(a.verificationTargets == [target] && b.verificationTargets == [reverse])
    try relay.remove(b)
    try await wait { a.entries.count == 1 && a.permitted }
    #expect(a.verificationTargets.isEmpty)
}

@MainActor @Test func additionalDeviceNeverInheritsThePreviousDevicesLabelOrRewritesChat() async throws {
    let relay = RoomRelay(), call = TestCueOutput().call(InterruptionMedia())
    defer { call.leave(); relay.close() }
    let core = try v6Core(), account = try core.newAccount()
    func issued() throws -> LocalDevice {
        let d = try account.issueDevice()
        return try LocalDevice(bundle: d.bundle, keys: d.keys, syncKey: account.syncKey)
    }
    let phone = try issued(), desktop = try issued()
    let old = try TrustedDevice(phone.bundle, core.verify(phone.bundle))
    let next = try TrustedDevice(desktop.bundle, core.verify(desktop.bundle))
    let a = try await relay.join(call: call)
    a.memberName = { _ in "Public" }
    try relay.known.pin([old])
    try relay.known.verify(old.named("Peer"), previousLabel: nil)
    let b = try await relay.join(identity: phone)
    func author(_ group: GroupSession) -> RoomIdentity? {
        call.members.first { $0.id == group.admission.entryID }?.identity
    }
    try await wait { call.security.level == .verified && author(b)?.label == "Peer" }
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID,
                          round: #require(b.active), packet: b.core.sealText("first"))
    let previous = try #require(author(b))
    try relay.remove(b)
    try await wait { a.entries.count == 1 && a.permitted }
    try relay.known.pin([next])
    relay.unverified.insert(next.id)
    let c = try await relay.join(identity: desktop)
    let expected = RoomIdentity.guest(name: "Public", fingerprint: next.fingerprint, account: next.account, newDevice: true)
    try await wait { call.security.level == .limited && author(c) == expected }
    try relay.deliverChat(from: c.admission.entryID, to: a.admission.entryID,
                          round: #require(c.active), packet: c.core.sealText("second"))
    let round = try relay.start()
    try await wait { a.active == round && c.active == round && a.permitted && c.permitted }
    #expect(author(c) == expected && call.security.level == .limited)
    try relay.known.verify(next.named("Peer"), previousLabel: "Peer")
    relay.unverified.remove(next.id)
    a.updateTrust(try relay.trust(a.admission.entryID))
    try await wait { call.security.level == .verified && author(c)?.label == "Peer" }
    #expect(author(c)?.isNewDevice == false && author(c)?.fingerprint == next.fingerprint)
    #expect(call.chat.messages.map(\.identity) == [previous, expected])
}

@MainActor @Test func localRemovalChangesTrustReportsWithoutChangingVoiceOrChat() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), b = try await relay.join()
    let base = try #require(a.active), target = try #require(a.verificationTargets.first)
    let tx = try transmitter(a)
    try await wait { a.security.level == .verified && b.security.level == .verified }
    var changes = [RoomSecurity.Level]()
    a.securityChanged = { changes.append($0) }
    a.updateTrust(try relay.trust(a.admission.entryID, missing: [target.peer.id]))
    #expect(a.permitted && a.active == base && a.security.level == .limited && tx.permitted)
    #expect(a.security.mine.first?.status == .checkDevice)
    try await wait { b.security.level == .limited }
    #expect(b.security.mine.first?.status == .waiting)
    let msg = try a.core.sealText("still here")
    #expect(try b.core.openChat(msg, from: a.admission.entry).body == Data("still here".utf8))
    a.updateTrust(try relay.trust(a.admission.entryID))
    try await wait { a.security.level == .verified && b.security.level == .verified }
    #expect(changes == [.limited, .verified] && a.permitted && b.permitted)
    a.updateTrust(try relay.trust(a.admission.entryID, unavailable: [target.peer.id]))
    #expect(a.stopped && !tx.permitted)
}

@MainActor @Test func waitingBatchesOnlyChangedDirectionsAndIgnoresLateReplies() async throws {
    let relay = RoomRelay()
    var delayed: CheckedContinuation<(Int, CBOR), Never>?
    defer { delayed?.resume(returning: (403, .text("DENIED"))); relay.close() }
    let a = try await relay.join(), b = try await relay.join(), c = try await relay.join()
    let round = a.active
    relay.report = { body in
        if try body.field("results").items.count == 3 && delayed == nil {
            return await withCheckedContinuation { delayed = $0 }
        }
        return (200, .map([:]))
    }
    let d = try await relay.join(waiting: true)
    let id = d.admission.entryID
    func fromD() -> [CBOR] { relay.reports.filter { (try? $0.field("entry_id").string) == id } }
    try await wait { delayed != nil && relay.reports.filter { (try? $0.field("request_id").string) == id }.count == 4 }
    let first = try #require(fromD().first)
    #expect(try first.field("request_id").string == id)
    let initial = try first.field("results").items
    #expect(try initial.map { try $0.field("peer").string } == [a, b, c].map { $0.admission.entryID })
    #expect(try initial.map { try $0.field("device").blob } == a.members.map(\.device))
    for row in initial {
        #expect(try row.field("seq").number == 1)
        #expect(try row.field("result").string == "eligible")
    }
    let peers = d.members
    d.updateTrust(try relay.trust(id, unavailable: [peers[0].device, peers[1].device]))
    try await wait { fromD().count == 2 }
    let changed = try fromD()[1].field("results").items
    #expect(try changed.map { try $0.field("seq").number } == [2, 2, 1])
    #expect(try changed.map { try $0.field("result").string } == ["unavailable", "unavailable", "eligible"])
    delayed?.resume(returning: (401, .text("LOGIN_EXPIRED")))
    delayed = nil
    relay.report = nil
    d.updateTrust(try relay.trust(id, unavailable: [peers[1].device]))
    try await wait { fromD().count == 3 }
    let saved = try fromD()[2].field("results").items
    #expect(saved.count == 1)
    #expect(try saved[0].field("peer").string == a.admission.entryID)
    #expect(try saved[0].field("seq").number == 3)
    #expect(try saved[0].field("result").string == "eligible")
    d.updateTrust(try relay.trust(id))
    try await wait { fromD().count == 4 }
    #expect(try fromD()[3].field("results").items.map { try $0.field("peer").string } == [b.admission.entryID])
    try relay.broadcast()
    try relay.broadcast()
    #expect(!d.stopped && !d.permitted && a.permitted && a.active == round)
    try relay.remove(c)
    try await wait { fromD().count == 5 && a.permitted }
    let fresh = fromD()[4]
    #expect(try fresh.field("roster_revision").number > first.field("roster_revision").number)
    #expect(try fresh.field("results").items.map { try $0.field("seq").number } == [1, 1])
}

@MainActor @Test func waitingRetriesOnHeartbeatAndExpiresOnlyThatRequest() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let a = try await relay.join(), tx = try transmitter(a)
    var attempts = [CBOR]()
    relay.report = { body in
        if try body.field("entry_id").string == a.admission.entryID {
            attempts.append(body)
            if attempts.count == 1 { return (429, .text("BUSY")) }
        }
        return (200, .map([:]))
    }
    let d = try await relay.join(waiting: true)
    try await wait { attempts.count == 2 && relay.heartbeats[d.admission.entryID, default: 0] >= 2 }
    #expect(attempts[0] == attempts[1] && a.permitted && tx.permitted)
    relay.expiresIn = 80
    try relay.broadcast()
    #expect(a.requests.first?.expiring == true)
    try await wait { a.requests.isEmpty && d.requests.isEmpty }
    #expect(a.permitted && tx.permitted && !d.permitted && !d.stopped)
    try relay.remove(d)
    relay.expiresIn = 300_000
    let again = try await relay.join(waiting: true)
    try await wait { attempts.count == 3 }
    #expect(try attempts[2].field("request_id").string == again.admission.entryID)
    #expect(try attempts[2].field("results").items.first?.field("seq").number == 1)
}

@MainActor private final class TestCueOutput {
    private let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    var roster = [RoomPresenceSound]()
    var players = [TestRoomSoundPlayer]()
    var failPlayback = false
    var immediatelyAudible = true
    var count: Int { players.reduce(0) { $0 + $1.starts.count } }
    var playing: Bool { players.contains(where: \.isPlaying) }
    func finish() { players.last?.isPlaying = false }
    deinit { try? FileManager.default.removeItem(at: directory) }

    func call(_ media: InterruptionMedia = InterruptionMedia(), microphoneAccess: Bool = true) -> CallController {
        let sounds = RoomPresenceSounds(makePlayer: { [self] sound in
            let player = TestRoomSoundPlayer()
            if sound == .limited || sound == .restored {
                #expect(!playing)
                player.hasAudibleSamples = immediatelyAudible
                player.canPlay = !failPlayback
                players.append(player)
            } else {
                roster.append(sound)
                player.finishesImmediately = true
            }
            return player
        })
        return CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                              cache: AttachmentCache(directory: directory), sounds: sounds, requestMicrophoneAccess: { microphoneAccess })
    }
}

@MainActor @Test func firstEntryWaitsForAudioThenStaysInTheCall() async throws {
    let relay = RoomRelay(), media = InterruptionMedia()
    let call = CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                              sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    var finish: CheckedContinuation<Void, Never>?
    media.onConnect = { await withCheckedContinuation { finish = $0 } }
    defer { finish?.resume(); call.leave(); relay.close() }
    relay.hold = true
    let group = try await relay.join(call: call, waitForPermit: false)
    try await wait { group.stagedRound != nil }
    #expect(call.entry.screen == .negotiating && !call.canToggleMicrophone)
    relay.hold = false
    try relay.broadcast()
    try await wait { group.permitted && finish != nil }
    call.event(.connected)
    #expect(call.entry.screen == .connecting && !call.isConnected)
    media.isAudioReady = false
    finish?.resume()
    finish = nil
    await Task.yield()
    call.event(.connected)
    #expect(call.entry.screen == .connecting && !call.canToggleMicrophone && !call.chat.isReady)
    media.isAudioReady = true
    media.isConnected = false
    call.event(.participants([]))
    #expect(call.entry.screen == .connecting)
    media.isConnected = true
    call.event(.connected)
    try await wait { call.entry.screen == .call }
    #expect(call.isConnected && call.isMuted && call.canToggleMicrophone && media.connections == 1)
    call.event(.audioSystem(.interrupted))
    #expect(call.entry.screen == .call && call.canResumeAudio)
    call.resumeAudio()
    try await wait { call.audioInterruption == nil }
    let visitor = try await relay.join(waiting: true)
    relay.missing = [group.admission.entryID]
    try relay.broadcast()
    #expect(!call.requests.isEmpty && call.entry.screen == .call && call.isConnected)
    try relay.remove(visitor)
    #expect(call.requests.isEmpty && call.entry.screen == .call)
}

@MainActor @Test func additionPreservesControlsWhileVisitorConnects() async throws {
    let relay = RoomRelay(), grant = ReplyGate(), connect = ReplyGate()
    let media = (0..<4).map { _ in InterruptionMedia() }
    let calls = media.map { TestCueOutput().call($0) }
    defer { grant.release(); connect.release(); calls.forEach { $0.leave() }; relay.close() }
    let a = try await relay.join(call: calls[0])
    try await wait { calls[0].isConnected }
    calls[0].toggleMicrophone()
    try await wait { media[0].microphoneRunning }
    let b = try await relay.join(call: calls[1])
    let c = try await relay.join(call: calls[2])
    calls[2].setMemberVolume(65, for: a.admission.entryID)
    calls[2].toggleListening()
    let old = a.active
    media[3].onConnect = { await connect.wait() }
    let d = try await relay.join(call: calls[3], waiting: true)
    #expect(media[3].connections == 0)
    relay.intercept = { op, body, id in
        if op == "permit", id == a.admission.entryID, try body.field("round").string != old { await grant.wait() }
        return nil
    }
    let next = try relay.select(d)
    try await wait { grant.count == 1 && connect.count == 1 && [b,c,d].allSatisfy { $0.permitted } }
    #expect(a.active == next && !a.permitted && a.activeMembers.last?.alias == nil)
    #expect(calls.prefix(3).allSatisfy { $0.members.count == 4 && $0.entry.screen == .call })
    #expect(!calls[0].isMuted && media[0].microphoneCalls == [true])
    #expect(calls[1].isMuted && media[1].microphoneCalls.isEmpty)
    #expect(!calls[2].listening && calls[2].playback.gain(for: a.admission.entryID) == 0)
    #expect(calls[3].entry.screen == .connecting && !calls[3].canToggleMicrophone)
    calls[0].muteIfNeeded()
    calls[2].toggleListening()
    try await wait { media[0].microphoneCalls == [true, false] }
    #expect(calls[2].playback.gain(for: a.admission.entryID) == 0.65)
    calls[0].toggleMicrophone()
    try await wait { media[0].microphoneRunning }
    #expect(!a.permitted && calls[0].isMicrophoneEnabled)
    calls[0].muteIfNeeded()
    try await wait { !media[0].microphoneRunning }
    grant.release()
    try await wait { calls[0].isConnected }
    #expect(calls[0].isMuted && !media[0].microphoneRunning)
    media[3].isAudioReady = false
    connect.release()
    await Task.yield()
    calls[3].event(.connected)
    #expect(calls[3].entry.screen == .connecting)
    media[3].isAudioReady = true
    calls[3].event(.audioReady)
    try await wait { calls[3].isConnected }
    #expect(calls[3].isMuted && media[3].microphoneCalls.isEmpty)
    calls[3].toggleMicrophone()
    try await wait { media[3].microphoneRunning }
    #expect(media.allSatisfy { $0.connections == 1 })
}

@MainActor @Test(.serialized, arguments: [false, true]) func visitorMediaFailureWithdrawsCommittedAdmission(subscription: Bool) async throws {
    let relay = RoomRelay(), connect = ReplyGate(), media = InterruptionMedia()
    let call = TestCueOutput().call(media)
    defer { connect.release(); call.leave(); relay.close() }
    let a = try await relay.join()
    var failure: ClientFailure?, release: ReleasedPlace?
    call.onEnd = { failure = $0 }
    call.onRelease = { release = try? $0.get() }
    media.isAudioReady = false
    media.onConnect = {
        await connect.wait()
        if !subscription { throw ClientFailure(.voiceConnectionFailed) }
    }
    let d = try await relay.join(call: call)
    try await wait { connect.count == 1 && d.permitted }
    let joined = a.active
    #expect(a.members.count == 2 && call.entry.screen == .connecting)
    relay.leave = { body in
        try #require(body.field("entry_id").string == d.admission.entryID)
        try relay.remove(d)
        return (200, .map(["entry_id": .text(d.admission.entryID), "released": .text("admission")]))
    }
    connect.release()
    if subscription { call.event(.trackDiagnostics(.init(round: d.active, tracks: []), subscriptionFailed: true)) }
    try await wait { release == .admission && a.permitted && a.entries == [a.admission.entry] }
    #expect(failure == ClientFailure(.voiceConnectionFailed) && call.phase == .idle && d.stopped)
    #expect(a.active != joined && a.graceUntil <= .now && media.invalidated)
}

@MainActor @Test(.serialized, arguments: ["muted", "restore", "unconfirmed", "muteDuringChange", "interrupted", "leave"])
func audioPresetTracksCaptureAndRestoresAfterFailedConfirmation(_ scenario: String) async throws {
    let relay = RoomRelay(), media = InterruptionMedia()
    let suite = UUID().uuidString, defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let call = CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                              sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }),
                              presetDefaults: defaults, requestMicrophoneAccess: { true })
    defer { media.onApplyPreset = nil; call.leave(); relay.close() }
    _ = try await relay.join(call: call)
    try await wait { call.isConnected }
    call.toggleMicrophone()
    try await wait { !call.isChangingMicrophone && media.microphoneRunning }
    let confirmed: LocalizedMessage = "已生效：\(AudioPreset.apple.title)"
    let muted: LocalizedMessage = "麦克风已静音，下次开麦时确认预设。"
    call.event(.audioStatus(.apple, confirmed: true))
    #expect(call.audioProcessingStatus == confirmed)
    if scenario == "muted" {
        call.muteIfNeeded()
        #expect(call.audioProcessingStatus == muted)
        try await wait { !call.isChangingMicrophone }
        try await call.changeAudioPreset(to: .webRTC)
        call.event(.audioStatus(.apple, confirmed: true))
        #expect(call.audioPreset == .webRTC && AudioPreset.load(from: defaults) == .webRTC)
        #expect(call.audioProcessingStatus == muted && !media.microphoneRunning)
        call.toggleMicrophone()
        try await wait { !call.isChangingMicrophone && media.microphoneRunning }
        call.event(.audioStatus(.apple, confirmed: true))
        #expect(call.audioProcessingStatus != confirmed)
        call.event(.audioStatus(.webRTC, confirmed: true))
        #expect(call.audioProcessingStatus == "已生效：\(AudioPreset.webRTC.title)")
        return
    }
    media.onApplyPreset = { selected, live in
        if selected == .apple {
            #expect(live == (scenario != "muteDuringChange" && scenario != "interrupted"))
            if scenario == "unconfirmed" { throw ClientFailure(.audioPresetUnconfirmed) }
            return
        }
        #expect(live && call.isChangingAudioPreset && call.audioProcessingStatus != confirmed)
        switch scenario {
        case "muteDuringChange": call.muteIfNeeded()
        case "interrupted": call.event(.audioSystem(.interrupted))
        case "leave": call.leave()
        default: break
        }
        throw ClientFailure(.audioPresetUnconfirmed)
    }
    if scenario == "leave" {
        await #expect(throws: CancellationError.self) { try await call.changeAudioPreset(to: .appleOnly) }
        #expect(media.presetAttempts == [.appleOnly] && !call.hasSession)
        return
    }
    await #expect(throws: ClientFailure(.audioPresetUnconfirmed)) { try await call.changeAudioPreset(to: .appleOnly) }
    #expect(!call.isChangingAudioPreset && call.audioPreset == .apple && AudioPreset.load(from: defaults) == .apple)
    #expect(media.presetAttempts == [.appleOnly, .apple] && media.runtimePreset == .apple)
    if scenario == "unconfirmed" {
        #expect(call.audioPresetNeedsRetry && call.audioProcessingStatus != confirmed)
        media.onApplyPreset = nil
        try await call.changeAudioPreset(to: .apple)
        #expect(!call.audioPresetNeedsRetry && call.audioProcessingStatus == confirmed)
    } else if scenario == "restore" {
        #expect(call.audioProcessingStatus == confirmed && !call.audioPresetNeedsRetry)
    } else {
        try await wait { !call.isChangingMicrophone }
        #expect(call.audioProcessingStatus == muted && call.isMuted && !media.microphoneRunning)
        #expect(media.microphoneCalls == [true, false])
    }
}

@MainActor @Test(.serialized, arguments: ["mute", "window", "interruption", "permission", "leave"])
func supersededMicrophoneOpenCannotRestartCapture(_ reason: String) async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), opening = ReplyGate()
    let call = TestCueOutput().call(media)
    defer { opening.release(); call.leave(); relay.close() }
    _ = try await relay.join(call: call)
    try await wait { call.isConnected }
    media.beforeUnmute = { await opening.wait() }
    call.toggleMicrophone()
    try await wait { opening.count == 1 }
    switch reason {
    case "mute": call.muteIfNeeded()
    case "window": call.muteForWindowClose()
    case "interruption": call.event(.audioSystem(.interrupted))
    case "permission": call.event(.microphonePermissionRevoked)
    default: call.leave()
    }
    #expect(call.isMuted)
    opening.release()
    try await wait { opening.returned && (reason == "leave" || !call.isChangingMicrophone) }
    await call.cleanup?.value
    #expect(media.microphoneCalls == (reason == "leave" ? [true] : [true, false]))
    #expect(!media.microphoneRunning && call.isMuted)
    if reason == "interruption" {
        call.resumeAudio()
        try await wait { call.audioInterruption == nil }
        #expect(!media.microphoneRunning && call.isMuted)
    }
    if reason == "permission" { #expect(call.error == ClientFailure(.microphonePermissionRequired)) }
}

@MainActor @Test func waitingDoesNotExposeVerificationOrTheActiveRoom() async throws {
    let relay = RoomRelay(), member = TestCueOutput().call(), visitor = TestCueOutput().call()
    defer { member.leave(); visitor.leave(); relay.close() }
    let a = try await relay.join(call: member)
    let b = try await relay.join()
    let original = a.active
    relay.answers[b.admission.entryID] = (.unavailable, .eligible)
    let d = try await relay.join(call: visitor, waiting: true)
    try #require(visitor.entry.screen == .negotiating && visitor.verificationTargets.isEmpty)
    #expect(!visitor.isConnected && visitor.chatAudience == nil)
    #expect(member.verificationTargets.map(\.peerEntry) == [b.admission.entry])
    #expect(member.isConnected && member.chatAudience == a.audience)
    for id in [a.admission.entryID, b.admission.entryID] { relay.answers[id] = (.eligible, .eligible) }
    try relay.broadcast()
    #expect(visitor.ownRequest?.status == .queued && visitor.verificationTargets.isEmpty)
    #expect(a.active == original && member.requests.count == 1)
    try relay.select(d)
    try await wait { visitor.isConnected && member.isConnected && b.permitted }
    #expect(visitor.verificationTargets.count == 2 && member.verificationTargets.count == 2)
    #expect(member.requests.isEmpty && visitor.ownRequest == nil)
}

#if os(macOS) && !SWIFT_PACKAGE
@MainActor @Test(arguments: [false, true])
func macPickedAttachmentSendsOnceToTheOriginalRoom(photo: Bool) async throws {
    let relay = RoomRelay(), dir = URL.temporaryDirectory.appending(path: UUID().uuidString)
    let call = chatCall(dir)
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let local = try await relay.join(call: call), peer = try await relay.join()
    try await wait { call.canSendAttachment }
    let source = dir.appending(path: photo ? "photo.png" : "sample.html")
    try (photo ? AvatarFixture.photo() : Data("sample".utf8)).write(to: source)
    let old = try AttachmentSelection(revision: call.attachments.selectionRevision, audience: #require(call.chatAudience))
    let other = try await relay.join()
    try await wait { call.canSendAttachment && call.members.count == 3 }
    var expired = false
    RoomChatComposer.sendPickedFile(source, selection: old, in: call) { expired = true }
    #expect(expired && !call.attachments.isSending && relay.chatRounds.isEmpty)

    let selection = try AttachmentSelection(revision: call.attachments.selectionRevision, audience: #require(call.chatAudience))
    let waiting = try await relay.join(waiting: true)
    waiting.received = { _, _, _ in Issue.record("Waiting entry received an attachment") }
    let round = try #require(local.active)
    relay.files = ChatFileRelay(local.admission, round: round).respond
    var received = [String]()
    for recipient in [peer, other] {
        recipient.received = { [id = recipient.admission.entryID] _, file, _ in
            #expect(file)
            received.append(id)
        }
    }
    RoomChatComposer.sendPickedFile(source, selection: selection, in: call) { Issue.record("Current selection expired") }
    #expect(call.attachments.isSending)
    try await wait { call.chat.messages.first?.delivery == .sent }
    let file = try #require(call.chat.messages.first?.attachment)
    #expect(file.name == source.lastPathComponent && file.hasThumbnail == photo && file.audience == selection.audience)
    #expect(relay.chatRounds == [round] && received.sorted() == [peer.admission.entryID, other.admission.entryID].sorted())
}

@MainActor func withSoloChatRoom(
    _ check: (CallController, @MainActor () async throws -> Void) async throws -> Void
) async throws {
    // The window tests may click Unmute. Keep capture, playback and permission requests local to the test.
    let relay = RoomRelay(), call = TestCueOutput().call()
    defer { call.leave(); relay.close() }
    _ = try await relay.join(call: call)
    try await wait { call.isConnected }
    try await check(call) {
        _ = try await relay.join()
        try await wait { call.canSendAttachment && call.members.count == 2 }
    }
}

/// Mount both sides of the same request in the Mac interface tests.
@MainActor func withWaitingRoom(_ check: (CallController, CallController) async throws -> Void) async throws {
    let relay = RoomRelay(), dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let member = chatCall(dir), visitor = chatCall(dir)
    defer {
        member.leave(); visitor.leave(); relay.close()
        try? FileManager.default.removeItem(at: dir)
    }
    let a = try await relay.join(), b = try await relay.join(call: member), c = try await relay.join()
    relay.answers = [a.admission.entryID: (.eligible, .eligible), b.admission.entryID: (.unavailable, .eligible),
                     c.admission.entryID: (.eligible, .eligible)]
    _ = try await relay.join(call: visitor, waiting: true)
    try await check(member, visitor)
    await visitor.cleanup?.value
}
#endif

@MainActor @Test func joinFailureRestoresTheActionAndExplainsWhy() async throws {
    let app = ApplicationSession(savedInvite: "")
    for code: ClientErrorCode in [.loginExpired, .denied, .authorizationStale, .roomFull, .joinEnded] {
        app.run(joiningRoom: "r") { throw ClientFailure(code) }
        try await wait { !app.busy }
        #expect(app.roomJoin == nil && !app.cancellingJoin && app.bannerFailure == ClientFailure(code))
        for language in [AppLanguage.simplifiedChinese, .english] {
            #expect(app.bannerFailure?.localized(in: language.locale).isEmpty == false)
        }
    }
}

@MainActor @Test func cancellingJoinBeforeAndDuringReservationReleasesOnlyTheReceipt() async throws {
    for pause in ["/room/preflight", "/room/reserve"] {
        let place = RoomAdmission(roomID: "Fixture", entry: Data(repeating: 9, count: 32))
        var pending: CheckedContinuation<Void, Never>?
        var paths = [String]()
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
            paths.append(path)
            if path == pause {
                await withCheckedContinuation { pending = $0 }
                try Task.checkCancellation()
            }
            switch path {
            case "/room/preflight": return (200, .map([:]))
            case "/room/reserve": return (200, .text(place.entryID))
            case "/room/leave":
                try #require(body == .map(place.fields))
                return (200, .map(["entry_id": .text(place.entryID), "released": .text("reservation")]))
            default: throw MLSError.invalid
            }
        }
        defer { api.close() }
        let app = ApplicationSession(savedInvite: "")
        var cancelled = false
        app.run(joiningRoom: place.roomID) {
            do { _ = try await api.reserve(room: place.roomID, password: "") }
            catch is CancellationError { cancelled = true }
        }
        try await wait { pending != nil }
        app.run(joiningRoom: place.roomID) { Issue.record("duplicate join") }
        let attempt = try #require(app.roomJoin)
        app.cancelJoin(.init(roomID: place.roomID))
        #expect(!app.cancellingJoin)
        app.cancelJoin(attempt)
        #expect(app.cancellingJoin && app.busy && app.roomJoin == attempt)
        pending?.resume()
        try await wait { !app.busy }
        #expect(cancelled && !app.cancellingJoin && app.roomJoin == nil && app.failure == nil)
        #expect(paths == (pause == "/room/preflight" ? [pause] : ["/room/preflight", pause, "/room/leave"]))
    }
}

@MainActor @Test(.serialized, arguments: [true, false])
func leavingTheRoomPageDiscardsLatePreflightEvenAfterOpeningTheSameRoomAgain(fails: Bool) async throws {
    let source = RoomAdmission(roomID: "Fixture", entry: Data(repeating: 7, count: 32))
    let target = try LobbyRoom(.map(lobbyRoomFields(admitted: 0, waiting: 0, mine: false)))
    let check = RoomSwitchPreview()
    let first = RoomSwitchRequest(source: source, target: target, password: "first")
    let second = RoomSwitchRequest(source: source, target: target, password: "second")
    var resume: CheckedContinuation<Void, Never>?
    var completed = false
    check.start(first) {
        await withCheckedContinuation { resume = $0 }
        completed = true
        if fails { throw ClientFailure(.denied) }
    } failed: { _ in Issue.record("abandoned check reported an error") }
    try await wait { resume != nil }
    check.cancel()
    check.start(second, preflight: {}) { _ in Issue.record("fresh check failed") }
    try await wait { check.confirmation != nil }
    resume?.resume()
    try await wait { completed }
    #expect(check.checking == nil && check.confirmation?.password == "second")
    check.cancel()
    #expect(check.confirmation == nil)
}

@MainActor @Test(.serialized, arguments: [true, false])
func roomSwitchPreflightPreservesTheOldCallAndConfirmedLeaveRequiresItsReceipt(validReceipt: Bool) async throws {
    let relay = RoomRelay()
    let media = InterruptionMedia()
    let call = CallController(media: media, sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    defer { call.leave(); relay.close() }
    let session = try await relay.join(call: call)
    try await wait { call.entry.screen == .call }
    call.setChatDraft("keep", entryID: session.admission.entryID)

    func destination(waiting: UInt64 = 0) throws -> LobbyRoom {
        try LobbyRoom(.map(lobbyRoomFields(admitted: 0, waiting: waiting, mine: false)))
    }
    let next = try destination()
    let choice = RoomSwitchRequest(source: session.admission, target: next, password: "test")
    let stale = RoomAdmission(roomID: session.admission.roomID, entry: Data(repeating: 0x62, count: 32))
    #expect(throws: ClientFailure(.groupStateChanged)) {
        try choice.validate(current: stale, destination: next, maintenance: false)
    }
    #expect(throws: ClientFailure(.roomFull)) {
        try choice.validate(current: session.admission, destination: destination(waiting: 10), maintenance: false)
    }
    #expect(throws: ClientFailure(.maintenance)) {
        try choice.validate(current: session.admission, destination: next, maintenance: true)
    }
    let updatedRoster = try LobbyRoom(.map(lobbyRoomFields(admitted: 1, waiting: 3, mine: false)))
    try choice.validate(current: session.admission, destination: updatedRoster, maintenance: false)
    for (key, value) in [("display_name", CBOR.text("Renamed")), ("password_required", .bool(false))] {
        var changed = lobbyRoomFields(admitted: 0, waiting: 0, mine: false)
        changed[key] = value
        #expect(throws: ClientFailure(.groupStateChanged)) {
            try choice.validate(current: session.admission, destination: LobbyRoom(.map(changed)), maintenance: false)
        }
    }

    var paths = [String]()
    let targetEntry = Data(repeating: 0x70, count: 32)
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
        paths.append(path)
        try #require(body == .map(["room": .text(next.id), "password": .text("test"), "voice_profile": .text("chirp-voice-tree-v2")]))
        switch path {
        case "/room/preflight": return paths.count == 1 ? (403, .text("DENIED")) : (200, .map([:]))
        case "/room/reserve": return (200, .text(targetEntry.hexString))
        default: throw MLSError.invalid
        }
    }
    defer { api.close() }
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        _ = try await api.preflight(room: next.id, password: choice.password)
    }
    _ = try await api.preflight(room: next.id, password: choice.password)
    // A dismissed confirmation has only read preflight. Even a later confirm
    // referencing an earlier entry for the same room must keep this call alive.
    await #expect(throws: ClientFailure(.groupStateChanged)) { try await call.leaveForSwitch(from: stale) }
    #expect(paths == ["/room/preflight", "/room/preflight"] && call.chat.draft == "keep" && call.isConnected)

    var receipt: CheckedContinuation<(Int, CBOR), Never>?
    relay.leave = { body in
        try #require(body == .map(session.admission.fields))
        return await withCheckedContinuation { receipt = $0 }
    }
    let switchRooms = Task {
        let checked = try await api.preflight(room: next.id, password: choice.password)
        try await call.leaveForSwitch(from: session.admission)
        return try await api.reserve(checked)
    }
    try await wait { receipt != nil }
    // One denied preview, one successful preview and the confirmation check.
    #expect(paths == Array(repeating: "/room/preflight", count: 3))
    #expect(call.chat.draft.isEmpty && call.isMuted && media.invalidated && !paths.contains("/room/reserve"))
    let entry = validReceipt ? session.admission.entryID : stale.entryID
    receipt?.resume(returning: (200, .map(["entry_id": .text(entry), "released": .text("absent")])))
    if validReceipt {
        #expect(try await switchRooms.value == RoomAdmission(roomID: next.id, entry: targetEntry))
        #expect(paths == Array(repeating: "/room/preflight", count: 3) + ["/room/reserve"])
    } else {
        await #expect(throws: ClientFailure(.invalidResponse)) { _ = try await switchRooms.value }
        #expect(!paths.contains("/room/reserve"))
    }
}

@MainActor @Test func roomReservationAfterPreflightStillHonorsServerChangesAndCancellation() async throws {
    var paths = [String]()
    let site = try ServerConnection(invite: v6Invite())
    let api = try APIClient(testSite: site) { path, _, _ in
        paths.append(path)
        if path == "/room/preflight" { return (200, .map([:])) }
        if paths.count == 2 { return (409, .text("ROOM_FULL")) }
        return (403, .text("DENIED"))
    }
    let other = try APIClient(testSite: site) { _, _, _ in
        Issue.record("Preflight crossed logins")
        throw MLSError.invalid
    }
    defer { api.close(); other.close() }
    let first = try await api.preflight(room: "Fixture", password: "test")
    await #expect(throws: ClientFailure(.groupStateChanged)) { _ = try await other.reserve(first) }
    await #expect(throws: ClientFailure(.roomFull, httpStatus: 409)) { _ = try await api.reserve(first) }
    let second = try await api.preflight(room: "Fixture", password: "test")
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) { _ = try await api.reserve(second) }
    let third = try await api.preflight(room: "Fixture", password: "test")
    let cancelled = Task { try await api.reserve(third) }
    cancelled.cancel()
    await #expect(throws: CancellationError.self) { _ = try await cancelled.value }
    #expect(paths == ["/room/preflight", "/room/reserve", "/room/preflight", "/room/reserve", "/room/preflight"])
}

@MainActor @Test func withdrawalChecksTheExactEntryAndIgnoresEventsDuringCleanup() async throws {
    let relay = RoomRelay()
    var pending: CheckedContinuation<(Int, CBOR), Never>?
    defer { pending?.resume(returning: (403, .text("DENIED"))); relay.close() }
    let a = try await relay.join(), d = try await relay.join(waiting: true)
    var calls = 0
    relay.leave = { body in
        try #require(body == .map(d.admission.fields))
        calls += 1
        if calls == 1 { throw URLError(.timedOut) }
        return await withCheckedContinuation { pending = $0 }
    }
    let result = d.withdraw()
    try #require(d.stopped && d.requests.isEmpty && !d.permitted)
    try await wait { pending != nil }
    try relay.broadcast()
    #expect(d.requests.isEmpty && a.permitted)
    pending?.resume(returning: (200, .map(["entry_id": .text(d.admission.entryID), "released": .text("absent")])))
    pending = nil
    #expect(try await result.value == .absent)
    relay.leave = { _ in (200, .map(["entry_id": .text(d.admission.entryID), "released": .text("admission")])) }
    await #expect(throws: ClientFailure(.invalidResponse)) { try await a.api.leaveRoom(a.admission) }
}

@MainActor @Test func withdrawalAcrossFirstAdmissionUsesTransactionReceipt() async throws {
    for committed in [false, true] {
        let relay = RoomRelay(), media = InterruptionMedia()
        let call = CallController(media: media, audio: CallAudioController(hardware: TestAudioHardware()),
                                  sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
        defer { call.leave(); relay.close() }
        relay.hold = !committed
        relay.delayDecision = committed
        var receipt: Result<ReleasedPlace, ClientFailure>?
        call.onRelease = { receipt = $0 }
        let group = try await relay.join(call: call, waitForPermit: false)
        try await wait { committed ? relay.decisionPending : group.stagedRound != nil }
        try #require(group.active == nil && !group.permitted && !group.stopped)
        call.leave()
        try relay.broadcast() // A queued decision can arrive during withdrawal.
        await call.cleanup?.value
        #expect(try receipt?.get() == (committed ? .admission : .reservation))
        #expect(group.stopped && group.active == nil && group.stagedRound == nil && media.connections == 0)
    }
}

// Drive the live room reducer, the native session and the audio binding together.
// Hold the first normal permit so it cannot hide a broken switch decision.
@MainActor @Test(.serialized, arguments: ["wrong-recipient", "wrong-challenge", "missing-grant", "zero-ttl",
                                       "missing-box", "truncated-box", "bad-auth", "null-grant", "short-grant", "valid"])
func scheduledDecisionSeparatesInvalidDataFromMissingEvidence(_ scenario: String) async throws {
    let relay = RoomRelay(), first = ReplyGate()
    defer { first.release(); relay.close() }
    let a = try await relay.join(), b = try await relay.join(), tx = try transmitter(a)
    let me = a.admission.entryID, peer = b.admission.entryID
    let status = RoomAudioStatus(microphone: true, listening: false)
    b.localAudio = { status }
    let old = try #require(a.active)
    let rx = try #require(a.media).bind(entry: b.admission.entry, transmit: false)
    relay.delayDecision = true
    relay.intercept = { op, q, id in
        if op == "permit", id == me, try q.field("round").string != old { await first.wait() }
        return nil
    }
    let next = try relay.start()
    try await wait { relay.decisionPending }
    guard case .map(var event) = relay.decisions[me], case .map(var row) = event["rotate_init"],
          case .map(var grant) = row["grant"], case .array(let packets) = row["rotate_boxes"],
          case .bytes(var packet) = packets.first, packet.count == 35 else { throw MLSError.invalid }
    switch scenario {
    case "wrong-recipient": row["entry_id"] = .text(peer)
    case "wrong-challenge": row["challenge"] = .bytes(Data(count: 32))
    case "missing-grant": row.removeValue(forKey: "grant")
    case "zero-ttl", "short-grant":
        grant["ttl_ms"] = .uint(scenario == "zero-ttl" ? 0 : 1000)
        row["grant"] = .map(grant)
    case "missing-box": row["rotate_boxes"] = .array([])
    case "truncated-box": row["rotate_boxes"] = .array([.bytes(packet.dropLast())])
    case "bad-auth":
        packet[packet.count - 1] ^= 1
        row["rotate_boxes"] = .array([.bytes(packet)])
    case "null-grant": row["grant"] = .null
    default: break
    }
    event["rotate_init"] = .map(row)
    guard ["valid", "bad-auth", "null-grant", "short-grant"].contains(scenario) else {
        #expect(throws: (any Error).self) { try relay.deliver(.map(event), to: me) }
        #expect(a.stopped && a.active == nil && !tx.permitted && !rx.permitted)
        #expect(relay.permits[me]?.contains(next) != true)
        return
    }

    try relay.deliver(.map(event), to: me)
    try await wait { first.count == 1 }
    let uninterrupted = scenario == "valid" || scenario == "bad-auth"
    #expect(a.active == next && a.permitted == uninterrupted && tx.permitted == uninterrupted)
    #expect(throws: MLSError.self) { try sealSample(tx, round: old) }
    if uninterrupted { _ = try sealSample(tx, round: next) }
    if scenario == "valid" {
        #expect(a.security.level == .verified && a.memberAudio?[peer] == status)
    } else {
        #expect(a.security.level == .pending && a.memberAudio?[peer] == nil)
    }
    let lease = a.lease
    try relay.deliver(.map(event), to: me)
    #expect(a.lease == lease && first.count == 1)
    first.release()
    try await wait { a.permitted && first.returned }
    #expect(a.active == next && tx.permitted)
}

// Initial evidence lasts less than the media grant. A slow exchange must
// withdraw stale indicators without stopping an otherwise authorized call.
@MainActor @Test func delayedRotationReportsExpireIndependentlyOfTheVoiceGrant() async throws {
    let relay = RoomRelay(), renewals = ReplyGate()
    defer { renewals.release(); relay.close() }
    let a = try await relay.join(), b = try await relay.join(), tx = try transmitter(a)
    let old = try #require(a.active), peer = b.admission.entryID
    let live = RoomAudioStatus(microphone: true, listening: true)
    a.localAudio = { live }
    b.localAudio = { live }
    var cues = [RoomSecurity.Level]()
    a.securityChanged = { cues.append($0) }
    relay.intercept = { op, body, _ in
        if op == "permit", try body.field("round").string != old { await renewals.wait() }
        return nil
    }
    let next = try relay.start()
    try await wait { renewals.count == 2 }
    try #require(a.active == next && a.continuousFrom == old && a.permitted)
    try #require(a.security.level == .verified && a.memberAudio?[peer] == live)
    let grant = a.lease
    try await wait { a.security.level == .pending && a.memberAudio?[peer] == nil }
    #expect(a.active == next && a.lease == grant && a.permitted && tx.permitted)
    #expect(!a.security.rosterChanged && cues.isEmpty)
    _ = try sealSample(tx, round: next)
    renewals.release()
    try await wait { a.security.level == .verified && a.memberAudio?[peer] == live }
    #expect(a.active == next && a.lease != grant && a.permitted && tx.permitted && cues.isEmpty)
    _ = try sealSample(tx, round: next)
}

@MainActor @Test(.serialized, arguments: [200, 409])
func lateOldPermitCannotUndoMediaControlsAcrossScheduledRotation(_ status: Int) async throws {
    let relay = RoomRelay(), stale = ReplyGate(), fresh = ReplyGate()
    defer { stale.release(); fresh.release(); relay.close() }
    let a = try await relay.join(), b = try await relay.join(), old = try #require(a.active)
    let native = try #require(a.media), tx = try transmitter(a)
    let rx = try native.bind(entry: b.admission.entry, transmit: false)
    try #require(tx.permitted && rx.permitted)
    relay.delayDecision = true
    relay.intercept = { op, q, id in
        guard op == "permit", id == a.admission.entryID else { return nil }
        let reply = try relay.respond(op, q, id)
        if try q.field("round").string != old {
            await fresh.wait()
        } else if reply.0 == status {
            await stale.wait()
        }
        return reply
    }
    if status == 200 {
        a.audioChanged()
        try await wait { stale.count == 1 }
    }
    let next = try relay.start()
    try await wait { relay.decisionPending }
    if status == 409 {
        a.audioChanged()
        try await wait { stale.count == 1 }
    }
    // Both controls changed after the snapshot. Neither the initial grant
    // nor a completed old request owns the live microphone or speaker.
    try #require(native.restrict(microphone: false, listening: false))
    try relay.deliverDecision()
    try await wait { fresh.count == 1 }
    let lease = try #require(a.lease)
    #expect(a.permitted && a.active == next && !tx.permitted && !rx.permitted)
    stale.release()
    try await wait { stale.returned }
    #expect(a.lease == lease && !a.awaitingSwitch && !tx.permitted && !rx.permitted)
    fresh.release()
    try await wait { fresh.returned && a.lease != lease }
    #expect(a.permitted && a.active == next && !tx.permitted && !rx.permitted)
    try #require(native.restrict(microphone: false, listening: true))
    #expect(!tx.permitted && rx.permitted)
}

@MainActor @Test func replacedRenewalWaitsForSwitchAndSnapshotCannotActivate() async throws {
    for deliverSwitch in [true, false] {
        let relay = RoomRelay()
        defer { relay.close() }
        let group = try await relay.join(), old = group.active
        relay.delayDecision = true
        let next = try relay.start()
        try await wait { group.awaitingSwitch }
        #expect(!group.permitted && group.active == old && group.stagedRound == next)
        if deliverSwitch {
            try relay.deliverDecision()
            try await wait { group.active == next && group.permitted }
        } else {
            #expect(throws: MLSError.self) { try relay.broadcast() }
            #expect(group.stopped && group.active == nil && !group.permitted)
        }
    }
}

@MainActor @Test func lostRotationConfirmationWaitsForOrderedDecision() async throws {
    let relay = RoomRelay()
    defer { relay.close() }
    let group = try await relay.join(), old = group.active
    _ = try await relay.join(waiting: true)
    relay.delayDecision = true
    let replacement = try relay.start()
    try await wait { relay.decisionPending }
    #expect(group.active == old && group.stagedRound == replacement && group.requests.count == 1)
    try relay.deliverDecision()
    try await wait { group.active == replacement && group.permitted }
    #expect(group.requests.count == 1)
}

@MainActor @Test func shortInterruptionPreservesRoundAndRequiresExplicitResume() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), hardware = TestAudioHardware()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = CallController(media: media, audio: CallAudioController(hardware: hardware),
                              cache: AttachmentCache(directory: dir), sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let group = try await relay.join(call: call), tx = try transmitter(group)
    let round = group.active, deadline = group.hardDeadline
    _ = try sealSample(tx, round: group.active)
    hardware.onEvent?(.system(.interrupted))
    #expect(media.suspended && !media.invalidated && call.canResumeAudio && call.isMuted)
    #expect(!group.stopped && group.active == round && group.permitted && group.hardDeadline == deadline)
    #expect(!tx.permitted)
    call.resumeAudio()
    try await wait { call.audioInterruption == nil }
    #expect(!media.suspended && !tx.permitted)
    try #require(group.media?.restrict(microphone: true, listening: true) == true)
    #expect(try sealSample(tx, round: group.active).suffix(14).prefix(2) == Data([0, 1]))
    call.leave()
    await call.cleanup?.value
}

@MainActor @Test func systemSleepSynchronouslyRetiresActiveStagedAndGraceKeys() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), hardware = TestAudioHardware()
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let call = CallController(media: media, audio: CallAudioController(hardware: hardware),
                              cache: AttachmentCache(directory: dir), sounds: RoomPresenceSounds(makePlayer: { _ in throw CancellationError() }))
    defer { call.leave(); relay.close(); try? FileManager.default.removeItem(at: dir) }
    let a = try await relay.join(call: call), b = try await relay.join()
    let native = try #require(a.media), tx = try transmitter(a), peer = try transmitter(b)
    let rx = try native.bind(entry: b.admission.entry, transmit: false)
    let old = try sealSample(peer, round: b.active), pending = try sealSample(peer, round: b.active)
    let next = try relay.start()
    try await wait { a.active == next && b.active == next && a.permitted && b.permitted }
    relay.hold = true
    let staged = try relay.start()
    try await wait { a.stagedRound == staged }
    guard case let .frame(_, valid) = rx.process(old) else { throw MLSError.rejected }
    try #require(valid() && tx.permitted && a.graceUntil > .now)
    hardware.onEvent?(.system(.systemSleep))
    #expect(media.invalidated && !media.suspended && !call.hasSession && !call.canResumeAudio)
    #expect(a.stopped && a.active == nil && a.stagedRound == nil && a.lease == nil && a.graceUntil <= .now)
    #expect(!native.restrict(microphone: true, listening: true))
    #expect(!valid() && !tx.permitted && !rx.permitted)
    if case .frame = rx.process(pending) { Issue.record("Grace survived sleep") }
    #expect(throws: MLSError.self) { try a.core.mediaSession() }
    #expect(throws: MLSError.self) { try a.core.discardCandidate(Data(hex: staged, count: 32)) }
    hardware.onEvent?(.system(.resumeRecommended))
    #expect(!call.canResumeAudio && !call.hasSession)
    await call.cleanup?.value
}
#endif

#if os(macOS)
@MainActor @Test(arguments: [true, false])
func macEntryCueStillPlaysWithoutCapture(openMicrophone: Bool) async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), output = TestCueOutput()
    let call = output.call(media, microphoneAccess: false)
    defer { call.leave(); relay.close() }
    _ = try await relay.join(call: call, openMicrophone: openMicrophone)
    try await wait { output.roster == [.joined] && !call.isChangingMicrophone }
    #expect(call.isConnected && call.isMuted && media.microphoneCalls.isEmpty)
    #expect(call.error == (openMicrophone ? ClientFailure(.microphonePermissionRequired) : nil))
}

@MainActor @Test(.serialized, arguments: ["ready", "mute", "interruption", "leave"])
func macEntryCueWaitsForAutomaticMicrophoneSetup(_ outcome: String) async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), output = TestCueOutput(), opening = ReplyGate()
    let call = output.call(media)
    defer { opening.release(); call.leave(); relay.close() }
    media.beforeUnmute = { await opening.wait() }
    _ = try await relay.join(call: call, openMicrophone: true)
    try await wait { opening.count == 1 }
    call.event(.audioReady)
    #expect(call.isConnected && call.chat.isReady && output.roster.isEmpty)
    switch outcome {
    case "mute": call.cancelPendingMicrophone()
    case "interruption": call.event(.audioSystem(.interrupted))
    case "leave": call.leave()
    default: break
    }
    opening.release()
    try await wait { opening.returned && (outcome == "leave" || !call.isChangingMicrophone) }
    if outcome == "ready" || outcome == "mute" {
        try await wait { output.roster == [.joined] }
        #expect(media.microphoneRunning == (outcome == "ready"))
    } else {
        await call.cleanup?.value
        #expect(output.roster.isEmpty)
    }
}
#endif

@MainActor @Test func automaticMicrophoneRequiresAdmissionAndNeverRetriesAfterInterruption() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), call = TestCueOutput().call(media)
    defer { call.leave(); relay.close() }
    let peer = try await relay.join()
    let visitor = try await relay.join(call: call, waiting: true, openMicrophone: true)
    #expect(!visitor.permitted && media.microphoneCalls.isEmpty && !call.canToggleMicrophone)
    try relay.select(visitor)
    try await wait { call.isConnected && media.microphoneRunning }
    #expect(media.microphoneCalls == [true] && !call.isMuted)
    let round = try relay.start()
    try await wait { peer.active == round && visitor.active == round }
    #expect(media.microphoneCalls == [true] && !call.isMuted && visitor.continuousFrom != nil)
    call.event(.audioSystem(.interrupted))
    try await wait { call.isMuted && !media.microphoneRunning }
    call.resumeAudio()
    try await wait { call.audioInterruption == nil }
    let next = try relay.start()
    try await wait { visitor.active == next && visitor.permitted }
    #expect(!media.microphoneRunning && media.microphoneCalls == [true, false])
}

@MainActor @Test func cancellationBeforePlaybackIsReadyPreventsAutomaticUnmute() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), call = TestCueOutput().call(media)
    media.isAudioReady = false
    defer { call.leave(); relay.close() }
    _ = try await relay.join(call: call, openMicrophone: true)
    try await wait { call.entry.screen == .connecting && call.canToggleMicrophone }
    call.toggleMicrophone()
    media.isAudioReady = true
    call.event(.audioReady)
    try await wait { call.isConnected && !call.isChangingMicrophone }
    #expect(call.isMuted && !media.microphoneCalls.contains(true))
}

@MainActor @Test func securityCuesOnlyOnStableChangesAndGuestChatRemainsUsable() async throws {
    let relay = RoomRelay(), output = TestCueOutput(), media = InterruptionMedia()
    let call = output.call(media)
    defer { call.leave(); relay.close() }
    let a = try await relay.join(call: call), b = try await relay.join()
    let peer = try #require(a.verificationTargets.first)
    try await wait { call.isConnected && call.security.level == .verified }
    #expect(output.count == 0 && media.fences.isEmpty)
    a.updateTrust(try relay.trust(a.admission.entryID, missing: [peer.peer.id]))
    let guest = try #require(call.members.first { $0.id == b.admission.entryID })
    guard case .guest = guest.identity else { Issue.record("Unverified peer was marked as verified"); return }
    #expect(call.playback.volume(for: guest) != nil)
    #expect(output.count == 1 && media.fences.count == 2 && media.fences[0] != nil && media.fences[1] == nil)
    try relay.deliverChat(from: b.admission.entryID, to: a.admission.entryID,
                          round: #require(a.active), packet: b.core.sealText("hello"))
    #expect(call.chat.messages.last?.identity == guest.identity && call.chat.messages.last?.text == "hello")
    a.updateTrust(try relay.trust(a.admission.entryID, missing: [peer.peer.id]))
    #expect(output.count == 1 && call.security.level == .limited)
    output.finish()
    a.updateTrust(try relay.trust(a.admission.entryID))
    try await wait { call.security.level == .verified && output.count == 2 }
    #expect(media.fences.count == 2)
    call.toggleListening()
    a.updateTrust(try relay.trust(a.admission.entryID, missing: [peer.peer.id]))
    #expect(output.count == 2 && media.fences.count == 4 && call.security.level == .limited)
}

@MainActor @Test func lateAudioHintContinuesOnlyForTheSameLiveTrackAndConfirmedHandoff() {
    let reception = CallReception(), start = ContinuousClock.now
    let track = CallTrackDiagnostic(id: "mic", entryID: "one", muted: false, subscribed: true,
                                    playable: false, quality: .good)
    let replacement = CallTrackDiagnostic(id: "other", entryID: "one", muted: false, subscribed: true,
                                          playable: false, quality: .good)
    func sample(_ offset: Int, _ current: String, _ previous: String?, _ source: CallTrackDiagnostic) {
        reception.record(.init(round: current, tracks: [source], sampledAt: start + .seconds(offset)), continuingFrom: previous)
    }
    sample(0, "a", nil, track)
    sample(2, "a", nil, track)
    sample(3, "b", "a", track)
    #expect(reception.delayed == ["one"] && reception.sample?.round == "b")
    sample(4, "c", "b", replacement)
    #expect(reception.delayed.isEmpty)
    sample(6, "c", nil, replacement)
    sample(7, "d", nil, replacement)
    #expect(reception.delayed.isEmpty)
    sample(9, "d", nil, replacement)
    sample(12, "e", "d", replacement)
    #expect(reception.delayed.isEmpty)
}

@MainActor @Test func openingMicrophoneIsUnknownUntilCaptureIsConfirmed() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), gate = ReplyGate()
    let call = TestCueOutput().call(media)
    defer { gate.release(); call.leave(); relay.close() }
    media.beforeUnmute = { await gate.wait() }
    let group = try await relay.join(call: call, openMicrophone: true)
    try await wait { gate.count == 1 }
    #expect(call.isChangingMicrophone && !call.isMuted && group.localAudio() == nil)
    gate.release()
    try await wait { !call.isChangingMicrophone }
    #expect(group.localAudio() == RoomAudioStatus(microphone: true, listening: true))
    call.toggleMicrophone()
    #expect(group.localAudio() == RoomAudioStatus(microphone: false, listening: true))
}

@MainActor @Test func staleWarningCannotReleaseTheNextMicrophoneFence() async throws {
    let relay = RoomRelay(), media = InterruptionMedia(), output = TestCueOutput()
    output.immediatelyAudible = false
    let call = output.call(media)
    defer { call.leave(); relay.close() }
    let group = try await relay.join(call: call)
    try await wait { call.isConnected }
    group.securityChanged(.limited)
    group.securityChanged(.verified)
    group.securityChanged(.limited)
    try #require(output.count == 1 && media.fences.count == 2 && media.fences.allSatisfy { $0 != nil })
    output.players[0].hasAudibleSamples = true
    output.finish()
    try await wait { output.count == 2 }
    #expect(media.fences.count == 2)
    output.players[1].hasAudibleSamples = true
    try await wait { media.fences.count == 3 }
    #expect(media.fences[2] == nil)
    call.toggleListening()
    #expect(media.fences.count == 3 && !output.playing)
}
