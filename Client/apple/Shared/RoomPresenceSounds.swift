import AVFoundation
import Foundation

enum RoomPresenceSound: String, CaseIterable, Sendable {
    case joined = "Join"
    case left = "Left"
    case limited = "Warning"
    case restored = "SecurityRestored"
    case invitation = "VerificationNeeded"

    var ordinary: Bool { self == .joined || self == .left }

    func resource(for language: AppLanguage) -> URL? {
        let bundle = AppLocalization.resourceBundle
        if self == .invitation { return bundle.url(forResource: rawValue, withExtension: "m4a") }
        let suffix = language.resolved() == .simplifiedChinese ? "CN" : "EN"
        return bundle.url(forResource: rawValue + suffix, withExtension: "mp3")
    }
    var resourceURL: URL? { resource(for: AppLanguage.load()) }
}

/// Only a confirmed roster produces presence cues. Wait for the grade when
/// adding someone to a verified call, so a warning can replace the arrival.
struct RoomPresenceTracker {
    private var peers: Set<String>?
    private var needsBaseline = false
    private var verified = false
    private var heldJoin: ContinuousClock.Instant?
    private(set) var joinDeadline: ContinuousClock.Instant?

    mutating func confirm(_ identities: Set<String>, localIdentity: String, level: RoomSecurity.Level = .connecting,
                          now: ContinuousClock.Instant = .now) -> [RoomPresenceSound] {
        joinDeadline = nil
        guard identities.contains(localIdentity) else { return [] }
        let next = identities.subtracting([localIdentity])
        let downgrade = verified && level == .limited
        if level == .verified { verified = true }
        if level == .solo || level == .limited { verified = false }
        defer { peers = next; needsBaseline = false }
        guard let peers else { return [.joined] }
        guard !needsBaseline else { return [] }
        var sounds = [RoomPresenceSound]()
        if peers != next {
            heldJoin = nil
            if !peers.subtracting(next).isEmpty { sounds.append(.left) }
            if !next.subtracting(peers).isEmpty { heldJoin = now + .seconds(3) }
        }
        if let deadline = heldJoin {
            if downgrade || deadline <= now { heldJoin = nil }
            else if !verified || level != .pending {
                heldJoin = nil
                joinDeadline = deadline
                sounds.append(.joined)
            }
        }
        return sounds
    }

    mutating func discardJoin() { heldJoin = nil }
    mutating func resynchronize() {
        heldJoin = nil
        needsBaseline = peers != nil
    }
}

@MainActor
protocol RoomSoundPlaying: AnyObject {
    var isPlaying: Bool { get }
    var hasAudibleSamples: Bool { get }
    var volume: Float { get set }
    func playFromStart() -> Bool
    func stop()
    func setOutputDeviceID(_ id: String?)
}

extension AVAudioPlayer: RoomSoundPlaying {
    func playFromStart() -> Bool {
        currentTime = 0
        isMeteringEnabled = true
        return play()
    }

    var hasAudibleSamples: Bool {
        guard currentTime > 0 else { return false }
        updateMeters()
        return peakPower(forChannel: 0) > -90
    }
}

/// One queue per admission. A membership preference never silences a grade
/// change or a verification invitation. No cue reconfigures the audio session.
@MainActor
final class RoomPresenceSounds {
    private struct Pending {
        let sound: RoomPresenceSound
        let deadline: ContinuousClock.Instant
        var invitation: Data?
        var acknowledge: (() -> Void)?
    }
    private let makePlayer: (RoomPresenceSound) throws -> any RoomSoundPlaying
    private let now: () -> ContinuousClock.Instant
    private var pending = [Pending]()
    private var current: (clip: Pending, player: any RoomSoundPlaying, originalVolume: Float)?
    private var task: Task<Void, Never>?
    private var outputDeviceID: String?
    private var seen = Set<Data>()
    private var volume: Float = 1

    // Keep the original deadlines and cancellation rules while the Mac switches
    // to duplex audio. Security alerts and verification invitations stay eligible.
    var waitingForEntryMicrophone = false {
        didSet { if oldValue && !waitingForEntryMicrophone { schedule() } }
    }

    init(makePlayer: @escaping (RoomPresenceSound) throws -> any RoomSoundPlaying = { sound in
        guard let url = sound.resourceURL else { throw CocoaError(.fileNoSuchFile) }
        return try AVAudioPlayer(contentsOf: url)
    }, now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.makePlayer = makePlayer
        self.now = now
    }

    isolated deinit { stop() }

    /// A successful play() only schedules output. Release the matching
    /// microphone fence at the first audible sample, cancellation or failure.
    /// The capture gate enforces the 300 ms limit independently.
    @discardableResult func security(_ sound: RoomPresenceSound, acknowledge: (() -> Void)? = nil) -> Bool {
        guard sound == .limited || sound == .restored else { return false }
        guard volume > 0 else { acknowledge?(); return false }
        let clip = Pending(sound: sound, deadline: now() + .seconds(3), acknowledge: acknowledge)
        if sound == .limited {
            cancel { $0.sound != .limited && $0.invitation == nil }
            if current?.clip.invitation != nil { stopCurrent() }
        } else { cancel { $0.sound.ordinary } }
        if current == nil {
            let started = play(clip) != nil
            schedule()
            return started
        }
        let index = pending.firstIndex { $0.sound.ordinary || $0.invitation != nil } ?? pending.endIndex
        pending.insert(clip, at: index)
        schedule()
        return true
    }

    func invitations(_ ids: [Data], audible: Bool) {
        let active = Set(ids)
        cancel { $0.invitation.map { !active.contains($0) } ?? false }
        for id in ids where seen.insert(id).inserted && audible && volume > 0 {
            pending.append(Pending(sound: .invitation, deadline: now() + .seconds(3), invitation: id))
        }
        schedule()
    }

    func silenceMembership() { cancel { $0.sound.ordinary } }

    func enqueue(_ sound: RoomPresenceSound, expiresAt deadline: ContinuousClock.Instant? = nil) {
        if sound == .limited || sound == .restored { security(sound); return }
        guard volume > 0 else { return }
        let instant = now()
        cancelExpired(at: instant)
        let next = Pending(sound: sound, deadline: deadline ?? instant + .seconds(3))
        guard next.deadline > instant else { return }
        if pending.last?.sound == sound {
            pending[pending.count - 1] = next
        } else {
            if pending.count(where: { $0.sound.ordinary }) >= 4,
               let first = pending.firstIndex(where: { $0.sound.ordinary }) { pending.remove(at: first) }
            pending.append(next)
        }
        schedule()
    }

    func setPlaybackVolume(_ percent: Int) {
        // Above unity only speech and local replay are amplified.
        volume = Float(min(100, max(0, percent))) / 100
        if volume == 0 { stop() }
        else if let current { current.player.volume = current.originalVolume * volume }
    }

    func setOutputDeviceID(_ id: String?) {
        guard id != outputDeviceID else { return }
        stop()
        outputDeviceID = id
    }

    func stop() {
        let queued = pending
        pending.removeAll()
        stopCurrent()
        queued.forEach { $0.acknowledge?() }
    }

    private func stopCurrent() {
        task?.cancel()
        task = nil
        let old = current
        current = nil
        old?.player.stop()
        old?.clip.acknowledge?()
    }

    private func cancel(_ predicate: (Pending) -> Bool) {
        let discarded = pending.filter(predicate)
        pending.removeAll(where: predicate)
        discarded.forEach { $0.acknowledge?() }
        if let current, predicate(current.clip) { stopCurrent() }
        schedule()
    }

    private func cancelExpired(at instant: ContinuousClock.Instant) {
        let expired = pending.filter { $0.deadline <= instant }
        pending.removeAll { $0.deadline <= instant }
        expired.forEach { $0.acknowledge?() }
    }

    private func acknowledgePlayback(_ player: any RoomSoundPlaying) {
        guard current?.player === player, let acknowledge = current?.clip.acknowledge,
              player.hasAudibleSamples || !player.isPlaying else { return }
        current?.clip.acknowledge = nil
        acknowledge()
    }

    private func schedule() {
        guard task == nil, current != nil || !pending.isEmpty else { return }
        task = Task { [weak self] in
            while !Task.isCancelled, let player = self?.startNext() {
                do {
                    while player.isPlaying {
                        self?.acknowledgePlayback(player)
                        try await Task.sleep(for: self?.current?.clip.acknowledge == nil ? .milliseconds(50) : .milliseconds(5))
                    }
                } catch { return }
                guard !Task.isCancelled, self?.current?.player === player else { return }
                self?.acknowledgePlayback(player)
                player.stop()
                self?.current = nil
            }
            if !Task.isCancelled { self?.task = nil }
        }
    }

    private func startNext() -> (any RoomSoundPlaying)? {
        if let current { return current.player }
        cancelExpired(at: now())
        while let index = pending.firstIndex(where: { !waitingForEntryMicrophone || !$0.sound.ordinary }) {
            if let player = play(pending.remove(at: index)) { return player }
        }
        return nil
    }

    private func play(_ clip: Pending) -> (any RoomSoundPlaying)? {
        do {
            let player = try makePlayer(clip.sound)
            player.setOutputDeviceID(outputDeviceID)
            let original = player.volume
            player.volume = original * volume
            guard player.playFromStart() else {
                player.stop()
                clip.acknowledge?()
                return nil
            }
            current = (clip, player, original)
            acknowledgePlayback(player)
            return player
        } catch {
            clip.acknowledge?()
            ClientLog.shared.record(.audio, "presenceSound", outcome: .failed)
            return nil
        }
    }
}
