import ChirpVoiceAdapter
import Foundation
import Synchronization
import Testing
@testable import LiveKit
@testable import LiveKitNanopb

@Test func admittedOpusUsesShortPacketsWithinTheRemoteLimits() {
    let opus = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
    let audio = opus + "a=fmtp:111 minptime=10;useinbandfec=1\r\na=recvonly\r\n"
    let data = "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
    let selected = ChirpSignal.preferShortOpusPackets(in: audio + data)
    #expect(selected == audio + "a=ptime:10\r\n" + data)
    #expect(ChirpSignal.preferShortOpusPackets(in: selected) == selected)
    for constraints in ["a=ptime:20", "a=maxptime:5", "a=fmtp:111 minptime=20",
                        "a=fmtp:111 minptime=invalid", "a=inactive", "a=sendonly"] {
        let answer = opus + constraints + "\r\n"
        #expect(ChirpSignal.preferShortOpusPackets(in: answer) == answer)
    }
    let rejected = audio.replacingOccurrences(of: "m=audio 9", with: "m=audio 0")
    #expect(ChirpSignal.preferShortOpusPackets(in: rejected) == rejected)
    #expect(ChirpSignal.preferShortOpusPackets(in: data) == data)
}

@Test func admittedRoomRejectsOtherTransportsAndDeliversOnlyTheNativeOffer() async throws {
    let voice = VoiceAdapter { true }
    let room = Room(roomOptions: RoomOptions(encryptionOptions: EncryptionOptions(encodedAudio: voice)))
    let calls = Mutex(0)
    await #expect(throws: LiveKitError.self) {
        try await room.prepareConnection(url: "wss://example.invalid")
    }
    await #expect(throws: LiveKitError.self) {
        try await room.connect(url: "wss://example.invalid", token: "", roomOptions: RoomOptions())
    }
    let open: ChirpSignal.Open = { bytes in
        calls.withLock { $0 += 1 }
        let offer = try Livekit_SessionDescription(serializedBytes: #require(bytes))
        #expect(offer.type == "offer")
        #expect(!offer.sdp.isEmpty)
        // A gateway failure must not cause a legacy probe, HTTP validation
        // or a second invocation of the admission.
        throw LiveKitError(.serviceNotFound)
    }
    await #expect(throws: LiveKitError.self) { try await room.connectChirp(open: open) }
    await #expect(throws: LiveKitError.self) { try await room.connectChirp(open: open) }
    #expect(calls.withLock { $0 } == 1)
    #expect(voice.isRetired)
    #expect(room.connectionState == .disconnected)
    #expect(await !room.signalClient.useV0SignalPath)
}

@Test func admittedSignalRejectsResumeAndLegacyModeAndClosesOnEOF() async throws {
    let client = SignalClient(requiresAdmission: true)
    let url = try #require(URL(string: Room.admittedOrigin))
    let options = ConnectOptions(autoSubscribe: false)
    // Go builds the JoinRequest itself. Review both ends on an SDK upgrade.
    #expect(options.protocolVersion.rawValue == 16)
    let opened = Mutex(0)
    let closed = Mutex(0)
    try await client.install { offer in
        #expect(offer == nil)
        opened.withLock { $0 += 1 }
        let stream = AsyncThrowingStream<Data, Error> { $0.finish() }
        return ChirpSignal(messages: stream, send: { _ in }, close: { closed.withLock { $0 += 1 } })
    }
    for mode in [ReconnectMode.quick, .full] {
        await #expect(throws: LiveKitError.self) {
            _ = try await client.connect(url, "", connectOptions: options, reconnectMode: mode,
                                         adaptiveStream: false, singlePeerConnection: true)
        }
    }
    await #expect(throws: LiveKitError.self) {
        _ = try await client.connect(url, "", connectOptions: options, adaptiveStream: false, singlePeerConnection: false)
    }
    #expect(opened.withLock { $0 } == 0)
    for _ in 0..<2 {
        await #expect(throws: LiveKitError.self) {
            _ = try await client.connect(url, "", connectOptions: options, adaptiveStream: false, singlePeerConnection: true)
        }
    }
    #expect(opened.withLock { $0 } == 1)
    #expect(closed.withLock { $0 } == 1)
    #expect(await client.connectionState == .disconnected)
}

@Test(.timeLimit(.minutes(1))) func streamOpenedAfterTeardownIsClosedWithoutJoining() async throws {
    let client = SignalClient(requiresAdmission: true)
    let url = try #require(URL(string: Room.admittedOrigin))
    let started = AsyncStream<Bool>.makeStream()
    let pending = AsyncStream<ChirpSignal>.makeStream()
    defer { pending.continuation.finish() }
    let closed = Mutex(0)
    try await client.install { _ in
        started.continuation.yield(true)
        for await stream in pending.stream { return stream }
        throw CancellationError()
    }
    let connecting = Task {
        defer { started.continuation.finish() }
        _ = try await client.connect(url, "", connectOptions: ConnectOptions(autoSubscribe: false),
                                     adaptiveStream: false, singlePeerConnection: true)
    }
    var iterator = started.stream.makeAsyncIterator()
    let opening = await iterator.next()
    try #require(opening == true)
    await client.cleanUp()

    // A late transport must be closed even though it was never the active socket.
    pending.continuation.yield(ChirpSignal(messages: AsyncThrowingStream { $0.finish() },
                                         send: { _ in Issue.record("Sent on a retired stream") },
                                         close: { closed.withLock { $0 += 1 } }))
    await #expect(throws: CancellationError.self) { try await connecting.value }
    #expect(closed.withLock { $0 } == 1)
    #expect(await client.connectionState == .disconnected)
}
