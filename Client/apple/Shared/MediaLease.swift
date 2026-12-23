import Foundation
import Synchronization

// Transit and sleep consume the lease. A delayed reply cannot restart it.
func mediaDeadline(requestStartedAt start: ContinuousClock.Instant, milliseconds: UInt64,
                   now: ContinuousClock.Instant = .now) throws -> ContinuousClock.Instant {
    guard start <= now, (1...MediaPermit.maximumMS).contains(milliseconds) else { throw ClientFailure(.invalidMediaLease) }
    let deadline = start + .milliseconds(milliseconds)
    guard deadline > now else { throw ClientFailure(.groupLeaseExpired) }
    return deadline
}

/// Read on WebRTC's capture thread for every PCM frame, independently of the UI.
/// Once a lease expires this key context cannot be renewed; install fresh keys.
final class MediaContentGate: Sendable {
    typealias Instant = ContinuousClock.Instant

    /// Every packet has a fresh source boundary. Only a continuously permitted
    /// microphone with the same audience can retain filter and codec history.
    final class CaptureWindow: Sendable {
        final class History: Sendable {}
        let history: History
        let round: Data
        // The pinned Apple ADM timestamps input in mach_absolute_time.
        // Lease expiry itself always uses ContinuousClock, including sleep.
        let openedMS = DispatchTime.now().uptimeNanoseconds / 1_000_000
        let historyAfterMS: UInt64
        init(round: Data, continuing previous: CaptureWindow? = nil) {
            self.round = round
            history = previous?.history ?? History()
            // Never borrow from two rounds ago, even on rapid switches.
            historyAfterMS = previous?.openedMS ?? openedMS
        }

        func accepts(sourceMS: UInt64, historyMS: UInt64, nowMS: UInt64) -> Bool {
            guard historyMS <= sourceMS, historyMS > historyAfterMS, sourceMS > openedMS, sourceMS <= nowMS
            else { return false }
            // A normal 10 or 20 ms packet references 40 ms of input. If the
            // source clock paused or the encoder stalled, require all-new input.
            return historyMS > openedMS || sourceMS - historyMS <= 80
        }
    }
    private struct Previous {
        let round: Data
        let peers: Set<Data>
        let boundBefore: Instant
        let expires: Instant
    }

    private struct State {
        var previous: Previous?
        var warning: Instant?
        var keyDeadline: ContinuousClock.Instant?
        var deadline: ContinuousClock.Instant?
        var round: Data?
        var microphone = false
        var window: CaptureWindow?

        mutating func updateWindow(now: Instant = .now) {
            if let warning {
                if warning > now { window = nil; return }
                self.warning = nil
            }
            if microphone, deadline != nil, let round {
                if window == nil { window = CaptureWindow(round: round) }
            } else { window = nil }
        }

        // The local warning belongs to this call, not to one key lease.
        // A timer tick before the new key is installed must not unmute it.
        mutating func revoke(at now: Instant = .now) {
            self = State(warning: warning.flatMap { $0 > now ? $0 : nil })
        }

        mutating func allowed(at now: ContinuousClock.Instant) -> Bool {
            guard let hard = keyDeadline, hard > now, deadline.map({ $0 > now }) ?? true else {
                revoke(at: now)
                return false
            }
            return deadline != nil
        }
    }
    private let state = Mutex(State())
    private let timer: DispatchSourceTimer

    init() {
        timer = DispatchSource.makeTimerSource(queue: DispatchQueue(label: "cn.youzifeile.chirp.media-expiry", qos: .userInteractive))
        timer.schedule(deadline: .now(), repeating: .milliseconds(20))
        timer.setEventHandler { [weak self] in _ = self?.permitsCapture() }
        timer.resume()
    }
    deinit { timer.cancel() }

    func install(round: Data, keyDeadline: ContinuousClock.Instant) {
        state.withLock { value in
            value.revoke()
            guard round.count == 32 else { return }
            value.keyDeadline = keyDeadline
            value.round = round
        }
    }

    /// Install both directions atomically. A membership change, a permit gap
    /// or a suspended sender always closes capture and loses DSP continuity.
    func switchRound(to round: Data, from base: Data?, keyDeadline: Instant, grant: Instant?,
                     graceUntil: Instant, peers: Set<Data>, cutover: Instant, microphone: Bool,
                     now: Instant = .now) {
        state.withLock { value in
            guard round.count == 32, keyDeadline > now, cutover <= now else { value.revoke(at: now); return }
            var previous: Previous?
            let live = value.allowed(at: now)
            if live, let old = value.round, let end = value.deadline, old != round, graceUntil > now, !peers.isEmpty {
                previous = Previous(round: old, peers: peers, boundBefore: cutover, expires: min(graceUntil, end, keyDeadline))
            }
            let lease = grant.flatMap { $0 > now ? min($0, keyDeadline) : nil }
            let continuing = live && lease != nil && microphone && base != nil && base == value.round && round != base
            let prior = continuing ? value.window : nil
            value = State(previous: previous, warning: value.warning, keyDeadline: keyDeadline, deadline: lease,
                          round: round, microphone: microphone && lease != nil)
            if let prior { value.window = CaptureWindow(round: round, continuing: prior) }
            value.updateWindow(now: now)
        }
    }

    /// The capture thread enforces the 300 ms ceiling even if the main actor
    /// is busy. Audio captured inside the fence must never be re-labelled.
    func suppress(until end: Instant?, now: Instant = .now) {
        state.withLock { value in
            value.warning = end.map { min($0, now + .milliseconds(300)) }
            value.updateWindow(now: now)
        }
    }

    func allowsSource(_ round: Data, entry: Data, boundAt: Instant, expires: Instant, now: Instant = .now) -> Bool {
        state.withLock { value in
            guard expires > now else { return false }
            let live = value.allowed(at: now)
            if value.round == round { return live }
            guard let old = value.previous, old.round == round, old.peers.contains(entry) else { return false }
            return boundAt < old.boundBefore && old.expires > now
        }
    }

    @discardableResult
    func authorize(until deadline: ContinuousClock.Instant?, now: ContinuousClock.Instant = .now) -> Bool {
        state.withLock { value in
            guard let deadline, let hard = value.keyDeadline, hard > now,
                  value.deadline.map({ $0 > now }) ?? true, deadline > now else {
                value.revoke(at: now)
                return false
            }
            value.deadline = min(deadline, hard)
            value.updateWindow(now: now)
            return true
        }
    }

    func microphone(_ enabled: Bool) {
        state.withLock { $0.microphone = enabled; $0.updateWindow() }
    }
    func revoke() { state.withLock { $0.revoke() } }

    func captureWindow(now: ContinuousClock.Instant = .now) -> CaptureWindow? {
        state.withLock { value in
            guard value.allowed(at: now) else { return nil }
            if value.warning != nil { value.updateWindow(now: now) }
            return value.window
        }
    }
    func captureRound(at sourceMS: UInt64, historyFrom historyMS: UInt64) -> Data? {
        guard let window = captureWindow(), window.accepts(sourceMS: sourceMS, historyMS: historyMS,
                                                           nowMS: DispatchTime.now().uptimeNanoseconds / 1_000_000)
        else { return nil }
        return window.round
    }
    func permitsCapture(now: ContinuousClock.Instant = .now) -> Bool { captureWindow(now: now) != nil }
    func permitsReceiving(now: ContinuousClock.Instant = .now) -> Bool {
        state.withLock { value in value.allowed(at: now) || (value.previous?.expires ?? now) > now }
    }
}
