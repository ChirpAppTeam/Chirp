import AVFoundation
import Foundation
import LiveKit
import ChirpVoiceAdapter
import ChirpMLS
import Synchronization

/// One decoded microphone track. Keep only the time of audible PCM, on the
/// same clock as VoiceSession. Silence and packet loss must both clear the UI.
final class RemoteVoiceActivity: NSObject, AudioRenderer, @unchecked Sendable {
    private let started = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
    private let audible = Atomic<UInt64>(0)

    func render(pcmBuffer: AVAudioPCMBuffer) {
        let frames = Int(pcmBuffer.frameLength), stride = pcmBuffer.stride
        guard frames > 0 else { return }
        for channel in 0..<Int(pcmBuffer.format.channelCount) {
            var energy: Float = 0
            if let samples = pcmBuffer.floatChannelData?[channel] {
                for i in 0..<frames { let x = samples[i * stride]; energy += x * x }
            } else if let samples = pcmBuffer.int16ChannelData?[channel] {
                for i in 0..<frames { let x = Float(samples[i * stride]) / 32_768; energy += x * x }
            }
            // About -45 dBFS, matching the default microphone activity threshold.
            if energy > Float(frames) * 0.00003162 {
                audible.store(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW), ordering: .relaxed)
                return
            }
        }
    }

    func isActive(authenticated: UInt64?, now: UInt64 = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) -> Bool {
        guard let authenticated, authenticated >= started else { return false }
        let signal = audible.load(ordering: .relaxed)
        return signal >= started && signal <= now && authenticated <= now && now - min(authenticated, signal) < 350_000_000
    }
}

/// One adapter owns one Room, its audio lifetime and its track bindings.
@MainActor
final class LiveKitCallMedia: NSObject, CallMedia, RoomDelegate {
    let room: Room
    var event: @MainActor (CallMediaEvent) -> Void
    // CaptureStamp must prove the source of the previous Opus blocks at
    // every boundary. Sparse DTX packets can move that proof hundreds of
    // milliseconds apart. Keep a continuous packet clock while unmuted.
    static let publishOptions = AudioPublishOptions(dtx: false, red: false)
    private var preset: AudioPreset
    private var closed = false
    private var activityTask: Task<Void, Never>?
    private final class RemoteMicrophone {
        let publication: RemoteTrackPublication
        var requested = false
        var retryRequested = false
        var track: RemoteAudioTrack?
        var meter: RemoteVoiceActivity?
        var gain: Double?
        var playable = false

        init(_ publication: RemoteTrackPublication) { self.publication = publication }

        func observe(_ next: RemoteAudioTrack?) {
            guard track !== next else { return }
            if let meter { track?.remove(audioRenderer: meter) }
            track = next
            meter = next.map { track in
                let meter = RemoteVoiceActivity()
                track.add(audioRenderer: meter)
                return meter
            }
            gain = nil
            playable = false
        }
    }
    private var microphones = [Track.Sid: RemoteMicrophone]()
    private var lastParticipants = [CallMediaParticipant]()
    private var mediaReady = false {
        didSet {
            guard oldValue != mediaReady else { return }
            activityTask?.cancel()
            lastParticipants.removeAll()
            guard mediaReady else {
                for path in microphones.values { path.retryRequested = false }
                return
            }
            activityTask = Task { [weak self] in
                while !Task.isCancelled, self != nil {
                    self?.publishParticipants()
                    do { try await Task.sleep(for: .milliseconds(120)) } catch { return }
                }
            }
        }
    }
    private var bindings = [String: Data]()
    private var receptionStartedNS: UInt64 = 0
    private var installedRound: String?
    private var signal: RoomSignal?
    private weak var api: APIClient?
    private var updatingTracks: Task<Void, Never>?
    private var tracksChanged = false
    private let contentGate = MediaContentGate()
    // LiveKit detaches its connection-scoped manager before awaiting teardown.
    // Keep access to the native session until the call has been invalidated.
    private let adapter: VoiceAdapter
    private var ownsTransform: Bool {
        room.e2eeManager?.options?.encodedAudio === adapter && !adapter.isRetired
    }

    func lastAuthenticatedVoiceNS(for identity: String) -> UInt64? {
        guard ownsTransform else { return nil }
        return adapter.session.chirpLastAuthenticatedVoiceNS(for: identity)
    }

    private var microphoneRequested = false
    private var monitor: Task<Void, Never>?
    private var stopping: Task<Void, Never>?
    private var playback: RoomAudioPlayback?
    private let makeOutputPlayer: (() throws -> any RoomAudioPlaying)?
    #if os(macOS)
    private var outputDeviceID: String?

    func setOutputDeviceID(_ id: String?) throws {
        outputDeviceID = id
        try playback?.setOutputDeviceID(id)
    }
    #endif
    private var captureProcessor: CaptureAudioProcessor?
    private var voiceActivation = VoiceActivationControl()
    private var changingAudio = false
    private var audioSuspended = false
    private var mix = CallPlayback()

    var isConnected: Bool { !closed && room.connectionState == .connected }
    var isMicrophoneEnabled: Bool { room.localParticipant.isMicrophoneEnabled() }
    var isAudioReady: Bool {
        guard mediaReady, playback?.player?.isPlaying == true, !audioSuspended else { return false }
        return !mix.listening || remotePublications.allSatisfy { _, publication in
            if publication.isMuted { return true }
            return isPlayable(publication)
        }
    }

    func setVoiceActivation(_ control: VoiceActivationControl) { voiceActivation = control }

    init(preset: AudioPreset, makeOutputPlayer: (() throws -> any RoomAudioPlaying)? = nil,
         event: @escaping @MainActor (CallMediaEvent) -> Void = { _ in }) {
        self.preset = preset; self.event = event
        self.makeOutputPlayer = makeOutputPlayer
        let gate = contentGate
        adapter = VoiceAdapter(authorized: { [weak gate] in gate?.permitsReceiving() == true },
                               captureRound: { [weak gate] in gate?.captureRound(at: $0.sourceMS, historyFrom: $0.historyMS) },
                               receive: { [weak gate] round, peer, bound, deadline in
                                   gate?.allowsSource(round, entry: peer, boundAt: bound, expires: deadline) == true
                               }, onFailure: { [weak gate] in gate?.revoke() })
        _ = adapter.session.takeVoiceStats(generation: ClientLog.shared.recordingGeneration)
        room = Room(roomOptions: RoomOptions(defaultAudioCaptureOptions: preset.captureOptions,
            defaultAudioPublishOptions: Self.publishOptions,
            encryptionOptions: EncryptionOptions(encodedAudio: adapter), reportRemoteTrackStatistics: true))
        super.init()
        room.add(delegate: self)
    }

    func connect(api: APIClient, admission: RoomAdmission) async throws {
        try check()
        configureCaptureProcessing(preset)
        if !audioSuspended {
            #if os(iOS)
            do { try await startPlaybackIfNeeded() }
            catch {
                emit(.audioSystem(Self.audioInterruption(for: error) ?? .interrupted))
                try check()
            }
            #else
            try await startPlaybackIfNeeded()
            #endif
        }
        do {
            try await connectSignal(api: api, admission: admission)
            try check()
            startMonitor()
        } catch {
            await room.disconnect()
            CaptureAudioProcessor.remove(captureProcessor); captureProcessor = nil
            self.playback?.stop(); self.playback = nil
            throw error
        }
    }

    func connectSignal(api: APIClient, admission: RoomAdmission) async throws {
        try check()
        self.api = api
        let roomID = admission.roomID, entry = admission.entryID
        try await room.connectChirp { [weak self] offer in
            guard let self else { throw CancellationError() }
            return try await self.openSignal(api: api, room: roomID, entry: entry, offer: offer)
        }
        try check()
        guard ownsTransform else { throw ClientFailure(.secureTransportMissing) }
    }

    private func openSignal(api: APIClient, room: String, entry: String, offer: Data?) throws -> ChirpSignal {
        try check()
        guard signal == nil, !adapter.isRetired else { throw ClientFailure(.secureTransportMissing) }
        let retire: @Sendable () -> Void = { [contentGate, adapter] in
            contentGate.revoke()
            adapter.retire()
        }
        let stream = try api.openSignal(room: room, entry: entry, offer: offer, onEnd: retire)
        signal = stream
        let id = stream.id
        return ChirpSignal(messages: stream.messages, send: { bytes in
            try await api.sendSignal(id, data: bytes)
        }, close: {
            retire()
            Task { @MainActor in api.closeSignal(id) }
        })
    }

    func invalidate() {
        guard !closed else { return }
        closed = true
        suspendSending()
        adapter.retire()
        if let signal { api?.closeSignal(signal.id) }
        signal = nil
        monitor?.cancel()
        updatingTracks?.cancel()
        mix = CallPlayback()
        playback?.suspend()
    }

    private func suspendSending() {
        contentGate.revoke()
        guard installedRound != nil else { return }
        adapter.session.clear()
        mediaReady = false
        installedRound = nil
        bindings.removeAll()
        scheduleTrackUpdate()
        captureProcessor?.resetGate()
    }

    func update(_ group: GroupSession) throws {
        guard !closed else { return }
        guard let round = group.active, ownsTransform else { suspendSending(); return }
        guard !audioSuspended else {
            adapter.session.restrict(microphone: false, listening: false)
            contentGate.revoke()
            mediaReady = false
            captureProcessor?.resetGate()
            return
        }
        if group.awaitingSwitch {
            // Rust has permanently disabled this sender. Keep the bindings
            // and only the still-authorized receive path until the decision.
            contentGate.microphone(false)
            let receive = group.graceUntil > .now
            adapter.session.restrict(microphone: false, listening: receive && mix.listening)
            if !receive { contentGate.revoke() }
            mediaReady = false
            return
        }
        let peers = group.activeMembers
        let local = peers.first { $0.entry == group.admission.entry }?.alias
        if let actual = room.localParticipant.identity?.stringValue, let local, actual != local {
            throw ClientFailure(.groupIdentityInvalid)
        }
        // Aliases are allocated only when an admitted participant opens its
        // signal stream. Never infer a binding from LiveKit display metadata.
        let current = Dictionary(uniqueKeysWithValues: peers.compactMap { peer in
            peer.alias.map { ($0, peer.entry) }
        })
        let bindingsChanged = installedRound == nil || current != bindings
        if bindingsChanged {
            guard let native = group.media else { throw ClientFailure(.secureTransportMissing) }
            try adapter.session.update(native: native, entries: current)
            bindings = current
            scheduleTrackUpdate()
        }
        let connected = isConnected && local != nil && room.localParticipant.identity?.stringValue == local
        let sending = connected && microphoneRequested && isMicrophoneEnabled
        let switched = installedRound != round
        if switched {
            guard let hard = group.hardDeadline else { throw ClientFailure(.groupLeaseExpired) }
            let continuous = connected && mediaReady && !bindingsChanged && group.continuousFrom == installedRound
                && installedRound != nil && group.permitted
            let base = try continuous ? installedRound.map { try Data(hex: $0, count: 32) } : nil
            contentGate.switchRound(to: try Data(hex: round, count: 32), from: base, keyDeadline: hard,
                                    grant: connected ? group.lease : nil, graceUntil: group.graceUntil,
                                    peers: group.gracePeers, cutover: group.cutover, microphone: sending)
            if !continuous {
                mediaReady = false
                captureProcessor?.resetGate()
            }
            installedRound = round
        }
        guard connected, group.permitted, let deadline = group.lease, let hard = group.hardDeadline else {
            adapter.session.restrict(microphone: false, listening: mix.listening && group.graceUntil > .now)
            if group.graceUntil <= .now || mediaReady { contentGate.revoke() }
            mediaReady = false
            return
        }
        let activate = !mediaReady
        if activate {
            receptionStartedNS = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
            if !switched && !contentGate.permitsReceiving() {
                contentGate.install(round: try Data(hex: round, count: 32), keyDeadline: hard)
            }
        }
        guard contentGate.authorize(until: deadline) else { throw ClientFailure(.groupLeaseExpired) }
        adapter.session.restrict(microphone: sending, listening: mix.listening)
        contentGate.microphone(sending)
        mediaReady = true
        if activate { scheduleTrackUpdate() }
        else if switched {
            // Read the current publications at cutover. A reused sample would
            // extend its age and could carry a removed track into a new round.
            publishTrackDiagnostics()
        }
    }

    func suppressMicrophone(until deadline: ContinuousClock.Instant?) {
        contentGate.suppress(until: deadline)
    }

    func stop() async {
        if let stopping { await stopping.value; return }
        invalidate()
        let task = Task { @MainActor [self] in
            await updatingTracks?.value
            microphones.removeAll()
            _ = try? await room.localParticipant.setMicrophone(enabled: false)
            await room.disconnect()
            CaptureAudioProcessor.remove(captureProcessor); captureProcessor = nil
            playback?.stop(); playback = nil
            room.remove(delegate: self)
        }
        stopping = task
        await task.value
    }

    func revokeMicrophone() {
        microphoneRequested = false
        contentGate.microphone(false)
        adapter.session.restrict(microphone: false, listening: !audioSuspended && mix.listening && contentGate.permitsReceiving())
        captureProcessor?.resetGate()
    }

    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws {
        try check()
        if !enabled {
            revokeMicrophone()
            _ = try await room.localParticipant.setMicrophone(enabled: false)
            publishParticipants()
            return
        }
        let canPrepare: @MainActor () -> Bool = {
            self.isConnected && self.ownsTransform && self.installedRound != nil && !self.audioSuspended && authorized()
        }
        guard canPrepare() else { throw CancellationError() }
        if microphoneRequested && room.localParticipant.isMicrophoneEnabled() { return }
        do {
            try await enableMicrophone(authorized: canPrepare)
        } catch {
            revokeMicrophone()
            guard !Task.isCancelled, canPrepare() else { throw CancellationError() }
            #if os(iOS)
            if let interruption = Self.audioInterruption(for: error) {
                emit(.audioSystem(interruption))
                throw CancellationError()
            }
            #endif
            throw error
        }
    }

    private func enableMicrophone(authorized: @MainActor () -> Bool) async throws {
        changingAudio = true
        defer { changingAudio = false }
        configureCaptureProcessing(preset)
        captureProcessor?.resetGate()
        let publication: LocalTrackPublication
        if let existing = room.localParticipant.trackPublications.values.first(where: { $0.source == .microphone }) as? LocalTrackPublication {
            publication = existing
        } else {
            let track = await LocalAudioTrack.createTrack(options: preset.captureOptions)
            try check()
            guard authorized() else { throw CancellationError() }
            try await track.mute()
            try check()
            guard authorized() else { throw CancellationError() }
            publication = try await room.localParticipant.publish(audioTrack: track)
        }
        do {
            try check()
            guard ownsTransform, publication.encryptionType == .gcm, let manager = room.e2eeManager,
                  let identity = room.localParticipant.identity,
                  await manager.chirpPrepareLocalTrack(publication, identity: identity),
                  let track = publication.track as? LocalAudioTrack else {
                throw ClientFailure(.microphoneEncryptorNotReady)
            }
            try await AudioPresetRuntime.apply(preset, to: track)
            try check()
            guard authorized() else { throw CancellationError() }
            guard !Self.microphoneAccessRevoked else { throw ClientFailure(.microphonePermissionRequired) }
            try await publication.unmute()
            try check()
            guard authorized() else { throw CancellationError() }
            try await AudioPresetRuntime.waitUntilApplied(preset, whileActive: authorized)
            try check()
            guard authorized() else { throw CancellationError() }
            guard !Self.microphoneAccessRevoked else { throw ClientFailure(.microphonePermissionRequired) }
            try authorizePreparedMicrophone(publication)
            emit(.audioStatus(preset, confirmed: true))
            publishParticipants()
        } catch {
            try? await publication.mute()
            throw error
        }
    }

    // Also used by the isolated synthetic audio host after the same muted
    // publish, native transform installation and explicit unmute.
    func authorizePreparedMicrophone(_ publication: LocalTrackPublication) throws {
        guard !closed, installedRound != nil, !audioSuspended, ownsTransform,
              publication.source == .microphone, publication.encryptionType == .gcm, !publication.isMuted,
              room.localParticipant.trackPublications[publication.sid] === publication else {
            throw ClientFailure(.microphoneEncryptorNotReady)
        }
        microphoneRequested = true
        if mediaReady && contentGate.permitsReceiving() {
            adapter.session.restrict(microphone: true, listening: mix.listening)
            contentGate.microphone(true)
        }
    }

    private static var microphoneAccessRevoked: Bool {
        let status = AVCaptureDevice.authorizationStatus(for: .audio)
        return status == .denied || status == .restricted
    }

    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws {
        try check()
        changingAudio = true
        defer { changingAudio = false }
        if let track = room.localParticipant.trackPublications.values
            .first(where: { $0.source == .microphone })?.track as? LocalAudioTrack {
            do { try await AudioPresetRuntime.apply(next, to: track) }
            catch {
                if !closed { configureCaptureProcessing(preset) }
                throw error
            }
            try check()
            configureCaptureProcessing(next)
            captureProcessor?.resetGate()
            if microphoneEnabled {
                try await AudioPresetRuntime.waitUntilApplied(next) {
                    !closed && !audioSuspended && microphoneRequested && isMicrophoneEnabled
                }
            }
        } else {
            guard !microphoneEnabled else { throw ClientFailure(.audioPresetUnconfirmed) }
            configureCaptureProcessing(next)
        }
        try check()
        preset = next
    }

    private func configureCaptureProcessing(_ preset: AudioPreset) {
        captureProcessor = CaptureAudioProcessor.configure(for: preset, voiceActivation: voiceActivation, reusing: captureProcessor, authorization: contentGate) { [weak self] failure in
            self?.emit(.failed(failure))
        }
    }

    func suspendAudio() {
        adapter.session.restrict(microphone: false, listening: false)
        audioSuspended = true
        microphoneRequested = false
        contentGate.revoke()
        mediaReady = false
        captureProcessor?.resetGate()
        playback?.suspend()
    }

    func resumeAudio() async throws {
        try check()
        do {
            #if os(iOS)
            guard try await AVAudioSession.sharedInstance().activate() else { throw ClientFailure(.voiceConnectionFailed) }
            try check()
            #endif
            try await startPlaybackIfNeeded()
            try check()
            try playback?.resume()
            audioSuspended = false
        } catch {
            try Task.checkCancellation()
            #if os(iOS)
            if case .takenOverByAnotherApp = Self.audioInterruption(for: error) {
                emit(.audioSystem(.takenOverByAnotherApp))
            }
            #endif
            throw error
        }
    }

    #if os(iOS)
    static func audioInterruption(for error: Error,
                                  otherAudioHasPriority: Bool = AVAudioSession.sharedInstance().secondaryAudioShouldBeSilencedHint) -> CallAudioSystemEvent? {
        if (error as? ClientFailure) == ClientFailure(.audioTakenOver) { return .takenOverByAnotherApp }
        let status = error as NSError
        let underlying = status.userInfo[NSUnderlyingErrorKey] as? NSError
        for candidate in [underlying, status].compactMap({ $0 }) where candidate.domain == NSOSStatusErrorDomain {
            switch AVAudioSession.ErrorCode(rawValue: candidate.code) {
            case .insufficientPriority, .siriIsRecording: return .takenOverByAnotherApp
            case .cannotInterruptOthers: return otherAudioHasPriority ? .takenOverByAnotherApp : .interrupted
            case .cannotStartRecording, .resourceNotAvailable, .isBusy: return .interrupted
            default: break
            }
        }
        // LiveKit can report a session configuration failure without retaining the OSStatus.
        if (error as? LiveKitError)?.type == .audioSession || (error as? ClientFailure) == ClientFailure(.voiceConnectionFailed) {
            return otherAudioHasPriority ? .takenOverByAnotherApp : .interrupted
        }
        return nil
    }
    #endif

    private func startPlaybackIfNeeded() async throws {
        guard playback == nil else { return }
        let playback = RoomAudioPlayback(makePlayer: makeOutputPlayer)
        #if os(macOS)
        try playback.setOutputDeviceID(outputDeviceID)
        #endif
        try await playback.start { try await CallAudioQueue.acquireSession(.playbackOnly) }
        try check()
        guard self.playback == nil else { return }
        if audioSuspended { playback.suspend() }
        #if os(macOS)
        // The selected device may have changed while the output was opening.
        try playback.setOutputDeviceID(outputDeviceID)
        #endif
        self.playback = playback
    }

    func setPlayback(_ playback: CallPlayback) {
        guard !closed else { return }
        mix = playback
        adapter.session.restrict(microphone: mediaReady && microphoneRequested && isMicrophoneEnabled,
                                 listening: !audioSuspended && mix.listening)
        scheduleTrackUpdate()
    }

    private var remotePublications: [(String, RemoteTrackPublication)] {
        room.remoteParticipants.flatMap { identity, participant -> [(String, RemoteTrackPublication)] in
            let alias = identity.stringValue
            guard bindings[alias] != nil else { return [] }
            return participant.trackPublications.values.compactMap {
                guard $0.kind == .audio, $0.source == .microphone,
                      let publication = $0 as? RemoteTrackPublication else { return nil }
                return (alias, publication)
            }
        }
    }

    private func isPlayable(_ publication: TrackPublication) -> Bool {
        guard publication.isSubscribed, let path = microphones[publication.sid] else { return false }
        return path.publication === publication && path.track === publication.track && path.playable
    }

    func retryAudio(for entries: Set<String>) {
        guard !closed, mediaReady, mix.listening, contentGate.permitsReceiving() else { return }
        for (alias, publication) in remotePublications {
            guard let entry = bindings[alias], entries.contains(entry.hexString),
                  !publication.isMuted, !isPlayable(publication) else { continue }
            microphones[publication.sid]?.retryRequested = true
        }
        scheduleTrackUpdate()
    }

    // Serialize SDK writes. If another event arrives during an await, the next
    // pass reads the latest roster, track objects and user settings together.
    private func scheduleTrackUpdate() {
        guard !closed else { return }
        tracksChanged = true
        guard updatingTracks == nil else { return }
        updatingTracks = Task { [weak self] in
            guard let self else { return }
            defer { updatingTracks = nil }
            do {
                repeat {
                    tracksChanged = false
                    let ready = isAudioReady
                    try await updateRemoteTracks()
                    if !ready && isAudioReady { emit(.audioReady) }
                } while tracksChanged && !closed
            } catch {
                if !closed { emit(.failed(.capture(error, fallback: .voiceConnectionFailed))) }
            }
        }
    }

    private func updateRemoteTracks() async throws {
        let publications = remotePublications
        let current = Set(publications.map { ObjectIdentifier($0.1) })
        for (sid, path) in microphones where !current.contains(ObjectIdentifier(path.publication)) {
            microphones[sid] = nil
            if let track = path.track { try await CallAudioQueue.perform { track.volume = 0 } }
            path.observe(nil)
        }
        for (alias, publication) in publications {
            let id = Participant.Identity(from: alias)
            guard !closed, let entry = bindings[alias],
                  room.remoteParticipants[id]?.trackPublications[publication.sid] === publication else { continue }
            guard publication.encryptionType == .gcm else { throw ClientFailure(.remoteTrackUnencrypted) }
            let path = microphones[publication.sid] ?? RemoteMicrophone(publication)
            microphones[publication.sid] = path
            func current() -> Bool {
                !closed && bindings[alias] == entry && room.remoteParticipants[id]?.trackPublications[publication.sid] === publication
            }
            if mediaReady {
                let retry = path.retryRequested
                path.retryRequested = false
                do {
                    // The SDK deduplicates identical preferences. Reset only a
                    // missing subscription on explicit retry, never a live track.
                    if retry, path.requested, mix.listening, !publication.isMuted,
                       publication.track == nil, !publication.isSubscribed, contentGate.permitsReceiving() {
                        path.requested = false
                        try await publication.set(subscribed: false)
                        guard current(), mediaReady else { continue }
                    }
                    if !path.requested {
                        path.requested = true
                        try await publication.set(subscribed: true)
                    }
                } catch {
                    guard current(), !publication.isMuted, !publication.isSubscribed else { continue }
                    // A single subscriber error must not drop the other peers.
                    // Wait for recovery or another user request before retrying.
                    path.requested = true
                    publishTrackDiagnostics(subscriptionFailed: true)
                    continue
                }
            }
            guard current() else { continue }
            path.observe(publication.track as? RemoteAudioTrack)
            guard let track = path.track else { continue }
            let gain = mix.gain(for: entry.hexString)
            if path.gain != gain {
                try await CallAudioQueue.perform { track.volume = gain }
                path.gain = gain
            }
            if !path.playable, mediaReady, mix.listening {
                do { path.playable = try await publication.refreshAudioPlayout() }
                catch {
                    guard current(), !publication.isMuted, path.track === publication.track else { continue }
                    publishTrackDiagnostics(subscriptionFailed: true)
                }
            }
        }
    }

    private func publishTrackDiagnostics(subscriptionFailed: Bool = false) {
        guard !closed else { return }
        var tracks: [CallTrackDiagnostic] = []
        for participant in room.remoteParticipants.values {
            guard let identity = participant.identity?.stringValue, let entry = bindings[identity] else { continue }
            let lastVoice = lastAuthenticatedVoiceNS(for: identity)
            let quality: CallNetworkQuality
            switch participant.connectionQuality {
            case .excellent: quality = .excellent
            case .good: quality = .good
            case .poor: quality = .poor
            case .lost: quality = .lost
            default: quality = .unknown
            }
            let publications = participant.trackPublications.values.filter { $0.source == .microphone && $0.kind == .audio }
            for publication in publications {
                let inbound = publication.track?.statistics?.inboundRtpStream.first
                let last = lastVoice.flatMap { stamp in
                    publications.count == 1 && publication.isSubscribed && stamp >= receptionStartedNS ? stamp : nil
                }
                tracks.append(CallTrackDiagnostic(id: publication.sid.stringValue, entryID: entry.hexString,
                                                  muted: publication.isMuted, subscribed: publication.isSubscribed,
                                                  playable: isPlayable(publication),
                                                  quality: quality, jitterMS: CallTrackDiagnostic.milliseconds(inbound?.jitter),
                                                  packetsReceived: inbound?.packetsReceived,
                                                  packetsLost: inbound?.packetsLost.flatMap { $0 >= 0 ? $0 : nil },
                                                  lastAuthenticatedNS: last))
            }
        }
        let round = mediaReady && contentGate.permitsReceiving() ? installedRound : nil
        emit(.trackDiagnostics(CallReceptionSample(round: round, tracks: tracks), subscriptionFailed: subscriptionFailed))
    }

    private func check() throws {
        try Task.checkCancellation()
        guard !closed else { throw CancellationError() }
    }

    private func emit(_ value: CallMediaEvent) { if !closed { event(value) } }

    private func publishParticipants() {
        guard isConnected, mediaReady else { return }
        var next = [CallMediaParticipant]()
        if contentGate.permitsReceiving() {
            if let identity = room.localParticipant.identity?.stringValue {
                let reading = voiceActivation.reading
                let enabled = microphoneRequested && contentGate.permitsCapture()
                let active = voiceActivation.settings.enabled ? reading.isOpen : reading.inputDBFS >= VoiceActivationSettings.defaultThreshold
                next.append(.init(identity: identity, microphoneEnabled: enabled, speaking: enabled && active))
            }
            for participant in room.remoteParticipants.values {
                guard let identity = participant.identity?.stringValue, bindings[identity] != nil,
                      let publication = participant.trackPublications.values.first(where: { $0.source == .microphone }),
                      publication.encryptionType == .gcm, publication.isSubscribed, !publication.isMuted,
                      let path = microphones[publication.sid], path.track === publication.track else { continue }
                let authenticated = lastAuthenticatedVoiceNS(for: identity)
                next.append(.init(identity: identity, microphoneEnabled: true,
                                  speaking: path.meter?.isActive(authenticated: authenticated) == true))
            }
        }
        next.sort { $0.identity < $1.identity }
        guard next != lastParticipants else { return }
        lastParticipants = next
        emit(.participants(next))
    }

    private func collectVoiceTiming() {
        let generation = ClientLog.shared.recordingGeneration
        if ownsTransform, let sample = adapter.session.takeVoiceStats(generation: generation) {
            if sample.frames > 0 {
                ClientLog.shared.record(.crypto, "voiceDecrypt", details: .decryption(frames: sample.frames,
                    totalNS: sample.totalNS, maxNS: sample.maxNS), generation: generation)
            }
            if sample.oversize > 0 {
                ClientLog.shared.record(.crypto, "voicePayloadTooLarge", details: .voiceDrops(count: sample.oversize),
                                        generation: generation)
            }
            if sample.switchDrops > 0 {
                ClientLog.shared.record(.crypto, "voiceDropsWhileStaged", details: .voiceDrops(count: sample.switchDrops),
                                        generation: generation)
            }
        }
    }

    private func startMonitor() {
        monitor?.cancel()
        monitor = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let self, !closed else { return }
                if microphoneRequested && Self.microphoneAccessRevoked {
                    revokeMicrophone()
                    emit(.microphonePermissionRevoked)
                }
                do {
                    #if os(iOS)
                    try playback?.ensurePlaying(otherAudioHasPriority: AVAudioSession.sharedInstance().secondaryAudioShouldBeSilencedHint)
                    #else
                    try playback?.ensurePlaying()
                    #endif
                } catch {
                    #if os(iOS)
                    emit(.audioSystem(Self.audioInterruption(for: error) ?? .interrupted))
                    if closed { return }
                    #else
                    emit(.failed(ClientFailure(.voiceDisconnected))); return
                    #endif
                }
                if mediaReady, mix.listening, microphones.values.contains(where: { $0.track != nil && !$0.playable }) {
                    scheduleTrackUpdate()
                }
                collectVoiceTiming()
                publishTrackDiagnostics()
                if !changingAudio, isConnected, mediaReady, room.localParticipant.isMicrophoneEnabled() {
                    let selected = preset
                    let observation = await AudioPresetRuntime.observation()
                    if !closed, !changingAudio, selected == preset,
                       room.localParticipant.isMicrophoneEnabled() {
                        emit(.audioStatus(selected, confirmed: observation.matches(selected)))
                    }
                }
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
            }
        }
    }

    nonisolated func room(_ room: Room, didUpdateConnectionState connectionState: ConnectionState, from oldConnectionState: ConnectionState) {
        Task { @MainActor [weak self] in
            guard let self, self.room === room, !closed else { return }
            if connectionState == .connected {
                emit(.connected); publishParticipants()
            }
        }
    }
    nonisolated func room(_ room: Room, didDisconnectWithError error: LiveKitError?) {
        Task { @MainActor [weak self] in self?.emit(.disconnected) }
    }
    nonisolated func room(_ room: Room, didStartReconnectWithMode reconnectMode: ReconnectMode) {
        Task { @MainActor [weak self] in
            guard let self, !closed else { return }
            suspendSending(); emit(.reconnecting)
        }
    }
    nonisolated func room(_ room: Room, didCompleteReconnectWithMode reconnectMode: ReconnectMode) {
        Task { @MainActor [weak self] in self?.emit(.reconnected); self?.publishParticipants() }
    }
    nonisolated func room(_ room: Room, participant: RemoteParticipant, didPublishTrack publication: RemoteTrackPublication) {
        Task { @MainActor [weak self] in
            guard let self, !closed else { return }
            scheduleTrackUpdate()
        }
    }
    nonisolated func room(_ room: Room, participantDidConnect participant: RemoteParticipant) {
        Task { @MainActor [weak self] in self?.scheduleTrackUpdate(); self?.publishParticipants() }
    }
    nonisolated func room(_ room: Room, participantDidDisconnect participant: RemoteParticipant) {
        Task { @MainActor [weak self] in self?.scheduleTrackUpdate(); self?.publishParticipants(); self?.publishTrackDiagnostics() }
    }
    nonisolated func room(_ room: Room, participant: RemoteParticipant, didUnpublishTrack publication: RemoteTrackPublication) {
        Task { @MainActor [weak self] in self?.scheduleTrackUpdate(); self?.publishParticipants(); self?.publishTrackDiagnostics() }
    }
    nonisolated func room(_ room: Room, participant: Participant, trackPublication: TrackPublication, didUpdateIsMuted isMuted: Bool) {
        Task { @MainActor [weak self] in self?.publishParticipants(); self?.publishTrackDiagnostics() }
    }
    nonisolated func room(_ room: Room, participant: RemoteParticipant, didSubscribeTrack publication: RemoteTrackPublication) {
        Task { @MainActor [weak self] in
            self?.scheduleTrackUpdate(); self?.publishParticipants(); self?.publishTrackDiagnostics()
        }
    }
    nonisolated func room(_ room: Room, participant: RemoteParticipant, didFailToSubscribeTrackWithSid trackSid: Track.Sid, error: LiveKitError) {
        Task { @MainActor [weak self] in
            guard let self, !closed, let identity = participant.identity, bindings[identity.stringValue] != nil,
                  room.remoteParticipants[identity] === participant,
                  let publication = participant.trackPublications[trackSid], publication.source == .microphone,
                  !publication.isSubscribed, !publication.isMuted else { return }
            publishTrackDiagnostics(subscriptionFailed: true)
        }
    }
    nonisolated func room(_ room: Room, participant: RemoteParticipant, didUnsubscribeTrack publication: RemoteTrackPublication) {
        Task { @MainActor [weak self] in self?.scheduleTrackUpdate(); self?.publishParticipants(); self?.publishTrackDiagnostics() }
    }
    nonisolated func room(_ room: Room, participant: Participant, didUpdateConnectionQuality quality: ConnectionQuality) {
        Task { @MainActor [weak self] in self?.publishTrackDiagnostics() }
    }
    nonisolated func room(_ room: Room, trackPublication: TrackPublication, didUpdateE2EEState state: E2EEState) {
        Task { @MainActor [weak self] in
            guard let self, !closed else { return }
            switch state {
            case .ok, .new, .key_ratcheted, .missing_key, .decryption_failed: break
            case .encryption_failed, .internal_error: emit(.failed(ClientFailure(.audioEncryptionFailed)))
            @unknown default: emit(.failed(ClientFailure(.audioEncryptionUnknown)))
            }
            if trackPublication is RemoteTrackPublication { publishTrackDiagnostics() }
        }
    }
}
