import Foundation

struct CallMediaParticipant: Sendable, Equatable {
    let identity: String
    let microphoneEnabled: Bool
    let speaking: Bool
}

enum CallMediaEvent: Sendable {
    case connected, audioReady, reconnecting, reconnected, disconnected, microphonePermissionRevoked
    case participants([CallMediaParticipant])
    case audioStatus(AudioPreset, confirmed: Bool)
    case audioSystem(CallAudioSystemEvent)
    case trackDiagnostics(CallReceptionSample, subscriptionFailed: Bool = false)
    case failed(ClientFailure)
}

@MainActor protocol MicrophoneMedia: AnyObject {
    func revokeMicrophone()
    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws
}

// Revocation must take effect before a pending permission prompt or SDK
// publication returns. Serialize the track changes so a late unmute cannot
// race the final mute, even if the SDK ignores task cancellation.
@MainActor final class MicrophoneChanges {
    private var generation = UUID()
    private var pending: Task<Void, Never>?

    func cancel() {
        generation = UUID()
        pending?.cancel()
    }

    func apply(_ action: MicrophoneAction, to media: any MicrophoneMedia,
               authorize: @escaping @MainActor () async throws -> Void,
               permitted: @escaping @MainActor () -> Bool,
               finish: @escaping @MainActor (ClientFailure?) -> Void) {
        cancel()
        if action == .mute { media.revokeMicrophone() }
        let token = generation, previous = pending
        pending = Task { [self] in
            await previous?.value
            guard generation == token else { return }
            let failure: ClientFailure?
            do {
                if action == .unmute { try await authorize() }
                guard generation == token else { return }
                try await media.setMicrophone(enabled: action == .unmute) { [weak self] in
                    self?.generation == token && permitted()
                }
                failure = nil
            } catch { failure = .capture(error, fallback: .microphoneUpdateFailed) }
            guard generation == token else { return }
            pending = nil
            finish(failure)
        }
    }
}

@MainActor protocol CallMedia: MicrophoneMedia {
    var isConnected: Bool { get }
    var isAudioReady: Bool { get }
    var isMicrophoneEnabled: Bool { get }
    func connect(api: APIClient, admission: RoomAdmission) async throws
    func update(_ group: GroupSession) throws
    func suppressMicrophone(until deadline: ContinuousClock.Instant?)
    func invalidate()
    func stop() async
    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws
    func setVoiceActivation(_ control: VoiceActivationControl)
    func suspendAudio()
    func resumeAudio() async throws
    #if os(macOS)
    func setOutputDeviceID(_ id: String?) throws
    #endif
    func retryAudio(for entries: Set<String>)
    func setPlayback(_ playback: CallPlayback)
}
