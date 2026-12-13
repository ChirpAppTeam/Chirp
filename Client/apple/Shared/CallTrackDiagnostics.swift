import Foundation
import Observation

enum CallNetworkQuality: Sendable {
    case unknown, excellent, good, poor, lost

    var title: LocalizedMessage {
        switch self {
        case .unknown: "暂无观测"
        case .excellent: "很好"
        case .good: "良好"
        case .poor: "较差"
        case .lost: "连接丢失"
        }
    }
}

struct CallTrackDiagnostic: Sendable, Identifiable, Equatable {
    let id: String
    let entryID: String
    var muted: Bool
    var subscribed: Bool
    var playable: Bool
    var quality: CallNetworkQuality
    var jitterMS: Double?
    var packetsReceived: UInt64?
    var packetsLost: Int64?
    var lastAuthenticatedNS: UInt64?

    static func milliseconds(_ seconds: Double?) -> Double? {
        guard let seconds, seconds >= 0 else { return nil }
        let result = seconds * 1_000
        return result.isFinite ? result : nil
    }

    func voiceAge(nowNS: UInt64) -> Duration? {
        guard let lastAuthenticatedNS, lastAuthenticatedNS <= nowNS else { return nil }
        return .seconds((nowNS - lastAuthenticatedNS) / 1_000_000_000)
    }
}

// One monitor tick. Membership, the round and the receive permit must still
// match at display time, even if a sheet stays open during a switch.
struct CallReceptionSample: Sendable, Equatable {
    let round: String?
    let tracks: [CallTrackDiagnostic]
    var sampledAt = ContinuousClock.now

    var expiresAt: ContinuousClock.Instant { sampledAt + .seconds(3) }

    func isCurrent(at now: ContinuousClock.Instant) -> Bool {
        sampledAt <= now && now < expiresAt
    }

    func tracks(for entryID: String, round current: String, at now: ContinuousClock.Instant) -> [CallTrackDiagnostic] {
        guard round == current, isCurrent(at: now) else { return [] }
        return tracks.filter { $0.entryID == entryID }.sorted { $0.id < $1.id }
    }
}

// Observe the one-second measurements only in the details panel. Member
// tiles depend on the much less frequent changes to the set of delayed peers.
@MainActor @Observable final class CallReception {
    private(set) var sample: CallReceptionSample?
    private(set) var delayed = Set<String>()
    @ObservationIgnored private var waitingSince = [String: ContinuousClock.Instant]()
    @ObservationIgnored private var expiry: Task<Void, Never>?

    func reset() {
        guard sample != nil else { return }
        sample = nil
        waitingSince.removeAll()
        updateDelayed([])
    }

    func record(_ next: CallReceptionSample) {
        guard next != sample else { return }
        if let sample, sample.round == next.round {
            guard next.sampledAt >= sample.sampledAt else { return }
            if !sample.isCurrent(at: next.sampledAt) { waitingSince.removeAll() }
        } else { waitingSince.removeAll() }
        sample = next
        var pending = [String: ContinuousClock.Instant]()
        for track in next.tracks where !track.muted && (!track.subscribed || !track.playable) {
            pending[track.entryID] = waitingSince[track.entryID] ?? next.sampledAt
        }
        waitingSince = pending
        let affected = Set(pending.compactMap { id, start in
            next.sampledAt >= start + .seconds(3) ? id : nil
        })
        updateDelayed(affected)
    }

    func retrying(_ entries: Set<String>) {
        for id in entries { waitingSince[id] = nil }
        updateDelayed(delayed.subtracting(entries))
    }

    private func updateDelayed(_ affected: Set<String>) {
        guard affected != delayed else { return }
        delayed = affected
        guard !affected.isEmpty else {
            expiry?.cancel()
            expiry = nil
            return
        }
        // If the media monitor goes quiet, expire the warning along with
        // the sample. Healthy calls never schedule this task.
        guard expiry == nil else { return }
        expiry = Task { [weak self] in
            while let deadline = self?.sample?.expiresAt {
                do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
                guard !Task.isCancelled else { return }
                if self?.sample?.expiresAt == deadline {
                    self?.reset()
                    return
                }
            }
        }
    }
}
