import AVFoundation
import ChirpMLS
import ChirpVoiceAdapter
import Combine
import CryptoKit
import Foundation
import LiveKit
import Synchronization
import Testing
@testable import Chirp

// Exercise the real queue and roster transitions without playing test audio.
@MainActor private final class RoomCueProbe {
    private final class Player: RoomSoundPlaying {
        let record: () -> Void
        init(record: @escaping () -> Void) { self.record = record }
        var isPlaying: Bool { false }
        var volume: Float = 1
        var hasAudibleSamples: Bool { true }
        func playFromStart() -> Bool { record(); return true }
        func stop() {}
        func setOutputDeviceID(_ id: String?) {}
    }

    var events: [RoomPresenceSound] = []
    func player() -> RoomPresenceSounds {
        RoomPresenceSounds(makePlayer: { [self] sound in Player { self.events.append(sound) } })
    }
}

// The two test hosts exchange public enrollment receipts, SAS comparisons and
// milestones only. All application traffic goes through the deployed endpoints.
struct Fixture {
    let dir = URL.cachesDirectory.appending(path: ProcessInfo.processInfo.environment["CHIRP_DEVICE_DIRECTORY"] ?? "ChirpRoomChecks")
    var physical: Bool { has("physical") }
    var extended: Bool { has("rotations") }
    var participantCount: Int {
        if physical { return 5 }
        if has("steady"), let number = try? String(contentsOf: dir.appending(path: "steady"), encoding: .utf8),
           let count = Int(number) { return count }
        if has("waiting-only") { return 4 }
        if has("baseline"), let value = try? String(contentsOf: dir.appending(path: "originals"), encoding: .utf8),
           let originals = Int(value) { return originals + 1 }
        return has("rejoins") ? 5 : 10
    }

    func put(_ name: String, _ data: Data = Data()) throws {
        try data.write(to: dir.appending(path: name), options: .atomic)
        #if os(iOS) && !targetEnvironment(simulator)
        if physical { try Data().write(to: dir.appending(path: "ready-" + name), options: .atomic) }
        #endif
    }
    func has(_ name: String) -> Bool { FileManager.default.fileExists(atPath: dir.appending(path: name).path) }
    @MainActor func get(_ name: String) async throws -> Data {
        try await until(name, seconds: 300) {
            #if os(iOS) && !targetEnvironment(simulator)
            if physical && name.hasPrefix("out-") { return has("ready-" + name) }
            #endif
            return has(name)
        }
        return try Data(contentsOf: dir.appending(path: name))
    }
    @MainActor func text(_ name: String) async throws -> String { String(decoding: try await get(name), as: UTF8.self) }
}

private struct Timeout: Error { let step: String }

@MainActor func until(_ step: String, seconds: Int = 60, _ done: () throws -> Bool) async throws {
    let limit = ContinuousClock.now + .seconds(seconds)
    while try !done() {
        guard ContinuousClock.now < limit else { throw Timeout(step: step) }
        try await Task.sleep(for: .milliseconds(30))
    }
}

final class ProbeAudioSink: NSObject, AudioRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private let threshold: Float
    private let frequency: Double?
    private let historyLimit: Int
    private var count = 0
    private var last: ContinuousClock.Instant?
    private var intervals = [(ContinuousClock.Instant, Duration)]()
    private var worst = Duration.zero
    private var worstEnd: Instant?
    func worstInterval(relativeTo start: Instant) -> (from: Duration, to: Duration)? {
        lock.withLock { worstEnd.map { (start.duration(to: $0 - worst), start.duration(to: $0)) } }
    }
    private var interruptions = 0
    var continuity: (Duration, Int) { lock.withLock { (worst, interruptions) } }
    // Keep the last sample so a gap crossing the start is still measured.
    // The rolling interval history alone cannot cover two full rotations.
    func beginContinuityCheck() {
        lock.withLock { worst = .zero; worstEnd = nil; interruptions = 0 }
    }
    func sample(_ window: ClosedRange<Instant>) throws -> ToneWindow {
        try ToneWindow(lock.withLock { intervals }, window)
    }
    func continuity(since start: ContinuousClock.Instant) -> (Duration, Int) {
        lock.withLock {
            let gaps = intervals.filter { $0.0 >= start }.map(\.1)
            return (gaps.max() ?? .zero, gaps.filter { $0 >= .milliseconds(100) }.count)
        }
    }
    func gap(around change: ContinuousClock.Instant, including pause: Duration = .zero) throws -> Duration {
        let spans = lock.withLock { intervals.filter { end, length in
            end >= change - max(.seconds(1), pause) && end - length <= change + .seconds(1)
        } }
        try #require(spans.contains { end, length in end >= change && end - length <= change })
        for (end, length) in spans where length >= .milliseconds(100) {
            print("Decoded tone gap", length, "ended relative to activation", change.duration(to: end))
        }
        return try #require(spans.map(\.1).max())
    }
    #if CHIRP_JOIN_TIMING
    let renderTimes = Mutex([UInt64]())
    private let levels = Mutex([(time: Instant, meanSquare: Double)]())
    func reportLevels(_ series: String, _ number: Int, _ path: String, _ window: ClosedRange<Instant>) throws {
        let history = levels.withLock { $0 }
        let powers = history.compactMap { window.contains($0.time) ? $0.meanSquare : nil }
        let lowest = try #require(powers.min())
        print("Measured", series, number, path, "observed_blocks", powers.count, "zero_blocks", powers.count { $0 == 0 },
              "quiet_blocks", powers.count { $0 < 1e-8 }, "minimum_dbfs", Int(10 * log10(max(lowest, 1e-16))))
    }
    #endif
    private var firstSignal: ContinuousClock.Instant?
    init(threshold: Float = 0.025, frequency: Double? = nil, historyLimit: Int = 4096) {
        self.threshold = threshold
        self.frequency = frequency
        self.historyLimit = historyLimit
    }
    var firstSignalAt: ContinuousClock.Instant? { lock.withLock { firstSignal } }
    var lastSignalAt: ContinuousClock.Instant? { lock.withLock { last } }
    var voicedBuffers: Int { lock.withLock { count } }
    var hasSignal: Bool { voicedBuffers > 0 }

    func render(pcmBuffer: AVAudioPCMBuffer) {
        #if CHIRP_JOIN_TIMING
        renderTimes.withLock {
            $0.append(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
            if $0.count == 32768 { $0.removeFirst(16384) }
        }
        #endif
        let count = Int(pcmBuffer.frameLength)
        let stride = pcmBuffer.stride
        func containsSignal(_ sample: (Int) -> Float) -> Bool {
            guard let frequency else { return (0..<count).contains { abs(sample($0)) > threshold } }
            guard count > 0, pcmBuffer.format.sampleRate > 0 else { return false }
            // Goertzel power identifies the marker even if the codec or the device adjusts its gain.
            let coefficient = 2 * cos(2 * .pi * frequency / pcmBuffer.format.sampleRate)
            var previous = 0.0, earlier = 0.0, energy = 0.0
            for index in 0..<count {
                let x = Double(sample(index)), next = x + coefficient * previous - earlier
                energy += x * x
                earlier = previous; previous = next
            }
            let n = Double(count), power = previous * previous + earlier * earlier - coefficient * previous * earlier
            #if CHIRP_JOIN_TIMING
            levels.withLock {
                if $0.count >= 16384 { $0.removeFirst(8192) }
                $0.append((.now, energy / n))
            }
            #endif
            return energy > n * Double(threshold * threshold) && 2 * power > 0.6 * n * energy
        }
        let detected: Bool
        if let floats = pcmBuffer.floatChannelData {
            detected = containsSignal { floats[0][$0 * stride] }
        } else if let samples = pcmBuffer.int16ChannelData {
            detected = containsSignal { Float(samples[0][$0 * stride]) / 32_768 }
        } else { detected = false }
        if detected {
            lock.withLock {
                if self.count == 0 { firstSignal = .now }
                let now = ContinuousClock.now
                if let last {
                    let gap = last.duration(to: now)
                    if gap > worst { worst = gap; worstEnd = now }
                    if gap >= .milliseconds(100) { interruptions += 1 }
                    intervals.append((now, gap))
                }
                // Retain a bounded window of synthetic decoder timings.
                if intervals.count > historyLimit { intervals.removeFirst(historyLimit / 2) }
                last = now
                self.count += 1
            }
        }
    }
}

@MainActor
func syntheticVoice(amplitude: Float = 0.3, frequency: Double = 528,
                            lead: Duration = .zero,
                            injected: (@Sendable () -> Void)? = nil) throws -> Task<Void, Error> {
    let format = try #require(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1))
    return Task.detached(priority: .userInitiated) {
        var frame = 0
        var next = ContinuousClock.now - lead
        while !Task.isCancelled {
            let buffer = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480))
            buffer.frameLength = 480
            let samples = try #require(buffer.floatChannelData?[0])
            for index in 0..<480 {
                samples[index] = Float(sin(Double(frame + index) * 2 * .pi * frequency / 48_000)) * amplitude
            }
            frame += 480
            AudioManager.shared.mixer.capture(appAudio: buffer)
            injected?()
            next += .milliseconds(10)
            try await Task.sleep(until: next, tolerance: .zero, clock: .continuous)
        }
    }
}


@MainActor final class Peer {
    let n: Int
    let api: APIClient
    let local: LocalDevice
    let fixture = Fixture()
    let media: LiveKitCallMedia
    var friends = [FriendDevice]()
    var floor = [Data: UInt64]()
    var group: GroupSession?
    var refresh: Task<Void, Never>?
    var error: Error?
    var chat = RoomChat()
    var file: AttachmentDescriptor?
    var switches = [(String, ContinuousClock.Instant)]()
    var lostAt: ContinuousClock.Instant?
    var retired = false
    var oldKeyAfterRemoval = false
    var incompleteDirectory = false
    var withheld = Set<Data>()

    init(_ n: Int, _ api: APIClient, _ local: LocalDevice, media: LiveKitCallMedia = .init(preset: .appleOnly)) {
        self.n = n; self.api = api; self.local = local
        self.media = media
    }

    func check() throws {
        if let error { throw error }
    }

    func action(_ path: String, _ fields: [String: CBOR]) async throws {
        try await api.confirmAdmin(api.prepareAdmin(path, fields))
    }

    func status(_ account: Data, _ device: Data, _ root: Data) async throws -> DeviceStatus {
        let s = try await api.verifiedStatus(account: account, device: device, root: root, minimum: floor[account] ?? 0)
        guard s.revision >= floor[account, default: 0] else { throw MLSError.rejected }
        floor[account] = s.revision
        return s
    }

    func makeGroup(_ admission: RoomAdmission, trust: RoomTrust) throws -> GroupSession {
        let group = try GroupSession(api: api, admission: admission, local: local, trust: trust)
        try FixturePins(api, local).install(group)
        return group
    }

    func pair(with other: Int, repeatInRoom: Bool = false, attempt: String = "",
              comparing: ((String) async throws -> Void)? = nil) async throws {
        let first = n < other
        let suffix = repeatInRoom ? "-room" + attempt : ""
        let label = "\(min(n, other))-\(max(n, other))" + suffix
        let bundle = try await DeviceBundle(CBOR.decode(fixture.get("out-device-\(other)")))
        let cert = try api.native.verify(bundle)
        let signed = try await status(bundle.account, cert.id, bundle.root)
        try #require(!signed.banned && !signed.revoked && signed.bundle == bundle)
        let core = try MLSClient(sid: api.site.sid, origin: api.site.origin)
        let session = try #require(group)
        let verifiedPeer = TrustedDevice(bundle, cert)
        try await until("formal peer for in-room verification") {
            try self.check()
            return session.permitted && session.verificationTargets.contains { $0.peer == verifiedPeer }
        }
        let target = try #require(session.verificationTargets.first { $0.peer == verifiedPeer })
        let id: Data
        if first {
            id = try await api.post("/sas/open", ["target": .bytes(bundle.account),
                                                   "target_device": .bytes(cert.id), "room_context": target.outgoing.wire]).blob
            try fixture.put("out-invite-" + label, id)
        } else {
            id = try await fixture.get("out-invite-" + label)
            guard id.count == 32 else { throw Timeout(step: "Incomplete fixture invitation") }
            let wire = try await api.post("/sas/join", ["id": .bytes(id), "room_context": target.incoming.wire]).blob
            try #require(try DeviceBundle(CBOR.decode(wire)) == bundle)
        }
        func send(_ wire: Data, _ kind: String = "flight") async throws {
            try await api.post("/sas/send", ["id": .bytes(id), "kind": .text(kind), "wire": .bytes(wire)])
        }
        func next(_ kind: String = "flight") async throws -> Data {
            let m = try await api.post("/sas/next", ["id": .bytes(id)])
            try #require(try m.field("kind").string == kind)
            return try m.field("wire").blob
        }
        if first {
            let wire = try await next("peer")
            try #require(try DeviceBundle(CBOR.decode(wire)) == bundle)
            try await send(core.startSAS(own: local.bundle, peer: bundle, keys: local.keys))
            try await send(core.receiveSAS(next()))
            let last = try await core.receiveSAS(next())
            try #require(last.isEmpty)
        } else {
            try await send(core.replySAS(own: local.bundle, peer: bundle, keys: local.keys, first: next()))
            try await send(core.receiveSAS(next()))
        }
        let code = try core.sasCode()
        let comparison = Data(SHA384.hash(data: id + Data(code.utf8)))
        try fixture.put("out-code-\(n)-\(other)" + suffix, comparison)
        let compared = try await fixture.get("out-code-\(other)-\(n)" + suffix)
        try #require(compared == comparison && code.split(separator: "-").count == 3)
        try await comparing?(code)
        try await send(core.confirmSAS(code), "tag")
        let verified = try await core.finishSAS(next("tag"))
        try #require(verified == cert.fingerprint)
        try #require(session.verificationTargets.contains(target))
        if repeatInRoom {
            try #require(friends.contains { $0.device == TrustedDevice(bundle, cert) })
        } else {
            friends.append(try TrustedDevice(bundle, cert).named("Member \(other)"))
        }
    }

    func authorization() async throws -> RoomTrust {
        let start = ContinuousClock.now
        let own = try TrustedDevice(local.bundle, api.native.verify(local.bundle))
        let result = try await AuthorizationRefresh.read(own: own, core: api.native,
            targets: {
                let directory = try await self.api.statusTargets(own: own)
                // Model a temporarily incomplete directory to exercise a
                // real reservation, without tying eligibility to verification.
                return self.incompleteDirectory ? directory.filter { $0.account == own.account } : directory
            }, status: status)
        let all = FriendList(version: 0, devices: friends)
        let peers = result.verified(in: all)
        let expiry = min(start + .seconds(60), .now + .seconds(Double(result.expires) - Date().timeIntervalSince1970))
        if incompleteDirectory {
            try #require(peers.isEmpty)
            return RoomTrust(result, friends: .init(version: 0, devices: []), pins: .init(), expires: expiry)
        }
        try #require(peers.count == friends.count && expiry > .now)
        if !withheld.isEmpty {
            // Only the local friend list changes. Use the same verification
            // against signed device status as a normal trust refresh.
            let local = FriendList(version: 0, devices: friends.filter { !withheld.contains($0.id) })
            let verified = result.verified(in: local)
            try #require(verified.count == peers.count - withheld.count && withheld.isDisjoint(with: verified.keys))
            return RoomTrust(result, friends: local, pins: .init(), expires: expiry)
        }
        return RoomTrust(result, friends: all, pins: .init(), expires: expiry)
    }

    func renewTrust() async throws {
        let currentTrust = try await authorization()
        group?.updateTrust(currentTrust)
    }

    func join(_ room: String) async throws {
        let currentTrust = try await authorization()
        let admission = try await api.reserve(room: room, password: "room pass")
        let g = try makeGroup(admission, trust: currentTrust)
        group = g
        chat.begin(admission)
        g.changed = { [weak self, weak g] in
            guard let self, let g else { throw CancellationError() }
            try self.media.update(g)
            if !self.retired, let old = self.fullRound, self.switches.last?.0 == old, g.active == nil {
                self.retired = true
                let stillPlaying = g.members.compactMap(\.alias).contains { self.media.lastAuthenticatedVoiceNS(for: $0) != nil }
                self.oldKeyAfterRemoval = stillPlaying || g.permitted || g.graceUntil > .now || g.stagedRound != nil
                    || (try? g.core.mediaSession().bind(entry: g.admission.entry, transmit: true)) != nil
            }
            self.chat.isReady = g.permitted
            if let id = g.active, id != self.switches.last?.0 {
                self.switches.append((id, .now))
                if self.n < 2 { print("peer", self.n, "activated", g.entries.count) }
            }
        }
        g.failed = { [weak self] e in
            guard let self else { return }
            self.lostAt = .now
            self.media.invalidate()
            self.chat.end()
            self.error = e
            print("group ended", self.n, e)
        }
        g.received = { [weak self, weak g] member, file, data in
            guard let self, let g, let audience = g.audience else { throw MLSError.rejected }
            if file {
                let descriptor = try AttachmentDescriptor(packet: data, audience: audience, room: room, sender: member.entry.hexString)
                if let receiver = self.receiver { try #require(try receiver.receive(descriptor)) }
                self.file = descriptor
            } else {
                let text = try #require(String(data: data, encoding: .utf8))
                try self.chat.receive(sender: member.entry.hexString, identity: g.identity(for: member), text: text, attachment: nil)
            }
        }
        media.event = { [weak self] event in
            guard let self else { return }
            if case .failed(let e) = event { self.error = e }
            if case .disconnected = event { self.error = ClientFailure(.voiceDisconnected) }
        }
        g.start()
        refreshTrustPeriodically()
    }

    func refreshTrustPeriodically() {
        refresh = Task { [weak self] in
            do {
                while !Task.isCancelled {
                    try await Task.sleep(for: .seconds(20))
                    try await self?.renewTrust()
                }
            } catch { if !Task.isCancelled { self?.error = error } }
        }
    }

    var receiver: RoomAttachmentController?
    var feed: AttachmentEventSubscription?
    var fullRound: String?
    func connect() async throws {
        let g = try #require(group)
        try await media.connectSignal(api: api, admission: g.admission)
        try media.update(g)
        if n > 1 {
            let cache = AttachmentCache(directory: fixture.dir.appending(path: "receive-\(n)"))
            let controller = RoomAttachmentController(cache: cache)
            bind(controller, to: g)
            receiver = controller
        } else if n == 1 {
            let transport = AttachmentTransport(api: api, admission: g.admission)
            let stream = transport.events()
            feed = stream
            var iterator = stream.events.makeAsyncIterator()
            let first = try await iterator.next()
            try #require((first ?? 0) > 0)
        }
    }

    func publishVoice() async throws {
        let room = media.room
        let track = await LocalAudioTrack.createTrack(options: .noProcessing)
        try await track.mute()
        let measured = fixture.extended
        if measured { await track.set(reportStatistics: true) }
        let defaults = LiveKitCallMedia.publishOptions
        let dtx = fixture.has("dtx-on") || (!fixture.has("dtx-off") && defaults.dtx)
        let options = dtx == defaults.dtx ? defaults : AudioPublishOptions(encoding: defaults.encoding, dtx: dtx, red: defaults.red)
        if measured { print("Preparing measured publisher", n) }
        let publication: LocalTrackPublication
        do {
            publication = try await room.localParticipant.publish(audioTrack: track, options: options)
        } catch {
            if measured { print("Measured publish failed", n, "code", (error as NSError).code) }
            throw error
        }
        if measured { print("Published measured track", n) }
        let manager = try #require(room.e2eeManager)
        let me = try #require(room.localParticipant.identity)
        let prepared = await manager.chirpPrepareLocalTrack(publication, identity: me)
        try #require(publication.encryptionType == .gcm && prepared)
        try await publication.unmute()
        try media.authorizePreparedMicrophone(publication)
    }

    @discardableResult func listen(_ sender: Int, _ sink: ProbeAudioSink) async throws -> String {
        let bytes = try await fixture.get("out-entry-\(sender)")
        let alias = try #require(group?.members.first { $0.entry == bytes }?.alias)
        try await listen(alias: alias, sink)
        return alias
    }

    func listen(alias: String, _ sink: ProbeAudioSink) async throws {
        let id = Participant.Identity(from: alias)
        func publication() -> TrackPublication? { media.room.remoteParticipants[id]?.trackPublications.values.first }
        try await until("encrypted subscription \(n)") {
            try check()
            return publication()?.track is RemoteAudioTrack
        }
        let pub = try #require(publication())
        try #require(pub.encryptionType == .gcm)
        let track = try #require(pub.track as? RemoteAudioTrack)
        track.add(audioRenderer: sink)
    }

    func permit() throws {
        try check()
        guard group?.permitted == true else { throw ClientFailure(.groupStateChanged) }
    }

    func send(_ text: String) async throws {
        try await submitChat(text).value
    }

    private func submitChat(_ text: String, descriptor: AttachmentDescriptor? = nil) throws -> Task<Void, Error> {
        try permit()
        let g = try #require(group), round = try #require(g.active)
        if descriptor == nil { chat.setDraft(text, entryID: g.admission.entryID) }
        let (id, packet) = try chat.prepare(core: g.core, file: descriptor)
        return Task {
            _ = try await api.group(g.admission, "chat", round: round, fields: ["data": .bytes(packet)])
            chat.finish(id, succeeded: true)
        }
    }

    func stop() async {
        receiver?.end()
        feed?.cancel()
        refresh?.cancel()
        media.invalidate()
        group?.stop()
        chat.end()
        file = nil
        await media.stop()
        api.close()
    }
}

private extension Peer {
    func visitForPresenceCheck() async throws {
        let room = try await fixture.text("out-cue-room")
        let entry = try await api.reserve(room: room, password: "")
        let currentTrust = try await authorization()
        var session: GroupSession? = try makeGroup(entry, trust: currentTrust)
        session?.start()
        _ = try await fixture.get("out-cue-heard")
        try await until("visitor has an active permit", seconds: 5) { session?.permitted == true }
        // Drop the last owner with the event stream, heartbeat and renewal live.
        // The other peer must observe departure without an explicit leave request.
        weak let visitor = session
        session = nil
        try await until("active visitor released", seconds: 5) { visitor == nil }
        print("PASS active session released without explicit stop")
    }

    func checkCallAndPresence() async throws {
        let rooms = try await LobbyRoom.rooms(api.post("/state"))
        let open = try #require(rooms.first { !$0.passwordRequired })
        let entry = try await api.reserve(room: open.id, password: "")
        let currentTrust = try await authorization()
        let session = try makeGroup(entry, trust: currentTrust)
        let audio = LiveKitCallMedia(preset: .appleOnly)
        let cache = AttachmentCache(directory: fixture.dir.appending(path: "solo-cache"))
        let cues = RoomCueProbe()
        let call = CallController(media: audio, cache: cache, sounds: cues.player())
        audio.event = { [weak call] event in call?.event(event) }
        var failure: ClientFailure?
        call.onEnd = { failure = $0 }
        call.start(session, openMicrophone: false)
        do {
            try await until("production call") {
                if let failure { throw failure }
                return call.isConnected
            }
            try await until("confirmed entry cue") { !cues.events.isEmpty }
            try #require(call.isMuted && call.members.count == 1 && !call.canSendAttachment)
            guard case let .current(solo, seconds) = call.rotationStatus else { throw MLSError.rejected }
            try #require(solo.number == 1 && solo.members == 1 && solo.reason == .initial && seconds > 0)
            call.setChatDraft("solo", entryID: entry.entryID)
            try #require(call.sendChat(to: call.chatAudience))
            try await until("production chat") {
                if let failure { throw failure }
                return call.chat.messages.first?.delivery == .sent
            }
            try fixture.put("out-cue-room", Data(open.id.utf8))
            try await until("peer entry cue") {
                if let failure { throw failure }
                return cues.events.count >= 2
            }
            try #require(call.isConnected && session.entries.count == 2 && cues.events == [.joined, .joined])
            guard case let .current(joined, _) = call.rotationStatus else { throw MLSError.rejected }
            try #require(joined.number == 1 && joined.members == 2 && joined.reason == .membership)
            try fixture.put("out-cue-heard")
            try await until("peer departure cue") {
                if let failure { throw failure }
                return cues.events.count >= 3
            }
            try #require(call.isConnected && session.entries.count == 1)
        } catch { call.leave(); await call.cleanup?.value; throw error }
        call.leave()
        await call.cleanup?.value
        try #require(session.stopped && call.chat.messages.isEmpty && !call.isConnected)
        try #require(call.rotationStatus == .unavailable && session.rotationStatus == .unavailable)
        try #require(cues.events == [.joined, .joined, .left])
        print("PASS production call, confirmed entry and departure cues, muted entry, chat, silent local leave and cleanup")
    }

    func authorizeTransfer() async throws {
        try await until("transfer permit", seconds: 3) { try check(); return group?.permitted == true }
    }

    func bind(_ controller: RoomAttachmentController, to g: GroupSession,
              beforeTransfer: @escaping @MainActor @Sendable () async throws -> Void = {}) {
        controller.begin(login: api, admission: g.admission, authorize: {
            try await beforeTransfer()
            try await self.authorizeTransfer()
        }, audience: {
            try self.permit()
            return try AttachmentAudience(groupID: #require(g.active), context: #require(g.audience))
        }, announce: { makeDescriptor in
            var descriptor = try makeDescriptor()
            defer { descriptor.clearKey() }
            try #require(g.audience == descriptor.info.audience)
            return try self.submitChat("", descriptor: descriptor)
        })
    }

    func upload() async throws {
        let g = try #require(group)
        let controller = RoomAttachmentController(cache: AttachmentCache(directory: fixture.dir.appending(path: "send-cache")))
        bind(controller, to: g)
        defer { controller.end() }
        let source = fixture.dir.appending(path: "payload.bin")
        try await Task.detached {
            try Data().write(to: source)
            let f = try FileHandle(forWritingTo: source)
            defer { try? f.close() }
            for i in 0..<400 { try f.write(contentsOf: Data(repeating: UInt8(truncatingIfNeeded: i), count: 262144)) }
        }.value
        let selection = try AttachmentSelection(revision: controller.selectionRevision, audience: #require(g.audience))
        try #require(controller.send(source: source, selection: selection))
        try await until("upload and nine receipts", seconds: 420) {
            try check()
            if let e = controller.error { throw e }
            guard let state = controller.states.values.first else { return false }
            return state.remoteState == .delivered && state.delivery == AttachmentDelivery(pending: 0, received: 9, skipped: 0)
        }
        print("PASS 100 MiB SHA-384, catalog/state/events, 9 verified receipts")
    }

    func download() async throws {
        try await until("room file descriptor", seconds: 120) { try check(); return file != nil }
        let descriptor = try #require(file), info = descriptor.info
        try #require(info.size == 104857600 && info.digest.count == 96)
        if let receiver {
            try await until("automatic verified download", seconds: 420) {
                try check()
                if let error = receiver.error { throw error }
                return receiver.states[info.id]?.cached == true
            }
            let folder = fixture.dir.appending(path: "export-\(n)")
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
            defer { try? FileManager.default.removeItem(at: folder) }
            await receiver.export(info, to: folder)
            if let error = receiver.error { throw error }
            let saved = folder.appending(path: info.name), source = fixture.dir.appending(path: "payload.bin")
            let equal = await Task.detached { FileManager.default.contentsEqual(atPath: saved.path, andPath: source.path) }.value
            try #require(equal)
            return
        }
        let cache = AttachmentCache(directory: fixture.dir.appending(path: "receive-\(n)"))
        let lease = try cache.begin()
        let transport = try AttachmentTransport(api: api, admission: #require(group).admission)
        defer { cache.end(lease); transport.close() }
        try lease.register(info, key: descriptor.key)
        let auth: @Sendable () async throws -> Void = { try await self.authorizeTransfer() }
        var retained: UInt64 = 0
        if n == 1 {
            // Stop on a 64 KiB boundary inside a network chunk, keeping only the
            // encrypted prefix. The next download must use a non-zero Range.
            await transport.bandwidth.update(.constrained)
            let task = Task {
                try await transport.download(info, lease: lease, authorize: auth) { progress in
                    if progress * Double(info.ciphertextSize) >= 1114112 {
                        withUnsafeCurrentTask { $0?.cancel() }
                    }
                }
            }
            do { try await task.value; throw Timeout(step: "download did not stop") }
            catch is CancellationError {}
            let f = try FileHandle(forReadingFrom: lease.partialURL(info.id))
            retained = try f.seekToEnd()
            try f.close()
            try #require(retained == 1114112)
            await transport.bandwidth.update(.normal)
        }
        let initial = Mutex<Double?>(nil)
        try await transport.download(info, lease: lease, authorize: auth) { progress in
            initial.withLock { if $0 == nil { $0 = progress } }
        }
        let resumed = initial.withLock { $0 }
        try #require(resumed == Double(retained) / Double(info.ciphertextSize))
        try await Task.detached {
            var i = 0
            try AttachmentCrypto.decrypt(info: info, lease: lease) { plain in
                guard plain == Data(repeating: UInt8(truncatingIfNeeded: i), count: 262144) else { throw MLSError.rejected }
                i += 1
            }
            guard i == 400 else { throw MLSError.invalid }
        }.value
        _ = try await transport.received(info)
        if n == 1 { print("PASS iOS Range resumed at", retained, "bytes, full 100 MiB plaintext verified") }
    }
}

// A decoder can still produce PCM for a locally muted track. Check the actual
// WebRTC playout gain, off the main actor, after subscription and mix updates.
@MainActor private func requireGain(_ expected: Double, for alias: String, in media: LiveKitCallMedia) async throws {
    let deadline = ContinuousClock.now + .seconds(5)
    let id = Participant.Identity(from: alias)
    while ContinuousClock.now < deadline {
        if let track = media.room.remoteParticipants[id]?.trackPublications.values
            .first(where: { $0.source == .microphone })?.track as? RemoteAudioTrack,
           try await CallAudioQueue.perform({ track.volume }) == expected { return }
        try await Task.sleep(for: .milliseconds(30))
    }
    throw Timeout(step: "remote playback gain \(expected)")
}

// Prime the silent room output on an offline device. The SDK's capture,
// network tracks and decoded audio still run through the live room.
@MainActor private final class ManualRoomOutput: RoomAudioPlaying {
    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private let silence: AVAudioPCMBuffer
    private let rendered: AVAudioPCMBuffer
    var numberOfLoops = 0
    var isPlaying: Bool { engine.isRunning && node.isPlaying }

    init() throws {
        guard let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1),
              let silence = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480),
              let rendered = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480) else { throw MLSError.invalid }
        self.silence = silence
        self.rendered = rendered
        silence.frameLength = silence.frameCapacity
        silence.floatChannelData?[0].update(repeating: 0, count: Int(silence.frameLength))
        // Accessing the main mixer first would implicitly open the system device.
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: silence.frameLength)
        engine.attach(node)
        try engine.connectNode(node, to: engine.mainMixerNode, format: format)
    }

    func play() -> Bool {
        do {
            if !engine.isRunning {
                try engine.start()
                node.scheduleBuffer(silence, at: nil, options: numberOfLoops == -1 ? .loops : [], completionHandler: nil)
            }
            try node.playAudio()
            return try engine.renderOffline(silence.frameLength, to: rendered) == .success && isPlaying
        } catch { return false }
    }
    func pause() { node.pause() }
    func stop() { node.stop(); engine.stop() }
    func setOutputDeviceID(_ id: String?) {}
}

#if os(macOS)
@MainActor private func checkContentAcrossAddition(_ peers: [Peer], admit: () async throws -> GroupSession) async throws -> GroupSession {
    let a = peers[0], recipients = peers[1...2], d = peers[3]
    let ga = try #require(a.group), old = try #require(ga.active)
    let dir = a.fixture.dir
    let files = RoomAttachmentController(cache: AttachmentCache(directory: dir.appending(path: "cutover-sender")))
    var committed = false
    a.bind(files, to: ga) { [weak files] in
        if let progress = files?.states.values.first?.progress, progress > 0 && progress < 1 {
            try await until("release the second upload chunk") { committed }
        }
    }
    defer { files.end() }
    for p in recipients {
        let controller = RoomAttachmentController(cache: AttachmentCache(directory: dir.appending(path: "cutover-receive-\(p.n)")))
        p.bind(controller, to: try #require(p.group))
        p.receiver = controller
    }
    defer { for p in recipients { p.receiver?.end(); p.receiver = nil } }
    let source = dir.appending(path: "cutover.bin")
    try Data(repeating: 42, count: AttachmentTransport.chunkBytes + 512).write(to: source)
    let selection = try AttachmentSelection(revision: files.selectionRevision, audience: #require(ga.audience))
    try #require(files.send(source: source, selection: selection))
    try await until("original recipients have the descriptor and the first chunk is uploaded") {
        if let error = files.error { throw error }
        for p in recipients { try p.check() }
        return recipients.allSatisfy { $0.file != nil } && files.states.values.contains { $0.progress > 0 && $0.progress < 1 }
    }
    let info = try #require(recipients.first?.file?.info)
    let sender = AttachmentTransport(api: a.api, admission: ga.admission)
    defer { sender.close() }
    try #require(try await sender.status(info).uploaded_chunks == 1)
    try await a.send("before file cutover")
    try await until("old-roster text") { recipients.allSatisfy { $0.chat.messages.contains { $0.text == "before file cutover" } } }
    let late = try ga.core.sealText("sealed before admission")
    let gd = try await admit()
    try #require(ga.active != old && gd.active == ga.active)
    let pending = try await sender.status(info)
    try #require(pending.uploaded_chunks == 1 && !pending.state.isUploaded)
    committed = true
    try await denied { _ = try await a.api.group(ga.admission, "chat", round: old, fields: ["data": .bytes(late)]) }
    #expect(throws: MLSError.self) { try gd.core.openChat(late, from: ga.admission.entry) }
    try await a.send("after file cutover")
    try await until("new-roster text and exactly two verified file receipts") {
        if let error = files.error { throw error }
        for p in peers {
            try p.check()
            if let error = p.receiver?.error { throw error }
        }
        return d.chat.messages.contains { $0.text == "after file cutover" && $0.delivery == .received }
            && files.states[info.id]?.delivery == AttachmentDelivery(pending: 0, received: 2, skipped: 0)
    }
    for p in recipients {
        let folder = dir.appending(path: "cutover-export-\(p.n)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        try #require(await p.receiver?.export(info, to: folder) == true)
        try #require(FileManager.default.contentsEqual(atPath: source.path, andPath: folder.appending(path: info.name).path))
    }
    let visitor = AttachmentTransport(api: d.api, admission: gd.admission)
    defer { visitor.close() }
    try #require(d.file == nil && !d.chat.messages.contains { $0.text == "before file cutover" })
    let catalog = try await visitor.catalog()
    try #require(!catalog.attachments.contains { $0.id == info.id })
    let fields: [String: CBOR] = ["id": .text(info.id)]
    for (op, extra) in [("state", fields), ("ticket", fields.merging(["method": .text("GET")]) { _, v in v }),
                        ("received", fields.merging(["sha384": .text(info.digest)]) { _, v in v })] {
        do {
            _ = try await d.api.post("/files/" + op, gd.admission.fields.merging(extra) { _, v in v })
            Issue.record("Visitor gained access to the old attachment")
        } catch let error as ClientFailure { try #require(error.httpStatus == 404) }
    }
    print("PASS chat and two-chunk Apple upload across live 3->4, both original recipients verified, visitor denied")
    return gd
}

#endif

private final class EngineStartsAndStops: AudioEngineObserver, @unchecked Sendable {
    var next: (any AudioEngineObserver)?
    let changes = Mutex(0)
    func engineWillStart(_ engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool) -> Int {
        changes.withLock { $0 += 1 }
        return next?.engineWillStart(engine, isPlayoutEnabled: isPlayoutEnabled, isRecordingEnabled: isRecordingEnabled) ?? 0
    }
    func engineDidStop(_ engine: AVAudioEngine, isPlayoutEnabled: Bool, isRecordingEnabled: Bool) -> Int {
        changes.withLock { $0 += 1 }
        return next?.engineDidStop(engine, isPlayoutEnabled: isPlayoutEnabled, isRecordingEnabled: isRecordingEnabled) ?? 0
    }
}

/// Four real signal connections. Hold each new connection after the group
/// decision to exercise the committed roster before its relay alias exists.
#if os(macOS)
@MainActor private func checkAdditionMedia(_ originals: [Peer], room: String) async throws {
    let peers = originals.prefix(4).map { original in
        let media = LiveKitCallMedia(preset: .appleOnly, makeOutputPlayer: { try ManualRoomOutput() })
        let p = Peer(original.n, original.api, original.local, media: media)
        p.friends = original.friends
        return p
    }
    let a = peers[0], b = peers[1], c = peers[2], d = peers[3]
    let engine = EngineStartsAndStops(), audio = AudioManager.shared
    audio.set(engineObservers: [engine, audio.mixer])
    defer { audio.set(engineObservers: [audio.mixer]) }
    func admit(_ p: Peer, _ count: Int) async throws -> GroupSession {
        try await p.join(room)
        try await until("committed roster with visitor offline") {
            for peer in peers.prefix(count) { try peer.check() }
            return peers.prefix(count).allSatisfy { $0.group?.permitted == true && $0.group?.entries.count == count }
        }
        let group = try #require(p.group)
        try #require(a.group?.activeMembers.first { $0.entry == group.admission.entry }?.alias == nil)
        return group
    }
    func signal(_ p: Peer, _ group: GroupSession) async throws {
        try await p.media.connectSignal(api: p.api, admission: group.admission)
        try p.media.update(group)
    }
    let ga = try await admit(a, 1)
    let activation = VoiceActivationControl(settings: .init(enabled: true, thresholdDBFS: -65))
    a.media.setVoiceActivation(activation)
    try await a.media.connect(api: a.api, admission: ga.admission)
    try a.media.update(ga)
    try await until("silent solo audio output ready") { a.media.isAudioReady }
    try #require(a.media.room.localParticipant.trackPublications.isEmpty)
    let alias = try #require(a.media.room.localParticipant.identity)
    let tone = try syntheticVoice(lead: .milliseconds(100))
    defer { tone.cancel() }
    try await a.publishVoice()
    let sender = try #require(a.media.room.localParticipant.trackPublications.values.first as? LocalTrackPublication)
    let track = try #require(sender.track as? LocalAudioTrack)
    await track.set(reportStatistics: true)
    func sent() -> UInt64 { track.statistics?.outboundRtpStream.first?.packetsSent ?? 0 }
    try await until("solo capture and RTP") { sent() > 0 && activation.reading.isProcessing }
    let packets = sent(), solo = engine.changes.withLock { $0 }
    let processor = try #require(audio.capturePostProcessingDelegate as? CaptureAudioProcessor)
    let gb = try await admit(b, 2)
    try await until("original sender on the two-person grant") { sent() > packets }
    try #require(ga.permitted && a.media.isAudioReady && sender.track === track && !sender.isMuted)
    try #require(engine.changes.withLock { $0 } == solo && audio.capturePostProcessingDelegate as? CaptureAudioProcessor === processor)
    try await signal(b, gb)
    let sink = ProbeAudioSink(threshold: 0.004, frequency: 528)
    try await b.listen(alias: alias.stringValue, sink)
    try await until("B hears A") { sink.voicedBuffers > 20 }
    let gc = try await admit(c, 3)
    try await signal(c, gc)
    let members = gc.activeMembers.map { CallMember($0, identity: gc.identity(for: $0), participants: []) }
    var mix = CallPlayback()
    mix.setVolume(65, for: ga.admission.entryID, in: members)
    c.media.setPlayback(mix)
    try await requireGain(0.65, for: alias.stringValue, in: c.media)
    mix.listening = false
    c.media.setPlayback(mix)
    try await requireGain(0, for: alias.stringValue, in: c.media)
    let listeners = try [b,c].map { try #require($0.media.room.remoteParticipants[alias]?.trackPublications[sender.sid]) }
    let tracks = try listeners.map { try #require($0.track as? RemoteAudioTrack) }
    let starts = engine.changes.withLock { $0 }
    func route() async throws -> [String] {
        try await CallAudioQueue.perform { [AudioManager.shared.inputDevice.deviceId, AudioManager.shared.outputDevice.deviceId] }
    }
    let previousRoute = try await route()
    let priorUpdate = gc.changed
    var resumedAtSwitch = false
    gc.changed = { [weak gc] in
        try priorUpdate()
        if !resumedAtSwitch, gc?.entries.count == 4, gc?.permitted == false {
            resumedAtSwitch = true
            mix.listening = true
            c.media.setPlayback(mix)
        }
    }
    let gd = try await checkContentAcrossAddition(peers) { try await admit(d, 4) }
    try #require(resumedAtSwitch && b.media.room.localParticipant.trackPublications.isEmpty)
    try await requireGain(0.65, for: alias.stringValue, in: c.media)
    let before = sink.voicedBuffers
    try await until("A to B and C without D's alias") {
        sink.voicedBuffers > before + 20 && c.media.lastAuthenticatedVoiceNS(for: alias.stringValue) != nil
    }
    try #require(a.media.room.localParticipant.trackPublications[sender.sid] === sender && sender.track === track && !sender.isMuted)
    for (i, p) in [b,c].enumerated() {
        let pub = p.media.room.remoteParticipants[alias]?.trackPublications[sender.sid]
        try #require(pub === listeners[i] && pub?.track === tracks[i] && pub?.isSubscribed == true)
    }
    try #require(activation.settings == VoiceActivationSettings(enabled: true, thresholdDBFS: -65))
    try #require(audio.capturePostProcessingDelegate as? CaptureAudioProcessor === processor && engine.changes.withLock { $0 } == starts)
    try #require(try await route() == previousRoute)
    try await signal(d, gd)
    let newcomer = ProbeAudioSink(threshold: 0.004, frequency: 528)
    try await d.listen(alias: alias.stringValue, newcomer)
    try await until("muted visitor receives authenticated voice") {
        newcomer.voicedBuffers > 20 && d.media.lastAuthenticatedVoiceNS(for: alias.stringValue) != nil
    }
    try #require(d.media.room.localParticipant.trackPublications.isEmpty)
    try #require(sender.track === track && !sender.isMuted && a.media.isAudioReady && engine.changes.withLock { $0 } == starts)
    for (i, p) in [b,c].enumerated() {
        try #require(p.media.room.remoteParticipants[alias]?.trackPublications[sender.sid]?.track === tracks[i])
    }
    try await requireGain(0.65, for: alias.stringValue, in: c.media)
    gc.changed = priorUpdate
    for (i, p) in peers.enumerated().reversed() {
        p.refresh?.cancel()
        try #require(try await p.group?.withdraw().value == .admission)
        await p.media.stop()
        try await until("survivors rebuild") {
            peers.prefix(i).allSatisfy { $0.group?.entries.count == i && $0.group?.permitted == true }
        }
    }
    print("PASS 1->2 solo capture and RTP, 3->4 original tracks, gain and route, zero engine restarts through visitor playback")
}
#endif

// A and B keep their original tunnels, room entries and audio tracks throughout.
// Remove only this listener's subscription. Exercise the same recovery
// action as the member panel, leaving the sender and the other listener live.
@MainActor private func checkAudioRetry(_ call: CallController, media: LiveKitCallMedia,
                                        alias: String, id: String) async throws {
    let identity = Participant.Identity(from: alias)
    let remote = try #require(media.room.remoteParticipants[identity])
    let microphone = try #require(remote.trackPublications.values.first { $0.source == .microphone } as? RemoteTrackPublication)
    let previous = try #require(microphone.track)
    try await microphone.set(subscribed: false)
    try await until("only the missing track is marked", seconds: 12) {
        call.delayedAudioMembers.map(\.id) == [id]
    }
    try #require(call.isConnected && call.chat.isReady && call.isMuted)
    let last = media.lastAuthenticatedVoiceNS(for: alias) ?? 0
    call.retryAudio(for: id)
    try await until("the replacement track plays authenticated audio", seconds: 12) {
        guard microphone.track !== previous,
              let sample = call.receivedTracks(for: id).first(where: { $0.id == microphone.sid.stringValue }),
              let stamp = sample.lastAuthenticatedNS else { return false }
        return sample.playable && sample.subscribed && stamp > last
    }
    try #require(call.isConnected && call.chat.isReady && call.isMuted && call.delayedAudioMembers.isEmpty)
    print("PASS targeted audio retry restored the live subscription without leaving the call")
}

// Only B has not applied C's trust record. C uses the normal call controller.
@MainActor private func checkThreePeers(_ peers: [Peer], room: String) async throws {
    let f = Fixture(), main = peers[0]
    let attempts = 7
    if main.n == 1 {
        weak var previous: GroupSession?
        for i in 0..<attempts {
            try await until("previous call released", seconds: 5) { previous == nil }
            _ = try await f.get("out-join-\(i)")
            let currentTrust = try await main.authorization()
            let entry = try await main.api.reserve(room: room, password: "room pass")
            let g = try main.makeGroup(entry, trust: currentTrust)
            let media = LiveKitCallMedia(preset: .appleOnly)
            let cues = RoomCueProbe()
            let call = CallController(media: media,
                                      cache: AttachmentCache(directory: f.dir.appending(path: "trio-cache")), sounds: cues.player())
            media.event = { [weak call] in call?.event($0) }
            var ended: ClientFailure?
            call.onEnd = { ended = $0 }
            call.start(g, openMicrophone: false)
            if i == 0 {
                main.group = g
                try await until("C is talking before verifying B") {
                    if let ended { throw ended }
                    return call.isConnected && g.entries.count == 3 && g.security.level == .limited
                }
                try #require(g.security.mine.count { $0.status == .waiting } == 1 && call.canSendAttachment)
                call.setChatDraft("before verification", entryID: entry.entryID)
                try #require(call.sendChat(to: call.chatAudience))
                try f.put("out-c-limited")
                _ = try await f.get("out-verify-b-c")
                try await main.pair(with: 2, repeatInRoom: true)
                try await until("C sees mutual verification") { g.security.level == .verified }
                main.group = nil
            }
            try await until("C ready") {
                if let ended { throw ended }
                return call.isConnected && g.entries.count == 3
            }
            try await until("one entry cue") { cues.events.contains(.joined) }
            try #require(cues.events.filter { $0 == .joined }.count == 1 && call.canSendAttachment)
            try #require(!call.chat.messages.contains { $0.text == "before-reservation" })
            if i == 0 {
                let sender = try await DeviceBundle(CBOR.decode(f.get("out-device-0")))
                let peer = try #require(g.activeMembers.first { $0.account == sender.account })
                let alias = try #require(peer.alias), id = peer.entry.hexString
                let member = try #require(call.members.first { $0.id == id })
                try await requireGain(1, for: alias, in: media)
                let participantID = Participant.Identity(from: alias)
                try await until("member reception sample on the live microphone", seconds: 10) {
                    guard let remote = media.room.remoteParticipants[participantID],
                          let mic = remote.trackPublications.values.first(where: { $0.source == .microphone }),
                          let sample = call.receivedTracks(for: id).first(where: { $0.id == mic.sid.stringValue }),
                          let received = sample.packetsReceived, let current = mic.track?.statistics?.inboundRtpStream.first?.packetsReceived,
                          let authenticated = sample.lastAuthenticatedNS, let last = media.lastAuthenticatedVoiceNS(for: alias)
                    else { return false }
                    return sample.subscribed && received > 0 && received <= current && authenticated <= last
                }
                call.setMemberVolume(175, for: id)
                try await requireGain(1.75, for: alias, in: media)
                try await checkAudioRetry(call, media: media, alias: alias, id: id)
                try await requireGain(1.75, for: alias, in: media)
                call.setMemberVolume(0, for: id)
                try await requireGain(0, for: alias, in: media)
                call.toggleListening()
                try #require(call.receivedTracks(for: id).isEmpty)
                print("PASS local reception sample matches the live microphone and clears on pause")
                let muted = try #require(call.playback.volume(for: member))
                call.setMemberVolume(muted.muteTogglePercent, for: id)
                try await requireGain(0, for: alias, in: media)
                call.toggleListening()
                try await requireGain(1.75, for: alias, in: media)
                call.setMemberVolume(100, for: id)
                try await requireGain(1, for: alias, in: media)
                try #require(call.isMuted && call.listening && call.isConnected)
                print("PASS local member gain, mute, room pause, restore and reset on a live track")
            }
            try await until("C receives new-round text") { call.chat.messages.contains { $0.text == "three-\(i)" } }
            _ = try await f.get("out-b-received-\(i)")
            if i == attempts - 1 {
                // Cancel the event stream first. The relay must revoke this
                // entry and close its media connection without a leave request.
                let voice = try #require(media.room.e2eeManager?.options?.encodedAudio)
                try #require(!voice.isRetired)
                let forward = media.event
                var retiredAtDisconnect = false
                media.event = { event in
                    if case .disconnected = event { retiredAtDisconnect = voice.isRetired }
                    forward(event)
                }
                g.stop()
                try f.put("out-stream-closed")
                try await until("lost stream closes C's media") { ended != nil }
                try #require(ended == ClientFailure(.voiceDisconnected))
                try #require(retiredAtDisconnect)
                _ = try await f.get("out-recovered")
            } else {
                call.leave()
                try #require(ended == nil)
            }
            await call.cleanup?.value
            try #require(g.stopped && !g.permitted && call.chat.messages.isEmpty && !call.hasSession)
            previous = g
        }
        try await until("last call released", seconds: 5) { previous == nil }
        _ = try await f.get("out-trio-done")
        print("PASS production three-member calls released after six normal leaves and one events-only cancellation")
        return
    }

    let pair = peers.prefix(2).map { original in
        let p = Peer(original.n, original.api, original.local)
        p.friends = original.friends
        return p
    }
    let a = pair[0], b = pair[1]
    let c = try await DeviceBundle(CBOR.decode(f.get("out-device-1")))
    b.withheld = [try b.api.native.verify(c).id]
    for p in pair { try await p.join(room) }
    let ga = try #require(a.group), gb = try #require(b.group)
    let updateB = gb.changed
    var pausedAt: ContinuousClock.Instant?
    var pause: Duration?
    gb.changed = { [weak gb] in
        try updateB()
        guard let gb else { return }
        if !gb.permitted && pausedAt == nil { pausedAt = .now }
        if gb.permitted, let start = pausedAt {
            pause = start.duration(to: .now)
            pausedAt = nil
        }
    }
    func ready(_ count: Int) async throws {
        try await until("same verified round for \(count)") {
            try a.check(); try b.check()
            return ga.active == gb.active && [ga, gb].allSatisfy { $0.permitted && $0.entries.count == count }
        }
    }
    func exchange(_ label: String) async throws {
        try await a.send(label)
        try await b.send("reply-" + label)
        try await until("two-way text " + label) {
            try a.check(); try b.check()
            return b.chat.messages.contains { $0.text == label && $0.delivery == .received }
                && a.chat.messages.contains { $0.text == "reply-" + label && $0.delivery == .received }
        }
    }
    try await ready(2)
    for p in pair {
        let g = try #require(p.group)
        try await p.media.connectSignal(api: p.api, admission: g.admission)
        try p.media.update(g)
    }
    try await until("two aliases") { gb.activeMembers.compactMap(\.alias).count == 2 }
    let alias = try #require(gb.members.first { $0.entry == ga.admission.entry }?.alias)
    let tone = try syntheticVoice()
    defer { tone.cancel() }
    try await a.publishVoice()
    let sink = ProbeAudioSink(threshold: 0.004, frequency: 528)
    try await b.listen(alias: alias, sink)
    try await until("initial audio") { sink.voicedBuffers > 25 }
    // A single PeerConnection can reuse an RTP receiver without a removal
    // callback. Require fresh authenticated audio on the replacement track.
    let remoteID = Participant.Identity(from: alias)
    let publication = try #require(b.media.room.remoteParticipants[remoteID]?.trackPublications.values.first as? RemoteTrackPublication)
    let previous = try #require(publication.track as? RemoteAudioTrack)
    previous.remove(audioRenderer: sink)
    try await publication.set(subscribed: false)
    try #require(publication.track == nil)
    try await Task.sleep(for: .seconds(1))
    let beforeResume = sink.voicedBuffers
    let lastFrame = b.media.lastAuthenticatedVoiceNS(for: alias) ?? 0
    try await publication.set(subscribed: true)
    try await b.listen(alias: alias, sink)
    try #require(publication.track !== previous)
    try await until("authenticated audio after resubscription") {
        try b.check()
        return sink.voicedBuffers > beforeResume + 25 && (b.media.lastAuthenticatedVoiceNS(for: alias) ?? 0) > lastFrame
    }
    print("PASS single connection receives authenticated voice after resubscription")
    // Reuse the sender and the replacement receiver. Wait for the remote
    // mute notification so a locally queued toggle cannot satisfy the check.
    let microphone = try #require(a.media.room.localParticipant.trackPublications.values.first as? LocalTrackPublication)
    for _ in 0..<3 {
        try await microphone.mute()
        try await until("remote microphone muted") { publication.isMuted }
        let frames = sink.voicedBuffers
        let timestamp = try #require(b.media.lastAuthenticatedVoiceNS(for: alias))
        try await microphone.unmute()
        try await until("authenticated audio after local unmute") {
            try a.check(); try b.check()
            return !publication.isMuted && sink.voicedBuffers > frames + 25 &&
                (b.media.lastAuthenticatedVoiceNS(for: alias) ?? 0) > timestamp
        }
    }
    print("PASS three microphone mute cycles with authenticated playback")
    try await exchange("before")
    for i in 0..<attempts {
        let before = try #require(ga.active)
        if i == 0 {
            try await a.send("before-reservation")
            try await until("B receives the pre-reservation message") {
                b.chat.messages.contains { $0.text == "before-reservation" && $0.delivery == .received }
            }
            try f.put("out-join-0")
            _ = try await f.get("out-c-limited")
            try await until("A sees B and C still need to verify") {
                ga.security.others.first?.status == .incomplete && gb.security.mine.contains { $0.status == .checkDevice }
            }
            try #require(ga.security.mine.allSatisfy { $0.status == .complete })
            for p in pair {
                let g = try #require(p.group)
                try #require(g.permitted && g.active != before && g.members.count == 3 && g.audience != nil && p.chat.isReady)
                try await until("C's unverified text is readable") { p.chat.messages.last?.text == "before verification" }
            }
            var fields = ga.admission.fields
            fields["id"] = .text(String(repeating: "1", count: 32))
            var reserve = fields
            reserve["round"] = .text(try #require(ga.active))
            reserve["size"] = .uint(32)
            reserve["sha384"] = .text(String(repeating: "2", count: 96))
            try await a.api.post("/files/reserve", reserve)
            try await a.api.post("/files/cancel", fields)
            let frames = sink.voicedBuffers
            try await until("A and B keep talking during verification") { sink.voicedBuffers > frames + 25 }
            try #require(ga.permitted && gb.permitted)
            try f.put("out-verify-b-c")
            try await b.pair(with: 1, repeatInRoom: true)
            b.withheld.removeAll()
            try await b.renewTrust()
        } else {
            // Keep the preceding zero-grace departure outside the one-second
            // pre-join measurement window. Its recovery is checked separately.
            try await Task.sleep(for: .milliseconds(1100))
            pause = nil
            try f.put("out-join-\(i)")
        }
        try await ready(3)
        let three = try #require(ga.active)
        let threeSession = try #require(ga.audience?.session)
        try #require(three != before && a.media.isConnected && b.media.isConnected)
        try await until("three members verified") { ga.security.level == .verified && gb.security.level == .verified }
        let confirmation = try #require(ga.confirmation)
        for p in pair { p.fullRound = three; p.retired = false }
        let count = sink.voicedBuffers
        try await until("three-member audio") {
            sink.voicedBuffers > count + 20 && b.media.lastAuthenticatedVoiceNS(for: alias) != nil
        }
        if i > 0 {
            let activation = try #require(b.switches.last?.1)
            try await Task.sleep(until: activation + .milliseconds(1100), clock: .continuous)
            try #require(sink.lastSignalAt.map { $0 > activation } == true)
            try #require(pausedAt == nil)
            let duration = pause ?? .zero
            let gap = try sink.gap(around: activation, including: duration)
            print("Trusted join on existing tracks, send pause", duration, "maximum decoded tone gap", gap)
            try #require(gap < .milliseconds(100))
        }
        let stale = try gb.core.sealText("stale")
        try await a.send("three-\(i)")
        try await until("B receives the same message") { b.chat.messages.contains { $0.text == "three-\(i)" } }
        try f.put("out-b-received-\(i)")
        if i == attempts - 1 { _ = try await f.get("out-stream-closed") }
        try await ready(2)
        try #require(pair.allSatisfy { $0.retired && !$0.oldKeyAfterRemoval && $0.media.isConnected })
        try #require(ga.active != three && ga.graceUntil <= .now && gb.graceUntil <= .now)
        try #require(ga.confirmation != confirmation)
        try await denied { _ = try await a.api.permit(ga.admission, session: threeSession, round: three, boxes: .array([]), trustBoxes: .array([])) }
        try await denied { _ = try await b.api.group(gb.admission, "chat", round: three, fields: ["data": .bytes(stale)]) }
        #expect(throws: MLSError.self) { try ga.core.openChat(stale, from: gb.admission.entry) }
        let resumed = sink.voicedBuffers
        try await until("survivor audio") {
            sink.voicedBuffers > resumed + 25 && b.media.lastAuthenticatedVoiceNS(for: alias) != nil
        }
        try await exchange("after-\(i)")
        if i == 0 { print("PASS A, B and C exchange encrypted messages before and after verification") }
        print("PASS three to two", i, "zero grace, fresh key, encrypted voice and two-way text")
    }
    try f.put("out-recovered")
    for p in pair {
        try p.check()
        let g = try #require(p.group)
        g.stop()
        p.refresh?.cancel()
        try await p.api.post("/room/leave", g.admission.fields)
        await p.media.stop()
    }
    try f.put("out-trio-done")
}

// All three callers share one clock. Separate normal renewals (old lease
// still running) from the first grant after each scheduled activation.
// Observe every publication, including those between polls. An audible
// stream alone cannot demonstrate that the UI and send gate stayed usable.
@MainActor private final class RotationTrace {
    private let entries: [Data]
    private let audio: [String: RoomAudioStatus]?
    private let level: RoomSecurity.Level
    private var round: String
    private(set) var activations = [Instant]()
    private var interrupted = 0
    private var disruption: Instant?
    private var levelChanges = 0
    private var audioChanges = 0
    private var observing = true

    init(_ group: GroupSession) throws {
        entries = group.entries
        audio = group.memberAudio
        level = group.security.level
        round = try #require(group.active)
        try #require(group.permitted && (level == .verified || level == .limited))
        let changed = group.changed, securityChanged = group.securityChanged
        group.changed = { [weak self, weak group] in
            try changed()
            guard let self, observing, let group else { return }
            let permitted = group.permitted, same = group.entries == entries
            let current = group.security, reports = group.memberAudio
            let now = Instant.now
            if !permitted || !same || current.level != level {
                interrupted += 1
                if disruption == nil {
                    disruption = now
                    print("Measured status gap slot", entries.firstIndex(of: group.admission.entry) ?? -1,
                          "switches", activations.count, "since_switch_us", activations.last.map { us($0.duration(to: now)) } ?? -1,
                          "permitted", permitted, "same_roster", same, "level", current.level,
                          "completed_pairs", current.done, "reports", reports?.count ?? -1)
                }
            } else if let start = disruption {
                print("Measured status recovery slot", entries.firstIndex(of: group.admission.entry) ?? -1,
                      "observed_gap_us", us(start.duration(to: now)))
                disruption = nil
            }
            if let audio, !audio.isEmpty, reports != audio { audioChanges += 1 }
            if let next = group.active, next != round {
                if group.continuousFrom != round {
                    print("Measured discontinuous activation", activations.count + 1)
                    interrupted += 1
                }
                activations.append(.now)
                round = next
            }
        }
        group.securityChanged = { [weak self] level in
            if let self, observing { levelChanges += 1 }
            securityChanged(level)
        }
    }

    func finish(expected: Int) throws {
        observing = false
        print("Measured same roster", entries.count, "switches", activations.count, "interruptions", interrupted,
              "warnings or restores", levelChanges, "audio report changes", audioChanges)
        try #require(activations.count == expected && interrupted == 0 && levelChanges == 0 && audioChanges == 0)
    }
}

@MainActor private func rotationTraces(_ groups: [GroupSession]) async throws -> [RotationTrace] {
    try await until("all reports before scheduled rotation") {
        groups.allSatisfy { $0.permitted && $0.security.level == .verified }
    }
    return try groups.map(RotationTrace.init)
}

@MainActor private final class WaitingPermits {
    private var request: Instant?
    private var expiry: Instant?
    private var requests = 0
    private var grants = 0
    private var longest = Duration.zero
    private var remaining: Duration?
    private var firstGrants = [Duration]()
    private var missingAtSwitch = 0
    private(set) var switches = [Instant]()

    init(_ group: GroupSession) {
        expiry = group.lease
        #if DEBUG
        group.measureStage = { [weak self, weak group] stage in
            guard let self, let group else { return }
            let now = Instant.now
            switch stage {
            case "activated":
                // This hook runs before GroupSession clears the old lease.
                if (group.lease ?? now) <= now { missingAtSwitch += 1 }
                switches.append(now)
                expiry = nil
                request = nil
            case "request":
                requests += 1
                request = now
            case "grant":
                if let request {
                    grants += 1
                    longest = max(longest, request.duration(to: now))
                }
                if let expiry {
                    let left = now.duration(to: expiry)
                    remaining = min(remaining ?? left, left)
                } else if let activation = switches.last {
                    firstGrants.append(activation.duration(to: now))
                }
                expiry = group.lease
                request = nil
            default: break
            }
        }
        #endif
    }

    func report(_ index: Int, from start: Instant) {
        print("Measured waiting peer", index, "requests", requests, "completed", grants,
              "max request to grant us", us(longest), "min previous remaining us", remaining.map { String(us($0)) } ?? "missing",
              "missing at switch", missingAtSwitch, "activation us", switches.map { us(start.duration(to: $0)) },
              "first grant us", firstGrants.map(us))
    }

    var renewed: Bool { switches.count == 2 && firstGrants.count == 2 && (remaining ?? .zero) > .zero }
}

// Ordinary admission only. Three Mac endpoints share synthetic capture.
// Keep the simulator, barriers and caller traffic identical in the control.
@MainActor private func checkWaitingIsolation(_ originals: [Peer], room: String) async throws {
    let f = Fixture()
    let control = f.has("no-waiter")
    func copy(_ original: Peer) -> Peer {
        let p = Peer(original.n, original.api, original.local)
        p.friends = original.friends
        return p
    }
    if originals[0].n == 1 {
        for attempt in 0...1 {
            _ = try await f.get("out-wait-start-\(attempt)")
            if control {
                try f.put("out-wait-present-\(attempt)")
                _ = try await f.get("out-wait-end-\(attempt)")
                continue
            }
            let d = copy(originals[0])
            d.incompleteDirectory = true
            try await d.join(room)
            let g = try #require(d.group)
            let update = g.changed
            g.changed = { [weak g] in
                try update()
                guard let g else { throw CancellationError() }
                try #require(g.active == nil && g.media == nil && !g.permitted && g.audience == nil)
                try #require(g.members.allSatisfy { $0.alias == nil })
                try #require(g.requests.allSatisfy { $0.id == g.admission.entry })
            }
            try await until("waiting for three eligibility checks") {
                try d.check()
                return g.requests.first?.pairs.count { $0.waitingResult == .unavailable } == 3
            }
            try f.put("out-wait-present-\(attempt)")
            _ = try await f.get("out-wait-end-\(attempt)")
            try d.check()
            try #require(g.verificationTargets.isEmpty && g.requests.map(\.id) == [g.admission.entry])
            try #require(d.chat.messages.isEmpty && d.file == nil)
            d.refresh?.cancel()
            if attempt == 0 { try #require(try await g.withdraw().value == .reservation) }
            else { g.stop() }
        }
        _ = try await f.get("out-wait-done")
        return
    }

    let abc = originals.prefix(3).map(copy)
    var groups = [GroupSession]()
    for p in abc {
        try await p.join(room)
        groups.append(try #require(p.group))
        try await until("ordinary admission before waiting") {
            for p in abc { try p.check() }
            return groups.allSatisfy { $0.permitted && $0.entries.count == groups.count }
        }
    }
    for p in abc { try await p.connect() }
    try await until("three media aliases") { groups.allSatisfy { $0.activeMembers.compactMap(\.alias).count == 3 } }
    var paths = [(Peer, String, ProbeAudioSink)]()
    var microphones = [LocalTrackPublication]()
    for (sender, g) in zip(abc, groups) {
        try await sender.publishVoice()
        let mic = try #require(sender.media.room.localParticipant.trackPublications.values.first as? LocalTrackPublication)
        microphones.append(mic)
        g.localAudio = { RoomAudioStatus(microphone: !mic.isMuted, listening: true) }
        let alias = try #require(g.activeMembers.first { $0.entry == g.admission.entry }?.alias)
        for listener in abc where listener !== sender {
            // Keep both edges of the entire two-rotation interval, including
            // a gap that started before the reservation or ended after release.
            let sink = ProbeAudioSink(threshold: 0.004, frequency: 528, historyLimit: 32768)
            try await listener.listen(alias: alias, sink)
            paths.append((listener, alias, sink))
        }
    }
    // Once the mixer is running, queue only the synthetic input slightly
    // ahead. A late test task must not turn a continuous sine into silence.
    // Capture, authorization and remote decode still run in real time.
    let tone = try syntheticVoice(lead: .milliseconds(150))
    defer { tone.cancel() }
    func switchesReported(_ g: GroupSession) -> Bool {
        guard let reports = g.memberAudio, reports.count == 2 else { return false }
        return reports.values.allSatisfy { $0 == RoomAudioStatus(microphone: true, listening: true) }
    }
    try await until("six decoded directions and remote switches") {
        paths.allSatisfy { $0.2.voicedBuffers > 50 } && groups.allSatisfy(switchesReported)
    }
    let source = f.dir.appending(path: "waiting.bin")
    try Data(repeating: 42, count: 65_536).write(to: source)
    defer { try? FileManager.default.removeItem(at: source) }
    let files = RoomAttachmentController(cache: AttachmentCache(directory: f.dir.appending(path: "waiting-files")))
    abc[0].bind(files, to: groups[0])
    defer { files.end() }
    func exchange(_ label: String) async throws {
        for p in abc { try await p.send(label) }
        try await until("all callers receive both messages") {
            for p in abc { try p.check() }
            return abc.allSatisfy { $0.chat.messages.count { $0.text == label && $0.delivery == .received } == 2 }
        }
    }
    func sendFile() async throws {
        let prior = Set(files.states.keys)
        let selection = try AttachmentSelection(revision: files.selectionRevision, audience: #require(groups[0].audience))
        try #require(files.send(source: source, selection: selection))
        try await until("two verified file receipts") {
            if let error = files.error { throw error }
            for p in abc { try p.check(); if let error = p.receiver?.error { throw error } }
            return files.states.contains { id, state in
                !prior.contains(id) && state.delivery == AttachmentDelivery(pending: 0, received: 2, skipped: 0)
            }
        }
    }
    for (_, _, sink) in paths { sink.beginContinuityCheck() }
    let traces = try await rotationTraces(groups)
    let permits = groups.map(WaitingPermits.init)
    let start = Instant.now
    defer { for (i, trace) in permits.enumerated() { trace.report(i, from: start) } }
    for attempt in 0...1 {
        try f.put("out-wait-start-\(attempt)")
        _ = try await f.get("out-wait-present-\(attempt)")
        if !control {
            try await until("each caller sees the waiting device") {
                groups.allSatisfy { $0.requests.count == 1 && $0.verificationTargets.count == 2 }
            }
        }
        let expected: [Data] = control ? [] : [try #require(groups[0].requests.first?.id)]
        try #require(groups.allSatisfy { $0.requests.map(\.id) == expected })
        try await exchange("waiting-\(attempt)")
        if attempt == 0 {
            try await sendFile()
            for number in 2...3 {
                let old = groups[0].active
                try await until("scheduled rotation while waiting", seconds: 85) {
                    for p in abc { try p.check() }
                    try #require(groups.allSatisfy { $0.requests.map(\.id) == expected && $0.entries.count == 3 })
                    try #require(microphones.allSatisfy { !$0.isMuted && $0.track != nil })
                    return groups.allSatisfy { g in
                        guard g.permitted, g.active != old, case let .current(info, _) = g.rotationStatus else { return false }
                        return info.number == number && info.reason == .scheduled && info.members == 3 && switchesReported(g)
                    }
                }
                try await exchange("rotated-\(number)")
                try await sendFile()
            }
        }
        let before = groups[0].active
        try f.put("out-wait-end-\(attempt)")
        try await until("release only the waiting place") {
            groups.allSatisfy { $0.requests.isEmpty && $0.active == before && $0.permitted }
        }
        try await exchange("released-\(attempt)")
    }
    let last = paths.map { $0.0.media.lastAuthenticatedVoiceNS(for: $0.1) ?? 0 }
    let lastSwitch = try #require(permits.compactMap { $0.switches.last }.max())
    let end = max(Instant.now, lastSwitch + .seconds(1))
    try await until("fresh authenticated tone through the end of the measurement") {
        zip(paths, last).allSatisfy { path, previous in
            (path.0.media.lastAuthenticatedVoiceNS(for: path.1) ?? 0) > previous && path.2.lastSignalAt.map { $0 > end } == true
        }
    }
    #if DEBUG
    for g in groups { g.measureStage = nil }
    #endif
    reportContinuity(control ? "no reservations" : "waiting across two rotations", paths.map { $0.2 })
    for (i, path) in paths.enumerated() {
        let receiver = try #require(abc.firstIndex { $0 === path.0 })
        let label = "\(i / 2)->\(receiver)"
        try path.2.sample(start...end).report(label, relativeTo: start, series: "waiting")
        for activation in permits[receiver].switches {
            let window = (activation - .seconds(1))...(activation + .seconds(1))
            try path.2.sample(window).report(label, relativeTo: activation, series: "waiting switch")
        }
    }
    for trace in traces { try trace.finish(expected: 2) }
    try #require(permits.allSatisfy { $0.renewed })
    try #require(paths.allSatisfy { $0.2.continuity.0 < .milliseconds(100) })
    tone.cancel()
    for i in abc.indices.reversed() {
        let p = abc[i], g = groups[i]
        p.refresh?.cancel()
        p.receiver?.end()
        try #require(try await g.withdraw().value == .admission)
        await p.media.stop()
        try await until("survivors rebuild before the next departure") {
            for survivor in abc.prefix(i) { try survivor.check() }
            return groups.prefix(i).allSatisfy { $0.permitted && $0.entries.count == i }
        }
    }
    try f.put("out-wait-done")
    if control { print("PASS no reservations across two scheduled rotations, six decoded paths, chat and files") }
    else { print("PASS waiting across two scheduled rotations, six decoded paths, chat, files, withdrawal and stream loss") }
}

@MainActor private func denied(_ action: () async throws -> Void) async throws {
    do { try await action(); Issue.record("Relay accepted content without the full verified roster") }
    catch let failure as ClientFailure { try #require(failure.httpStatus == 403) }
}

// Aggregate WebRTC counters only. These exclude lower-layer headers and
// control traffic. A renderer interval is not an acoustic latency sample.
private func reportContinuity(_ label: String, _ sinks: [ProbeAudioSink], from start: Instant? = nil) {
    if let start {
        for (index, sink) in sinks.enumerated() {
            if let gap = sink.worstInterval(relativeTo: start) {
                print("Measured largest interval", label, index, "from us", us(gap.from), "to us", us(gap.to))
            }
        }
    }
    let counts = sinks.map(\.continuity)
    print("Measured continuity", label, "paths", sinks.count, "maximum gap", counts.map(\.0).max() ?? .zero,
          "gaps >= 100 ms", counts.reduce(0) { $0 + $1.1 })
}

@MainActor private func reportRTP(_ label: String, _ peers: [Peer], since: ContinuousClock.Instant) {
    var sent: UInt64 = 0, received: UInt64 = 0, up: UInt64 = 0, down: UInt64 = 0
    var lost: Int64 = 0
    var codecs = Set<String>()
    for p in peers {
        for pub in p.media.room.localParticipant.trackPublications.values {
            for codec in pub.track?.statistics?.codec ?? [] {
                if let mime = codec.mimeType { codecs.insert(mime.lowercased()) }
            }
            for r in pub.track?.statistics?.outboundRtpStream ?? [] {
                sent += r.packetsSent ?? 0
                up += r.bytesSent ?? 0
            }
        }
        for participant in p.media.room.remoteParticipants.values {
            for pub in participant.trackPublications.values {
                for r in pub.track?.statistics?.inboundRtpStream ?? [] {
                    received += r.packetsReceived ?? 0
                    down += r.bytesReceived ?? 0
                    lost += r.packetsLost ?? 0
                }
            }
        }
    }
    print("RTP totals", label, "elapsed", since.duration(to: .now), "sent packets/bytes", sent, up, "received packets/bytes", received, down, "reported lost", lost, "codecs", codecs.sorted())
}

@MainActor private func exerciseNetwork(_ fixture: Fixture, _ peers: [Peer], _ paths: [(Peer, String, ProbeAudioSink)]) async throws {
    let main = peers[0]
    let cases = try await fixture.text("network").split(separator: "\n")
    try #require(paths.count == (main.n == 0 ? 17 : 1))
    for label in cases {
        let start = ContinuousClock.now
        reportRTP("network \(label) start", peers, since: start)
        try fixture.put("out-ready-\(label)-\(main.n)")
        _ = try await fixture.get("out-complete-\(label)")
        let before = paths.map { ($0.0.media.lastAuthenticatedVoiceNS(for: $0.1) ?? 0, $0.2.voicedBuffers) }
        try await until("fresh authenticated tone after \(label)", seconds: 8) {
            for p in peers { try p.check() }
            return zip(paths, before).allSatisfy { path, last in
                (path.0.media.lastAuthenticatedVoiceNS(for: path.1) ?? 0) > last.0 && path.2.voicedBuffers > last.1 + 100
            }
        }
        guard case let .current(info, _) = main.group?.rotationStatus else { throw MLSError.rejected }
        try #require(info.reason == .scheduled && info.members == 10)
        let gaps = paths.map { $0.2.continuity(since: start) }
        print("Measured network", label, "paths", paths.count, "maximum gap", gaps.map(\.0).max() ?? .zero,
              "gaps >= 100 ms", gaps.reduce(0) { $0 + $1.1 })
        reportRTP("network \(label) end", peers, since: start)
    }
}

@MainActor private func exerciseFive(_ peers: [Peer]) async throws {
    var microphones = [LocalTrackPublication]()
    for p in peers {
        let mic = try #require(p.media.room.localParticipant.trackPublications.values.first as? LocalTrackPublication)
        microphones.append(mic)
    }
    let measuredFrom = ContinuousClock.now
    reportRTP("five start", peers, since: measuredFrom)
    var rows = [[ProbeAudioSink]]()
    for (i, sender) in peers.enumerated() {
        // The SFU can wait for the first protected packet before attaching
        // the remote track. Only this sender is allowed to produce it.
        try sender.media.authorizePreparedMicrophone(microphones[i])
        print("Measured turn starting", i + 1)
        var row = [ProbeAudioSink]()
        for receiver in peers where receiver !== sender {
            let sink = ProbeAudioSink(threshold: 0.004, frequency: 528)
            try await receiver.listen(sender.n, sink)
            row.append(sink)
        }
        do {
            try await until("five taking turns") {
                for p in peers { try p.check() }
                return row.allSatisfy { $0.voicedBuffers > 200 }
            }
        } catch {
            if let id = sender.media.room.localParticipant.identity {
                for (receiver, sink) in zip(peers.filter({ $0 !== sender }), row) {
                    let pub = receiver.media.room.remoteParticipants[id]?.trackPublications.values.first
                    let stats = pub?.track?.statistics?.inboundRtpStream.first
                    print("Measured interrupted path", receiver.n, "packets", stats?.packetsReceived ?? 0,
                          "started", pub?.track?.trackState == .started,
                          "authenticated", receiver.media.lastAuthenticatedVoiceNS(for: id.stringValue) != nil,
                          "samples", stats?.totalSamplesReceived ?? 0, "concealed", stats?.concealedSamples ?? 0,
                          "tone buffers", sink.voicedBuffers)
                }
            }
            throw error
        }
        print("Measured turn complete", i + 1)
        sender.media.revokeMicrophone()
        rows.append(row)
    }
    reportRTP("five taking turns", peers, since: measuredFrom)
    let sinks = rows.flatMap { $0 }
    let before = sinks.map(\.voicedBuffers)
    for (p, mic) in zip(peers, microphones) { try p.media.authorizePreparedMicrophone(mic) }
    try await until("twenty concurrent receive paths") {
        for p in peers { try p.check() }
        return zip(sinks, before).allSatisfy { $0.voicedBuffers > $1 + 500 }
    }
    reportRTP("five simultaneous, cumulative", peers, since: measuredFrom)
    print("PASS five taking turns and simultaneous, twenty decoded paths")
}

@MainActor private func exerciseTwo(_ peers: [Peer], rotations: Int) async throws {
    let first = peers[0], second = peers[1]
    let sinks = [ProbeAudioSink(threshold: 0.004, frequency: 528), ProbeAudioSink(threshold: 0.004, frequency: 528)]
    try await first.listen(second.n, sinks[0])
    try await second.listen(first.n, sinks[1])
    try await until("two remaining speakers") { sinks.allSatisfy { $0.voicedBuffers > 25 } }
    let traces = try await rotationTraces(peers.map { try #require($0.group) })
    for sink in sinks { sink.beginContinuityCheck() }
    let measuredFrom = ContinuousClock.now
    reportRTP("two start", peers, since: measuredFrom)
    var start = try #require(first.switches.last)
    var previous = try #require(first.group?.confirmation)
    var worst = Duration.zero
    for n in 1...rotations {
        var sawPreparation = false
        try await until("two scheduled switch", seconds: 85) {
            for p in peers { try p.check() }
            if case let .current(info, _) = first.group?.rotationStatus, info.rotating {
                try #require(info.number == n && info.members == 2)
                sawPreparation = true
            }
            return peers.allSatisfy { $0.group?.active != start.0 && $0.group?.permitted == true }
        }
        guard case let .current(info, seconds) = first.group?.rotationStatus else { throw MLSError.rejected }
        try #require(sawPreparation && info.number == n + 1 && info.reason == .scheduled && seconds > 0)
        let confirmation = try #require(first.group?.confirmation)
        try #require(confirmation.count == 48 && confirmation != previous)
        previous = confirmation
        let next = try #require(first.switches.last)
        let elapsed = start.1.duration(to: next.1)
        try #require(elapsed > .seconds(58) && elapsed < .seconds(64))
        try await Task.sleep(until: next.1 + .milliseconds(5150), clock: .continuous)
        let window = (next.1 - .seconds(5))...(next.1 + .seconds(5))
        let gap = try #require(sinks.map { try $0.sample(window).worst.length }.max())
        worst = max(worst, gap)
        print("Measured two rotation", n, elapsed, "maximum decoded tone gap at switch", gap)
        start = next
    }
    reportRTP("two end", peers, since: measuredFrom)
    reportContinuity("two", sinks, from: measuredFrom)
    for trace in traces { try trace.finish(expected: rotations) }
    try #require(worst < .milliseconds(100))
}

// Only the fifth participant leaves. Track the four continuing peers on the
// same Mac clock. Never compare a simulator timestamp to a host timestamp.
@MainActor private final class RosterTrace {
    struct Change {
        let began: ContinuousClock.Instant
        let previous: String?
        var paused: ContinuousClock.Instant?
        var built: ContinuousClock.Instant?
        var activated: ContinuousClock.Instant?
        var permitted: ContinuousClock.Instant?
    }
    var changes = [Change]()

    func observe(_ g: GroupSession) {
        let now = ContinuousClock.now
        // A departure retires the old round. A reservation can leave it
        // usable all the way through preparation, including the built event.
        if changes.last == nil || changes.last?.permitted != nil {
            guard g.active == nil || !g.requests.isEmpty || g.stagedRound != nil else { return }
            changes.append(Change(began: now, previous: g.active))
        }
        let i = changes.count - 1
        if !g.permitted && changes[i].paused == nil { changes[i].paused = now }
        if g.stagedRound != nil && changes[i].built == nil { changes[i].built = now }
        guard let active = g.active, active != changes[i].previous else { return }
        if changes[i].activated == nil { changes[i].activated = now }
        if g.permitted && changes[i].permitted == nil { changes[i].permitted = now }
    }
}

@MainActor private func repeatVisits(_ p: Peer, room: String, cycles: Int) async throws {
    let f = p.fixture
    _ = try await f.get("out-four-ready")
    var departed: ContinuousClock.Instant?
    var previous: Data?
    for i in 0...cycles {
        let currentTrust = try await p.authorization()
        if let departed {
            try await Task.sleep(until: departed + .seconds(3), tolerance: .zero, clock: .continuous)
        }
        let start = ContinuousClock.now
        let entry = try await p.api.reserve(room: room, password: "room pass")
        if let departed {
            let delay = departed.duration(to: start)
            try #require(delay >= .seconds(3))
            print("Measured rejoin delay", i, delay)
        }
        try #require(entry.entry != previous)
        previous = entry.entry
        let g = try p.makeGroup(entry, trust: currentTrust)
        let call = CallController(media: LiveKitCallMedia(preset: .appleOnly),
            cache: AttachmentCache(directory: f.dir.appending(path: "visit-cache")), sounds: RoomCueProbe().player())
        call.start(g, openMicrophone: false)
        try await until("fifth member connected") {
            if let error = call.error { throw error }
            return call.isConnected && g.entries.count == 5
        }
        try #require(call.isMuted && g.requests.isEmpty)
        try f.put("out-joined-\(i)")
        _ = try await f.get("out-leave-\(i)")
        try #require(call.isConnected)
        call.leave()
        await call.cleanup?.value
        departed = .now
        try #require(g.stopped && !g.permitted && !call.hasSession)
    }
    try f.put("out-visits-done")
    p.api.close()
}

@MainActor private func exerciseRejoins(_ peers: [Peer], room: String, cycles: Int) async throws {
    let source = peers[0], f = source.fixture
    if source.n == 1 { return try await repeatVisits(source, room: room, cycles: cycles) }
    try #require(peers.count == 4)
    try AudioManager.shared.setManualRenderingMode(true)
    for p in peers { try await p.join(room) }
    let groups = try peers.map { try #require($0.group) }
    func ready(_ count: Int) async throws {
        try await until("all remaining peers have the same permitted round of \(count)") {
            for p in peers { try p.check() }
            return groups.allSatisfy {
                $0.active == groups[0].active && $0.permitted && $0.entries.count == count &&
                    $0.requests.isEmpty && $0.graceUntil <= .now
            }
        }
    }
    try await ready(4)
    for (p, g) in zip(peers, groups) {
        try await p.media.connectSignal(api: p.api, admission: g.admission)
        try p.media.update(g)
    }
    let tone = try syntheticVoice()
    defer { tone.cancel() }
    try await source.publishVoice()
    let alias = try #require(groups[0].members.first { $0.entry == groups[0].admission.entry }?.alias)
    let sinks = peers.dropFirst().map { _ in ProbeAudioSink(threshold: 0.004, frequency: 528) }
    for (p, sink) in zip(peers.dropFirst(), sinks) { try await p.listen(alias: alias, sink) }
    try await until("all three listeners hear the original track") { sinks.allSatisfy { $0.voicedBuffers > 50 } }
    try f.put("out-four-ready")
    _ = try await f.get("out-joined-0")
    try await ready(5)
    try await Task.sleep(for: .milliseconds(1200))

    let traces = groups.map { g in
        let trace = RosterTrace(), update = g.changed
        g.changed = { [weak g] in
            if let g { trace.observe(g) }
            try update()
        }
        return trace
    }
    var departures = [Duration](), rejoins = [Duration]()
    for i in 1...cycles {
        for t in traces { t.changes.removeAll(keepingCapacity: true) }
        let old = groups[0].active
        try f.put("out-leave-\(i - 1)")
        try await ready(4)
        let four = groups[0].active
        try #require(four != old)
        _ = try await f.get("out-joined-\(i)")
        try await ready(5)
        try #require(groups[0].active != four && groups[0].active != old)
        try await Task.sleep(for: .milliseconds(1100))
        var worst = [Duration.zero, .zero]
        for (index, p) in peers.enumerated() {
            try p.check()
            try #require(p.media.isConnected && traces[index].changes.count == 2)
            for (step, change) in traces[index].changes.enumerated() {
                let built = try #require(change.built)
                let activated = try #require(change.activated)
                let permitted = try #require(change.permitted)
                let pause = change.paused?.duration(to: permitted) ?? .zero
                print("Measured transition", i, step == 0 ? "leave" : "join", p.n,
                      "build", change.began.duration(to: built), "activate", built.duration(to: activated),
                      "grant", activated.duration(to: permitted), "pause", pause)
                guard index > 0 else { continue }
                let sink = sinks[index - 1]
                try #require(p.media.lastAuthenticatedVoiceNS(for: alias) != nil)
                try #require(sink.lastSignalAt.map { $0 > activated + .seconds(1) } == true)
                let gap = try sink.gap(around: activated, including: pause)
                print("Measured roster gap", i, step == 0 ? "leave" : "join", p.n, gap)
                worst[step] = max(worst[step], gap)
            }
        }
        departures.append(worst[0])
        rejoins.append(worst[1])
    }
    // Finish sampling before reporting any exceeded limit. The driver stops both
    // hosts on the first recorded issue. Do not include final teardown as a visit.
    reportContinuity("including-initial-join", sinks)
    try f.put("out-leave-\(cycles)")
    _ = try await f.get("out-visits-done")
    tone.cancel()
    for p in peers { await p.stop() }
    try AudioManager.shared.setManualRenderingMode(false)
    let limit = Duration.milliseconds(100)
    for (name, gaps) in [("departure", departures), ("rejoin", rejoins)] {
        print("Measured five-member", name, "cycles", gaps.count, "worst", gaps.max() ?? .zero,
              ">= 100 ms", gaps.filter { $0 >= limit }.count, ">= 1 s", gaps.filter { $0 >= .seconds(1) }.count)
    }
    try #require((departures + rejoins).allSatisfy { $0 < limit })
}

// Baseline measurements are relative to a local origin only. The two hosts
// exchange barriers, never clock readings. Keep full intervals at both edges.
typealias Instant = ContinuousClock.Instant
typealias Gap = (end: Instant, length: Duration)

func us(_ duration: Duration) -> Int64 {
    let parts = duration.components
    return parts.seconds * 1_000_000 + parts.attoseconds / 1_000_000_000_000
}

struct ToneWindow {
    struct MissingSamples: Error {}
    let worst: Gap
    let median: Duration
    let p95: Duration
    let over: [Gap]
    let buffers: Int

    init(_ intervals: [Gap], _ window: ClosedRange<Instant>) throws {
        guard let first = intervals.first, first.end - first.length <= window.lowerBound,
              let last = intervals.last, last.end >= window.upperBound else { throw MissingSamples() }
        let spans = intervals.filter { $0.end >= window.lowerBound && $0.end - $0.length <= window.upperBound }
        guard let maximum = spans.max(by: { $0.length < $1.length }) else { throw MissingSamples() }
        worst = maximum
        let sorted = spans.map { $0.length }.sorted()
        median = sorted[(sorted.count - 1) / 2]
        p95 = sorted[(sorted.count * 95 - 1) / 100]
        over = spans.filter { $0.length >= .milliseconds(100) }
        buffers = spans.count { window.contains($0.end) }
    }

    func report(_ label: String, relativeTo center: Instant, series: String = "baseline") {
        func describe(_ gap: Gap) -> String {
            "gap_us=\(us(gap.length)) from_us=\(us(center.duration(to: gap.end - gap.length))) to_us=\(us(center.duration(to: gap.end)))"
        }
        print("Measured \(series)", label, describe(worst), "over=\(over.count) buffers=\(buffers)")
        for gap in over { print("Measured \(series)", label, "exceeded", describe(gap)) }
    }
}

@Test private func baselineIncludesWholeCrossingGapsAndRejectsMissingSamples() throws {
    let t = Instant.now, window = (t - .seconds(1))...(t + .seconds(1))
    // A single gap can cover the whole window with no renders inside.
    let silent = try ToneWindow([(t + .seconds(2), .seconds(4))], window)
    #expect(silent.worst.length == .seconds(4) && silent.buffers == 0 && silent.over.count == 1)
    let gaps: [Gap] = [(t - .milliseconds(950), .milliseconds(100)), (t + .seconds(2), .milliseconds(2950))]
    let edges = try ToneWindow(gaps, window)
    #expect(edges.over.count == 2 && edges.buffers == 1)
    #expect(throws: ToneWindow.MissingSamples.self) { try ToneWindow([], window) }
    #expect(throws: ToneWindow.MissingSamples.self) { try ToneWindow([gaps[0]], window) }
    #expect(throws: ToneWindow.MissingSamples.self) { try ToneWindow([gaps[1]], window) }
}

#if CHIRP_JOIN_TIMING
// Times never leave their process. Only fixture barriers cross between hosts.
@MainActor private final class JoinTrace {
    var times = [String: Instant]()
    var candidates = 0, activations = 0, requests = 0, deferrals = 0
    var renewals = 0
    var previousLease: Instant?
    var leastRemaining: Duration?

    func mark(_ stage: String, at now: Instant = .now) {
        if times[stage] == nil { times[stage] = now }
    }

    func observe(_ group: GroupSession) {
        previousLease = group.lease
        group.measureStage = { [weak self, weak group] stage in
            guard let self, let group else { return }
            let now = Instant.now
            switch stage {
            case "deferred": deferrals += 1; return
            case "verified":
                candidates += 1
                // Keep all stages for the candidate that actually committed.
                for key in ["verified", "built", "accept"] { times[key] = nil }
            case "activated":
                activations += 1
                if let previousLease { remaining(at: now, until: previousLease) }
                previousLease = nil
            case "request":
                guard times["activated"] != nil, times["grant"] == nil else { return }
                requests += 1
            case "grant":
                if let previousLease { remaining(at: now, until: previousLease) }
                previousLease = group.lease
                if times["activated"] == nil { renewals += 1; return }
            default: break
            }
            mark(stage, at: now)
        }
    }

    private func remaining(at now: Instant, until expiry: Instant) {
        let left = now.duration(to: expiry)
        leastRemaining = min(leastRemaining ?? left, left)
    }

    func time(_ key: String) throws -> Instant {
        guard let time = times[key] else { throw Timeout(step: "Missing join measurement " + key) }
        return time
    }

    func report(_ label: String, origin: Instant, extra: [String] = []) throws {
        let stages = ["verified", "built", "accept", "commitSeen", "activated", "request", "grant"]
        let ordered = try stages.map(time)
        try #require(candidates > 0 && activations == 1 && requests > 0 && zip(ordered, ordered.dropFirst()).allSatisfy { $0 <= $1 })
        let fields = try (stages + extra).map { "\($0)_us=\(us(origin.duration(to: try time($0))))" }
        let paused = times["paused"].map { String(us(origin.duration(to: $0))) } ?? "none"
        let left = leastRemaining.map { String(us($0)) } ?? "none"
        print("Measured join", label, fields.joined(separator: " "), "paused_us=\(paused) old_left_us=\(left)",
              "candidates=\(candidates) requests=\(requests) renewals=\(renewals) deferred=\(deferrals)")
    }
}

// All timestamps below come from the same local continuous clock as the
// final native receipt probe. Copy only samples bracketing the requested span.
private struct ReceiptClock {
    private let local = Instant.now
    private let raw = Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))

    func instant(_ tick: UInt64) -> Instant { local + .nanoseconds(Int64(tick) - raw) }

    func sample(_ ticks: [UInt64], _ span: ClosedRange<Instant>) throws -> ToneWindow {
        func lowerBound(_ time: Instant) -> Int {
            var low = 0, high = ticks.count
            while low < high {
                let mid = low + (high - low) / 2
                if instant(ticks[mid]) < time { low = mid + 1 } else { high = mid }
            }
            return low
        }
        let begin = max(0, lowerBound(span.lowerBound) - 1)
        let stop = min(ticks.count, lowerBound(span.upperBound) + 1)
        let times = ticks[begin..<stop].map(instant)
        return try ToneWindow(zip(times, times.dropFirst()).map { ($1, $0.duration(to: $1)) }, span)
    }
}

private extension ReceiptClock {
    // A quick join may end before +1 s. Preserve both ranges for every
    // upstream probe so a decoder failure always has matching evidence.
    @discardableResult
    func report(_ ticks: [UInt64], _ label: String, full: ClosedRange<Instant>,
                center: Instant) throws -> (whole: ToneWindow, around: ToneWindow) {
        let whole = try sample(ticks, full)
        let around = try sample(ticks, (center - .seconds(1))...(center + .seconds(1)))
        whole.report(label, relativeTo: center, series: "join")
        around.report(label + "-window", relativeTo: center, series: "join")
        return (whole, around)
    }
}

private final class CaptureTicks: NSObject, AudioRenderer, @unchecked Sendable {
    let ticks = Mutex([UInt64]())
    func render(pcmBuffer: AVAudioPCMBuffer) {
        ticks.withLock {
            if $0.count >= 32768 { $0.removeFirst(16384) }
            $0.append(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
        }
    }
}

private final class OriginalTrackEvents: NSObject, RoomDelegate, @unchecked Sendable {
    let changes = Mutex(0)
    func room(_ room: Room, participant: Participant, trackPublication: TrackPublication, didUpdateIsMuted muted: Bool) {
        if muted { changes.withLock { $0 += 1 } }
    }
    func room(_ room: Room, participant: LocalParticipant, didPublishTrack publication: LocalTrackPublication) {
        changes.withLock { $0 += 1 }
    }
    func room(_ room: Room, participant: LocalParticipant, didUnpublishTrack publication: LocalTrackPublication) {
        changes.withLock { $0 += 1 }
    }
    func room(_ room: Room, participant: RemoteParticipant, didUnsubscribeTrack publication: RemoteTrackPublication) {
        changes.withLock { $0 += 1 }
    }
}

// Manual WebRTC input has no platform voice processing device. Exercise the
// real call switches and use Stage 5's muted publish / bind / unmute for it.
@MainActor private final class SyntheticMicrophone: CallMedia {
    let peer: Peer
    init(peer: Peer) { self.peer = peer }
    var media: LiveKitCallMedia { peer.media }
    var isConnected: Bool { media.isConnected }
    var isAudioReady: Bool { media.isAudioReady }
    var isMicrophoneEnabled: Bool { media.isMicrophoneEnabled }
    func connect(api: APIClient, admission: RoomAdmission) async throws { try await media.connect(api: api, admission: admission) }
    func update(_ group: GroupSession) throws { try media.update(group) }
    func invalidate() { media.invalidate() }
    func stop() async { await media.stop() }
    func revokeMicrophone() { media.revokeMicrophone() }
    func suppressMicrophone(until deadline: Instant?) { media.suppressMicrophone(until: deadline) }
    func setMicrophone(enabled: Bool, authorized: @escaping @MainActor () -> Bool) async throws {
        if enabled {
            try #require(authorized())
            try await peer.publishVoice()
        } else { try await media.setMicrophone(enabled: false, authorized: authorized) }
    }
    func setVoiceActivation(_ control: VoiceActivationControl) { media.setVoiceActivation(control) }
    func applyAudioPreset(_ next: AudioPreset, microphoneEnabled: Bool) async throws { try await media.applyAudioPreset(next, microphoneEnabled: microphoneEnabled) }
    func suspendAudio() { media.suspendAudio() }
    func resumeAudio() async throws { try await media.resumeAudio() }
    #if os(macOS)
    func setOutputDeviceID(_ id: String?) throws { try media.setOutputDeviceID(id) }
    #endif
    func retryAudio(for entries: Set<String>) { media.retryAudio(for: entries) }
    func setPlayback(_ playback: CallPlayback) { media.setPlayback(playback) }
}

@MainActor private func measuredCall(_ peer: Peer, media: any CallMedia) -> CallController {
    let call = CallController(media: media, cache: AttachmentCache(directory: peer.fixture.dir.appending(path: "cache-\(peer.n)")),
                              sounds: RoomCueProbe().player(), requestMicrophoneAccess: { true })
    call.onEnd = { [weak peer] in peer?.error = $0 }
    return call
}

private final class JoiningAudio: NSObject, RoomDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var connections = [ConnectionState: Instant]()
    private var tracks = [String: (Instant, ProbeAudioSink)]()

    func room(_ room: Room, didUpdateConnectionState state: ConnectionState, from old: ConnectionState) {
        lock.withLock { if connections[state] == nil { connections[state] = .now } }
    }

    func room(_ room: Room, participant: RemoteParticipant, didSubscribeTrack publication: RemoteTrackPublication) {
        guard let alias = participant.identity?.stringValue, publication.encryptionType == .gcm,
              let track = publication.track as? RemoteAudioTrack else { return }
        let sink = ProbeAudioSink(threshold: 0.004, frequency: 528)
        track.add(audioRenderer: sink)
        lock.withLock { tracks[alias] = (.now, sink) }
    }

    @MainActor func record(_ trace: JoinTrace, call: CallController, media: LiveKitCallMedia, speakers: Int,
                           clock: ReceiptClock) -> Bool {
        let (states, paths) = lock.withLock { (connections, tracks) }
        guard let start = states[.connecting], let connected = states[.connected], paths.count == speakers,
              let subscribed = paths.values.map(\.0).max(), call.isConnected, media.isAudioReady,
              let adapter = media.room.e2eeManager?.options?.encodedAudio as? VoiceAdapter,
              paths.keys.allSatisfy({ adapter.permitsPlayout(for: $0) }) else { return false }
        trace.mark("ready")
        trace.mark("connecting", at: start)
        trace.mark("connected", at: connected)
        trace.mark("subscribed", at: subscribed)
        var tones = [Instant]()
        for (alias, (_, sink)) in paths {
            guard let tick = adapter.times(for: alias).first?.read().1.first,
                  let tone = sink.firstSignalAt, clock.instant(tick) <= tone,
                  media.lastAuthenticatedVoiceNS(for: alias) != nil else { return false }
            tones.append(tone)
        }
        guard let first = tones.min(), let last = tones.max() else { return false }
        trace.mark("firstTone", at: first)
        trace.mark("allTones", at: last)
        return true
    }
}

@MainActor private func measuredMedia() -> LiveKitCallMedia {
    #if os(macOS)
    LiveKitCallMedia(preset: .appleOnly, makeOutputPlayer: { try ManualRoomOutput() })
    #else
    LiveKitCallMedia(preset: .appleOnly)
    #endif
}

@MainActor private func measureVisitor(_ p: Peer, room: String, cycles: Int, controls: Int, speakers: Int, partner: Int) async throws {
    let f = p.fixture, clock = ReceiptClock()
    let other = try await DeviceBundle(CBOR.decode(f.get("out-device-\(partner)")))
    let partnerID = try p.api.native.verify(other).id
    var previous: Data?
    // A signed-in visitor stays in the lobby during the natural rotations.
    // Otherwise the idle HTTP/2 tunnel can close before a long control ends.
    let lobby = Task {
        do {
            let (status, value) = try await p.api.request("/events", onEvent: { _ = try LobbySnapshot($0) })
            throw status == 200 ? ClientFailure(.networkFailure) : p.api.failure(status, value)
        } catch { if !Task.isCancelled { p.error = error } }
    }
    defer { lobby.cancel() }
    try await until("original callers completed rotation controls", seconds: 120 + controls * 66) {
        try p.check()
        return f.has("out-controls-done")
    }
    for i in 1...cycles {
        for kind in ["verified", "trusted"] {
            let label = "\(kind)-\(i)"
            _ = try await f.get("out-prepare-" + label)
            p.withheld = kind == "verified" ? [partnerID] : []
            let trust = try await p.authorization()
            let media = measuredMedia(), probe = JoiningAudio(), trace = JoinTrace()
            media.room.add(delegate: probe)
            let call = measuredCall(p, media: media)
            media.event = { [weak call] in call?.event($0) }
            let phase = call.$phase.sink { if $0 == .active { trace.mark("active") } }
            defer { phase.cancel(); media.room.remove(delegate: probe) }
            try f.put("out-prepared-" + label)
            _ = try await f.get("out-go-" + label)
            let start = Instant.now
            let entry = try await p.api.reserve(room: room, password: "room pass")
            trace.mark("reserved")
            try #require(entry.entry != previous)
            previous = entry.entry
            let group = try p.makeGroup(entry, trust: trust)
            p.group = group
            trace.observe(group)
            call.start(group, openMicrophone: false)
            let changed = group.changed
            group.changed = { [weak group] in
                if let req = group?.requests.first(where: { $0.id == entry.entry }) {
                    switch req.status {
                    case .queued, .preparing: trace.mark("decision"); trace.mark("qualified")
                    case .checking: break
                    }
                }
                try changed()
            }
            if kind == "verified" {
                try await until("admitted before comparing codes") {
                    try p.check()
                    return call.isConnected && group.permitted && group.security.mine.contains { $0.status == .checkDevice }
                }
                try f.put("out-compare-" + label)
                try await p.pair(with: partner, repeatInRoom: true, attempt: "-\(i)") { _ in
                    trace.mark("humanStart")
                    try await Task.sleep(for: .milliseconds(250))
                    trace.mark("humanEnd")
                }
                trace.mark("sasFinished")
                p.withheld.remove(partnerID)
                try await p.renewTrust()
            }
            var notified = false
            try await until("muted visitor receives each authenticated tone") {
                try p.check()
                let heard = probe.record(trace, call: call, media: media, speakers: speakers, clock: clock)
                if !notified, trace.times["ready"] != nil {
                    try f.put("out-ready-" + label)
                    notified = true
                }
                return heard
            }
            try #require(call.isMuted && call.listening && !call.isMicrophoneEnabled && call.audioInterruption == nil &&
                         group.entries.count == f.participantCount && group.requests.isEmpty)
            let verification = kind == "verified" ? ["humanStart", "humanEnd", "sasFinished"] : []
            try trace.report(label + " D", origin: start, extra: ["reserved", "decision", "qualified", "connecting",
                "connected", "active", "subscribed", "ready", "firstTone", "allTones"] + verification)
            try f.put("out-heard-" + label)
            _ = try await f.get("out-leave-" + label)
            call.leave()
            await call.cleanup?.value
            try #require(group.stopped && !group.permitted && !call.hasSession)
            try f.put("out-left-" + label)
        }
    }
    p.api.close()
}

// An original member owns one trace even when it subscribes to several tracks.
@MainActor private final class OriginalCall {
    let peer: Peer, group: GroupSession, call: CallController
    var trace = JoinTrace()
    var publications = [(alias: String, publication: RemoteTrackPublication, track: RemoteAudioTrack, sink: ProbeAudioSink, sender: Int)]()
    var local: LocalTrackPublication?
    var localTrack: LocalAudioTrack?
    var switches = 0
    var subscriptions = Set<AnyCancellable>()
    let trackEvents = OriginalTrackEvents()

    init(_ p: Peer, room: String) async throws {
        peer = p
        let trust = try await p.authorization()
        let entry = try await p.api.reserve(room: room, password: "room pass")
        group = try p.makeGroup(entry, trust: trust)
        p.group = group
        let call = measuredCall(p, media: SyntheticMicrophone(peer: p))
        self.call = call
        p.media.event = { [weak call] in call?.event($0) }
        call.start(group, openMicrophone: false)
        let changed = group.changed
        group.changed = { [weak self] in
            if let self, !group.permitted {
                trace.mark("paused")
                if group.awaitingSwitch { trace.mark("replaced") }
            }
            try changed()
        }
        p.refreshTrustPeriodically()
    }

    func observeControls() {
        peer.media.room.add(delegate: trackEvents)
        call.$isMuted.removeDuplicates().dropFirst().sink { [weak self] _ in self?.switches += 1 }.store(in: &subscriptions)
        call.$playback.removeDuplicates().dropFirst().sink { [weak self] _ in self?.switches += 1 }.store(in: &subscriptions)
    }

    func begin() {
        trace = JoinTrace()
        trace.observe(group)
        switches = 0
        trackEvents.changes.withLock { $0 = 0 }
    }

    func listen(to speaker: OriginalCall) async throws {
        let identity = try #require(speaker.peer.media.room.localParticipant.identity)
        let sink = ProbeAudioSink(threshold: 0.004, frequency: 528, historyLimit: 16384)
        try await peer.listen(alias: identity.stringValue, sink)
        let pub = try #require(peer.media.room.remoteParticipants[identity]?.trackPublications.values
            .first(where: { $0.source == .microphone }) as? RemoteTrackPublication)
        publications.append((identity.stringValue, pub, try #require(pub.track as? RemoteAudioTrack), sink, speaker.peer.n))
    }

    func report(_ label: String, center: Instant, full: ClosedRange<Instant>, clock: ReceiptClock) throws -> Int {
        try peer.check()
        let room = peer.media.room
        let adapter = try #require(room.e2eeManager?.options?.encodedAudio as? VoiceAdapter)
        let window = (center - .seconds(1))...(center + .seconds(1))
        let member = label + " original-\(peer.n)"
        let events = trackEvents.changes.withLock { $0 }
        print("Measured join", member, "start_us=\(us(center.duration(to: full.lowerBound))) end_us=\(us(center.duration(to: full.upperBound))) switches=\(switches) track_events=\(events)")
        try #require(call.isConnected && call.listening && call.audioInterruption == nil && switches == 0 && events == 0)
        var failures = 0
        func delivery(_ alias: String, _ path: String) throws {
            let tracks = adapter.times(for: alias)
            try #require(tracks.count == 1)
            let (entries, accepted, _, _, _) = tracks[0].read()
            let (whole, around) = try clock.report(accepted, path + " receipt", full: full, center: center)
            try #require(whole.buffers > 0)
            try clock.report(entries, path + " transform", full: full, center: center)
            for slow in tracks[0].slowCalls() {
                let start = clock.instant(slow.start), end = start + .nanoseconds(Int64(slow.elapsed))
                if (start...end).overlaps(full) || (start...end).overlaps(window) {
                    print("Measured slow join call", path, slow.isCheck ? "check" : "transform",
                          "from_us", us(center.duration(to: start)), "to_us", us(center.duration(to: end)))
                }
            }
            let gaps = whole.over + around.over
            if !label.hasPrefix("steady"), path.contains(" tx-"),
               !gaps.isEmpty || ProcessInfo.processInfo.environment["CHIRP_TEST_PACKET_DETAIL"] == "1" {
                for packet in tracks[0].packets() {
                    let at = clock.instant(packet.when), offset = us(center.duration(to: at))
                    let nearGap = gaps.contains { gap in
                        at >= gap.end - gap.length - .milliseconds(20) && at <= gap.end + .milliseconds(20)
                    }
                    if (-150_000...200_000).contains(offset) || nearGap {
                        print("Measured packet", path, "offset_us", offset, "age_ms", packet.ageMS, "reason", packet.reason)
                    }
                }
            }
        }
        if let local {
            try #require(room.localParticipant.trackPublications[local.sid] === local && local.track === localTrack &&
                         !local.isMuted && !call.isMuted && call.isMicrophoneEnabled)
            try delivery(try #require(room.localParticipant.identity).stringValue, label + " tx-\(peer.n)")
        } else { try #require(call.isMuted && !call.isMicrophoneEnabled && room.localParticipant.trackPublications.isEmpty) }
        for (alias, pub, track, sink, sender) in publications {
            let path = label + " rx-\(sender)-\(peer.n)"
            try #require(room.remoteParticipants[Participant.Identity(from: alias)]?.trackPublications[pub.sid] === pub &&
                         pub.track === track && pub.isSubscribed && peer.media.lastAuthenticatedVoiceNS(for: alias) != nil)
            let around = try sink.sample(window), whole = try sink.sample(full)
            around.report(path + " window", relativeTo: center, series: "join")
            whole.report(path + " full", relativeTo: center, series: "join")
            try clock.report(sink.renderTimes.withLock { $0 }, path + " render", full: full, center: center)
            try delivery(alias, path)
            if !around.over.isEmpty || !whole.over.isEmpty { failures += 1 }
        }
        if !label.hasPrefix("steady") {
            try trace.report(member, origin: center, extra: trace.times["replaced"] == nil ? [] : ["replaced"])
            if let left = trace.leastRemaining, left <= .zero { failures += 1 }
            if let pause = trace.times["paused"], pause < center, trace.times["replaced"] == nil { failures += 1 }
        } else { try #require(trace.candidates == 0 && trace.times["paused"] == nil) }
        return failures
    }
}

// Sample SDK counters on the control thread. Their reporting interval is
// about a second. Only the audio callback can resolve individual PCM blocks.
@MainActor private final class DecoderCounters {
    private let track: RemoteAudioTrack
    private struct Sample {
        let when: Instant
        let timestamp: Double
        let samples: UInt64
        let concealed: UInt64
        let silent: UInt64
        let events: UInt64
        let lost: Int64
    }
    private var samples = [Sample]()

    init(_ track: RemoteAudioTrack) { self.track = track }
    func record() {
        guard let report = track.statistics?.inboundRtpStream.first,
              report.timestamp != samples.last?.timestamp,
              let received = report.totalSamplesReceived, let concealed = report.concealedSamples,
              let silent = report.silentConcealedSamples, let events = report.concealmentEvents,
              let lost = report.packetsLost else { return }
        if samples.count >= 256 { samples.removeFirst(128) }
        samples.append(Sample(when: .now, timestamp: report.timestamp, samples: received, concealed: concealed,
                              silent: silent, events: events, lost: lost))
    }
    func report(_ series: String, _ number: Int, _ path: String, _ window: ClosedRange<Instant>) {
        guard let begin = samples.last(where: { $0.when <= window.lowerBound }),
              let end = samples.last(where: { $0.when <= window.upperBound }),
              begin.when.duration(to: window.lowerBound) < .seconds(2),
              end.when.duration(to: window.upperBound) < .seconds(2),
              begin.samples < end.samples, begin.concealed <= end.concealed,
              begin.silent <= end.silent, begin.events <= end.events else {
            print("Measured", series, number, path, "decoder_counters_unavailable", samples.count)
            return
        }
        print("Measured", series, number, path, "stats_span_us", us(begin.when.duration(to: end.when)),
              "samples", end.samples - begin.samples, "concealed", end.concealed - begin.concealed,
              "silent_concealed", end.silent - begin.silent, "concealment_events", end.events - begin.events,
              "reported_loss", end.lost - begin.lost)
    }
}

// All hosts use the same live admission, reporting hooks, controls and frame
// transformer as normal calls. Only the microphone input is synthetic. Local
// clocks never cross hosts, and no packet contents enter the timing logs.
@MainActor private func measureSteady(_ peers: [Peer], room: String, rotations: Int,
                                     barrier: (String) async throws -> Void) async throws {
    let f = Fixture(), count = f.participantCount
    let scene = try await f.text("scene")
    let expected: RoomSecurity.Level = scene == "limited" ? .limited : .verified
    let audio = AudioManager.shared, engine = EngineStartsAndStops(), capture = CaptureTicks()
    try audio.setManualRenderingMode(true)
    audio.set(engineObservers: [engine, audio.mixer])
    audio.add(localAudioRenderer: capture)
    defer { audio.remove(localAudioRenderer: capture); audio.set(engineObservers: [audio.mixer]) }
    // The last microphone on each host owns its single synthetic mixer.
    let speakers = (0..<count).filter { n in
        (count <= 3 || n == 1 || n == count - 1) && !(n == 0 && scene == "muted")
    }
    var calls = [OriginalCall]()
    for n in 0..<count {
        if let p = peers.first(where: { $0.n == n }) {
            if scene == "limited" && n == 0 { p.withheld.insert(try #require(p.friends.first?.id)) }
            let c = try await OriginalCall(p, room: room)
            calls.append(c)
            try await until("confirmed admission before rotation test") {
                try p.check()
                return c.call.isConnected && c.group.entries.count == n + 1
            }
            try f.put("out-entry-\(n)", c.group.admission.entry)
        }
        try await barrier("steady-\(n)")
    }
    let clock = ReceiptClock()
    func listening(_ n: Int) -> Bool { !(scene == "listening-off" && n == 1) }
    func frequency(_ n: Int) -> Double { n == 1 ? 880 : 528 }
    // The last admission can still be changing the other clients' rosters.
    // Start the steady-state experiment after all have the same trust view.
    try await until("steady roster before opening microphones") {
        for c in calls { try c.peer.check() }
        return calls.allSatisfy {
            $0.call.isConnected && $0.group.security.level == expected && $0.call.members.count == count
        }
    }
    try await barrier("steady-roster")
    let source = try syntheticVoice(frequency: frequency(peers[0].n), lead: .milliseconds(150))
    defer { source.cancel() }
    for c in calls {
        if !listening(c.peer.n) { c.call.toggleListening() }
        let muteBeforeRotation = scene == "muted" && c.peer.n == 0
        if speakers.contains(c.peer.n) || muteBeforeRotation {
            c.call.toggleMicrophone()
            try await until("steady microphone open") {
                try c.peer.check()
                if let error = c.call.error { throw error }
                return c.call.isMicrophoneEnabled && !c.call.isChangingMicrophone
            }
            if muteBeforeRotation {
                c.call.muteIfNeeded()
                try await until("steady microphone muted after publishing") {
                    try c.peer.check()
                    if let error = c.call.error { throw error }
                    return c.call.isMuted && !c.call.isMicrophoneEnabled && !c.call.isChangingMicrophone
                }
            }
        }
    }
    try await barrier("steady-published")
    struct Path {
        let name: String
        let times: DeliveryTimes
        let sink: ProbeAudioSink?
        let counters: DecoderCounters?
    }
    var paths = [[Path]]()
    for c in calls {
        let media = c.peer.media
        let adapter = try #require(media.room.e2eeManager?.options?.encodedAudio as? VoiceAdapter)
        var row = [Path]()
        for n in speakers {
            let local = n == c.peer.n
            if !local && !listening(c.peer.n) { continue }
            let entry = try await f.get("out-entry-\(n)")
            let alias = try #require(c.group.activeMembers.first(where: { $0.entry == entry })?.alias)
            let sink = local ? nil : ProbeAudioSink(threshold: 0.004, frequency: frequency(n), historyLimit: 8192)
            var counters: DecoderCounters?
            if let sink {
                try await c.peer.listen(alias: alias, sink)
                let participant = media.room.remoteParticipants[Participant.Identity(from: alias)]
                let track = try #require(participant?.trackPublications.values.first?.track as? RemoteAudioTrack)
                await track.set(reportStatistics: true)
                counters = DecoderCounters(track)
            }
            // The SDK exposes a subscription before the first encoded frame
            // registers its receiver with the transform.
            try await until("steady audio transform") {
                try c.peer.check()
                return !adapter.times(for: alias).isEmpty
            }
            let tracks = adapter.times(for: alias)
            try #require(tracks.count == 1)
            row.append(Path(name: local ? "tx-\(n)" : "\(n)->\(c.peer.n)", times: tracks[0], sink: sink, counters: counters))
        }
        paths.append(row)
    }
    let sinks = paths.flatMap { $0.compactMap(\.sink) }
    let counters = paths.flatMap { $0.compactMap(\.counters) }
    let sampleCounters = Task {
        while !Task.isCancelled {
            for c in counters { c.record() }
            try await Task.sleep(for: .milliseconds(250))
        }
    }
    defer { sampleCounters.cancel() }
    try await until("complete authorization and audio reports") {
        for c in calls { try c.peer.check() }
        return calls.allSatisfy { c in
            c.group.security.level == expected && c.group.memberAudio?.count == count - 1 &&
                c.call.members.count == count && c.call.members.allSatisfy { $0.audio != nil }
        } && sinks.allSatisfy { $0.voicedBuffers >= 100 }
    }
    try await barrier("steady-reports")
    let changes = engine.changes.withLock { $0 }
    let traces = try calls.map { c in
        c.observeControls()
        return try RotationTrace(c.group)
    }
    let initial = calls.map { $0.call.members.map(\.audio) }
    var rounds = calls.map { $0.group.active }
    var failures = 0
    for sink in sinks { sink.beginContinuityCheck() }
    let start = Instant.now
    for n in 1...rotations {
        try await until("scheduled cycle \(n)", seconds: 80) {
            for c in calls { try c.peer.check() }
            return calls.indices.allSatisfy { i in
                calls[i].group.active != rounds[i] && traces[i].activations.count == n
            }
        }
        let centers = try traces.map { try #require($0.activations.last) }
        try await Task.sleep(until: try #require(centers.max()) + .milliseconds(5600), clock: .continuous)
        try #require(engine.changes.withLock { $0 } == changes)
        for i in calls.indices {
            let c = calls[i], center = centers[i]
            try c.peer.check()
            try #require(c.call.isConnected && c.call.security.level == expected && c.call.members.map(\.audio) == initial[i])
            try #require(c.switches == 0 && c.trackEvents.changes.withLock { $0 } == 0)
            try #require(c.call.isMuted == !speakers.contains(c.peer.n) && c.call.listening == listening(c.peer.n))
            let timing = try #require(c.group.rotationSample)
            let activated = timing.activated
            print("Measured activation", n, "member", c.peer.n,
                  "challenge_age_us", us(timing.challenge.duration(to: activated)),
                  "frozen_age_us", us(timing.frozen.duration(to: activated)),
                  "decision_age_us", us(timing.decision.duration(to: activated)),
                  "native_us", us(c.group.cutover.duration(to: activated)),
                  "publish_us", us(activated.duration(to: center)),
                  "old_grant_us", us(activated.duration(to: timing.previousEnd)),
                  "new_grant_us", timing.grantedUntil.map { us(activated.duration(to: $0)) } ?? 0,
                  "proof_us", timing.proofUntil.map { us(activated.duration(to: $0)) } ?? 0)
            for event in c.group.earlyPermits {
                print("Measured renewal", n, "member", c.peer.n, event.request ? "request_us" : "grant_us",
                      us(activated.duration(to: event.instant)))
            }
            guard case let .current(info, seconds) = c.group.rotationStatus else { throw MLSError.rejected }
            try #require(info.number == n + 1 && info.members == count && info.reason == .scheduled && seconds > 0)
            for offset in [-15, 0] {
                let mid = center + .seconds(offset)
                let window = (mid - .seconds(5))...(mid + .seconds(5))
                let series = offset == 0 ? "cutover" : "control"
                for path in paths[i] {
                    let (input, accepted, _, _, _) = path.times.read()
                    let before = try clock.sample(input, window), after = try clock.sample(accepted, window)
                    let crossing = try clock.sample(accepted, mid...mid)
                    let copies = path.times.rejectedCopies().count { window.contains(clock.instant($0)) }
                    print("Measured", series, n, path.name, "transform_us", us(before.worst.length),
                          "authorized_us", us(after.worst.length), "frames", after.buffers,
                          "across_center_us", us(crossing.worst.length),
                          "first_after_us", us(mid.duration(to: crossing.worst.end)),
                          "copy_rejected", copies, "worst_end_us", us(center.duration(to: after.worst.end)))
                    if let sink = path.sink {
                        let missing = path.times.missedFrames().filter { window.contains(clock.instant($0.when)) }
                        print("Measured", series, n, path.name, "rx_invalid", missing.count { $0.invalid },
                              "rx_ignored", missing.count { !$0.invalid })
                        let renders = try clock.sample(sink.renderTimes.withLock { $0 }, window)
                        let wave = try sink.sample(window)
                        let middle = try sink.sample(mid...mid)
                        print("Measured", series, n, path.name, "render_us", us(renders.worst.length),
                              "tone_p50_us", us(wave.median), "tone_p95_us", us(wave.p95),
                              "tone_max_us", us(wave.worst.length), "over", wave.over.count,
                              "tone_center_us", us(middle.worst.length),
                              "worst_end_us", us(center.duration(to: wave.worst.end)))
                        try sink.reportLevels(series, n, path.name, window)
                        path.counters?.report(series, n, path.name, window)
                        failures += wave.over.count
                    } else {
                        let pcm = try clock.sample(capture.ticks.withLock { $0 }, window)
                        print("Measured", series, n, path.name, "capture_us", us(pcm.worst.length))
                        let packets = path.times.packets().filter { window.contains(clock.instant($0.when)) }
                        let rejected = packets.filter { $0.reason != 0 }
                        print("Measured", series, n, path.name, "rejected", rejected.count,
                              "gate_unavailable", rejected.count { $0.reason == 1 },
                              "old_source", rejected.count { $0.reason == 2 },
                              "after_gate", rejected.count { $0.reason == 3 },
                              "max_age_ms", packets.map(\.ageMS).max() ?? 0)
                    }
                }
            }
        }
        print("Measured steady round", n, "members", count, "scene", scene,
              "install spread us", us(try #require(centers.min()).duration(to: #require(centers.max()))))
        rounds = calls.map { $0.group.active }
        try await barrier("steady-report-\(n)")
    }
    reportContinuity("steady", sinks, from: start)
    reportRTP("steady", peers, since: start)
    for trace in traces { try trace.finish(expected: rotations) }
    try await barrier("steady-done")
    for c in calls.reversed() {
        c.peer.refresh?.cancel()
        c.call.leave()
        await c.call.cleanup?.value
        c.peer.api.close()
    }
    try #require(failures == 0)
}

@MainActor private func measureBaseline(_ peers: [Peer], room: String, cycles: Int) async throws {
    let f = Fixture()
    let controls = try #require(Int(try await f.text("controls")))
    let visitor = f.has("mac-visitor") ? 0 : 1, originalCount = f.participantCount - 1
    let partner = visitor == 1 ? 0 : 1
    // Larger rooms use two active microphones. All other original callers listen.
    let speakerCount = originalCount >= 4 ? 2 : originalCount
    try AudioManager.shared.setManualRenderingMode(true)
    if peers[0].n == visitor {
        return try await measureVisitor(peers[0], room: room, cycles: cycles, controls: controls, speakers: speakerCount, partner: partner)
    }
    try #require(peers.count == originalCount)
    var calls = [OriginalCall]()
    func ready(_ count: Int, except old: String? = nil) async throws {
        try await until("same permitted roster of \(count)", seconds: 85) {
            for c in calls { try c.peer.check() }
            return calls.allSatisfy { $0.call.isConnected && $0.group.entries.count == count && $0.group.active != old &&
                $0.group.active == calls[0].group.active }
        }
    }
    for p in peers {
        calls.append(try await OriginalCall(p, room: room))
        try await ready(calls.count)
    }

    let audio = AudioManager.shared, capture = CaptureTicks(), inject = Mutex([UInt64]())
    let mainTicks = Mutex([UInt64]())
    let mainProbe = Task { @MainActor in
        while !Task.isCancelled {
            mainTicks.withLock { $0.append(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) }
            try await Task.sleep(for: .milliseconds(20))
        }
    }
    defer { mainProbe.cancel() }
    let engine = EngineStartsAndStops()
    audio.set(engineObservers: [engine, audio.mixer])
    audio.add(localAudioRenderer: capture)
    defer { audio.remove(localAudioRenderer: capture); audio.set(engineObservers: [audio.mixer]) }
    let tone = try syntheticVoice(lead: .milliseconds(150)) {
        inject.withLock { $0.append(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) }
    }
    defer { tone.cancel() }
    // Each real device has one capture processor. The synthetic clients share
    // it, so its owner (the last connected caller) must be a live talker.
    let speakers = speakerCount == originalCount ? calls : [calls[0], calls[originalCount - 1]]
    for c in speakers {
        c.call.toggleMicrophone()
        try await until("published microphone") {
            try c.peer.check()
            if let error = c.call.error { throw error }
            return !c.call.isChangingMicrophone && c.call.isMicrophoneEnabled
        }
        c.local = try #require(c.peer.media.room.localParticipant.trackPublications.values.first as? LocalTrackPublication)
        c.localTrack = try #require(c.local?.track as? LocalAudioTrack)
    }
    for c in calls {
        for speaker in speakers where speaker !== c { try await c.listen(to: speaker) }
        c.observeControls()
    }
    let paths = calls.flatMap(\.publications)
    do {
        try await until("original tone and capture before either edge") {
            capture.ticks.withLock { $0.count > 125 } && paths.allSatisfy { $0.sink.voicedBuffers > 125 }
        }
    } catch {
        print("Measured source capture", capture.ticks.withLock { $0.count }, "decoded", paths.map { $0.sink.voicedBuffers })
        throw error
    }
    let clock = ReceiptClock()
    func route() async throws -> [String] {
        try await CallAudioQueue.perform { [AudioManager.shared.inputDevice.deviceId, AudioManager.shared.outputDevice.deviceId] }
    }
    let originalRoute = try await route(), starts = engine.changes.withLock { $0 }
    let processor = try #require(audio.capturePostProcessingDelegate as? CaptureAudioProcessor)
    var failures = 0
    func report(_ label: String, from start: Instant, until end: Instant? = nil, fixed: Instant? = nil) async throws {
        let centers = try calls.map { try fixed ?? $0.trace.time("activated") }
        let tail = max(try #require(centers.max()) + .seconds(1), end ?? .now)
        let span = start...(end ?? tail)
        try await Task.sleep(until: tail + .milliseconds(150), clock: .continuous)
        try await until("samples after measurement") { paths.allSatisfy { ($0.sink.lastSignalAt ?? tail) > tail } }
        for (c, center) in zip(calls, centers) {
            failures += try c.report(label, center: center, full: span, clock: clock)
            let member = label + " original-\(c.peer.n)"
            let captured = try clock.report(capture.ticks.withLock { $0 }, member + " capture", full: span, center: center)
            try #require(captured.whole.buffers > 0)
            try clock.report(inject.withLock { $0 }, member + " injection", full: span, center: center)
            try clock.report(mainTicks.withLock { $0 }, member + " main", full: span, center: center)
        }
        let currentRoute = try await route()
        try #require(engine.changes.withLock { $0 } == starts && currentRoute == originalRoute)
        try #require(audio.capturePostProcessingDelegate as? CaptureAudioProcessor === processor)
    }
    for i in 1...controls {
        let old = try #require(calls[0].group.active)
        for c in calls { c.begin() }
        let start = Instant.now
        try await ready(originalCount, except: old)
        try await report("scheduled-\(i)", from: start)
    }
    try f.put("out-controls-done")
    let bundle = try await DeviceBundle(CBOR.decode(f.get("out-device-\(visitor)")))
    let visitorID = try peers[0].api.native.verify(bundle).id
    let verifier = peers[0]
    for i in 1...cycles {
        for c in calls { c.begin() }
        let start = Instant.now, center = start + .seconds(1)
        try await report("steady-\(i)", from: start, until: center + .seconds(1), fixed: center)
        for kind in ["verified", "trusted"] {
            let label = "\(kind)-\(i)"
            if kind == "verified" {
                verifier.withheld.insert(visitorID)
                try await verifier.renewTrust()
            }
            try f.put("out-prepare-" + label)
            _ = try await f.get("out-prepared-" + label)
            for c in calls { c.begin() }
            let start = Instant.now
            try f.put("out-go-" + label)
            if kind == "verified" {
                _ = try await f.get("out-compare-" + label)
                try await verifier.pair(with: visitor, repeatInRoom: true, attempt: "-\(i)")
                verifier.withheld.remove(visitorID)
                try await verifier.renewTrust()
            }
            _ = try await f.get("out-ready-" + label)
            let end = Instant.now
            _ = try await f.get("out-heard-" + label)
            try await ready(originalCount + 1)
            try await report(label, from: start, until: end)
            try f.put("out-leave-" + label)
            _ = try await f.get("out-left-" + label)
            try await ready(originalCount)
            // Let the zero-grace departure and decoder recovery finish before
            // opening another join window. The barriers never include a leave.
            try await Task.sleep(for: .seconds(3))
        }
    }
    print("Measured join verdict failing_path_or_lease_checks=\(failures)")
    for c in calls.reversed() {
        c.peer.refresh?.cancel()
        c.call.leave()
        await c.call.cleanup?.value
        c.peer.api.close()
    }
    try #require(failures == 0)
}
#endif

// The driver writes the rotations fixture only for extended and continuous runs.
// Each host owns only its local clients. Synchronize observations before
// the visitor leaves so even a fast commit cannot hide an intermediate roster.
@MainActor private func checkAdmissionPaths(_ peers: [Peer], room: String, visitor: Int, missing: [Int],
                                            oneSided: Bool = false) async throws {
    let f = Fixture(), host = peers[0].n
    let callers = peers.filter { $0.n < visitor }, joined = peers.filter { $0.n <= visitor }
    let d = peers.first { $0.n == visitor }
    func observed(_ step: String) async throws {
        let name = "out-admission-\(visitor)-\(step)-"
        try f.put(name + String(host))
        _ = try await f.get(name + String(1 - host))
    }
    func ready(_ clients: [Peer], count: Int) async throws {
        try await until("permitted roster of \(count)") {
            for p in clients { try p.check() }
            return clients.allSatisfy { $0.group?.permitted == true && $0.group?.entries.count == count }
        }
    }
    try await ready(callers, count: visitor)
    var devices = [Int: Data]()
    for n in missing + [visitor] {
        let bundle = try await DeviceBundle(CBOR.decode(f.get("out-device-\(n)")))
        devices[n] = try peers[0].api.native.verify(bundle).id
    }
    let visitorID = try #require(devices[visitor])
    d?.withheld = Set(missing.compactMap { devices[$0] })
    if !oneSided {
        for p in callers where missing.contains(p.n) {
            p.withheld.insert(visitorID)
            try await p.renewTrust()
        }
    }
    try await observed("prepared")
    try await d?.join(room)
    let originalEntry = d?.group?.admission.entry
    for (i, n) in missing.enumerated() {
        let name = "out-admission-\(visitor)-compare-\(n)"
        if let d {
            let g = try #require(d.group)
            let remaining = Set(missing[i...].compactMap { devices[$0] })
            try await until("only outstanding device pairs need verification") {
                try d.check()
                let entries = Set(g.members.filter { remaining.contains($0.device) }.map(\.entry))
                let unmatched = g.security.mine.filter { $0.status == .checkDevice }
                return g.permitted && g.entries.count == visitor + 1 && Set(unmatched.map(\.second)) == entries
                    && unmatched.count == remaining.count && g.security.mine.count { $0.status == .complete } == visitor - remaining.count
            }
            try #require(g.requests.isEmpty && g.security.level == .limited && g.verificationTargets.count == visitor)
            if i == 0 { try await d.send("before verification \(visitor)") }
            try f.put(name)
        }
        _ = try await f.get(name)
        let comparisons = peers.filter { $0.n == n || $0.n == visitor }.map { p in
            Task {
                let other = p.n == n ? visitor : n
                try await p.pair(with: other, repeatInRoom: true)
                p.withheld.remove(try #require(devices[other]))
                try await p.renewTrust()
            }
        }
        for comparison in comparisons { try await comparison.value }
    }
    try await ready(joined, count: visitor + 1)
    if let d {
        try #require(d.group?.admission.entry == originalEntry)
        try await d.send("joined after verification \(visitor)")
    }
    try await until("mutual verification without a second admission") {
        joined.allSatisfy { $0.group?.security.level == .verified }
    }
    try await until("callers receive the visitor's new-round text") {
        callers.allSatisfy { $0.chat.messages.contains { $0.text == "joined after verification \(visitor)" && $0.delivery == .received } }
    }
    try await observed("verified")
    if let d {
        d.refresh?.cancel()
        let g = try #require(d.group)
        try #require(try await g.withdraw().value == .admission)
    }
    try await ready(callers, count: visitor)
    try #require(callers.allSatisfy { $0.group!.graceUntil <= .now })
    try await observed("departed")
    try await d?.join(room)
    try await ready(joined, count: visitor + 1)
    if let d {
        try #require(d.group?.admission.entry != originalEntry && d.group?.requests.isEmpty == true)
        try await until("verified on return") { d.group?.security.level == .verified }
    }
    try await observed("trusted")
    print("PASS admission", visitor, "->", visitor + 1, "before verification, then verified rejoin")
}

@MainActor @Test(.timeLimit(Fixture().has("steady") ? .minutes(130) : (Fixture().extended || Fixture().physical || Fixture().has("baseline") ? .minutes(83) : .minutes(18))))
func roomThroughDocker() async throws {
    let f = Fixture()
    let extended = f.extended
    let rotations = extended ? Int(try await f.text("rotations")) ?? 0 : 2
    let limit = f.has("steady") ? 100 : 30
    try #require((1...limit).contains(rotations))
    let site = try await ServerConnection(invite: f.text("invite"))
    let host = f.physical ? try #require(URL(string: site.origin)?.host) : "localhost"
    let trust = try await FixtureTrust(f.get("anchor.der"), host: host)
    let count = f.participantCount
    let hosts = f.physical ? [0, 1, 2] : [0, 1]
    let indices: [Int]
    #if os(iOS)
    if f.physical { indices = f.has("helpers") ? [2, 3, 4] : [1] }
    else { indices = f.has("mac-visitor") ? Array(1..<count) : [1] }
    #else
    indices = f.physical || f.has("mac-visitor") ? [0] : [0] + Array(2..<count)
    #endif
    var peers = [Peer]()
    let password = Data("read the saved backup again".utf8)
    for n in indices {
        if n != 0 { _ = try await f.get("out-bootstrap-done") }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.waitsForConnectivity = f.physical
        let session = URLSession(configuration: configuration, delegate: trust, delegateQueue: nil)
        let api = try await APIClient.connect(site, floor: 0, clock: FixtureTime().makeClock(), session: session)
        var draft = try await Enrollment.register(api.native, name: "Member \(n)", password: password)
        let backup = f.dir.appending(path: "\(n).chirpkey")
        try #require(draft.backup).write(to: backup)
        try await draft.readBack(api.native, file: RecoveryFile.read(backup), password: password)
        try FileManager.default.removeItem(at: backup)
        let receipt = try await draft.prepared().submit(api)
        let local = draft.device
        #if CHIRP_JOIN_TIMING
        let peer = Peer(n, api, local, media: measuredMedia())
        #else
        let peer = Peer(n, api, local)
        #endif
        peers.append(peer)
        try f.put("out-device-\(n)", local.bundle.cbor.data)
        try f.put("out-request-\(n)", Data((receipt.id + "\n" + receipt.fingerprint).utf8))
        if n == 0 {
            _ = try await f.get("out-bootstrap-done")
            let me = try await api.authenticate(local)
            try #require(me.admin)
            try await peer.action("/admin/room/create", ["name": .text("Voice")])
            let rooms = try await LobbyRoom.rooms(api.post("/state"))
            let room = try #require(rooms.first { $0.name == "Voice" })
            try await peer.action("/admin/room/password", ["room": .text(room.id), "password": .text("room pass")])
            try f.put("out-room", Data(room.id.utf8))
        }
    }
    let main = peers[0]
    if main.n == 0 {
        for n in 1..<count {
            let request = try await f.text("out-request-\(n)").components(separatedBy: "\n")
            try #require(request.count == 2)
            try await main.action("/admin/approve", ["request": .text(request[0]), "fingerprint": .text(request[1])])
            try f.put("out-approved-\(n)")
        }
    }
    for peer in peers where peer.n != 0 {
        _ = try await f.get("out-approved-\(peer.n)")
        _ = try await peer.api.authenticate(peer.local)
    }
    print("Registered and authenticated", indices)
    let room = try await f.text("out-room")
    // Even test accounts can only compare codes as formal members of the
    // same room. No SFU publication is necessary in this setup round.
    func barrier(_ step: String) async throws {
        let file = "out-setup-\(step)-"
        try f.put(file + String(main.n))
        for other in hosts where other != main.n { _ = try await f.get(file + String(other)) }
    }
    try await barrier("authenticated")
    for n in 0..<count {
        if let p = peers.first(where: { $0.n == n }) {
            let trust = try await p.authorization()
            let entry = try await p.api.reserve(room: room, password: "room pass")
            let g = try p.makeGroup(entry, trust: trust)
            p.group = g
            g.failed = { [weak p] in p?.error = $0 }
            g.start()
            p.refreshTrustPeriodically()
            try await until("setup admission \(n)") { try p.check(); return g.permitted && g.entries.count == n + 1 }
        }
        try await barrier("joined-\(n)")
    }
    try await until("all setup members confirmed") {
        for p in peers { try p.check() }
        return peers.allSatisfy { $0.group?.verificationTargets.count == count - 1 && $0.group?.permitted == true }
    }
    for a in 0..<(count - 1) {
        for b in (a + 1)..<count {
            let jobs = peers.filter { $0.n == a || $0.n == b }.map { p in
                Task { try await p.pair(with: p.n == a ? b : a) }
            }
            for job in jobs { try await job.value }
            try await barrier("paired-\(a)-\(b)")
        }
    }
    for p in peers {
        try #require(p.friends.count == count - 1)
        try await p.renewTrust()
    }
    try await until("all pairs mutually verified") {
        for p in peers { try p.check() }
        return peers.allSatisfy { $0.group?.security.level == .verified && $0.group?.security.done == count * (count - 1) / 2 }
    }
    try await barrier("confirmed")
    // Release in reverse order. Wait for each remaining roster to reform
    // before starting the next removal, including on physical test hosts.
    for n in (0..<count).reversed() {
        if let p = peers.first(where: { $0.n == n }) {
            p.refresh?.cancel()
            let g = try #require(p.group)
            try #require(try await g.withdraw().value == .admission)
            p.group = nil
        }
        try await barrier("left-\(n)")
        try await until("setup release \(n)") {
            for p in peers { try p.check() }
            return peers.filter { $0.n < n }.allSatisfy { $0.group?.entries.count == n && $0.group?.permitted == true }
        }
        try await barrier("released-\(n)")
    }
    print("PASS pairwise in-room PQ-SAS, signed status and full trust reports", indices)
    if f.physical {
        #if DEBUG
        try await checkDeviceRoom(peers, room: room)
        print("PASS device room")
        return
        #else
        throw Timeout(step: "Device room checks need Debug stage timestamps")
        #endif
    }
    if f.has("steady") {
        #if CHIRP_JOIN_TIMING
        try await measureSteady(peers, room: room, rotations: rotations, barrier: barrier)
        print("PASS Stage 5 steady", indices)
        return
        #else
        throw Timeout(step: "Build the isolated rotation measurement scheme")
        #endif
    }
    if f.has("waiting-only") {
        try AudioManager.shared.setManualRenderingMode(true)
        try await checkWaitingIsolation(peers, room: room)
        print("PASS Stage 5 waiting comparison", indices)
        return
    }
    if f.has("baseline") {
        let cycles = Int(try await f.text("baseline")) ?? 0
        try #require(!extended && (1...30).contains(cycles))
        #if CHIRP_JOIN_TIMING
        try await measureBaseline(peers, room: room, cycles: cycles)
        print("PASS Stage 5", indices)
        return
        #else
        throw Timeout(step: "Build the isolated join timing scheme")
        #endif
    }
    if f.has("rejoins") {
        let cycles = Int(try await f.text("rejoins")) ?? 0
        try #require(!extended && (1...30).contains(cycles))
        try await exerciseRejoins(peers, room: room, cycles: cycles)
        print("PASS Stage 5", indices)
        return
    }
    if main.n == 0 { try await main.visitForPresenceCheck() }
    if main.n == 1 { try await main.checkCallAndPresence(); try await checkThreePeers(peers, room: room) }
    try AudioManager.shared.setManualRenderingMode(true)
    // On failure keep the isolated host in synthetic mode until it exits.
    // Switching devices while publications are live can block WebRTC teardown.
    if main.n == 0 { try await checkThreePeers(peers, room: room) }
    #if os(macOS)
    try await checkAdditionMedia(peers, room: room)
    #endif
    try await checkWaitingIsolation(peers, room: room)
    if main.n == 0 {
        do { _ = try await main.api.reserve(room: room, password: "wrong"); throw MLSError.rejected }
        catch let e as ClientFailure { try #require(e.httpStatus == 403) }
        try await main.join(room)
        try await until("solo activation") { try main.check(); return main.group?.permitted == true }
        try await main.connect()
        try f.put("out-solo")
    } else {
        _ = try await f.get("out-solo")
    }
    try await checkAdmissionPaths(peers, room: room, visitor: 1, missing: [0])
    if main.n == 1 {
        try await main.connect()
    }
    for p in peers where p.n == 2 { try await p.join(room) }
    try await checkAdmissionPaths(peers, room: room, visitor: 3, missing: [0, 1, 2])
    for p in peers where (4..<9).contains(p.n) { try await p.join(room) }
    try await checkAdmissionPaths(peers, room: room, visitor: 9, missing: [1], oneSided: true)
    try await until("ten admitted") {
        for p in peers { try p.check() }
        return peers.allSatisfy { $0.group?.entries.count == 10 && $0.group?.permitted == true }
    }
    for p in peers {
        if p.n > 1 { try await p.connect() }
        try f.put("out-entry-\(p.n)", #require(p.group).admission.entry)
    }
    try await until("ten LiveKit sessions") {
        for p in peers { try p.check() }
        return peers.allSatisfy { $0.media.room.remoteParticipants.count == 9 && $0.group?.activeMembers.compactMap(\.alias).count == 10 }
    }
    print("PASS ten admitted, ten LiveKit sessions over /room/signal", indices)
    let g = try #require(main.group)
    var start = try #require(main.switches.last)
    var previous = try #require(g.confirmation)
    let other = 1 - main.n
    // Set two independent levels on a third listener before the Mac publishes.
    var expectedGains = [String: Double]()
    if main.n == 0 {
        let listener = peers[1]
        let group = try #require(listener.group)
        let members = group.activeMembers.map { CallMember($0, identity: group.identity(for: $0), participants: []) }
        var mix = CallPlayback()
        for (sender, percent) in [(0, 0.0), (1, 150.0)] {
            let entry = try await f.get("out-entry-\(sender)")
            let alias = try #require(group.activeMembers.first { $0.entry == entry }?.alias)
            mix.setVolume(percent, for: entry.hexString, in: members)
            expectedGains[alias] = percent / 100
        }
        listener.media.setPlayback(mix)
    }
    let tone = try syntheticVoice(frequency: main.n == 0 ? 528 : 880, lead: .milliseconds(150))
    defer { tone.cancel() }
    try await main.publishVoice()
    var paths = [(Peer, String, ProbeAudioSink)]()
    for p in peers {
        let sink = ProbeAudioSink(threshold: 0.004, frequency: other == 0 ? 528 : 880)
        paths.append((p, try await p.listen(other, sink), sink))
    }
    if extended && main.n == 0 {
        for p in peers.dropFirst() {
            let sink = ProbeAudioSink(threshold: 0.004, frequency: 528)
            paths.append((p, try await p.listen(0, sink), sink))
        }
    }
    let sinks = paths.map { $0.2 }
    try await until("decoded remote tones") {
        for p in peers { try p.check() }
        return sinks.allSatisfy { $0.voicedBuffers > 25 }
    }
    for (alias, gain) in expectedGains { try await requireGain(gain, for: alias, in: peers[1].media) }
    try f.put("out-audio-\(main.n)")
    _ = try await f.get("out-audio-\(other)")
    try await main.send("ChirpChatV6 \(main.n) 🌲")
    try await until("bidirectional text") {
        peers.allSatisfy { p in p.chat.messages.contains { $0.text == "ChirpChatV6 \(other) 🌲" && $0.delivery == .received } }
    }
    print("PASS encrypted bidirectional tone playback and text", indices)
    let traces = try await rotationTraces(peers.map { try #require($0.group) })
    for sink in sinks { sink.beginContinuityCheck() }
    let measuredFrom = ContinuousClock.now
    let transfers = peers.map { p in Task {
        if p.n == 0 { try await p.upload() } else { try await p.download() }
        print("Measured transfer complete", p.n, "at us", us(measuredFrom.duration(to: .now)))
    } }
    reportRTP("ten start", peers, since: measuredFrom)
    var worst = Duration.zero
    for number in 1...rotations {
        var sawPreparation = false
        try await until("60 s switch", seconds: 85) {
            for p in peers { try p.check() }
            if case let .current(info, _) = g.rotationStatus, info.rotating {
                try #require(info.number == number && info.members == 10)
                sawPreparation = true
            }
            return peers.allSatisfy { $0.group?.active != start.0 && $0.group?.permitted == true }
        }
        guard case let .current(info, seconds) = g.rotationStatus else { throw MLSError.rejected }
        try #require(sawPreparation && info.number == number + 1 && info.reason == .scheduled && seconds > 0)
        let next = try #require(main.switches.last)
        let elapsed = start.1.duration(to: next.1)
        try #require(elapsed > .seconds(58) && elapsed < .seconds(64))
        let nextConfirmation = try #require(g.confirmation)
        try #require(nextConfirmation.count == 48 && nextConfirmation != previous)
        previous = nextConfirmation
        try await Task.sleep(until: next.1 + .milliseconds(5150), clock: .continuous)
        let window = (next.1 - .seconds(5))...(next.1 + .seconds(5))
        let gap = try #require(sinks.map { try $0.sample(window).worst.length }.max())
        worst = max(worst, gap)
        for (alias, gain) in expectedGains { try await requireGain(gain, for: alias, in: peers[1].media) }
        print("Measured rotation", elapsed, "maximum decoded tone gap at switch", gap)
        start = next
    }
    reportRTP("ten end", peers, since: measuredFrom)
    reportContinuity("ten", sinks, from: measuredFrom)
    for trace in traces { try trace.finish(expected: rotations) }
    try #require(worst < .milliseconds(100))
    if main.n == 0 {
        peers[1].media.setPlayback(CallPlayback())
        for alias in expectedGains.keys { try await requireGain(1, for: alias, in: peers[1].media) }
        print("PASS independent member volumes across subscription and rotations")
    }
    for job in transfers { try await job.value }
    if f.has("network") { try await exerciseNetwork(f, peers, paths) }
    for p in peers { p.fullRound = p.group?.active }
    let before = try #require(g.active)
    let beforeSession = try #require(g.audience?.session)
    if main.n == 0 {
        _ = try await f.get("out-kick-ready")
        let entry = try await f.get("out-entry-1")
        let fields: [String: CBOR] = ["room": .text(room), "entry_id": .text(entry.hexString)]
        let intent = try await main.api.prepareAdmin("/admin/room/kick", fields)
        let kicked = ContinuousClock.now
        try await main.api.confirmAdmin(intent)
        // The administrator already knows the exact removed entry even
        // when the room stream has not delivered the replacement roster.
        try #require(main.retired && !main.oldKeyAfterRemoval)
        try await until("immediate old key refusal", seconds: 3) { peers.allSatisfy(\.retired) }
        let delay = kicked.duration(to: .now)
        try #require(peers.allSatisfy { !$0.oldKeyAfterRemoval })
        try await until("nine survivors") {
            for p in peers { try p.check() }
            return peers.allSatisfy { $0.group?.entries.count == 9 && $0.group?.active != before && $0.group?.permitted == true }
        }
        let surviving = ProbeAudioSink(threshold: 0.004, frequency: 528)
        try await peers[1].listen(0, surviving)
        let count = sinks[0].voicedBuffers
        try await until("survivors hear new epoch", seconds: 5) { surviving.voicedBuffers > 50 }
        try #require(sinks[0].voicedBuffers == count)
        _ = try await f.get("out-kicked")
        print("PASS kick, zero old receive grace, nine survivors rekeyed, removal observed in", delay)
    } else {
        try f.put("out-kick-ready")
        try await until("kicked stream closed", seconds: 30) { main.lostAt != nil }
        try #require(g.stopped && !g.permitted && main.chat.messages.isEmpty)
        try #require(g.rotationStatus == .unavailable)
        #expect(throws: MLSError.self) { try g.core.mediaSession().bind(entry: g.admission.entry, transmit: true) }
        #expect(g.stagedRound == nil)
        do { _ = try await main.api.permit(g.admission, session: beforeSession, round: before, boxes: .array([]), trustBoxes: .array([])); throw MLSError.rejected }
        catch let e as ClientFailure { try #require([403, 404, 409].contains(e.httpStatus ?? 0)) }
        try f.put("out-kicked")
        print("PASS kicked iOS entry denied, keys and chat cleared")
    }
    if main.n == 0 {
        if extended {
            // These five peers share the same process-wide synthetic input.
            // Keep the audio engine running across the preceding publisher's
            // departure. Gate the turns independently on each admission.
            for p in peers.suffix(5) {
                try await p.publishVoice()
                p.media.revokeMicrophone()
            }
        } else { tone.cancel() }
        // Reproduce the original teardown order, including the first lost
        // tunnel. Every survivor must remain usable until its own turn.
        for (i, p) in peers.enumerated() {
            try p.check()
            let remaining = peers.dropFirst(i + 1)
            let old = try #require(p.group?.active)
            if i == 0 {
                let voice = try #require(p.media.room.e2eeManager?.options?.encodedAudio)
                try #require(!voice.isRetired)
                p.api.close()
                // Check before yielding to room delegates or calling stop().
                try #require(voice.isRetired)
            }
            await p.stop()
            if remaining.isEmpty { break }
            try await until("survivors after tunnel close") {
                for q in remaining { try q.check() }
                return remaining.allSatisfy {
                    $0.group?.entries.count == remaining.count && $0.group?.active != old &&
                    $0.group?.permitted == true && $0.media.isConnected
                }
            }
            if extended && remaining.count == 5 {
                do { try await exerciseFive(Array(remaining)) }
                catch {
                    reportRTP("five interrupted", Array(remaining), since: .now)
                    throw error
                }
            }
            if extended && remaining.count == 2 { try await exerciseTwo(Array(remaining), rotations: rotations) }
            if let sender = remaining.first, remaining.count > 1 {
                let text = "survivors-\(remaining.count)"
                try await sender.send(text)
                try await until("survivors receive") {
                    remaining.dropFirst().allSatisfy { $0.chat.messages.last?.text == text }
                }
            }
        }
        print("PASS tunnel loss, eight survivors rekeyed and chatted, checked every departure down to one")
    } else { await main.stop() }
    try AudioManager.shared.setManualRenderingMode(false)
    print("PASS Stage 5", indices)
}
