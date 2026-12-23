import Foundation
internal import ChirpVoiceReceiver
internal import LiveKitWebRTC

/// Local uptime stamps supplied by the sender transform, before the worker
/// queue. A packet with possible redundancy uses its full history for both.
public struct AudioCaptureTime: Sendable {
    public let historyMS: UInt64
    public let sourceMS: UInt64

    public init(historyMS: UInt64, sourceMS: UInt64) {
        self.historyMS = historyMS
        self.sourceMS = sourceMS
    }
}

public typealias SendAudioFrame = @Sendable (Data, AudioCaptureTime) -> ReceivedAudioFrame

/// An application-provided transform on encoded microphone frames.
/// The SDK holds a single transform for this connection, across track changes.
public protocol EncodedAudioTransform: AnyObject, Sendable {
    var isRetired: Bool { get }
    func retire()
    func permitsPlayout(for identity: String) -> Bool
    func attachReceiver(_ identity: String) -> (@Sendable (Data) -> ReceivedAudioFrame)?
    func attachSender(_ identity: String) -> SendAudioFrame?
}

public enum ReceivedAudioFrame: Sendable {
    case audio(Data, valid: @Sendable () -> Bool), invalid, ignored
}

// Install once, before resolving a publication. Until a verified binding
// supplies a handler every packet is dropped, including on installation failure
// higher up the subscription path. Never hold the lock during decryption.
final class IncomingAudio: Sendable {
    typealias Handler = @Sendable (Data) -> ChirpAudioOutput?
    private let state = StateSync<(owner: AudioBinding?, handler: Handler?)>((nil, nil))

    init?(_ receiver: LKRTCRtpReceiver) {
        guard ChirpInstallVoiceReceiver(receiver, { [weak self] frame in
            self?.open(frame)
        }) else { return nil }
    }

    func open(_ frame: Data) -> ChirpAudioOutput? {
        state.read { $0.handler }?(frame)
    }

    @RTC func select(_ owner: AudioBinding) { state.mutate { $0 = (owner, nil) } }
    func belongs(to owner: AudioBinding) -> Bool { state.read { $0.owner === owner } }
    @RTC var isBound: Bool { state.read { $0.handler != nil } }
    @RTC func bind(_ process: @escaping Handler) { state.mutate { $0.handler = process } }
}

// One track owns one native endpoint. A replacement track gets a new binding,
// while the native room session retains progress.
// Weak callback references let an old native receiver outlive its publication
// without keeping the old track or its playout permission alive.
final class AudioBinding: Sendable {
    let endpoint: ObjectIdentifier
    let identity: String
    let transform: any EncodedAudioTransform
    let send: SendAudioFrame?
    fileprivate let currentPublication: @Sendable () -> TrackPublication?

    init(_ endpoint: ObjectIdentifier, _ identity: String, _ transform: any EncodedAudioTransform, _ publication: TrackPublication,
         send: SendAudioFrame? = nil) {
        self.send = send
        self.endpoint = endpoint
        self.identity = identity
        self.transform = transform
        currentPublication = { [weak publication] in publication }
    }

    func matches(_ track: Track, _ publication: TrackPublication) -> Bool {
        guard currentPublication() === publication, publication.track === track,
              track._state.read({ $0.audioBinding === self && !$0.bindingEnded }), !transform.isRetired else { return false }
        if let remote = publication as? RemoteTrackPublication {
            return remote.isSubscribed && remote.isSubscriptionAllowed && remote._state.isSubscribePreferred == true &&
                remote.encryptionType == .gcm && remote.source == .microphone && remote.participant?.identity?.stringValue == identity &&
                track._state.rtpReceiver?.incomingAudio?.belongs(to: self) == true
        }
        return true
    }

    // A subscription can arrive between roster removal and activation. Keep
    // the receiver closed and retry on the normal playout refresh. Only the
    // current publication can attach and a successful attach is reused.
    @RTC func permitsEnable(_ track: Track) -> Bool {
        guard let publication = currentPublication(), matches(track, publication) else { return false }
        guard track is RemoteTrack else { return true }
        guard let incoming = track._state.rtpReceiver?.incomingAudio else { return false }
        if !incoming.isBound {
            let binding = self
            let last = StateSync<E2EEState?>(nil)
            guard let process = transform.attachReceiver(identity) else { return false }
            incoming.bind { @Sendable [weak track, weak publication] frame in
                guard let track, let publication, binding.matches(track, publication),
                      track.trackState == .started else { return nil }
                let state: E2EEState
                let plaintext: ChirpAudioOutput?
                switch process(frame) {
                case let .audio(data, valid):
                    state = .ok
                    plaintext = ChirpAudioOutput(data: data) { [weak track, weak publication] in
                        guard let track, let publication else { return false }
                        return track.trackState == .started && binding.matches(track, publication) && valid()
                    }
                case .invalid: state = .decryption_failed; plaintext = nil
                case .ignored: return nil
                }
                guard binding.matches(track, publication), track.trackState == .started else { return nil }
                let changed = last.mutate { previous in
                    defer { previous = state }
                    return previous != state
                }
                if changed, let room = publication.participant?._room {
                    room.delegates.notify { $0.room?(room, trackPublication: publication, didUpdateE2EEState: state) }
                }
                return plaintext
            }
        }
        return transform.permitsPlayout(for: identity)
    }
}

extension RemoteTrackPublication {
    /// A subscription can finish while a room is paused. Recheck the same
    /// binding after permission returns, without resetting frame state.
    @discardableResult
    public func refreshAudioPlayout() async throws -> Bool {
        // RTC is internal to LiveKit. Keep the actor hop inside this module so
        // optimized app builds don't need to link its private actor metadata.
        try await refreshAudioPlayoutOnRTC()
    }

    @RTC private func refreshAudioPlayoutOnRTC() async throws -> Bool {
        guard let track = track as? RemoteAudioTrack, track.trackState == .started,
              let binding = track._state.audioBinding else { return false }
        if try await track.enable() { return true }
        return track.mediaTrack.raw.isEnabled && binding.permitsEnable(track)
    }
}

extension LocalAudioTrack {
    @RTC
    func installVoiceSender(_ sender: RTCSender) -> Bool {
        guard sender.raw.track == nil, _state.protectedSender == nil else { return false }
        let endpoint = ObjectIdentifier(sender.raw)
        guard ChirpInstallVoiceSender(sender.raw, { @Sendable [weak self] frame, historyMS, sourceMS in
            let captured = AudioCaptureTime(historyMS: historyMS, sourceMS: sourceMS)
            guard let self, let binding = _state.audioBinding, binding.endpoint == endpoint,
                  let publication = binding.currentPublication() as? LocalTrackPublication,
                  binding.matches(self, publication), !publication.isMuted,
                  let process = binding.send, case let .audio(sealed, valid) = process(frame, captured) else { return nil }
            return ChirpAudioOutput(data: sealed) { [weak self, weak publication] in
                guard let self, let publication else { return false }
                return !publication.isMuted && binding.matches(self, publication) && valid()
            }
        }) else { return false }
        _state.mutate { $0.protectedSender = sender }
        return true
    }
}

extension E2EEManager {
    /// Called while muted on first publish and checked again before local unmute.
    public func chirpPrepareLocalTrack(_ publication: LocalTrackPublication, identity: Participant.Identity) async -> Bool {
        guard let voice = options?.encodedAudio else { return false }
        return await RTC.run {
            guard !voice.isRetired, publication.encryptionType == .gcm, publication.source == .microphone,
                  let track = publication.track as? LocalAudioTrack,
                  let sender = track._state.rtpSender else { return false }
            let id = ObjectIdentifier(sender.raw)
            if let binding = track._state.audioBinding {
                return binding.endpoint == id && binding.identity == identity.stringValue &&
                    binding.transform === voice && binding.matches(track, publication)
            }
            guard publication.isMuted, track._state.protectedSender?.raw === sender.raw,
                  let process = voice.attachSender(identity.stringValue) else { return false }
            let binding = AudioBinding(id, identity.stringValue, voice, publication, send: process)
            track._state.mutate { $0.audioBinding = binding }
            return binding.matches(track, publication)
        }
    }

    func prepareIncomingAudio(_ publication: RemoteTrackPublication, identity: Participant.Identity) async -> Bool {
        guard let voice = options?.encodedAudio else { return false }
        return await RTC.run {
            guard !voice.isRetired, publication.encryptionType == .gcm, publication.source == .microphone,
                  let track = publication.track as? RemoteAudioTrack, let receiver = track._state.rtpReceiver,
                  let incoming = receiver.incomingAudio, track._state.audioBinding == nil else { return false }
            let binding = AudioBinding(ObjectIdentifier(receiver.raw), identity.stringValue, voice, publication)
            incoming.select(binding)
            track._state.mutate { $0.audioBinding = binding }
            return binding.matches(track, publication)
        }
    }
}
