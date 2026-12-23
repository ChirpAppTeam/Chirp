import ChirpMLS
import Foundation
import Synchronization

/// A track token survives rotation and addition. Replacement invalidates the
/// previous callback even if the new publication has the same relay alias.
public final class VoiceSession: Sendable {
    public enum Result: Sendable {
        case audio(Data, valid: @Sendable () -> Bool), invalid, ignored, internalFailure
    }
    public final class Track: Sendable {
        fileprivate let transmit: Bool
        fileprivate init(_ transmit: Bool) { self.transmit = transmit }
    }
    private struct Path {
        weak var token: Track?
        var binding: NativeVoiceTrack?
        var last: UInt64?
    }
    // Leave room for RTP, transport protection and lower-layer headers.
    // This policy applies to Apple senders. It is not a path MTU measurement.
    private static let maxWireBytes = 1100
    private struct State {
        var retired = false
        var native: NativeVoice?
        var entries = [String: Data]()
        var paths = [String: Path]()
        var mic = false
        var listen = false
        var generation: UInt64 = 0
        var timing: (frames: UInt64, totalNS: UInt64, maxNS: UInt64, oversize: UInt64) = (0, 0, 0, 0)

        mutating func retire() {
            native?.revoke()
            for path in paths.values { path.binding?.cancel() }
            self = State(retired: true)
        }
    }
    private let state = Mutex(State())
    private let authorized: @Sendable () -> Bool
    private let capture: @Sendable () -> Bool
    private let receive: @Sendable (NativeVoiceTrack.Source) -> Bool
    private let onFailure: @Sendable () -> Void

    public init(authorized: @escaping @Sendable () -> Bool, capture: @escaping @Sendable () -> Bool,
                receive: @escaping @Sendable (NativeVoiceTrack.Source) -> Bool = { _ in true },
                onFailure: @escaping @Sendable () -> Void = {}) {
        self.authorized = authorized
        self.capture = capture
        self.receive = receive
        self.onFailure = onFailure
    }
    public var isRetired: Bool { state.withLock { $0.retired } }

    /// Called only with the verified admission's mapping. No media callback
    /// resolves an identity from display names or creates native state.
    public func update(native: NativeVoice, entries: [String: Data]) throws {
        let installed = try state.withLock { s in
            guard !s.retired, s.native?.sharesSession(with: native) != false,
                  Set(entries.values).count == entries.count else { throw MLSError.rejected }
            if s.native == nil {
                guard native.restrict(microphone: s.mic, listening: s.listen) else {
                    s.retire()
                    return false
                }
                _ = native.takeSwitchDrops(enabled: s.generation != 0)
            }
            s.native = native
            for (alias, old) in s.paths {
                guard let token = old.token else {
                    old.binding?.cancel()
                    s.paths[alias] = nil
                    continue
                }
                guard s.entries[alias] != entries[alias] else { continue }
                old.binding?.cancel()
                s.paths[alias]?.last = nil
                s.paths[alias]?.binding = try entries[alias].map { try native.bind(entry: $0, transmit: token.transmit) }
            }
            s.entries = entries
            return true
        }
        guard installed else { onFailure(); throw MLSError.unavailable }
    }

    public func restrict(microphone: Bool, listening: Bool) {
        let failed = state.withLock { s in
            guard !s.retired, microphone != s.mic || listening != s.listen else { return false }
            s.mic = microphone
            s.listen = listening
            if !listening { for alias in s.paths.keys { s.paths[alias]?.last = nil } }
            guard s.native?.restrict(microphone: microphone, listening: listening) == false else { return false }
            s.retire()
            return true
        }
        if failed { onFailure() }
    }

    public func clear(retire: Bool = false) {
        let failed = state.withLock { s in
            if retire { s.retire(); return false }
            if s.native?.restrict(microphone: false, listening: false) == false {
                s.retire()
                return true
            }
            for alias in s.paths.keys {
                s.paths[alias]?.binding?.cancel()
                s.paths[alias]?.binding = nil
                s.paths[alias]?.last = nil
            }
            s.mic = false
            s.listen = false
            s.entries.removeAll()
            return false
        }
        if failed { onFailure() }
    }

    public func attach(_ alias: String, transmit: Bool) -> Track? {
        state.withLock { s in
            guard !s.retired, let native = s.native, let entry = s.entries[alias],
                  let binding = try? native.bind(entry: entry, transmit: transmit) else { return nil }
            s.paths[alias]?.binding?.cancel()
            let token = Track(transmit)
            s.paths[alias] = Path(token: token, binding: binding)
            return token
        }
    }

    public func permitsPlayout(for alias: String) -> Bool {
        authorized() && state.withLock { !$0.retired && $0.entries[alias] != nil && $0.paths[alias]?.binding?.permitted == true }
    }

    public func process(_ data: Data, from alias: String, track: Track,
                        capturedRound: Data? = nil, earliestCaptureMS: UInt64? = nil) -> Result {
        guard authorized(), !track.transmit || capture() else { return .ignored }
        let (binding, generation) = state.withLock { s -> (NativeVoiceTrack?, UInt64) in
            guard let path = s.paths[alias], path.token === track, track.transmit ? s.mic : s.listen else { return (nil, 0) }
            if track.transmit && data.count > Self.maxWireBytes - 30 {
                if s.generation != 0 { s.timing.oversize &+= 1 }
                return (nil, 0)
            }
            return (path.binding, s.generation)
        }
        guard let binding else { return .ignored }
        let start = generation == 0 ? nil : DispatchTime.now().uptimeNanoseconds
        // Sample attachment and controls after any local permit write and
        // before the final native receipt check. Never wait under state.
        let attached: @Sendable () -> Bool = { [weak self] in
            guard let self else { return false }
            let current = state.withLock { s in
                s.paths[alias]?.token === track && s.paths[alias]?.binding === binding && (track.transmit ? s.mic : s.listen)
            }
            return current && authorized() && (!track.transmit || capture())
        }
        switch binding.process(data, capturedRound: capturedRound, earliestCaptureMS: earliestCaptureMS,
                               attached: attached, receive: receive) {
        case .internalFailure:
            clear(retire: true)
            onFailure()
            return .internalFailure
        case .invalid: return .invalid
        case .ignored: return .ignored
        case let .frame(output, valid):
            guard valid() else { return .ignored }
            if !track.transmit {
                state.withLock { s in
                    guard s.listen, s.paths[alias]?.token === track, s.paths[alias]?.binding === binding else { return }
                    s.paths[alias]?.last = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
                    if let start, generation == s.generation {
                        let elapsed = DispatchTime.now().uptimeNanoseconds - start
                        s.timing.frames &+= 1
                        s.timing.totalNS &+= elapsed
                        s.timing.maxNS = max(elapsed, s.timing.maxNS)
                    }
                }
            }
            return .audio(output, valid: valid)
        }
    }

    public func chirpLastAuthenticatedVoiceNS(for identity: String) -> UInt64? {
        guard authorized() else { return nil }
        return state.withLock { s in
            guard s.listen, let path = s.paths[identity], path.token != nil, path.binding?.permitted == true else { return nil }
            return path.last
        }
    }
    public func takeVoiceStats(generation: UInt64) -> (frames: UInt64, totalNS: UInt64, maxNS: UInt64, oversize: UInt64, switchDrops: UInt64)? {
        state.withLock { s in
            defer { s.generation = generation; s.timing = (0, 0, 0, 0) }
            let drops = s.native?.takeSwitchDrops(enabled: generation != 0) ?? 0
            guard generation != 0, generation == s.generation,
                  s.timing.frames > 0 || s.timing.oversize > 0 || drops > 0 else { return nil }
            return (s.timing.frames, s.timing.totalNS, s.timing.maxNS, s.timing.oversize, drops)
        }
    }
}
