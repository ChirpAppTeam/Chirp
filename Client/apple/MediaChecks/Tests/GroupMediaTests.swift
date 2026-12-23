import ChirpVoiceAdapter
import ChirpMLS
import Foundation
import LiveKitWebRTC
import Testing
@testable import LiveKit
@testable import LiveKitNanopb

@Test func chirpSubscriptionsStartSilentAndSupportDoubleGain() async throws {
    let adapter = VoiceAdapter(authorized: { true })
    let f = try VoiceFixture()
    defer { f.close() }
    try adapter.session.update(native: f.b.mediaSession(), entries: ["peer": f.x])
    let room = Room(roomOptions: RoomOptions(encryptionOptions: EncryptionOptions(encodedAudio: adapter)))
    let connection = ConnectionDependencies(idle: room._state.stage.idle, room: room, roomOptions: room._state.roomOptions)
    try room._state.mutate { try $0.stage.begin(connection) }
    room.e2eeManager?.setup(room: room)
    try await room.configureTransports(connectResponse: .join(.init()), singlePeerConnection: true)
    let participant = RemoteParticipant(info: .with {
        $0.sid = "PA_listener_test"
        $0.identity = "peer"
        $0.tracks = [.with {
            $0.sid = "TR_microphone"
            $0.type = .audio
            $0.source = .microphone
            $0.encryption = .gcm
        }]
    }, room: room, connectionState: .disconnected)
    let sid = Track.Sid(from: "TR_microphone")
    let (peer, receiver, media) = try await RTC.run {
        let peer = try #require(RTC.createPeerConnection(LKRTCConfiguration(), constraints: .defaultPCConstraints))
        let receiver = try #require(peer.addTransceiver(of: .audio)?.receiver)
        receiver.track?.isEnabled = false
        let incoming = try #require(IncomingAudio(receiver))
        #expect(incoming.open(Data([248, 1, 2])) == nil)
        return (RTCBox(peer), RTCReceiver(receiver, incomingAudio: incoming), RTCMediaTrack(try #require(receiver.track)))
    }
    await #expect(throws: LiveKitError.self) {
        try await participant.addSubscribedMediaTrack(mediaTrack: media, rtpReceiver: receiver, trackSid: sid)
    }
    let publication = try #require(participant.trackPublications[sid] as? RemoteTrackPublication)
    publication._state.mutate { $0.isSubscribePreferred = true }
    let unprotected = await RTC.run { RTCReceiver(receiver.raw) }
    await #expect(throws: LiveKitError.self) {
        try await participant.addSubscribedMediaTrack(mediaTrack: media, rtpReceiver: unprotected, trackSid: sid)
    }
    // The subscription was requested under a valid roster. The callback
    // arrives in the gap before the replacement roster has a permit.
    adapter.session.clear()
    try await participant.addSubscribedMediaTrack(mediaTrack: media, rtpReceiver: receiver, trackSid: sid)
    let track = try #require(participant.trackPublications[sid]?.track as? RemoteAudioTrack)
    await RTC.run {
        #expect(track.volume == 0)
        track.volume = 2
        #expect(track.volume == 2)
        track.volume = 0
        #expect(track.volume == 0)
    }
    let old = try #require(track._state.audioBinding)
    #expect(old.matches(track, publication))
    #expect(try await !publication.refreshAudioPlayout())
    // A track arriving during a pause cannot play. Renewed permission can
    // enable this binding without a new subscription or a new key session.
    #expect(await RTC.run { !media.raw.isEnabled })
    let tx = try f.a.mediaSession()
    tx.restrict(microphone: true, listening: false)
    let sender = try tx.bind(entry: f.x, transmit: true)
    let input = Data([248, 1, 2])
    guard case let .frame(wire, _) = sender.process(input, capturedRound: f.id) else { throw MLSError.rejected }
    let incoming = try #require(receiver.incomingAudio)
    #expect(incoming.open(wire) == nil)
    try adapter.session.update(native: f.b.mediaSession(), entries: ["peer": f.x])
    adapter.session.restrict(microphone: false, listening: true)
    #expect(try await publication.refreshAudioPlayout())
    let decoded = try #require(incoming.open(wire))
    #expect(decoded.data == input && decoded.valid())
    #expect(try await publication.refreshAudioPlayout())
    #expect(track._state.audioBinding === old)
    #expect(incoming.open(wire) == nil)
    #expect(await RTC.run { media.raw.isEnabled })
    await publication.set(track: nil)
    #expect(try await !publication.refreshAudioPlayout())
    #expect(!old.matches(track, publication))
    #expect(!decoded.valid())
    await RTC.run { media.raw.isEnabled = false }
    #expect(try await !track.enable())
    #expect(await RTC.run { !media.raw.isEnabled })
    try await participant.addSubscribedMediaTrack(mediaTrack: media, rtpReceiver: receiver, trackSid: sid)
    let replacement = try #require(publication.track as? RemoteAudioTrack)
    #expect(replacement !== track)
    #expect(!old.matches(track, publication))
    #expect(replacement._state.audioBinding?.matches(replacement, publication) == true)
    await RTC.run {
        #expect(replacement.volume == 0)
        peer.value.close()
    }
    await room.cleanUp()
    #expect(adapter.isRetired)
}

@Test func roomEncryptionUsesTheConfiguredProviderAndKeepsChirpVoiceSeparate() throws {
    func manager(_ options: RoomOptions) -> E2EEManager? {
        let room = Room(roomOptions: options)
        return ConnectionDependencies(idle: room._state.stage.idle, room: room,
                                      roomOptions: room._state.roomOptions).e2ee.copy()
    }

    #expect(manager(RoomOptions()) == nil)
    let adapter = VoiceAdapter(authorized: { true })
    let chirp = try #require(manager(RoomOptions(encryptionOptions: EncryptionOptions(encodedAudio: adapter))))
    #expect(chirp.options?.encodedAudio === adapter)
    #expect(chirp.frameEncryptionType == .gcm)
    #expect(chirp.dataChannelEncryptionType == .none && !chirp.isDataTrackEncryptionEnabled)

    let standard = try #require(manager(RoomOptions(encryptionOptions: EncryptionOptions(keyProvider: BaseKeyProvider()))))
    #expect(standard.frameEncryptionType == .gcm)
    #expect(standard.dataChannelEncryptionType == .gcm && standard.isDataTrackEncryptionEnabled)
}

@Test func externalICEServersAreIgnoredBeforeJoinAndAfterJoinOrReconnect() {
    let room = Room(connectOptions: ConnectOptions(
        iceServers: [IceServer(urls: ["stun:client.invalid:3478"], username: nil, credential: nil)],
        iceTransportPolicy: .relay, isDscpEnabled: true),
        roomOptions: RoomOptions(encryptionOptions: EncryptionOptions(encodedAudio: VoiceAdapter { true })))
    let server = Livekit_ICEServer.with { $0.urls = ["turn:server.invalid:3478"] }
    let policy = Livekit_ClientConfiguration.with { $0.forceRelay = .enabled }
    let responses: [SignalClient.ConnectResponse?] = [
        nil,
        .join(.with { $0.iceServers = [server]; $0.clientConfiguration = policy }),
        .reconnect(.with { $0.iceServers = [server]; $0.clientConfiguration = policy }),
    ]
    for response in responses {
        let configuration = room.makeRTCConfiguration(connectResponse: response)
        #expect(configuration.cryptoOptions?.sframeRequireFrameEncryption == true)
        #expect(configuration.iceServers.isEmpty)
        #expect(configuration.iceTransportPolicy == .all)
        #expect(configuration.enableDscp)
    }
    let ordinary = Room().makeRTCConfiguration(connectResponse: responses[1])
    #expect(ordinary.cryptoOptions?.sframeRequireFrameEncryption != true)
    #expect(ordinary.iceServers.count == 1)
    #expect(ordinary.iceTransportPolicy == .relay)
}

@Test func admittedTransportRequiresFrameProtectionBeforeCreationAndReconfiguration() async throws {
    let room = Room(roomOptions: RoomOptions(encryptionOptions: EncryptionOptions(encodedAudio: VoiceAdapter { true })))
    let missing = room.makeRTCConfiguration(connectResponse: nil)
    missing.cryptoOptions = nil
    await #expect(throws: LiveKitError.self) {
        _ = try await Transport(config: missing, target: .publisher, primary: true,
                                holdIncomingTracks: true, delegate: room)
    }
    let config = room.makeRTCConfiguration(connectResponse: nil)
    let transport = try await Transport(config: config, target: .publisher, primary: true,
                                        holdIncomingTracks: true, delegate: room)
    await #expect(throws: LiveKitError.self) { try await transport.set(configuration: missing) }
    await transport.close()
}

@Test func nativeRTPSenderRequiresAnInstalledCryptorAndStaysMutedDuringPreparation() async throws {
    let room = Room()
    let adapter = VoiceAdapter(authorized: { true })
    let identity = Participant.Identity(from: "sender")
    let f = try VoiceFixture()
    defer { f.close() }
    try adapter.session.update(native: f.a.mediaSession(), entries: [identity.stringValue: f.x])
    let manager = E2EEManager(options: EncryptionOptions(encodedAudio: adapter))
    #expect(manager.frameEncryptionType == .gcm)
    #expect(!manager.isDataChannelEncryptionEnabled && !manager.isDataTrackEncryptionEnabled)
    let track = await LocalAudioTrack.createTrack()
    try await track.mute()
    let publication = LocalTrackPublication(info: .with {
        $0.sid = "TR_prepared"
        $0.type = .audio
        $0.source = .microphone
        $0.encryption = .gcm
    }, participant: room.localParticipant)
    await publication.set(track: track)
    // A publication flag alone is insufficient: there is no native sender yet.
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity) == false)
    let (peer, sender) = try await RTC.run {
        let config = LKRTCConfiguration()
        config.iceServers = []
        let peer = try #require(RTC.createPeerConnection(config, constraints: .defaultPCConstraints))
        let options = LKRTCRtpTransceiverInit()
        options.direction = .sendOnly
        let unprotected = RTCSender(try #require(peer.addTransceiver(with: track.mediaTrack.raw, init: options)).sender)
        #expect(!track.installVoiceSender(unprotected))
        let sender = RTCSender(try #require(peer.addTransceiver(of: .audio, init: options)).sender)
        #expect(track.installVoiceSender(sender))
        sender.raw.track = track.mediaTrack.raw
        return (RTCBox(peer), sender)
    }
    await track.set(transport: nil, rtpSender: sender)
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity))
    // Repeated publish callbacks must retain a prepared sender. Preparation
    // never grants permission to unmute or starts the microphone capture.
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity))
    #expect(publication.isMuted)
    #expect(await RTC.run { !track.mediaTrack.raw.isEnabled })
    #expect(track.trackState == .stopped)
    let plaintext = LocalTrackPublication(info: .with {
        $0.sid = "TR_plaintext"
        $0.type = .audio
        $0.encryption = .none
    }, participant: room.localParticipant)
    await plaintext.set(track: track)
    #expect(await manager.chirpPrepareLocalTrack(plaintext, identity: identity) == false)
    await track.set(transport: nil, rtpSender: nil)
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity) == false)
    let replacement = try await RTC.run {
        let options = LKRTCRtpTransceiverInit()
        options.direction = .sendOnly
        return RTCSender(try #require(peer.value.addTransceiver(with: track.mediaTrack.raw, init: options)).sender)
    }
    await track.set(transport: nil, rtpSender: replacement)
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity) == false)
    // A retired session cannot be used for another publication, even muted.
    manager.cleanUp(isFullReconnect: true)
    #expect(adapter.isRetired)
    #expect(await manager.chirpPrepareLocalTrack(publication, identity: identity) == false)
    await RTC.run { peer.value.close() }
}

@Test func encodedAudioAdapterKeepsReplayAndRetirementWithTheSession() async throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let round = f.id
    let sender = VoiceAdapter(authorized: { true }, captureRound: { _ in round })
    let receiver = VoiceAdapter(authorized: { true })
    let manager = E2EEManager(options: EncryptionOptions(encodedAudio: receiver))
    let transform = try #require(manager.options?.encodedAudio)
    let sample = Data([0xf8, 0xff, 0xfe])
    #expect(transform.attachReceiver("speaker") == nil)
    try sender.session.update(native: f.a.mediaSession(), entries: ["speaker": f.x])
    try receiver.session.update(native: f.b.mediaSession(), entries: ["speaker": f.x])
    let seal = try #require(sender.attachSender("speaker"))
    let open = try #require(transform.attachReceiver("speaker"))
    try await Task.sleep(for: .milliseconds(2)) // The capture is newer than the binding, even at ms precision.
    let now = DispatchTime.now().uptimeNanoseconds / 1_000_000
    let captured = AudioCaptureTime(historyMS: now, sourceMS: now)
    guard case .ignored = seal(sample, captured) else { Issue.record("Unmuted before permission"); return }
    #expect(!transform.permitsPlayout(for: "speaker"))
    sender.session.restrict(microphone: true, listening: false)
    receiver.session.restrict(microphone: false, listening: true)
    #expect(transform.permitsPlayout(for: "speaker"))
    guard case let .audio(frame, allowed) = seal(sample, captured), allowed(),
          case let .audio(plain, valid) = open(frame), valid() else {
        Issue.record("Authorized voice did not reach the receiver")
        return
    }
    #expect(plain == sample)
    guard case .ignored = open(frame) else { Issue.record("Duplicate reached decoder"); return }
    guard case let .audio(pending, _) = seal(sample, captured) else { Issue.record("No pending frame"); return }
    manager.cleanUp(isFullReconnect: true)
    #expect(throws: MLSError.self) { try receiver.session.update(native: f.b.mediaSession(), entries: ["speaker": f.x]) }
    #expect(transform.isRetired && !valid())
    #expect(!transform.permitsPlayout(for: "speaker"))
    #expect(transform.attachSender("speaker") == nil)
    guard case .ignored = open(pending) else { Issue.record("Callback survived cleanup"); return }
}
