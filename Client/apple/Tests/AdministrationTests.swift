import ChirpMLS
import CryptoKit
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private func adminDevice(_ device: UInt8 = 2, account: UInt8 = 1, fingerprint: UInt8 = 3,
                         banned: Bool = false, revoked: Bool = false) -> CBOR {
    .map(["device": .bytes(Data(repeating: device, count: 32)), "name": .text("Kai"),
          "account": .bytes(Data(repeating: account, count: 32)),
          "fingerprint": .bytes(Data(repeating: fingerprint, count: 48)),
          "banned": .bool(banned), "revoked": .bool(revoked)])
}

private func review(_ path: String, _ fields: [String: CBOR] = [:]) -> AdminIntent {
    AdminIntent(id: UUID(), path: "/admin/" + path, body: .map(fields),
                challenge: String(repeating: "c", count: 64), expires: .now + .seconds(60))
}

struct AdministrationTests {
    @Test func losingAllDevicesDoesNotBanTheAccount() throws {
        let active = try AdminDevice(adminDevice())
        #expect(!active.blocked && active.canBanAccount)
        let recovered = try AdminDevice(adminDevice(revoked: true))
        #expect(recovered.blocked && recovered.revoked && !recovered.banned && recovered.canBanAccount)
        for revoked in [false, true] {
            let disabled = try AdminDevice(adminDevice(banned: true, revoked: revoked))
            #expect(disabled.blocked && disabled.banned && !disabled.canBanAccount)
        }
        for op in ["approve", "ban-device", "ban-account", "room/delete"] {
            #expect(review(op).requiresPresence)
        }
        for op in ["reject", "room/kick", "room/rename", "reset-name", "registration", "maintenance"] {
            #expect(!review(op).requiresPresence)
        }
    }

    @Test func repliesMustMatchTheReviewedChange() throws {
        let room = ["room": CBOR.text("study")]
        func echo(id: String = "study", name: String = "Café", description: String = "",
                  password: Bool = false) -> CBOR {
            .map(["room_id": .text(id), "display_name": .text(name), "description": .text(description),
                  "is_default": .bool(id == "friends"), "password_required": .bool(password)])
        }
        for path in ["registration", "approve", "reject", "ban-device", "ban-account", "room/kick", "room/delete"] {
            #expect(try review(path).accepts(.map([:])))
            #expect(try !review(path).accepts(.map(["ok": .bool(true)])))
        }
        let rename = review("room/rename", ["room": .text("study"), "name": .text("Café")])
        #expect(try rename.accepts(echo()))
        #expect(try !rename.accepts(echo(id: "other")))
        #expect(try !rename.accepts(echo(name: "Cafe\u{301}")))
        let reset = review("room/description", ["room": .text("study"), "description": .text("")])
        #expect(try reset.accepts(echo(description: AdminRoomInput.defaultDescription)))
        #expect(try !reset.accepts(echo()))
        #expect(try review("room/password", room).accepts(echo(password: true)))
        #expect(try !review("room/clear-password", room).accepts(echo(password: true)))
        let create = review("room/create", ["name": .text("Café")])
        #expect(try create.accepts(echo()))
        #expect(try !create.accepts(echo(id: "friends")))
        #expect(try !create.accepts(echo(password: true)))
        let profile = CBOR.map(["account": .bytes(Data(count: 32)), "display_name": .text("A4Z82XQ1"),
                                "profile_revision": .uint(2)])
        #expect(try review("reset-name", ["account": .bytes(Data(count: 32))]).accepts(profile))
        #expect(try !review("reset-name", ["account": .bytes(Data(repeating: 1, count: 32))]).accepts(profile))
    }

    @Test func maintenanceAcknowledgesTheNextRevisionAndRequestedDuration() throws {
        let start = review("maintenance", ["revision": .uint(7), "minutes": .uint(5)])
        let stop = review("maintenance", ["revision": .uint(7), "minutes": .uint(0)])
        func ack(_ revision: UInt64, _ duration: UInt64) -> CBOR {
            .map(["revision": .uint(revision), "active": .bool(duration != 0),
                  "started_at": .uint(duration == 0 ? 0 : 1), "deadline_at": .uint(duration == 0 ? 0 : duration + 1)])
        }
        #expect(try start.accepts(ack(8, 300)))
        #expect(try start.accepts(ack(8, 330)))
        #expect(try !start.accepts(ack(8, 299)))
        #expect(try !start.accepts(ack(7, 300)))
        #expect(try !start.accepts(ack(9, 300)))
        #expect(try !start.accepts(ack(8, 0)))
        #expect(try !stop.accepts(ack(8, 300)))
        #expect(try stop.accepts(ack(8, 0)))
        let reviewed = AdminTarget.maintenance(revision: 7, active: true)
        #expect(try reviewed.matches(rooms: [], maintenance: LobbyMaintenance(ack(7, 300))))
        #expect(try !reviewed.matches(rooms: [], maintenance: LobbyMaintenance(ack(8, 300))))
    }

    @Test func kickingTheOldEntryCannotFollowARejoiningMember() throws {
        var fields = lobbyRoomFields(admitted: 1, waiting: 0, mine: false)
        let room = try LobbyRoom(.map(fields))
        let kick = AdminTarget.room(room.configuration, removing: room.members.first)
        #expect(kick.matches(rooms: [room], maintenance: nil))
        fields["members"] = .array([.map(["entry_id": .text(String(repeating: "b", count: 64)),
                                         "display_name": .text("P"), "account": .bytes(room.members[0].account)])])
        let returned = try LobbyRoom(.map(fields))
        #expect(!kick.matches(rooms: [returned], maintenance: nil))
        let change = AdminTarget.room(room.configuration, removing: nil)
        #expect(change.matches(rooms: [returned], maintenance: nil))
        fields["password_required"] = .bool(false)
        #expect(try !change.matches(rooms: [LobbyRoom(.map(fields))], maintenance: nil))
    }

    #if DEBUG
    private var own: TrustedDevice {
        TrustedDevice(account: Data(repeating: 1, count: 32), root: Data(count: 2592),
                      id: Data(repeating: 2, count: 32), fingerprint: Data(repeating: 3, count: 48))
    }

    @MainActor @Test func deviceRowsMustIncludeTheActualLoginAndTrustTheCorrectAccount() async throws {
        var list = [adminDevice(), adminDevice(4, account: 8)]
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { _, _, _ in (200, .array(list)) }
        defer { api.close() }
        #expect(try await api.listedDevices(own: own, all: true).count == 2)
        await #expect(throws: ClientFailure(.identityChanged)) { try await api.listedDevices(own: own, all: false) }
        let target = try AdminTarget.member(AdminDevice(list[1]))
        try await api.recheckAdmin(target, own: own)
        list[1] = adminDevice(4, account: 8, revoked: true)
        await #expect(throws: ClientFailure(.adminTargetChanged)) { try await api.recheckAdmin(target, own: own) }
        for invalid in [adminDevice(4), adminDevice(account: 8), adminDevice(fingerprint: 4), adminDevice(revoked: true)] {
            list = [invalid]
            await #expect(throws: ClientFailure(.identityChanged)) { try await api.listedDevices(own: own, all: true) }
        }
        list = [adminDevice(), adminDevice()]
        await #expect(throws: MLSError.self) { try await api.listedDevices(own: own, all: true) }
    }

    @MainActor @Test func confirmationsAreOneUseAndBoundToTheCurrentLogin() async throws {
        @MainActor final class Exchange {
            var response: (Int, CBOR)?
            var calls = 0
        }
        let exchange = Exchange()
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { path, body, _ in
            exchange.calls += 1
            if let response = exchange.response { return response }
            return (428, .map(["operation": .text(path), "challenge": .text(String(repeating: "e", count: 64)),
                               "digest": .bytes(Data(SHA384.hash(data: body.data)))]))
        }
        defer { api.close() }
        let fields = ["room": CBOR.text("study")]
        let path = "/admin/room/delete"
        var removed = [String]()
        api.onRoomRemoval = { room, entry in if entry == nil { removed.append(room) } }
        let old = try await api.prepareAdmin(path, fields)
        let fresh = try await api.prepareAdmin(path, fields)
        api.dismissAdmin(old)
        await #expect(throws: ClientFailure(.adminExpired)) { try await api.confirmAdmin(old) }
        exchange.response = (200, .map([:]))
        try await api.confirmAdmin(fresh)
        await #expect(throws: ClientFailure(.adminExpired)) { try await api.confirmAdmin(fresh) }
        #expect(exchange.calls == 3 && removed == ["study"])
        exchange.response = nil
        let later = try await api.prepareAdmin(path, fields)
        api.loginContinuity = Data(count: 32)
        await #expect(throws: ClientFailure(.adminExpired)) { try await api.confirmAdmin(later) }
        let uncertain = try await api.prepareAdmin(path, fields)
        exchange.response = (200, .map(["ok": .bool(true)]))
        await #expect(throws: ClientFailure(.adminResultUncertain)) { try await api.confirmAdmin(uncertain) }
        await #expect(throws: ClientFailure(.adminExpired)) { try await api.confirmAdmin(uncertain) }
        #expect(exchange.calls == 6 && removed.count == 1)
        exchange.response = nil
        let ban = try await api.prepareAdmin("/admin/ban-account", ["account": .bytes(Data(count: 32))])
        exchange.response = (403, .text("DENIED"))
        await #expect(throws: ClientFailure(.adminBanDenied, httpStatus: 403)) { try await api.confirmAdmin(ban) }
        exchange.response = (428, .map(["operation": .text(path), "challenge": .text(String(repeating: "a", count: 64)),
                               "digest": .bytes(Data(count: 48))]))
        await #expect(throws: MLSError.rejected) { try await api.prepareAdmin(path, fields) }
    }
    #endif
}
