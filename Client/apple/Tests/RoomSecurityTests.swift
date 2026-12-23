import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func directoryRequiresCompleteUninterruptedSnapshot() throws {
    let v = try securityVector("directory")
    let items = try #require(v["items_hex"] as? [String]).map { try vectorBytes($0) }
    let own = TrustedDevice(account: Data(repeating: 0xa1, count: 32), root: Data(repeating: 0x72, count: 2592),
                            id: Data(repeating: 33, count: 32), fingerprint: Data(count: 48))
    func read(_ parts: [Data]) throws -> [StatusDirectory.Account] {
        var directory = StatusDirectory(own: own)
        var stream = HTTPEventStream()
        stream.itemLimit = 4096
        let bytes = parts.reduce(Data(), +)
        for start in stride(from: 0, to: bytes.count, by: 193) {
            let end = min(start + 193, bytes.count)
            try stream.receive(bytes[start..<end], ended: end == bytes.count) { try directory.append($0) }
        }
        return try directory.finish()
    }
    try #require(items.count == 3)
    let result = try read(items)
    #expect(result.count == 1 && result.first?.devices.count == 33 && result.first?.devices.last == own.id)
    #expect(throws: ClientFailure(.directoryInvalid)) { try read(Array(items.dropLast())) }
    #expect(throws: ClientFailure(.directoryInvalid)) { try read([items[1], items[0], items[2]]) }
    #expect(throws: ClientFailure(.directoryInvalid)) { try read(items + [Data([0])]) }
    #expect(throws: MLSError.self) { try read([items[0], items[1], Data(items[2].dropLast())]) }
    guard case .map(var row) = try CBOR.decode(items[0]) else { throw MLSError.invalid }
    row["devices"] = .array((1...33).map { .bytes(Data(repeating: UInt8($0), count: 32)) })
    #expect(throws: ClientFailure(.directoryLimit)) { try read([CBOR.map(row).data]) }
    row["devices"] = .array([.bytes(own.id)])
    row["root"] = .bytes(Data(count: 2592))
    #expect(throws: ClientFailure(.identityChanged)) { try read([CBOR.map(row).data]) }
}

@Test func profileRosterAndMutualProgressMatchAllThreeClients() throws {
    let v = try securityVector("three"), input = try #require(v["input_cbor"] as? [String: String])
    #expect(try ChirpProtocol.declaration.data == vectorBytes(v["profile_cbor"]))
    let siteFields = try CBOR.decode(vectorBytes(input["site"])).items
    let site = try ServerConnection(invite: "chirp://connect?v=6&origin=\(siteFields[2].string)&sid=\(siteFields[1].blob.base64URL)&root=\(Data(count: 48).base64URL)")
    let members = try CBOR.decode(vectorBytes(input["roster"])).items.map { item in
        let row = try item.items
        return try ReportScope.Member(entry: row[0].blob, account: row[1].blob, device: row[2].blob, fingerprint: row[3].blob)
    }
    let now = ContinuousClock.now
    var tracker = RoomSecurityTracker()
    for local in members.indices {
        let place = try RoomAdmission(roomID: siteFields[3].string, entry: members[local].entry)
        let scope = try ReportScope(site: site, admission: place, session: siteFields[4].blob, revision: 4, members: members)
        #expect(try scope.digest == vectorBytes(v["roster_hash"]))
        tracker = RoomSecurityTracker()
        for sample in try #require(v["progress"] as? [[Any]]) {
            let masks = try #require(sample[0] as? [Int]), count = try #require(sample[1] as? Int)
            let rows = masks.enumerated().map { index, mask in
                TrustRow(mask: UInt16(mask), expires: index == local ? nil : now + .seconds(1))
            }
            let event = tracker.update(scope: scope, rows: rows, at: now)
            #expect(tracker.view(at: now).done == count && tracker.view(at: now).total == 3)
            #expect(tracker.view(at: now).mine.count == 2 && tracker.view(at: now).others.count == 1)
            #expect(tracker.view(at: now).level == (count == 3 ? .verified : .limited))
            #expect(event == (count == 3 ? .verified : nil))
            #expect(tracker.update(scope: scope, rows: rows, at: now) == nil)
        }
        // Advance the reader without running any timers or another native
        // sample. Expiry of one row must leave the unrelated pair intact.
        let earlier = now + .milliseconds(333), later = now + .seconds(1)
        let first = (local + 1) % 3
        let fresh = members.indices.map {
            TrustRow(mask: UInt16(7 ^ (1 << $0)), expires: $0 == local ? nil : ($0 == first ? earlier : later))
        }
        #expect(tracker.update(scope: scope, rows: fresh, at: now) == nil)
        #expect(tracker.view(at: earlier - .nanoseconds(1)).level == .verified)
        let partial = tracker.view(at: earlier)
        #expect(partial.expires == later && partial.level == .pending && partial.done == 1)
        #expect(partial.mine.first { $0.second == members[first].entry }?.status == .pending)
        #expect(partial.others[0].status == .pending && !partial.rosterChanged)
        let none = tracker.view(at: later)
        #expect(none.expires == nil && none.level == .pending && none.done == 0)
        tracker.retire()
        #expect(tracker.view(at: later).total == 0 && tracker.expires == nil)
        let expired = members.indices.map { TrustRow(mask: UInt16(7 ^ (1 << $0)), expires: $0 == local ? nil : now) }
        #expect(tracker.update(scope: scope, rows: expired, at: now) == nil)
        #expect(tracker.view(at: now).level == .pending && tracker.view(at: now).done == 0)
        var limited = expired
        limited[local] = TrustRow(mask: 0)
        #expect(tracker.update(scope: scope, rows: limited, at: now) == .limited)
        limited[(local + 1) % 3] = TrustRow(mask: nil, conflict: true)
        #expect(tracker.update(scope: scope, rows: limited, at: now) == nil)
        #expect(tracker.view(at: now).level == .unsafe)
    }
}

@Test func rotationHTTPAndNativeClockBytesMatchForOneTwoAndTenMembers() throws {
    let v = try securityVector("rotation")
    let cases = try #require(v["cases"] as? [[String: Any]])
    for item in cases {
        let http = try #require(item["http"] as? [String: String])
        let abi = try #require(item["abi"] as? [String: Any])
        let count = try #require(item["n"] as? Int), me = try #require(item["me"] as? Int)
        let state = try GroupSnapshot(CBOR.decode(vectorBytes(http["state"])).field("state"))
        let challenge = try vectorBytes(abi["out74"])
        let entry = state.target[me].entry
        #expect(try state.recipient(entry).admitted)
        #expect(state.challenges?[me] == challenge && state.members.count == count && state.verifyReady)
        #expect(try CBOR.decode(vectorBytes(http["readies"])).field("challenge") == .bytes(challenge))
        #expect(try CBOR.decode(vectorBytes(http["accept"])).field("rotate_boxes").data == vectorBytes(abi["out75"]))
        for key in ["switch", "switch_null"] where http[key] != nil {
            let event = try CBOR.decode(vectorBytes(http[key]))
            let switched = try GroupSnapshot(switchEvent: event, after: state)
            let initRow = try #require(switched.rotationInit)
            let grant = try initRow.field("grant")
            let boxes = try initRow.field("rotate_boxes")
            #expect(try initRow.field("entry_id") == .text(entry.hexString))
            #expect(try initRow.field("challenge") == .bytes(challenge))
            #expect(boxes.validBoxes(count: count - 1, size: 35))
            let now = ContinuousClock.now
            let window = try RotationWindow(requested: now - .milliseconds(600), frozen: now - .milliseconds(300),
                received: now - .milliseconds(10), deadline: now + .seconds(4), baseEnd: now + .seconds(2),
                continuous: true, grant: grant, round: switched.active, members: count)
            let input = try window.parameters(entry: entry, challenge: challenge, boxes: boxes, at: now)
            let op = try #require(abi["op76"] as? [String])
            #expect(try input.data == vectorBytes(grant == .null ? abi["init_null"] : op[4]))
            let output = try CBOR.decode(vectorBytes(abi[grant == .null ? "out76_null" : "out76"]))
            let permit = try window.installed(output, at: now, now: now + .milliseconds(20))
            #expect(permit.lease == (grant == .null ? nil : now + .milliseconds(2680)))
            #expect(permit.proof == (grant == .null || count == 1 ? nil : now + .milliseconds(970)))
            #expect(permit.states.count == count - 1)
            #expect(throws: ClientFailure(.groupLeaseExpired)) {
                try window.installed(output, at: now, now: now + .seconds(2))
            }
        }
    }
}
