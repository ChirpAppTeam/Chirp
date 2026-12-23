import ChirpMLS
import Foundation

enum RoomRotationStatus: Equatable {
    case establishing, unavailable
    case current(RoomRotation, seconds: Int)
    // Presentation only. Reports are unconfirmed. With no countdown the
    // schedule is historical, pending the first permit of the new round.
    case updating(RoomRotation, seconds: Int?)
}

/// Advisory relay data. Only the ordered room stream can activate a round.
struct RoomRotation: Equatable {
    enum Reason: String {
        case initial = "initial_connection", membership = "members_changed"
        case scheduled = "scheduled_rotation", recovery

        var title: LocalizedMessage {
            switch self {
            case .initial: "启用首轮密钥"
            case .membership: "房间成员变化"
            case .scheduled: "例行换钥"
            case .recovery: "恢复通信换钥"
            }
        }
    }

    let number: Int
    let reason: Reason
    let established: Date
    let switched: Date
    let intervalSeconds: Int
    let members: Int
    let targetCount: Int
    let ready: Int
    let accepted: Int
    private let candidate: String
    private let kind: GroupSnapshot.Kind?
    private let verifyReady: Bool
    private let requested: ContinuousClock.Instant
    private let expires: ContinuousClock.Instant
    private let target: ContinuousClock.Instant

    var rotating: Bool { !candidate.isEmpty }
    // A membership change can have the same member count while referring
    // to a different target. Only bridge an ordinary rotation.
    func isSameRosterRotation(with orderedKind: GroupSnapshot.Kind?) -> Bool {
        switch (kind, orderedKind) {
        case (.rotate, nil), (nil, .rotate), (.rotate, .rotate): true
        default: false
        }
    }
    var progress: LocalizedMessage? {
        guard rotating else { return nil }
        if accepted == targetCount { return "已收齐确认，等待切换" }
        if verifyReady { return "等待设备确认新密钥" }
        return ready == targetCount ? "已收齐就绪报告" : "正在准备新密钥"
    }

    init(_ value: CBOR, round: String, requested: ContinuousClock.Instant, expires: ContinuousClock.Instant) throws {
        let start = try value.field("established_at_ms").number
        let last = try value.field("switched_at_ms").number
        let server = try value.field("server_time_ms").number
        let interval = try value.field("interval_ms").number
        let remaining = try value.field("next_in_ms").number
        guard case .map(let fields) = value, fields.count == (fields["candidate"] == nil ? 8 : 15), let members = try Int(exactly: value.field("members").number),
              (1...10).contains(members) else { throw MLSError.invalid }
        if let id = try fields["candidate"]?.string {
            _ = try Data(hex: id, count: 32)
            guard let kind = try GroupSnapshot.Kind(rawValue: value.field("candidate_kind").string),
                  id != round, fields["base"] == .text(round), kind == .rotate || kind == .add,
                  let count = try Int(exactly: value.field("target_count").number),
                  count == members + (kind == .add ? 1 : 0), count <= 10 else { throw MLSError.invalid }
            targetCount = count
            candidate = id
            self.kind = kind
            verifyReady = try value.field("verify_ready").flag
            guard let ready = try Int(exactly: value.field("ready").number),
                  let accepted = try Int(exactly: value.field("accepted").number) else { throw MLSError.invalid }
            guard ready <= count, accepted <= ready,
                  verifyReady ? (ready == count && (kind == .add || remaining == 0)) : accepted == 0
            else { throw MLSError.invalid }
            self.ready = ready
            self.accepted = accepted
        } else {
            guard ["candidate_kind", "base", "target_count", "verify_ready", "ready", "accepted"].allSatisfy({ fields[$0] == nil })
            else { throw MLSError.invalid }
            targetCount = members
            candidate = ""
            kind = nil
            verifyReady = false
            ready = 0
            accepted = 0
        }
        guard let number = try Int(exactly: value.field("number").number), number > 0,
              let reason = try Reason(rawValue: value.field("reason").string),
              (number == 1) == (reason == .initial || reason == .membership),
              start > 0, start <= last, last <= server, server < 253_402_300_800_000,
              number > 1 || start == last,
              (1_000...86_400_000).contains(interval), interval.isMultiple(of: 1_000), remaining <= interval else { throw MLSError.invalid }
        self.number = number
        self.reason = reason
        self.members = members
        established = Date(timeIntervalSince1970: Double(start) / 1_000)
        switched = Date(timeIntervalSince1970: Double(last) / 1_000)
        intervalSeconds = Int(interval / 1_000)
        self.requested = requested
        self.expires = expires
        target = requested + .milliseconds(Int(remaining))
    }

    // Travel time and sleep consume the estimate.
    func remainingSeconds(at now: ContinuousClock.Instant, members: Int) -> Int? {
        guard requested <= now, now < expires, self.members == members else { return nil }
        let remaining = max(.zero, now.duration(to: target)).components
        return Int(remaining.seconds) + (remaining.attoseconds > 0 ? 1 : 0)
    }

    // A permit and a state event can overtake each other. Hide mismatched
    // progress until the next sample.
    func status(at now: ContinuousClock.Instant, candidate: String, kind: GroupSnapshot.Kind?,
                verifyReady: Bool, members: Int) -> RoomRotationStatus {
        guard self.candidate == candidate, self.kind == kind, self.verifyReady == verifyReady,
              let seconds = remainingSeconds(at: now, members: members) else { return .unavailable }
        return .current(self, seconds: seconds)
    }
}
