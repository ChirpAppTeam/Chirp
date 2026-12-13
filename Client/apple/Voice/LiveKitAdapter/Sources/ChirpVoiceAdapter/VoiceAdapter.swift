import Foundation
import LiveKit
import VoiceCore

public final class VoiceAdapter: EncodedAudioTransform {
    public let session: VoiceSession
    private let captureRound: @Sendable (UInt64) -> Data?
    public init(authorized: @escaping @Sendable () -> Bool, captureRound: @escaping @Sendable (UInt64) -> Data? = { _ in nil },
                onFailure: @escaping @Sendable () -> Void = {}) {
        self.captureRound = captureRound
        session = VoiceSession(authorized: authorized, capture: {
            captureRound(DispatchTime.now().uptimeNanoseconds / 1_000_000) != nil
        }, onFailure: onFailure)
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

    public func attachSender(_ identity: String) -> (@Sendable (Data, UInt64) -> ReceivedAudioFrame)? {
        guard let track = session.attach(identity, transmit: true) else { return nil }
        return { [session, captureRound] frame, capturedMS in
            guard let round = captureRound(capturedMS) else { return .ignored }
            let result = session.process(frame, from: identity, track: track, capturedRound: round, earliestCaptureMS: capturedMS)
            guard case let .audio(wire, valid) = result else { return Self.output(result) }
            return .audio(wire) { captureRound(capturedMS) == round && valid() }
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
