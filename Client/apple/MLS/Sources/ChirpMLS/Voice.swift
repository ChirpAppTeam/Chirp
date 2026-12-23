import ChirpMLSNative
import Foundation
import Synchronization

/// ARC retains exactly one native reference through every outstanding call.
public final class NativeVoice: @unchecked Sendable {
    private let raw: OpaquePointer
    private let failed = Atomic(false)

    // Rust deliberately rejects a frame when its nonblocking reader loses
    // to a permit writer. Give an in-flight local edit a bounded head start
    // *before* entering the ABI. Nothing here grants or extends a lease.
    private let permitEdit = DispatchGroup()
    private let incomingSwitch = DispatchGroup()

    func withPermitUpdate<T>(_ update: () throws -> T) rethrows -> T {
        permitEdit.enter()
        defer { permitEdit.leave() }
        return try update()
    }

    public func switchingRosterKeys(_ install: () throws -> Void) rethrows {
        incomingSwitch.enter()
        defer { incomingSwitch.leave() }
        try install()
    }

    fileprivate func beforePacket(transmit: Bool) {
        if !transmit {
            // Only encrypted inbound data can meet the local handover.
            // Never park microphone data waiting for a new key.
            _ = incomingSwitch.wait(timeout: .now() + .milliseconds(5))
        }
        beforeCheck()
    }

    fileprivate func beforeCheck() {
        _ = permitEdit.wait(timeout: .now() + .microseconds(750))
    }
    private let onInternalFailure: @MainActor @Sendable () -> Void
    init(_ pointer: OpaquePointer, onInternalFailure: @escaping @MainActor @Sendable () -> Void) {
        raw = pointer
        self.onInternalFailure = onInternalFailure
    }
    deinit { chirp_voice_release(raw) }
    public func sharesSession(with other: NativeVoice) -> Bool { raw == other.raw }
    public func revoke() { chirp_voice_revoke(raw) }
    /// Drain rejected receives during staging and opt in for the next interval.
    /// Frames carry no round ID, so this includes other drops alongside early arrivals.
    public func takeSwitchDrops(enabled: Bool) -> UInt64 {
        chirp_voice_take_switch_drops(raw, enabled ? 1 : 0)
    }
    public var hasFailed: Bool { failed.load(ordering: .acquiring) }
    func internalFailure() {
        // Stop all directions before returning to WebRTC. Only room/UI
        // teardown hops to the main actor, once per admission.
        revoke()
        guard !failed.exchange(true, ordering: .acquiringAndReleasing) else { return }
        Task { @MainActor [onInternalFailure] in onInternalFailure() }
    }
    @discardableResult public func restrict(microphone: Bool, listening: Bool) -> Bool {
        let status = chirp_voice_intent(raw, microphone ? 1 : 0, listening ? 1 : 0)
        if status == CHIRP_FRAME_INTERNAL.rawValue { internalFailure() }
        else if status != 0 { revoke() }
        return status == 0
    }
    public func bind(entry: Data, transmit: Bool) throws -> NativeVoiceTrack {
        guard entry.count == 32, let pointer = entry.withUnsafeBytes({
            chirp_voice_bind(raw, $0.bindMemory(to: UInt8.self).baseAddress, transmit ? 1 : 0)
        }) else { throw MLSError.rejected }
        return NativeVoiceTrack(pointer, transmit, session: self, entry: entry)
    }
}

public final class NativeVoiceTrack: @unchecked Sendable {
    private let raw: OpaquePointer
    private let boundAt = ContinuousClock.now
    private let entry: Data
    private let boundAtMS = DispatchTime.now().uptimeNanoseconds / 1_000_000
    private let transmit: Bool
    private let session: NativeVoice
    fileprivate init(_ pointer: OpaquePointer, _ transmit: Bool, session: NativeVoice, entry: Data) {
        self.entry = entry
        raw = pointer
        self.transmit = transmit
        self.session = session
    }
    deinit { cancel(); chirp_voice_binding_release(raw) }
    public var permitted: Bool { chirp_voice_permitted(raw) == 1 }
    public func cancel() { chirp_voice_unbind(raw) }

    public enum Output: Sendable {
        case frame(Data, valid: @Sendable () -> Bool), invalid, ignored, internalFailure
    }
    func failure(_ status: Int32) -> Output {
        if status == CHIRP_FRAME_INTERNAL.rawValue { session.internalFailure() }
        if session.hasFailed { return .internalFailure }
        return status == CHIRP_FRAME_AUTH.rawValue ? .invalid : .ignored
    }
    /// Resolve each receive receipt in Rust. The wire carries no round ID,
    /// and neither the participant alias nor the displayed round proves one.
    public struct Source: Sendable {
        public let round: Data
        public let entry: Data
        public let boundAt: ContinuousClock.Instant
        public let expires: ContinuousClock.Instant
    }

    private func validReceive(_ receipt: ChirpFrameReceipt, allow: @Sendable (Source) -> Bool) -> Bool {
        var round = Data(count: 32), remaining: UInt64 = 0
        let start = ContinuousClock.now
        let result = round.withUnsafeMutableBytes {
            chirp_voice_valid_source(raw, receipt, $0.bindMemory(to: UInt8.self).baseAddress, &remaining)
        }
        if result == CHIRP_FRAME_INTERNAL.rawValue { session.internalFailure() }
        guard result == CHIRP_FRAME_OK.rawValue, (1...3000).contains(remaining) else { return false }
        let end = start + .milliseconds(remaining)
        return allow(Source(round: round, entry: entry, boundAt: boundAt, expires: end)) && end > .now
    }

    public func process(_ input: Data, capturedRound: Data? = nil, earliestCaptureMS: UInt64? = nil,
                        attached: @escaping @Sendable () -> Bool = { true },
                        receive: @escaping @Sendable (Source) -> Bool = { _ in true }) -> Output {
        guard transmit ? capturedRound?.count == 32 : capturedRound == nil else { return .ignored }
        if let earliestCaptureMS {
            guard transmit, earliestCaptureMS > boundAtMS,
                  earliestCaptureMS <= DispatchTime.now().uptimeNanoseconds / 1_000_000 else { return .ignored }
        }
        let plain = transmit ? input.count : input.count - 30
        guard (1...4096).contains(plain) else { return .invalid }
        let capacity = transmit ? plain + 30 : plain
        var data = Data(count: capacity), written = 0, receipt = ChirpFrameReceipt()
        func transform(_ round: UnsafePointer<UInt8>?) -> Int32 {
            input.withUnsafeBytes { source in
                data.withUnsafeMutableBytes { dest in
                    chirp_voice_frame(raw, round, source.bindMemory(to: UInt8.self).baseAddress, source.count,
                                      dest.bindMemory(to: UInt8.self).baseAddress, dest.count, &written, &receipt)
                }
            }
        }
        session.beforePacket(transmit: transmit)
        let status = capturedRound.map { round in
            round.withUnsafeBytes { transform($0.bindMemory(to: UInt8.self).baseAddress) }
        } ?? transform(nil)
        guard status == 0 else { return failure(status) }
        guard written == capacity else { return .invalid }
        let generation = receipt.generation, until = receipt.until
        return .frame(data, valid: { [self] in
            session.beforeCheck()
            guard attached() else { return false }
            let token = ChirpFrameReceipt(generation: generation, until: until)
            return transmit ? chirp_voice_valid(raw, token) == 1 : validReceive(token, allow: receive)
        })
    }
}
