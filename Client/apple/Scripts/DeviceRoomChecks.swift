#if DEBUG
import AVFoundation
import ChirpMLS
import ChirpVoiceAdapter
import Combine
import Foundation
import LiveKit
import SwiftUI
import Synchronization
import Testing
@testable import Chirp

// Keep only local stage times and the first decoded marker. The downstream
// renderer never writes PCM, and a track must have passed native authentication.
private final class DeviceArrival: NSObject, RoomDelegate, @unchecked Sendable {
    private final class Marker: NSObject, AudioRenderer, @unchecked Sendable {
        let sink = ProbeAudioSink(threshold: 0.002, frequency: 528)
        let alias: String
        let adapter: VoiceAdapter
        init(_ alias: String, _ adapter: VoiceAdapter) {
            self.alias = alias
            self.adapter = adapter
        }
        func render(pcmBuffer: AVAudioPCMBuffer) {
            if adapter.session.chirpLastAuthenticatedVoiceNS(for: alias) != nil {
                sink.render(pcmBuffer: pcmBuffer)
            }
        }
    }
    private let markers = Mutex([String: Marker]())
    let stages = Mutex([String: Instant]())
    func room(_ room: Room, didUpdateConnectionState state: ConnectionState, from old: ConnectionState) {
        if state == .connected || state == .connecting {
            let key = state == .connecting ? "connecting" : "connected"
            stages.withLock { if $0[key] == nil { $0[key] = .now } }
        }
    }
    func room(_ room: Room, participant: RemoteParticipant, didSubscribeTrack publication: RemoteTrackPublication) {
        guard let alias = participant.identity?.stringValue, let track = publication.track as? RemoteAudioTrack,
              publication.encryptionType == .gcm,
              let adapter = room.e2eeManager?.options?.encodedAudio as? VoiceAdapter else { return }
        let marker = Marker(alias, adapter)
        markers.withLock { $0[alias] = marker }
        track.add(audioRenderer: marker)
    }
    func firstMarker(_ alias: String) -> Instant? { markers.withLock { $0[alias]?.sink.firstSignalAt } }
}

// The listening run displays the real room and candidate views. The two
// operator actions delimit the join tap and the face-to-face comparison.
@MainActor private final class ListeningPanel: ObservableObject {
    @Published var code: String?
    @Published var joinTapped: Instant?
    var comparison: Bool?
    private let app = ApplicationSession(savedInvite: "")
    #if os(iOS)
    private var window: UIWindow?
    #else
    private var window: NSWindow?
    #endif

    func show(_ call: CallController, visitor: Bool) throws {
        let view = ListeningView(panel: self, call: call, app: app, visitor: visitor)
        #if os(iOS)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive })
        let host = UIWindow(windowScene: scene)
        host.windowLevel = .alert
        host.rootViewController = UIHostingController(rootView: view)
        host.makeKeyAndVisible()
        #else
        let host = NSWindow(contentViewController: NSHostingController(rootView: view))
        host.title = "Chirp · 真机试听"
        host.setContentSize(NSSize(width: 840, height: 620))
        host.center()
        host.makeKeyAndOrderFront(nil)
        NSApp.activate()
        #endif
        window = host
    }

    func close() {
        #if os(iOS)
        window?.isHidden = true
        #else
        window?.orderOut(nil)
        #endif
        window = nil
    }

    func compare(_ value: String) async throws {
        code = value
        defer { code = nil }
        try await until("operator comparison", seconds: 180) { comparison != nil }
        try #require(comparison == true)
    }
}

private struct ListeningView: View {
    @ObservedObject var panel: ListeningPanel
    @ObservedObject var call: CallController
    let app: ApplicationSession
    let visitor: Bool

    var body: some View {
        NavigationStack {
            if let code = panel.code {
                VStack(spacing: 18) {
                    Text("请当面对照两台设备上的三组安全码").font(.headline)
                    SASDecimalGroups(decimals: code.split(separator: "-").map(String.init)).privacySensitive()
                    Button("三组一致") { panel.comparison = true }
                    Button("不一致，结束测试") { panel.comparison = false }
                }.padding()
            } else if visitor && panel.joinTapped == nil {
                Button("加入五人试听房") { panel.joinTapped = .now }
            } else if visitor && !call.isConnected {
                ProgressView("正在建立安全连接")
            } else {
                RoomStageView(call: call, title: "五人试听", app: app)
            }
        }
    }
}

@MainActor private func runHelpers(_ peers: [Peer], room: String, fixture: Fixture, trials: Int) async throws {
    try AudioManager.shared.setManualRenderingMode(true)
    for peer in peers {
        try await peer.join(room)
        try await until("helper admitted") { try peer.check(); return peer.group?.permitted == true }
        try await peer.media.connectSignal(api: peer.api, admission: #require(peer.group).admission)
        try peer.media.update(#require(peer.group))
    }
    let source = try #require(peers.last)
    var tone: Task<Void, Error>?
    defer { tone?.cancel() }
    if !fixture.has("silent") {
        tone = try syntheticVoice(amplitude: 0.05, lead: .milliseconds(150))
        try await source.publishVoice()
    }
    try fixture.put("out-entry-4", #require(source.group).admission.entry)
    try await until("device trials finished", seconds: 600 + 60 * trials) { fixture.has("out-finish-device") }
    for peer in peers { await peer.stop() }
}

// Keep only the bundled cue's timing on the active call route.
@MainActor private final class CuePlayback: NSObject, RoomSoundPlaying, AVAudioPlayerDelegate {
    let cue: RoomPresenceSound
    let player: AVAudioPlayer
    private var start: Instant?
    private(set) var completed = false

    init(_ cue: RoomPresenceSound) throws {
        self.cue = cue
        player = try AVAudioPlayer(contentsOf: #require(cue.resourceURL))
        super.init()
        player.delegate = self
    }

    var isPlaying: Bool { player.isPlaying }
    var volume: Float {
        get { player.volume }
        set { player.volume = newValue }
    }
    var hasAudibleSamples: Bool { player.hasAudibleSamples }
    func setOutputDeviceID(_ id: String?) { player.setOutputDeviceID(id) }
    func playFromStart() -> Bool {
        start = .now
        completed = false
        let played = player.playFromStart()
        print("Device cue", cue.rawValue, "started", played, "duration_ms", Int(player.duration * 1000))
        return played
    }
    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        completed = flag
        print("Device cue", cue.rawValue, "finished", flag)
    }
    func stop() {
        if let start {
            print("Device cue", cue.rawValue, "stop after_us", us(start.duration(to: .now)),
                  "position_ms", Int(player.currentTime * 1000), "playing", player.isPlaying, "completed", completed)
        }
        player.stop()
    }
}

@MainActor private func deviceCall(_ peer: Peer, media: LiveKitCallMedia) -> CallController {
    let audio = CallAudioController(hardware: LiveKitAudioHardware())
    let cache = AttachmentCache(directory: peer.fixture.dir.appending(path: "cache-\(peer.n)"))
    let acoustic = peer.fixture.has("acoustic")
    let measureCues = acoustic || peer.fixture.has("cues") || peer.fixture.has("listening")
    let sounds = measureCues ? RoomPresenceSounds(makePlayer: {
        let player = try CuePlayback($0)
        if acoustic && peer.n == 0 { player.player.volume = 0 }
        return player
    }) : nil
    let call = CallController(media: media, audio: audio, cache: cache, sounds: sounds)
    media.event = { [weak call] in call?.event($0) }
    call.onEnd = { if let failure = $0 { peer.error = failure } }
    return call
}

@MainActor private func runOriginal(_ me: Peer, room: String, visitor: Int, partner: Data, labels: [String]) async throws {
    let f = me.fixture
    let impaired = f.has("weak") || f.has("slow")
    let call = deviceCall(me, media: me.media)
    let trust = try await me.authorization()
    let entry = try await me.api.reserve(room: room, password: "room pass")
    let group = try me.makeGroup(entry, trust: trust)
    me.group = group
    call.start(group, openMicrophone: false)
    me.refreshTrustPeriodically()
    try await until("physical original admitted") { try me.check(); return call.isConnected && group.entries.count == 4 }
    let panel = f.has("listening") ? ListeningPanel() : nil
    try panel?.show(call, visitor: false)
    defer { panel?.close() }

    if f.has("silent") {
        try f.put("out-physical-original")
        try f.put("out-go-silent")
        _ = try await f.get("out-ready-silent")
        try await until("silent room admitted") { try me.check(); return call.isConnected && group.entries.count == 5 }
        try #require(call.listening && call.isMuted && me.media.room.localParticipant.trackPublications.isEmpty &&
            me.media.room.remoteParticipants.values.allSatisfy { $0.trackPublications.isEmpty })
        try f.put("out-leave-silent")
        _ = try await f.get("out-left-silent")
    } else {
        call.toggleMicrophone()
        try await until("physical microphone") {
            try me.check()
            if let error = call.error { throw error }
            return call.isMicrophoneEnabled && !call.isMuted
        }
        let marker = ProbeAudioSink(threshold: 0.002, frequency: 528, historyLimit: panel == nil ? 16384 : 65536)
        let alias = try await me.listen(4, marker)
        let identity = Participant.Identity(from: alias)
        let local = try #require(me.media.room.localParticipant.trackPublications.values.first)
        let remote = try #require(me.media.room.remoteParticipants[identity]?.trackPublications.values.first)
        let track = try #require(remote.track)
        try await until("source marker on physical output") { marker.voicedBuffers > 130 }
        if f.has("acoustic") { try await Task.sleep(for: .seconds(3)) }
        try f.put("out-physical-original")
        let dwell = panel != nil || f.has("cues") || f.has("acoustic")
        for label in labels {
            try await until("original permitted after removal") { try me.check(); return call.isConnected && group.entries.count == 4 }
            var activation: Instant?
            group.measureStage = { if $0 == "activated" { activation = .now } }
            let needsCheck = label.hasPrefix("verified")
            if needsCheck { me.withheld.insert(partner); try await me.renewTrust() }
            await call.audio.refresh()
            let route = call.audio.devices
            var routeChanged = false
            let routing = call.audio.$devices.dropFirst().sink { next in
                if next.inputID != route.inputID || next.inputName != route.inputName ||
                    next.outputID != route.outputID || next.outputName != route.outputName || next.route != route.route {
                    routeChanged = true
                }
            }
            var changed = 0
            let mute = call.$isMuted.removeDuplicates().dropFirst().sink { _ in changed += 1 }
            let playing = call.$playback.removeDuplicates().dropFirst().sink { _ in changed += 1 }
            defer { mute.cancel(); playing.cancel(); routing.cancel() }
            let start = Instant.now
            try f.put("out-go-" + label)
            if needsCheck {
                _ = try await f.get("out-compare-" + label)
                if panel != nil { try await Task.sleep(for: .seconds(12)) }
                try await me.pair(with: visitor, repeatInRoom: true, attempt: "-" + label) { try await panel?.compare($0) }
                me.withheld.remove(partner)
                try await me.renewTrust()
            }
            _ = try await f.get("out-ready-" + label)
            let ready = Instant.now
            try await until("physical original switched") { try me.check(); return activation != nil && group.entries.count == 5 && call.isConnected }
            let center = try #require(activation)
            try await Task.sleep(until: max(ready, center + .seconds(1)) + .milliseconds(150), clock: .continuous)
            let window = try marker.sample((center - .seconds(1))...(center + .seconds(1)))
            let full = try marker.sample(start...ready)
            window.report(label + " physical original window", relativeTo: center, series: "device")
            full.report(label + " physical original full", relativeTo: center, series: "device")
            if !impaired { #expect(window.over.isEmpty && full.over.isEmpty) }
            if impaired, label == labels.last {
                try f.put("out-network-tested")
                _ = try await f.get("out-recovered")
                let frames = marker.voicedBuffers
                try await until("decoded media after network recovery") { try me.check(); return marker.voicedBuffers > frames + 100 }
            }
            await call.audio.refresh()
            try #require(route.inputID == call.audio.devices.inputID && route.outputID == call.audio.devices.outputID &&
                !routeChanged && route.route == call.audio.devices.route && changed == 0 && call.isMicrophoneEnabled && call.listening &&
                local === me.media.room.localParticipant.trackPublications[local.sid] && !local.isMuted &&
                remote === me.media.room.remoteParticipants[identity]?.trackPublications[remote.sid] && track === remote.track)
            print("Device original", label, "route", route.route.rawValue, "controlChanges", changed)
            if dwell { try await Task.sleep(for: .seconds(10)) }
            try f.put("out-leave-" + label)
            _ = try await f.get("out-left-" + label)
            if dwell { try await Task.sleep(for: .seconds(6)) }
        }
    }
    call.leave()
    await call.cleanup?.value
    try f.put("out-finish-device")
}

@MainActor private func runVisitor(_ me: Peer, room: String, original: Int, partner: Data, label: String,
                                   beforeLeaving: () throws -> Void = {}) async throws {
    let f = me.fixture
    _ = try await f.get("out-go-" + label)
    let needsCheck = label.hasPrefix("verified")
    let silent = f.has("silent")
    me.withheld = needsCheck ? [partner] : []
    let media = LiveKitCallMedia(preset: .appleOnly)
    let probe = DeviceArrival()
    media.room.add(delegate: probe)
    defer { media.room.remove(delegate: probe) }
    let markerEntry = try await f.get("out-entry-4")
    let call = deviceCall(me, media: media)
    let panel = f.has("listening") ? ListeningPanel() : nil
    defer { panel?.close() }
    let trust = try await me.authorization()
    var times = [String: Instant]()
    if let panel {
        try panel.show(call, visitor: true)
        try await until("operator join", seconds: 180) { panel.joinTapped != nil }
    }
    let start = panel?.joinTapped ?? Instant.now
    let entry = try await me.api.reserve(room: room, password: "room pass")
    times["reserved"] = .now
    let group = try me.makeGroup(entry, trust: trust)
    me.group = group
    group.measureStage = { if times[$0] == nil { times[$0] = .now } }
    call.start(group, openMicrophone: false)
    me.refreshTrustPeriodically()
    defer { me.refresh?.cancel() }
    let accept = group.changed
    group.changed = {
        if let req = group.requests.first(where: { $0.id == entry.entry }), req.status != .checking {
            if times["decision"] == nil { times["decision"] = .now }
        }
        try accept()
    }
    if needsCheck {
        try await until("admitted physical visitor") {
            try me.check()
            return call.isConnected && group.permitted && group.security.mine.contains { $0.status == .checkDevice }
        }
        try f.put("out-compare-" + label)
        try await me.pair(with: original, repeatInRoom: true, attempt: "-" + label) { code in
            if let panel {
                times["codeShown"] = .now
                try await panel.compare(code)
                times["codeConfirmed"] = .now
            }
        }
        times["sasFinished"] = .now
        me.withheld.remove(partner)
        try await me.renewTrust()
    }
    if f.has("slow") {
        try await until("slow SFU shows connection wait") {
            try me.check()
            return group.permitted && call.entry.screen == .connecting && !media.isAudioReady
        }
        try #require(!call.isConnected && call.isMuted && !call.canToggleMicrophone)
        times["waitingForMedia"] = .now
    }
    try await until("visitor audio ready") {
        try me.check()
        if let failure = call.error { throw failure }
        let pubs = media.room.remoteParticipants.values.flatMap { $0.trackPublications.values }
        return call.isConnected && media.isAudioReady && group.entries.count == 5 && pubs.count == (silent ? 0 : 2) &&
            pubs.allSatisfy { $0.isSubscribed && $0.encryptionType == .gcm && $0.track is RemoteAudioTrack }
    }
    times["ready"] = .now
    try f.put("out-ready-" + label)
    try #require(call.entry.screen == .call && call.listening && call.isMuted && !call.isMicrophoneEnabled &&
        media.room.localParticipant.trackPublications.isEmpty)
    if !silent {
        let markerAlias = try #require(group.members.first { $0.entry == markerEntry }?.alias)
        try await until("visitor authenticates and decodes marker") {
            if let heard = probe.firstMarker(markerAlias) { times["firstMarker"] = heard; return true }
            return false
        }
    }
    for (key, value) in probe.stages.withLock({ $0 }) { times[key] = value }
    for key in ["connecting", "connected", "reserved", "decision", "built", "accept", "commitSeen", "activated", "grant", "ready"] {
        _ = try #require(times[key])
    }
    let stages = times.sorted { $0.key < $1.key }.map { "\($0.key)_us=\(us(start.duration(to: $0.value)))" }
    print("Device visitor", label, stages.joined(separator: " "))
    _ = try await f.get("out-leave-" + label)
    try beforeLeaving()
    call.leave()
    await call.cleanup?.value
    try #require(group.stopped && !group.permitted)
    try f.put("out-left-" + label)
}

#if os(iOS)
@MainActor private func playAcousticReference(_ f: Fixture) async throws {
    let hardware = LiveKitAudioHardware()
    let playback = RoomAudioPlayback()
    try await playback.start { try await CallAudioQueue.acquireSession(.playbackOnly) }
    defer { playback.stop() }
    try await hardware.preferOutput(.speaker)
    try #require(AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .builtInSpeaker })
    var played: CuePlayback?
    let sounds = RoomPresenceSounds(makePlayer: { cue in
        let player = try CuePlayback(cue)
        played = player
        return player
    })
    defer { sounds.stop() }
    for (cue, token) in [(RoomPresenceSound.joined, "join"), (.left, "leave")] {
        _ = try await f.get("out-calibrate-" + token)
        played = nil
        sounds.enqueue(cue)
        try await until("reference cue completed") { played?.completed == true }
        try f.put("out-calibrated-" + token)
    }
}
#endif

@MainActor func checkDeviceRoom(_ peers: [Peer], room: String) async throws {
    let me = try #require(peers.first), f = me.fixture
    let visitor = f.has("mac-visitor") ? 0 : 1
    let trials = try #require(Int(try await f.text("trials")))
    try #require((1...30).contains(trials))
    if me.n == 2 {
        try await runHelpers(peers, room: room, fixture: f, trials: trials)
        return
    }
    _ = try await f.get("out-entry-4")
    let other = try await DeviceBundle(CBOR.decode(f.get("out-device-\(1 - me.n)")))
    let partner = try me.api.native.verify(other).id
    let labels: [String]
    if f.has("silent") { labels = ["silent"] }
    else if f.has("slow") || f.has("cues") || f.has("acoustic") { labels = ["trusted-1"] }
    else if f.has("listening") { labels = ["verified-1"] }
    else { labels = (1...trials).flatMap { ["trusted-\($0)", "verified-\($0)"] } }
    if f.has("acoustic") {
        try #require(visitor == 0)
        #if os(macOS)
        let witness = try DeviceCueWitness()
        defer { witness.stop() }
        try await witness.calibrate(f)
        _ = try await f.get("out-physical-original")
        witness.begin(.joined)
        try await runVisitor(me, room: room, original: 1, partner: partner, label: "trusted-1") {
            try witness.finish("call")
            witness.begin(.left)
        }
        _ = try await f.get("out-finish-device")
        try witness.finish("call")
        me.api.close()
        return
        #else
        try await playAcousticReference(f)
        #endif
    }
    if me.n == visitor {
        _ = try await f.get("out-physical-original")
        for label in labels { try await runVisitor(me, room: room, original: 1 - visitor, partner: partner, label: label) }
    } else {
        try await runOriginal(me, room: room, visitor: visitor, partner: partner, labels: labels)
    }
    me.refresh?.cancel()
    me.api.close()
}
#endif
