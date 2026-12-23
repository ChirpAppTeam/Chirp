import Foundation
import LiveKit
import VoiceCore

public final class VoiceAdapter: EncodedAudioTransform {
    public let session: VoiceSession
    private let captureRound: @Sendable (AudioCaptureTime) -> Data?
    public init(authorized: @escaping @Sendable () -> Bool, captureRound: @escaping @Sendable (AudioCaptureTime) -> Data? = { _ in nil },
                receive: @escaping @Sendable (Data, Data, ContinuousClock.Instant, ContinuousClock.Instant) -> Bool = { _, _, _, _ in true },
                onFailure: @escaping @Sendable () -> Void = {}) {
        self.captureRound = captureRound
        session = VoiceSession(authorized: authorized, capture: {
            let now = DispatchTime.now().uptimeNanoseconds / 1_000_000
            return captureRound(.init(historyMS: now, sourceMS: now)) != nil
        }, receive: { receive($0.round, $0.entry, $0.boundAt, $0.expires) }, onFailure: onFailure)
    }

    public var isRetired: Bool { session.isRetired }
    public func retire() { session.clear(retire: true) }
    public func permitsPlayout(for identity: String) -> Bool { session.permitsPlayout(for: identity) }
    public func attachReceiver(_ identity: String) -> (@Sendable (Data) -> ReceivedAudioFrame)? {
        guard let track = session.attach(identity, transmit: false) else { return nil }
        return { [session] frame in
            Self.output(session.process(frame, from: identity, track: track))
        }
    }

    public func attachSender(_ identity: String) -> SendAudioFrame? {
        guard let track = session.attach(identity, transmit: true) else { return nil }
        return { [session, captureRound] frame, captured in
            guard let round = captureRound(captured) else { return .ignored }
            let result = session.process(frame, from: identity, track: track, capturedRound: round, earliestCaptureMS: captured.historyMS)
            guard case let .audio(wire, valid) = result else { return Self.output(result) }
            return .audio(wire) { valid() && captureRound(captured) == round }
        }
    }

    private static func output(_ result: VoiceSession.Result) -> ReceivedAudioFrame {
        switch result {
        case let .audio(data, valid): .audio(data, valid: valid)
        case .internalFailure, .invalid: .invalid
        case .ignored: .ignored
        }
    }
}
