import ChirpMLS
import Foundation
import Observation

private let voiceProfile = CBOR.text(ChirpProtocol.voice)

struct RoomAdmission: Equatable, Sendable {
    let roomID: String
    let entry: Data
    static func validID(_ value: String) -> Bool {
        (1...64).contains(value.utf8.count) && value.utf8.allSatisfy {
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 95 || $0 == 45
        }
    }
    var eventFields: [String: CBOR] {
        var result = fields
        #if os(iOS)
        result["platform"] = .text("ios")
        #else
        result["platform"] = .text("macos")
        #endif
        return result
    }
    var entryID: String { entry.hexString }
    var fields: [String: CBOR] { ["room": .text(roomID), "entry_id": .text(entryID)] }
}

struct RoomSwitchRequest {
    let source: RoomAdmission
    let target: LobbyRoom
    let password: String

    var confirmationMessage: LocalizedMessage {
        "离开会清空本房聊天和草稿，并停止附件传输。随后会申请开麦加入「\(target.name)」。若目标房满员、密码更改或服务器开始维护，可能无法加入。离开后即使取消申请，返回原房也需重新加入。"
    }

    func validate(current: RoomAdmission?, destination: LobbyRoom?, maintenance: Bool) throws {
        guard !maintenance else { throw ClientFailure(.maintenance) }
        guard current == source, target.id != source.roomID, let destination,
              destination.id == target.id, destination.name == target.name,
              destination.passwordRequired == target.passwordRequired else { throw ClientFailure(.groupStateChanged) }
        guard destination.canRequestPlace else { throw ClientFailure(.roomFull) }
    }
}

/// A read-only check belongs to the target page or password sheet that started it.
@MainActor @Observable final class RoomSwitchPreview {
    private(set) var checking: RoomSwitchRequest?
    var confirmation: RoomSwitchRequest?
    @ObservationIgnored private var task: Task<Void, Never>?

    func start(_ request: RoomSwitchRequest, preflight: @escaping @MainActor () async throws -> Void,
               failed: @escaping @MainActor (Error) -> Void) {
        guard checking == nil, confirmation == nil else { return }
        checking = request
        task = Task {
            do {
                try await preflight()
                guard !Task.isCancelled else { return }
                confirmation = request
            } catch {
                guard !Task.isCancelled else { return }
                failed(error)
            }
            checking = nil
            task = nil
        }
    }

    func cancel() {
        task?.cancel()
        task = nil
        checking = nil
        confirmation = nil
    }
}

extension APIClient {
    struct RoomPreflight {
        fileprivate let connection: APIClient
        fileprivate let room: String
        fileprivate let fields: [String: CBOR]
    }

    /// This request never reserves a place, even while the caller is still in another room.
    func preflight(room: String, password: String) async throws -> RoomPreflight {
        guard RoomAdmission.validID(room) else { throw MLSError.invalid }
        var request: [String: CBOR] = ["room": .text(room), "voice_profile": voiceProfile]
        if !password.isEmpty { request["password"] = .text(password) }
        guard try await post("/room/preflight", request) == .map([:]) else { throw MLSError.invalid }
        try Task.checkCancellation()
        return RoomPreflight(connection: self, room: room, fields: request)
    }

    func reserve(room: String, password: String) async throws -> RoomAdmission {
        try await reserve(preflight(room: room, password: password))
    }

    func reserve(_ request: RoomPreflight) async throws -> RoomAdmission {
        guard request.connection === self else { throw ClientFailure(.groupStateChanged) }
        try Task.checkCancellation()
        // Once the write starts, keep its receipt even on cancellation. Only
        // that exact entry may be released, including if promotion won.
        let entry = try await Task { try await post("/room/reserve", request.fields).string }.value
        let admission = try RoomAdmission(roomID: request.room, entry: Data(hex: entry, count: 32))
        if Task.isCancelled {
            _ = try await Task { try await leaveRoom(admission) }.value
            throw CancellationError()
        }
        return admission
    }
}

enum TrustResult: String, Sendable {
    case eligible, unavailable, blocked
}

struct WaitingRequest: Identifiable, Equatable, Sendable {
    enum Status: String, Sendable { case checking, queued, preparing }

    struct Pair: Equatable, Sendable {
        let member: RoomMember
        let memberResult: TrustResult?
        let waitingResult: TrustResult?
        var complete: Bool { memberResult == .eligible && waitingResult == .eligible }

        init(_ row: CBOR, members: [RoomMember]) throws {
            let entry = try Data(hex: row.field("peer").string, count: 32)
            guard case .map(let fields) = row,
                  Set(fields.keys).isSubset(of: ["peer", "member_result", "waiting_result"]),
                  let member = members.first(where: { $0.entry == entry })
            else { throw MLSError.invalid }
            self.member = member
            func result(_ key: String) throws -> TrustResult? {
                guard let value = fields[key] else { return nil }
                guard let result = try TrustResult(rawValue: value.string), result != .blocked else { throw MLSError.invalid }
                return result
            }
            memberResult = try result("member_result")
            waitingResult = try result("waiting_result")
        }
    }

    let applicant: RoomMember
    let status: Status
    let pairs: [Pair]
    let expires: ContinuousClock.Instant
    let expiring: Bool
    var id: Data { applicant.entry }

    init(_ row: CBOR, members: [RoomMember], now: ContinuousClock.Instant) throws {
        applicant = try RoomMember(row)
        guard !applicant.admitted, case .map(let fields) = row,
              Set(fields.keys) == ["entry_id", "account", "device", "admitted", "status", "pairs", "expires_in_ms", "expiring"],
              let status = try Status(rawValue: row.field("status").string),
              // Go expresses the underlying interval as signed nanoseconds.
              let ms = try Int64(exactly: row.field("expires_in_ms").number), ms <= Int64.max / 1_000_000
        else { throw MLSError.invalid }
        self.status = status
        pairs = try row.field("pairs").items.map { try Pair($0, members: members) }
        expires = now + .milliseconds(ms)
        expiring = try row.field("expiring").flag
    }

    // A formal recipient can see only its own pair.
    func validate(visible: [RoomMember], total: Int, preparing: Bool) throws {
        guard pairs.count == visible.count, zip(pairs, visible).allSatisfy({ $0.member.sameDevice(as: $1) }),
              (status == .preparing) == preparing else { throw MLSError.invalid }
        let complete = total > 0 && pairs.allSatisfy(\.complete)
        switch status {
        case .preparing: guard total == 0 || complete else { throw MLSError.invalid }
        case .queued: guard complete else { throw MLSError.invalid }
        case .checking: guard !complete || visible.count < total else { throw MLSError.invalid }
        }
    }
}

extension WaitingRequest {
    var progress: LocalizedMessage { "已完成 \(pairs.filter(\.complete).count)/\(pairs.count)" }

    // Only the applicant sees every pair. Members receive one pair and the
    // aggregate status, so they cannot infer a count or name other participants.
    var delayReason: LocalizedMessage? {
        switch status {
        case .queued: "设备检查已完成，正在排队加入。"
        case .checking where pairs.isEmpty: "正在等待首位成员加入。"
        case .checking where pairs.contains(where: { $0.memberResult == .unavailable || $0.waitingResult == .unavailable }):
            "设备授权暂不可用，正在等待更新。"
        case .checking: "正在等待成员回应"
        case .preparing: nil
        }
    }
}

struct GroupSnapshot {
    enum Kind: String { case first, rebuild, rotate, add }

    let session: Data
    let revision: UInt64
    let members: [RoomMember]
    let requests: [WaitingRequest]
    let reservations: [RoomMember]
    let target: [RoomMember]
    let kind: Kind?
    let candidate: String
    let active: String
    let hash: Data?
    let verifyReady: Bool
    private(set) var challenges: [Data]?
    private(set) var rotationInit: CBOR?
    // Only an ordered decision carries this value. Even zero is distinct
    // from a snapshot, which cannot authorize activation.
    let switchGrace: Duration?

    private static func formalMembers(_ value: CBOR) throws -> [RoomMember] {
        try value.field("members").items.map { row in
            guard case .map(let fields) = row,
                  Set(fields.keys).isSubset(of: ["entry_id", "account", "device", "admitted", "alias", "platform"])
            else { throw MLSError.invalid }
            let member = try RoomMember(row)
            guard member.admitted else { throw MLSError.invalid }
            return member
        }
    }

    init(switchEvent event: CBOR, after previous: GroupSnapshot) throws {
        guard case .map(let fields) = event, fields["kind"] == .text("switch"),
              Set(fields.keys).isSubset(of: ["kind", "session", "roster_revision", "round", "candidate_kind",
                                             "target", "members", "hash", "base", "old_receive_ms", "rotate_init"]),
              let kind = previous.kind, previous.verifyReady,
              fields["candidate_kind"] == .text(kind.rawValue), fields["round"] == .text(previous.candidate),
              fields["session"] == .bytes(previous.session),
              fields["base"] == (previous.active.isEmpty ? nil : .text(previous.active)),
              fields["target"] == .array(previous.target.map { .text($0.entry.hexString) })
        else { throw MLSError.rejected }
        guard (kind == .rotate) == (fields["rotate_init"] != nil) else { throw MLSError.rejected }
        rotationInit = fields["rotate_init"]
        let ms = try fields["old_receive_ms"]?.number
        let digest = try event.field("hash").blob
        let formal = try Self.formalMembers(event)
        let aliases = formal.compactMap(\.alias)
        guard digest.count == 48, formal.count == previous.target.count,
              zip(formal, previous.target).allSatisfy({ $0.sameDevice(as: $1) }),
              Set(aliases).count == aliases.count,
              ms.map({ !previous.active.isEmpty && (1...1000).contains($0) }) ?? true
        else { throw MLSError.rejected }
        session = previous.session
        revision = try event.field("roster_revision").number
        let promoted = kind == .first || kind == .add
        guard promoted ? (previous.revision < .max && revision == previous.revision + 1) : revision == previous.revision
        else { throw MLSError.rejected }
        members = formal
        // Reports belong to the old revision. Keep the other reservation IDs
        // for pending saves and muted reminders until the new reports arrive.
        reservations = previous.reservations.filter { waiting in
            !formal.contains { $0.entry == waiting.entry }
        }
        requests = promoted ? [] : previous.requests
        active = previous.candidate
        hash = digest
        switchGrace = .milliseconds(Int(ms ?? 0))
        self.kind = nil
        candidate = ""
        target = []
        verifyReady = false
    }

    init(_ value: CBOR, now: ContinuousClock.Instant = .now) throws {
        guard case .map(let fields) = value, fields["voice_profile"] == voiceProfile,
              Set(fields.keys).isSubset(of: ["voice_profile", "session", "roster_revision", "members", "waiting",
                                             "active", "hash", "candidate", "candidate_kind",
                                             "target", "creator", "base", "verify_ready", "rotate_challenges"]) else { throw MLSError.invalid }
        session = try value.field("session").blob
        revision = try value.field("roster_revision").number
        let formal = try Self.formalMembers(value)
        members = formal
        requests = try value.field("waiting").items.map { try WaitingRequest($0, members: formal, now: now) }
        reservations = requests.map(\.applicant)
        let all = members + reservations
        let aliases = members.compactMap(\.alias)
        func ordered(_ rows: [RoomMember]) -> Bool {
            zip(rows, rows.dropFirst()).allSatisfy { $0.entry.lexicographicallyPrecedes($1.entry) }
        }
        guard session.count == 32, revision > 0, (1...10).contains(all.count),
              ordered(members), ordered(reservations),
              Set(all.map(\.entry)).count == all.count, Set(all.map(\.account)).count == all.count,
              Set(all.map(\.device)).count == all.count, Set(aliases).count == aliases.count else { throw MLSError.invalid }

        hash = try fields["hash"]?.blob
        if let id = try fields["active"]?.string {
            _ = try Data(hex: id, count: 32)
            guard !members.isEmpty, hash?.count == 48 else {
                throw MLSError.invalid
            }
            active = id
        } else {
            guard hash == nil else { throw MLSError.invalid }
            active = ""
        }
        switchGrace = nil

        guard let id = try fields["candidate"]?.string else {
            guard ["candidate_kind", "creator", "target", "base", "verify_ready", "rotate_challenges"].allSatisfy({ fields[$0] == nil })
            else { throw MLSError.invalid }
            candidate = ""
            kind = nil
            target = []
            verifyReady = false
            return
        }
        _ = try Data(hex: id, count: 32)
        candidate = id
        guard fields["verify_ready"] == nil || fields["verify_ready"] == .bool(true) else { throw MLSError.invalid }
        verifyReady = fields["verify_ready"] != nil
        let base = try fields["base"]?.string
        kind = try Kind(rawValue: value.field("candidate_kind").string)
        switch kind {
        case .first where revision == 1 && members.isEmpty && reservations.count == 1 && base == nil:
            target = reservations
        case .rebuild where active.isEmpty && base == nil:
            target = members
        case .rotate where !active.isEmpty && base == active:
            target = members
        case .add where !members.isEmpty && base == (active.isEmpty ? nil : active):
            let selected = requests.filter { $0.status == .preparing }
            guard selected.count == 1 else { throw MLSError.invalid }
            target = (members + [selected[0].applicant]).sorted { $0.entry.lexicographicallyPrecedes($1.entry) }
        default: throw MLSError.invalid
        }
        if let row = fields["rotate_challenges"] {
            let challenges = try row.items.map { try $0.blob }
            guard kind == .rotate, verifyReady, challenges.count == target.count,
                  challenges.allSatisfy({ $0.count == 32 }), Set(challenges).count == target.count else {
                throw MLSError.invalid
            }
            self.challenges = challenges
        }
        guard id != active, let first = target.first, try value.field("creator").string == first.entry.hexString,
              try value.field("target").items == target.map({ .text($0.entry.hexString) }) else { throw MLSError.invalid }
    }

    func recipient(_ entry: Data) throws -> RoomMember {
        if let me = members.first(where: { $0.entry == entry }) {
            guard kind != .add || !active.isEmpty else { throw MLSError.rejected }
            for request in requests {
                try request.validate(visible: [me], total: members.count, preparing: target.contains(request.applicant))
            }
            return me
        }
        guard requests.count == 1, let request = requests.first, request.id == entry,
              active.isEmpty, members.allSatisfy({ $0.alias == nil && !$0.hasPlatformField }),
              target.isEmpty || target.contains(request.applicant) else { throw MLSError.rejected }
        try request.validate(visible: members, total: members.count, preparing: !target.isEmpty)
        return request.applicant
    }
}
