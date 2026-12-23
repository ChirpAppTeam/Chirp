import Foundation

struct TrustRow {
    let mask: UInt16?
    var expires: ContinuousClock.Instant?
    var conflict = false
}

/// Pairwise assertions, independent of the audio permit. A missing report
/// cannot upgrade a pair. An explicit zero in either direction is sufficient.
struct RoomSecurity: Equatable, Sendable {
    enum Level: Equatable, Sendable { case connecting, solo, pending, limited, verified, unsafe }
    struct Pair: Equatable, Identifiable, Sendable {
        enum Status: Equatable, Sendable { case checkDevice, waiting, pending, complete, incomplete }
        let first: Data
        let second: Data
        let status: Status
        var id: Data { first + second }
    }

    var level: Level = .connecting
    var mine = [Pair]()
    var others = [Pair]()
    var total: Int { mine.count + others.count }
    var done: Int { (mine + others).count { $0.status == .complete } }
    var expires: ContinuousClock.Instant?
    var rosterChanged = false

    static func project(entries: [Data], local: Int, rows: [TrustRow], now: ContinuousClock.Instant) -> Self {
        guard entries.indices.contains(local), rows.count == entries.count else { return .init(level: .unsafe) }
        if entries.count == 1 { return .init(level: .solo) }
        var result = Self(level: .verified)
        let masks = rows.map { row -> UInt16? in
            if let expiry = row.expires {
                guard expiry > now else { return nil }
                result.expires = min(result.expires ?? expiry, expiry)
            }
            return row.mask
        }
        func bit(_ a: Int, _ b: Int) -> Bool? { masks[a].map { $0 & (1 << b) != 0 } }
        for i in entries.indices {
            for j in (i + 1)..<entries.count {
                let (a, b) = j == local ? (j, i) : (i, j)
                let left = bit(a, b), right = bit(b, a)
                let status: Pair.Status
                if left == false || right == false {
                    result.level = .limited
                    status = a != local ? .incomplete : (left == false ? .checkDevice : .waiting)
                } else if left == true && right == true {
                    status = .complete
                } else {
                    status = .pending
                    if result.level == .verified { result.level = .pending }
                }
                let pair = Pair(first: entries[a], second: entries[b], status: status)
                if a == local { result.mine.append(pair) } else { result.others.append(pair) }
            }
        }
        if rows.contains(where: \.conflict) { result.level = .unsafe }
        return result
    }
}

struct RoomSecurityTracker {
    private var baseline: UInt64?
    private var stable: RoomSecurity.Level?
    private var evidence: (scope: ReportScope, rows: [TrustRow])?
    private var snapshot = RoomSecurity()
    var expires: ContinuousClock.Instant? { snapshot.expires }

    mutating func retire() {
        evidence = nil
        snapshot = .init(level: baseline == nil ? .connecting : .pending)
    }

    // A foreground redraw can precede the expiry task. Recheck each row
    // independently, without changing the baseline or emitting another cue.
    func view(at now: ContinuousClock.Instant) -> RoomSecurity {
        guard let expiry = snapshot.expires, expiry <= now, let (scope, rows) = evidence else { return snapshot }
        var current = RoomSecurity.project(entries: scope.entries, local: scope.local, rows: rows, now: now)
        current.rosterChanged = current.level == .pending && baseline != scope.revision
        return current
    }

    mutating func update(scope: ReportScope, rows: [TrustRow], at now: ContinuousClock.Instant) -> RoomSecurity.Level? {
        evidence = (scope, rows)
        snapshot = .project(entries: scope.entries, local: scope.local, rows: rows, now: now)
        let level = snapshot.level
        if baseline == nil || [.solo, .verified, .limited].contains(level) { baseline = scope.revision }
        snapshot.rosterChanged = level == .pending && baseline != scope.revision
        if level == .solo { stable = nil }
        guard level == .verified || level == .limited else { return nil }
        defer { stable = level }
        return stable == nil || stable == level ? nil : level
    }
}
