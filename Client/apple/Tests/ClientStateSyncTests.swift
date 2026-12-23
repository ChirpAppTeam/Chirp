import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private func maintenanceFields(revision: UInt64 = 0, active: Bool = false,
                               start: UInt64 = 0, deadline: UInt64 = 0) -> CBOR {
    .map(["revision": .uint(revision), "active": .bool(active), "started_at": .uint(start), "deadline_at": .uint(deadline)])
}

@Test func lobbyMaintenanceUsesTheServerFlagEvenAfterTheScheduledEnd() throws {
    let ended = try LobbyMaintenance(maintenanceFields(revision: 2))
    let active = try LobbyMaintenance(maintenanceFields(revision: 1, active: true, start: 5, deadline: 65))
    #expect(active.active && active.deadline == Date(timeIntervalSince1970: 65))
    #expect(!ended.active && ended.deadline == nil && ended.revision > active.revision)
    for invalid in [maintenanceFields(active: true), maintenanceFields(active: true, start: 3, deadline: 2),
                    maintenanceFields(start: 1, deadline: 2), .map([:])] {
        #expect(throws: MLSError.self) { try LobbyMaintenance(invalid) }
    }
}

@Test func lobbyIncludesPendingInvitationsAndExplicitRemoval() throws {
    let id = Data(repeating: 1, count: 32), account = Data(repeating: 2, count: 32)
    let device = Data(repeating: 3, count: 32), fingerprint = Data(repeating: 4, count: 48)
    let fields: [String: CBOR] = ["id": .bytes(id), "account": .bytes(account), "device": .bytes(device),
                                  "fingerprint": .bytes(fingerprint),
                                  "room_context": SASRoomContext(room: "study", session: device, from: id, to: account,
                                                                fromHash: fingerprint, toHash: Data(count: 48)).wire]
    let offer = CBOR.map(fields)
    let profile = CBOR.map(["account": .bytes(id), "display_name": .text("River"), "profile_revision": .uint(3)])
    func snapshot(_ invitations: [CBOR]) throws -> LobbySnapshot {
        try LobbySnapshot(.map(["profile": profile, "rooms": .array([]), "maintenance": maintenanceFields(),
                                "invitations": .array(invitations)]))
    }
    #expect(try snapshot([]).profile.revision == 3)
    let lobby = try snapshot([offer])
    let recipient = TrustedDevice(account: id, root: Data(count: 2592), id: account, fingerprint: Data(count: 48))
    try lobby.validateRecipient(recipient)
    for other in [TrustedDevice(account: id, root: recipient.root, id: device, fingerprint: fingerprint),
                  TrustedDevice(account: device, root: recipient.root, id: account, fingerprint: recipient.fingerprint)] {
        #expect(throws: ClientFailure(.invalidResponse)) { try lobby.validateRecipient(other) }
    }
    let incoming = lobby.invitations
    #expect(incoming.count == 1 && incoming.first?.id == id && incoming.first?.account == account)
    #expect(incoming.first?.sender.device == device && incoming.first?.sender.fingerprint == fingerprint)
    for key in fields.keys {
        var invalid = fields
        invalid[key] = nil
        #expect(throws: MLSError.self) { try snapshot([.map(invalid)]) }
        invalid[key] = .bytes(Data(count: 12))
        #expect(throws: MLSError.self) { try snapshot([.map(invalid)]) }
    }
    #expect(try snapshot([]).invitations.isEmpty)
    #expect(throws: MLSError.self) { try snapshot([offer, offer]) }
    #expect(throws: MLSError.self) { try snapshot([.map(["id": .bytes(id), "account": .bytes(Data())])]) }
    #expect(throws: MLSError.self) { try LobbySnapshot(.map(["profile": profile, "rooms": .array([])])) }
}

func lobbyRoomFields(admitted: Int, waiting: UInt64, mine: Bool) -> [String: CBOR] {
    let members: [CBOR] = (0..<admitted).map { index in
        .map(["entry_id": .text(Data(repeating: UInt8(index), count: 32).hexString),
              "account": .bytes(Data(repeating: UInt8(index + 1), count: 32)), "display_name": .text("P")])
    }
    return [
        "room_id": .text("friends"), "display_name": .text("One"), "description": .text("Book club"),
        "is_default": .bool(true), "max_members": .uint(10), "members": .array(members),
        "password_required": .bool(true), "waiting_count": .uint(waiting), "has_place": .bool(mine),
    ]
}

struct LobbyOccupancyTests {
    private func snapshot(_ room: [String: CBOR], viewer: UInt8 = 11) throws -> LobbyRoom {
        let profile = CBOR.map(["account": .bytes(Data(repeating: viewer, count: 32)),
                                "display_name": .text("Viewer"), "profile_revision": .uint(1)])
        return try LobbySnapshot(.map(["profile": profile, "rooms": .array([.map(room)]),
                                       "maintenance": maintenanceFields(), "invitations": .array([])])).rooms[0]
    }

    @Test func fullRoomAllowsOnlyTheExistingLoginToRetry() throws {
        let outside = try snapshot(lobbyRoomFields(admitted: 8, waiting: 2, mine: false))
        #expect(outside.isDefault && outside.passwordRequired && outside.description == "Book club")
        #expect(outside.members.count == 8 && outside.occupiedCount == 10)
        #expect(outside.isFull && !outside.canRequestPlace)
        #expect(outside.occupancyDetails.localized(in: AppLanguage.simplifiedChinese.locale) == "8 人已加入 · 2 人候场")
        #expect(outside.occupancyDetails.localized(in: AppLanguage.english.locale) == "8 joined · 2 waiting")
        #expect(outside.occupancyLabel.localized(in: AppLanguage.english.locale) == "10 of 10 places occupied")

        let mine = try snapshot(lobbyRoomFields(admitted: 8, waiting: 2, mine: true))
        #expect(mine != outside && mine.members == outside.members)
        #expect(mine.isFull && mine.canRequestPlace && mine.fullLabel != outside.fullLabel)
        let admitted = try snapshot(lobbyRoomFields(admitted: 10, waiting: 0, mine: true), viewer: 1)
        #expect(admitted.isFull && admitted.canRequestPlace && admitted.occupiedCount == mine.occupiedCount)
        #expect(admitted.members.first?.account == Data(repeating: 1, count: 32))
        let released = try snapshot(lobbyRoomFields(admitted: 8, waiting: 1, mine: false))
        #expect(!released.isFull && released.canRequestPlace && released != outside)
        let waitingOnly = try snapshot(lobbyRoomFields(admitted: 0, waiting: 10, mine: false))
        #expect(waitingOnly.members.isEmpty && waitingOnly.isFull && !waitingOnly.canRequestPlace)
    }

    @Test func rejectsMalformedRoomsAndInvalidProfiles() throws {
        let room = lobbyRoomFields(admitted: 1, waiting: 0, mine: false)
        for (key, value) in [("is_default", CBOR.bool(false)), ("display_name", .text(" name ")),
                             ("display_name", .text(String(repeating: "👋", count: 81))),
                             ("description", .text("x\u{0}y")), ("extra", .uint(0))] {
            var bad = room
            bad[key] = value
            #expect(throws: MLSError.self) { try snapshot(bad) }
        }
        let account = Data(count: 32)
        for (key, value) in [("display_name", CBOR.text("\u{FEFF}")), ("profile_revision", .uint(.max)),
                             ("unexpected", .array([]))] {
            var profile = ["account": CBOR.bytes(account), "display_name": .text("Kai"), "profile_revision": .uint(1)]
            profile[key] = value
            #expect(throws: MLSError.self) { try MemberChoice(.map(profile)) }
        }
        #expect(throws: MLSError.self) { try LobbyMaintenance(maintenanceFields(revision: .max)) }
    }

    @Test func rejectsInvalidCountsAndInconsistentPersonalPlaces() throws {
        let room = lobbyRoomFields(admitted: 8, waiting: 2, mine: false)
        #expect(throws: MLSError.self) { try LobbyRoom.rooms(.map(["rooms": .array([.map(room), .map(room)])])) }
        for key in ["waiting_count", "has_place", "description", "is_default"] {
            var missing = room
            missing[key] = nil
            #expect(throws: MLSError.self) { try snapshot(missing) }
        }
        for (key, value) in [("waiting_count", CBOR.uint(.max)), ("waiting_count", .uint(3)),
                             ("waiting_count", .bool(false)), ("has_place", .uint(1)), ("max_members", .uint(11))] {
            var invalid = room
            invalid[key] = value
            #expect(throws: MLSError.self) { try snapshot(invalid) }
        }
        #expect(throws: MLSError.self) { try snapshot(lobbyRoomFields(admitted: 11, waiting: 0, mine: false)) }
        #expect(throws: MLSError.self) { try snapshot(lobbyRoomFields(admitted: 1, waiting: 0, mine: true)) }
        #expect(throws: MLSError.self) { try snapshot(room, viewer: 1) }
    }
}

@Test func avatarReferencesRequireAnAccountAndCanonicalDigest() throws {
    let account = Data(repeating: 1, count: 32)
    #expect(throws: MLSError.self) {
        try LobbyRoom.Member(.map(["entry_id": .text(account.hexString), "display_name": .text("P"),
                                   "account": .bytes(Data(count: 31))]))
    }
    for value in [CBOR.text(""), .text(String(repeating: "A", count: 96)), .bytes(Data(count: 48))] {
        #expect(throws: MLSError.self) {
            try MemberChoice(.map(["account": .bytes(account), "display_name": .text("P"),
                                   "profile_revision": .uint(1), "avatar_revision": value]))
        }
    }
}

@Test func directorySearchFindsRoomsByMemberWithoutChangingServerOrder() throws {
    func room(_ id: String, member: String) throws -> LobbyRoom {
        try LobbyRoom(.map([
            "room_id": .text(id), "display_name": .text(id), "description": .text("Reading"),
            "is_default": .bool(false), "max_members": .uint(10), "password_required": .bool(false),
            "waiting_count": .uint(0), "has_place": .bool(false),
            "members": .array([.map(["entry_id": .text(Data(repeating: 1, count: 32).hexString),
                                     "account": .bytes(Data(count: 32)), "display_name": .text(member)])]),
        ]))
    }
    let rooms = try [room("Tea", member: "Élodie"), room("Book-club", member: "小雨")]
    #expect(LobbyRoom.matching("  elodie ", in: rooms) == [rooms[0]])
    #expect(LobbyRoom.matching("小雨", in: rooms) == [rooms[1]])
    #expect(LobbyRoom.matching("book", in: rooms) == [rooms[1]])
    #expect(LobbyRoom.matching("reading", in: rooms) == rooms)
    #expect(LobbyRoom.matching("  ", in: rooms) == rooms)
    #expect(LobbyRoom.matching("missing", in: rooms).isEmpty)
}

@Test func nicknameInputTrimsAndCountsUnicodeScalars() {
    #expect(NicknameInput.value("　小林 🍊 \n") == "小林 🍊")
    #expect(NicknameInput.value("  ") == nil)
    for invalid in ["\u{200B}", "\u{2800}", "\u{300}\u{301}", "Kai\u{202E}", "\u{2066}Ali\u{2069}", "\u{2060}\u{FE0F}"] {
        #expect(NicknameInput.value(invalid) == nil)
    }
    #expect(NicknameInput.value("👩‍💻") == "👩‍💻")
    #expect(NicknameInput.value("e\u{301}")?.utf8.elementsEqual("e\u{301}".utf8) == true)
    #expect(NicknameInput.value("a\u{2028}b") == nil)
    #expect(NicknameInput.value("a\nb") == nil)
    #expect(NicknameInput.value(String(repeating: "🍊", count: 80)) != nil)
    #expect(NicknameInput.value(String(repeating: "e\u{301}", count: 41)) == nil)
}

@Test func directoryKeepsSavedNicknameAcrossDelayedRefreshAndReset() throws {
    let account = Data(repeating: 1, count: 32)
    func profile(_ name: String, _ revision: UInt64) throws -> MemberChoice {
        try MemberChoice(.map(["account": .bytes(account), "display_name": .text(name), "profile_revision": .uint(revision)]))
    }
    let old = try profile("River", 0), assigned = try profile("FJ8QX2PA", 1), reset = try profile("QP6Z7MTR", 2)
    var directory = MemberDirectory()
    try directory.refresh([old], own: account)
    directory.update(assigned)
    try directory.refresh([old], own: account)
    #expect(directory.members == [assigned])
    try directory.refresh([reset], own: account)
    directory.update(assigned)
    #expect(directory.members == [reset])
    #expect(throws: MLSError.self) { try directory.refresh([old, old], own: account) }
    #expect(throws: MLSError.self) { try directory.refresh([], own: account) }
}

#if DEBUG
@MainActor @Test func onlyAnEstablishedDirectoryToleratesTemporaryProfileFailures() async throws {
    let account = Data(repeating: 1, count: 32)
    func profile(_ name: String, _ revision: UInt64) -> CBOR {
        .map(["account": .bytes(account), "display_name": .text(name), "profile_revision": .uint(revision)])
    }
    let next = profile("New", 2)
    var reads = 0
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, _, _ in
        #expect(path == "/profiles")
        reads += 1
        switch reads {
        case 1, 2: return (503, .text("INTERNAL"))
        case 3: throw URLError(.timedOut)
        case 4: return (200, .array([next]))
        case 5: return (403, .text("DENIED"))
        case 6: throw CancellationError()
        default: return (200, .array([.null]))
        }
    }
    defer { api.close() }
    await #expect(throws: ClientFailure(.internalError, httpStatus: 503)) {
        _ = try await ApplicationSession.readProfiles(api, hasSnapshot: false)
    }
    var directory = MemberDirectory()
    let old = try MemberChoice(profile("Old", 1))
    try directory.refresh([old], own: account)
    for _ in 0..<2 {
        let update = try await ApplicationSession.readProfiles(api, hasSnapshot: true)
        #expect(update == nil)
        if let update { try directory.refresh(update, own: account) }
        #expect(directory.members == [old])
    }
    let recovered = try await ApplicationSession.readProfiles(api, hasSnapshot: true)
    try directory.refresh(#require(recovered), own: account)
    #expect(try directory.members == [MemberChoice(next)])
    await #expect(throws: ClientFailure(.denied, httpStatus: 403)) {
        _ = try await ApplicationSession.readProfiles(api, hasSnapshot: true)
    }
    await #expect(throws: CancellationError.self) { _ = try await ApplicationSession.readProfiles(api, hasSnapshot: true) }
    await #expect(throws: MLSError.self) { _ = try await ApplicationSession.readProfiles(api, hasSnapshot: true) }
}
#endif
