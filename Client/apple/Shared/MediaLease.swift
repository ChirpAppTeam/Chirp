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
    final class CaptureWindow: Sendable {
        let round: Data
        // The pinned Apple ADM timestamps input in mach_absolute_time.
        // Lease expiry itself always uses ContinuousClock, including sleep.
        let openedMS = DispatchTime.now().uptimeNanoseconds / 1_000_000
        init(round: Data) { self.round = round }
    }
    private struct State {
        var keyDeadline: ContinuousClock.Instant?
        var deadline: ContinuousClock.Instant?
        var round: Data?
        var microphone = false
        var window: CaptureWindow?

        mutating func updateWindow() {
            if microphone, deadline != nil, let round {
                if window == nil { window = CaptureWindow(round: round) }
            } else { window = nil }
        }

        mutating func allowed(at now: ContinuousClock.Instant) -> Bool {
            guard let hard = keyDeadline, hard > now, deadline.map({ $0 > now }) ?? true else {
                self = State()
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
        state.withLock { $0 = round.count == 32 ? State(keyDeadline: keyDeadline, round: round) : State() }
    }

    @discardableResult
    func authorize(until deadline: ContinuousClock.Instant?, now: ContinuousClock.Instant = .now) -> Bool {
        state.withLock { value in
            guard let deadline, let hard = value.keyDeadline, hard > now,
                  value.deadline.map({ $0 > now }) ?? true, deadline > now else {
                value = State()
                return false
            }
            value.deadline = min(deadline, hard)
            value.updateWindow()
            return true
        }
    }

    func microphone(_ enabled: Bool) {
        state.withLock { $0.microphone = enabled; $0.updateWindow() }
    }
    func revoke() { state.withLock { $0 = State() } }

    func captureWindow(now: ContinuousClock.Instant = .now) -> CaptureWindow? {
        state.withLock { $0.allowed(at: now) ? $0.window : nil }
    }
    func captureRound(at uptimeMS: UInt64) -> Data? {
        guard let window = captureWindow(), uptimeMS > window.openedMS,
              uptimeMS <= DispatchTime.now().uptimeNanoseconds / 1_000_000 else { return nil }
        return window.round
    }
    func permitsCapture(now: ContinuousClock.Instant = .now) -> Bool { captureWindow(now: now) != nil }
    func permitsReceiving(now: ContinuousClock.Instant = .now) -> Bool { state.withLock { $0.allowed(at: now) } }
}
